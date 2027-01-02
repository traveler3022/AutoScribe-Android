package com.windscribe.mobile.ui.preferences.autoscribe

import PreferencesNavBar
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.windscribe.mobile.R
import com.windscribe.mobile.autoscribe.RunnerPhase
import com.windscribe.mobile.autoscribe.RunnerState
import com.windscribe.mobile.autoscribe.TestCity
import com.windscribe.mobile.autoscribe.TestOutcome
import com.windscribe.mobile.autoscribe.TestResult
import com.windscribe.mobile.autoscribe.Tweak
import com.windscribe.mobile.autoscribe.ranked
import com.windscribe.vpn.apppreference.PreferencesKeyConstants
import com.windscribe.mobile.ui.common.PreferenceBackground
import com.windscribe.mobile.ui.nav.LocalNavController
import com.windscribe.mobile.ui.theme.AppColors
import com.windscribe.mobile.ui.theme.font12
import com.windscribe.mobile.ui.theme.font14
import com.windscribe.mobile.ui.theme.font16
import com.windscribe.mobile.ui.theme.preferencesSubtitleColor
import com.windscribe.mobile.ui.theme.primaryTextColor

@Composable
fun AutoScribeScreen(viewModel: AutoScribeViewModel = hiltViewModel()) {
    val selection by viewModel.selection.collectAsState()
    val runner by viewModel.runnerState.collectAsState()
    val navController = LocalNavController.current
    val context = LocalContext.current
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var confirmClearOpen by rememberSaveable { mutableStateOf(false) }
    var confirmLargeRunOpen by rememberSaveable { mutableStateOf(false) }
    val permissionText = stringResource(R.string.as_needs_permission)
    val nothingText = stringResource(R.string.as_nothing)
    val allTestedText = stringResource(R.string.as_all_already_tested)

    val doneKeys = remember(runner.results) { runner.results.map { it.case.key }.toSet() }
    val allCasesCount = remember(selection) { selection.cases.size }
    val pendingCount =
        remember(selection, doneKeys) {
            if (selection.skipTested) selection.cases.count { it.key !in doneKeys } else selection.cases.size
        }
    val workingByCity =
        remember(runner.results) {
            runner.results
                .filter { it.outcome is TestOutcome.Works }
                .groupingBy { it.case.city.id }
                .eachCount()
        }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            val text =
                when (event) {
                    AutoScribeEvent.NeedsVpnPermission -> permissionText
                    AutoScribeEvent.NothingToTest -> nothingText
                    AutoScribeEvent.AllAlreadyTested -> allTestedText
                }
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        }
    }

    val running = runner.phase is RunnerPhase.Running
    PreferenceBackground {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
            PreferencesNavBar(stringResource(R.string.as_title)) { navController.popBackStack() }
            Spacer(Modifier.height(12.dp))
            if (selection.loading) {
                Text(stringResource(R.string.as_loading), style = font14, color = MaterialTheme.colorScheme.primaryTextColor)
                return@Column
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { StatusCard(runner, onStop = viewModel::stop, onConnect = viewModel::connect) }
                if (!running) {
                    item {
                        LocationsCard(
                            selection = selection,
                            onOpenPicker = { pickerOpen = true },
                            onToggleCity = viewModel::toggleCity,
                            onClear = viewModel::clearCities,
                        )
                    }
                    item {
                        AllRoutesCard(
                            selection = selection,
                            onSelectAllRoutes = viewModel::selectAllRoutes,
                        )
                    }
                    item {
                        ProtocolCard(
                            selection = selection,
                            onToggleProtocol = viewModel::toggleProtocol,
                            onTogglePort = viewModel::togglePort,
                            onToggleAllPorts = viewModel::toggleAllPortsForProtocol,
                            onSelectAll = viewModel::selectAllProtocolsAndPorts,
                            onSelectFirstEach = viewModel::selectFirstPortEach,
                        )
                    }
                    item {
                        TweakCard(selection, viewModel::toggleTweak, viewModel::toggleRouting, viewModel::togglePadding)
                    }
                    item {
                        Card {
                            Title(stringResource(R.string.as_speed))
                            SpeedOption(
                                stringResource(R.string.as_speed_normal),
                                stringResource(R.string.as_speed_normal_desc),
                                selected = !selection.slowMode,
                            ) { viewModel.setSlowMode(false) }
                            SpeedOption(
                                stringResource(R.string.as_speed_slow),
                                stringResource(R.string.as_speed_slow_desc),
                                selected = selection.slowMode,
                            ) { viewModel.setSlowMode(true) }
                        }
                    }
                    item {
                        Card {
                            SwitchRow(stringResource(R.string.as_speed_test), selection.speedTest, viewModel::setSpeedTest)
                            SwitchRow(stringResource(R.string.as_stability), selection.stabilityCheck, viewModel::setStabilityCheck)
                            SwitchRow(stringResource(R.string.as_stop_first), selection.stopOnFirstSuccess, viewModel::setStopOnFirstSuccess)
                            SwitchRow(stringResource(R.string.as_skip_tested), selection.skipTested, viewModel::setSkipTested)
                        }
                    }
                    item {
                        Column(Modifier.fillMaxWidth()) {
                            val countLabel =
                                if (selection.skipTested && pendingCount != allCasesCount) {
                                    stringResource(R.string.as_tests_remaining, pendingCount, allCasesCount)
                                } else {
                                    stringResource(R.string.as_tests_count, pendingCount)
                                }
                            Button(
                                onClick = {
                                    val needsConfirm =
                                        pendingCount >= LARGE_RUN_THRESHOLD ||
                                            (selection.selectedCityIds.isEmpty() && pendingCount >= ALL_LOCATIONS_WARN_THRESHOLD)
                                    if (needsConfirm) {
                                        confirmLargeRunOpen = true
                                    } else {
                                        viewModel.start()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.as_start) + " · " + countLabel)
                            }
                            if (runner.results.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { confirmClearOpen = true },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.as_clear_all_results_count, runner.results.size))
                                }
                            }
                        }
                    }
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Title(stringResource(R.string.as_results), Modifier.weight(1f))
                        if (!running && runner.results.isNotEmpty()) {
                            TextButton(onClick = { confirmClearOpen = true }) { Text(stringResource(R.string.as_clear_results)) }
                        }
                    }
                }
                val protocolStats = runner.results.groupBy { it.case.protocol }
                if (protocolStats.isNotEmpty()) {
                    item {
                        Subtitle(
                            protocolStats.entries.joinToString("\n") { (protocol, list) ->
                                context.getString(
                                    R.string.as_protocol_stats,
                                    protocol,
                                    list.count { it.outcome is TestOutcome.Works },
                                    list.size,
                                )
                            },
                        )
                    }
                }
                val sorted = runner.results.ranked()
                if (sorted.isEmpty()) {
                    item { Subtitle(stringResource(R.string.as_no_results)) }
                }
                items(sorted, key = { it.case.key }) { result ->
                    ResultRow(result, enabled = !running, onConnect = { viewModel.connect(result.case) })
                }
            }
        }
    }

    if (pickerOpen) {
        LocationPicker(
            cities = selection.cities,
            selected = selection.selectedCityIds,
            workingByCity = workingByCity,
            onToggleCity = viewModel::toggleCity,
            onSetCities = viewModel::setCities,
            onClear = viewModel::clearCities,
            onDismiss = { pickerOpen = false },
        )
    }

    if (!running && confirmClearOpen && runner.results.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { confirmClearOpen = false },
            title = { Text(stringResource(R.string.as_clear_results_title)) },
            text = { Text(stringResource(R.string.as_clear_results_message, runner.results.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearOpen = false
                        viewModel.clearResults()
                    },
                ) {
                    Text(stringResource(R.string.as_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearOpen = false }) {
                    Text(stringResource(R.string.as_cancel))
                }
            },
        )
    }

    if (!running && confirmLargeRunOpen && pendingCount > 0) {
        AlertDialog(
            onDismissRequest = { confirmLargeRunOpen = false },
            title = { Text(stringResource(R.string.as_large_run_title)) },
            text = {
                Text(
                    if (selection.selectedCityIds.isEmpty()) {
                        stringResource(R.string.as_large_run_all_message, pendingCount, selection.cities.size)
                    } else {
                        stringResource(R.string.as_large_run_selected_message, pendingCount, selection.selectedCityIds.size)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmLargeRunOpen = false
                        viewModel.start()
                    },
                ) {
                    Text(stringResource(R.string.as_start))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLargeRunOpen = false }) {
                    Text(stringResource(R.string.as_cancel))
                }
            },
        )
    }
}

