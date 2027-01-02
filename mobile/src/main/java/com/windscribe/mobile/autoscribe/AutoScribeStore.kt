package com.windscribe.mobile.autoscribe

import com.windscribe.vpn.Windscribe.Companion.appContext
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps results across app restarts in a private JSON file. */
@Singleton
class AutoScribeStore
    @Inject
    constructor() {
        private val logger = LoggerFactory.getLogger("autoscribe")
        private val file: File get() = File(appContext.filesDir, "autoscribe_results.json")
        private val selectionFile: File get() = File(appContext.filesDir, "autoscribe_selection.json")

        @Synchronized
        fun loadSelectedCityIds(): Set<Int> =
            runCatching {
                if (!selectionFile.exists()) return emptySet()
                val array = JSONArray(selectionFile.readText())
                (0 until array.length()).mapNotNull { runCatching { array.getInt(it) }.getOrNull() }.toSet()
            }.getOrElse {
                logger.warn("Could not read saved selection: ${it.message}")
                emptySet()
            }

        @Synchronized
        fun saveSelectedCityIds(ids: Set<Int>) {
            runCatching {
                val array = JSONArray()
                ids.sorted().forEach { array.put(it) }
                val tmp = File(selectionFile.path + ".tmp")
                tmp.writeText(array.toString())
                tmp.renameTo(selectionFile)
            }.onFailure { logger.warn("Could not save selection: ${it.message}") }
        }

        @Synchronized
        fun load(): List<TestResult> =
            runCatching {
                if (!file.exists()) return emptyList()
                val array = JSONArray(file.readText())
                (0 until array.length()).mapNotNull { runCatching { fromJson(array.getJSONObject(it)) }.getOrNull() }
            }.getOrElse {
                logger.warn("Could not read saved results: ${it.message}")
                emptyList()
            }

        @Synchronized
        fun save(results: List<TestResult>) {
            runCatching {
                val array = JSONArray()
                results.forEach { array.put(toJson(it)) }
                val tmp = File(file.path + ".tmp")
                tmp.writeText(array.toString())
                tmp.renameTo(file)
            }.onFailure { logger.warn("Could not save results: ${it.message}") }
        }

        private fun toJson(r: TestResult): JSONObject =
            JSONObject().apply {
                val c = r.case
                put("cityId", c.city.id)
                put("country", c.city.country)
                put("countryCode", c.city.countryCode)
                put("city", c.city.city)
                put("nick", c.city.nick)
                put("premium", c.city.premium)
                put("protocol", c.protocol)
                put("port", c.port)
                when (val t = c.tweak) {
                    Tweak.AppSetting -> put("tweak", "app")
                    Tweak.Off -> put("tweak", "off")
                    is Tweak.On -> {
                        put("tweak", "on")
                        t.preset?.let {
                            put("presetId", it.id)
                            put("presetTitle", it.title)
                        }
                    }
                }
                c.routing?.let { put("routing", it) }
                c.padding?.let { put("padding", it) }
                put("finishedAt", r.finishedAt)
                when (val o = r.outcome) {
                    is TestOutcome.Works -> {
                        put("works", true)
                        o.pingMs?.let { put("ping", it) }
                        put("loss", o.lossPercent)
                        o.ip?.let { put("ip", it) }
                        o.mbps?.let { put("mbps", it) }
                        o.stableSeconds?.let { put("stable", it) }
                    }

                    is TestOutcome.Fails -> {
                        put("works", false)
                        put("reason", o.reason)
                    }
                }
            }

        private fun fromJson(o: JSONObject): TestResult {
            val city =
                TestCity(
                    id = o.getInt("cityId"),
                    country = o.optString("country"),
                    countryCode = o.optString("countryCode"),
                    city = o.optString("city"),
                    nick = o.optString("nick"),
                    premium = o.optBoolean("premium"),
                )
            val tweak =
                when (o.optString("tweak")) {
                    "off" -> Tweak.Off
                    "on" ->
                        Tweak.On(
                            if (o.has("presetId")) TweakPreset(o.getString("presetId"), o.optString("presetTitle")) else null,
                        )

                    else -> Tweak.AppSetting
                }
            val case =
                TestCase(
                    city = city,
                    protocol = o.getString("protocol"),
                    port = o.getString("port"),
                    tweak = tweak,
                    routing = if (o.has("routing")) o.getString("routing") else null,
                    padding = if (o.has("padding")) o.getBoolean("padding") else null,
                )
            val outcome =
                if (o.optBoolean("works")) {
                    TestOutcome.Works(
                        pingMs = if (o.has("ping")) o.getInt("ping") else null,
                        lossPercent = o.optInt("loss"),
                        ip = if (o.has("ip")) o.getString("ip") else null,
                        mbps = if (o.has("mbps")) o.getDouble("mbps") else null,
                        stableSeconds = if (o.has("stable")) o.getInt("stable") else null,
                    )
                } else {
                    TestOutcome.Fails(o.optString("reason"))
                }
            return TestResult(case, outcome, o.optLong("finishedAt"))
        }
    }
