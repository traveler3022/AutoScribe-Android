package com.windscribe.mobile.autoscribe

import android.net.VpnService
import com.windscribe.vpn.Windscribe.Companion.appContext
import com.windscribe.vpn.apppreference.PreferencesHelper
import com.windscribe.vpn.apppreference.PreferencesKeyConstants
import com.windscribe.vpn.autoconnection.ProtocolConnectionStatus
import com.windscribe.vpn.autoconnection.ProtocolInformation
import com.windscribe.vpn.backend.Util
import com.windscribe.vpn.backend.VPNState
import com.windscribe.vpn.backend.utils.ConnectSource
import com.windscribe.vpn.backend.utils.LastSelectedLocation
import com.windscribe.vpn.backend.utils.USER_DISCONNECT
import com.windscribe.vpn.backend.utils.WindVpnController
import com.windscribe.vpn.localdatabase.LocalDbInterface
import com.windscribe.vpn.repository.LocationRepository
import com.windscribe.vpn.repository.PortMapRepository
import com.windscribe.vpn.repository.UnblockWgParamsRepository
import com.windscribe.vpn.repository.UserRepository
import com.windscribe.vpn.serverlist.entity.LocationAndDatacenters
import com.windscribe.vpn.state.VPNConnectionStateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/** A city the tester can pick. */
data class TestCity(
    val id: Int,
    val country: String,
    val countryCode: String,
    val city: String,
    val nick: String,
    val premium: Boolean,
)

/** A protocol and the ports Windscribe publishes for it. */
data class TestProtocol(
    val protocol: String,
    val title: String,
    val ports: List<String>,
)

/** An anti-censorship preset (Amnezia WG parameters) the app offers. */
data class TweakPreset(
    val id: String,
    val title: String,
)

/** Which anti-censorship setting a test runs with. */
sealed class Tweak {
    abstract val key: String

    /** Whatever the app is set to right now; the run does not touch it. */
    data object AppSetting : Tweak() {
        override val key = "app"
    }

    data object Off : Tweak() {
        override val key = "off"
    }

    /** Protocol tweaks on. [preset] only matters for WireGuard. */
    data class On(
        val preset: TweakPreset?,
    ) : Tweak() {
        override val key = "on:${preset?.id ?: ""}"
    }
}

data class TestCase(
    val city: TestCity,
    val protocol: String,
    val port: String,
    val tweak: Tweak = Tweak.AppSetting,
) {
    val key: String get() = "${city.id}|$protocol|$port|${tweak.key}"
}

sealed class TestOutcome {
    data class Works(
        val pingMs: Int?,
        val lossPercent: Int,
        val ip: String?,
    ) : TestOutcome()

    data class Fails(
        val reason: String,
    ) : TestOutcome()
}

data class TestResult(
    val case: TestCase,
    val outcome: TestOutcome,
    val finishedAt: Long = System.currentTimeMillis(),
)

sealed class RunnerPhase {
    data object Idle : RunnerPhase()

    data class Running(
        val index: Int,
        val total: Int,
        val current: TestCase,
        val step: String,
    ) : RunnerPhase()

    data class Finished(
        val stoppedByUser: Boolean,
    ) : RunnerPhase()

    data class Error(
        val message: String,
    ) : RunnerPhase()
}

data class RunnerState(
    val phase: RunnerPhase = RunnerPhase.Idle,
    val results: List<TestResult> = emptyList(),
)

/**
 * Walks city × protocol × port through the app's own connect path, one at a time, and records
 * which combinations come up and how they ping from inside the tunnel. Lives as a singleton so a
 * run survives leaving the screen.
 */
