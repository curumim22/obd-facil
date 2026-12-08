package com.obdfacil.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.obdfacil.app.CarSession
import com.obdfacil.app.ConnState
import com.obdfacil.app.UiState
import com.obdfacil.app.analysis.FuelType
import com.obdfacil.app.ui.components.AppCard
import com.obdfacil.app.ui.components.LEVELS
import com.obdfacil.app.ui.components.Pill
import com.obdfacil.app.ui.components.SectionTitle
import com.obdfacil.app.ui.components.br
import com.obdfacil.app.ui.components.brKm
import com.obdfacil.app.ui.theme.Palette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    s: UiState,
    vm: CarSession,
    onRequestBluetoothPicker: () -> Unit = { vm.loadPairedDevices() },
) {
    var vehicle by remember(s.vehicle) { mutableStateOf(s.vehicle) }
    var confirmClear by remember { mutableStateOf(false) }
    var pickingObd by remember { mutableStateOf(false) }
    var pickingCarAudio by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Spacer(Modifier.height(4.dp)); Text("Ajustes", style = MaterialTheme.typography.headlineSmall) }

        // ---------- Computador de Bordo e Adaptador Padrão ----------
        item {
            SectionTitle("Computador de bordo e adaptador")
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Adaptador OBD2 padrão", style = MaterialTheme.typography.titleMedium)
                            if (s.savedDevice != null) {
                                Text(
                                    "${s.savedDeviceName ?: "Adaptador OBD2"} (${s.savedDevice})",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    s.savedDeviceType.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Text(
                                    "Nenhum adaptador definido ainda",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (s.savedDevice != null) Pill("Salvo", Palette.Good)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                pickingCarAudio = false
                                pickingObd = !pickingObd
                                if (pickingObd) onRequestBluetoothPicker()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (s.savedDevice == null) "Escolher adaptador" else "Trocar adaptador")
                        }
                        if (s.savedDevice != null) {
                            TextButton(onClick = { pickingObd = false; vm.clearDefaultAdapter() }) {
                                Text("Esquecer", color = Palette.Bad)
                            }
                        }
                    }

                    if (pickingObd) {
                        if (s.devices.isEmpty()) {
                            Text(
                                "Nenhum dispositivo pareado encontrado. Pareie primeiro nas configurações Bluetooth do Android.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Warn,
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Escolha o adaptador OBD2:", style = MaterialTheme.typography.labelLarge)
                                s.devices.forEach { d ->
                                    Row(
                                        Modifier.fillMaxWidth().clickable {
                                            vm.setDefaultAdapter(d.address, d.name)
                                            pickingObd = false
                                        }.padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("${d.name} (${d.address})", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                        if (d.address == s.savedDevice) Pill("Atual", Palette.Info)
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    Toggle(
                        title = "Ligação automática",
                        sub = "Conecta direto ao adaptador padrão sem pesquisar dispositivos toda vez",
                        checked = s.autoConnect,
                        onChange = vm::setAutoConnect,
                    )
                    Toggle(
                        title = "Modo Computador de Bordo",
                        sub = "Aguarda a ignição com economia de energia quando o motor desliga e retoma a viagem ao girar a chave",
                        checked = s.boardComputerMode,
                        onChange = vm::setBoardComputerMode,
                    )
                    Toggle(
                        title = "Manter a tela acesa dirigindo",
                        sub = "Mantém o painel aceso com o motor/chave ligados e apaga naturalmente quando estacionado",
                        checked = s.keepScreenOn,
                        onChange = vm::setKeepScreenOn,
                    )

                    HorizontalDivider()

                    Text("Gatilhos automáticos ao entrar no carro", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Adaptadores ELM327 12V ficam passivos esperando o celular chamar. Escolha abaixo como o celular deve perceber que você entrou no carro mesmo sem abrir o app:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // Gatilho 1: Rádio / Multimídia Bluetooth do carro
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Som / Bluetooth do carro", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    s.carAudioTriggerName?.let { "Conectar ao OBD quando ligar em: $it" }
                                        ?: "Opcional: inicia o OBD assim que o celular conectar ao som do carro",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = {
                                pickingObd = false
                                pickingCarAudio = !pickingCarAudio
                                if (pickingCarAudio) onRequestBluetoothPicker()
                            }) {
                                Text(if (s.carAudioTriggerAddress == null) "Escolher" else "Alterar")
                            }
                        }
                        if (pickingCarAudio) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    Modifier.fillMaxWidth().clickable {
                                        vm.setCarAudioTrigger(null, null)
                                        pickingCarAudio = false
                                    }.padding(vertical = 6.dp)
                                ) {
                                    Text("Nenhum (não usar som Bluetooth)", style = MaterialTheme.typography.bodyMedium, color = Palette.Warn)
                                }
                                s.devices.filter { it.address != s.savedDevice }.forEach { d ->
                                    Row(
                                        Modifier.fillMaxWidth().clickable {
                                            vm.setCarAudioTrigger(d.address, d.name)
                                            pickingCarAudio = false
                                        }.padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(d.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                        if (d.isAudioDevice) Pill("Áudio", Palette.Info)
                                    }
                                }
                            }
                        }
                    }

                    // Gatilho 2: Carregador veicular
                    Toggle(
                        title = "Ao plugar no carregador",
                        sub = "Procura o adaptador padrão quando o celular começa a carregar no suporte",
                        checked = s.chargerTrigger,
                        onChange = vm::setChargerTrigger,
                    )

                    // Gatilho 3: Vigia contínuo em segundo plano
                    Toggle(
                        title = "Vigia contínuo em segundo plano",
                        sub = "Para carros sem som Bluetooth e sem cabo: procura o adaptador a cada 20–60 s (usa um pouco mais de bateria)",
                        checked = s.backgroundWatch,
                        onChange = vm::setBackgroundWatch,
                    )
                }
            }
        }

        if (s.conn != ConnState.DISCONNECTED) item {
            SectionTitle("Sessão atual")
            OutlinedButton(onClick = { vm.disconnect(manual = true) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Desconectar / Pausar computador de bordo")
            }
        }

        if (s.isDemo && s.conn != ConnState.DISCONNECTED) item {
            SectionTitle("Modo demonstração")
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Toggle("Simular ignição desligada", "Testa a espera da ECU com adaptador 12V alimentado", s.demoIgnitionOff) {
                        vm.setDemoIgnitionOff(it)
                    }
                    Toggle("Simular superaquecimento", "Para ver como é o alerta grave", s.demoOverheat) { vm.setDemoOverheat(it) }
                    Toggle("Simular bateria fraca", "Para ver o alerta de bateria", s.demoLowBattery) { vm.setDemoLowBattery(it) }
                }
            }
        }

        item {
            SectionTitle("Veículo")
            OutlinedTextField(
                vehicle, { vehicle = it; vm.setVehicle(it) }, Modifier.fillMaxWidth(),
                label = { Text("Nome do carro (aparece no relatório)") }, singleLine = true
            )
        }

        item {
            SectionTitle("Aparência")
            val options = listOf("Automático", "Escuro", "Claro")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                options.forEachIndexed { i, label ->
                    SegmentedButton(
                        selected = s.themeMode == i, onClick = { vm.setTheme(i) },
                        shape = SegmentedButtonDefaults.itemShape(i, options.size)
                    ) { Text(label) }
                }
            }
        }

        item {
            SectionTitle("Combustível")
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("O que você mais abastece", style = MaterialTheme.typography.titleMedium)
                    val types = FuelType.entries
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        types.forEachIndexed { i, f ->
                            SegmentedButton(
                                selected = s.fuel.fuelType == f, onClick = { vm.setFuelType(f) },
                                shape = SegmentedButtonDefaults.itemShape(i, types.size)
                            ) { Text(f.label) }
                        }
                    }

                    var cap by remember(s.fuel.capacityL) { mutableStateOf(br(s.fuel.capacityL, 0)) }
                    OutlinedTextField(
                        cap, { v -> cap = v; v.replace(',', '.').toDoubleOrNull()?.let { if (it >= 20) vm.setTankCapacity(it) } },
                        label = { Text("Capacidade do tanque (litros)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )

                    Text("Corrigir nível do tanque agora", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Use se o ponteiro do painel não bater com o app (por exemplo, se rodou sem o app conectado).",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LEVELS.forEach { (label, v) ->
                            FilterChip(selected = false, onClick = { vm.setTankLevel(v) }, label = { Text(label) })
                        }
                    }

                    Text("Quilometragem do painel", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Digite o número que aparece no painel. O app soma o que rodar conectado (o 206 não envia a quilometragem pela OBD).",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    var odo by remember { mutableStateOf("") }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            odo, { odo = it }, label = { Text(s.estimatedOdometer?.let { "Atual ~${brKm(it)} km" } ?: "Km do painel") },
                            singleLine = true, modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { odo.filter { it.isDigit() }.toDoubleOrNull()?.let { vm.setOdometer(it); odo = "" } }) {
                            Text("Salvar")
                        }
                    }

                    Text("Calibrar com o seu consumo real", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Se você sabe quanto o carro faz (ex.: R$ 100 de etanol rendem 250 km = 10 km/l), informe aqui para o cálculo ficar mais preciso. O ideal é deixar o app calibrar sozinho: marque \"Completei o tanque\" (com a quilometragem) duas vezes seguidas.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    var real by remember { mutableStateOf("") }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            real, { real = it }, label = { Text("km/l real") }, singleLine = true,
                            modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { real.replace(',', '.').toDoubleOrNull()?.let { if (it in 2.0..40.0) vm.calibrateWithKnownKmL(it) } }) {
                            Text("Calibrar")
                        }
                    }
                    s.fuel.refKmL?.let {
                        Text(
                            "Média estimada das últimas viagens: ${br(it)} km/l", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item {
            SectionTitle("Bateria do celular e segundo plano")
            val ctx = LocalContext.current
            val pm = ctx.getSystemService(PowerManager::class.java)
            var unrestricted by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Para o Android 12+ permitir que o Computador de Bordo inicie sozinho ao entrar no carro e continue gravando com a tela apagada, libere a restrição de bateria:",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (unrestricted) {
                        Text("✓ Economia de bateria liberada para o OBD Fácil.", style = MaterialTheme.typography.bodyMedium, color = Palette.Good)
                    } else {
                        OutlinedButton(onClick = {
                            runCatching {
                                ctx.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:" + ctx.packageName)
                                    )
                                )
                            }
                            unrestricted = pm.isIgnoringBatteryOptimizations(ctx.packageName)
                        }, modifier = Modifier.fillMaxWidth()) { Text("Liberar economia de bateria") }
                        Text(
                            "No Samsung também vale: Configurações › Bateria › Limites de uso em segundo plano › Apps nunca suspensos › adicionar OBD Fácil.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item {
            SectionTitle("Ajuda")
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Help("Meu adaptador fica ligado 24h na tomada OBD", "O app diferencia adaptador ligado de ignição ligada: quando você desliga a chave, ele salva a viagem, aguarda em modo econômico e entra em repouso após 15 min estacionado.")
                    Help("O app não encontra o adaptador", "Pareie primeiro em Configurações > Bluetooth do celular. A senha costuma ser 1234 ou 0000.")
                    Help("Conecta, mas fica aguardando ignição", "Gire a chave até acender o painel. Carros K-Line (2007 a 2009) podem levar alguns segundos para responder na primeira partida.")
                    Help("Alguns valores aparecem como --", "O seu carro não informa esse dado. É normal em carros mais antigos.")
                }
            }
        }

        item {
            SectionTitle("Suporte")
            OutlinedButton(onClick = { vm.exportTechLog() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Exportar registro técnico")
            }
            Text(
                "Arquivo com a conversa entre o app e o carro na última conexão. Envie para quem está ajudando a corrigir o app, se algum dado não aparecer.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        item {
            SectionTitle("Dados")
            OutlinedButton(onClick = { confirmClear = true }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text("Apagar todo o histórico", color = Palette.Bad)
            }
        }
        item {
            Text(
                "OBD Fácil ${com.obdfacil.app.BuildConfig.VERSION_NAME} · Este app ajuda a entender o carro, mas não substitui um mecânico.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp)
            )
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Apagar todo o histórico?") },
        text = { Text("Todas as viagens, alertas e leituras de falhas serão apagados. Se quiser guardar, exporte antes na aba Histórico. Não dá para desfazer.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; vm.clearHistory() }) { Text("Apagar tudo") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancelar") } },
    )
}

@Composable
private fun Toggle(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange)
    }
}

@Composable
private fun Help(q: String, a: String) {
    Column {
        Text(q, style = MaterialTheme.typography.titleMedium)
        Text(a, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
