package com.obdfacil.app

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Escuta eventos do sistema para iniciar ou encerrar automaticamente o Computador de Bordo:
 * - Ligação/desligação Bluetooth ACL (do próprio adaptador OBD2 ou do som/multimídia do carro)
 * - Mudança de estado do rádio Bluetooth do celular
 * - Ligação ao carregador veicular (quando ativado nas definições)
 * - Arranque do sistema (quando o modo vigia em segundo plano está ativo)
 */
class ObdTriggerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? ObdApp ?: return
        val session = app.session

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val dev = extractDevice(intent)
                session.onExternalConnectTrigger("bluetooth_acl", dev?.address)
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val dev = extractDevice(intent)
                session.onExternalDisconnectTrigger("bluetooth_acl", dev?.address)
            }
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> session.onExternalConnectTrigger("bluetooth_on")
                    BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF ->
                        session.onExternalDisconnectTrigger("bluetooth_off")
                }
            }
            Intent.ACTION_POWER_CONNECTED -> {
                if (session.ui.value.chargerTrigger) {
                    session.onExternalConnectTrigger("carregador")
                }
            }
            Intent.ACTION_POWER_DISCONNECTED -> {
                if (session.ui.value.chargerTrigger) {
                    session.onExternalDisconnectTrigger("carregador")
                }
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                if (session.ui.value.backgroundWatch && session.ui.value.savedDevice != null) {
                    session.onExternalConnectTrigger("boot")
                }
            }
        }
    }

    private fun extractDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }
}
