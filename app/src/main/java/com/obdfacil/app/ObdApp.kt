package com.obdfacil.app

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

class ObdApp : Application() {
    /** Uma única sessão com o carro para o app inteiro (tela, gatilhos e serviço em segundo plano). */
    val session: CarSession by lazy { CarSession(this) }

    override fun onCreate() {
        super.onCreate()
        // No Android 8+, ACTION_POWER_CONNECTED/DISCONNECTED e ACTION_STATE_CHANGED exigem registro dinâmico
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, ObdTriggerReceiver(), filter, ContextCompat.RECEIVER_EXPORTED)
        }
    }
}
