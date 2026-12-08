package com.obdfacil.app.obd

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Fala o "idioma" OBD2 com o adaptador: separa a ligação ao chip ELM327 (comandos AT,
 * que funcionam com 12V permanente mesmo de chave desligada) do despertar da ECU do motor.
 */
class ObdClient(private val transport: ObdTransport) {

    private val lock = Mutex()
    var supported: Set<Int> = emptySet(); private set
    var protocolNumber: String = ""; private set
    var adapterVersion: String = ""; private set
    var adapterReady: Boolean = false; private set
    var ecuAwake: Boolean = false; private set

    val isCan: Boolean
        get() = protocolNumber.trimStart('A').firstOrNull()?.let { it in '6'..'9' || it in 'A'..'C' } ?: false

    private var useAdapterVoltage = true

    /** Hora da última resposta válida da central do motor (não conta a tensão lida pelo adaptador). */
    @Volatile var lastEcuResponse: Long = 0L; private set

    val protocolName: String
        get() = when (protocolNumber.trimStart('A')) {
            "1" -> "SAE J1850 PWM"; "2" -> "SAE J1850 VPW"
            "3" -> "ISO 9141-2 (K-Line)"; "4" -> "KWP2000 5 baud (K-Line)"; "5" -> "KWP2000 rápido (K-Line)"
            "6", "7", "8", "9" -> "CAN (ISO 15765-4)"
            else -> "Automático"
        }

    /**
     * Etapa 1: abre o socket Bluetooth e configura o chip ELM327 (comandos AT).
     * Tem sucesso mesmo se a ignição do carro estiver desligada (adaptador sempre alimentado).
     */
    suspend fun connectAdapter() = lock.withLock {
        adapterReady = false
        ecuAwake = false
        transport.connect()
        val resetRaw = try {
            transport.send("ATZ", 5000)
        } catch (_: ObdTimeoutException) {
            // Alguns clones não enviam '>' no ATZ na primeira tentativa; um ATI confirma presença
            transport.send("ATI", 3000)
        }
        adapterVersion = ObdParser.cleanLines(resetRaw).lastOrNull { it.contains("ELM") || it.contains("OBD") } ?: "ELM327"
        delay(350)
        for (cmd in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")) {
            transport.send(cmd, 2500)
        }
        adapterReady = true
    }

    /**
     * Etapa 2: verifica se a ECU do motor está acordada (ignição ligada) e descobre protocolo + PIDs.
     * Devolve `false` sem fechar o socket quando o adaptador responde mas a ECU está adormecida.
     * Lança IOException se o próprio socket com o adaptador tiver caído.
     */
    suspend fun tryWakeEcu(probeTimeoutMs: Long = 8000): Boolean = lock.withLock {
        val first = try {
            transport.send("0100", probeTimeoutMs)
        } catch (t: ObdTimeoutException) {
            // Se 0100 expirou (ex.: K-Line tentando BUS INIT sem ignição), confirma com comando AT rápido
            // se o adaptador continua vivo no Bluetooth; se falhar aqui, propaga IOException (saiu do alcance).
            transport.send("ATRV", 2000)
            ecuAwake = false
            return@withLock false
        }
        if (ObdParser.isError(first)) {
            ecuAwake = false
            return@withLock false
        }

        protocolNumber = runCatching {
            ObdParser.cleanLines(transport.send("ATDPN", 2000)).firstOrNull() ?: ""
        }.getOrDefault("")

        val set = ObdParser.parseSupportedPids(0x00, first).toMutableSet()
        if (0x20 in set) {
            runCatching { transport.send("0120", 4000) }.getOrNull()?.let { r20 ->
                set += ObdParser.parseSupportedPids(0x20, r20)
                if (0x40 in set) {
                    runCatching { transport.send("0140", 4000) }.getOrNull()?.let { r40 ->
                        set += ObdParser.parseSupportedPids(0x40, r40)
                    }
                }
            }
        }
        supported = set
        useAdapterVoltage = Pid.MODULE_VOLTAGE.number !in supported
        lastEcuResponse = System.currentTimeMillis()
        ecuAwake = true
        true
    }

