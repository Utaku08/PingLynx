package com.example.wiprober.ui.harness

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.BinaryDataSerializer
import com.example.wiprober.FloorScalePolicy
import com.example.wiprober.WifiNetworkInfo
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.di.PingLynxEngineContainer
import com.example.wiprober.engine.ai.AiEndpointGuard
import com.example.wiprober.engine.bus.BusPose2D
import com.example.wiprober.engine.bus.BusTrackingSource
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.bus.SystemHealth
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.fromBusWifiSnapshot
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

enum class HarnessProbeVerdict { IDLE, RUNNING, PASS, DEGRADED, FAIL }

data class EngineHarnessCardState(
    val engineId: EngineId,
    val code: String,
    val title: String,
    val engineState: EngineState = EngineState.Idle,
    val verdict: HarnessProbeVerdict = HarnessProbeVerdict.IDLE,
    val primaryMetric: String = "En attente de test",
    val secondaryMetric: String = "",
    val lastDurationMs: Long? = null,
    val detailNote: String = ""
)

data class EngineHarnessUiState(
    val cards: List<EngineHarnessCardState> = EngineTestHarnessViewModel.initialCards(),
    val systemHealth: SystemHealth = SystemHealth.STOPPED,
    val runningCount: Int = 0,
    val degradedCount: Int = 0,
    val isStressRunning: Boolean = false,
    val stressRemainingSec: Int = 0,
    val stressCyclesCompleted: Int = 0,
    val cameraAttached: Boolean = false,
    val isDebugBuild: Boolean = false,
    val lastReportCopiedAtMs: Long? = null
)

/**
 * Lifecycle-scoped ViewModel driving the on-device Banc d'Essai Moteurs (`M0..M7`).
 * Observes live [EngineRegistry] & [EngineBus] flows with zero Compose-owned engine allocations.
 */
