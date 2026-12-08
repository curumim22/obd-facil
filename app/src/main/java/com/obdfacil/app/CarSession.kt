package com.obdfacil.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import com.obdfacil.app.analysis.Alert
import com.obdfacil.app.analysis.DtcDatabase
import com.obdfacil.app.analysis.DtcInfo
import com.obdfacil.app.analysis.FuelModel
import com.obdfacil.app.analysis.FuelType
import com.obdfacil.app.analysis.HealthAnalyzer
import com.obdfacil.app.analysis.Level
import com.obdfacil.app.data.EventRow
import com.obdfacil.app.data.FuelTank
import com.obdfacil.app.data.HistoryDb
import com.obdfacil.app.data.Refuel
import com.obdfacil.app.data.ScanRow
import com.obdfacil.app.data.Trip
import com.obdfacil.app.data.TripStats
import com.obdfacil.app.export.Exporter
import com.obdfacil.app.obd.AdapterType
import com.obdfacil.app.obd.BackoffPolicy
import com.obdfacil.app.obd.BluetoothTransport
import com.obdfacil.app.obd.DemoTransport
import com.obdfacil.app.obd.LiveData
import com.obdfacil.app.obd.LoggingTransport
import com.obdfacil.app.obd.ObdClient
import com.obdfacil.app.obd.Pid
import com.obdfacil.app.obd.TechLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Estados claros da ligação no Modo Computador de Bordo:
 * separa a presença física do adaptador ELM327 (12V permanente) do estado da ignição/ECU.
 */
enum class ConnState {
    /** Desconectado e em repouso. */
    DISCONNECTED,
    /** Procurando ou aguardando o adaptador OBD2 padrão entrar no alcance Bluetooth. */
    WAITING_ADAPTER,
    /** Conectado ao ELM327 via Bluetooth (comandos AT respondem), mas a ECU está inativa (ignição desligada). */
    ADAPTER_CONNECTED_ECU_ASLEEP,
    /** Conectado ao adaptador e com a ECU ativa respondendo aos sensores OBD2. */
    CONNECTED_ACTIVE,
    /** Queda temporária de sinal; reconectando com backoff progressivo. */
    RECONNECTING;

    val isActive: Boolean get() = this == CONNECTED_ACTIVE
    val isBusyOrConnected: Boolean get() = this != DISCONNECTED
}

/** Tudo que a tela de combustível precisa mostrar. */
data class FuelUi(
    val instantLh: Double? = null,
    val instantKmL: Double? = null,
    val fuelCut: Boolean = false,
    val tripFuelL: Double = 0.0,
    val tripKmL: Double? = null,
    val tankL: Double? = null,
    val capacityL: Double = 50.0,
    val refKmL: Double? = null,
    val fuelType: FuelType = FuelType.ETANOL,
    val calibration: Double = 1.0,
    val refuels: List<Refuel> = emptyList(),
) {
    val rangeKm: Double? get() = if (tankL != null && refKmL != null) tankL * refKmL else null
    val tankFraction: Double? get() = tankL?.let { (it / capacityL).coerceIn(0.0, 1.0) }
}

data class DeviceItem(val name: String, val address: String, val isAudioDevice: Boolean = false)

data class UiState(
    val conn: ConnState = ConnState.DISCONNECTED,
    val connStep: String = "",
    val retryAttempt: Int = 0,
    val nextRetrySec: Int? = null,
    val error: String? = null,
    val isDemo: Boolean = false,
    val live: LiveData = LiveData(),
    val recent: List<LiveData> = emptyList(),
    val alerts: List<Alert> = emptyList(),
    val overall: Level = Level.OK,
    val stored: List<DtcInfo> = emptyList(),
    val pending: List<DtcInfo> = emptyList(),
    val milOn: Boolean? = null,
    val lastScanTs: Long? = null,
    val scanning: Boolean = false,
    val protocol: String = "",
    val adapter: String = "",
    val supportedCount: Int = 0,
    val popup: Alert? = null,
    val devices: List<DeviceItem> = emptyList(),
    // Adaptador padrão persistente & Computador de Bordo
    val savedDevice: String? = null,
    val savedDeviceName: String? = null,
    val savedDeviceType: AdapterType = AdapterType.CLASSIC_SPP,
    val autoConnect: Boolean = true,
    val boardComputerMode: Boolean = true,
    val carAudioTriggerAddress: String? = null,
    val carAudioTriggerName: String? = null,
    val chargerTrigger: Boolean = false,
    val backgroundWatch: Boolean = false,
    // Veículo e histórico
    val vehicle: String = "Peugeot 206 1.4 Flex 2008",
    val trips: List<Trip> = emptyList(),
    val scans: List<ScanRow> = emptyList(),
    val events: List<EventRow> = emptyList(),
    val tripStartTs: Long? = null,
    val tripKm: Double = 0.0,
    val demoOverheat: Boolean = false,
    val demoLowBattery: Boolean = false,
    val demoIgnitionOff: Boolean = false,
    val toast: String? = null,
    val themeMode: Int = 0, // 0 = automático, 1 = escuro, 2 = claro
    val notice: String? = null,
    val keepScreenOn: Boolean = true,
    val milDistanceKm: Int? = null,
    val estimatedOdometer: Double? = null,
    val fuel: FuelUi = FuelUi(),
    val oilPlan: com.obdfacil.app.data.OilPlan? = null,
    val oilHistory: List<com.obdfacil.app.data.OilChange> = emptyList(),
)

/**
 * Sessão com o carro. Vive enquanto o processo do app existir para funcionar como
 * Computador de Bordo autônomo em primeiro e segundo plano.
 */
