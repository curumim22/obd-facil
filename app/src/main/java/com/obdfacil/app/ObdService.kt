package com.obdfacil.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.obdfacil.app.analysis.Alert
import com.obdfacil.app.analysis.Level
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Mantém o Computador de Bordo funcionando com a tela apagada ou com outro app aberto
 * (ex.: Waze / Maps), exibindo o estado real (ligado, aguardando ignição ou reconectando).
 */
class ObdService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var collectorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = (application as ObdApp).session
        when (intent?.action) {
            ACTION_STOP -> {
                session.disconnect(manual = true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PROBE_NOW -> {
                session.checkIgnitionNow()
            }
        }

        // Android 14+ exige BLUETOOTH_CONNECT concedida para foregroundServiceType="connectedDevice"
        if (!session.hasBluetoothPermission()) {
            stopSelf()
            return START_NOT_STICKY
        }

        val first = build(session.ui.value)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(ONGOING_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(ONGOING_ID, first)
            }
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        updateWakeLock(session.ui.value.conn)

        if (collectorJob?.isActive != true) {
            collectorJob = scope.launch {
                session.ui.map { Summary.of(it) }.distinctUntilChanged().collectLatest { sum ->
                    val current = session.ui.value
                    updateWakeLock(current.conn)
                    getSystemService(NotificationManager::class.java).notify(ONGOING_ID, build(current, sum))
                    delay(1500) // limita frequência de atualizações da barra de status
                }
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Mantém CPU acordada apenas quando há sessão em andamento; renova janela limpa
     * sem segurar WakeLock quando desconectado.
     */
    private fun updateWakeLock(conn: ConnState) {
        if (conn == ConnState.DISCONNECTED) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            return
        }
        val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obdfacil:leitura")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }

        if (!wl.isHeld) {
            val timeout = if (conn == ConnState.CONNECTED_ACTIVE) 6 * 60 * 60 * 1000L else 20 * 60 * 1000L
            runCatching { wl.acquire(timeout) }
        }
    }

    private data class Summary(val title: String, val text: String, val canProbeNow: Boolean) {
        companion object {
            fun of(s: UiState): Summary {
                val d = s.live
                return when (s.conn) {
                    ConnState.CONNECTED_ACTIVE -> {
                        val title = when (s.overall) {
                            Level.CRITICAL -> "⚠ " + (s.alerts.firstOrNull()?.title ?: "Problema grave")
                            Level.WARNING -> "Atenção: " + (s.alerts.firstOrNull { it.level >= Level.WARNING }?.title ?: "")
                            else -> "Computador de bordo · ligado"
                        }
                        val parts = listOfNotNull(
                            d.coolantC?.let { "Motor $it °C" },
                            d.voltage?.let { "Bateria ${"%.1f".format(it).replace('.', ',')} V" },
                            s.fuel.instantKmL?.let { "${"%.1f".format(it).replace('.', ',')} km/l" },
                            "Viagem ${"%.1f".format(s.tripKm).replace('.', ',')} km",
                        )
                        Summary(title, parts.joinToString(" · "), canProbeNow = false)
                    }
                    ConnState.ADAPTER_CONNECTED_ECU_ASLEEP -> {
                        val bat = d.voltage?.let { "Bateria em repouso ${"%.1f".format(it).replace('.', ',')} V · " } ?: ""
                        Summary(
                            "No carro · aguardando ignição",
                            "${bat}A viagem começa assim que girar a chave",
                            canProbeNow = true,
                        )
                    }
                    ConnState.RECONNECTING -> {
                        Summary(
                            "Reconectando ao adaptador OBD2…",
                            s.connStep.ifBlank { "Tentando restabelecer ligação com o carro" },
                            canProbeNow = true,
                        )
                    }
                    ConnState.WAITING_ADAPTER -> {
                        val target = s.savedDeviceName ?: s.savedDevice ?: "adaptador OBD2"
                        Summary(
                            "Aguardando $target…",
                            s.connStep.ifBlank { "Liga sozinho ao entrar no alcance" },
                            canProbeNow = true,
                        )
                    }
                    ConnState.DISCONNECTED -> Summary("Desconectado", "", canProbeNow = false)
                }
            }
        }
    }

    private fun build(s: UiState, sum: Summary = Summary.of(s)): Notification {
        val builder = NotificationCompat.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_car)
            .setContentTitle(sum.title)
            .setContentText(sum.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openApp(this))

        if (sum.canProbeNow) {
            builder.addAction(
                0, "Tentar agora",
                PendingIntent.getService(
                    this, 2,
                    Intent(this, ObdService::class.java).setAction(ACTION_PROBE_NOW),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )
        }
        builder.addAction(
            0, "Desconectar",
            PendingIntent.getService(
                this, 1,
                Intent(this, ObdService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        )
        return builder.build()
    }

    override fun onDestroy() {
        collectorJob?.cancel()
        scope.cancel()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    companion object {
        const val CH_ONGOING = "conexao"
        const val CH_ALERTS = "alertas"
        const val ONGOING_ID = 1
        const val ACTION_STOP = "parar"
        const val ACTION_PROBE_NOW = "tentar_agora"

        fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CH_ONGOING, "Computador de bordo",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Estado da conexão automática e resumo da viagem" }
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CH_ALERTS, "Alertas graves",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Superaquecimento, bateria sem carga e falhas graves"
                    enableVibration(true); vibrationPattern = longArrayOf(0, 500, 200, 500, 200, 800)
                }
            )
        }

        fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        fun start(ctx: Context) {
            // No Android 12+, se o processo foi acordado em background sem isenção de bateria,
            // startForegroundService pode lançar ForegroundServiceStartNotAllowedException: tratamos sem crash.
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, ObdService::class.java)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, ObdService::class.java)) }
        }

        /** Alerta grave em destaque quando o app não está na tela. */
        fun notifyCritical(ctx: Context, a: Alert) {
            createChannels(ctx)
            val n = NotificationCompat.Builder(ctx, CH_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_car)
                .setContentTitle(a.title)
                .setContentText(a.action)
                .setStyle(NotificationCompat.BigTextStyle().bigText(a.message + "\n\nO que fazer: " + a.action))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setColor(0xFFFF5A5F.toInt())
                .setAutoCancel(true)
                .setContentIntent(openApp(ctx))
                .build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(a.key.hashCode(), n) }
        }
    }
}
