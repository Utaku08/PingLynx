package com.example.wiprober.mapper.engine

import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityAuditReport
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** Input bundle for structured `.json` (`schemaVersion: "2.0"`) and audit-ready `.md` export. */
data class StructuredReportInput(
    val sessionId: String,
    val samples: List<SessionSampleRecord>,
    val anchors: List<GeoAnchor> = emptyList(),
    val summary: SessionSummary? = null,
    val settings: MapperSettings = MapperSettings(),
    val preflight: PreflightReport? = null,
    val roamingEvents: List<RoamingEvent> = emptyList(),
    val deviceModel: String = "Android",
    val generatedAtMs: Long = System.currentTimeMillis(),
    val idwConfig: IdwConfig = IdwConfig(cellSize = 1.0, deadzoneThresholdDbm = settings.deadzoneThresholdDbm.toDouble()),
    val locatorConfig: ApLocatorConfig = ApLocatorConfig(txPowerAt1mDbm = settings.referenceTxPowerDbm, pathLossExponentN = settings.pathLossExponentN),
    val vendorLookup: ((String) -> String?)? = null,
    val detectedWalls: List<WallSegment> = emptyList(),
    val photoPins: List<SitePhotoPin> = emptyList(),
    val autoGnssOrigin: GeoAnchor? = null,
    val securityReport: SecurityAuditReport? = null,
    val securityEvaluator: SecurityAuditEvaluator? = null,
    val deltaGrid: HeatmapGrid? = null,
    val roamDropEvents: List<RoamDropEvent> = emptyList(),
    val placedVirtualAps: List<PlacedAp> = emptyList()
)

/** Generated structured JSON and Markdown companion artifacts. */
data class StructuredReportOutput(
    val json: String,
    val markdown: String,
    val apCount: Int,
    val deadzoneCount: Int,
    val gsmOperatorCount: Int,
    val sampleCount: Int,
    val anchored: Boolean
)