private const val LARGE_RUN_THRESHOLD = 100
private const val ALL_LOCATIONS_WARN_THRESHOLD = 50
private const val MAX_LOCATION_CHIPS = 10

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocationsCard(
    selection: AutoScribeSelection,
    onOpenPicker: () -> Unit,
    onToggleCity: (Int) -> Unit,
    onClear: () -> Unit,
) {
    val selectedCities = remember(selection.cities, selection.selectedCityIds) {
        selection.cities.filter { it.id in selection.selectedCityIds }
    }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Title(stringResource(R.string.as_locations))
                Subtitle(
                    if (selectedCities.isEmpty()) {
                        stringResource(R.string.as_all_locations, selection.cities.size)
                    } else {
                        stringResource(R.string.as_selected_locations, selectedCities.size)
                    },
                )
            }
            if (selectedCities.isNotEmpty()) {
                TextButton(onClick = onClear) { Text(stringResource(R.string.as_clear)) }
            }
            TextButton(onClick = onOpenPicker) { Text(stringResource(R.string.as_change)) }
        }
        if (selectedCities.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                selectedCities.take(MAX_LOCATION_CHIPS).forEach { city ->
                    FilterChip(
                        selected = true,
                        onClick = { onToggleCity(city.id) },
                        label = { Text("${city.countryCode} · ${city.city} ${city.nick} ×") },
                    )
                }
                if (selectedCities.size > MAX_LOCATION_CHIPS) {
                    Text(
                        stringResource(R.string.as_more_locations, selectedCities.size - MAX_LOCATION_CHIPS),
                        style = font12,
                        color = MaterialTheme.colorScheme.preferencesSubtitleColor,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AllRoutesCard(
    selection: AutoScribeSelection,
    onSelectAllRoutes: (includePadding: Boolean) -> Unit,
) {
    Card {
        Title(stringResource(R.string.as_all_routes))
        Subtitle(stringResource(R.string.as_all_routes_desc))
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = selection.isAllRoutesFast,
                onClick = { onSelectAllRoutes(false) },
                label = { Text(stringResource(R.string.as_all_routes_fast)) },
            )
            FilterChip(
                selected = selection.isAllRoutesFull,
                onClick = { onSelectAllRoutes(true) },
                label = { Text(stringResource(R.string.as_all_routes_full)) },
            )
        }
        if (selection.presets.isEmpty()) {
            Spacer(Modifier.height(4.dp))
            Subtitle(stringResource(R.string.as_tweaks_no_presets))
        }
    }
}


@Composable
private fun StatusCard(
    state: RunnerState,
    onStop: () -> Unit,
    onConnect: (com.windscribe.mobile.autoscribe.TestCase) -> Unit,
) {
    when (val phase = state.phase) {
        is RunnerPhase.Running -> {
            Card {
                Title(stringResource(R.string.as_running, phase.index, phase.total))
                Subtitle("${phase.current.city.country} · ${phase.current.city.city} ${phase.current.city.nick}")
                Subtitle("${routeLabel(phase.current)} — ${stepLabel(phase.step)}")
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { (phase.index - 1).toFloat() / phase.total.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Button(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.as_stop)) }
            }
        }

        is RunnerPhase.Finished -> {
            val best = state.results.ranked().firstOrNull()?.takeIf { it.outcome is TestOutcome.Works }
            Card {
                Title(stringResource(if (phase.stoppedByUser) R.string.as_stopped else R.string.as_finished))
                if (best != null) {
                    Spacer(Modifier.height(4.dp))
                    Subtitle(stringResource(R.string.as_best))
                    ResultRow(best, enabled = true, onConnect = { onConnect(best.case) })
                }
            }
        }

        is RunnerPhase.Error -> {
            Card { Subtitle(phase.message) }
        }

        RunnerPhase.Idle -> Unit
    }
}

