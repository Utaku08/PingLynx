package com.example.wiprober.mapper.engine

import com.example.wiprober.WifiRadioModel
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** Input bundle for structured `.json` (`schemaVersion: "1.0"`) and audit-ready `.md` export. */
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
    val vendorLookup: ((String) -> String?)? = null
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

/**
 * Pure JVM-testable MIT exporter producing structured `.json` (`schemaVersion: "1.0"`)
 * and audit-ready `.md` with APs, OUI vendors, inter-AP spacing, deadzones, GSM, and roaming.
 */
class StructuredReportExporter(
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val apLocator: ApLocatorEngine = ApLocatorEngine(),
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
) {
    fun export(input: StructuredReportInput): StructuredReportOutput {
        val transform = if (input.anchors.size >= 2) runCatching { GeoAffineTransform.fit(input.anchors) }.getOrNull() else null
        val anchored = transform != null
        val crsMode = if (anchored) "WGS84" else "LOCAL_METRIC"
        val resolveVendor: (String) -> String? = { mac ->
            if (input.settings.resolveOuiVendors) input.vendorLookup?.invoke(mac) else null
        }

        val wifiPositioned = mutableListOf<PositionedWifiSample>()
        val heatSamples = mutableListOf<HeatmapSample>()
        val strongestWidthByBssid = HashMap<String, Int?>()
        val strongestRssiByBssid = HashMap<String, Int>()
        val gsmBuckets = linkedMapOf<Pair<String, CellTech>, GsmAgg>()

        var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        var minTs = Long.MAX_VALUE; var maxTs = Long.MIN_VALUE
        var computedDist = 0.0; var prevX = Double.NaN; var prevY = Double.NaN
        val sampleJsonList = mutableListOf<Map<String, Any?>>()

        for (rec in input.samples) {
            if (!rec.localX.isFinite() || !rec.localY.isFinite()) continue
            val ts = rec.sample.timestampMs
            if (ts < minTs) minTs = ts; if (ts > maxTs) maxTs = ts
            if (rec.localX < minX) minX = rec.localX; if (rec.localX > maxX) maxX = rec.localX
            if (rec.localY < minY) minY = rec.localY; if (rec.localY > maxY) maxY = rec.localY
            if (prevX.isFinite() && prevY.isFinite()) computedDist += hypot(rec.localX - prevX, rec.localY - prevY)
            prevX = rec.localX; prevY = rec.localY

            val geo = transform?.localToGeo(rec.localX, rec.localY)
            val bestWifi = rec.sample.wifi.firstOrNull { it.isConnected } ?: rec.sample.wifi.firstOrNull()
            val primaryDbm = bestWifi?.rssiDbm
                ?: (rec.sample.cells.firstOrNull { it.isRegistered } ?: rec.sample.cells.firstOrNull())?.primarySignalDbm
            if (primaryDbm != null) heatSamples += HeatmapSample(rec.localX, rec.localY, primaryDbm.toDouble())

            val wifiList = rec.sample.wifi.map { w ->
                wifiPositioned += PositionedWifiSample(rec.localX, rec.localY, w)
                val normBssid = WifiRadioModel.normalizeBssid(w.bssid) ?: w.bssid.uppercase(Locale.ROOT)
                if (w.rssiDbm >= (strongestRssiByBssid[normBssid] ?: Int.MIN_VALUE)) {
                    strongestRssiByBssid[normBssid] = w.rssiDbm; strongestWidthByBssid[normBssid] = w.channelWidthMhz
                }
                mapOf(
                    "bssid" to normBssid, "ssid" to w.ssid, "vendor" to resolveVendor(normBssid),
                    "band" to w.band.name, "freqMhz" to w.frequencyMhz, "channel" to WifiRadioModel.channel(w.frequencyMhz),
                    "widthMhz" to w.channelWidthMhz, "rssiDbm" to w.rssiDbm,
                    "txPowerDbm" to input.locatorConfig.txPowerAt1mDbm, "connected" to w.isConnected
                )
            }

            val gsmList = rec.sample.cells.map { c ->
                val op = c.operator.ifBlank { "Unknown" }
                val agg = gsmBuckets.getOrPut(op to c.tech) { GsmAgg(op, c.tech) }
                c.primarySignalDbm?.let { sig -> agg.sumDbm += sig; agg.count++; if (sig < agg.minDbm) agg.minDbm = sig }
                c.cellId?.let { agg.cellIds.add(it) }
                mapOf(
                    "tech" to c.tech.name, "operator" to op, "rsrpDbm" to c.rsrpDbm, "rsrqDbm" to c.rsrqDbm,
                    "rssnrDb" to c.rssnrDb, "rssiDbm" to c.rssiDbm, "cellId" to c.cellId, "pci" to c.pci, "registered" to c.isRegistered
                )
            }

            sampleJsonList += mapOf(
                "seq" to rec.seq, "timestampMs" to ts,
                "gps" to geo?.let { mapOf("lat" to it.latitude, "lon" to it.longitude) },
                "localXY" to mapOf("x" to rec.localX, "y" to rec.localY),
                "headingRad" to rec.headingRad, "wifi" to wifiList, "gsm" to gsmList
            )
        }

        val grid = idwEngine.computeSync(heatSamples, input.idwConfig)
        val located = apLocator.locateAll(wifiPositioned, grid.deadzones, input.locatorConfig, transform)
        val aps = located.aps

        val apJsonList = aps.map { ap ->
            val nearest = aps.asSequence().filter { it.bssid != ap.bssid }
                .minByOrNull { hypot(ap.localX - it.localX, ap.localY - it.localY) }
            val nearestDist = nearest?.let { hypot(ap.localX - it.localX, ap.localY - it.localY) }
            mapOf(
                "bssid" to ap.bssid, "ssid" to ap.ssid, "vendor" to resolveVendor(ap.bssid),
                "band" to ap.band.name, "channel" to WifiRadioModel.channel(ap.frequencyMhz),
                "frequencyMhz" to ap.frequencyMhz, "widthMhz" to strongestWidthByBssid[ap.bssid],
                "maxRssiDbm" to ap.maxRssiDbm, "meanRssiDbm" to round2(ap.meanRssiDbm),
                "avgTxPowerDbm" to input.locatorConfig.txPowerAt1mDbm,
                "estimatedLat" to ap.geoPoint?.latitude, "estimatedLon" to ap.geoPoint?.longitude,
                "localX" to round2(ap.localX), "localY" to round2(ap.localY),
                "estimatedRangeM" to round2(ap.estimatedRangeMeters), "sampleCount" to ap.sampleCount,
                "nearestApBssid" to nearest?.bssid, "nearestApDistanceM" to nearestDist?.let(::round2)
            )
        }

        val spacingMap = mapOf(
            "minSpacingMeters" to located.spacing.minSpacingMeters?.let(::round2),
            "meanSpacingMeters" to located.spacing.meanSpacingMeters?.let(::round2),
            "maxSpacingMeters" to located.spacing.maxSpacingMeters?.let(::round2),
            "pairs" to located.spacing.pairs.map { p ->
                mapOf("bssidA" to p.bssidA, "bssidB" to p.bssidB, "ssidA" to p.ssidA, "ssidB" to p.ssidB, "band" to p.band.name, "distanceMeters" to round2(p.distanceMeters))
            }
        )

        val deadzoneJsonList = located.deadzones.mapIndexed { idx, dz ->
            val c = dz.cluster
            val nearestAp = aps.minByOrNull { hypot(c.centroidX - it.localX, c.centroidY - it.localY) }
            val distToAp = nearestAp?.let { hypot(c.centroidX - it.localX, c.centroidY - it.localY) }
            mapOf(
                "id" to "DZ-${idx + 1}", "severity" to c.severity.name,
                "minDbm" to round2(c.minRssiDbm), "avgDbm" to round2(c.meanRssiDbm),
                "areaM2" to round2(c.areaSqUnits), "cellCount" to c.cellCount,
                "centroidLat" to dz.geoCentroid?.latitude, "centroidLon" to dz.geoCentroid?.longitude,
                "localX" to round2(c.centroidX), "localY" to round2(c.centroidY),
                "nearestApBssid" to nearestAp?.bssid, "distanceToNearestApM" to distToAp?.let(::round2)
            )
        }

        val gsmSummaryList = gsmBuckets.values.map { agg ->
            mapOf(
                "operator" to agg.operator, "tech" to agg.tech.name,
                "avgRsrp" to if (agg.count > 0) round2(agg.sumDbm.toDouble() / agg.count) else null,
                "minRsrp" to if (agg.count > 0) agg.minDbm else null,
                "sampleCount" to agg.count, "cellIds" to agg.cellIds.toList().sorted()
            )
        }

        val roamingList = input.roamingEvents.map { ev ->
            mapOf(
                "timestampMs" to ev.timestampMs, "fromBssid" to ev.fromBssid, "toBssid" to ev.toBssid,
                "ssid" to ev.ssid, "latencyMs" to ev.latencyMs, "dropped" to ev.dropped,
                "fromRssiDbm" to ev.fromRssiDbm, "toRssiDbm" to ev.toRssiDbm
            )
        }

        val hasBounds = minX.isFinite() && maxX.isFinite() && minY.isFinite() && maxY.isFinite()
        val bboxMap = if (hasBounds) mapOf(
            "minX" to round2(minX), "minY" to round2(minY), "maxX" to round2(maxX), "maxY" to round2(maxY),
            "widthM" to round2(max(0.0, maxX - minX)), "heightM" to round2(max(0.0, maxY - minY))
        ) else mapOf("minX" to 0.0, "minY" to 0.0, "maxX" to 0.0, "maxY" to 0.0, "widthM" to 0.0, "heightM" to 0.0)

        val totalDist = input.summary?.totalDistanceMeters?.takeIf { it > 0.0 } ?: computedDist
        val durationSec = if (minTs != Long.MAX_VALUE && maxTs >= minTs) (maxTs - minTs) / 1000.0 else 0.0

        val root = linkedMapOf<String, Any?>(
            "schemaVersion" to SCHEMA_VERSION,
            "meta" to mapOf(
                "sessionId" to input.sessionId, "generatedAtMs" to input.generatedAtMs, "device" to input.deviceModel,
                "anchored" to anchored, "crsMode" to crsMode, "rmseMeters" to round2(transform?.rmseMeters ?: 0.0),
                "settings" to mapOf(
                    "scanIntervalMs" to input.settings.scanIntervalMs, "deadzoneThresholdDbm" to input.settings.deadzoneThresholdDbm,
                    "pathLossExponentN" to input.settings.pathLossExponentN, "referenceTxPowerDbm" to input.settings.referenceTxPowerDbm,
                    "trackingMode" to input.settings.trackingMode.name, "stepLengthCm" to input.settings.stepLengthCm,
                    "enableGsm" to input.settings.enableGsm, "enabledBands" to input.settings.enabledBands.map { it.name },
                    "heatmapPalette" to input.settings.heatmapPalette.name
                ),
                "preflight" to input.preflight?.let { pf ->
                    mapOf(
                        "readyForSurvey" to pf.readyForSurvey, "readyForFastWalk" to pf.readyForFastWalk,
                        "blockingCount" to pf.blockingCount, "warningCount" to pf.warningCount,
                        "wifiScanThrottleEnabled" to pf.snapshot.wifiScanThrottleEnabled
                    )
                }
            ),
            "walkSummary" to mapOf(
                "totalDistanceM" to round2(totalDist), "stepCount" to (input.summary?.totalSteps ?: 0),
                "durationSec" to round2(durationSec), "sampleCount" to sampleJsonList.size, "bboxMeters" to bboxMap
            ),
            "gpsAnchors" to input.anchors.map { mapOf("localX" to it.localX, "localY" to it.localY, "latitude" to it.latitude, "longitude" to it.longitude) },
            "installedApsEstimated" to apJsonList,
            "interApSpacing" to spacingMap,
            "deadzones" to deadzoneJsonList,
            "gsmSummary" to gsmSummaryList,
            "roamingEvents" to roamingList,
            "samples" to sampleJsonList
        )

        val md = buildMarkdown(input, anchored, crsMode, transform?.rmseMeters ?: 0.0, totalDist, durationSec, apJsonList, located.spacing, deadzoneJsonList, gsmSummaryList, roamingList, sampleJsonList.size)
        return StructuredReportOutput(gson.toJson(root), md, aps.size, deadzoneJsonList.size, gsmSummaryList.map { it["operator"] }.distinct().size, sampleJsonList.size, anchored)
    }

    private fun buildMarkdown(
        input: StructuredReportInput, anchored: Boolean, crsMode: String, rmse: Double, totalDist: Double,
        durationSec: Double, aps: List<Map<String, Any?>>, spacing: ApSpacingSummary,
        deadzones: List<Map<String, Any?>>, gsmSummary: List<Map<String, Any?>>,
        roaming: List<Map<String, Any?>>, sampleCount: Int
    ): String = buildString {
        appendLine("# PingLynx RF Audit Report — `${input.sessionId}`")
        appendLine()
        appendLine("## Executive Metrics")
        appendLine("| Metric | Value |")
        appendLine("| :--- | :--- |")
        appendLine("| CRS / Anchors | `$crsMode` (${input.anchors.size} anchors${if (anchored) ", RMSE ${fmt(rmse)} m" else ""}) |")
        appendLine("| Distance Walked | ${fmt(totalDist)} m |")
        appendLine("| Steps | ${input.summary?.totalSteps ?: 0} |")
        appendLine("| Duration | ${fmt(durationSec)} s |")
        appendLine("| Samples | $sampleCount |")
        appendLine("| Auto-localized APs | ${aps.size} |")
        spacing.meanSpacingMeters?.let { appendLine("| Inter-AP Spacing (min / mean) | ${fmt(spacing.minSpacingMeters ?: it)} / ${fmt(it)} m |") }
        appendLine("| Deadzones (< ${input.settings.deadzoneThresholdDbm} dBm) | ${deadzones.size} |")
        appendLine("| GSM Entries | ${gsmSummary.size} |")
        appendLine("| Roaming Events | ${roaming.size} |")
        appendLine("| Path-Loss Model | `n=${input.locatorConfig.pathLossExponentN}`, `Tx=${input.locatorConfig.txPowerAt1mDbm} dBm` |")
        input.preflight?.let { appendLine("| Preflight | ready=${it.readyForSurvey}, fastWalk=${it.readyForFastWalk}, warnings=${it.warningCount} |") }
        appendLine()

        appendLine("## Auto-localized Existing APs")
        if (aps.isEmpty()) appendLine("_No Wi-Fi APs recorded._") else {
            appendLine("| BSSID | SSID | OUI | Band | Ch/Width | GPS | Max RSSI | TxPower | Est. Radius | Nearest AP |")
            appendLine("| :--- | :--- | :--- | :--- | :--- | :--- | ---: | ---: | ---: | ---: |")
            for (ap in aps) {
                val gps = fmtGps(ap["estimatedLat"] as Double?, ap["estimatedLon"] as Double?, ap["localX"] as Double, ap["localY"] as Double)
                val ch = "${ap["channel"] ?: "--"} / ${ap["widthMhz"] ?: "--"} MHz"
                val sp = (ap["nearestApDistanceM"] as Double?)?.let { "${fmt(it)} m" } ?: "--"
                appendLine("| `${ap["bssid"]}` | ${ap["ssid"]} | ${ap["vendor"] ?: "--"} | ${ap["band"]} | $ch | $gps | ${ap["maxRssiDbm"]} dBm | ${fmt(ap["avgTxPowerDbm"] as Double)} dBm | ${fmt(ap["estimatedRangeM"] as Double)} m | $sp |")
            }
        }
        appendLine()

        appendLine("## Critical Deadzones")
        if (deadzones.isEmpty()) appendLine("_No deadzones below threshold._") else {
            appendLine("| ID | Severity | GPS | Min / Avg dBm | Area (m²) | Nearest AP | Dist. to AP |")
            appendLine("| :--- | :--- | :--- | :--- | ---: | :--- | ---: |")
            for (dz in deadzones) {
                val gps = fmtGps(dz["centroidLat"] as Double?, dz["centroidLon"] as Double?, dz["localX"] as Double, dz["localY"] as Double)
                val dist = (dz["distanceToNearestApM"] as Double?)?.let { "${fmt(it)} m" } ?: "--"
                appendLine("| ${dz["id"]} | ${dz["severity"]} | $gps | ${fmt(dz["minDbm"] as Double)} / ${fmt(dz["avgDbm"] as Double)} | ${fmt(dz["areaM2"] as Double)} | `${dz["nearestApBssid"] ?: "--"}` | $dist |")
            }
        }
        appendLine()

        appendLine("## GSM Indoor Coverage Summary")
        if (gsmSummary.isEmpty()) appendLine("_No cellular observations recorded._") else {
            appendLine("| Operator | Tech | Avg RSRP | Min RSRP | Samples | Cell IDs |")
            appendLine("| :--- | :--- | ---: | ---: | ---: | :--- |")
            for (g in gsmSummary) {
                val avg = (g["avgRsrp"] as Double?)?.let { "${fmt(it)} dBm" } ?: "--"
                val min = g["minRsrp"]?.let { "$it dBm" } ?: "--"
                appendLine("| ${g["operator"]} | ${g["tech"]} | $avg | $min | ${g["sampleCount"]} | ${g["cellIds"]} |")
            }
        }
        appendLine()

        appendLine("## Roaming Issues Log")
        if (roaming.isEmpty()) appendLine("_No roaming transitions logged._") else {
            appendLine("| Timestamp (ms) | SSID | From → To | Latency (ms) | Dropped | RSSI |")
            appendLine("| ---: | :--- | :--- | ---: | :---: | :--- |")
            for (ev in roaming) {
                appendLine("| ${ev["timestampMs"]} | ${ev["ssid"]} | `${ev["fromBssid"]}` → `${ev["toBssid"]}` | ${ev["latencyMs"]} | ${ev["dropped"]} | ${ev["fromRssiDbm"]} → ${ev["toRssiDbm"]} dBm |")
            }
        }
    }

    private fun fmtGps(lat: Double?, lon: Double?, lx: Double, ly: Double): String =
        if (lat != null && lon != null) String.format(Locale.ROOT, "%.6f, %.6f", lat, lon)
        else String.format(Locale.ROOT, "local (%.1f, %.1f)", lx, ly)

    private fun fmt(v: Double): String = String.format(Locale.ROOT, "%.2f", v)
    private fun round2(v: Double): Double = if (v.isFinite()) (v * 100.0).roundToInt() / 100.0 else 0.0

    private class GsmAgg(val operator: String, val tech: CellTech) {
        var sumDbm = 0L; var minDbm = Int.MAX_VALUE; var count = 0
        val cellIds = linkedSetOf<Long>()
    }

    companion object {
        const val SCHEMA_VERSION = "1.0"
    }
}
