package com.example.wiprober.mapper.engine

import android.content.Context
import android.util.Base64
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.KnownNetworkPolicy
import com.example.wiprober.engine.security.Point2F
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityAuditReport
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Optional host-injected security evaluator so M6 keeps zero dependency on M5 (`engine-security`). */
typealias SecurityAuditEvaluator = (
    observations: List<AuditApObservation>,
    policies: List<KnownNetworkPolicy>,
    perimeter: List<Point2F>,
    grid: RfGridView?
) -> SecurityAuditReport

/**
 * Pure-Kotlin MIT exporter v2.0 producing:
 * (a) RFC 7946 `.geojson` (walk path, AP markers, detected walls, deadzone polygons, photo pins)
 * (b) Ultra-light single-payload offline `.html` viewer (ZERO `downloads` duplication!)
 */
class InteractiveMapExporter(
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val apLocator: ApLocatorEngine = ApLocatorEngine(),
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create(),
    private val securityEvaluator: SecurityAuditEvaluator? = null
) {
    fun buildGeoJson(input: MapExportInput): String = analyzeAndBuild(input).geoJson

    fun buildHtml(input: MapExportInput, templateHtml: String): String =
        injectPayload(templateHtml, analyzeAndBuild(input).payloadJson)

    fun export(input: MapExportInput, templateHtml: String): MapExportResult {
        val built = analyzeAndBuild(input)
        return MapExportResult(built.geoJson, injectPayload(templateHtml, built.payloadJson), built.anchored, built.featureCount, built.apCount, built.deadzoneCount)
    }

    suspend fun exportToDirectory(
        input: MapExportInput, templateHtml: String, outputDir: File, ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Pair<File, File> = withContext(ioDispatcher) {
        val safeId = requireSafeId(input.sessionId)
        if (!outputDir.exists() && !outputDir.mkdirs()) error("Unable to create export directory: ${outputDir.name}")
        val result = export(input, templateHtml)
        val geoFile = File(outputDir, "$safeId.geojson"); val htmlFile = File(outputDir, "$safeId.html")
        writeAtomicUtf8(geoFile, result.geoJson); writeAtomicUtf8(htmlFile, result.html)
        geoFile to htmlFile
    }

    private data class BuiltBundle(val geoJson: String, val payloadJson: String, val anchored: Boolean, val featureCount: Int, val apCount: Int, val deadzoneCount: Int)

    private fun analyzeAndBuild(input: MapExportInput): BuiltBundle {
        val transform = if (input.anchors.size >= 2) runCatching { GeoAffineTransform.fit(input.anchors) }.getOrNull() else null
        val origin = input.autoGnssOrigin
        val coordSource = when { transform != null -> CoordinateSource.AFFINE_GPS; origin != null -> CoordinateSource.AUTO_GNSS_ORIGIN; else -> CoordinateSource.LOCAL_METRIC }
        val anchored = coordSource != CoordinateSource.LOCAL_METRIC
        val crsMode = if (anchored) "WGS84" else "LOCAL_METRIC"
        val projectGeo: (Double, Double) -> GeoPoint? = { lx, ly ->
            when {
                transform != null -> transform.localToGeo(lx, ly).let { GeoPoint(r6(it.latitude), r6(it.longitude)) }
                origin != null -> RfSpectrumMath.projectFromOrigin(lx, ly, origin)
                else -> null
            }
        }
        val refRssi1m = r2(input.locatorConfig.txPowerAt1mDbm)
        val resolveVendor: (String) -> String? = { mac -> if (input.settings.resolveOuiVendors) input.vendorLookup?.invoke(mac) else null }

        val wifiPositioned = mutableListOf<PositionedWifiSample>()
        val allWifiObs = mutableListOf<WifiObservation>()
        val bestMetaByBssid = HashMap<String, WifiObservation>()
        val heatSamples = mutableListOf<HeatmapSample>()
        val rawPath = mutableListOf<Triple<SessionSampleRecord, GeoPoint?, WifiObservation?>>()
        val wifiExport = mutableListOf<Map<String, Any?>>()
        val cellExport = mutableListOf<Map<String, Any?>>()
        val gsmBuckets = linkedMapOf<Pair<String, CellTech>, MutableList<Int>>()

        for (rec in input.samples) {
            if (!rec.localX.isFinite() || !rec.localY.isFinite()) continue
            val geo = projectGeo(rec.localX, rec.localY)
            val bestWifi = rec.sample.wifi.firstOrNull { it.isConnected } ?: rec.sample.wifi.firstOrNull()
            rawPath += Triple(rec, geo, bestWifi)
            val bestCell = rec.sample.cells.firstOrNull { it.isRegistered }
            val primaryDbm = bestWifi?.rssiDbm ?: bestCell?.primarySignalDbm
            if (primaryDbm != null) heatSamples += HeatmapSample(rec.localX, rec.localY, primaryDbm.toDouble())
            for (w in rec.sample.wifi) {
                val b = WifiRadioCodec.normalizeBssid(w.bssid) ?: w.bssid.uppercase(Locale.ROOT)
                val vendor = resolveVendor(b) ?: w.vendor
                val enr = w.copy(bssid = b, vendor = vendor)
                wifiPositioned += PositionedWifiSample(rec.localX, rec.localY, enr); allWifiObs += enr
                val cur = bestMetaByBssid[b]; if (cur == null || enr.rssiDbm >= cur.rssiDbm) bestMetaByBssid[b] = enr
                wifiExport += mapOf("x" to r2(rec.localX), "y" to r2(rec.localY), "lat" to geo?.latitude, "lon" to geo?.longitude, "bssid" to b, "ssid" to enr.ssid, "vendor" to vendor, "band" to enr.band.name, "freq" to enr.frequencyMhz, "ch" to WifiRadioCodec.channel(enr.frequencyMhz), "width" to enr.channelWidthMhz, "rssi" to enr.rssiDbm, "eirp" to RfSpectrumMath.nominalTxPowerEirpDbm(enr.band), "ref1m" to refRssi1m, "connected" to enr.isConnected, "ts" to rec.sample.timestampMs)
            }
            for (c in rec.sample.cells) {
                val sig = c.primarySignalDbm ?: continue
                if (!c.isRegistered || sig <= -135 || (c.rsrpDbm != null && c.rsrpDbm!! <= -135)) continue
                gsmBuckets.getOrPut(c.operator.ifBlank { "Unknown" } to c.tech) { mutableListOf() }.add(sig)
                cellExport += mapOf("x" to r2(rec.localX), "y" to r2(rec.localY), "lat" to geo?.latitude, "lon" to geo?.longitude, "tech" to c.tech.name, "op" to c.operator, "dbm" to sig, "rsrp" to c.rsrpDbm, "rsrq" to c.rsrqDbm, "sinr" to c.rssnrDb, "cellId" to c.cellId, "pci" to c.pci, "reg" to true)
            }
        }

        val grid = idwEngine.computeSync(heatSamples, input.idwConfig)
        val interfByBssid = RfSpectrumMath.computeApInterference(allWifiObs)
        val report = apLocator.locateAll(wifiPositioned, grid.deadzones, input.locatorConfig, transform, resolveVendor)
        val aps = report.aps

        var covValid = 0; var covOk = 0
        for (v in grid.rssiDbm) if (v.isFinite()) { covValid++; if (v >= -65f) covOk++ }
        val covPct65 = if (covValid > 0) r2(covOk * 100.0 / covValid) else 0.0

        val pathPoints = rawPath.map { (rec, geo, w) ->
            val c = rec.sample.cells.firstOrNull { it.isRegistered }
            val nearest = aps.minByOrNull { hypot(rec.localX - it.localX, rec.localY - it.localY) }
            val nb = w?.let { WifiRadioCodec.normalizeBssid(it.bssid) ?: it.bssid.uppercase(Locale.ROOT) }
            val maxCong = rec.sample.wifi.maxOfOrNull { interfByBssid[WifiRadioCodec.normalizeBssid(it.bssid) ?: it.bssid]?.congestionScore ?: 0 } ?: 0
            mapOf("x" to r2(rec.localX), "y" to r2(rec.localY), "lat" to geo?.latitude, "lon" to geo?.longitude, "ts" to rec.sample.timestampMs, "step" to rec.seq, "cong" to maxCong, "bestSsid" to w?.ssid, "bestBssid" to nb, "bestVendor" to nb?.let { resolveVendor(it) ?: w.vendor }, "bestRssi" to w?.rssiDbm, "bestBand" to w?.band?.name, "bestCh" to w?.let { WifiRadioCodec.channel(it.frequencyMhz) }, "bestWidth" to w?.channelWidthMhz, "gsmOp" to c?.operator, "gsmTech" to c?.tech?.name, "gsmRsrp" to c?.rsrpDbm, "nearestApBssid" to nearest?.bssid, "nearestApDistM" to nearest?.let { r2(hypot(rec.localX - it.localX, rec.localY - it.localY)) })
        }

        val features = mutableListOf<Map<String, Any?>>()
        var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY; var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        fun track(pair: List<Double>) { if (pair[0] < minX) minX = pair[0]; if (pair[0] > maxX) maxX = pair[0]; if (pair[1] < minY) minY = pair[1]; if (pair[1] > maxY) maxY = pair[1] }
        fun toCoord(lx: Double, ly: Double, geo: GeoPoint?): List<Double> = if (geo != null) listOf(r6(geo.longitude), r6(geo.latitude)) else listOf(r2(lx), r2(ly))

        if (pathPoints.isNotEmpty()) {
            val coords = pathPoints.map { pt -> (if (pt["lat"] != null && pt["lon"] != null) listOf(r6(pt["lon"] as Double), r6(pt["lat"] as Double)) else listOf(r2(pt["x"] as Double), r2(pt["y"] as Double))).also(::track) }
            val geom = if (coords.size >= 2) mapOf("type" to "LineString", "coordinates" to coords) else mapOf("type" to "Point", "coordinates" to coords.first())
            features += mapOf("type" to "Feature", "geometry" to geom, "properties" to mapOf("kind" to "walk_path", "sessionId" to input.sessionId, "crsMode" to crsMode, "coordinateSource" to coordSource.name, "anchored" to anchored, "sampleCount" to input.samples.size, "totalSteps" to (input.summary?.totalSteps ?: 0), "totalDistanceMeters" to r2(input.summary?.totalDistanceMeters ?: 0.0)))
        }

        val apPayload = mutableListOf<Map<String, Any?>>(); val apLinks = mutableListOf<Map<String, Any?>>(); val seenLinks = HashSet<String>()
        for (ap in aps) {
            val geo = ap.geoPoint?.let { GeoPoint(r6(it.latitude), r6(it.longitude)) } ?: projectGeo(ap.localX, ap.localY)
            val coord = toCoord(ap.localX, ap.localY, geo); track(coord)
            val meta = bestMetaByBssid[ap.bssid]; val im = interfByBssid[ap.bssid]
            val vendor = resolveVendor(ap.bssid) ?: ap.vendor ?: meta?.vendor
            val nearest = aps.filter { it.bssid != ap.bssid }.minByOrNull { hypot(ap.localX - it.localX, ap.localY - it.localY) }
            val nearestDist = nearest?.let { r2(hypot(ap.localX - it.localX, ap.localY - it.localY)) }
            if (nearest != null && nearestDist != null && seenLinks.add(if (ap.bssid < nearest.bssid) "${ap.bssid}|${nearest.bssid}" else "${nearest.bssid}|${ap.bssid}")) {
                val nGeo = nearest.geoPoint?.let { GeoPoint(r6(it.latitude), r6(it.longitude)) } ?: projectGeo(nearest.localX, nearest.localY)
                apLinks += mapOf("fromBssid" to ap.bssid, "toBssid" to nearest.bssid, "x1" to r2(ap.localX), "y1" to r2(ap.localY), "lat1" to geo?.latitude, "lon1" to geo?.longitude, "x2" to r2(nearest.localX), "y2" to r2(nearest.localY), "lat2" to nGeo?.latitude, "lon2" to nGeo?.longitude, "distM" to nearestDist)
            }
            val props = mapOf("kind" to "estimated_ap", "bssid" to ap.bssid, "groupedBssids" to ap.groupedBssids, "ssid" to ap.ssid, "ouiVendor" to vendor, "wifiStandard" to (meta?.wifiStandard?.ifBlank { "Wi-Fi" } ?: "Wi-Fi"), "security" to (meta?.security?.ifBlank { "UNKNOWN" } ?: "UNKNOWN"), "ie80211rkv" to meta?.ie80211rkv.orEmpty(), "band" to ap.band.name, "frequencyMhz" to ap.frequencyMhz, "channel" to WifiRadioCodec.channel(ap.frequencyMhz), "widthMhz" to meta?.channelWidthMhz, "maxRssiDbm" to ap.maxRssiDbm, "meanRssiDbm" to r2(ap.meanRssiDbm), "txPowerEirpDbm" to RfSpectrumMath.nominalTxPowerEirpDbm(ap.band), "refRssi1mDbm" to refRssi1m, "estimatedRangeM" to r2(ap.estimatedRangeMeters), "coChannelCount" to (im?.coChannelCount ?: 0), "adjacentChannelCount" to (im?.adjacentChannelCount ?: 0), "interferenceDbm" to r2(im?.interferenceDbm ?: -95.0), "congestionScore" to (im?.congestionScore ?: 0), "sampleCount" to ap.sampleCount, "nearestApBssid" to nearest?.bssid, "nearestApDistanceM" to nearestDist, "localX" to r2(ap.localX), "localY" to r2(ap.localY), "lat" to geo?.latitude, "lon" to geo?.longitude)
            features += mapOf("type" to "Feature", "geometry" to mapOf("type" to "Point", "coordinates" to coord), "properties" to props)
            apPayload += props + mapOf("x" to r2(ap.localX), "y" to r2(ap.localY), "ch" to WifiRadioCodec.channel(ap.frequencyMhz), "width" to meta?.channelWidthMhz, "vendor" to vendor, "maxRssi" to ap.maxRssiDbm, "meanRssi" to r2(ap.meanRssiDbm), "rangeM" to r2(ap.estimatedRangeMeters), "nearestApDistM" to nearestDist, "samples" to ap.sampleCount)
        }

        val wallList = input.detectedWalls.map { w ->
            val g1 = projectGeo(w.x1.toDouble(), w.y1.toDouble()); val g2 = projectGeo(w.x2.toDouble(), w.y2.toDouble())
            val c1 = toCoord(w.x1.toDouble(), w.y1.toDouble(), g1).also(::track); val c2 = toCoord(w.x2.toDouble(), w.y2.toDouble(), g2).also(::track)
            features += mapOf("type" to "Feature", "geometry" to mapOf("type" to "LineString", "coordinates" to listOf(c1, c2)), "properties" to mapOf("kind" to "detected_wall", "material" to w.material.name, "label" to w.material.label, "lossDb" to r2(w.effectiveLossDb.toDouble()), "source" to w.source.name))
            mapOf("x1" to r2(w.x1.toDouble()), "y1" to r2(w.y1.toDouble()), "x2" to r2(w.x2.toDouble()), "y2" to r2(w.y2.toDouble()), "lat1" to g1?.latitude, "lon1" to g1?.longitude, "lat2" to g2?.latitude, "lon2" to g2?.longitude, "material" to w.material.name, "label" to w.material.label, "lossDb" to r2(w.effectiveLossDb.toDouble()), "source" to w.source.name)
        }

        val dzPayload = mutableListOf<Map<String, Any?>>()
        report.deadzones.forEachIndexed { idx, dz ->
            val c = dz.cluster; val half = max(0.5, sqrt(max(0.25, c.areaSqUnits)) * 0.5)
            val geo = dz.geoCentroid?.let { GeoPoint(r6(it.latitude), r6(it.longitude)) } ?: projectGeo(c.centroidX, c.centroidY)
            val ring = listOf(c.centroidX - half to c.centroidY - half, c.centroidX + half to c.centroidY - half, c.centroidX + half to c.centroidY + half, c.centroidX - half to c.centroidY + half, c.centroidX - half to c.centroidY - half).map { (lx, ly) -> toCoord(lx, ly, projectGeo(lx, ly)).also(::track) }
            val nearest = aps.minByOrNull { hypot(c.centroidX - it.localX, c.centroidY - it.localY) }
            val dist = nearest?.let { r2(hypot(c.centroidX - it.localX, c.centroidY - it.localY)) }
            features += mapOf("type" to "Feature", "geometry" to mapOf("type" to "Polygon", "coordinates" to listOf(ring)), "properties" to mapOf("kind" to "deadzone", "id" to "DZ-${idx + 1}", "severity" to c.severity.name, "minRssiDbm" to r2(c.minRssiDbm), "meanRssiDbm" to r2(c.meanRssiDbm), "areaM2" to r2(c.areaSqUnits), "nearestApBssid" to nearest?.bssid, "distanceToNearestApM" to dist))
            dzPayload += mapOf("id" to "DZ-${idx + 1}", "x" to r2(c.centroidX), "y" to r2(c.centroidY), "lat" to geo?.latitude, "lon" to geo?.longitude, "minRssi" to r2(c.minRssiDbm), "meanRssi" to r2(c.meanRssiDbm), "area" to r2(c.areaSqUnits), "cells" to c.cellCount, "severity" to c.severity.name, "nearestApBssid" to nearest?.bssid, "distToNearestApM" to dist)
        }

        val pinPayload = input.photoPins.map { pin ->
            val geo = if (pin.lat != null && pin.lon != null) GeoPoint(r6(pin.lat!!), r6(pin.lon!!)) else projectGeo(pin.localX, pin.localY)
            features += mapOf("type" to "Feature", "geometry" to mapOf("type" to "Point", "coordinates" to toCoord(pin.localX, pin.localY, geo).also(::track)), "properties" to mapOf("kind" to "photo_pin", "id" to pin.id, "note" to pin.note, "bssid" to pin.currentBssid, "rssiDbm" to pin.rssi))
            mapOf("id" to pin.id, "x" to r2(pin.localX), "y" to r2(pin.localY), "lat" to geo?.latitude, "lon" to geo?.longitude, "note" to pin.note, "bssid" to pin.currentBssid, "rssi" to pin.rssi, "ts" to pin.createdAtMs, "w" to pin.widthPx, "h" to pin.heightPx, "thumb" to pin.photoPath?.let(::encodeWebpDataUri))
        }

        val collection = linkedMapOf<String, Any?>("type" to "FeatureCollection", "crsMode" to crsMode, "features" to features)
        if (minX.isFinite() && maxX.isFinite() && minY.isFinite() && maxY.isFinite()) collection["bbox"] = listOf(minX, minY, maxX, maxY)
        val geoJson = gson.toJson(collection)

        val secReport = resolveSecurityReport(input, bestMetaByBssid.values.toList(), grid)
        val interfSummary = bestMetaByBssid.values.groupBy { it.band to WifiRadioCodec.channel(it.frequencyMhz) }.entries.filter { it.key.second != null }.map { (k, l) -> mapOf("band" to k.first.name, "channel" to k.second, "apCount" to l.size, "maxCoChannel" to (l.maxOfOrNull { interfByBssid[it.bssid]?.coChannelCount ?: 0 } ?: 0), "maxAdjacentChannel" to (l.maxOfOrNull { interfByBssid[it.bssid]?.adjacentChannelCount ?: 0 } ?: 0), "congestionScore" to (l.maxOfOrNull { interfByBssid[it.bssid]?.congestionScore ?: 0 } ?: 0)) }.sortedByDescending { it["congestionScore"] as Int }
        val gsmSummary = gsmBuckets.map { (k, vals) -> mapOf("operator" to k.first, "tech" to k.second.name, "avgRsrp" to r2(vals.average()), "minRsrp" to vals.min(), "sampleCount" to vals.size) }
        val simWalls = (wallList + input.predictiveWalls.map { w -> mapOf("x1" to r2(w.x1.toDouble()), "y1" to r2(w.y1.toDouble()), "x2" to r2(w.x2.toDouble()), "y2" to r2(w.y2.toDouble()), "material" to w.material.name, "label" to w.material.label, "lossDb" to r2(w.effectiveLossDb.toDouble()), "source" to w.source.name) })

        // ZERO DUPLICATION: no `downloads.structuredJson`, `downloads.markdown`, or `downloads.geoJson`!
        val payload = linkedMapOf<String, Any?>(
            "schemaVersion" to StructuredReportExporter.SCHEMA_VERSION,
            "meta" to mapOf("sessionId" to input.sessionId, "generatedAtMs" to input.generatedAtMs, "anchored" to anchored, "crsMode" to crsMode, "coordinateSource" to coordSource.name, "anchorCount" to input.anchors.size, "rmseMeters" to r2(transform?.rmseMeters ?: 0.0), "refLat" to (transform?.refLatitude ?: origin?.latitude), "refLon" to (transform?.refLongitude ?: origin?.longitude), "sampleCount" to input.samples.size, "totalSteps" to (input.summary?.totalSteps ?: 0), "totalDistanceMeters" to r2(input.summary?.totalDistanceMeters ?: 0.0), "coveragePctAt65Dbm" to covPct65, "deadzoneThresholdDbm" to input.idwConfig.deadzoneThresholdDbm, "pathLossExponentN" to input.locatorConfig.pathLossExponentN, "refRssi1mDbm" to refRssi1m, "scanIntervalMs" to input.settings.scanIntervalMs, "heatmapPalette" to input.settings.heatmapPalette.name, "heatmapMinDbm" to input.settings.heatmapMinDbm, "heatmapMaxDbm" to input.settings.heatmapMaxDbm),
            "anchors" to input.anchors.map { mapOf("x" to r2(it.localX), "y" to r2(it.localY), "lat" to r6(it.latitude), "lon" to r6(it.longitude)) },
            "path" to pathPoints, "wifiSamples" to wifiExport, "cellSamples" to cellExport, "gsmSummary" to gsmSummary,
            "aps" to apPayload, "apLinks" to apLinks, "interferenceSummary" to interfSummary,
            "detectedWalls" to wallList, "deadzones" to dzPayload, "photoPins" to pinPayload,
            "roamingEvents" to input.roamingEvents.map { ev -> mapOf("ts" to ev.timestampMs, "from" to ev.fromBssid, "to" to ev.toBssid, "ssid" to ev.ssid, "latencyMs" to ev.latencyMs, "dropped" to ev.dropped, "fromRssi" to ev.fromRssiDbm, "toRssi" to ev.toRssiDbm) },
            "roamDrops" to input.roamDropEvents.map { ev -> mapOf("x" to r2(ev.localX), "y" to r2(ev.localY), "lat" to ev.lat?.let(::r6), "lon" to ev.lon?.let(::r6), "from" to ev.fromBssid, "to" to ev.toBssid, "ssid" to ev.ssid, "outageMs" to ev.outageDurationMs, "lost" to ev.droppedPackets, "mos" to r2(ev.mosAtEvent), "rssiBefore" to ev.rssiBeforeDbm, "rssiAfter" to ev.rssiAfterDbm, "kind" to ev.kind.name, "r" to ev.capabilities.dot11r, "k" to ev.capabilities.dot11k, "v" to ev.capabilities.dot11v) },
            "deltaGrid" to input.deltaGrid?.takeIf { it.cols > 0 && it.rows > 0 }?.let { dg -> mapOf("cols" to dg.cols, "rows" to dg.rows, "cellSize" to dg.cellSize, "originX" to r2(dg.originX), "originY" to r2(dg.originY), "values" to dg.rssiDbm.map { v -> if (v.isFinite()) (v * 10f).roundToInt() / 10f else null }) },
            "security" to mapOf("riskScore" to secReport.riskScore, "riskGrade" to secReport.riskGrade.name, "auditedApCount" to secReport.auditedApCount, "malformedIeCount" to secReport.malformedIeCount, "findings" to secReport.findings.map { f -> mapOf("ruleId" to f.ruleId.name, "severity" to f.severity.name, "bssid" to f.bssid, "ssid" to f.ssid, "title" to f.title, "detail" to f.detail, "remediation" to f.remediation, "scoreImpact" to f.scoreImpact) }, "remediations" to secReport.remediations),
            "simCatalog" to ApCatalog.BUILTIN_PROFILES.map { p -> mapOf("id" to p.id, "name" to p.name, "ipRating" to p.ipRating, "pattern" to p.pattern.name, "poeWatts" to p.maxPoeWatts, "eirp24" to p.effectiveEirpDbm(RfBand.GHZ_2_4, true), "eirp5" to p.effectiveEirpDbm(RfBand.GHZ_5, true), "eirp6" to p.effectiveEirpDbm(RfBand.GHZ_6, true), "bw24" to p.radio24.horizontalBeamwidthDeg, "bw5" to p.radio5.horizontalBeamwidthDeg, "bw6" to p.radio6.horizontalBeamwidthDeg, "f2bDb" to p.frontToBackRatioDb) },
            "simWalls" to simWalls,
            "simAps" to input.placedVirtualAps.map { a -> mapOf("id" to a.id, "profileId" to a.profile.id, "x" to r2(a.x.toDouble()), "y" to r2(a.y.toDouble()), "azimuthDeg" to a.azimuthDeg, "band" to a.band.name) }
        )
        return BuiltBundle(geoJson, gson.toJson(payload), anchored, features.size, aps.size, dzPayload.size)
    }

    private fun resolveSecurityReport(input: MapExportInput, uniqueAps: List<WifiObservation>, grid: HeatmapGrid): SecurityAuditReport {
        input.securityReport?.let { return it }
        val obs = if (input.auditObservations.isNotEmpty()) input.auditObservations else uniqueAps.map { w ->
            AuditApObservation(bssid = w.bssid, ssid = w.ssid, rssiDbm = w.rssiDbm, frequencyMhz = w.frequencyMhz, capabilities = w.security.ifBlank { "UNKNOWN" }, vendor = w.vendor)
        }
        return securityEvaluator?.invoke(obs, input.knownPolicies, input.perimeterPolygon, grid)
            ?: SecurityAuditReport(0, RiskGrade.LOW, emptyList(), emptyList(), obs.size, 0)
    }

    private fun encodeWebpDataUri(path: String): String? = runCatching {
        val f = File(path); if (!f.isFile || f.length() !in 1..160_000L) return null
        "data:image/webp;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
    }.getOrNull()

    private fun injectPayload(templateHtml: String, rawJson: String): String {
        require(templateHtml.contains(DATA_PLACEHOLDER)) { "Template missing required placeholder $DATA_PLACEHOLDER" }
        return templateHtml.replace(DATA_PLACEHOLDER, rawJson.replace("</", "<\\/").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"))
    }

    private fun writeAtomicUtf8(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp"); tmp.writeText(content, StandardCharsets.UTF_8)
        if (target.exists() && !target.delete()) { tmp.delete(); error("Unable to replace ${target.name}") }
        if (!tmp.renameTo(target)) { tmp.delete(); error("Unable to commit ${target.name}") }
    }

    private fun r2(v: Double): Double = RfSpectrumMath.round2(v)
    private fun r6(v: Double): Double = RfSpectrumMath.round6(v)
    private fun requireSafeId(raw: String): String { require(SAFE_ID_REGEX.matches(raw)) { "Invalid sessionId '$raw'" }; return raw }

    companion object {
        const val TEMPLATE_ASSET_NAME = "report_template.html"
        const val DATA_PLACEHOLDER = "/*__WIPROBER_DATA__*/null"
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        fun loadAssetTemplate(context: Context): String = context.assets.open(TEMPLATE_ASSET_NAME).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
}
