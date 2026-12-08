package com.obdfacil.app

import com.obdfacil.app.obd.BackoffPolicy
import com.obdfacil.app.obd.DemoTransport
import com.obdfacil.app.obd.LiveData
import com.obdfacil.app.obd.ObdClient
import com.obdfacil.app.obd.ObdTimeoutException
import com.obdfacil.app.obd.ObdTransport
import com.obdfacil.app.obd.Pid
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class BoardComputerTest {

    @Test
    fun backoffProgressesAndRespectsCaps() {
        // Espera pela ignição com tela visível: rápida (teto 5 s)
        assertEquals(2_000L, BackoffPolicy.ecuAsleepDelayMs(0, appVisible = true))
        assertEquals(5_000L, BackoffPolicy.ecuAsleepDelayMs(10, appVisible = true))

        // Espera pela ignição em segundo plano: econômica (3 s -> 20 s)
        assertEquals(3_000L, BackoffPolicy.ecuAsleepDelayMs(0, appVisible = false))
        assertEquals(6_000L, BackoffPolicy.ecuAsleepDelayMs(1, appVisible = false))
        assertEquals(20_000L, BackoffPolicy.ecuAsleepDelayMs(8, appVisible = false))

        // Reconexão exponencial limitada a 45 s
        assertEquals(1_500L, BackoffPolicy.reconnectDelayMs(0))
        assertEquals(3_000L, BackoffPolicy.reconnectDelayMs(1))
        assertEquals(45_000L, BackoffPolicy.reconnectDelayMs(10))

        // Procura de adaptador (teto 20 s pontual vs 60 s modo vigia)
        assertEquals(20_000L, BackoffPolicy.waitingAdapterDelayMs(10, continuousWatch = false))
        assertEquals(60_000L, BackoffPolicy.waitingAdapterDelayMs(10, continuousWatch = true))
    }

    @Test
    fun adapterPoweredWithEcuAsleepThenIgnitionTurnsOn() = runBlocking {
        val demo = DemoTransport().apply { simulateIgnitionOff = true }
        val client = ObdClient(demo)

        // Fase 1: conecta ao ELM327 com ignição desligada (12V permanente)
        client.connectAdapter()
        assertTrue(client.adapterReady)
        assertFalse(client.ecuAwake)

        // Tenta acordar ECU: deve retornar false sem derrubar o adaptador, e ainda ler a bateria em repouso
        assertFalse(client.tryWakeEcu(probeTimeoutMs = 1000))
        assertEquals(12.5, client.readAdapterVoltage()!!, 0.01)

        // Fase 2: motorista gira a chave -> ECU acorda e responde aos sensores
        demo.simulateIgnitionOff = false
        assertTrue(client.tryWakeEcu(probeTimeoutMs = 1000))
        assertTrue(client.ecuAwake)
        assertEquals("ISO 9141-2 (K-Line)", client.protocolName)

        val live = client.read(listOf(Pid.RPM, Pid.COOLANT), LiveData(), includeVoltage = true)
        assertTrue((live.rpm ?: 0) > 700)
        assertTrue((live.coolantC ?: 0) >= 30)
        assertEquals(14.1, live.voltage!!, 0.01)

        // Fase 3: motorista desliga a chave -> volta ao estado adormecido preservando o link AT
        demo.simulateIgnitionOff = true
        client.markEcuAsleep()
        assertFalse(client.ecuAwake)
        assertEquals(12.5, client.readAdapterVoltage()!!, 0.01)
    }

    @Test
    fun timeoutOn0100KeepsAdapterIfAtStillRespondsAndThrowsIfSocketDropped() = runBlocking {
        var socketAlive = true
        val flakyTransport = object : ObdTransport {
            override suspend fun connect() {}
            override suspend fun send(command: String, timeoutMs: Long): String {
                if (!socketAlive) throw IOException("Socket encerrado")
                return when {
                    command == "ATZ" -> "ELM327 v1.5\r"
                    command == "ATRV" -> "12.4V\r"
                    command.startsWith("AT") -> "OK\r"
                    command == "0100" -> throw ObdTimeoutException("Timeout no K-Line sem ignição")
                    else -> "NO DATA\r"
                }
            }
            override fun close() { socketAlive = false }
        }

        val client = ObdClient(flakyTransport)
        client.connectAdapter()
        // Timeout em 0100 com ATRV vivo = ECU adormecida (false, sem exceção)
        assertFalse(client.tryWakeEcu(500))

        // Agora o motorista se afastou do carro (socket caiu): deve propagar IOException
        socketAlive = false
        var threwIo = false
        try {
            client.tryWakeEcu(500)
        } catch (_: IOException) {
            threwIo = true
        }
        assertTrue(threwIo)
    }
}
