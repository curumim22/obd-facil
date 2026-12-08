package com.obdfacil.app.obd

import kotlin.math.min

/**
 * Política pura de backoff progressivo e debounce para o Modo Computador de Bordo.
 * Evita drenar a bateria do celular ou travar o adaptador ELM327 em loops agressivos.
 */
object BackoffPolicy {

    /** Debounce ao receber evento de conexão (ACL Bluetooth / carregador) antes de abrir socket RFCOMM. */
    const val CONNECT_DEBOUNCE_MS = 3_500L

    /** Debounce ao receber queda de ACL na borda de alcance (ex.: garagem). */
    const val DISCONNECT_DEBOUNCE_MS = 8_000L

    /** Pausa automática após o usuário tocar manualmente em "Desconectar". */
    const val MANUAL_HOLD_MS = 60_000L

    /** Máximo de tentativas quando um gatilho pontual ocorre longe do carro (sem modo vigia contínuo). */
    const val MAX_TRIGGER_ATTEMPTS = 5

    /** Máximo de tentativas de reconexão após queda inesperada durante uma viagem. */
    const val MAX_RECONNECT_ATTEMPTS = 8

    /**
     * Espera entre tentativas de acordar a ECU quando o adaptador ELM327 está conectado (12V permanente),
     * mas a ignição está desligada (`ADAPTER_CONNECTED_ECU_ASLEEP`).
     * Com a tela visível responde rápido (2s..5s); com a tela apagada economiza bateria (3s..20s).
     */
    fun ecuAsleepDelayMs(attempt: Int, appVisible: Boolean): Long {
        val step = attempt.coerceAtLeast(0)
        return if (appVisible) {
            when (step) {
                0 -> 2_000L
                1 -> 3_000L
                2 -> 4_000L
                else -> 5_000L
            }
        } else {
            val base = 3_000L * (1L shl min(step, 4))
            base.coerceAtMost(20_000L)
        }
    }

    /**
     * Espera progressiva para reconectar ao adaptador Bluetooth quando o sinal cai (`RECONNECTING`):
     * 1,5 s -> 3 s -> 6 s -> 12 s -> 24 s -> 45 s (teto).
     */
    fun reconnectDelayMs(attempt: Int): Long {
        val step = attempt.coerceIn(0, 6)
        val raw = 1_500L * (1L shl step)
        return raw.coerceAtMost(45_000L)
    }

    /**
     * Espera progressiva ao procurar o adaptador padrão ao entrar no carro (`WAITING_ADAPTER`):
     * 2 s -> 4 s -> 8 s -> 16 s -> 30 s -> 60 s (teto no modo vigia).
     */
    fun waitingAdapterDelayMs(attempt: Int, continuousWatch: Boolean): Long {
        val step = attempt.coerceIn(0, 6)
        val cap = if (continuousWatch) 60_000L else 20_000L
        val raw = 2_000L * (1L shl step)
        return raw.coerceAtMost(cap)
    }
}
