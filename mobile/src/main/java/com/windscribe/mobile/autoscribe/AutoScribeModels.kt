package com.windscribe.mobile.autoscribe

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

/** An Amnezia WG parameter set the app offers. */
data class TweakPreset(
    val id: String,
    val title: String,
)

/** Protocol-tweaks setting a test runs with. */
sealed class Tweak {
    abstract val key: String

    /** Leaves the app's own setting alone. */
    data object AppSetting : Tweak() {
        override val key = "app"
    }

    data object Off : Tweak() {
        override val key = "off"
    }

    /** [preset] only matters for WireGuard. */
    data class On(
        val preset: TweakPreset?,
    ) : Tweak() {
        override val key = "on:${preset?.id ?: ""}"
    }
}

/**
 * One route to try. A null [routing] or [padding] leaves the app's setting alone; otherwise
 * [routing] is a `SERVER_ROUTING_*` value and [padding] the Extra TLS Padding switch.
 */
data class TestCase(
    val city: TestCity,
    val protocol: String,
    val port: String,
    val tweak: Tweak = Tweak.AppSetting,
    val routing: String? = null,
    val padding: Boolean? = null,
) {
    val key: String get() = "${city.id}|$protocol|$port|${tweak.key}|${routing ?: "app"}|${padding ?: "app"}"
}

sealed class TestOutcome {
    data class Works(
        val pingMs: Int?,
        val lossPercent: Int,
        val ip: String?,
        val mbps: Double? = null,
        /** Seconds the tunnel held during the stability check; null when the check was off. */
        val stableSeconds: Int? = null,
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

data class RunOptions(
    val stopOnFirstSuccess: Boolean,
    val skipTested: Boolean,
    val slow: Boolean,
    val stability: Boolean,
    val speed: Boolean,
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

/** Working routes first: stable, then lowest loss, then fastest. */
fun List<TestResult>.ranked(): List<TestResult> =
    sortedWith(
        compareBy<TestResult> { if (it.outcome is TestOutcome.Works) 0 else 1 }
            .thenBy { if ((it.outcome as? TestOutcome.Works)?.stableSeconds != null) 0 else 1 }
            .thenBy { (it.outcome as? TestOutcome.Works)?.lossPercent ?: 100 }
            .thenByDescending { (it.outcome as? TestOutcome.Works)?.mbps ?: -1.0 }
            .thenBy { (it.outcome as? TestOutcome.Works)?.pingMs ?: Int.MAX_VALUE },
    )
