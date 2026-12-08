package com.obdfacil.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.obdfacil.app.CarSession
import com.obdfacil.app.ConnState
import com.obdfacil.app.UiState
import com.obdfacil.app.analysis.Alert
import com.obdfacil.app.analysis.FuelType
import com.obdfacil.app.analysis.HealthAnalyzer
import com.obdfacil.app.analysis.Level
import com.obdfacil.app.ui.components.AlertCard
import com.obdfacil.app.ui.components.AppCard
import com.obdfacil.app.ui.components.ArcGauge
import com.obdfacil.app.ui.components.BigNumber
import com.obdfacil.app.ui.components.DetailRow
import com.obdfacil.app.ui.components.FuelActions
import com.obdfacil.app.ui.components.FuelCard
import com.obdfacil.app.ui.components.FuelCompareDialog
import com.obdfacil.app.ui.components.InfoLine
import com.obdfacil.app.ui.components.OilCard
import com.obdfacil.app.ui.components.OilDialog
import com.obdfacil.app.ui.components.Pill
import com.obdfacil.app.ui.components.RefuelDialog
import com.obdfacil.app.ui.components.SectionTitle
import com.obdfacil.app.ui.components.StatusHero
import com.obdfacil.app.ui.theme.Palette

@Composable
fun DashboardScreen(
    s: UiState,
    vm: CarSession,
    onRequestBluetoothPicker: () -> Unit,
    onConnectSavedAdapter: () -> Unit,
) {
    var showRefuel by rememberSaveable { mutableStateOf(false) }
    var showCompare by rememberSaveable { mutableStateOf(false) }
    var showOil by rememberSaveable { mutableStateOf(false) }
    val fuelActions = FuelActions(onRefuel = { showRefuel = true }, onCompare = { showCompare = true })
    val oilCard: @Composable () -> Unit = {
        OilCard(s.oilPlan, s.oilHistory, onRegister = { showOil = true }, onDelete = { vm.deleteOilChange(it) })
    }

    when (s.conn) {
        ConnState.DISCONNECTED -> ConnectPanel(s, vm, onRequestBluetoothPicker, onConnectSavedAdapter, fuelActions, oilCard)
        ConnState.WAITING_ADAPTER, ConnState.RECONNECTING -> AutoConnectingPanel(s, vm, fuelActions, oilCard)
        ConnState.ADAPTER_CONNECTED_ECU_ASLEEP -> IgnitionStandbyPanel(s, vm, fuelActions, oilCard)
        ConnState.CONNECTED_ACTIVE -> LivePanel(s, vm, fuelActions, oilCard)
    }

    if (showOil) OilDialog(
        estimatedOdometer = s.estimatedOdometer,
        firstTime = s.oilPlan == null,
        lastType = vm.lastOilType(), lastInterval = vm.lastOilInterval(), lastMonths = vm.lastOilMonths(),
        onDismiss = { showOil = false },
        onSave = { o -> showOil = false; vm.registerOilChange(o.km, o.oilType, o.intervalKm, o.months, o.filter, o.airFilter, o.fuelFilter, o.ts) },
    )
    if (showCompare) FuelCompareDialog(
        lastEthanol = vm.lastPrice(FuelType.ETANOL),
        lastGasoline = vm.lastPrice(FuelType.GASOLINA),
        refuels = s.fuel.refuels,
        estimatedKmL = s.fuel.refKmL,
        currentFuel = s.fuel.fuelType,
        onDismiss = { showCompare = false },
    )
    if (showRefuel) RefuelDialog(
        tankKnown = s.fuel.tankL != null,
        capacityL = s.fuel.capacityL,
        currentFuel = s.fuel.fuelType,
        estimatedOdometer = s.estimatedOdometer,
        onDismiss = { showRefuel = false },
        onSave = { r -> showRefuel = false; vm.refuel(r.liters, r.pricePerL, r.total, r.full, r.levelBefore, r.odometer, r.fuel) },
    )
}

