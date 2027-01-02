package com.windscribe.mobile.ui.preferences.autoscribe

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.windscribe.mobile.autoscribe.AutoScribeRunner
import com.windscribe.mobile.autoscribe.RunOptions
import com.windscribe.mobile.autoscribe.RunnerState
import com.windscribe.mobile.autoscribe.TestCase
import com.windscribe.mobile.autoscribe.TestCity
import com.windscribe.mobile.autoscribe.TestProtocol
import com.windscribe.mobile.autoscribe.Tweak
import com.windscribe.mobile.autoscribe.TweakPreset
import com.windscribe.vpn.apppreference.PreferencesKeyConstants
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AutoScribeSelection(
    val cities: List<TestCity> = emptyList(),
    val protocols: List<TestProtocol> = emptyList(),
    val selectedCityIds: Set<Int> = emptySet(),
    /** protocol → chosen ports. A protocol missing here is off. */
    val selectedPorts: Map<String, Set<String>> = emptyMap(),
    val stopOnFirstSuccess: Boolean = false,
    val skipTested: Boolean = true,
    val presets: List<TweakPreset> = emptyList(),
    /** Anti-censorship variants to try: "off" and preset ids. Empty means the app's own setting. */
    val tweakKeys: Set<String> = emptySet(),
    /** Wait for the app's own verdict instead of the short timeout. */
    val slowMode: Boolean = false,
    /** `SERVER_ROUTING_REGULAR` / `_ALTERNATE` to try. Empty means the app's own setting. */
    val routingKeys: Set<String> = emptySet(),
    /** Extra TLS Padding values to try. Empty means the app's own setting. */
    val paddingValues: Set<Boolean> = emptySet(),
    val stabilityCheck: Boolean = false,
    val speedTest: Boolean = true,
    val loading: Boolean = true,
) {
    private fun tweaksFor(protocol: String): List<Tweak> {
        // IKEv2 ignores every anti-censorship option, so variants would only repeat the same test.
        if (tweakKeys.isEmpty() || protocol == PreferencesKeyConstants.PROTO_IKev2) return listOf(Tweak.AppSetting)
        val on = presets.filter { it.id in tweakKeys }
        val list = mutableListOf<Tweak>()
        if (OFF_KEY in tweakKeys) list += Tweak.Off
        if (protocol == PreferencesKeyConstants.PROTO_WIRE_GUARD) {
            on.forEach { list += Tweak.On(it) }
        } else if (on.isNotEmpty()) {
            // Presets are WireGuard parameters; elsewhere "on" is one setting.
            list += Tweak.On(null)
        }
        return list.ifEmpty { listOf(Tweak.AppSetting) }
    }

    private val routingVariants: List<String?>
        get() = routingKeys.toList().sorted().ifEmpty { listOf(null) }

    private val paddingVariants: List<Boolean?>
        get() = paddingValues.toList().sorted().ifEmpty { listOf(null) }

    /** Nothing ticked means every city, like the desktop tool. */
    val citiesToTest: List<TestCity>
        get() = if (selectedCityIds.isEmpty()) cities else cities.filter { it.id in selectedCityIds }

    val allProtocolsAndPortsSelected: Boolean
        get() =
            protocols.isNotEmpty() &&
                protocols.all { p -> selectedPorts[p.protocol].orEmpty().containsAll(p.ports) }

    val allTweaksSelected: Boolean
        get() {
            val expected = setOf(OFF_KEY) + presets.map { it.id }
            return tweakKeys.containsAll(expected)
        }

    val allRoutingsSelected: Boolean
        get() =
            routingKeys.containsAll(
                listOf(
                    PreferencesKeyConstants.SERVER_ROUTING_REGULAR,
                    PreferencesKeyConstants.SERVER_ROUTING_ALTERNATE,
                ),
            )

    val isAllRoutesFast: Boolean
        get() = allProtocolsAndPortsSelected && allTweaksSelected && allRoutingsSelected && paddingValues.isEmpty()

    val isAllRoutesFull: Boolean
        get() = allProtocolsAndPortsSelected && allTweaksSelected && allRoutingsSelected && paddingValues == setOf(false, true)

    val cases: List<TestCase>
        get() =
            citiesToTest.flatMap { city ->
                protocols.flatMap { p ->
                    selectedPorts[p.protocol].orEmpty().sortedBy { p.ports.indexOf(it) }.flatMap { port ->
                        tweaksFor(p.protocol).flatMap { tweak ->
                            routingVariants.flatMap { routing ->
                                paddingVariants.map { padding -> TestCase(city, p.protocol, port, tweak, routing, padding) }
                            }
                        }
                    }
                }
            }.distinctBy { it.key }
}

