package com.example.wiprober.mapper.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/** Capability status for optional active BSSID switching hooks. */
enum class SwitchCapability { STOCK_DISABLED, ROOT_AVAILABLE, SHIZUKU_AVAILABLE }

/** Detection thresholds for sticky-client roaming advice. */
data class RoamingAdviceConfig(
    val deltaThresholdDbm: Int = 8,
    val sustainDurationMs: Long = 3_000L,
    val maxHistoryEvents: Int = 100
) {
    init {
        require(deltaThresholdDbm in 1..40) { "deltaThresholdDbm must be in 1..40" }
        require(sustainDurationMs >= 0L) { "sustainDurationMs must be >= 0" }
        require(maxHistoryEvents >= 1) { "maxHistoryEvents must be >= 1" }
    }
}

/** Actionable sticky-client alert when a better same-SSID BSSID persists. */
data class RoamingSuggestion(
    val currentBssid: String,
    val currentSsid: String,
    val currentRssiDbm: Int,
    val targetBssid: String,
    val targetRssiDbm: Int,
    val gainDbm: Int,
    val heldDurationMs: Long,
    val targetFrequencyMhz: Int
)

/** Recorded AP transition with observed latency and drop status. */
data class RoamingEvent(
    val timestampMs: Long,
    val fromBssid: String,
    val toBssid: String,
    val ssid: String,
    val latencyMs: Long,
    val dropped: Boolean,
    val fromRssiDbm: Int,
    val toRssiDbm: Int
)

/** Immutable state exposed by [RoamingAdvisorEngine]. */
data class RoamingAdvisorState(
    val activeBssid: String? = null,
    val activeSsid: String? = null,
    val activeRssiDbm: Int? = null,
    val suggestion: RoamingSuggestion? = null,
    val events: List<RoamingEvent> = emptyList(),
    val switchCapability: SwitchCapability = SwitchCapability.STOCK_DISABLED,
    val lastSwitchMessage: String? = null
)

/** Optional Root/Shizuku-ADB active Wi-Fi switch boundary (disabled on stock Android). */
interface ActiveSwitchExecutor {
    fun detectCapability(): SwitchCapability
    suspend fun requestSwitch(ssid: String, targetBssid: String): Result<String>
}

/**
 * Default safe executor: detects Root (`su`) or Shizuku presence, keeps active switching
 * disabled by default on stock Android, and only invokes `cmd wifi` when explicitly opted in.
 */
class DefaultActiveSwitchExecutor(
    private val activeSwitchEnabled: Boolean = false
) : ActiveSwitchExecutor {
    override fun detectCapability(): SwitchCapability {
        if (!activeSwitchEnabled) return SwitchCapability.STOCK_DISABLED
        val hasShizuku = runCatching { Class.forName("rikka.shizuku.Shizuku") }.isSuccess
        if (hasShizuku) return SwitchCapability.SHIZUKU_AVAILABLE
        val hasSu = SU_PATHS.any { File(it).canExecute() }
        return if (hasSu) SwitchCapability.ROOT_AVAILABLE else SwitchCapability.STOCK_DISABLED
    }

    override suspend fun requestSwitch(ssid: String, targetBssid: String): Result<String> =
        withContext(Dispatchers.IO) {
            val cap = detectCapability()
            if (cap == SwitchCapability.STOCK_DISABLED) {
                return@withContext Result.failure(
                    UnsupportedOperationException("Active roam switching disabled on stock Android")
                )
            }
            if (cap == SwitchCapability.SHIZUKU_AVAILABLE) {
                return@withContext Result.failure(
                    UnsupportedOperationException("Shizuku bridge not bound")
                )
            }
            val safeSsid = ssid.replace("\"", "").replace("'", "")
            val safeBssid = targetBssid.trim()
            if (!BSSID_REGEX.matches(safeBssid)) {
                return@withContext Result.failure(IllegalArgumentException("Invalid BSSID"))
            }
            runCatching {
                val cmd = if (safeSsid.isNotEmpty()) {
                    "cmd wifi connect-network \"$safeSsid\" open -b $safeBssid || cmd wifi reconnect"
                } else {
                    "cmd wifi reconnect"
                }
                val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().use { it.readText().trim() }
                val code = proc.waitFor()
                if (code == 0) out.ifEmpty { "Requested switch to $safeBssid" }
                else error("Switch failed ($code): $out")
            }
        }

    companion object {
        private val SU_PATHS = listOf("/system/xbin/su", "/system/bin/su", "/sbin/su")
        private val BSSID_REGEX = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    }
}

/**
 * Pure JVM-testable sticky-client detector and roam latency/drop logger.
 * Flags a better same-SSID BSSID when it stays `>= +deltaThresholdDbm` for `> sustainDurationMs`.
 */
