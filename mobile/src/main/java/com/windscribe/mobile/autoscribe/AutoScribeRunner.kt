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
import com.windscribe.vpn.repository.ServerListRepository
import com.windscribe.vpn.repository.UnblockWgParamsRepository
import com.windscribe.vpn.repository.UserRepository
import com.windscribe.vpn.serverlist.entity.LocationAndDatacenters
import com.windscribe.vpn.state.VPNConnectionStateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/**
 * Walks routes through the app's own connect path, one at a time, and records which come up and
 * how they perform from inside the tunnel. A singleton so a run survives leaving the screen.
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
        private val serverListRepository: ServerListRepository,
        private val store: AutoScribeStore,
    ) {
        private val logger = LoggerFactory.getLogger("autoscribe")
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var job: Job? = null

        private val _state = MutableStateFlow(RunnerState())
        val state: StateFlow<RunnerState> = _state.asStateFlow()

        val isRunning: Boolean get() = job?.isActive == true

        init {
            scope.launch {
                val saved = store.load()
                _state.update { if (it.results.isEmpty()) it.copy(results = saved) else it }
            }
        }

        fun hasVpnPermission(): Boolean = VpnService.prepare(appContext) == null

        suspend fun loadCities(): List<TestCity> =
            withContext(Dispatchers.IO) {
                val user = userRepository.user.value
                val isPro = user?.isPro == true || preferences.userStatus == 1
                localDb
                    .getAllLocationsAsync()
                    .sortedBy { it.location?.sortOrder ?: 0 }
                    .flatMap { group: LocationAndDatacenters ->
                        val location = group.location ?: return@flatMap emptyList()
                        val hasAccess = isPro || user?.hasAlcAccess(location.countryCode) == true
                        group.datacenters
                            .filter { dc -> dc.status == 1 && (hasAccess || dc.pro != 1) }
                            .map { dc ->
                                TestCity(
                                    id = dc.id,
                                    country = location.name ?: "",
                                    countryCode = location.countryCode ?: "",
                                    city = dc.nodeName ?: "",
                                    nick = dc.nickName ?: "",
                                    premium = dc.pro == 1,
                                )
                            }
                    }.distinctBy { it.id }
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

        suspend fun loadSelectedCityIds(): Set<Int> = withContext(Dispatchers.IO) { store.loadSelectedCityIds() }

        fun saveSelectedCityIds(ids: Set<Int>) {
            scope.launch { store.saveSelectedCityIds(ids) }
        }

        fun clearResults() {
            if (isRunning) return
            _state.value = RunnerState()
            scope.launch { store.save(emptyList()) }
        }

        fun start(
            cases: List<TestCase>,
            options: RunOptions,
        ) {
            if (isRunning || cases.isEmpty()) return
            job =
                scope.launch {
                    var stoppedByUser = false
                    var keepConnected = false
                    val savedTweakMode = preferences.protocolTweaksMode
                    val savedPreset = preferences.selectedUnblockWgParam
                    val savedRouting = preferences.serverRoutingMode
                    val savedPadding = preferences.extraTlsPaddingEnabled
                    try {
                        val done = _state.value.results.map { it.case.key }.toSet()
                        // Grouped by routing so the server list is refetched once per mode, not per test.
                        val queue =
                            (if (options.skipTested) cases.filterNot { it.key in done } else cases)
                                .sortedBy { it.routing ?: "" }
                        if (!options.skipTested) {
                            val keys = cases.map { it.key }.toSet()
                            _state.update { it.copy(results = it.results.filterNot { r -> r.case.key in keys }) }
                        }
                        queue.forEachIndexed { index, case ->
                            if (!isActive) return@forEachIndexed
                            val result = runOne(case, index, queue.size, options)
                            _state.update { it.copy(results = it.results + result) }
                            store.save(_state.value.results)
                            if (options.stopOnFirstSuccess && result.outcome is TestOutcome.Works) {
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
                        // A route kept connected keeps its own settings; anything else goes back.
                        if (!keepConnected) {
                            vpnController.disconnectAsync(USER_DISCONNECT)
                            preferences.protocolTweaksMode = savedTweakMode
                            savedPreset?.let { unblockWgParams.setSelectedUnblockWgParam(it) }
                            preferences.extraTlsPaddingEnabled = savedPadding
                            if (preferences.serverRoutingMode != savedRouting) {
                                preferences.serverRoutingMode = savedRouting
                                scope.launch(NonCancellable) { refreshServerList() }
                            }
                        }
                        store.save(_state.value.results)
                        if (_state.value.phase !is RunnerPhase.Error) {
                            _state.update { it.copy(phase = RunnerPhase.Finished(stoppedByUser)) }
                        }
                    }
                }
        }

        fun stop() {
            job?.cancel()
        }

        /** Connects to one route for real and stays there, settings included. */
        fun connectTo(case: TestCase) {
            if (isRunning) return
            scope.launch {
                if (!applyRouting(case.routing)) return@launch
                applyTweak(case.tweak)
                case.padding?.let { preferences.extraTlsPaddingEnabled = it }
                if (case.tweak != Tweak.AppSetting || case.routing != null) preferences.isAntiCensorshipManualMode = true
                selectCity(case.city)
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
            options: RunOptions,
        ): TestResult {
            fun step(name: String) {
                _state.update { it.copy(phase = RunnerPhase.Running(index + 1, total, case, name)) }
            }
            if (case.routing != null && case.routing != preferences.serverRoutingMode) {
                step("servers")
                if (!applyRouting(case.routing)) return TestResult(case, TestOutcome.Fails("server list update failed"))
            }
            // The app would silently pick a sister city if this one is missing from the current list.
            if (localDb.getServersByDatacenter(case.city.id).isEmpty()) {
                return TestResult(case, TestOutcome.Fails("no servers in this list"))
            }
            step("connect")
            applyTweak(case.tweak)
            case.padding?.let { preferences.extraTlsPaddingEnabled = it }
            selectCity(case.city)
            val id = UUID.randomUUID()
            vpnController.connect(
                source = ConnectSource.User,
                connectionId = id,
                protocolInformation = protocolInfo(case),
            )
            val settled =
                withTimeoutOrNull(if (options.slow) SLOW_CAP_MS else CONNECT_TIMEOUT_MS) {
                    stateManager.state.first { s ->
                        s.connectionId == id &&
                            (
                                s.status == VPNState.Status.Connected ||
                                    (s.status == VPNState.Status.Disconnected && s.error?.error != VPNState.ErrorType.UserReconnect)
                            )
                    }
                } ?: return TestResult(case, TestOutcome.Fails("timeout"))
            if (settled.status != VPNState.Status.Connected) {
                return TestResult(case, TestOutcome.Fails(settled.error?.error?.name ?: "disconnected"))
            }
            step("wait")
            delay(SETTLE_MS)
            step("ping")
            val (ping, loss) = measure()
            if (loss >= 100) return TestResult(case, TestOutcome.Fails("no traffic"))

            var mbps: Double? = null
            if (options.speed) {
                step("speed")
                mbps = downloadSpeed()
            }

            var stableSeconds: Int? = null
            var finalLoss = loss
            if (options.stability) {
                step("stability")
                val start = System.currentTimeMillis()
                val dropped =
                    withTimeoutOrNull(STABILITY_MS) {
                        stateManager.state.first { it.connectionId == id && it.status != VPNState.Status.Connected }
                    }
                if (dropped != null) {
                    val held = ((System.currentTimeMillis() - start) / 1000).toInt()
                    return TestResult(case, TestOutcome.Fails("dropped after ${held}s"))
                }
                step("ping")
                val (_, lossAfter) = measure()
                if (lossAfter >= 100) {
                    return TestResult(case, TestOutcome.Fails("traffic stopped after ${STABILITY_MS / 1000}s"))
                }
                finalLoss = maxOf(loss, lossAfter)
                stableSeconds = (STABILITY_MS / 1000).toInt()
            }
            return TestResult(case, TestOutcome.Works(ping, finalLoss, settled.ip, mbps, stableSeconds))
        }

        /** Returns false when the server list for the new mode could not be fetched. */
        private suspend fun applyRouting(routing: String?): Boolean {
            if (routing == null || routing == preferences.serverRoutingMode) return true
            // The previous test's tunnel may carry no traffic; fetch the list outside it.
            if (stateManager.state.value.status != VPNState.Status.Disconnected) {
                vpnController.disconnectAsync(USER_DISCONNECT)
                withTimeoutOrNull(DISCONNECT_WAIT_MS) {
                    stateManager.state.first { it.status == VPNState.Status.Disconnected }
                }
            }
            preferences.serverRoutingMode = routing
            return refreshServerList()
        }

        private suspend fun refreshServerList(): Boolean =
            runCatching { serverListRepository.update() }
                .onFailure { logger.warn("Server list update failed: ${it.message}") }
                .isSuccess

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
                if (sent == 0 || got == 0) return null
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

        /** Mbps over at most [SPEED_MAX_MS]; null when too little arrived to mean anything. */
        private suspend fun downloadSpeed(): Double? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val connection = URL(SPEED_URL).openConnection() as HttpURLConnection
                    connection.connectTimeout = 8000
                    connection.readTimeout = 8000
                    try {
                        val input = connection.inputStream
                        val buffer = ByteArray(16 * 1024)
                        val start = System.nanoTime()
                        var total = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if ((System.nanoTime() - start) / 1_000_000 > SPEED_MAX_MS) break
                        }
                        val seconds = (System.nanoTime() - start) / 1e9
                        if (total < 64 * 1024 || seconds <= 0) null else Math.round(total * 8 / seconds / 1e5) / 10.0
                    } finally {
                        connection.disconnect()
                    }
                }.getOrNull()
            }

        private companion object {
            const val CONNECT_TIMEOUT_MS = 45_000L

            /** Slow mode waits for the app's own verdict; this only guards against a hang. */
            const val SLOW_CAP_MS = 240_000L
            const val SETTLE_MS = 1_000L
            const val DISCONNECT_WAIT_MS = 10_000L
            const val STABILITY_MS = 45_000L
            const val SAMPLES = 5
            const val PING_HOST = "1.1.1.1"
            const val SPEED_URL = "https://speed.cloudflare.com/__down?bytes=5000000"
            const val SPEED_MAX_MS = 10_000L
        }
    }