const val OFF_KEY = "off"

sealed class AutoScribeEvent {
    data object NeedsVpnPermission : AutoScribeEvent()

    data object NothingToTest : AutoScribeEvent()

    data object AllAlreadyTested : AutoScribeEvent()
}

@HiltViewModel
class AutoScribeViewModel
    @Inject
    constructor(
        private val runner: AutoScribeRunner,
    ) : ViewModel() {
        private val _selection = MutableStateFlow(AutoScribeSelection())
        val selection: StateFlow<AutoScribeSelection> = _selection.asStateFlow()

        val runnerState: StateFlow<RunnerState> = runner.state

        private val _events = MutableSharedFlow<AutoScribeEvent>(extraBufferCapacity = 1)
        val events: SharedFlow<AutoScribeEvent> = _events.asSharedFlow()

        private var selectionLoaded = false

        init {
            reload()
        }

        fun reload() {
            viewModelScope.launch {
                _selection.update { it.copy(loading = true) }
                val cities = runner.loadCities()
                val protocols = runner.loadProtocols()
                val presets = runner.loadPresets()
                val initialIds = if (selectionLoaded) null else runner.loadSelectedCityIds()
                selectionLoaded = true
                _selection.update { current ->
                    val keptPorts =
                        current.selectedPorts.filterKeys { key -> protocols.any { it.protocol == key } }
                    val candidateIds = initialIds ?: current.selectedCityIds
                    current.copy(
                        cities = cities,
                        protocols = protocols,
                        presets = presets,
                        tweakKeys = current.tweakKeys.filter { k -> k == OFF_KEY || presets.any { it.id == k } }.toSet(),
                        selectedCityIds = candidateIds.filter { id -> cities.any { it.id == id } }.toSet(),
                        // First run: every protocol on, first port each.
                        selectedPorts =
                            keptPorts.ifEmpty {
                                protocols.associate { it.protocol to setOf(it.ports.first()) }
                            },
                        loading = false,
                    )
                }
            }
        }

        fun toggleCity(id: Int) {
            _selection.update {
                it.copy(selectedCityIds = if (id in it.selectedCityIds) it.selectedCityIds - id else it.selectedCityIds + id)
            }
            runner.saveSelectedCityIds(_selection.value.selectedCityIds)
        }

        fun setCities(
            ids: Set<Int>,
            selected: Boolean,
        ) {
            _selection.update { s ->
                s.copy(selectedCityIds = if (selected) s.selectedCityIds + ids else s.selectedCityIds - ids)
            }
            runner.saveSelectedCityIds(_selection.value.selectedCityIds)
        }

        fun clearCities() {
            _selection.update { it.copy(selectedCityIds = emptySet()) }
            runner.saveSelectedCityIds(emptySet())
        }

        fun toggleProtocol(protocol: String) {
            _selection.update { s ->
                val ports = s.selectedPorts.toMutableMap()
                if (protocol in ports) {
                    ports.remove(protocol)
                } else {
                    s.protocols.firstOrNull { it.protocol == protocol }?.let { ports[protocol] = setOf(it.ports.first()) }
                }
                s.copy(selectedPorts = ports)
            }
        }

        fun togglePort(
            protocol: String,
            port: String,
        ) {
            _selection.update { s ->
                val ports = s.selectedPorts.toMutableMap()
                val current = ports[protocol].orEmpty()
                val next = if (port in current) current - port else current + port
                if (next.isEmpty()) ports.remove(protocol) else ports[protocol] = next
                s.copy(selectedPorts = ports)
            }
        }

        fun toggleAllPortsForProtocol(protocol: String) {
            _selection.update { s ->
                val entry = s.protocols.firstOrNull { it.protocol == protocol } ?: return@update s
                val ports = s.selectedPorts.toMutableMap()
                val current = ports[protocol].orEmpty()
                ports[protocol] =
                    if (current.containsAll(entry.ports)) {
                        setOf(entry.ports.first())
                    } else {
                        entry.ports.toSet()
                    }
                s.copy(selectedPorts = ports)
            }
        }

        fun selectAllProtocolsAndPorts() {
            _selection.update { s ->
                s.copy(selectedPorts = s.protocols.associate { it.protocol to it.ports.toSet() })
            }
        }

        fun selectFirstPortEach() {
            _selection.update { s ->
                s.copy(selectedPorts = s.protocols.associate { it.protocol to setOf(it.ports.first()) })
            }
        }

        fun selectAllRoutes(includePadding: Boolean) {
            _selection.update { s ->
                s.copy(
                    selectedPorts = s.protocols.associate { it.protocol to it.ports.toSet() },
                    tweakKeys = setOf(OFF_KEY) + s.presets.map { it.id },
                    routingKeys =
                        setOf(
                            PreferencesKeyConstants.SERVER_ROUTING_REGULAR,
                            PreferencesKeyConstants.SERVER_ROUTING_ALTERNATE,
                        ),
                    paddingValues = if (includePadding) setOf(false, true) else emptySet(),
                )
            }
        }

        fun setStopOnFirstSuccess(value: Boolean) {
            _selection.update { it.copy(stopOnFirstSuccess = value) }
        }

        fun setSkipTested(value: Boolean) {
            _selection.update { it.copy(skipTested = value) }
        }

        fun toggleTweak(key: String) {
            _selection.update { it.copy(tweakKeys = if (key in it.tweakKeys) it.tweakKeys - key else it.tweakKeys + key) }
        }

        fun setSlowMode(value: Boolean) {
            _selection.update { it.copy(slowMode = value) }
        }

        fun toggleRouting(key: String) {
            _selection.update { it.copy(routingKeys = if (key in it.routingKeys) it.routingKeys - key else it.routingKeys + key) }
        }

        fun togglePadding(value: Boolean) {
            _selection.update {
                it.copy(paddingValues = if (value in it.paddingValues) it.paddingValues - value else it.paddingValues + value)
            }
        }

        fun setStabilityCheck(value: Boolean) {
            _selection.update { it.copy(stabilityCheck = value) }
        }

        fun setSpeedTest(value: Boolean) {
            _selection.update { it.copy(speedTest = value) }
        }

        fun start() {
            val s = _selection.value
            val cases = s.cases
            if (cases.isEmpty()) {
                _events.tryEmit(AutoScribeEvent.NothingToTest)
                return
            }
            if (s.skipTested) {
                val done = runner.state.value.results.map { it.case.key }.toSet()
                if (cases.all { it.key in done }) {
                    _events.tryEmit(AutoScribeEvent.AllAlreadyTested)
                    return
                }
            }
            if (!runner.hasVpnPermission()) {
                _events.tryEmit(AutoScribeEvent.NeedsVpnPermission)
                return
            }
            runner.start(
                cases,
                RunOptions(
                    stopOnFirstSuccess = s.stopOnFirstSuccess,
                    skipTested = s.skipTested,
                    slow = s.slowMode,
                    stability = s.stabilityCheck,
                    speed = s.speedTest,
                ),
            )
        }

        fun stop() = runner.stop()

        fun clearResults() = runner.clearResults()

        fun connect(case: TestCase) = runner.connectTo(case)
    }