class CarSession(private val app: Application) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = Any()

    /** A tela do app está visível? (ajusta cadência de backoff e decide se alerta grave vira notificação) */
    @Volatile var appVisible = false
        set(value) {
            field = value
            if (value) wakeSignal.complete(Unit)
        }

    companion object {
        private const val REPEAT_MS = 10 * 60_000L
        private const val IGNITION_OFF_MS = 15_000L
        /** Tempo máximo aguardando ignição com tela apagada (evita drenar bateria se o carro dorme ao lado do quarto). */
        private const val ECU_ASLEEP_BG_TIMEOUT_MS = 15 * 60_000L
        /** Janela para retomar a mesma viagem após microqueda de Bluetooth com o carro andando. */
        private const val TRIP_RESUME_WINDOW_MS = 2 * 60_000L
    }

    private class IgnitionTurnedOff : Exception()

    private val ctx: Context get() = app
    private val prefs = app.getSharedPreferences("obd", Context.MODE_PRIVATE)
    val db = HistoryDb(app)
    private val exporter = Exporter(app, db)
    private val tank = FuelTank(prefs)
    private val oil = com.obdfacil.app.data.OilTracker(prefs)

    private val _ui = MutableStateFlow(
        UiState(
            savedDevice = prefs.getString("device", null),
            savedDeviceName = prefs.getString("device_name", null),
            savedDeviceType = runCatching {
                AdapterType.valueOf(prefs.getString("device_type", null) ?: "")
            }.getOrDefault(AdapterType.CLASSIC_SPP),
            autoConnect = prefs.getBoolean("auto_connect", true),
            boardComputerMode = prefs.getBoolean("board_computer", true),
            carAudioTriggerAddress = prefs.getString("car_audio_addr", null),
            carAudioTriggerName = prefs.getString("car_audio_name", null),
            chargerTrigger = prefs.getBoolean("charger_trigger", false),
            backgroundWatch = prefs.getBoolean("bg_watch", false),
            vehicle = prefs.getString("vehicle", null) ?: "Peugeot 206 1.4 Flex 2008",
            themeMode = prefs.getInt("theme", 1),
            keepScreenOn = prefs.getBoolean("keep_screen", true),
        )
    )
    val ui: StateFlow<UiState> = _ui

    @Volatile private var client: ObdClient? = null
    @Volatile private var demo: DemoTransport? = null
    private var loop: Job? = null
    private var connectDebounceJob: Job? = null
    private var disconnectDebounceJob: Job? = null
    @Volatile private var wakeSignal = CompletableDeferred<Unit>()
    @Volatile private var manualHoldUntil = 0L

    private var tripId: Long? = null
    private var lastTripPauseTs: Long = 0L
    private var stats = TripStats()
    private var sampleCount = 0
    private var trimHighSince: Long? = null
    private var lastSummarySaved = 0L
    /** Última vez que cada alerta foi gravado no histórico, para não repetir. */
    private val lastLogged = mutableMapOf<String, Pair<Long, Level>>()
    private var lastSampleSaved = 0L
    private val activeKeys = mutableMapOf<String, Level>()
    private val dismissedCritical = mutableSetOf<String>()
    // Consumo
    private var throttleMin: Int? = null
    private var throttleReadings = 0
    private var lastFuelTs: Long? = null
    private var smoothLh: Double? = null
    private var smoothSpeed: Double? = null

    init {
        TechLog.init(app.filesDir)
        publishFuel()
        scope.launch(Dispatchers.IO) {
            runCatching { db.repairOpenTrips() }
            refreshHistory(hydrateLastScan = true)
            // Se o nome do adaptador salvo ainda não estiver gravado (migração da v1.8), tenta resolver dos pareados
            resolveSavedDeviceNameIfNeeded()
            if (_ui.value.backgroundWatch && _ui.value.savedDevice != null && hasBluetoothPermission()) {
                connectDefaultAdapter(reason = "vigia inicial", continuous = true)
            }
        }
    }

    // ---------- Permissões e Bluetooth ----------

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    private fun btAdapter(): BluetoothAdapter? =
        ctx.getSystemService(BluetoothManager::class.java)?.adapter

    @SuppressLint("MissingPermission")
    private fun resolveSavedDeviceNameIfNeeded() {
        val addr = _ui.value.savedDevice ?: return
        if (!_ui.value.savedDeviceName.isNullOrBlank() || !hasBluetoothPermission()) return
        val name = runCatching { btAdapter()?.getRemoteDevice(addr)?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        prefs.edit().putString("device_name", name).apply()
        _ui.update { it.copy(savedDeviceName = name) }
    }

    private fun isLikelyObdName(name: String): Boolean {
        val up = name.uppercase()
        return listOf("OBD", "ELM", "V-LINK", "VLINK", "ICAR", "KONNWEI", "VGATE", "CHX", "IOS-VLINK").any { up.contains(it) }
    }

    @SuppressLint("MissingPermission")
    fun loadPairedDevices() {
        if (!hasBluetoothPermission()) {
            _ui.update { it.copy(error = "Conceda a permissão de Dispositivos Próximos (Bluetooth) para acessar o adaptador.") }
            return
        }
        val adapter = btAdapter()
        if (adapter == null) { _ui.update { it.copy(error = "Este celular não tem Bluetooth.") }; return }
        if (!adapter.isEnabled) { _ui.update { it.copy(error = "Ligue o Bluetooth do celular e tente de novo.") }; return }
        val list = runCatching {
            adapter.bondedDevices.map { d ->
                val isAudio = runCatching {
                    d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
                }.getOrDefault(false)
                DeviceItem(d.name ?: "Sem nome", d.address, isAudioDevice = isAudio)
            }
        }.getOrDefault(emptyList())
            .sortedWith(compareByDescending<DeviceItem> { it.address == _ui.value.savedDevice }
                .thenByDescending { isLikelyObdName(it.name) }
                .thenBy { it.isAudioDevice })
        _ui.update {
            it.copy(
                devices = list,
                error = if (list.isEmpty())
                    "Nenhum aparelho pareado. Pareie o adaptador nas configurações de Bluetooth do celular (senha geralmente 1234 ou 0000)."
                else null
            )
        }
    }

    // ---------- Configuração do Adaptador Padrão e Computador de Bordo ----------

    @SuppressLint("MissingPermission")
    fun setDefaultAdapter(address: String, name: String? = null, type: AdapterType = AdapterType.CLASSIC_SPP) {
        val resolvedName = name?.takeIf { it.isNotBlank() }
            ?: (if (hasBluetoothPermission()) runCatching { btAdapter()?.getRemoteDevice(address)?.name }.getOrNull() else null)
            ?: "Adaptador OBD2"
        prefs.edit()
            .putString("device", address)
            .putString("device_name", resolvedName)
            .putString("device_type", type.name)
            .apply()
        _ui.update { it.copy(savedDevice = address, savedDeviceName = resolvedName, savedDeviceType = type) }
    }

    fun clearDefaultAdapter() {
        disconnect(manual = true)
        prefs.edit().remove("device").remove("device_name").remove("device_type").apply()
        _ui.update { it.copy(savedDevice = null, savedDeviceName = null, toast = "Adaptador padrão removido.") }
    }

    fun setAutoConnect(on: Boolean) {
        prefs.edit().putBoolean("auto_connect", on).apply()
        _ui.update { it.copy(autoConnect = on) }
        if (on && _ui.value.savedDevice != null && _ui.value.conn == ConnState.DISCONNECTED && appVisible) {
            connectDefaultAdapter(reason = "ligação automática ativada")
        }
    }

    fun setBoardComputerMode(on: Boolean) {
        prefs.edit().putBoolean("board_computer", on).apply()
        _ui.update { it.copy(boardComputerMode = on) }
    }

    fun setCarAudioTrigger(address: String?, name: String?) {
        prefs.edit().apply {
            if (address == null) { remove("car_audio_addr"); remove("car_audio_name") }
            else { putString("car_audio_addr", address); putString("car_audio_name", name ?: address) }
        }.apply()
        _ui.update { it.copy(carAudioTriggerAddress = address, carAudioTriggerName = name) }
    }

    fun setChargerTrigger(on: Boolean) {
        prefs.edit().putBoolean("charger_trigger", on).apply()
        _ui.update { it.copy(chargerTrigger = on) }
    }

    fun setBackgroundWatch(on: Boolean) {
        prefs.edit().putBoolean("bg_watch", on).apply()
        _ui.update { it.copy(backgroundWatch = on) }
        if (on && _ui.value.savedDevice != null && _ui.value.conn == ConnState.DISCONNECTED) {
            manualHoldUntil = 0L
            connectDefaultAdapter(reason = "vigia em segundo plano", continuous = true)
        } else if (!on && (_ui.value.conn == ConnState.WAITING_ADAPTER || _ui.value.conn == ConnState.RECONNECTING) && !appVisible) {
            disconnect(manual = false)
        }
    }

    // ---------- Gatilhos Automáticos (App aberta, Bluetooth ACL, Rádio do Carro, Carregador) ----------

    /** Chamado quando a MainActivity fica visível: liga direto ao MAC salvo sem exigir scan manual. */
    fun onAppForegrounded() {
        appVisible = true
        val s = _ui.value
        if (!s.autoConnect || s.savedDevice == null || s.conn != ConnState.DISCONNECTED) return
        if (System.currentTimeMillis() < manualHoldUntil) return
        if (!hasBluetoothPermission()) return
        val adapter = btAdapter() ?: return
        if (!adapter.isEnabled) return
        connectDefaultAdapter(reason = "abertura do app", continuous = s.backgroundWatch)
    }

    /**
     * Recebe eventos externos do sistema (`ACL_CONNECTED`, `STATE_ON`, `ACTION_POWER_CONNECTED`, `BOOT_COMPLETED`)
     * e aplica debounce de [BackoffPolicy.CONNECT_DEBOUNCE_MS] antes de abrir o socket RFCOMM.
     */
    fun onExternalConnectTrigger(source: String, deviceAddress: String? = null) {
        val s = _ui.value
        val saved = s.savedDevice ?: return
        if (!s.autoConnect && !s.backgroundWatch) return
        if (System.currentTimeMillis() < manualHoldUntil) return
        if (!hasBluetoothPermission()) return

        // Filtra eventos ACL: aceita o próprio MAC do adaptador OBD2 ou o áudio/multimídia configurado do carro
        if (deviceAddress != null) {
            val matchesObd = deviceAddress.equals(saved, ignoreCase = true)
            val matchesCarAudio = s.carAudioTriggerAddress != null &&
                deviceAddress.equals(s.carAudioTriggerAddress, ignoreCase = true)
            if (!matchesObd && !matchesCarAudio) return
        }

        disconnectDebounceJob?.cancel()
        // Se já está aguardando em backoff, acorda imediatamente a próxima tentativa
        if (s.conn == ConnState.WAITING_ADAPTER || s.conn == ConnState.RECONNECTING || s.conn == ConnState.ADAPTER_CONNECTED_ECU_ASLEEP) {
            wakeRetryNow()
            return
        }
        if (s.conn == ConnState.CONNECTED_ACTIVE) return

        connectDebounceJob?.cancel()
        connectDebounceJob = scope.launch {
            TechLog.add("Gatilho recebido ($source) · aguardando debounce de ${BackoffPolicy.CONNECT_DEBOUNCE_MS} ms")
            delay(BackoffPolicy.CONNECT_DEBOUNCE_MS)
            if (_ui.value.conn == ConnState.DISCONNECTED && System.currentTimeMillis() >= manualHoldUntil) {
                connectDefaultAdapter(reason = source, continuous = _ui.value.backgroundWatch)
            }
        }
    }

    /**
     * Recebe eventos de saída (`ACL_DISCONNECTED`, `STATE_OFF`, `ACTION_POWER_DISCONNECTED`)
     * com debounce de [BackoffPolicy.DISCONNECT_DEBOUNCE_MS] para ignorar oscilações na borda da garagem.
     */
    fun onExternalDisconnectTrigger(source: String, deviceAddress: String? = null) {
        val s = _ui.value
        if (s.conn == ConnState.DISCONNECTED || s.isDemo) return

        if (source == "bluetooth_off") {
            connectDebounceJob?.cancel()
            disconnect(manual = false, notice = "Bluetooth desligado · sessão encerrada.")
            return
        }

        val saved = s.savedDevice
        if (deviceAddress != null) {
            val matchesObd = saved != null && deviceAddress.equals(saved, ignoreCase = true)
            val matchesCarAudio = s.carAudioTriggerAddress != null &&
                deviceAddress.equals(s.carAudioTriggerAddress, ignoreCase = true)
            if (!matchesObd && !matchesCarAudio) return
        }

        connectDebounceJob?.cancel()
        disconnectDebounceJob?.cancel()
        disconnectDebounceJob = scope.launch {
            delay(BackoffPolicy.DISCONNECT_DEBOUNCE_MS)
            // Se a ECU já estava desligada (carro estacionado) e o Bluetooth do carro/adaptador desconectou, encerra limpo
            val cur = _ui.value
            if (cur.conn == ConnState.ADAPTER_CONNECTED_ECU_ASLEEP && !cur.backgroundWatch) {
                disconnect(manual = false, notice = "Fora do carro · computador de bordo em repouso.")
            } else if (cur.conn == ConnState.WAITING_ADAPTER && !cur.backgroundWatch && !appVisible) {
                disconnect(manual = false)
            }
        }
    }

    /** Acorda imediatamente qualquer espera de backoff (botão "Verificar agora" ou novo gatilho). */
    fun checkIgnitionNow() = wakeRetryNow()

    private fun wakeRetryNow() {
        val prev = wakeSignal
        wakeSignal = CompletableDeferred()
        prev.complete(Unit)
    }

    private suspend fun waitWithWakeSignal(ms: Long) {
        if (ms <= 0) return
        val sig = wakeSignal
        withTimeoutOrNull(ms) { sig.await() }
        if (wakeSignal.isCompleted) wakeSignal = CompletableDeferred()
    }

    // ---------- Ligação e Máquina de Estados Resiliente ----------

    @SuppressLint("MissingPermission")
    fun connect(address: String, name: String? = null, isAuto: Boolean = false) {
        if (!hasBluetoothPermission()) {
            _ui.update { it.copy(error = "Sem a permissão de Bluetooth o app não consegue falar com o adaptador.") }
            return
        }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            _ui.update { it.copy(error = "Endereço Bluetooth inválido: $address") }
            return
        }
        val adapter = btAdapter()
        if (adapter == null || !adapter.isEnabled) {
            if (!isAuto) _ui.update { it.copy(error = "Ligue o Bluetooth do celular e tente de novo.") }
            return
        }
        manualHoldUntil = 0L
        setDefaultAdapter(address, name)
        startManagedLoop(
            targetAddress = address,
            targetName = _ui.value.savedDeviceName ?: address,
            isDemo = false,
            continuousWatch = _ui.value.backgroundWatch,
            triggerReason = if (isAuto) "automático" else "manual",
        )
    }

    fun connectDefaultAdapter(reason: String = "manual", continuous: Boolean = _ui.value.backgroundWatch) {
        val address = _ui.value.savedDevice ?: run {
            if (reason == "manual") _ui.update { it.copy(error = "Escolha primeiro o seu adaptador OBD2 na lista.") }
            return
        }
        if (reason == "manual") manualHoldUntil = 0L
        if (!hasBluetoothPermission()) {
            if (reason == "manual") _ui.update { it.copy(error = "Permita o acesso a Dispositivos Próximos (Bluetooth).") }
            return
        }
        val adapter = btAdapter()
        if (adapter == null || !adapter.isEnabled) {
            if (reason == "manual") _ui.update { it.copy(error = "Ligue o Bluetooth do celular para conectar.") }
            return
        }
        startManagedLoop(
            targetAddress = address,
            targetName = _ui.value.savedDeviceName ?: address,
            isDemo = false,
            continuousWatch = continuous,
            triggerReason = reason,
        )
    }

    fun connectDemo() {
        manualHoldUntil = 0L
        startManagedLoop(
            targetAddress = null,
            targetName = "Modo demonstração",
            isDemo = true,
            continuousWatch = false,
            triggerReason = "demo",
        )
    }

    @SuppressLint("MissingPermission")
    private fun startManagedLoop(
        targetAddress: String?,
        targetName: String,
        isDemo: Boolean,
        continuousWatch: Boolean,
        triggerReason: String,
    ) {
        stopActiveLoopOnly()
        wakeSignal = CompletableDeferred()
        TechLog.newSession(if (isDemo) "Modo demonstração" else "Adaptador $targetName ($triggerReason)")

        _ui.update {
            it.copy(
                conn = ConnState.WAITING_ADAPTER,
                connStep = if (isDemo) "Iniciando demonstração…" else "Conectando a $targetName…",
                retryAttempt = 0,
                nextRetrySec = null,
                error = null,
                notice = null,
                isDemo = isDemo,
            )
        }
        if (!isDemo) ObdService.start(ctx)

        loop = scope.launch(Dispatchers.IO) {
            var attempt = 0
            var hadAdapterConnection = false
            var lastKnownEcuAsleep = false

            try {
                while (currentCoroutineContext().isActive) {
                    val c = if (isDemo) {
                        val t = DemoTransport().also {
                            demo = it
                            it.simulateOverheat = _ui.value.demoOverheat
                            it.simulateLowBattery = _ui.value.demoLowBattery
                            it.simulateIgnitionOff = _ui.value.demoIgnitionOff
                        }
                        ObdClient(LoggingTransport(t))
                    } else {
                        val adapter = btAdapter()
                        if (adapter == null || !adapter.isEnabled) {
                            throw IllegalStateException("Bluetooth desligado.")
                        }
                        val device = adapter.getRemoteDevice(targetAddress!!)
                        ObdClient(LoggingTransport(BluetoothTransport(adapter, device)))
                    }
                    client = c

                    val connectingState = if (hadAdapterConnection) ConnState.RECONNECTING else ConnState.WAITING_ADAPTER
                    _ui.update {
                        it.copy(
                            conn = connectingState,
                            connStep = if (attempt == 0) "Conectando a $targetName…"
                            else "Tentativa ${attempt + 1} · conectando a $targetName…",
                            retryAttempt = attempt,
                            nextRetrySec = null,
                        )
                    }

                    try {
                        c.connectAdapter()
                        // Resolve e guarda o nome amigável do adaptador se ainda não havia
                        if (!isDemo && targetAddress != null && _ui.value.savedDeviceName.isNullOrBlank()) {
                            runCatching { btAdapter()?.getRemoteDevice(targetAddress)?.name }.getOrNull()
                                ?.takeIf { it.isNotBlank() }?.let { setDefaultAdapter(targetAddress, it) }
                        }
                        hadAdapterConnection = true
                        attempt = 0
                        if (!isDemo) ObdService.start(ctx)

                        // Executa o ciclo de vida ECU (Adormecida <-> Ativa) enquanto o socket Bluetooth estiver vivo
                        lastKnownEcuAsleep = runEcuLifecycle(c, isDemo)
                    } catch (e: CancellationException) {
                        c.close()
                        throw e
                    } catch (e: IgnitionTurnedOff) {
                        // Usado apenas quando o Modo Computador de Bordo está desativado pelo usuário
                        endTrip()
                        c.close()
                        client = null
                        ObdService.stop(ctx)
                        _ui.update {
                            it.copy(
                                conn = ConnState.DISCONNECTED, connStep = "", retryAttempt = 0, nextRetrySec = null,
                                error = null, notice = "Ignição desligada. A viagem foi salva no Histórico.",
                                live = LiveData(), recent = emptyList(), alerts = emptyList(), overall = Level.OK,
                            )
                        }
                        publishFuel()
                        return@launch
                    } catch (e: Exception) {
                        c.close()
                        client = null
                        TechLog.add("Queda/falha de transporte: ${e.message}")

                        // Se a ignição JÁ estava desligada (viagem salva) e o adaptador saiu de alcance:
                        // o motorista saiu do carro -> faz apenas 1 confirmação rápida após debounce e encerra sem gastar bateria!
                        if (lastKnownEcuAsleep && !isDemo) {
                            _ui.update {
                                it.copy(
                                    conn = ConnState.RECONNECTING,
                                    connStep = "Adaptador fora de alcance · confirmando saída do carro…",
                                    nextRetrySec = (BackoffPolicy.DISCONNECT_DEBOUNCE_MS / 1000).toInt(),
                                )
                            }
                            waitWithWakeSignal(BackoffPolicy.DISCONNECT_DEBOUNCE_MS)
                            lastKnownEcuAsleep = false
                            if (!_ui.value.backgroundWatch) {
                                endTrip()
                                ObdService.stop(ctx)
                                _ui.update {
                                    it.copy(
                                        conn = ConnState.DISCONNECTED, connStep = "", retryAttempt = 0, nextRetrySec = null,
                                        error = null, notice = "Fora do carro · sessão encerrada com segurança.",
                                        live = LiveData(), recent = emptyList(), alerts = emptyList(), overall = Level.OK,
                                    )
                                }
                                publishFuel()
                                return@launch
                            }
                        }

                        // Se estava em viagem ativa, guarda checkpoint e marca pausa para retomar se voltar logo
                        pauseOrCheckpointTrip()

                        val watch = continuousWatch || _ui.value.backgroundWatch
                        val shouldRetry = !isDemo && btAdapter()?.isEnabled == true && (
                            (hadAdapterConnection && attempt < BackoffPolicy.MAX_RECONNECT_ATTEMPTS) ||
                                watch ||
                                (appVisible && _ui.value.autoConnect) ||
                                (triggerReason != "manual" && attempt < BackoffPolicy.MAX_TRIGGER_ATTEMPTS)
                            )

                        if (!shouldRetry) {
                            endTrip()
                            ObdService.stop(ctx)
                            val showErr = triggerReason == "manual" && !hadAdapterConnection
                            _ui.update {
                                it.copy(
                                    conn = ConnState.DISCONNECTED,
                                    connStep = "",
                                    retryAttempt = 0,
                                    nextRetrySec = null,
                                    error = if (showErr) (e.message ?: "Não foi possível conectar ao adaptador.") else null,
                                    notice = if (!showErr && hadAdapterConnection) "Conexão encerrada. Viagem salva no Histórico." else it.notice,
                                    live = LiveData(), recent = emptyList(), alerts = emptyList(), overall = Level.OK,
                                )
                            }
                            publishFuel()
                            return@launch
                        }

                        val delayMs = if (hadAdapterConnection) {
                            BackoffPolicy.reconnectDelayMs(attempt)
                        } else {
                            BackoffPolicy.waitingAdapterDelayMs(attempt, watch)
                        }
                        attempt++
                        val sec = (delayMs / 1000).toInt().coerceAtLeast(1)
                        _ui.update {
                            it.copy(
                                conn = if (hadAdapterConnection) ConnState.RECONNECTING else ConnState.WAITING_ADAPTER,
                                connStep = if (hadAdapterConnection)
                                    "Sinal perdido · reconectando em ${sec}s (tentativa $attempt)…"
                                else
                                    "Aguardando $targetName no alcance · nova tentativa em ${sec}s…",
                                retryAttempt = attempt,
                                nextRetrySec = sec,
                                error = null,
                            )
                        }
                        waitWithWakeSignal(delayMs)
                    }
                }
            } finally {
                runCatching { client?.close() }
                client = null
            }
        }
    }

    /**
     * Ciclo interno enquanto o socket Bluetooth com o ELM327 está aberto:
     * alterna sem fechar o socket entre `ADAPTER_CONNECTED_ECU_ASLEEP` (chave desligada) e `CONNECTED_ACTIVE` (motor/chave ligada).
     * Retorna `true` na última flag conhecida caso estivesse em espera de ignição quando o socket caiu.
     */
    private suspend fun runEcuLifecycle(c: ObdClient, isDemo: Boolean): Boolean {
        var inAsleepState = false
        while (currentCoroutineContext().isActive) {
            _ui.update {
                it.copy(
                    connStep = "Conversando com a central do carro…",
                    adapter = c.adapterVersion,
                    nextRetrySec = null,
                )
            }

            if (!c.tryWakeEcu(probeTimeoutMs = 7000)) {
                inAsleepState = true
                val wokeUp = awaitEcuWakeLoop(c, isDemo)
                if (!wokeUp) {
                    // Atingiu timeout de 15 min estacionado em segundo plano: entra em repouso para poupar bateria
                    endTrip()
                    c.close()
                    client = null
                    if (!_ui.value.backgroundWatch) ObdService.stop(ctx)
                    _ui.update {
                        it.copy(
                            conn = ConnState.DISCONNECTED, connStep = "", retryAttempt = 0, nextRetrySec = null,
                            notice = "Carro estacionado · conexão em repouso para poupar bateria.",
                            live = LiveData(), recent = emptyList(), alerts = emptyList(), overall = Level.OK,
                        )
                    }
                    publishFuel()
                    return true
                }
            }

            // ECU acordou!
            inAsleepState = false
            TechLog.info = "OBD Fácil ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n" +
                "Veículo: ${_ui.value.vehicle}\nAdaptador: ${c.adapterVersion} · Protocolo: ${c.protocolName} (${c.protocolNumber})\n" +
                "PIDs suportados: ${c.supported.sorted().joinToString(" ") { "%02X".format(it) }}"

            _ui.update {
                it.copy(
                    conn = ConnState.CONNECTED_ACTIVE,
                    protocol = c.protocolName,
                    adapter = c.adapterVersion,
                    supportedCount = c.supported.size,
                    connStep = "",
                    retryAttempt = 0,
                    nextRetrySec = null,
                    error = null,
                    notice = null,
                )
            }
            throttleMin = null; throttleReadings = 0
            if (!isDemo) resumeOrBeginTrip() else {
                synchronized(stateLock) {
                    stats = TripStats(); lastFuelTs = null; smoothLh = null; smoothSpeed = null
                }
            }
            scanDtcsInternal(c)

            // Executa leitura em tempo real até a ignição desligar ou o socket cair
            val exitReason = pollLoop(c)
            if (exitReason == PollExit.IGNITION_OFF) {
                endTrip()
                if (!_ui.value.boardComputerMode) throw IgnitionTurnedOff()
                c.markEcuAsleep()
                synchronized(stateLock) {
                    activeKeys.clear(); dismissedCritical.clear(); trimHighSince = null
                    lastFuelTs = null; smoothLh = null; smoothSpeed = null
                }
                val restingV = runCatching { c.readAdapterVoltage() }.getOrNull()
                _ui.update {
                    it.copy(
                        conn = ConnState.ADAPTER_CONNECTED_ECU_ASLEEP,
                        connStep = "Ignição desligada · aguardando nova partida",
                        notice = "Viagem salva no Histórico. Aguardando ligar a chave novamente.",
                        live = LiveData(voltage = restingV),
                        recent = emptyList(),
                        alerts = emptyList(),
                        overall = Level.OK,
                        tripStartTs = null,
                        tripKm = 0.0,
                    )
                }
                publishFuel()
                inAsleepState = true
            }
        }
        return inAsleepState
    }

    /**
     * Mantém o socket aberto com o adaptador ELM327 (12V permanente) enquanto a ECU está adormecida,
     * sondando com backoff progressivo até a ignição ligar (`true`) ou atingir repouso prolongado (`false`).
     */
    private suspend fun awaitEcuWakeLoop(c: ObdClient, isDemo: Boolean): Boolean {
        var wakeAttempt = 0
        var asleepBackgroundSince: Long? = null
        var lastVoltage: Double? = null

        while (currentCoroutineContext().isActive) {
            val restingVoltage = c.readAdapterVoltage() // Lança IOException se o adaptador sair do alcance
            val restingLive = LiveData(voltage = restingVoltage)
            val restingAlerts = HealthAnalyzer.analyze(restingLive, emptyList())
            val voltageJump = restingVoltage != null && (
                restingVoltage >= 13.3 || (lastVoltage != null && restingVoltage - lastVoltage!! >= 0.5)
                )
            lastVoltage = restingVoltage

            // Se o alternador acabou de entrar (>= 13.3V), acorda na hora sem esperar o backoff!
            if (voltageJump && c.tryWakeEcu(probeTimeoutMs = 6000)) return true

            val now = System.currentTimeMillis()
            if (appVisible || isDemo) {
                asleepBackgroundSince = null
            } else {
                val since = asleepBackgroundSince ?: now.also { asleepBackgroundSince = it }
                if (now - since >= ECU_ASLEEP_BG_TIMEOUT_MS) {
                    TechLog.add("ECU inativa por 15 min em segundo plano · encerrando para poupar bateria")
                    return false
                }
            }

            val delayMs = BackoffPolicy.ecuAsleepDelayMs(wakeAttempt, appVisible)
            val sec = (delayMs / 1000).toInt().coerceAtLeast(1)
            _ui.update {
                it.copy(
                    conn = ConnState.ADAPTER_CONNECTED_ECU_ASLEEP,
                    adapter = c.adapterVersion,
                    connStep = "Adaptador conectado · aguardando ligar a ignição (próxima checagem em ${sec}s)",
                    retryAttempt = wakeAttempt,
                    nextRetrySec = sec,
                    live = restingLive,
                    alerts = restingAlerts,
                    overall = HealthAnalyzer.overall(restingAlerts),
                )
            }
            publishFuel()

            waitWithWakeSignal(delayMs)
            wakeAttempt++
            if (c.tryWakeEcu(probeTimeoutMs = 6000)) return true
        }
        return false
    }

    private enum class PollExit { IGNITION_OFF }

    private fun stopActiveLoopOnly() {
        connectDebounceJob?.cancel(); connectDebounceJob = null
        disconnectDebounceJob?.cancel(); disconnectDebounceJob = null
        loop?.cancel(); loop = null
        runCatching { client?.close() }; client = null
    }

    fun disconnect(manual: Boolean = true, notice: String? = null) {
        if (manual) {
            manualHoldUntil = System.currentTimeMillis() + BackoffPolicy.MANUAL_HOLD_MS
        }
        ObdService.stop(ctx)
        stopActiveLoopOnly()
        endTrip()
        synchronized(stateLock) {
            activeKeys.clear(); dismissedCritical.clear(); trimHighSince = null
        }
        _ui.update {
            it.copy(
                conn = ConnState.DISCONNECTED,
                live = LiveData(),
                recent = emptyList(),
                alerts = emptyList(),
                overall = Level.OK,
                connStep = "",
                retryAttempt = 0,
                nextRetrySec = null,
                notice = notice,
                tripStartTs = null,
                tripKm = 0.0,
            )
        }
        publishFuel()
    }

    // Rápidos: o que o cálculo de consumo precisa a cada leitura. Lentos: o que muda devagar.
    private val fast = listOf(Pid.RPM, Pid.SPEED, Pid.MAP, Pid.THROTTLE)
    private val slow = listOf(
        Pid.COOLANT, Pid.FUEL_STATUS, Pid.LOAD, Pid.INTAKE, Pid.SHORT_TRIM, Pid.LONG_TRIM,
        Pid.TIMING, Pid.STATUS, Pid.MODULE_VOLTAGE
    )

    private suspend fun pollLoop(c: ObdClient): PollExit {
        var cycle = 0
        var failures = 0
        var live = LiveData()
        while (currentCoroutineContext().isActive) {
            try {
                val pids = if (cycle % 3 == 0) fast + slow else fast
                live = c.read(pids, live, includeVoltage = cycle % 3 == 0)
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (++failures >= 3) throw IOException("A comunicação com o adaptador caiu.", e)
                delay(400); continue
            }
            // Ignição desligada: a central para de responder, mas o adaptador continua ligado na bateria
            if (System.currentTimeMillis() - c.lastEcuResponse > IGNITION_OFF_MS) {
                // Confirma se o adaptador ainda está conectado no Bluetooth (lança IOException se saiu do carro)
                c.readAdapterVoltage()
                return PollExit.IGNITION_OFF
            }
            cycle++
            onNewData(live)
            delay(150)
        }
        return PollExit.IGNITION_OFF
    }

    private fun onNewData(raw: LiveData) {
        val d: LiveData
        val currentAlerts: List<Alert>
        val distKm: Double
        synchronized(stateLock) {
            d = withFuelLocked(raw)
            stats.add(d)
            distKm = stats.distanceKm
            tripId?.let { id ->
                if (d.timestamp - lastSampleSaved >= 2000) {
                    db.addSample(id, d); lastSampleSaved = d.timestamp; sampleCount++
                }
                // Guarda o resumo a cada 30 s: se o app for fechado de repente, a viagem não se perde
                if (d.timestamp - lastSummarySaved >= 30_000 && sampleCount >= 5) {
                    db.finishTrip(id, stats, d.timestamp); lastSummarySaved = d.timestamp
                    tank.save(); TechLog.save()
                }
            }
            // Conta há quanto tempo a correção da mistura está fora do normal
            val trimActive = _ui.value.alerts.any { it.key == "trim" }
            val trimLimit = if (trimActive) HealthAnalyzer.TRIM_RELEASE else HealthAnalyzer.TRIM_LIMIT
            trimHighSince = if (HealthAnalyzer.trimOutOfRange(d, trimLimit)) (trimHighSince ?: d.timestamp) else null
            val trimHighFor = trimHighSince?.let { d.timestamp - it } ?: 0L
            currentAlerts = (HealthAnalyzer.analyze(d, _ui.value.stored + _ui.value.pending, trimHighFor, trimLimit) +
                listOfNotNull(fuelAlertLocked())).sortedByDescending { it.level.ordinal }
            handleAlertsLocked(currentAlerts)
        }
        _ui.update { s ->
            val cutoff = d.timestamp - 120_000
            s.copy(
                live = d,
                alerts = currentAlerts,
                overall = HealthAnalyzer.overall(currentAlerts),
                recent = (s.recent + d).filter { it.timestamp >= cutoff },
                tripKm = distKm,
            )
        }
        publishFuel()
    }

    // ---------- Consumo ----------

    /** Calcula o consumo desta leitura e desconta do tanque (chamado sob stateLock). */
    private fun withFuelLocked(d: LiveData): LiveData {
        d.throttlePct?.let { t -> throttleMin = minOf(throttleMin ?: t, t); throttleReadings++ }
        val closedMax = if (throttleReadings >= 5) throttleMin?.plus(2) else null
        val lh = FuelModel.litersPerHour(d, tank.fuelType, tank.calibration, closedMax)
        val out = d.copy(fuelLh = lh)
        val prev = lastFuelTs
        lastFuelTs = d.timestamp
        if (prev != null && lh != null && !_ui.value.isDemo) {
            val gap = d.timestamp - prev
            if (gap in 1..10_000) tank.consume(lh * gap / 3_600_000.0, (d.speedKmh ?: 0) * gap / 3_600_000.0)
        }
        if (lh != null) smoothLh = smoothLh?.let { it + (lh - it) * 0.4 } ?: lh
        d.speedKmh?.let { v -> smoothSpeed = smoothSpeed?.let { it + (v - it) * 0.4 } ?: v.toDouble() }
        return out
    }

    private fun fuelAlertLocked(): Alert? {
        val l = tank.litersInTank ?: return null
        if (l >= 6.0) return null
        val km = _ui.value.fuel.refKmL?.let { " (uns ${"%.0f".format(it * l)} km)" } ?: ""
        return Alert(
            "fuel", Level.WARNING, "Combustível na reserva",
            "Pela estimativa do app restam cerca de ${"%.0f".format(l)} litros$km.",
            "Abasteça assim que puder. Rodar na reserva pode puxar sujeira do fundo do tanque para a bomba."
        )
    }

    private fun publishFuel() {
        val s0 = _ui.value
        val live = s0.live
        val active = s0.conn == ConnState.CONNECTED_ACTIVE
        val (sLh, sSpd, fuelSpent, dist) = synchronized(stateLock) {
            Quad(smoothLh, smoothSpeed, stats.fuelL, stats.distanceKm)
        }
        val cut = active && live.fuelLh == 0.0 && (live.rpm ?: 0) > 400
        val tankSnap = synchronized(stateLock) {
            TankSnap(tank.litersInTank, tank.capacityL, tank.fuelType, tank.calibration, tank.estimatedOdometer)
        }
        _ui.update { s ->
            s.copy(
                fuel = s.fuel.copy(
                    instantLh = if (active) sLh else null,
                    instantKmL = if (active) FuelModel.kmPerLiter(sSpd, sLh) else null,
                    fuelCut = cut,
                    tripFuelL = fuelSpent,
                    tripKmL = if (fuelSpent > 0.1 && dist > 0.3) dist / fuelSpent else null,
                    tankL = tankSnap.liters,
                    capacityL = tankSnap.capacity,
                    fuelType = tankSnap.type,
                    calibration = tankSnap.cal,
                ),
                estimatedOdometer = tankSnap.odometer,
            )
        }
        publishOil()
    }

    private data class Quad(val lh: Double?, val spd: Double?, val fuelL: Double, val dist: Double)
    private data class TankSnap(val liters: Double?, val capacity: Double, val type: FuelType, val cal: Double, val odometer: Double?)

    private fun publishOil() {
        val odo = synchronized(stateLock) { tank.estimatedOdometer }
        val plan = oil.last?.let { com.obdfacil.app.data.OilPlan.of(it, odo) }
        _ui.update { it.copy(oilPlan = plan, oilHistory = oil.history) }
    }

    /** Registra uma troca de óleo. Se a km informada é a atual (ou a mais recente conhecida), atualiza o odômetro. */
    fun registerOilChange(
        km: Double, oilType: String, intervalKm: Int, months: Int, filter: Boolean,
        airFilter: Boolean = false, fuelFilter: Boolean = false, ts: Long = System.currentTimeMillis()
    ) {
        oil.add(com.obdfacil.app.data.OilChange(ts, km, oilType.trim(), intervalKm, months, filter, airFilter, fuelFilter))
        prefs.edit().putString("oil_type_last", oilType.trim()).putInt("oil_interval_last", intervalKm)
            .putInt("oil_months_last", months).apply()
        synchronized(stateLock) {
            val est = tank.estimatedOdometer
            if (est == null || km >= est - 50) tank.setOdometer(km)
        }
        publishFuel()
        _ui.update { it.copy(toast = "Troca de óleo registrada. Próxima aos ${com.obdfacil.app.ui.components.brKm(km + intervalKm)} km.") }
    }

    fun deleteOilChange(ts: Long) { oil.delete(ts); publishOil() }

    fun lastOilType(): String = prefs.getString("oil_type_last", null) ?: ""
    fun lastOilInterval(): Int = prefs.getInt("oil_interval_last", 5000)
    fun lastOilMonths(): Int = prefs.getInt("oil_months_last", 6)

    /** Consumo médio estimado das últimas viagens (até ~300 km), usado para a autonomia. */
    private fun referenceKmPerL(trips: List<Trip>): Double? {
        var km = 0.0; var l = 0.0
        for (t in trips) {
            val f = t.fuelL ?: continue
            if (f <= 0.05) continue
            km += t.distanceKm; l += f
            if (km >= 300) break
        }
        return if (km >= 5 && l > 0) km / l else null
    }

    fun refuel(
        liters: Double, pricePerL: Double?, total: Double?, full: Boolean, levelBefore: Double?,
        odometer: Double? = null, fuelType: FuelType = _ui.value.fuel.fuelType
    ) {
        scope.launch(Dispatchers.IO) {
            pricePerL?.let { prefs.edit().putFloat("price_${fuelType.name}", it.toFloat()).apply() }
            val r = synchronized(stateLock) {
                tank.fuelType = fuelType
                tank.refuel(liters, full, levelBefore, odometer, _ui.value.fuel.refKmL)
            }
            db.addRefuel(liters, pricePerL, total, full, fuelType.label, r.realKmPerL, odometer)
            val msg = when {
                r.realKmPerL != null && r.calibrated -> "Abastecimento salvo. Consumo real deste tanque: ${"%.1f".format(r.realKmPerL)} km/l. O cálculo foi ajustado."
                r.realKmPerL != null -> "Abastecimento salvo. Consumo real deste tanque: ${"%.1f".format(r.realKmPerL)} km/l."
                full -> "Abastecimento salvo. Tanque cheio: a partir de agora o app mede o consumo real."
                else -> "Abastecimento salvo."
            }
            _ui.update { it.copy(toast = msg) }
            publishFuel(); refreshHistory()
        }
    }

    fun deleteRefuel(id: Long) = scope.launch(Dispatchers.IO) { db.deleteRefuel(id); refreshHistory() }

    fun setOdometer(km: Double) {
        synchronized(stateLock) { tank.setOdometer(km) }
        publishFuel()
        _ui.update { it.copy(toast = "Quilometragem atualizada.") }
    }

    /** Último preço pago por litro de cada combustível (para a comparação etanol x gasolina). */
    fun lastPrice(f: FuelType): Double? = prefs.getFloat("price_${f.name}", -1f).takeIf { it > 0 }?.toDouble()

    fun setTankLevel(fraction: Double) { synchronized(stateLock) { tank.setLevel(fraction) }; publishFuel() }

    fun setFuelType(f: FuelType) { synchronized(stateLock) { tank.fuelType = f }; publishFuel() }

    fun setTankCapacity(l: Double) { synchronized(stateLock) { tank.capacityL = l }; publishFuel() }

    /** Ajusta o cálculo para bater com o consumo real que o usuário conhece. */
    fun calibrateWithKnownKmL(real: Double) {
        val est = _ui.value.fuel.refKmL
        val msg = if (est == null) "Rode pelo menos 5 km com o app conectado antes de calibrar." else {
            synchronized(stateLock) { tank.calibrateTo(real, est) }
            publishFuel()
            "Pronto! As próximas leituras usam ${"%.1f".format(real)} km/l como referência."
        }
        _ui.update { it.copy(toast = msg) }
    }

    fun resetFuel() { synchronized(stateLock) { tank.reset() }; publishFuel() }

    /**
     * Grava e avisa só quando um alerta é novo, quando piora, ou depois de 10 minutos (chamado sob stateLock).
     */
    private fun handleAlertsLocked(alerts: List<Alert>) {
        val nowTs = System.currentTimeMillis()
        val now = alerts.filter { it.level >= Level.WARNING }.associateBy { it.key }
        for ((key, a) in now) {
            val last = lastLogged[key]
            val isNews = last == null || a.level > last.second || nowTs - last.first >= REPEAT_MS
            if (isNews) {
                lastLogged[key] = nowTs to a.level
                if (!_ui.value.isDemo) { db.addEvent(tripId, a); stats.alerts++ }
                if (a.level == Level.CRITICAL && key !in dismissedCritical) {
                    vibrate()
                    _ui.update { it.copy(popup = a) }
                    if (!appVisible && !_ui.value.isDemo) ObdService.notifyCritical(ctx, a)
                } else if (a.level == Level.WARNING) vibrate(short = true)
            }
            activeKeys[key] = a.level
        }
        activeKeys.keys.filter { it !in now }.toList().forEach { activeKeys.remove(it) }
        dismissedCritical.removeAll { k -> lastLogged[k]?.let { nowTs - it.first >= REPEAT_MS } ?: true }
    }

    fun dismissPopup() {
        synchronized(stateLock) {
            _ui.value.popup?.let { dismissedCritical += it.key }
        }
        _ui.update { it.copy(popup = null) }
    }

    private fun vibrate(short: Boolean = false) {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
            ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else ctx.getSystemService(Vibrator::class.java)
        val effect = if (short) VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE)
        else VibrationEffect.createWaveform(longArrayOf(0, 500, 200, 500, 200, 800), -1)
        runCatching { v?.vibrate(effect) }
    }

    // ---------- Falhas ----------

    fun scanDtcs() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) { scanDtcsInternal(c) }
    }

    private suspend fun scanDtcsInternal(c: ObdClient) {
        _ui.update { it.copy(scanning = true) }
        try {
            val r = c.readDtcs()
            if (!_ui.value.isDemo) db.addScan(r.milOn, r.stored, r.pending)
            _ui.update {
                it.copy(
                    stored = r.stored.map(DtcDatabase::lookup),
                    pending = r.pending.map(DtcDatabase::lookup),
                    milOn = r.milOn,
                    milDistanceKm = r.milDistanceKm,
                    lastScanTs = System.currentTimeMillis(),
                    scanning = false,
                )
            }
            refreshHistory()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update { it.copy(scanning = false, toast = e.message ?: "Não foi possível ler as falhas agora.") }
        }
    }

    fun clearDtcs() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val ok = runCatching { c.clearDtcs() }.getOrDefault(false)
            _ui.update {
                it.copy(
                    toast = if (ok) "Códigos apagados. Se o problema continuar, eles voltam."
                    else "O carro não aceitou apagar. Tente com o motor desligado e a ignição ligada."
                )
            }
            delay(800)
            scanDtcsInternal(c)
        }
    }

    // ---------- Viagens / histórico ----------

    private fun resumeOrBeginTrip() {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            if (tripId != null && lastTripPauseTs > 0 && now - lastTripPauseTs <= TRIP_RESUME_WINDOW_MS) {
                // Retoma a mesma viagem sem fragmentar no histórico após microqueda de Bluetooth
                lastTripPauseTs = 0L
                lastFuelTs = null; smoothLh = null; smoothSpeed = null
                return
            }
        }
        endTrip()
        synchronized(stateLock) {
            stats = TripStats(); sampleCount = 0; lastSampleSaved = 0; lastSummarySaved = 0; lastLogged.clear()
            lastFuelTs = null; smoothLh = null; smoothSpeed = null; lastTripPauseTs = 0L
            tripId = db.startTrip(now)
        }
        _ui.update { it.copy(tripStartTs = now) }
    }

    private fun pauseOrCheckpointTrip() {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            val id = tripId ?: return
            lastTripPauseTs = now
            if (sampleCount >= 5) db.finishTrip(id, stats, now)
            tank.save(); TechLog.save()
        }
    }

    private fun endTrip() {
        var changed = false
        synchronized(stateLock) {
            val id = tripId ?: return
            tripId = null
            lastTripPauseTs = 0L
            if (sampleCount < 5) db.deleteTrip(id) else db.finishTrip(id, stats, System.currentTimeMillis())
            tank.save(); TechLog.save()
            changed = true
        }
        if (changed) refreshHistory()
    }

    fun refreshHistory(hydrateLastScan: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val activeId = synchronized(stateLock) { tripId }
            val trips = db.trips().filter { it.endTs != null && it.id != activeId }
            val scans = db.scans()
            val refKmL = referenceKmPerL(trips)
            _ui.update { s ->
                val latest = if (hydrateLastScan && s.lastScanTs == null) scans.firstOrNull() else null
                s.copy(
                    trips = trips,
                    scans = scans,
                    events = db.events(),
                    stored = latest?.codes?.map(DtcDatabase::lookup) ?: s.stored,
                    pending = latest?.pending?.map(DtcDatabase::lookup) ?: s.pending,
                    milOn = latest?.milOn ?: s.milOn,
                    lastScanTs = latest?.ts ?: s.lastScanTs,
                    fuel = s.fuel.copy(refuels = db.refuels(), refKmL = refKmL),
                )
            }
        }
    }

    fun deleteTrip(id: Long) = scope.launch(Dispatchers.IO) { db.deleteTrip(id); refreshHistory() }

    fun clearHistory() = scope.launch(Dispatchers.IO) {
        db.clearAll()
        synchronized(stateLock) { tank.reset() }
        publishFuel()
        refreshHistory()
    }

    fun samples(tripId: Long) = db.samples(tripId)
    fun tripEvents(tripId: Long) = db.events(tripId)

    fun exportTechLog() = export { exporter.techLog(TechLog.dump()) }
    fun exportPdf() = export { exporter.reportPdf(_ui.value.vehicle) }
    fun exportCsv() = export { exporter.summaryCsv() }
    fun exportTrip(t: Trip) = export { exporter.tripCsv(t) }

    private fun export(block: () -> java.io.File) {
        scope.launch {
            val f = runCatching { withContext(Dispatchers.IO) { block() } }.getOrNull()
            if (f == null) _ui.update { it.copy(toast = "Não foi possível gerar o arquivo.") } else exporter.share(f)
        }
    }

    // ---------- Ajustes ----------

    fun setVehicle(name: String) { prefs.edit().putString("vehicle", name).apply(); _ui.update { it.copy(vehicle = name) } }
    fun setDemoOverheat(on: Boolean) { demo?.simulateOverheat = on; _ui.update { it.copy(demoOverheat = on) } }
    fun setDemoLowBattery(on: Boolean) { demo?.simulateLowBattery = on; _ui.update { it.copy(demoLowBattery = on) } }
    fun setDemoIgnitionOff(on: Boolean) {
        demo?.simulateIgnitionOff = on
        _ui.update { it.copy(demoIgnitionOff = on) }
        if (!on) wakeRetryNow()
    }
    fun setTheme(mode: Int) { prefs.edit().putInt("theme", mode).apply(); _ui.update { it.copy(themeMode = mode) } }
    fun setKeepScreenOn(on: Boolean) { prefs.edit().putBoolean("keep_screen", on).apply(); _ui.update { it.copy(keepScreenOn = on) } }
    fun consumeToast() = _ui.update { it.copy(toast = null) }
    fun showError(msg: String) = _ui.update { it.copy(error = msg) }
    fun clearError() = _ui.update { it.copy(error = null) }
}
