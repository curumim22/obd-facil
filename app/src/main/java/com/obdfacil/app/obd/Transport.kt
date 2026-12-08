package com.obdfacil.app.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Timeout explícito ao aguardar o prompt '>' do adaptador ELM327. */
class ObdTimeoutException(message: String) : IOException(message)

/** Tipo de adaptador OBD2 suportado/configurado. */
enum class AdapterType(val label: String) {
    CLASSIC_SPP("Bluetooth Clássico (SPP)"),
}

/** Canal de texto com o adaptador: envia um comando e devolve a resposta até o prompt '>'. */
interface ObdTransport {
    suspend fun connect()
    suspend fun send(command: String, timeoutMs: Long = 4000): String
    fun close()
}

/** Adaptador ELM327 Bluetooth clássico (perfil SPP / RFCOMM). */
@SuppressLint("MissingPermission")
class BluetoothTransport(
    private val adapter: BluetoothAdapter,
    private val device: BluetoothDevice,
) : ObdTransport {

    private val socketLock = Any()
    private var socket: BluetoothSocket? = null
    @Volatile private var closed = false

    override suspend fun connect() = withContext(Dispatchers.IO) {
        closed = false
        runCatching { adapter.cancelDiscovery() }
        val primary = device.createRfcommSocketToServiceRecord(SPP_UUID)
        synchronized(socketLock) {
            if (closed) {
                runCatching { primary.close() }
                throw IOException("Conexão cancelada.")
            }
            socket = primary
        }
        try {
            primary.connect()
        } catch (first: IOException) {
            runCatching { primary.close() }
            if (closed) throw IOException("Conexão cancelada.", first)
            // Muitos adaptadores genéricos só aceitam o canal RFCOMM 1 direto
            val fallback = try {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            } catch (e: Exception) {
                synchronized(socketLock) { socket = null }
                throw IOException("Não foi possível conectar ao adaptador. Verifique se ele está no alcance e alimentado.", first)
            }
            synchronized(socketLock) {
                if (closed) {
                    runCatching { fallback.close() }
                    throw IOException("Conexão cancelada.")
                }
                socket = fallback
            }
            try {
                fallback.connect()
            } catch (second: Exception) {
                runCatching { fallback.close() }
                synchronized(socketLock) { if (socket === fallback) socket = null }
                throw IOException("Não foi possível conectar ao adaptador. Verifique se ele está encaixado na tomada OBD2.", first)
            }
        }
    }

    override suspend fun send(command: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val s = synchronized(socketLock) { socket } ?: throw IOException("Adaptador desconectado")
        if (!s.isConnected) throw IOException("Adaptador desconectado")
        val input = s.inputStream
        val output = s.outputStream
        // Descarta sobras de respostas anteriores antes de enviar novo comando
        while (input.available() > 0) {
            if (input.read() < 0) throw IOException("Conexão encerrada")
        }
        output.write((command + "\r").toByteArray())
        output.flush()

        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ensureActive()
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) throw IOException("Conexão encerrada")
                if (c.toChar() == '>') return@withContext sb.toString()
                sb.append(c.toChar())
            } else {
                delay(5)
            }
        }
        throw ObdTimeoutException("Tempo esgotado aguardando resposta do adaptador para $command")
    }

    override fun close() {
        closed = true
        val s = synchronized(socketLock) {
            val current = socket
            socket = null
            current
        }
        runCatching { s?.inputStream?.close() }
        runCatching { s?.outputStream?.close() }
        runCatching { s?.close() }
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/**
 * Simula um ELM327 ligado num Peugeot 206 1.4 Flex, para testar o app sem o carro.
 * Responde no mesmo formato de texto do adaptador real (protocolo K-Line), incluindo
 * simulação de adaptador alimentado com ignição desligada (ECU adormecida).
 */
class DemoTransport : ObdTransport {
    @Volatile var simulateOverheat = false
    @Volatile var simulateLowBattery = false
    @Volatile var simulateIgnitionOff = false
    private var dtcsCleared = false
    private val start = System.currentTimeMillis()

    override suspend fun connect() { delay(600) }

    override suspend fun send(command: String, timeoutMs: Long): String {
        delay(35)
        val t = (System.currentTimeMillis() - start) / 1000.0
        val cmd = command.uppercase().replace(" ", "")
        fun hex(v: Int) = "%02X".format(v.coerceIn(0, 255))

        val coolant = if (simulateOverheat) (95 + t * 0.4).coerceAtMost(118.0)
        else (35 + t * 0.9).coerceAtMost(91.0)
        val cycle = (t % 60) / 60.0
        val speed = when {
            cycle < 0.15 -> 0.0
            cycle < 0.45 -> (cycle - 0.15) / 0.30 * 70
            cycle < 0.75 -> 70 + Math.sin(t) * 6
            else -> (1 - (cycle - 0.75) / 0.25) * 70
        }.coerceAtLeast(0.0)
        val rpm = if (speed < 1) 850 + Math.sin(t * 3) * 25 else 1400 + speed * 28 + Math.sin(t) * 80

        // Comandos AT são respondidos pelo próprio chip ELM327 (alimentado pelo pino 16 / 12V contínuo),
        // mesmo quando a ignição está desligada e a ECU do motor está adormecida.
        if (cmd == "ATZ") return "ELM327 v1.5\r\r"
        if (cmd == "ATRV") {
            return when {
                simulateLowBattery -> "11.6V\r"
                simulateIgnitionOff -> "12.5V\r"
                rpm > 400 -> "14.1V\r"
                else -> "12.5V\r"
            }
        }
        if (cmd == "ATDPN") return "A3\r"
        if (cmd.startsWith("AT")) return "OK\r"

        // Com a ignição desligada, o barramento K-Line / CAN não responde aos modos OBD (01, 03, 04, 07)
        if (simulateIgnitionOff) return "UNABLE TO CONNECT\r"

        return when {
            cmd == "0100" -> "4100BE3EB811\r"
            cmd == "0120" -> "412080000000\r"   // 0x42 não suportado (comum em carros antigos)
            cmd == "0140" -> "NO DATA\r"
            cmd == "0101" -> if (dtcsCleared) "410100076500\r" else "410182076500\r"
            cmd == "0103" -> if (speed > 5 && Math.sin(t / 3) > 0.85) "41030400\r" else "41030200\r"
            cmd == "0121" -> if (dtcsCleared) "41210000\r" else "4121002A\r"
            cmd == "0104" -> "4104${hex((20 + speed * 0.7).toInt() * 255 / 100)}\r"
            cmd == "0105" -> "4105${hex(coolant.toInt() + 40)}\r"
            cmd == "0106" -> "4106${hex(128 + (Math.sin(t * 2) * 6).toInt())}\r"
            cmd == "0107" -> "4107${hex(if (dtcsCleared) 131 else 151)}\r"   // ~ +18% (mistura pobre)
            cmd == "010B" -> "410B${hex((35 + speed * 0.6).toInt())}\r"
            cmd == "010C" -> { val v = (rpm * 4).toInt(); "410C${hex(v shr 8)}${hex(v and 0xFF)}\r" }
            cmd == "010D" -> "410D${hex(speed.toInt())}\r"
            cmd == "010E" -> "410E${hex(((12 + speed * 0.2) + 64).toInt() * 2)}\r"
            cmd == "010F" -> "410F${hex(28 + 40 + (t / 30).toInt().coerceAtMost(12))}\r"
            cmd == "0111" -> "4111${hex((if (speed < 1) 0.0 else 12 + speed * 0.3).toInt() * 255 / 100)}\r"
            cmd == "03" -> if (dtcsCleared) "43000000000000\r" else "43017104200000\r"  // P0171 e P0420
            cmd == "07" -> "47000000000000\r"
            cmd == "04" -> { dtcsCleared = true; "44\r" }
            else -> "NO DATA\r"
        }
    }

    override fun close() {}
}