@Composable
private fun routeLabel(case: com.windscribe.mobile.autoscribe.TestCase): String {
    val parts = mutableListOf("${case.protocol.uppercase()}:${case.port}")
    when (val tweak = case.tweak) {
        Tweak.AppSetting -> Unit
        Tweak.Off -> parts += stringResource(R.string.as_tweak_off_short)
        is Tweak.On -> parts += tweak.preset?.title ?: stringResource(R.string.as_tweak_on_short)
    }
    when (case.routing) {
        PreferencesKeyConstants.SERVER_ROUTING_REGULAR -> parts += stringResource(R.string.as_routing_regular)
        PreferencesKeyConstants.SERVER_ROUTING_ALTERNATE -> parts += stringResource(R.string.as_routing_alternate)
    }
    when (case.padding) {
        true -> parts += stringResource(R.string.as_padding_on_short)
        false -> parts += stringResource(R.string.as_padding_off_short)
        null -> Unit
    }
    return parts.joinToString(" · ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TweakCard(
    selection: AutoScribeSelection,
    onToggle: (String) -> Unit,
    onToggleRouting: (String) -> Unit,
    onTogglePadding: (Boolean) -> Unit,
) {
    Card {
        Title(stringResource(R.string.as_tweaks))
        Subtitle(stringResource(R.string.as_tweaks_desc))
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = OFF_KEY in selection.tweakKeys,
                onClick = { onToggle(OFF_KEY) },
                label = { Text(stringResource(R.string.as_tweak_off)) },
            )
            selection.presets.forEach { preset ->
                FilterChip(
                    selected = preset.id in selection.tweakKeys,
                    onClick = { onToggle(preset.id) },
                    label = { Text(stringResource(R.string.as_tweak_on_preset, preset.title)) },
                )
            }
        }
        if (selection.presets.isEmpty()) {
            Subtitle(stringResource(R.string.as_tweaks_no_presets))
        }
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.as_routing), style = font14, color = MaterialTheme.colorScheme.primaryTextColor)
        Subtitle(stringResource(R.string.as_routing_desc))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                PreferencesKeyConstants.SERVER_ROUTING_REGULAR to R.string.as_routing_regular,
                PreferencesKeyConstants.SERVER_ROUTING_ALTERNATE to R.string.as_routing_alternate,
            ).forEach { (key, label) ->
                FilterChip(
                    selected = key in selection.routingKeys,
                    onClick = { onToggleRouting(key) },
                    label = { Text(stringResource(label)) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.as_padding), style = font14, color = MaterialTheme.colorScheme.primaryTextColor)
        Subtitle(stringResource(R.string.as_padding_desc))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(false to R.string.as_tweak_off, true to R.string.as_on).forEach { (value, label) ->
                FilterChip(
                    selected = value in selection.paddingValues,
                    onClick = { onTogglePadding(value) },
                    label = { Text(stringResource(label)) },
                )
            }
        }
    }
}