class RoamingAdvisorEngine(
    private val config: RoamingAdviceConfig = RoamingAdviceConfig(),
    private val switchExecutor: ActiveSwitchExecutor = DefaultActiveSwitchExecutor()
) {
    private val _state = MutableStateFlow(
        RoamingAdvisorState(switchCapability = switchExecutor.detectCapability())
    )
    val state: StateFlow<RoamingAdvisorState> = _state.asStateFlow()

    private var lastConnectedBssid: String? = null
    private var lastConnectedSsid: String? = null
    private var lastConnectedRssi: Int? = null
    private var lastConnectedElapsedMs: Long? = null
    private var droppedAtElapsedMs: Long? = null

    private var candidateBssid: String? = null
    private var candidateSinceElapsedMs: Long? = null

    private val eventHistory = ArrayDeque<RoamingEvent>()

    fun processSample(sample: RfSample): RoamingAdvisorState {
        val nowElapsed = sample.elapsedRealtimeMs
        val connected = sample.wifi.firstOrNull { it.isConnected }
        val prevBssid = lastConnectedBssid

        if (connected == null) {
            if (prevBssid != null && droppedAtElapsedMs == null) {
                droppedAtElapsedMs = nowElapsed
            }
            candidateBssid = null
            candidateSinceElapsedMs = null
            return emit(
                _state.value.copy(
                    activeBssid = null,
                    activeSsid = null,
                    activeRssiDbm = null,
                    suggestion = null
                )
            )
        }

        if (prevBssid != null && prevBssid != connected.bssid) {
            val refStart = droppedAtElapsedMs ?: lastConnectedElapsedMs ?: nowElapsed
            val latencyMs = (nowElapsed - refStart).coerceAtLeast(0L)
            val event = RoamingEvent(
                timestampMs = sample.timestampMs,
                fromBssid = prevBssid,
                toBssid = connected.bssid,
                ssid = connected.ssid.ifBlank { lastConnectedSsid.orEmpty() },
                latencyMs = latencyMs,
                dropped = droppedAtElapsedMs != null,
                fromRssiDbm = lastConnectedRssi ?: connected.rssiDbm,
                toRssiDbm = connected.rssiDbm
            )
            eventHistory.addFirst(event)
            while (eventHistory.size > config.maxHistoryEvents) eventHistory.removeLast()
            droppedAtElapsedMs = null
            candidateBssid = null
            candidateSinceElapsedMs = null
        } else {
            droppedAtElapsedMs = null
        }

        lastConnectedBssid = connected.bssid
        lastConnectedSsid = connected.ssid
        lastConnectedRssi = connected.rssiDbm
        lastConnectedElapsedMs = nowElapsed

        val suggestion = evaluateStickyClient(connected, sample.wifi, nowElapsed)
        return emit(
            _state.value.copy(
                activeBssid = connected.bssid,
                activeSsid = connected.ssid.ifBlank { null },
                activeRssiDbm = connected.rssiDbm,
                suggestion = suggestion,
                events = eventHistory.toList()
            )
        )
    }

    private fun evaluateStickyClient(
        connected: WifiObservation,
        wifi: List<WifiObservation>,
        nowElapsedMs: Long
    ): RoamingSuggestion? {
        if (connected.ssid.isBlank()) {
            candidateBssid = null; candidateSinceElapsedMs = null; return null
        }
        val best = wifi
            .asSequence()
            .filter { !it.isConnected && it.bssid != connected.bssid && it.ssid == connected.ssid }
            .maxByOrNull { it.rssiDbm }
        val gain = best?.let { it.rssiDbm - connected.rssiDbm } ?: Int.MIN_VALUE
        if (best == null || gain < config.deltaThresholdDbm) {
            candidateBssid = null; candidateSinceElapsedMs = null; return null
        }
        if (candidateBssid != best.bssid) {
            candidateBssid = best.bssid
            candidateSinceElapsedMs = nowElapsedMs
            return null
        }
        val heldMs = (nowElapsedMs - (candidateSinceElapsedMs ?: nowElapsedMs)).coerceAtLeast(0L)
        if (heldMs < config.sustainDurationMs) return null
        return RoamingSuggestion(
            currentBssid = connected.bssid,
            currentSsid = connected.ssid,
            currentRssiDbm = connected.rssiDbm,
            targetBssid = best.bssid,
            targetRssiDbm = best.rssiDbm,
            gainDbm = gain,
            heldDurationMs = heldMs,
            targetFrequencyMhz = best.frequencyMhz
        )
    }

    suspend fun triggerActiveSwitch(suggestion: RoamingSuggestion): Result<String> {
        val result = switchExecutor.requestSwitch(suggestion.currentSsid, suggestion.targetBssid)
        val msg = result.fold(onSuccess = { it }, onFailure = { it.message ?: "Switch unavailable" })
        emit(_state.value.copy(lastSwitchMessage = msg, switchCapability = switchExecutor.detectCapability()))
        return result
    }

    fun reset() {
        lastConnectedBssid = null; lastConnectedSsid = null; lastConnectedRssi = null
        lastConnectedElapsedMs = null; droppedAtElapsedMs = null
        candidateBssid = null; candidateSinceElapsedMs = null
        eventHistory.clear()
        emit(RoamingAdvisorState(switchCapability = switchExecutor.detectCapability()))
    }

    private fun emit(next: RoamingAdvisorState): RoamingAdvisorState {
        _state.value = next
        return next
    }
}