/**
 * Estado `WAITING_ADAPTER` e `RECONNECTING`: indicador imediato e não bloqueante.
 * Mantém combustível e troca de óleo acessíveis enquanto procura o adaptador com backoff.
 */
@Composable
private fun AutoConnectingPanel(
    s: UiState,
    vm: CarSession,
    fuel: FuelActions,
    oilCard: @Composable () -> Unit,
) {
    val isReconnecting = s.conn == ConnState.RECONNECTING
    val target = s.savedDeviceName ?: s.savedDevice ?: "OBD2"
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Spacer(Modifier.height(8.dp))
            StatusHero(
                level = if (isReconnecting) Level.WARNING else Level.INFO,
                title = if (isReconnecting) "Reconectando ao OBD2" else "A ligar ao OBD2",
                subtitle = s.connStep.ifBlank { "Procurando $target automaticamente…" },
                extra = if (s.boardComputerMode) "Computador de bordo ativo" else null,
            )
        }
        item {
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(target, style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (s.nextRetrySec != null) "Backoff inteligente ativo · sem drenar bateria"
                                else "Estabelecendo canal Bluetooth com o adaptador…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.checkIgnitionNow() }, modifier = Modifier.weight(1f).height(46.dp)) {
                            Icon(Icons.Rounded.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Tentar agora")
                        }
                        OutlinedButton(onClick = { vm.disconnect(manual = true) }, modifier = Modifier.weight(1f).height(46.dp)) {
                            Icon(Icons.Rounded.Close, null); Spacer(Modifier.width(6.dp)); Text("Pausar")
                        }
                    }
                }
            }
        }
        s.notice?.let { msg -> item { AlertCard(Alert("notice", Level.INFO, "Informação", msg, "")) } }
        item { FuelCard(s.fuel, connected = false, odometer = s.estimatedOdometer, actions = fuel) }
        item { oilCard() }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

/**
 * Estado `ADAPTER_CONNECTED_ECU_ASLEEP`: adaptador ELM327 conectado no pino 12V permanente,
 * aguardando o motorista ligar a ignição sem desconectar o Bluetooth nem bloquear o uso do app.
 */