@Composable
private fun SpeedOption(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column {
            Text(title, style = font14, color = MaterialTheme.colorScheme.primaryTextColor)
            Subtitle(description)
        }
    }
}

@Composable
private fun stepLabel(step: String): String =
    when (step) {
        "connect" -> stringResource(R.string.as_step_connect)
        "wait" -> stringResource(R.string.as_step_wait)
        "servers" -> stringResource(R.string.as_step_servers)
        "speed" -> stringResource(R.string.as_step_speed)
        "stability" -> stringResource(R.string.as_step_stability)
        else -> stringResource(R.string.as_step_ping)
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProtocolCard(
    selection: AutoScribeSelection,
    onToggleProtocol: (String) -> Unit,
    onTogglePort: (String, String) -> Unit,
    onToggleAllPorts: (String) -> Unit,
    onSelectAll: () -> Unit,
    onSelectFirstEach: () -> Unit,
) {
    Card {
        Title(stringResource(R.string.as_protocols))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = selection.allProtocolsAndPortsSelected,
                onClick = onSelectAll,
                label = { Text(stringResource(R.string.as_all_protocols_ports)) },
            )
            FilterChip(
                selected = false,
                onClick = onSelectFirstEach,
                label = { Text(stringResource(R.string.as_first_port_each)) },
            )
        }
        Spacer(Modifier.height(4.dp))
        selection.protocols.forEach { protocol ->
            val chosen = selection.selectedPorts[protocol.protocol]
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = chosen != null, onCheckedChange = { onToggleProtocol(protocol.protocol) })
                Text(protocol.title, style = font16, color = MaterialTheme.colorScheme.primaryTextColor)
            }
            if (chosen != null) {
                FlowRow(
                    modifier = Modifier.padding(start = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (protocol.ports.size > 1) {
                        FilterChip(
                            selected = chosen.containsAll(protocol.ports),
                            onClick = { onToggleAllPorts(protocol.protocol) },
                            label = { Text(stringResource(R.string.as_all_ports)) },
                        )
                    }
                    protocol.ports.forEach { port ->
                        FilterChip(
                            selected = port in chosen,
                            onClick = { onTogglePort(protocol.protocol, port) },
                            label = { Text(port) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultRow(
    result: TestResult,
    enabled: Boolean,
    onConnect: () -> Unit,
) {
    val works = result.outcome as? TestOutcome.Works
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryTextColor.copy(alpha = 0.05f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "${result.case.city.countryCode} · ${result.case.city.city} ${result.case.city.nick}",
                style = font14.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.primaryTextColor,
            )
            val detail =
                when (val outcome = result.outcome) {
                    is TestOutcome.Works -> {
                        val parts =
                            mutableListOf(
                                if (outcome.pingMs != null) {
                                    stringResource(R.string.as_works, outcome.pingMs.toString(), outcome.lossPercent)
                                } else {
                                    stringResource(R.string.as_works_no_ping, outcome.lossPercent)
                                },
                            )
                        outcome.mbps?.let { parts += stringResource(R.string.as_mbps, it.toString()) }
                        outcome.stableSeconds?.let { parts += stringResource(R.string.as_stable, it) }
                        parts.joinToString(" · ")
                    }

                    is TestOutcome.Fails -> outcome.reason
                }
            Text(
                "${routeLabel(result.case)} — $detail",
                style = font12,
                color = if (works != null) AppColors.neonGreen else MaterialTheme.colorScheme.preferencesSubtitleColor,
            )
        }
        if (works != null) {
            TextButton(onClick = onConnect, enabled = enabled) { Text(stringResource(R.string.as_connect)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocationPicker(
    cities: List<TestCity>,
    selected: Set<Int>,
    workingByCity: Map<Int, Int>,
    onToggleCity: (Int) -> Unit,
    onSetCities: (Set<Int>, Boolean) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var showSelectedOnly by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        PreferenceBackground {
            Column(
                Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .padding(16.dp),
            ) {
                PreferencesNavBar(stringResource(R.string.as_locations), onDismiss)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.as_search)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !showSelectedOnly,
                        onClick = { showSelectedOnly = false },
                        label = { Text(stringResource(R.string.as_all_filter, cities.size)) },
                    )
                    FilterChip(
                        selected = showSelectedOnly,
                        onClick = { showSelectedOnly = true },
                        label = { Text(stringResource(R.string.as_selected_only, selected.size)) },
                    )
                }
                val q = query.trim()
                val groups =
                    cities
                        .filter {
                            (!showSelectedOnly || it.id in selected) &&
                                (
                                    q.isEmpty() ||
                                        it.country.contains(q, true) ||
                                        it.city.contains(q, true) ||
                                        it.nick.contains(q, true) ||
                                        it.countryCode.equals(q, true)
                                )
                        }.groupBy { it.countryCode to it.country }
                LazyColumn(Modifier.weight(1f)) {
                    if (showSelectedOnly && groups.isEmpty()) {
                        item(key = "empty_selected") {
                            Column(Modifier.padding(top = 16.dp)) {
                                Subtitle(stringResource(R.string.as_no_selected_locations))
                            }
                        }
                    }
                    groups.forEach { (country, list) ->
                        val code = country.first
                        val visibleIds = list.map { it.id }.toSet()
                        val checkedInVisible = list.count { it.id in selected }
                        val toggleState =
                            when {
                                list.isNotEmpty() && checkedInVisible == list.size -> ToggleableState.On
                                checkedInVisible > 0 -> ToggleableState.Indeterminate
                                else -> ToggleableState.Off
                            }
                        val isExpanded = code in expanded || q.isNotEmpty() || showSelectedOnly
                        item(key = "c_$code") {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp)
                                    .clickable { expanded = if (code in expanded) expanded - code else expanded + code },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TriStateCheckbox(
                                    state = toggleState,
                                    onClick = { onSetCities(visibleIds, checkedInVisible != list.size) },
                                )
                                Text(
                                    "${country.second} ($checkedInVisible/${list.size})",
                                    style = font16,
                                    color = MaterialTheme.colorScheme.primaryTextColor,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(if (isExpanded) "▾" else "▸", color = MaterialTheme.colorScheme.primaryTextColor)
                                Spacer(Modifier.width(8.dp))
                            }
                        }
                        if (isExpanded) {
                            items(list, key = { "d_${it.id}" }) { city ->
                                val workingCount = workingByCity[city.id] ?: 0
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 32.dp)
                                        .clickable { onToggleCity(city.id) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = city.id in selected, onCheckedChange = { onToggleCity(city.id) })
                                    Text(
                                        "${city.city} ${city.nick}" + if (city.premium) " ★" else "",
                                        style = font14,
                                        color = MaterialTheme.colorScheme.primaryTextColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (workingCount > 0) {
                                        Text(
                                            "✓ $workingCount",
                                            style = font12,
                                            color = AppColors.neonGreen,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClear) { Text(stringResource(R.string.as_clear)) }
                    Spacer(Modifier.weight(1f))
                    Subtitle(
                        if (selected.isEmpty()) {
                            stringResource(R.string.as_all_locations, cities.size)
                        } else {
                            stringResource(R.string.as_selected_locations, selected.size)
                        },
                    )
                    Spacer(Modifier.width(12.dp))
                    Button(onClick = onDismiss) { Text(stringResource(R.string.as_done)) }
                }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryTextColor.copy(alpha = 0.05f), RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) { content() }
}

@Composable
private fun Title(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(text, style = font16.copy(fontWeight = FontWeight.Medium), color = MaterialTheme.colorScheme.primaryTextColor, modifier = modifier)
}

@Composable
private fun Subtitle(text: String) {
    Text(text, style = font12, color = MaterialTheme.colorScheme.preferencesSubtitleColor)
}

@Composable
private fun SwitchRow(
    text: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = font14, color = MaterialTheme.colorScheme.primaryTextColor, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
