package com.example.wiprober.engine.export

import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PredictiveResult
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.tools.PoeBudgetPlan
import com.example.wiprober.engine.tools.PoeBudgetPlanner
import com.example.wiprober.mapper.engine.ApInterferenceMetrics
import com.example.wiprober.mapper.engine.EstimatedApLocation
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.HeatmapPalette
import com.example.wiprober.mapper.engine.RoamingEvent
import com.example.wiprober.mapper.engine.SessionSampleRecord

/** Immutable input bundle for generating an offline native Android `PdfDocument` audit report. */
data class AuditPdfInput(
    val projectName: String, val clientName: String = "", val floorName: String = "Étage 1",
    val sessionId: String, val generatedAtMs: Long = System.currentTimeMillis(), val deviceModel: String = "Android",
    val samples: List<SessionSampleRecord> = emptyList(), val heatmapGrid: HeatmapGrid? = null,
    val baselineGrid: HeatmapGrid? = null, val deltaGrid: HeatmapGrid? = null, val floorplanImagePath: String? = null,
    val locatedAps: List<EstimatedApLocation> = emptyList(), val unifiEnrichments: Map<String, UnifiApEnrichment> = emptyMap(),
    val placedVirtualAps: List<PlacedAp> = emptyList(), val predictiveResult: PredictiveResult? = null,
    val poeHeadroomPercent: Float = 20f, val securityReport: SecurityAuditReport? = null,
    val photoPins: List<SitePhotoPin> = emptyList(), val roamingEvents: List<RoamingEvent> = emptyList(),
    val palette: HeatmapPalette = HeatmapPalette.THERMAL, val coverageThresholdDbm: Float = -65f,
    val vendorLookup: ((String) -> String?)? = null,
    val detectedWalls: List<WallSegment> = emptyList(),
    val apInterference: Map<String, ApInterferenceMetrics> = emptyMap(),
    val apSpectrumMeta: Map<String, Pair<String, String>> = emptyMap()
)

/** Computed KPI summary embedded on the cover page and returned to callers. */
data class AuditPdfKpis(
    val coveragePctAtThreshold: Double, val thresholdDbm: Float, val meanRssiDbm: Double,
    val minRssiDbm: Double, val maxRssiDbm: Double, val validPointCount: Int,
    val deadzoneCount: Int, val apCount: Int, val baselineCoveragePct: Double? = null,
    val deltaMeanDb: Double? = null, val deltaImprovedPct: Double? = null, val deltaDegradedPct: Double? = null,
    val poePlan: PoeBudgetPlan? = null
)

data class AuditPdfOutput(val bytes: ByteArray, val pageCount: Int, val kpis: AuditPdfKpis)

/** Pure JVM-testable KPI and coverage calculator for [AuditPdfExporter]. */
object AuditPdfSummaryCalculator {
    fun compute(input: AuditPdfInput, resolvedGrid: HeatmapGrid?, resolvedDelta: HeatmapGrid?): AuditPdfKpis {
        val threshold = input.coverageThresholdDbm
        var total = 0; var covered = 0; var sum = 0.0
        var minV = Double.POSITIVE_INFINITY; var maxV = Double.NEGATIVE_INFINITY
        if (resolvedGrid != null && resolvedGrid.rssiDbm.isNotEmpty()) {
            for (v in resolvedGrid.rssiDbm) {
                if (!v.isFinite()) continue
                total++; sum += v; if (v >= threshold) covered++
                val d = v.toDouble()
                if (d < minV) minV = d; if (d > maxV) maxV = d
            }
        } else {
            for (s in input.samples) {
                val v = (s.sample.wifi.firstOrNull { it.isConnected } ?: s.sample.wifi.firstOrNull())?.rssiDbm?.toDouble() ?: continue
                total++; sum += v; if (v >= threshold) covered++
                if (v < minV) minV = v; if (v > maxV) maxV = v
            }
        }
        val baseCov = input.baselineGrid?.let { g ->
            var bt = 0; var bc = 0
            for (v in g.rssiDbm) if (v.isFinite()) { bt++; if (v >= threshold) bc++ }
            if (bt > 0) (bc * 100.0) / bt else null
        }
        var dMean: Double? = null; var dImp: Double? = null; var dDeg: Double? = null
        if (resolvedDelta != null && resolvedDelta.rssiDbm.isNotEmpty()) {
            var dt = 0; var ds = 0.0; var imp = 0; var deg = 0
            for (v in resolvedDelta.rssiDbm) {
                if (!v.isFinite()) continue
                dt++; ds += v; if (v > 1.0f) imp++ else if (v < -1.0f) deg++
            }
            if (dt > 0) { dMean = ds / dt; dImp = (imp * 100.0) / dt; dDeg = (deg * 100.0) / dt }
        }
        val poePlan = if (input.placedVirtualAps.isNotEmpty()) PoeBudgetPlanner.fromPlacedAps(input.placedVirtualAps, input.poeHeadroomPercent) else null
        return AuditPdfKpis(
            if (total > 0) (covered * 100.0) / total else 0.0, threshold, if (total > 0) sum / total else 0.0,
            if (total > 0) minV else 0.0, if (total > 0) maxV else 0.0, total, resolvedGrid?.deadzones?.size ?: 0,
            input.locatedAps.size, baseCov, dMean, dImp, dDeg, poePlan
        )
    }
}