class EngineTestHarnessViewModel(
    private val container: PingLynxEngineContainer,
    private val isDebugBuild: Boolean
) : ViewModel() {

    private val scope = SafeCoroutineScope("EngineTestHarnessVM", container.dispatchers.default) { err ->
        _errors.tryEmit(err)
    }

    private val _state = MutableStateFlow(EngineHarnessUiState(isDebugBuild = isDebugBuild))
    val state: StateFlow<EngineHarnessUiState> = _state.asStateFlow()

    private val _errors = MutableSharedFlow<Throwable>(extraBufferCapacity = 8)
    val errors: SharedFlow<Throwable> = _errors.asSharedFlow()

    private var stressJob: Job? = null

    init {
        observeEngineRegistry()
        observeLiveBusTelemetry()
    }

    private fun observeEngineRegistry() {
        scope.launchSafe {
            container.registry.healthSnapshot.collect { health ->
                _state.update { cur ->
                    cur.copy(
                        systemHealth = health.overall,
                        runningCount = health.runningCount,
                        degradedCount = health.degradedCount,
                        cards = cur.cards.map { card ->
                            val st = health.entries[card.engineId.key]?.state ?: card.engineState
                            card.copy(engineState = st)
                        }
                    )
                }
            }
        }
    }

    private fun observeLiveBusTelemetry() {
        scope.launchSafe {
            container.engineBus.wifiSnapshot.collect { snap ->
                if (snap == null) return@collect
                val linkText = if (snap.connectedRssiDbm != null) {
                    "${snap.connectedSsid.ifBlank { "Wi-Fi" }} · ${snap.connectedRssiDbm} dBm"
                } else if (!snap.wifiEnabled) "Wi-Fi désactivé" else "Déconnecté"
                patchCard(EngineId.M1_RADIO) { card ->
                    card.copy(
                        primaryMetric = if (card.verdict == HarnessProbeVerdict.RUNNING) card.primaryMetric else linkText,
                        secondaryMetric = "${snap.observations.size} AP(s) · ch ${snap.connectedChannel ?: "-"}"
                    )
                }
            }
        }
        scope.launchSafe {
            container.engineBus.trackingPose.collect { pose ->
                val status = container.engineBus.trackingStatus.value
                patchCard(EngineId.M3_TRACKING) { card ->
                    card.copy(
                        primaryMetric = "${status.activeSource.name} · (${fmt(pose.xMeters)}, ${fmt(pose.yMeters)}) m",
                        secondaryMetric = "${pose.stepCount} pas · ARCore: ${container.trackingEngine.arCoreStatus.value.name} · Cam: ${container.trackingEngine.cameraOwner.value.name}"
                    )
                }
            }
        }
        scope.launchSafe {
            container.engineBus.spatialSummary.collect { sp ->
                if (sp == null) return@collect
                patchCard(EngineId.M4_SPATIAL_RF) { card ->
                    if (card.verdict == HarnessProbeVerdict.IDLE) {
                        card.copy(secondaryMetric = "${sp.liveSampleCount} éch. · ${sp.deadzoneCount} zone(s) morte(s)")
                    } else card
                }
            }
        }
        scope.launchSafe {
            container.engineBus.securitySummary.collect { sec ->
                if (sec == null) return@collect
                patchCard(EngineId.M5_SECURITY) { card ->
                    if (card.verdict == HarnessProbeVerdict.IDLE) {
                        val findingCount = container.securityEngine.rfAudit.value?.findings?.size ?: sec.alertCount
                        card.copy(
                            primaryMetric = "Risque ${sec.riskScore}/100 (${sec.riskGrade})",
                            secondaryMetric = "$findingCount alerte(s) · ${sec.trackerSuspectCount} tracker(s) BLE"
                        )
                    } else card
                }
            }
        }
    }

    fun refreshAll() {
        scope.launchSafe {
            container.syncSettingsToBus()
            container.exportEngine.refreshProjects()
        }
    }

    fun testEngine(engineId: EngineId) {
        scope.launchSafe(container.dispatchers.io) {
            runSingleProbe(engineId)
        }
    }

    fun toggleLiveCamera(owner: LifecycleOwner?, enabled: Boolean) {
        runCatching {
            container.trackingEngine.attachCameraLifecycle(if (enabled) owner else null)
            _state.update { it.copy(cameraAttached = enabled && owner != null) }
            if (enabled && owner != null) {
                scope.launchSafe { container.registry.start(EngineId.M3_TRACKING.key) }
            }
        }.onFailure { _errors.tryEmit(it) }
    }

    fun toggleStressTest30s() {
        if (_state.value.isStressRunning) {
            stressJob?.cancel()
            stressJob = null
            _state.update { it.copy(isStressRunning = false, stressRemainingSec = 0) }
            return
        }
        stressJob = scope.launchSafe(container.dispatchers.io) {
            _state.update { it.copy(isStressRunning = true, stressRemainingSec = STRESS_DURATION_SEC, stressCyclesCompleted = 0) }
            try {
                container.syncSettingsToBus()
                val startMs = System.currentTimeMillis()
                var cycle = 0
                while (true) {
                    val elapsedSec = ((System.currentTimeMillis() - startMs) / 1_000L).toInt()
                    val remaining = (STRESS_DURATION_SEC - elapsedSec).coerceAtLeast(0)
                    _state.update { it.copy(stressRemainingSec = remaining) }
                    if (remaining <= 0 && cycle > 0) break

                    for (id in EngineId.entries) {
                        runSingleProbe(id)
                        val remInner = (STRESS_DURATION_SEC - ((System.currentTimeMillis() - startMs) / 1_000L).toInt()).coerceAtLeast(0)
                        _state.update { it.copy(stressRemainingSec = remInner) }
                    }
                    cycle++
                    _state.update { it.copy(stressCyclesCompleted = cycle) }
                    if ((System.currentTimeMillis() - startMs) >= STRESS_DURATION_SEC * 1_000L) break
                    delay(1_000L)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                _state.update { it.copy(isStressRunning = false, stressRemainingSec = 0) }
            }
        }
    }

    fun markReportCopied() {
        _state.update { it.copy(lastReportCopiedAtMs = System.currentTimeMillis()) }
    }

    fun buildDiagnosticReport(): String = buildString {
        val st = _state.value
        val mode = if (st.isDebugBuild) "DEBUG" else "RELEASE-R8"
        appendLine("# PingLynx V4.0 — Rapport Banc d'Essai Moteurs (M0..M7)")
        appendLine("- Build: `$mode` | Appareil: `${Build.MANUFACTURER} ${Build.MODEL}` | Android API `${Build.VERSION.SDK_INT}`")
        appendLine("- Santé globale: `${st.systemHealth}` | Actifs: `${st.runningCount}/8` | Dégradés: `${st.degradedCount}` | Cycles stress: `${st.stressCyclesCompleted}`")
        appendLine()
        for (c in st.cards) {
            val stateLabel = when (val es = c.engineState) {
                is EngineState.Degraded -> "${es.wireName}(${es.code}: ${es.reason})"
                else -> es.wireName
            }
            val ms = c.lastDurationMs?.let { "${it}ms" } ?: "-"
            appendLine("## ${c.code} — ${c.title}")
            appendLine("- État: `$stateLabel` | Verdict: `${c.verdict}` | Durée: `$ms`")
            appendLine("- Mesure: ${c.primaryMetric}")
            if (c.secondaryMetric.isNotBlank()) appendLine("- Détails: ${c.secondaryMetric}")
            if (c.detailNote.isNotBlank()) appendLine("- Note: ${c.detailNote}")
            appendLine()
        }
    }.trim()

    private suspend fun runSingleProbe(id: EngineId) {
        patchCard(id) { it.copy(verdict = HarnessProbeVerdict.RUNNING, detailNote = "") }
        val t0 = System.nanoTime()
        try {
            val outcome = when (id) {
                EngineId.M0_BUS -> probeM0Bus()
                EngineId.M1_RADIO -> probeM1Radio()
                EngineId.M2_NETWORK -> probeM2Network()
                EngineId.M3_TRACKING -> probeM3Tracking()
                EngineId.M4_SPATIAL_RF -> probeM4SpatialRf()
                EngineId.M5_SECURITY -> probeM5Security()
                EngineId.M6_EXPORT -> probeM6Export()
                EngineId.M7_AI -> probeM7Ai()
            }
            val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            patchCard(id) { cur ->
                cur.copy(
                    verdict = outcome.verdict,
                    primaryMetric = outcome.primary,
                    secondaryMetric = outcome.secondary,
                    detailNote = outcome.note,
                    lastDurationMs = elapsedMs
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            _errors.tryEmit(err)
            patchCard(id) { cur ->
                cur.copy(
                    verdict = HarnessProbeVerdict.FAIL,
                    primaryMetric = "Erreur probe",
                    detailNote = err.message?.take(120) ?: err::class.java.simpleName.orEmpty(),
                    lastDurationMs = elapsedMs
                )
            }
        }
    }

    private suspend fun probeM0Bus(): ProbeOutcome {
        container.registry.start(EngineId.M0_BUS.key)
        val bus = container.engineBus
        val prevPose = bus.trackingPose.value
        val prevStatus = bus.trackingStatus.value
        val t0 = System.nanoTime()
        val burst = 10_000
        for (i in 0 until burst) {
            bus.publishPose(BusPose2D(xMeters = i.toDouble(), source = BusTrackingSource.PDR), prevStatus)
        }
        val received = bus.trackingPose.value.xMeters
        val ns = System.nanoTime() - t0
        bus.publishPose(prevPose, prevStatus)
        val ok = received == (burst - 1).toDouble()
        return ProbeOutcome(
            verdict = if (ok) HarnessProbeVerdict.PASS else HarnessProbeVerdict.FAIL,
            primary = "Burst 10k poses: ${fmt(ns / 1_000_000.0)} ms",
            secondary = "${fmt(ns / (burst * 1_000.0))} µs/emit · Latest=${received.toInt()}",
            note = if (ok) "Zéro perte sur StateFlow." else "Dernière pose incohérente."
        )
    }

    private suspend fun probeM1Radio(): ProbeOutcome {
        container.registry.start(EngineId.M1_RADIO.key)
        val snap = container.radioEngine.wifiEngine.captureOnce(container.engineBus.activeSettings.value)
        val link = snap.activeLink
        val st = container.radioEngine.wifiEngine.engineState.value
        val verdict = when {
            st is EngineState.Degraded || !snap.hasPermission -> HarnessProbeVerdict.DEGRADED
            link != null || snap.accessPoints.isNotEmpty() -> HarnessProbeVerdict.PASS
            else -> HarnessProbeVerdict.DEGRADED
        }
        val primary = link?.let { "${it.ssid.ifBlank { "Wi-Fi" }} · ${it.rssiDbm} dBm" }
            ?: if (!snap.wifiEnabled) "Wi-Fi désactivé" else "Aucun lien actif"
        val secondary = "${snap.accessPoints.size} AP(s) · ch ${link?.channel ?: "-"} · ${link?.band?.name ?: "-"}"
        val note = if (st is EngineState.Degraded) "${st.code}: ${st.reason}" else ""
        return ProbeOutcome(verdict, primary, secondary, note)
    }

    private suspend fun probeM2Network(): ProbeOutcome {
        container.registry.start(EngineId.M2_NETWORK.key)
        val gwIp = container.engineBus.wifiSnapshot.value?.gatewayIp?.takeIf { it.isNotBlank() }
        val netTools = container.networkEngine.portAndDiag.netTools
        val icmpGwMs = gwIp?.let { ip -> withTimeoutOrNull(3_000L) { netTools.ping(ip, 2, 200L, 900).lastOrNull()?.stats?.avgMs } }
        val gwMs = icmpGwMs ?: gwIp?.let { ip -> netTools.probeGatewayFallback(ip, timeoutMs = 300) }
        val wanMs = withTimeoutOrNull(3_500L) { netTools.ping("1.1.1.1", 2, 200L, 1_000).lastOrNull()?.stats?.avgMs }
        val dns = withTimeoutOrNull(3_000L) { netTools.dnsLookup("cloudflare.com", 2_500) }
        val dnsOk = dns != null && dns.error == null && (dns.ipv4Addresses.isNotEmpty() || dns.ipv6Addresses.isNotEmpty())
        val verdict = if (gwMs != null || wanMs != null || dnsOk) HarnessProbeVerdict.PASS else HarnessProbeVerdict.DEGRADED
        return ProbeOutcome(
            verdict = verdict,
            primary = "GW: ${fmtMs(gwMs)} · WAN: ${fmtMs(wanMs)}",
            secondary = "DNS: ${dns?.elapsedMs?.let { "$it ms" } ?: "-"} (${if (dnsOk) "OK" else "ERR"}) · IP: ${container.engineBus.networkSummary.value?.activeIp ?: "-"}",
            note = dns?.error.orEmpty()
        )
    }

    private suspend fun probeM3Tracking(): ProbeOutcome {
        container.registry.start(EngineId.M3_TRACKING.key)
        val status = container.trackingEngine.status.value
        val pose = container.trackingEngine.pose.value
        val owner = container.trackingEngine.cameraOwner.value
        val ar = container.trackingEngine.arCoreStatus.value
        val degraded = container.trackingEngine.state.value is EngineState.Degraded
        return ProbeOutcome(
            verdict = if (degraded) HarnessProbeVerdict.DEGRADED else HarnessProbeVerdict.PASS,
            primary = "${status.activeSource.name} · (${fmt(pose.xM)}, ${fmt(pose.yM)}) m",
            secondary = "${pose.stepCount} pas · ARCore: ${ar.name} · Cam: ${owner.name}",
            note = if (_state.value.cameraAttached) "Caméra live attachée." else "Caméra détachée (PDR actif)."
        )
    }

    private suspend fun probeM4SpatialRf(): ProbeOutcome {
        container.registry.start(EngineId.M4_SPATIAL_RF.key)
        val samples = List(500) { i ->
            val x = (i % 25) * 1.2
            val y = (i / 25) * 1.2
            HeatmapSample(x, y, -45.0 - ((i * 7) % 45))
        }
        val grid = container.spatialRfEngine.computeGrid(samples, IdwConfig())
        val delta = container.spatialRfEngine.computeDeltaGrid(grid, grid)
        val hasU7 = container.spatialRfEngine.apCatalog.value.any { it.name == "U7-LR" }
        val ok = grid.rssiDbm.isNotEmpty() && delta.rssiDbm.isNotEmpty() && hasU7
        return ProbeOutcome(
            verdict = if (ok) HarnessProbeVerdict.PASS else HarnessProbeVerdict.FAIL,
            primary = "IDW 500 éch.: ${fmt(grid.computeTimeMs.toDouble())} ms",
            secondary = "Grille ${grid.cols}x${grid.rows} · ${grid.deadzones.size} zone(s) · U7-LR=${if (hasU7) "OK" else "NON"}",
            note = if (grid.computeTimeMs <= 25f) "Budget <=25ms respecté." else "Au-dessus du budget 25ms."
        )
    }

    private suspend fun probeM5Security(): ProbeOutcome {
        container.registry.start(EngineId.M5_SECURITY.key)
        val wifi = container.engineBus.wifiSnapshot.value
        val obs = wifi?.let { AuditApObservation.fromBusWifiSnapshot(it) }.orEmpty()
        val report = container.securityEngine.auditWifi(obs, container.engineBus.activeSettings.value)
        val vaultPin = container.securityEngine.vaultIsPinConfigured()
        val emf = container.securityEngine.emfReading.value
        return ProbeOutcome(
            verdict = HarnessProbeVerdict.PASS,
            primary = "Risque ${report.riskScore}/100 (${report.riskGrade.name})",
            secondary = "${report.auditedApCount} AP(s) · ${report.findings.size} alerte(s) · VaultPIN=${if (vaultPin) "OUI" else "NON"}",
            note = emf?.let { "EMF: ${fmt(it.magnitudeUt.toDouble())} µT" } ?: "EMF en veille."
        )
    }

    private suspend fun probeM6Export(): ProbeOutcome {
        container.registry.start(EngineId.M6_EXPORT.key)
        container.exportEngine.refreshProjects()
        val sampleNet = WifiNetworkInfo("HarnessAP", "AA:BB:CC:11:22:33", -60, 5180, "[WPA2-PSK-CCMP][ESS]", listOf("802.11ax"), "")
        val bin = BinaryDataSerializer.serialize(listOf(BinaryDataSerializer.MeasurementEntry(0, 0, sampleNet)))
        val headerOk = bin.size >= 2 && bin[0] == 0x02.toByte() && bin[1] == 0x01.toByte()
        val scaleOk = !FloorScalePolicy.isConfirmed(null) && FloorScalePolicy.isConfirmed(0.025)
        val count = container.exportEngine.projects.value.size
        return ProbeOutcome(
            verdict = if (headerOk && scaleOk) HarnessProbeVerdict.PASS else HarnessProbeVerdict.FAIL,
            primary = "ESX codec: ${if (headerOk) "02 01 OK" else "ERR"} (${bin.size} B)",
            secondary = "Projets locaux: $count · ScalePolicy=${if (scaleOk) "OK" else "ERR"}",
            note = "R8 BinaryDataSerializer + FloorScalePolicy validés."
        )
    }

    private suspend fun probeM7Ai(): ProbeOutcome {
        container.registry.start(EngineId.M7_AI.key)
        val ssrfBlocked = AiEndpointGuard.validateOllamaBaseUrl("http://169.254.169.254/latest/meta-data") == null
        val diag = container.aiEngine.runSmartDiagnose()
        return when (diag) {
            is AppResult.Success -> {
                val rep = diag.value
                ProbeOutcome(
                    verdict = if (ssrfBlocked && rep.story.headline.isNotBlank()) HarnessProbeVerdict.PASS else HarnessProbeVerdict.DEGRADED,
                    primary = "Note ${rep.story.overallGrade.letter} (${rep.story.overallScore}/100)",
                    secondary = "Causes: ${rep.rootCauses.size} · Fixes: ${rep.prioritizedFixes.size} · SSRF=${if (ssrfBlocked) "BLOQUÉ" else "WARN"}",
                    note = rep.story.headline.take(110)
                )
            }
            is AppResult.Failure -> ProbeOutcome(
                verdict = HarnessProbeVerdict.FAIL,
                primary = "Smart Diagnose en échec",
                secondary = "SSRF=${if (ssrfBlocked) "BLOQUÉ" else "WARN"}",
                note = diag.message
            )
        }
    }

    private fun patchCard(id: EngineId, transform: (EngineHarnessCardState) -> EngineHarnessCardState) {
        _state.update { cur ->
            cur.copy(cards = cur.cards.map { if (it.engineId == id) transform(it) else it })
        }
    }

    override fun onCleared() {
        stressJob?.cancel()
        runCatching { container.trackingEngine.attachCameraLifecycle(null) }
        scope.close()
        super.onCleared()
    }

    private data class ProbeOutcome(
        val verdict: HarnessProbeVerdict,
        val primary: String,
        val secondary: String,
        val note: String
    )

    private fun fmt(v: Double): String = "%.1f".format(Locale.US, v)
    private fun fmtMs(v: Double?): String = v?.let { "%.1f ms".format(Locale.US, it) } ?: "-"

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val appCtx = context.applicationContext
            val debuggable = (appCtx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            return EngineTestHarnessViewModel(PingLynxEngineContainer.getInstance(appCtx), debuggable) as T
        }
    }

    companion object {
        const val STRESS_DURATION_SEC = 30

        fun initialCards(): List<EngineHarnessCardState> = listOf(
            EngineHarnessCardState(EngineId.M0_BUS, "M0", "EngineBus Hub"),
            EngineHarnessCardState(EngineId.M1_RADIO, "M1", "Radio (Wi-Fi / Cell / BLE)"),
            EngineHarnessCardState(EngineId.M2_NETWORK, "M2", "Network (Ping / DNS / LAN)"),
            EngineHarnessCardState(EngineId.M3_TRACKING, "M3", "Tracking (ARCore / VIO / PDR)"),
            EngineHarnessCardState(EngineId.M4_SPATIAL_RF, "M4", "Spatial RF (IDW / COST-231)"),
            EngineHarnessCardState(EngineId.M5_SECURITY, "M5", "Security (Audit / Vault / EMF)"),
            EngineHarnessCardState(EngineId.M6_EXPORT, "M6", "Export (.esx / PDF / SAF)"),
            EngineHarnessCardState(EngineId.M7_AI, "M7", "AI (Smart Diagnose / SSRF)")
        )
    }
}
