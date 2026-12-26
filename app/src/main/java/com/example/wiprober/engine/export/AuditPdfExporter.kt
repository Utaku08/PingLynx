package com.example.wiprober.engine.export

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.example.wiprober.WifiRadioModel
import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PredictiveResult
import com.example.wiprober.engine.security.FindingSeverity
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.tools.PoeBudgetPlan
import com.example.wiprober.engine.tools.PoeBudgetPlanner
import com.example.wiprober.mapper.engine.EstimatedApLocation
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.HeatmapPalette
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import com.example.wiprober.mapper.engine.IdwHeatmapEngine
import com.example.wiprober.mapper.engine.RoamingEvent
import com.example.wiprober.mapper.engine.SessionSampleRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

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
    val vendorLookup: ((String) -> String?)? = null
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

/** 100% offline multi-page client audit PDF exporter built on native Android [PdfDocument]. */
class AuditPdfExporter(
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    suspend fun exportToBytes(input: AuditPdfInput): AuditPdfOutput = withContext(ioDispatcher) {
        val baos = ByteArrayOutputStream(64 * 1024)
        val out = renderToStream(input, baos)
        AuditPdfOutput(baos.toByteArray(), out.pageCount, out.kpis)
    }

    suspend fun exportToStream(input: AuditPdfInput, output: OutputStream): AuditPdfOutput =
        withContext(ioDispatcher) { renderToStream(input, output) }

    private fun renderToStream(input: AuditPdfInput, output: OutputStream): AuditPdfOutput {
        val resolvedGrid = input.heatmapGrid ?: buildFallbackGrid(input.samples)
        val resolvedDelta = input.deltaGrid ?: if (input.baselineGrid != null && resolvedGrid != null) {
            idwEngine.computeDeltaGrid(input.baselineGrid, resolvedGrid)
        } else null
        val kpis = AuditPdfSummaryCalculator.compute(input, resolvedGrid, resolvedDelta)
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(input.generatedAtMs))
        val doc = PdfDocument()
        val ctx = PdfCtx(doc, input, dateStr)
        try {
            drawCoverPage(ctx, kpis)
            if (resolvedGrid != null && resolvedGrid.cols > 0 && resolvedGrid.rows > 0) drawHeatmapPage(ctx, resolvedGrid, resolvedDelta, kpis)
            drawApAndBomSection(ctx, kpis)
            input.securityReport?.let { drawSecuritySection(ctx, it) }
            if (input.photoPins.isNotEmpty()) drawPhotoPinsSection(ctx, input.photoPins)
            ctx.finishCurrent(); doc.writeTo(output); output.flush()
            return AuditPdfOutput(ByteArray(0), ctx.pageNumber, kpis)
        } finally { doc.close() }
    }

    private fun drawCoverPage(ctx: PdfCtx, kpis: AuditPdfKpis) {
        val c = ctx.startPage("Rapport d'Audit Wi-Fi / RF"); val input = ctx.input
        c.drawRoundRect(RectF(MARGIN, 28f, PAGE_W - MARGIN, 168f), 8f, 8f, paintFill(C_DARK))
        c.drawText("PINGLYNX • AUDIT SITE WI-FI / RF", MARGIN + 18f, 58f, paintText(9f, C_CYAN, true))
        c.drawText(trunc(input.projectName.ifBlank { "Projet sans nom" }, 40), MARGIN + 18f, 92f, paintText(20f, Color.WHITE, true))
        c.drawText("Étage : ${trunc(input.floorName, 44)}", MARGIN + 18f, 118f, paintText(12f, 0xFFCBD5E1.toInt(), false))
        if (input.clientName.isNotBlank()) c.drawText("Client : ${trunc(input.clientName, 48)}", MARGIN + 18f, 138f, paintText(11f, 0xFF94A3B8.toInt(), false))
        c.drawText("Généré offline le ${ctx.dateStr}", MARGIN + 18f, 156f, paintText(9f, 0xFF64748B.toInt(), false))

        var y = 192f; val gap = 10f; val cardW = (CONTENT_W - gap) / 2f; val cardH = 82f
        val kpiCol = when { kpis.coveragePctAtThreshold >= 90.0 -> C_GREEN; kpis.coveragePctAtThreshold >= 75.0 -> C_AMBER; else -> C_RED }
        drawKpiCard(c, MARGIN, y, cardW, cardH, "COUVERTURE >= ${kpis.thresholdDbm.toInt()} dBm", String.format(Locale.US, "%.1f %%", kpis.coveragePctAtThreshold), "${kpis.validPointCount} pts évalués", kpiCol)
        drawKpiCard(c, MARGIN + cardW + gap, y, cardW, cardH, "RSSI MOYEN (MIN / MAX)", String.format(Locale.US, "%.1f dBm", kpis.meanRssiDbm), String.format(Locale.US, "%.0f / %.0f dBm", kpis.minRssiDbm, kpis.maxRssiDbm), C_CYAN_DARK)
        y += cardH + gap
        drawKpiCard(c, MARGIN, y, cardW, cardH, "APs DÉTECTÉS / ZONES MORTES", "${kpis.apCount} AP  •  ${kpis.deadzoneCount} ZM", "${input.photoPins.size} photo pin(s)  •  ${input.roamingEvents.size} roam(s)", C_DARK)
        val secCol = when (input.securityReport?.riskGrade) { RiskGrade.LOW -> C_GREEN; RiskGrade.MODERATE -> C_AMBER; RiskGrade.HIGH, RiskGrade.CRITICAL -> C_RED; null -> C_MUTED }
        drawKpiCard(c, MARGIN + cardW + gap, y, cardW, cardH, "AUDIT SÉCURITÉ RF", input.securityReport?.let { "${it.riskScore} / 100" } ?: "N/A", input.securityReport?.let { "${it.riskGrade.name} (${it.findings.size} alertes)" } ?: "Non exécuté", secCol)
        y += cardH + 18f

        kpis.deltaMeanDb?.let { dm ->
            val box = RectF(MARGIN, y, PAGE_W - MARGIN, y + 58f)
            c.drawRoundRect(box, 6f, 6f, paintFill(0xFFF1F5F9.toInt())); c.drawRoundRect(box, 6f, 6f, paintStroke(C_BORDER, 0.8f))
            c.drawText("DELTA AVANT / APRÈS", MARGIN + 12f, y + 18f, paintText(8.5f, C_MUTED, true))
            c.drawText(String.format(Locale.US, "Moyenne : %+.1f dB   |   Amélioré (>+1 dB) : %.1f %%   |   Dégradé (<-1 dB) : %.1f %%", dm, kpis.deltaImprovedPct ?: 0.0, kpis.deltaDegradedPct ?: 0.0), MARGIN + 12f, y + 39f, paintText(10.2f, C_DARK, true))
            y += 72f
        }
        val meta = listOf(
            "Session ID" to trunc(input.sessionId, 48), "Terminal" to trunc(input.deviceModel, 48),
            "Échantillons bruts" to "${input.samples.size}", "Palette heatmap" to input.palette.name,
            "Enrichissement UniFi" to "${input.unifiEnrichments.size} BSSID(s)",
            "Budget PoE simulé" to (kpis.poePlan?.let { String.format(Locale.US, "%.1f W (requis %.1f W)", it.totalDrawWatts, it.requiredBudgetWatts) } ?: "N/A")
        )
        c.drawText("RÉSUMÉ TECHNIQUE", MARGIN, y + 12f, paintText(9f, C_MUTED, true)); y += 20f
        for ((k, v) in meta) {
            c.drawLine(MARGIN, y + 18f, PAGE_W - MARGIN, y + 18f, paintStroke(C_BORDER, 0.5f))
            c.drawText(k, MARGIN + 4f, y + 12f, paintText(9.5f, C_MUTED, false))
            c.drawText(v, MARGIN + 160f, y + 12f, paintText(9.5f, C_DARK, true)); y += 22f
        }
        ctx.y = y
    }

    private fun drawHeatmapPage(ctx: PdfCtx, grid: HeatmapGrid, delta: HeatmapGrid?, kpis: AuditPdfKpis) {
        val c = ctx.startPage("Cartographie RF & Delta"); var y = ctx.y
        c.drawText("Heatmap RSSI mesurée / interpolée", MARGIN, y + 12f, paintText(11f, C_DARK, true)); y += 20f
        val mapH = if (delta != null) 250f else 390f; val mapRect = RectF(MARGIN, y, PAGE_W - MARGIN, y + mapH)
        val heatBmp = renderHeatmapBitmap(grid, ctx.input.palette, false)
        val floorBmp = ctx.input.floorplanImagePath?.let { decodeBoundedBitmap(it, 960) }
        try {
            c.drawRect(mapRect, paintFill(0xFFE2E8F0.toInt()))
            floorBmp?.let { c.drawBitmap(it, null, mapRect, paintAlpha(185)) }
            c.drawBitmap(heatBmp, null, mapRect, paintAlpha(if (floorBmp != null) 185 else 255))
            drawMapMarkers(c, mapRect, grid, ctx.input.locatedAps); c.drawRect(mapRect, paintStroke(C_BORDER, 0.8f))
        } finally { heatBmp.recycle(); floorBmp?.recycle() }
        y += mapH + 8f; drawColorBar(c, MARGIN, y, CONTENT_W, 12f, ctx.input.palette, false, "-90 dBm", "-65 dBm", "-35 dBm"); y += 32f
        if (delta != null && delta.cols > 0 && delta.rows > 0) {
            c.drawText("Delta Avant / Après (dB)", MARGIN, y + 12f, paintText(11f, C_DARK, true)); y += 20f
            val dRect = RectF(MARGIN, y, PAGE_W - MARGIN, y + 230f)
            val dBmp = renderHeatmapBitmap(delta, ctx.input.palette, true)
            try { c.drawRect(dRect, paintFill(0xFFE2E8F0.toInt())); c.drawBitmap(dBmp, null, dRect, null); c.drawRect(dRect, paintStroke(C_BORDER, 0.8f)) }
            finally { dBmp.recycle() }
            y += 238f; drawColorBar(c, MARGIN, y, CONTENT_W, 12f, ctx.input.palette, true, "-15 dB (dégradé)", "0 dB", "+15 dB (amélioré)"); y += 26f
            kpis.deltaMeanDb?.let { dm ->
                c.drawText(String.format(Locale.US, "Delta moyen : %+.1f dB • Amélioré : %.1f %% • Dégradé : %.1f %%", dm, kpis.deltaImprovedPct ?: 0.0, kpis.deltaDegradedPct ?: 0.0), MARGIN, y + 10f, paintText(9f, C_MUTED, false))
            }
        }
        ctx.y = y
    }

    private fun drawApAndBomSection(ctx: PdfCtx, kpis: AuditPdfKpis) {
        var c = ctx.startPage("Points d'Accès & Budget PoE"); var y = ctx.y
        c.drawText("APs détectés (${ctx.input.locatedAps.size})", MARGIN, y + 12f, paintText(11f, C_DARK, true)); y += 20f
        val cols = floatArrayOf(102f, 88f, 76f, 44f, 52f, 161f)
        val headers = arrayOf("SSID", "BSSID", "Constructeur", "Bande", "Max dBm", "UniFi (Nom / Port / PoE / Sta)")
        y = drawTableHeader(c, MARGIN, y, cols, headers)
        if (ctx.input.locatedAps.isEmpty()) {
            c.drawText("Aucun AP localisé.", MARGIN + 6f, y + 13f, paintText(8.5f, C_MUTED, false)); y += 20f
        } else ctx.input.locatedAps.take(80).forEachIndexed { idx, ap ->
            if (y + 18f > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("Points d'Accès (suite)"); y = drawTableHeader(c, MARGIN, ctx.y, cols, headers) }
            val norm = WifiRadioModel.normalizeBssid(ap.bssid) ?: ap.bssid.uppercase(Locale.ROOT)
            val unifiTxt = ctx.input.unifiEnrichments[norm]?.let {
                "${trunc(it.apName, 14)} • ${it.uplinkPort?.let { p -> "P$p" } ?: "-"} • ${it.poeWatts?.let { w -> String.format(Locale.US, "%.1fW", w) } ?: "-"} • ${(it.vapClientCount ?: it.apTotalClients)?.toString() ?: "-"}c"
            } ?: "-"
            y = drawTableRow(c, MARGIN, y, cols, arrayOf(
                trunc(ap.ssid.ifBlank { "<hidden>" }, 18), norm, trunc(ctx.input.vendorLookup?.invoke(norm) ?: "-", 14),
                "${ap.band.name.removePrefix("GHZ_").replace('_', '.')}G", "${ap.maxRssiDbm} dBm", trunc(unifiTxt, 30)
            ), idx % 2 == 1)
        }
        y += 20f
        kpis.poePlan?.let { plan ->
            if (y + 110f > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("BOM & Budget PoE"); y = ctx.y }
            c.drawText("Simulation Prédictive — BOM & Budget PoE", MARGIN, y + 12f, paintText(11f, C_DARK, true)); y += 20f
            val bCols = floatArrayOf(128f, 92f, 45f, 88f, 75f, 95f)
            val bHeaders = arrayOf("Modèle AP", "Vendeur", "Qté", "Standard", "Unit. W", "Total W")
            y = drawTableHeader(c, MARGIN, y, bCols, bHeaders)
            plan.lines.forEachIndexed { idx, line ->
                if (y + 18f > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("BOM & Budget PoE (suite)"); y = drawTableHeader(c, MARGIN, ctx.y, bCols, bHeaders) }
                y = drawTableRow(c, MARGIN, y, bCols, arrayOf(
                    trunc(line.modelName, 22), trunc(line.vendor, 16), "${line.quantity}", trunc(line.poeStandard.label, 16),
                    String.format(Locale.US, "%.1f W", line.unitMaxWatts), String.format(Locale.US, "%.1f W", line.lineMaxWatts)
                ), idx % 2 == 1)
            }
            y += 10f
            val swText = plan.recommendedSwitch?.let { "${it.switchCount}× ${it.spec.modelLabel} (${String.format(Locale.US, "%.0f%%", it.loadPercent)})" } ?: "N/A"
            c.drawText(String.format(Locale.US, "Ports: %d  |  Conso: %.1f W  |  Marge +%.0f%%: %.1f W  |  Requis: %.1f W", plan.totalPorts, plan.totalDrawWatts, plan.headroomPercent, plan.headroomWatts, plan.requiredBudgetWatts), MARGIN + 2f, y + 10f, paintText(9f, C_DARK, true))
            c.drawText("Switch recommandé : $swText", MARGIN + 2f, y + 24f, paintText(9f, C_MUTED, false))
            ctx.input.predictiveResult?.let { pr ->
                c.drawText(String.format(Locale.US, "Couverture prédictive >= %.0f dBm : %.1f %% (RSSI moy. %.1f dBm)", pr.coverageThresholdDbm, pr.coveragePctAboveThreshold, pr.meanRssiDbm), MARGIN + 2f, y + 38f, paintText(9f, C_CYAN_DARK, true))
            }
            y += 46f
        }
        ctx.y = y
    }

    private fun drawSecuritySection(ctx: PdfCtx, report: SecurityAuditReport) {
        var c = ctx.startPage("Audit de Sécurité RF"); var y = ctx.y
        val gradeCol = when (report.riskGrade) { RiskGrade.LOW -> C_GREEN; RiskGrade.MODERATE -> C_AMBER; RiskGrade.HIGH, RiskGrade.CRITICAL -> C_RED }
        c.drawText("Score de risque : ${report.riskScore}/100 (${report.riskGrade.name})  •  ${report.auditedApCount} APs audités  •  ${report.malformedIeCount} IE malformés", MARGIN, y + 12f, paintText(10f, gradeCol, true)); y += 20f
        c.drawRoundRect(RectF(MARGIN, y, PAGE_W - MARGIN, y + 10f), 4f, 4f, paintFill(0xFFE2E8F0.toInt()))
        c.drawRoundRect(RectF(MARGIN, y, MARGIN + CONTENT_W * (report.riskScore.coerceIn(0, 100) / 100f), y + 10f), 4f, 4f, paintFill(gradeCol)); y += 22f
        val cols = floatArrayOf(62f, 128f, 92f, 241f); val headers = arrayOf("Sévérité", "Constat", "SSID / BSSID", "Détail")
        y = drawTableHeader(c, MARGIN, y, cols, headers)
        report.findings.take(60).forEachIndexed { idx, f ->
            if (y + 20f > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("Audit Sécurité RF (suite)"); y = drawTableHeader(c, MARGIN, ctx.y, cols, headers) }
            val bc = when (f.severity) { FindingSeverity.CRITICAL, FindingSeverity.HIGH -> C_RED; FindingSeverity.MEDIUM -> C_AMBER; else -> C_MUTED }
            y = drawTableRow(c, MARGIN, y, cols, arrayOf(f.severity.name, trunc(f.title, 24), trunc("${f.ssid.ifBlank { "*" }}/${f.bssid.takeLast(8)}", 18), trunc(f.detail, 46)), idx % 2 == 1, bc)
        }
        if (report.remediations.isNotEmpty()) {
            y += 14f; if (y + 28f > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("Remédiations"); y = ctx.y }
            c.drawText("Actions recommandées", MARGIN, y + 10f, paintText(10f, C_DARK, true)); y += 18f
            for (rem in report.remediations.take(10)) {
                if (y + 14f > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("Remédiations (suite)"); y = ctx.y }
                c.drawText("• ${trunc(rem, 92)}", MARGIN + 6f, y + 9f, paintText(8.5f, C_DARK, false)); y += 14f
            }
        }
        ctx.y = y
    }

    private fun drawPhotoPinsSection(ctx: PdfCtx, pins: List<SitePhotoPin>) {
        var c = ctx.startPage("Galerie Photo Pins (${pins.size})"); var y = ctx.y
        val gap = 12f; val cardW = (CONTENT_W - gap) / 2f; val cardH = 215f
        pins.take(24).forEachIndexed { idx, pin ->
            val col = idx % 2
            if (col == 0 && idx > 0 && y + cardH > PAGE_H - BOTTOM_MARGIN) { c = ctx.startPage("Galerie Photo Pins (suite)"); y = ctx.y }
            val x = MARGIN + col * (cardW + gap); val rect = RectF(x, y, x + cardW, y + cardH)
            c.drawRoundRect(rect, 6f, 6f, paintFill(Color.WHITE)); c.drawRoundRect(rect, 6f, 6f, paintStroke(C_BORDER, 0.8f))
            val imgRect = RectF(x + 6f, y + 6f, x + cardW - 6f, y + 140f)
            val bmp = pin.photoPath?.let { decodeBoundedBitmap(it, 480) }
            if (bmp != null) { try { c.drawBitmap(bmp, null, imgRect, null) } finally { bmp.recycle() } }
            else { c.drawRect(imgRect, paintFill(0xFFF1F5F9.toInt())); c.drawText("NOTE TEXTE", imgRect.centerX() - 28f, imgRect.centerY() + 3f, paintText(9f, C_MUTED, true)) }
            c.drawText(String.format(Locale.US, "Pos (%.1f, %.1f)  •  RSSI %s", pin.localX, pin.localY, pin.rssi?.let { "$it dBm" } ?: "-"), x + 8f, y + 156f, paintText(8f, C_CYAN_DARK, true))
            pin.currentBssid?.let { c.drawText("BSSID: $it", x + 8f, y + 168f, paintText(7.5f, C_MUTED, false)) }
            drawWrapped(c, trunc(pin.note.ifBlank { "(sans note)" }, 110), x + 8f, y + 183f, cardW - 16f, 11f, 3, paintText(8f, C_DARK, false))
            if (col == 1 || idx == pins.lastIndex.coerceAtMost(23)) y += cardH + gap
        }
        ctx.y = y
    }

    private fun buildFallbackGrid(samples: List<SessionSampleRecord>): HeatmapGrid? {
        val pts = samples.mapNotNull { rec -> (rec.sample.wifi.firstOrNull { it.isConnected } ?: rec.sample.wifi.firstOrNull())?.let { HeatmapSample(rec.localX, rec.localY, it.rssiDbm.toDouble()) } }
        return if (pts.size >= 2) idwEngine.computeSync(pts, IdwConfig(cellSize = 1.0, maxGridCells = 24_000)) else null
    }

    private fun renderHeatmapBitmap(grid: HeatmapGrid, pal: HeatmapPalette, isDelta: Boolean): Bitmap {
        val w = grid.cols.coerceIn(1, 480); val h = grid.rows.coerceIn(1, 360); val px = IntArray(w * h)
        for (py in 0 until h) {
            val sr = ((py.toLong() * grid.rows) / h).toInt().coerceIn(0, grid.rows - 1)
            for (x in 0 until w) {
                val sc = ((x.toLong() * grid.cols) / w).toInt().coerceIn(0, grid.cols - 1)
                val v = grid.rssiDbm[sr * grid.cols + sc]
                px[py * w + x] = if (!v.isFinite()) 0x00000000 else if (isDelta) deltaColor(v) else paletteColor(pal, ((v + 90f) / 55f).coerceIn(0f, 1f))
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun drawMapMarkers(c: Canvas, rect: RectF, grid: HeatmapGrid, aps: List<EstimatedApLocation>) {
        val gw = grid.cols * grid.cellSize; val gh = grid.rows * grid.cellSize
        if (gw <= 0.0 || gh <= 0.0) return
        for (ap in aps.take(40)) {
            val px = rect.left + ((ap.localX - grid.originX) / gw).toFloat() * rect.width()
            val py = rect.top + ((ap.localY - grid.originY) / gh).toFloat() * rect.height()
            if (px in rect.left..rect.right && py in rect.top..rect.bottom) { c.drawCircle(px, py, 3.5f, paintFill(Color.WHITE)); c.drawCircle(px, py, 2.3f, paintFill(C_DARK)) }
        }
    }

    private fun drawColorBar(c: Canvas, x: Float, y: Float, w: Float, h: Float, pal: HeatmapPalette, isDelta: Boolean, l: String, m: String, r: String) {
        val steps = 80; val sw = w / steps
        for (i in 0 until steps) { val t = i.toFloat() / (steps - 1); c.drawRect(x + i * sw, y, x + (i + 1) * sw + 0.5f, y + h, paintFill(if (isDelta) deltaColor((t - 0.5f) * 30f) else paletteColor(pal, t))) }
        c.drawRect(x, y, x + w, y + h, paintStroke(C_BORDER, 0.5f))
        c.drawText(l, x, y + h + 10f, paintText(7.5f, C_MUTED, false)); c.drawText(m, x + w / 2f - 18f, y + h + 10f, paintText(7.5f, C_DARK, true)); c.drawText(r, x + w - 58f, y + h + 10f, paintText(7.5f, C_MUTED, false))
    }

    private fun paletteColor(pal: HeatmapPalette, t: Float): Int = when (pal) {
        HeatmapPalette.VIRIDIS -> lerpStops(t, intArrayOf(0xFF440154.toInt(), 0xFF31688E.toInt(), 0xFF35B779.toInt(), 0xFFFDE725.toInt()))
        HeatmapPalette.TURBO -> lerpStops(t, intArrayOf(0xFF30123B.toInt(), 0xFF28BCEB.toInt(), 0xFFA2FC3C.toInt(), 0xFFFB8022.toInt(), 0xFF7A0403.toInt()))
        HeatmapPalette.HIGH_CONTRAST -> lerpStops(t, intArrayOf(0xFF000000.toInt(), 0xFFDC2626.toInt(), 0xFFFACC15.toInt(), 0xFF16A34A.toInt()))
        HeatmapPalette.THERMAL -> lerpStops(t, intArrayOf(0xFFEF4444.toInt(), 0xFFF59E0B.toInt(), 0xFFEAB308.toInt(), 0xFF22C55E.toInt()))
    }
    private fun deltaColor(d: Float): Int = lerpStops(((d + 15f) / 30f).coerceIn(0f, 1f), intArrayOf(0xFFDC2626.toInt(), 0xFFE2E8F0.toInt(), 0xFF16A34A.toInt()))
    private fun lerpStops(t: Float, stops: IntArray): Int {
        val cl = t.coerceIn(0f, 1f) * (stops.size - 1); val i0 = cl.toInt().coerceIn(0, stops.size - 2); val f = cl - i0
        val c0 = stops[i0]; val c1 = stops[i0 + 1]
        return Color.argb(230, (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * f).roundToInt(), (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * f).roundToInt(), (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * f).roundToInt())
    }

    private fun decodeBoundedBitmap(path: String, maxDim: Int): Bitmap? {
        val file = File(path); if (!file.isFile || file.length() > 8L * 1024 * 1024) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1; while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 })
        }.getOrNull()
    }

    private fun drawKpiCard(c: Canvas, x: Float, y: Float, w: Float, h: Float, label: String, value: String, sub: String, accent: Int) {
        c.drawRoundRect(RectF(x, y, x + w, y + h), 6f, 6f, paintFill(Color.WHITE)); c.drawRoundRect(RectF(x, y, x + w, y + h), 6f, 6f, paintStroke(C_BORDER, 0.8f))
        c.drawRoundRect(RectF(x, y, x + 4f, y + h), 2f, 2f, paintFill(accent))
        c.drawText(label, x + 12f, y + 18f, paintText(7.5f, C_MUTED, true)); c.drawText(value, x + 12f, y + 48f, paintText(19f, accent, true))
        c.drawText(trunc(sub, 34), x + 12f, y + 68f, paintText(8.5f, C_MUTED, false))
    }

    private fun drawTableHeader(c: Canvas, x: Float, y: Float, cols: FloatArray, headers: Array<String>): Float {
        c.drawRect(x, y, x + cols.sum(), y + 18f, paintFill(C_DARK)); var cx = x
        for (i in cols.indices) { c.drawText(headers[i], cx + 4f, y + 12f, paintText(7.5f, Color.WHITE, true)); cx += cols[i] }
        return y + 18f
    }

    private fun drawTableRow(c: Canvas, x: Float, y: Float, cols: FloatArray, cells: Array<String>, alt: Boolean, badgeCol: Int? = null): Float {
        val rh = 16f; if (alt) c.drawRect(x, y, x + cols.sum(), y + rh, paintFill(0xFFF8FAFC.toInt())); var cx = x
        for (i in cols.indices) { c.drawText(cells[i], cx + 4f, y + 11f, paintText(7.5f, if (i == 0 && badgeCol != null) badgeCol else C_DARK, i == 0 && badgeCol != null)); cx += cols[i] }
        c.drawLine(x, y + rh, x + cols.sum(), y + rh, paintStroke(0xFFE2E8F0.toInt(), 0.4f)); return y + rh
    }

    private fun drawWrapped(c: Canvas, text: String, x: Float, y: Float, maxW: Float, lineH: Float, maxLines: Int, p: Paint) {
        var line = ""; var curY = y; var count = 0
        for (w in text.split(Regex("\\s+"))) {
            val cand = if (line.isEmpty()) w else "$line $w"
            if (p.measureText(cand) <= maxW) line = cand else { c.drawText(line, x, curY, p); curY += lineH; count++; if (count >= maxLines) return; line = w }
        }
        if (line.isNotEmpty() && count < maxLines) c.drawText(line, x, curY, p)
    }

    private class PdfCtx(val doc: PdfDocument, val input: AuditPdfInput, val dateStr: String) {
        var page: PdfDocument.Page? = null; var pageNumber = 0; var y = MARGIN
        fun startPage(title: String): Canvas {
            finishCurrent(); pageNumber++
            val p = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W.toInt(), PAGE_H.toInt(), pageNumber).create())
            page = p; val c = p.canvas
            if (pageNumber > 1) { c.drawText("PINGLYNX • ${trunc(title, 50)}", MARGIN, 24f, paintText(9f, C_CYAN_DARK, true)); c.drawLine(MARGIN, 29f, PAGE_W - MARGIN, 29f, paintStroke(C_BORDER, 0.6f)) }
            c.drawLine(MARGIN, PAGE_H - 28f, PAGE_W - MARGIN, PAGE_H - 28f, paintStroke(C_BORDER, 0.5f))
            c.drawText("PingLynx Offline Audit • ${trunc(input.projectName, 36)} • $dateStr", MARGIN, PAGE_H - 16f, paintText(7.5f, C_MUTED, false))
            c.drawText("Page $pageNumber", PAGE_W - MARGIN - 36f, PAGE_H - 16f, paintText(7.5f, C_MUTED, true))
            y = if (pageNumber == 1) MARGIN else 42f; return c
        }
        fun finishCurrent() { page?.let { doc.finishPage(it) }; page = null }
    }

    companion object {
        private const val PAGE_W = 595f; private const val PAGE_H = 842f; private const val MARGIN = 36f; private const val BOTTOM_MARGIN = 40f
        private const val CONTENT_W = PAGE_W - 2f * MARGIN
        private const val C_DARK = 0xFF0F172A.toInt(); private const val C_MUTED = 0xFF64748B.toInt(); private const val C_BORDER = 0xFFCBD5E1.toInt()
        private const val C_CYAN = 0xFF00E5FF.toInt(); private const val C_CYAN_DARK = 0xFF0284C7.toInt()
        private const val C_GREEN = 0xFF16A34A.toInt(); private const val C_AMBER = 0xFFD97706.toInt(); private const val C_RED = 0xFFDC2626.toInt()
        private fun trunc(raw: String, maxLen: Int): String {
            val clean = raw.map { if (it.code < 0x20 || it.code == 0x7F) ' ' else it }.joinToString("").trim()
            return if (clean.length <= maxLen) clean else clean.take((maxLen - 1).coerceAtLeast(1)) + "…"
        }
        private fun paintText(size: Float, color: Int, bold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; this.color = color; typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT }
        private fun paintFill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color }
        private fun paintStroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; this.color = color; strokeWidth = width }
        private fun paintAlpha(alpha: Int) = Paint(Paint.FILTER_BITMAP_FLAG).apply { this.alpha = alpha }
    }
}