@Singleton
class AutoScribeRunner
    @Inject
    constructor(
        private val vpnController: WindVpnController,
        private val stateManager: VPNConnectionStateManager,
        private val locationRepository: LocationRepository,
        private val localDb: LocalDbInterface,
        private val portMapRepository: PortMapRepository,
        private val userRepository: UserRepository,
        private val preferences: PreferencesHelper,
        private val unblockWgParams: UnblockWgParamsRepository,
    ) {
        private val logger = LoggerFactory.getLogger("autoscribe")
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var job: Job? = null

        private val _state = MutableStateFlow(RunnerState())
        val state: StateFlow<RunnerState> = _state.asStateFlow()

        val isRunning: Boolean get() = job?.isActive == true

        fun hasVpnPermission(): Boolean = VpnService.prepare(appContext) == null

        suspend fun loadCities(): List<TestCity> =
            withContext(Dispatchers.IO) {
                val isPro = userRepository.user.value?.isPro == true
                localDb
                    .getAllLocationsAsync()
                    .sortedBy { it.location?.sortOrder ?: 0 }
                    .flatMap { group: LocationAndDatacenters ->
                        val location = group.location ?: return@flatMap emptyList()
                        group.datacenters.map { dc ->
                            TestCity(
                                id = dc.id,
                                country = location.name ?: "",
                                countryCode = location.countryCode ?: "",
                                city = dc.nodeName ?: "",
                                nick = dc.nickName ?: "",
                                premium = dc.pro == 1,
                            ) to (dc.status == 1 && (isPro || dc.pro != 1))
                        }
                    }.filter { it.second }
                    .map { it.first }
            }

        suspend fun loadProtocols(): List<TestProtocol> =
            withContext(Dispatchers.IO) {
                val map = portMapRepository.getPortMap().getOrNull()?.portmap.orEmpty()
                map.mapNotNull { entry ->
                    val protocol = entry.protocol ?: return@mapNotNull null
                    val ports = entry.ports.orEmpty().ifEmpty { entry.legacyPorts.orEmpty() }
                    if (ports.isEmpty()) return@mapNotNull null
                    TestProtocol(protocol, entry.heading ?: protocol, ports.distinct())
                }
            }

        fun loadPresets(): List<TweakPreset> = unblockWgParams.unblockWgParams.value.map { TweakPreset(it.id, it.title) }

        fun clearResults() {
            if (isRunning) return
            _state.value = RunnerState()
        }

        fun start(
            cases: List<TestCase>,
            stopOnFirstSuccess: Boolean,
            skipTested: Boolean,
            slow: Boolean,
        ) {
            if (isRunning || cases.isEmpty()) return
            job =
                scope.launch {
                    var stoppedByUser = false
                    var keepConnected = false
                    val savedTweakMode = preferences.protocolTweaksMode
                    val savedPreset = preferences.selectedUnblockWgParam
                    try {
                        val done = _state.value.results.map { it.case.key }.toSet()
                        val queue = if (skipTested) cases.filterNot { it.key in done } else cases
                        if (!skipTested) {
                            _state.update { it.copy(results = it.results.filterNot { r -> cases.any { c -> c.key == r.case.key } }) }
                        }
                        queue.forEachIndexed { index, case ->
                            if (!isActive) return@forEachIndexed
                            val result = runOne(case, index, queue.size, slow)
                            _state.update { it.copy(results = it.results + result) }
                            if (stopOnFirstSuccess && result.outcome is TestOutcome.Works) {
                                keepConnected = true
                                return@launch
                            }
                        }
                    } catch (e: CancellationException) {
                        stoppedByUser = true
                        throw e
                    } catch (e: Exception) {
                        logger.error("Run failed: ${e.message}")
                        _state.update { it.copy(phase = RunnerPhase.Error(e.message ?: e.javaClass.simpleName)) }
                    } finally {
                        // A route kept connected keeps its own setting; anything else goes back.
                        if (!keepConnected) {
                            vpnController.disconnectAsync(USER_DISCONNECT)
                            preferences.protocolTweaksMode = savedTweakMode
                            savedPreset?.let { unblockWgParams.setSelectedUnblockWgParam(it) }
                        }
                        if (_state.value.phase !is RunnerPhase.Error) {
                            _state.update { it.copy(phase = RunnerPhase.Finished(stoppedByUser)) }
                        }
                    }
                }
        }

        fun stop() {
            job?.cancel()
        }

        /** Connects to one route for real and stays there. */
        fun connectTo(case: TestCase) {
            if (isRunning) return
            scope.launch {
                selectCity(case.city)
                applyTweak(case.tweak)
                if (case.tweak != Tweak.AppSetting) preferences.isAntiCensorshipManualMode = true
                vpnController.connect(
                    source = ConnectSource.User,
                    protocolInformation = protocolInfo(case),
                )
            }
        }

        private suspend fun runOne(
            case: TestCase,
            index: Int,
            total: Int,
            slow: Boolean,
        ): TestResult {
            fun step(name: String) {
                _state.update { it.copy(phase = RunnerPhase.Running(index + 1, total, case, name)) }
            }
            step("connect")
            selectCity(case.city)
            applyTweak(case.tweak)
            val id = UUID.randomUUID()
            vpnController.connect(
                source = ConnectSource.User,
                connectionId = id,
                protocolInformation = protocolInfo(case),
            )
            val settled =
                withTimeoutOrNull(if (slow) SLOW_CAP_MS else CONNECT_TIMEOUT_MS) {
                    stateManager.state.first { s ->
                        s.connectionId == id &&
                            (
                                s.status == VPNState.Status.Connected ||
                                    (s.status == VPNState.Status.Disconnected && s.error?.error != VPNState.ErrorType.UserReconnect)
                            )
                    }
                }
            if (settled == null) {
                return TestResult(case, TestOutcome.Fails("timeout"))
            }
            if (settled.status != VPNState.Status.Connected) {
                val reason = settled.error?.error?.name ?: "disconnected"
                return TestResult(case, TestOutcome.Fails(reason))
            }
            step("wait")
            delay(SETTLE_MS)
            step("ping")
            val (ping, loss) = measure()
            return if (loss >= 100) {
                TestResult(case, TestOutcome.Fails("no traffic"))
            } else {
                TestResult(case, TestOutcome.Works(ping, loss, settled.ip))
            }
        }

        private fun selectCity(city: TestCity) {
            preferences.isConnectingToStaticIp = false
            preferences.isConnectingToConfigured = false
            Util.saveSelectedLocation(LastSelectedLocation(city.id, city.city, city.nick, city.countryCode))
            locationRepository.setSelectedCity(city.id)
        }

        private fun applyTweak(tweak: Tweak) {
            when (tweak) {
                Tweak.AppSetting -> Unit
                Tweak.Off -> preferences.protocolTweaksMode = PreferencesKeyConstants.PROTOCOL_TWEAKS_DISABLED
                is Tweak.On -> {
                    preferences.protocolTweaksMode = PreferencesKeyConstants.PROTOCOL_TWEAKS_MANUAL
                    tweak.preset?.let { unblockWgParams.setSelectedUnblockWgParam(it.id) }
                }
            }
        }

        private fun protocolInfo(case: TestCase) =
            ProtocolInformation(
                protocol = case.protocol,
                port = case.port,
                description = "AutoScribe",
                type = ProtocolConnectionStatus.NextUp,
            )

        /** ICMP through the system ping first, a TCP handshake when ICMP is unavailable. */
        private suspend fun measure(): Pair<Int?, Int> =
            withContext(Dispatchers.IO) {
                icmpPing() ?: tcpPing()
            }

        private fun icmpPing(): Pair<Int?, Int>? =
            runCatching {
                val process =
                    ProcessBuilder("ping", "-c", "$SAMPLES", "-i", "0.3", "-W", "2", PING_HOST)
                        .redirectErrorStream(true)
                        .start()
                val out = process.inputStream.bufferedReader().readText()
                process.waitFor()
                val stats = Regex("(\\d+) packets transmitted, (\\d+) (packets )?received").find(out) ?: return null
                val sent = stats.groupValues[1].toInt()
                val got = stats.groupValues[2].toInt()
                if (sent == 0) return null
                if (got == 0) return null
                val avg =
                    Regex("= [\\d.]+/([\\d.]+)/")
                        .find(out)
                        ?.groupValues
                        ?.get(1)
                        ?.toDoubleOrNull()
                        ?.toInt()
                avg to ((sent - got) * 100 / sent)
            }.getOrNull()

        private fun tcpPing(): Pair<Int?, Int> {
            val times =
                (1..SAMPLES).mapNotNull {
                    runCatching {
                        Socket().use { socket ->
                            val start = System.nanoTime()
                            socket.connect(InetSocketAddress(PING_HOST, 443), 2000)
                            ((System.nanoTime() - start) / 1_000_000).toInt()
                        }
                    }.getOrNull()
                }
            val loss = (SAMPLES - times.size) * 100 / SAMPLES
            return (if (times.isEmpty()) null else times.average().toInt()) to loss
        }

        private companion object {
            const val CONNECT_TIMEOUT_MS = 45_000L

            /** Slow mode waits for the app's own verdict; this only guards against a hang. */
            const val SLOW_CAP_MS = 240_000L
            const val SETTLE_MS = 1_000L
            const val SAMPLES = 5
            const val PING_HOST = "1.1.1.1"
        }
    }
