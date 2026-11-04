package com.windscribe.mobile.ui.preferences.autoscribe

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.windscribe.mobile.autoscribe.AutoScribeRunner
import com.windscribe.mobile.autoscribe.RunnerState
import com.windscribe.mobile.autoscribe.TestCase
import com.windscribe.mobile.autoscribe.TestCity
import com.windscribe.mobile.autoscribe.TestProtocol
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
    val loading: Boolean = true,
) {
    /** Nothing ticked means every city, like the desktop tool. */
    val citiesToTest: List<TestCity>
        get() = if (selectedCityIds.isEmpty()) cities else cities.filter { it.id in selectedCityIds }

    val cases: List<TestCase>
        get() =
            citiesToTest.flatMap { city ->
                protocols.flatMap { p ->
                    selectedPorts[p.protocol].orEmpty().sortedBy { p.ports.indexOf(it) }.map { port ->
                        TestCase(city, p.protocol, port)
                    }
                }
            }
}

sealed class AutoScribeEvent {
    data object NeedsVpnPermission : AutoScribeEvent()

    data object NothingToTest : AutoScribeEvent()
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

        init {
            reload()
        }

        fun reload() {
            viewModelScope.launch {
                _selection.update { it.copy(loading = true) }
                val cities = runner.loadCities()
                val protocols = runner.loadProtocols()
                _selection.update { current ->
                    val keptPorts =
                        current.selectedPorts.filterKeys { key -> protocols.any { it.protocol == key } }
                    current.copy(
                        cities = cities,
                        protocols = protocols,
                        selectedCityIds = current.selectedCityIds.filter { id -> cities.any { it.id == id } }.toSet(),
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
        }

        fun setCountry(
            countryCode: String,
            selected: Boolean,
        ) {
            _selection.update { s ->
                val ids = s.cities.filter { it.countryCode == countryCode }.map { it.id }
                s.copy(selectedCityIds = if (selected) s.selectedCityIds + ids else s.selectedCityIds - ids.toSet())
            }
        }

        fun clearCities() {
            _selection.update { it.copy(selectedCityIds = emptySet()) }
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

        fun setStopOnFirstSuccess(value: Boolean) {
            _selection.update { it.copy(stopOnFirstSuccess = value) }
        }

        fun setSkipTested(value: Boolean) {
            _selection.update { it.copy(skipTested = value) }
        }

        fun start() {
            val s = _selection.value
            val cases = s.cases
            if (cases.isEmpty()) {
                _events.tryEmit(AutoScribeEvent.NothingToTest)
                return
            }
            if (!runner.hasVpnPermission()) {
                _events.tryEmit(AutoScribeEvent.NeedsVpnPermission)
                return
            }
            runner.start(cases, s.stopOnFirstSuccess, s.skipTested)
        }

        fun stop() = runner.stop()

        fun clearResults() = runner.clearResults()

        fun connect(case: TestCase) = runner.connectTo(case)
    }