    /**
     * Consulta rápida ao pino 16 do adaptador (`ATRV`):
     * confirma que o link Bluetooth com o ELM327 continua ativo e devolve a tensão da bateria em repouso,
     * sem acordar nem forçar o barramento da ECU quando a ignição está desligada.
     */
    suspend fun readAdapterVoltage(): Double? = lock.withLock {
        ObdParser.parseVoltage(transport.send("ATRV", 2500))
    }

    /** Marca a ECU como adormecida preservando a sessão Bluetooth com o adaptador. */
    suspend fun markEcuAsleep() = lock.withLock {
        ecuAwake = false
        // Reinicia protocolo para automático caso a central K-Line exija novo BUS INIT na próxima partida
        runCatching { transport.send("ATPC", 1500) }
        runCatching { transport.send("ATSP0", 1500) }
    }

    /** Inicialização direta (compatível com chamadas síncronas/legadas). */
    suspend fun initialize() {
        connectAdapter()
        if (!tryWakeEcu(12000)) {
            delay(800)
            if (!tryWakeEcu(12000)) {
                throw IllegalStateException(
                    "O adaptador conectou, mas o carro não respondeu. Ligue a ignição (ou o motor) e tente de novo."
                )
            }
        }
    }

    fun supports(pid: Pid) = pid == Pid.STATUS || pid.number in supported

    /** Lê uma lista de PIDs e devolve o novo estado. */
    suspend fun read(pids: List<Pid>, base: LiveData, includeVoltage: Boolean): LiveData = lock.withLock {
        var data = base.copy(timestamp = System.currentTimeMillis())
        for (pid in pids) {
            if (!supports(pid)) continue
            val raw = try {
                transport.send("01" + pid.code, 3000)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ObdTimeoutException) {
                // Verifica se o adaptador continua vivo; se o socket caiu, send("ATRV") lançará IOException
                transport.send("ATRV", 2000)
                break
            }
            val bytes = ObdParser.parseMode01(pid.code, raw, pid.bytes) ?: continue
            data = PidMath.apply(pid, bytes, data)
            lastEcuResponse = System.currentTimeMillis()
        }
        if (includeVoltage && useAdapterVoltage) {
            // Tensão medida pelo próprio adaptador no pino 16 da tomada (= bateria)
            ObdParser.parseVoltage(transport.send("ATRV", 2000))?.let { data = data.copy(voltage = it) }
        }
        data
    }

    data class DtcResult(val stored: List<String>, val pending: List<String>, val milOn: Boolean?, val milDistanceKm: Int? = null)

    suspend fun readDtcs(): DtcResult = lock.withLock {
        // Status da luz da injeção; carros K-Line às vezes não respondem na primeira
        val status = ObdParser.parseMode01("01", transport.send("0101", 6000), 4)
            ?: run { delay(300); ObdParser.parseMode01("01", transport.send("0101", 6000), 4) }
            // Em K-Line, "NO DATA" no modo 03 também significa "sem falhas". Por isso só confiamos
            // na leitura se a central respondeu ao status: senão a ignição provavelmente está desligada.
            ?: throw IllegalStateException("O carro não respondeu. Ligue a ignição e tente de novo.")
        lastEcuResponse = System.currentTimeMillis()
        val stored = ObdParser.parseDtcs(transport.send("03", 6000), isCan, "43")
        val pending = ObdParser.parseDtcs(transport.send("07", 6000), isCan, "47").filterNot { it in stored }
        // Distância rodada com a luz da injeção acesa (PID 21), se o carro informar
        val dist = if (supports(Pid.DIST_MIL)) ObdParser.parseMode01("21", transport.send("0121", 4000), 2)
            ?.let { it[0] * 256 + it[1] } else null
        DtcResult(stored, pending, status.let { (it[0] and 0x80) != 0 }, dist)
    }

    suspend fun clearDtcs(): Boolean = lock.withLock {
        val r = transport.send("04", 6000)
        ObdParser.cleanLines(r).any { it.startsWith("44") }
    }

    fun close() {
        adapterReady = false
        ecuAwake = false
        transport.close()
    }
}