@Composable
private fun IgnitionStandbyPanel(
    s: UiState,
    vm: CarSession,
    fuel: FuelActions,
    oilCard: @Composable () -> Unit,
) {
    val v = s.live.voltage
    val vAlert = s.alerts.firstOrNull { it.key == "volt" }

    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Spacer(Modifier.height(8.dp))
            StatusHero(
                level = Level.INFO,
                title = "À espera da ignição",
                subtitle = "Adaptador ${s.savedDeviceName ?: s.adapter.ifBlank { "OBD2" }} conectado · gire a chave para iniciar",
                extra = "Computador de bordo pronto",
            )
        }

        s.notice?.let { msg -> item { InfoLine(Alert("notice", Level.INFO, msg, "", "A próxima viagem começará sozinha")) } }
        s.alerts.filter { it.level >= Level.WARNING }.forEach { a -> item(key = "a_" + a.key) { AlertCard(a) } }

        item {
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.BluetoothConnected, null, tint = Palette.Info)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Bateria em repouso (pino 12V)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                s.connStep.ifBlank { "Monitorando partida com economia de energia" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Pill(
                            text = v?.let { "${"%.1f".format(it).replace('.', ',')} V" } ?: "-- V",
                            color = when (vAlert?.level) {
                                Level.CRITICAL -> Palette.Bad
                                Level.WARNING -> Palette.Warn
                                else -> Palette.Good
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.checkIgnitionNow() }, modifier = Modifier.weight(1f).height(46.dp)) {
                            Icon(Icons.Rounded.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Verificar chave")
                        }
                        OutlinedButton(onClick = { vm.disconnect(manual = true) }, modifier = Modifier.weight(1f).height(46.dp)) {
                            Icon(Icons.Rounded.PowerSettingsNew, null); Spacer(Modifier.width(6.dp)); Text("Desligar")
                        }
                    }
                }
            }
        }

        item { FuelCard(s.fuel, connected = false, odometer = s.estimatedOdometer, actions = fuel) }
        item { oilCard() }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun ConnectPanel(
    s: UiState,
    vm: CarSession,
    onRequestBluetoothPicker: () -> Unit,
    onConnectSavedAdapter: () -> Unit,
    fuel: FuelActions,
    oilCard: @Composable () -> Unit,
) {
    var showDevicePicker by rememberSaveable { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Spacer(Modifier.height(8.dp))
            if (s.savedDevice != null) {
                StatusHero(
                    Level.INFO,
                    "Computador de bordo",
                    "Adaptador padrão: ${s.savedDeviceName ?: s.savedDevice}",
                    extra = if (s.autoConnect) "Ligação automática ativa" else "Ligação manual",
                )
            } else {
                StatusHero(Level.INFO, "Vamos configurar", "Escolha o seu adaptador OBD2 uma única vez")
            }
        }

        s.notice?.let { msg -> item { AlertCard(Alert("notice", Level.INFO, "Sessão em repouso", msg, "")) } }
        s.error?.let { err -> item { AlertCard(Alert("err", Level.WARNING, "Não conectou", err, "")) } }

        if (s.savedDevice != null) {
            item {
                AppCard(Modifier.fillMaxWidth(), borderColor = Palette.Info.copy(alpha = 0.5f)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Bluetooth, null, tint = Palette.Info)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(s.savedDeviceName ?: "Adaptador OBD2", style = MaterialTheme.typography.titleLarge)
                                Text("${s.savedDevice} · ${s.savedDeviceType.label}",
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Pill("Padrão", Palette.Info)
                        }
                        Button(onClick = onConnectSavedAdapter, modifier = Modifier.fillMaxWidth().height(54.dp)) {
                            Icon(Icons.Rounded.BluetoothConnected, null); Spacer(Modifier.width(8.dp))
                            Text("Ligar ao adaptador padrão", style = MaterialTheme.typography.titleMedium)
                        }
                        TextButton(
                            onClick = { showDevicePicker = !showDevicePicker; onRequestBluetoothPicker() },
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Text(if (showDevicePicker && s.devices.isNotEmpty()) "Ocultar outros aparelhos" else "Trocar de adaptador")
                        }
                    }
                }
            }
        } else {
            item {
                AppCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Primeira ligação (só precisa fazer uma vez)", style = MaterialTheme.typography.titleLarge)
                        Step(1, "Encaixe o adaptador na tomada OBD do carro (no 206 fica embaixo do volante, atrás de uma tampinha).")
                        Step(2, "Pareie o adaptador no Bluetooth do celular (senha geralmente 1234 ou 0000).")
                        Step(3, "Escolha-o abaixo: nas próximas vezes o app ligará sozinho como computador de bordo.")
                    }
                }
            }
            item {
                Button(
                    onClick = { showDevicePicker = true; onRequestBluetoothPicker() },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Icon(Icons.Rounded.Bluetooth, null); Spacer(Modifier.width(8.dp))
                    Text("Escolher adaptador pareado", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        if ((s.savedDevice == null || showDevicePicker) && s.devices.isNotEmpty()) {
            item { SectionTitle("Aparelhos pareados — toque para definir como padrão e conectar") }
            s.devices.forEach { d ->
                item(key = "dev_" + d.address) {
                    val isSaved = d.address == s.savedDevice
                    AppCard(
                        Modifier.fillMaxWidth().clickable {
                            showDevicePicker = false
                            vm.connect(d.address, d.name)
                        },
                        borderColor = if (isSaved) Palette.Good else null,
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Bluetooth, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(d.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    when {
                                        isSaved -> "Adaptador padrão atual · ${d.address}"
                                        d.isAudioDevice -> "${d.address} · Áudio/Multimídia"
                                        else -> d.address
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        item { FuelCard(s.fuel, connected = false, odometer = s.estimatedOdometer, actions = fuel) }
        item { oilCard() }
        item {
            OutlinedButton(onClick = { vm.connectDemo() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.Rounded.PlayCircle, null); Spacer(Modifier.width(8.dp))
                Text("Modo demonstração (sem o carro)")
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Step(n: Int, text: String) {
    Row {
        Text("$n.", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(24.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LivePanel(s: UiState, vm: CarSession, fuel: FuelActions, oilCard: @Composable () -> Unit) {
    val d = s.live
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val running = d.engineRunning

    val (heroTitle, heroSub) = when (s.overall) {
        Level.CRITICAL -> "Pare o carro" to "Há um problema grave. Veja o aviso abaixo."
        Level.WARNING -> "Atenção" to (if (s.alerts.count { it.level == Level.WARNING } == 1) "1 ponto para ficar de olho"
        else "${s.alerts.count { it.level >= Level.WARNING }} pontos para ficar de olho")
        else -> "Tudo certo" to (if (running) "Ligado · computador de bordo ativo" else "Chave ligada · motor parado")
    }

    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Spacer(Modifier.height(4.dp))
            StatusHero(s.overall, heroTitle, heroSub, extra = if (d.milOn == true) "Luz da injeção acesa" else null)
        }

        // Avisos de atenção/graves em cartões compactos; informativos numa linha discreta
        s.alerts.filter { it.level >= Level.WARNING }.forEach { a -> item(key = "a_" + a.key) { AlertCard(a) } }
        s.alerts.filter { it.level == Level.INFO }.forEach { a -> item(key = "i_" + a.key) { InfoLine(a) } }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val t = d.coolantC
                val tLevel = when {
                    t == null -> Level.OK
                    t >= HealthAnalyzer.COOLANT_CRIT -> Level.CRITICAL
                    t >= HealthAnalyzer.COOLANT_WARN -> Level.WARNING
                    else -> Level.OK
                }
                val tHint = when {
                    t == null -> "Sem leitura"
                    t < 60 -> "Frio, aquecendo"
                    t <= 100 -> "Normal"
                    t < HealthAnalyzer.COOLANT_WARN -> "Quente, normal no trânsito"
                    t < HealthAnalyzer.COOLANT_CRIT -> "Esquentando demais"
                    else -> "PERIGO"
                }
                ArcGauge(
                    t?.toFloat(), 40f, 130f, "Motor", t?.toString() ?: "--", "°C", tLevel,
                    listOf(
                        70f..HealthAnalyzer.COOLANT_WARN.toFloat() to Palette.Good,
                        HealthAnalyzer.COOLANT_WARN.toFloat()..HealthAnalyzer.COOLANT_CRIT.toFloat() to Palette.Warn,
                        HealthAnalyzer.COOLANT_CRIT.toFloat()..130f to Palette.Bad
                    ),
                    tHint, Modifier.weight(1f)
                )

                val v = d.voltage
                val vAlert = s.alerts.firstOrNull { it.key == "volt" }
                val vLevel = vAlert?.level ?: Level.OK
                val vHint = when {
                    v == null -> "Sem leitura"
                    vAlert != null -> if (vAlert.level == Level.CRITICAL) "PROBLEMA" else "Baixa"
                    running -> "Carregando bem"
                    else -> "Boa"
                }
                ArcGauge(
                    v?.toFloat(), 10f, 16f, "Bateria", v?.let { "%.1f".format(it) } ?: "--", "volts", vLevel,
                    if (running) listOf(10f..12f to Palette.Bad, 12f..12.9f to Palette.Warn, 12.9f..15.2f to Palette.Good, 15.2f..16f to Palette.Bad)
                    else listOf(10f..11.6f to Palette.Bad, 11.6f..12.2f to Palette.Warn, 12.2f..13.2f to Palette.Good),
                    vHint, Modifier.weight(1f)
                )
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val rpm = d.rpm
                BigNumber(
                    "Rotação", rpm?.toString() ?: "--", "rpm",
                    when {
                        rpm == null -> "Sem leitura"
                        rpm < 400 -> "Motor desligado"
                        rpm < 1100 && (d.speedKmh ?: 0) < 3 -> "Marcha lenta"
                        rpm > 6000 -> "Alta demais"
                        else -> "Normal"
                    },
                    Modifier.weight(1f), hintColor = if ((rpm ?: 0) > 6000) Palette.Warn else null
                )
                BigNumber(
                    "Velocidade", d.speedKmh?.toString() ?: "--", "km/h",
                    "Viagem: ${"%.1f".format(s.tripKm)} km", Modifier.weight(1f)
                )
            }
        }

        item { FuelCard(s.fuel, connected = true, odometer = s.estimatedOdometer, actions = fuel) }
        item { oilCard() }

        item {
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { showDetails = !showDetails }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Mais detalhes", style = MaterialTheme.typography.titleLarge)
                            Text("Para quem quer ver tudo", style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(if (showDetails) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }
                    if (showDetails) {
                        HorizontalDivider()
                        DetailRow("Esforço do motor", "Quanto da força do motor está em uso agora", d.loadPct?.let { "$it%" } ?: "--", d.loadPct?.let { Level.OK })
                        DetailRow("Pedal do acelerador", "Quanto a borboleta está aberta", d.throttlePct?.let { "$it%" } ?: "--", d.throttlePct?.let { Level.OK })
                        DetailRow(
                            "Temperatura do ar", "Ar que entra no motor. Normal: até 60 °C", d.intakeC?.let { "$it °C" } ?: "--",
                            d.intakeC?.let { if (it > 65) Level.WARNING else Level.OK }
                        )
                        val trim = (d.shortTrimPct ?: 0.0) + (d.longTrimPct ?: 0.0)
                        val reliable = HealthAnalyzer.trimReliable(d)
                        DetailRow(
                            "Ajuste da mistura",
                            if (reliable || d.longTrimPct == null) "Quanto a central corrige o combustível. Ideal: perto de 0%"
                            else "Motor ainda frio: este valor só vale acima de ${HealthAnalyzer.WARM_ENGINE_C} °C",
                            d.longTrimPct?.let { "%+.0f%%".format(trim) } ?: "--",
                            d.longTrimPct?.let { if (!reliable) null else if (kotlin.math.abs(trim) >= HealthAnalyzer.TRIM_LIMIT) Level.WARNING else Level.OK }
                        )
                        DetailRow("Pressão no coletor", "Vácuo do motor. Parado: 25 a 40 kPa; sobe ao acelerar", d.mapKpa?.let { "$it kPa" } ?: "--", d.mapKpa?.let { Level.OK })
                        DetailRow("Avanço da ignição", "Momento da faísca, ajustado pela central", d.timingDeg?.let { "%.0f°".format(it) } ?: "--", d.timingDeg?.let { Level.OK })
                        DetailRow(
                            "Luz da injeção", "Luz de aviso do motor no painel",
                            when (d.milOn) { true -> "Acesa"; false -> "Apagada"; null -> "--" },
                            d.milOn?.let { if (it) Level.WARNING else Level.OK }
                        )
                    }
                }
            }
        }

        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 24.dp)) {
                Text(
                    "${if (s.isDemo) "Modo demonstração · " else ""}${s.savedDeviceName ?: s.adapter} · ${s.protocol} · ${s.supportedCount} sensores",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Normal,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.disconnect(manual = true) }) {
                    Text("Desconectar")
                }
            }
        }
    }
}