/** Pure JVM-testable exporter producing `schemaVersion: "2.0"` JSON and client-ready Markdown. */
class StructuredReportExporter(
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val apLocator: ApLocatorEngine = ApLocatorEngine(),
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
) {
    fun export(input: StructuredReportInput): StructuredReportOutput {
        val transform = if (input.anchors.size >= 2) runCatching { GeoAffineTransform.fit(input.anchors) }.getOrNull() else null
        val origin = input.autoGnssOrigin
        val coordSource = when {
            transform != null -> CoordinateSource.AFFINE_GPS
            origin != null -> CoordinateSource.AUTO_GNSS_ORIGIN
            else -> CoordinateSource.LOCAL_METRIC
        }
        val anchored = coordSource != CoordinateSource.LOCAL_METRIC
        val crsMode = if (anchored) "WGS84" else "LOCAL_METRIC"
        val projectGeo: (Double, Double) -> GeoPoint? = { lx, ly ->
            when {
                transform != null -> transform.localToGeo(lx, ly).let { GeoPoint(RfSpectrumMath.round6(it.latitude), RfSpectrumMath.round6(it.longitude)) }
                origin != null -> RfSpectrumMath.projectFromOrigin(lx, ly, origin)
                else -> null
            }
        }
        val resolveVendor: (String) -> String? = { mac -> if (input.settings.resolveOuiVendors) input.vendorLookup?.invoke(mac) else null }

        val wifiPositioned = mutableListOf<PositionedWifiSample>()
        val allWifiObs = mutableListOf<WifiObservation>()
        val heatSamples = mutableListOf<HeatmapSample>()
        val bestMetaByBssid = HashMap<String, WifiObservation>()
        val gsmBuckets = linkedMapOf<Pair<String, CellTech>, GsmAgg>()

        var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        var minTs = Long.MAX_VALUE; var maxTs = Long.MIN_VALUE
        var computedDist = 0.0; var prevX = Double.NaN; var prevY = Double.NaN
        var freshCount = 0; var anyThrottled = false
        var prevConnected: WifiObservation? = null
        val detectedRoamingMaps = mutableListOf<Map<String, Any?>>()
        val sampleJsonList = mutableListOf<Map<String, Any?>>()

        for (rec in input.samples) {
            if (!rec.localX.isFinite() || !rec.localY.isFinite()) continue
            val ts = rec.sample.timestampMs
            if (ts < minTs) minTs = ts; if (ts > maxTs) maxTs = ts
            if (rec.localX < minX) minX = rec.localX; if (rec.localX > maxX) maxX = rec.localX
            if (rec.localY < minY) minY = rec.localY; if (rec.localY > maxY) maxY = rec.localY
            if (prevX.isFinite() && prevY.isFinite()) computedDist += hypot(rec.localX - prevX, rec.localY - prevY)
            prevX = rec.localX; prevY = rec.localY
            if (rec.sample.isFreshScan) freshCount++
            if (rec.sample.isOsScanThrottled) anyThrottled = true

            val geo = projectGeo(rec.localX, rec.localY)
            val bestWifi = rec.sample.wifi.firstOrNull { it.isConnected } ?: rec.sample.wifi.firstOrNull()
            val primaryDbm = bestWifi?.rssiDbm ?: rec.sample.cells.firstOrNull { it.isRegistered }?.primarySignalDbm
            if (primaryDbm != null) heatSamples += HeatmapSample(rec.localX, rec.localY, primaryDbm.toDouble())

            val wifiList = rec.sample.wifi.map { w ->
                val norm = WifiRadioCodec.normalizeBssid(w.bssid) ?: w.bssid.uppercase(Locale.ROOT)
                val vendor = resolveVendor(norm) ?: w.vendor
                val enriched = w.copy(bssid = norm, vendor = vendor)
                wifiPositioned += PositionedWifiSample(rec.localX, rec.localY, enriched)
                allWifiObs += enriched
                val curBest = bestMetaByBssid[norm]
                if (curBest == null || enriched.rssiDbm >= curBest.rssiDbm) bestMetaByBssid[norm] = enriched
                mapOf(
                    "bssid" to norm, "ssid" to enriched.ssid, "ouiVendor" to vendor,
                    "wifiStandard" to enriched.wifiStandard.ifBlank { "Wi-Fi" }, "security" to enriched.security.ifBlank { "UNKNOWN" },
                    "ie80211rkv" to enriched.ie80211rkv, "band" to enriched.band.name,
                    "freqMhz" to enriched.frequencyMhz, "channel" to WifiRadioCodec.channel(enriched.frequencyMhz),
                    "widthMhz" to enriched.channelWidthMhz, "rssiDbm" to enriched.rssiDbm,
                    "txPowerEirpDbm" to RfSpectrumMath.nominalTxPowerEirpDbm(enriched.band),
                    "refRssi1mDbm" to RfSpectrumMath.round2(input.locatorConfig.txPowerAt1mDbm),
                    "connected" to enriched.isConnected
                )
            }

            val connected = rec.sample.wifi.firstOrNull { it.isConnected }
            val prior = prevConnected
            if (connected != null && prior != null && !prior.bssid.equals(connected.bssid, ignoreCase = true)) {
                detectedRoamingMaps += mapOf(
                    "timestampMs" to ts, "fromBssid" to (WifiRadioCodec.normalizeBssid(prior.bssid) ?: prior.bssid),
                    "toBssid" to (WifiRadioCodec.normalizeBssid(connected.bssid) ?: connected.bssid),
                    "ssid" to connected.ssid.ifBlank { prior.ssid },
                    "fromCh" to WifiRadioCodec.channel(prior.frequencyMhz), "toCh" to WifiRadioCodec.channel(connected.frequencyMhz),
                    "fromRssiDbm" to prior.rssiDbm, "toRssiDbm" to connected.rssiDbm, "rssiDelta" to (connected.rssiDbm - prior.rssiDbm),
                    "latencyMs" to 0L, "dropped" to false, "localXY" to mapOf("x" to r2(rec.localX), "y" to r2(rec.localY))
                )
            }
            if (connected != null) prevConnected = connected

            val gsmList = rec.sample.cells.filter { it.isRegistered && (it.primarySignalDbm ?: -999) > -135 && (it.rsrpDbm == null || it.rsrpDbm!! > -135) }.map { c ->
                val op = c.operator.ifBlank { "Unknown" }
                val sig = c.primarySignalDbm
                if (sig != null) {
                    val agg = gsmBuckets.getOrPut(op to c.tech) { GsmAgg(op, c.tech) }
                    agg.sumDbm += sig; agg.count++; if (sig < agg.minDbm) agg.minDbm = sig; c.cellId?.let { agg.cellIds.add(it) }
                }
                mapOf("tech" to c.tech.name, "operator" to op, "rsrpDbm" to c.rsrpDbm, "rsrqDbm" to c.rsrqDbm, "rssnrDb" to c.rssnrDb, "rssiDbm" to c.rssiDbm, "cellId" to c.cellId, "pci" to c.pci, "registered" to true)
            }
            sampleJsonList += mapOf("seq" to rec.seq, "timestampMs" to ts, "gps" to geo?.let { mapOf("lat" to r6(it.latitude), "lon" to r6(it.longitude)) }, "localXY" to mapOf("x" to r2(rec.localX), "y" to r2(rec.localY)), "headingRad" to r2(rec.headingRad), "wifi" to wifiList, "gsm" to gsmList)
        }

        val grid = idwEngine.computeSync(heatSamples, input.idwConfig)
        val interfByBssid = RfSpectrumMath.computeApInterference(allWifiObs)
        val located = apLocator.locateAll(wifiPositioned, grid.deadzones, input.locatorConfig, transform, resolveVendor)
        val aps = located.aps

        var covValid = 0; var covOk = 0
        for (v in grid.rssiDbm) if (v.isFinite()) { covValid++; if (v >= -65f) covOk++ }
        val coveragePct65 = if (covValid > 0) r2(covOk * 100.0 / covValid) else 0.0

        val apJsonList = aps.map { ap ->
            val meta = bestMetaByBssid[ap.bssid]
            val im = interfByBssid[ap.bssid]
            val geo = ap.geoPoint?.let { GeoPoint(r6(it.latitude), r6(it.longitude)) } ?: projectGeo(ap.localX, ap.localY)
            val nearest = aps.asSequence().filter { it.bssid != ap.bssid }.minByOrNull { hypot(ap.localX - it.localX, ap.localY - it.localY) }
            val nearestDist = nearest?.let { r2(hypot(ap.localX - it.localX, ap.localY - it.localY)) }
            mapOf(
                "bssid" to ap.bssid, "groupedBssids" to ap.groupedBssids, "ssid" to ap.ssid,
                "ouiVendor" to (resolveVendor(ap.bssid) ?: ap.vendor ?: meta?.vendor),
                "wifiStandard" to (meta?.wifiStandard?.ifBlank { "Wi-Fi" } ?: "Wi-Fi"),
                "security" to (meta?.security?.ifBlank { "UNKNOWN" } ?: "UNKNOWN"),
                "ie80211rkv" to meta?.ie80211rkv.orEmpty(),
                "band" to ap.band.name, "channel" to WifiRadioCodec.channel(ap.frequencyMhz),
                "frequencyMhz" to ap.frequencyMhz, "widthMhz" to meta?.channelWidthMhz,
                "maxRssiDbm" to ap.maxRssiDbm, "meanRssiDbm" to r2(ap.meanRssiDbm),
                "txPowerEirpDbm" to RfSpectrumMath.nominalTxPowerEirpDbm(ap.band),
                "refRssi1mDbm" to r2(input.locatorConfig.txPowerAt1mDbm),
                "estimatedRangeM" to r2(ap.estimatedRangeMeters),
                "coChannelCount" to (im?.coChannelCount ?: 0), "adjacentChannelCount" to (im?.adjacentChannelCount ?: 0),
                "interferenceDbm" to r2(im?.interferenceDbm ?: -95.0), "congestionScore" to (im?.congestionScore ?: 0),
                "estimatedLat" to geo?.latitude, "estimatedLon" to geo?.longitude,
                "localX" to r2(ap.localX), "localY" to r2(ap.localY), "coordinateSource" to coordSource.name,
                "sampleCount" to ap.sampleCount, "nearestApBssid" to nearest?.bssid, "nearestApDistanceM" to nearestDist
            )
        }

        val interferenceSummary = buildInterferenceSummary(bestMetaByBssid.values.toList(), interfByBssid)
        val wallJsonList = input.detectedWalls.map { w ->
            mapOf("x1" to r2(w.x1.toDouble()), "y1" to r2(w.y1.toDouble()), "x2" to r2(w.x2.toDouble()), "y2" to r2(w.y2.toDouble()), "material" to w.material.name, "label" to w.material.label, "lossDb" to r2(w.effectiveLossDb.toDouble()), "source" to w.source.name)
        }
        val deadzoneJsonList = located.deadzones.mapIndexed { idx, dz ->
            val c = dz.cluster; val geo = dz.geoCentroid?.let { GeoPoint(r6(it.latitude), r6(it.longitude)) } ?: projectGeo(c.centroidX, c.centroidY)
            val nearest = aps.minByOrNull { hypot(c.centroidX - it.localX, c.centroidY - it.localY) }
            mapOf("id" to "DZ-${idx + 1}", "severity" to c.severity.name, "minDbm" to r2(c.minRssiDbm), "avgDbm" to r2(c.meanRssiDbm), "areaM2" to r2(c.areaSqUnits), "cellCount" to c.cellCount, "centroidLat" to geo?.latitude, "centroidLon" to geo?.longitude, "localX" to r2(c.centroidX), "localY" to r2(c.centroidY), "coordinateSource" to coordSource.name, "nearestApBssid" to nearest?.bssid, "distanceToNearestApM" to nearest?.let { r2(hypot(c.centroidX - it.localX, c.centroidY - it.localY)) })
        }
        val photoPinJsonList = input.photoPins.map { p ->
            val geo = if (p.lat != null && p.lon != null) GeoPoint(r6(p.lat!!), r6(p.lon!!)) else projectGeo(p.localX, p.localY)
            mapOf("id" to p.id, "note" to p.note, "localX" to r2(p.localX), "localY" to r2(p.localY), "lat" to geo?.latitude, "lon" to geo?.longitude, "coordinateSource" to coordSource.name, "bssid" to p.currentBssid, "rssiDbm" to p.rssi, "photoSizeBytes" to p.photoSizeBytes, "widthPx" to p.widthPx, "heightPx" to p.heightPx, "createdAtMs" to p.createdAtMs)
        }
        val gsmSummaryList = gsmBuckets.values.map { agg ->
            mapOf("operator" to agg.operator, "tech" to agg.tech.name, "avgRsrp" to if (agg.count > 0) r2(agg.sumDbm.toDouble() / agg.count) else null, "minRsrp" to if (agg.count > 0) agg.minDbm else null, "sampleCount" to agg.count, "cellIds" to agg.cellIds.toList().sorted())
        }
        val roamingList = if (input.roamingEvents.isNotEmpty()) {
            input.roamingEvents.map { ev -> mapOf("timestampMs" to ev.timestampMs, "fromBssid" to ev.fromBssid, "toBssid" to ev.toBssid, "ssid" to ev.ssid, "latencyMs" to ev.latencyMs, "dropped" to ev.dropped, "fromRssiDbm" to ev.fromRssiDbm, "toRssiDbm" to ev.toRssiDbm, "rssiDelta" to (ev.toRssiDbm - ev.fromRssiDbm)) }
        } else detectedRoamingMaps

        val secReport = resolveSecurity(input, bestMetaByBssid.values.toList(), grid)
        val secJson = mapOf("riskScore" to secReport.riskScore, "riskGrade" to secReport.riskGrade.name, "auditedApCount" to secReport.auditedApCount, "malformedIeCount" to secReport.malformedIeCount, "findings" to secReport.findings.map { f -> mapOf("ruleId" to f.ruleId.name, "severity" to f.severity.name, "bssid" to f.bssid, "ssid" to f.ssid, "title" to f.title, "detail" to f.detail, "remediation" to f.remediation, "scoreImpact" to f.scoreImpact) }, "remediations" to secReport.remediations)

        val bboxMap = if (minX.isFinite() && maxX.isFinite() && minY.isFinite() && maxY.isFinite()) {
            mapOf("minX" to r2(minX), "minY" to r2(minY), "maxX" to r2(maxX), "maxY" to r2(maxY), "widthM" to r2(max(0.0, maxX - minX)), "heightM" to r2(max(0.0, maxY - minY)))
        } else mapOf("minX" to 0.0, "minY" to 0.0, "maxX" to 0.0, "maxY" to 0.0, "widthM" to 0.0, "heightM" to 0.0)
        val totalDist = r2(input.summary?.totalDistanceMeters?.takeIf { it > 0.0 } ?: computedDist)
        val durationSec = r2(if (minTs != Long.MAX_VALUE && maxTs >= minTs) (maxTs - minTs) / 1000.0 else 0.0)
        val freshRatio = if (input.samples.isNotEmpty()) r2(freshCount.toDouble() / input.samples.size) else 1.0
        val spacingMap = mapOf("minSpacingMeters" to located.spacing.minSpacingMeters?.let(::r2), "meanSpacingMeters" to located.spacing.meanSpacingMeters?.let(::r2), "maxSpacingMeters" to located.spacing.maxSpacingMeters?.let(::r2), "pairs" to located.spacing.pairs.map { p -> mapOf("bssidA" to p.bssidA, "bssidB" to p.bssidB, "ssidA" to p.ssidA, "ssidB" to p.ssidB, "band" to p.band.name, "distanceMeters" to r2(p.distanceMeters)) })

        val root = linkedMapOf<String, Any?>(
            "schemaVersion" to SCHEMA_VERSION,
            "meta" to mapOf("sessionId" to input.sessionId, "generatedAtMs" to input.generatedAtMs, "device" to input.deviceModel, "anchored" to anchored, "crsMode" to crsMode, "coordinateSource" to coordSource.name, "rmseMeters" to r2(transform?.rmseMeters ?: 0.0), "freshScanRatio" to freshRatio, "osThrottleDetected" to anyThrottled, "scanIntervalMs" to input.settings.scanIntervalMs, "settings" to mapOf("scanIntervalMs" to input.settings.scanIntervalMs, "deadzoneThresholdDbm" to input.settings.deadzoneThresholdDbm, "pathLossExponentN" to input.settings.pathLossExponentN, "referenceTxPowerDbm" to input.settings.referenceTxPowerDbm, "trackingMode" to input.settings.trackingMode.name, "stepLengthCm" to input.settings.stepLengthCm, "enableGsm" to input.settings.enableGsm, "enabledBands" to input.settings.enabledBands.map { it.name }, "heatmapPalette" to input.settings.heatmapPalette.name), "preflight" to input.preflight?.let { pf -> mapOf("readyForSurvey" to pf.readyForSurvey, "readyForFastWalk" to pf.readyForFastWalk, "blockingCount" to pf.blockingCount, "warningCount" to pf.warningCount, "wifiScanThrottleEnabled" to pf.snapshot.wifiScanThrottleEnabled) }),
            "walkSummary" to mapOf("totalDistanceM" to totalDist, "stepCount" to (input.summary?.totalSteps ?: 0), "durationSec" to durationSec, "sampleCount" to sampleJsonList.size, "coveragePctAt65Dbm" to coveragePct65, "bboxMeters" to bboxMap),
            "gpsAnchors" to input.anchors.map { mapOf("localX" to r2(it.localX), "localY" to r2(it.localY), "latitude" to r6(it.latitude), "longitude" to r6(it.longitude)) },
            "detectedWalls" to wallJsonList,
            "installedApsEstimated" to apJsonList,
            "interferenceSummary" to interferenceSummary,
            "interApSpacing" to spacingMap,
            "deadzones" to deadzoneJsonList,
            "photoPins" to photoPinJsonList,
            "gsmSummary" to gsmSummaryList,
            "roamingEvents" to roamingList,
            "securityAudit" to secJson,
            "samples" to sampleJsonList
        )
        val md = buildMarkdown(input, anchored, crsMode, coordSource, r2(transform?.rmseMeters ?: 0.0), totalDist, durationSec, coveragePct65, apJsonList, interferenceSummary, wallJsonList, deadzoneJsonList, photoPinJsonList, gsmSummaryList, roamingList, secReport, sampleJsonList.size)
        return StructuredReportOutput(gson.toJson(root), md, aps.size, deadzoneJsonList.size, gsmSummaryList.map { it["operator"] }.distinct().size, sampleJsonList.size, anchored)
    }

    private fun buildInterferenceSummary(obs: List<WifiObservation>, interf: Map<String, ApInterferenceMetrics>): List<Map<String, Any?>> =
        obs.groupBy { it.band to WifiRadioCodec.channel(it.frequencyMhz) }.entries
            .filter { it.key.second != null }
            .map { (key, list) ->
                val maxScore = list.maxOfOrNull { interf[it.bssid]?.congestionScore ?: 0 } ?: 0
                val maxCci = list.maxOfOrNull { interf[it.bssid]?.coChannelCount ?: 0 } ?: 0
                val maxAci = list.maxOfOrNull { interf[it.bssid]?.adjacentChannelCount ?: 0 } ?: 0
                mapOf("band" to key.first.name, "channel" to key.second, "apCount" to list.size, "maxCoChannel" to maxCci, "maxAdjacentChannel" to maxAci, "congestionScore" to maxScore)
            }.sortedByDescending { it["congestionScore"] as Int }

    private fun resolveSecurity(input: StructuredReportInput, uniqueAps: List<WifiObservation>, grid: HeatmapGrid): SecurityAuditReport {
        input.securityReport?.let { return it }
        val auditObs = uniqueAps.map { w -> AuditApObservation(bssid = w.bssid, ssid = w.ssid, rssiDbm = w.rssiDbm, frequencyMhz = w.frequencyMhz, capabilities = w.security.ifBlank { "UNKNOWN" }, vendor = w.vendor) }
        return input.securityEvaluator?.invoke(auditObs, emptyList(), emptyList(), grid)
            ?: SecurityAuditReport(0, RiskGrade.LOW, emptyList(), emptyList(), auditObs.size, 0)
    }

    private fun buildMarkdown(
        input: StructuredReportInput, anchored: Boolean, crsMode: String, coordSource: CoordinateSource, rmse: Double,
        totalDist: Double, durationSec: Double, covPct65: Double, aps: List<Map<String, Any?>>, interf: List<Map<String, Any?>>,
        walls: List<Map<String, Any?>>, deadzones: List<Map<String, Any?>>, photos: List<Map<String, Any?>>,
        gsm: List<Map<String, Any?>>, roaming: List<Map<String, Any?>>, sec: SecurityAuditReport, sampleCount: Int
    ): String = buildString {
        appendLine("# PingLynx RF Audit Report v2.0 — `${input.sessionId}`"); appendLine()
        appendLine("## Executive Metrics")
        appendLine("| Metric | Value |"); appendLine("| :--- | :--- |")
        appendLine("| Schema / CRS | `2.0` / `$crsMode` (`${coordSource.name}`${if (anchored) ", RMSE ${fmt(rmse)} m" else ""}) |")
        appendLine("| Compliance (>= -65 dBm) | ${fmt(covPct65)}% |")
        appendLine("| Distance / Steps / Duration | ${fmt(totalDist)} m / ${input.summary?.totalSteps ?: 0} / ${fmt(durationSec)} s |")
        appendLine("| Samples / APs / Walls / Photos | $sampleCount / ${aps.size} / ${walls.size} / ${photos.size} |")
        appendLine("| Deadzones (< ${input.settings.deadzoneThresholdDbm} dBm) | ${deadzones.size} |")
        appendLine("| Security Risk Score | ${sec.riskScore}/100 (${sec.riskGrade.name}, ${sec.findings.size} findings) |")
        appendLine("| Path-Loss Model | `n=${input.locatorConfig.pathLossExponentN}`, `Ref1m=${fmt(input.locatorConfig.txPowerAt1mDbm)} dBm` |"); appendLine()
        appendLine("## Auto-localized Existing APs")
        if (aps.isEmpty()) appendLine("_No Wi-Fi APs recorded._") else {
            appendLine("| BSSID | SSID | OUI | Standard | Security | Band | Ch/Width | CCI/ACI | Cong | GPS | Max RSSI | EIRP | Dist AP |")
            appendLine("| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | ---: | :--- | ---: | ---: | ---: |")
            for (ap in aps) {
                val gps = fmtGps(ap["estimatedLat"] as Double?, ap["estimatedLon"] as Double?, ap["localX"] as Double, ap["localY"] as Double)
                appendLine("| `${ap["bssid"]}` | ${ap["ssid"]} | ${ap["ouiVendor"] ?: "--"} | ${ap["wifiStandard"]} | ${ap["security"]} | ${ap["band"]} | ${ap["channel"] ?: "--"}/${ap["widthMhz"] ?: "--"}MHz | ${ap["coChannelCount"]}/${ap["adjacentChannelCount"]} | ${ap["congestionScore"]} | $gps | ${ap["maxRssiDbm"]} dBm | ${fmt(ap["txPowerEirpDbm"] as Double)} | ${(ap["nearestApDistanceM"] as Double?)?.let { "${fmt(it)} m" } ?: "--"} |")
            }
        }
        appendLine(); appendLine("## Interference Summary (CCI / ACI)")
        if (interf.isEmpty()) appendLine("_No channel interference data._") else {
            appendLine("| Band | Channel | APs | Max CCI | Max ACI | Congestion |"); appendLine("| :--- | ---: | ---: | ---: | ---: | ---: |")
            interf.take(15).forEach { appendLine("| ${it["band"]} | ${it["channel"]} | ${it["apCount"]} | ${it["maxCoChannel"]} | ${it["maxAdjacentChannel"]} | ${it["congestionScore"]}/100 |") }
        }
        appendLine(); appendLine("## Detected Walls")
        if (walls.isEmpty()) appendLine("_No walls detected._") else {
            appendLine("| Source | Material | Loss (dB) | Segment (m) |"); appendLine("| :--- | :--- | ---: | :--- |")
            walls.take(40).forEach { appendLine("| ${it["source"]} | ${it["label"]} | ${fmt(it["lossDb"] as Double)} | (${it["x1"]}, ${it["y1"]}) -> (${it["x2"]}, ${it["y2"]}) |") }
        }
        appendLine(); appendLine("## Critical Deadzones")
        if (deadzones.isEmpty()) appendLine("_No deadzones below threshold._") else {
            appendLine("| ID | Severity | GPS | Min / Avg | Area m² | Nearest AP |"); appendLine("| :--- | :--- | :--- | :--- | ---: | :--- |")
            deadzones.forEach { appendLine("| ${it["id"]} | ${it["severity"]} | ${fmtGps(it["centroidLat"] as Double?, it["centroidLon"] as Double?, it["localX"] as Double, it["localY"] as Double)} | ${fmt(it["minDbm"] as Double)} / ${fmt(it["avgDbm"] as Double)} | ${fmt(it["areaM2"] as Double)} | `${it["nearestApBssid"] ?: "--"}` |") }
        }
        appendLine(); appendLine("## Photos & Notes")
        if (photos.isEmpty()) appendLine("_No photo pins recorded._") else {
            appendLine("| ID | Note | GPS / Local | BSSID / RSSI |"); appendLine("| :--- | :--- | :--- | :--- |")
            photos.forEach { appendLine("| `${it["id"]}` | ${it["note"]} | ${fmtGps(it["lat"] as Double?, it["lon"] as Double?, it["localX"] as Double, it["localY"] as Double)} | `${it["bssid"] ?: "--"}` / ${it["rssiDbm"] ?: "--"} dBm |") }
        }
        appendLine(); appendLine("## GSM Indoor Coverage Summary (Registered Only)")
        if (gsm.isEmpty()) appendLine("_No registered cellular observations recorded._") else {
            appendLine("| Operator | Tech | Avg RSRP | Min RSRP | Samples | Cell IDs |"); appendLine("| :--- | :--- | ---: | ---: | ---: | :--- |")
            gsm.forEach { appendLine("| ${it["operator"]} | ${it["tech"]} | ${(it["avgRsrp"] as Double?)?.let { v -> "${fmt(v)} dBm" } ?: "--"} | ${it["minRsrp"]?.let { v -> "$v dBm" } ?: "--"} | ${it["sampleCount"]} | ${it["cellIds"]} |") }
        }
        appendLine(); appendLine("## Roaming Issues Log")
        if (roaming.isEmpty()) appendLine("_No roaming transitions logged._") else {
            appendLine("| Timestamp | SSID | From -> To | Latency | Dropped | RSSI |"); appendLine("| ---: | :--- | :--- | ---: | :---: | :--- |")
            roaming.forEach { appendLine("| ${it["timestampMs"]} | ${it["ssid"]} | `${it["fromBssid"]}` -> `${it["toBssid"]}` | ${it["latencyMs"]} ms | ${it["dropped"]} | ${it["fromRssiDbm"]} -> ${it["toRssiDbm"]} dBm |") }
        }
        appendLine(); appendLine("## Security Audit")
        if (sec.findings.isEmpty()) appendLine("_No security findings reported (Score ${sec.riskScore}/100, ${sec.riskGrade.name})._") else {
            appendLine("| Severity | Rule | AP | Detail |"); appendLine("| :--- | :--- | :--- | :--- |")
            sec.findings.take(30).forEach { appendLine("| ${it.severity.name} | ${it.ruleId.name} | `${it.bssid}` | ${it.title}: ${it.detail} |") }
        }
    }

    private fun fmtGps(lat: Double?, lon: Double?, lx: Double, ly: Double): String =
        if (lat != null && lon != null) String.format(Locale.ROOT, "%.6f, %.6f", lat, lon)
        else String.format(Locale.ROOT, "local (%.2f, %.2f)", lx, ly)
    private fun fmt(v: Double): String = String.format(Locale.ROOT, "%.2f", r2(v))
    private fun r2(v: Double): Double = RfSpectrumMath.round2(v)
    private fun r6(v: Double): Double = RfSpectrumMath.round6(v)

    private class GsmAgg(val operator: String, val tech: CellTech) {
        var sumDbm = 0L; var minDbm = Int.MAX_VALUE; var count = 0
        val cellIds = linkedSetOf<Long>()
    }

    companion object { const val SCHEMA_VERSION = "2.0" }
}
