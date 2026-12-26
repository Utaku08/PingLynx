package com.example.wiprober.mapper.engine

import android.content.Context
import android.util.Base64
import com.example.wiprober.WifiRadioModel
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.KnownNetworkPolicy
import com.example.wiprober.engine.security.Point2F
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Input bundle for RFC 7946 GeoJSON and self-contained offline HTML report generation. */
data class MapExportInput(
    val sessionId: String,
    val samples: List<SessionSampleRecord>,
    val anchors: List<GeoAnchor> = emptyList(),
    val summary: SessionSummary? = null,
    val idwConfig: IdwConfig = IdwConfig(),
    val locatorConfig: ApLocatorConfig = ApLocatorConfig(),
    val generatedAtMs: Long = System.currentTimeMillis(),
    val settings: MapperSettings = MapperSettings(),
    val roamingEvents: List<RoamingEvent> = emptyList(),
    val preflight: PreflightReport? = null,
    val vendorLookup: ((String) -> String?)? = null,
    val precomputedStructured: StructuredReportOutput? = null,
    val photoPins: List<SitePhotoPin> = emptyList(),
    val roamDropEvents: List<RoamDropEvent> = emptyList(),
    val deltaGrid: HeatmapGrid? = null,
    val securityReport: SecurityAuditReport? = null,
    val auditObservations: List<AuditApObservation> = emptyList(),
    val knownPolicies: List<KnownNetworkPolicy> = emptyList(),
    val perimeterPolygon: List<Point2F> = emptyList(),
    val predictiveWalls: List<WallSegment> = emptyList(),
    val placedVirtualAps: List<PlacedAp> = emptyList()
)

/** Generated export artifacts and summary counts. */
data class MapExportResult(
    val geoJson: String,
    val html: String,
    val anchored: Boolean,
    val featureCount: Int,
    val apCount: Int,
    val deadzoneCount: Int
)

/**
 * Pure-Kotlin MIT exporter producing:
 * (a) RFC 7946 `.geojson` (walk path, AP markers, deadzone polygons)
 * (b) Single self-contained offline `.html` report embedding full map, inspector & download data.
 */
class InteractiveMapExporter(
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val apLocator: ApLocatorEngine = ApLocatorEngine(),
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
) {
    fun buildGeoJson(input: MapExportInput): String = analyzeAndBuild(input).geoJson

    fun buildHtml(input: MapExportInput, templateHtml: String): String =
        injectPayload(templateHtml, analyzeAndBuild(input).payloadJson)

    fun export(input: MapExportInput, templateHtml: String): MapExportResult {
        val built = analyzeAndBuild(input)
        return MapExportResult(built.geoJson, injectPayload(templateHtml, built.payloadJson), built.anchored, built.featureCount, built.apCount, built.deadzoneCount)
    }

    suspend fun exportToDirectory(
        input: MapExportInput,
        templateHtml: String,
        outputDir: File,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Pair<File, File> = withContext(ioDispatcher) {
        val safeId = requireSafeId(input.sessionId)
        if (!outputDir.exists() && !outputDir.mkdirs()) error("Unable to create export directory: ${outputDir.name}")
        val result = export(input, templateHtml)
        val geoFile = File(outputDir, "$safeId.geojson")
        val htmlFile = File(outputDir, "$safeId.html")
        writeAtomicUtf8(geoFile, result.geoJson); writeAtomicUtf8(htmlFile, result.html)
        geoFile to htmlFile
    }

    private data class BuiltBundle(
        val geoJson: String, val payloadJson: String, val anchored: Boolean,
        val featureCount: Int, val apCount: Int, val deadzoneCount: Int
    )

    private fun analyzeAndBuild(input: MapExportInput): BuiltBundle {
        val transform = if (input.anchors.size >= 2) runCatching { GeoAffineTransform.fit(input.anchors) }.getOrNull() else null
        val anchored = transform != null
        val crsMode = if (anchored) "WGS84" else "LOCAL_METRIC"
        val txPower = input.locatorConfig.txPowerAt1mDbm
        val resolveVendor: (String) -> String? = { mac ->
            if (input.settings.resolveOuiVendors) input.vendorLookup?.invoke(mac) else null
        }

        val wifiPositioned = mutableListOf<PositionedWifiSample>()
        val heatSamples = mutableListOf<HeatmapSample>()
        val strongestWidth = HashMap<String, Int?>()
        val strongestRssi = HashMap<String, Int>()
        val rawPath = mutableListOf<Triple<SessionSampleRecord, GeoPoint?, WifiObservation?>>()
        val wifiExport = mutableListOf<Map<String, Any?>>()
        val cellExport = mutableListOf<Map<String, Any?>>()

        for (rec in input.samples) {
            if (!rec.localX.isFinite() || !rec.localY.isFinite()) continue
            val geo = transform?.localToGeo(rec.localX, rec.localY)
            val bestWifi = rec.sample.wifi.firstOrNull { it.isConnected } ?: rec.sample.wifi.firstOrNull()
            rawPath += Triple(rec, geo, bestWifi)
            val bestCell = rec.sample.cells.firstOrNull { it.isRegistered } ?: rec.sample.cells.firstOrNull()
            val primaryDbm = bestWifi?.rssiDbm ?: bestCell?.primarySignalDbm
            if (primaryDbm != null) heatSamples += HeatmapSample(rec.localX, rec.localY, primaryDbm.toDouble())
            for (w in rec.sample.wifi) {
                wifiPositioned += PositionedWifiSample(rec.localX, rec.localY, w)
                val b = WifiRadioModel.normalizeBssid(w.bssid) ?: w.bssid.uppercase(Locale.ROOT)
                if (w.rssiDbm >= (strongestRssi[b] ?: Int.MIN_VALUE)) {
                    strongestRssi[b] = w.rssiDbm; strongestWidth[b] = w.channelWidthMhz
                }
                wifiExport += mapOf(
                    "x" to rec.localX, "y" to rec.localY, "lat" to geo?.latitude, "lon" to geo?.longitude,
                    "bssid" to b, "ssid" to w.ssid, "vendor" to resolveVendor(b), "band" to w.band.name,
                    "freq" to w.frequencyMhz, "ch" to WifiRadioModel.channel(w.frequencyMhz),
                    "width" to w.channelWidthMhz, "rssi" to w.rssiDbm, "txPower" to txPower,
                    "connected" to w.isConnected, "ts" to rec.sample.timestampMs
                )
            }
            for (c in rec.sample.cells) {
                val sig = c.primarySignalDbm ?: continue
                cellExport += mapOf(
                    "x" to rec.localX, "y" to rec.localY, "lat" to geo?.latitude, "lon" to geo?.longitude,
                    "tech" to c.tech.name, "op" to c.operator, "dbm" to sig,
                    "rsrp" to c.rsrpDbm, "rsrq" to c.rsrqDbm, "sinr" to c.rssnrDb,
                    "cellId" to c.cellId, "pci" to c.pci, "reg" to c.isRegistered
                )
            }
        }

        val grid = idwEngine.computeSync(heatSamples, input.idwConfig)
        val report = apLocator.locateAll(wifiPositioned, grid.deadzones, input.locatorConfig, transform)
        val aps = report.aps

        val pathPoints = rawPath.map { (rec, geo, w) ->
            val c = rec.sample.cells.firstOrNull { it.isRegistered } ?: rec.sample.cells.firstOrNull()
            val nearest = aps.minByOrNull { hypot(rec.localX - it.localX, rec.localY - it.localY) }
            val normBssid = w?.let { WifiRadioModel.normalizeBssid(it.bssid) ?: it.bssid.uppercase(Locale.ROOT) }
            mapOf(
                "x" to rec.localX, "y" to rec.localY, "lat" to geo?.latitude, "lon" to geo?.longitude,
                "ts" to rec.sample.timestampMs, "step" to rec.seq, "wifiCount" to rec.sample.wifi.size, "cellCount" to rec.sample.cells.size,
                "bestSsid" to w?.ssid, "bestBssid" to normBssid, "bestVendor" to normBssid?.let(resolveVendor),
                "bestRssi" to w?.rssiDbm, "bestBand" to w?.band?.name,
                "bestCh" to w?.let { WifiRadioModel.channel(it.frequencyMhz) }, "bestWidth" to w?.channelWidthMhz,
                "txPower" to txPower, "gsmOp" to c?.operator, "gsmTech" to c?.tech?.name,
                "gsmRsrp" to c?.rsrpDbm, "gsmRsrq" to c?.rsrqDbm, "gsmCellId" to c?.cellId, "gsmPci" to c?.pci,
                "nearestApBssid" to nearest?.bssid, "nearestApDistM" to nearest?.let { hypot(rec.localX - it.localX, rec.localY - it.localY) }
            )
        }

        val features = mutableListOf<Map<String, Any?>>()
        var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        fun track(pair: List<Double>) {
            if (pair[0] < minX) minX = pair[0]; if (pair[0] > maxX) maxX = pair[0]
            if (pair[1] < minY) minY = pair[1]; if (pair[1] > maxY) maxY = pair[1]
        }
        fun toCoord(lx: Double, ly: Double, geo: GeoPoint?): List<Double> =
            if (geo != null) listOf(geo.longitude, geo.latitude) else listOf(lx, ly)

        if (pathPoints.isNotEmpty()) {
            val coords = pathPoints.map { pt ->
                val c = if (pt["lat"] != null && pt["lon"] != null) listOf(pt["lon"] as Double, pt["lat"] as Double)
                else listOf(pt["x"] as Double, pt["y"] as Double)
                track(c); c
            }
            val geom = if (coords.size >= 2) mapOf("type" to "LineString", "coordinates" to coords)
            else mapOf("type" to "Point", "coordinates" to coords.first())
            features += mapOf(
                "type" to "Feature", "geometry" to geom,
                "properties" to mapOf(
                    "kind" to "walk_path", "sessionId" to input.sessionId, "crsMode" to crsMode, "anchored" to anchored,
                    "sampleCount" to input.samples.size, "totalSteps" to (input.summary?.totalSteps ?: 0),
                    "totalDistanceMeters" to (input.summary?.totalDistanceMeters ?: 0.0)
                )
            )
        }

        val apPayload = mutableListOf<Map<String, Any?>>()
        val seenLinks = HashSet<String>()
        val apLinks = mutableListOf<Map<String, Any?>>()
        for (ap in aps) {
            val coord = toCoord(ap.localX, ap.localY, ap.geoPoint); track(coord)
            val vendor = resolveVendor(ap.bssid)
            val nearest = aps.filter { it.bssid != ap.bssid }.minByOrNull { hypot(ap.localX - it.localX, ap.localY - it.localY) }
            val nearestDist = nearest?.let { hypot(ap.localX - it.localX, ap.localY - it.localY) }
            if (nearest != null && nearestDist != null) {
                val key = if (ap.bssid < nearest.bssid) "${ap.bssid}|${nearest.bssid}" else "${nearest.bssid}|${ap.bssid}"
                if (seenLinks.add(key)) {
                    apLinks += mapOf(
                        "fromBssid" to ap.bssid, "toBssid" to nearest.bssid,
                        "x1" to ap.localX, "y1" to ap.localY, "lat1" to ap.geoPoint?.latitude, "lon1" to ap.geoPoint?.longitude,
                        "x2" to nearest.localX, "y2" to nearest.localY, "lat2" to nearest.geoPoint?.latitude, "lon2" to nearest.geoPoint?.longitude,
                        "distM" to nearestDist
                    )
                }
            }
            features += mapOf(
                "type" to "Feature", "geometry" to mapOf("type" to "Point", "coordinates" to coord),
                "properties" to mapOf(
                    "kind" to "estimated_ap", "bssid" to ap.bssid, "ssid" to ap.ssid, "vendor" to vendor,
                    "band" to ap.band.name, "frequencyMhz" to ap.frequencyMhz, "channel" to WifiRadioModel.channel(ap.frequencyMhz),
                    "widthMhz" to strongestWidth[ap.bssid], "maxRssiDbm" to ap.maxRssiDbm, "meanRssiDbm" to ap.meanRssiDbm,
                    "txPowerDbm" to txPower, "estimatedRangeMeters" to ap.estimatedRangeMeters, "sampleCount" to ap.sampleCount,
                    "nearestApBssid" to nearest?.bssid, "nearestApDistanceM" to nearestDist,
                    "localX" to ap.localX, "localY" to ap.localY, "latitude" to ap.geoPoint?.latitude, "longitude" to ap.geoPoint?.longitude
                )
            )
            apPayload += mapOf(
                "bssid" to ap.bssid, "ssid" to ap.ssid, "vendor" to vendor, "band" to ap.band.name,
                "freq" to ap.frequencyMhz, "ch" to WifiRadioModel.channel(ap.frequencyMhz),
                "width" to strongestWidth[ap.bssid], "txPower" to txPower, "x" to ap.localX, "y" to ap.localY,
                "lat" to ap.geoPoint?.latitude, "lon" to ap.geoPoint?.longitude, "maxRssi" to ap.maxRssiDbm,
                "meanRssi" to ap.meanRssiDbm, "rangeM" to ap.estimatedRangeMeters, "samples" to ap.sampleCount,
                "nearestApBssid" to nearest?.bssid, "nearestApDistM" to nearestDist
            )
        }

        val dzPayload = mutableListOf<Map<String, Any?>>()
        report.deadzones.forEachIndexed { idx, dz ->
            val c = dz.cluster
            val half = max(0.5, sqrt(max(0.25, c.areaSqUnits)) * 0.5)
            val ring = listOf(
                c.centroidX - half to c.centroidY - half, c.centroidX + half to c.centroidY - half,
                c.centroidX + half to c.centroidY + half, c.centroidX - half to c.centroidY + half,
                c.centroidX - half to c.centroidY - half
            ).map { (lx, ly) -> toCoord(lx, ly, transform?.localToGeo(lx, ly)).also(::track) }
            val nearest = aps.minByOrNull { hypot(c.centroidX - it.localX, c.centroidY - it.localY) }
            val dist = nearest?.let { hypot(c.centroidX - it.localX, c.centroidY - it.localY) }
            val dzId = "DZ-${idx + 1}"
            features += mapOf(
                "type" to "Feature", "geometry" to mapOf("type" to "Polygon", "coordinates" to listOf(ring)),
                "properties" to mapOf(
                    "kind" to "deadzone", "id" to dzId, "severity" to c.severity.name,
                    "minRssiDbm" to c.minRssiDbm, "meanRssiDbm" to c.meanRssiDbm, "cellCount" to c.cellCount,
                    "areaSqUnits" to c.areaSqUnits, "nearestApBssid" to nearest?.bssid, "distanceToNearestApM" to dist,
                    "localX" to c.centroidX, "localY" to c.centroidY, "latitude" to dz.geoCentroid?.latitude, "longitude" to dz.geoCentroid?.longitude
                )
            )
            dzPayload += mapOf(
                "id" to dzId, "x" to c.centroidX, "y" to c.centroidY, "lat" to dz.geoCentroid?.latitude, "lon" to dz.geoCentroid?.longitude,
                "minRssi" to c.minRssiDbm, "meanRssi" to c.meanRssiDbm, "area" to c.areaSqUnits, "cells" to c.cellCount,
                "severity" to c.severity.name, "nearestApBssid" to nearest?.bssid, "distToNearestApM" to dist
            )
        }

        val collection = linkedMapOf<String, Any?>("type" to "FeatureCollection", "features" to features)
        if (minX.isFinite() && maxX.isFinite() && minY.isFinite() && maxY.isFinite()) {
            collection["bbox"] = listOf(minX, minY, maxX, maxY)
        }
        val geoJson = gson.toJson(collection)

        val structured = input.precomputedStructured ?: StructuredReportExporter(idwEngine, apLocator).export(
            StructuredReportInput(
                sessionId = input.sessionId, samples = input.samples, anchors = input.anchors, summary = input.summary,
                settings = input.settings, preflight = input.preflight, roamingEvents = input.roamingEvents,
                generatedAtMs = input.generatedAtMs, idwConfig = input.idwConfig, locatorConfig = input.locatorConfig,
                vendorLookup = input.vendorLookup
            )
        )

        val photoPinsPayload = input.photoPins.map { pin ->
            val dataUri = pin.photoPath?.let(::encodeWebpDataUri)
            mapOf(
                "id" to pin.id, "x" to pin.localX, "y" to pin.localY, "lat" to pin.lat, "lon" to pin.lon,
                "note" to pin.note, "bssid" to pin.currentBssid, "rssi" to pin.rssi, "ts" to pin.createdAtMs,
                "w" to pin.widthPx, "h" to pin.heightPx, "thumb" to dataUri
            )
        }
        val roamDropsPayload = input.roamDropEvents.map { ev ->
            mapOf(
                "x" to ev.localX, "y" to ev.localY, "lat" to ev.lat, "lon" to ev.lon,
                "from" to ev.fromBssid, "to" to ev.toBssid, "ssid" to ev.ssid,
                "outageMs" to ev.outageDurationMs, "lost" to ev.droppedPackets, "mos" to ev.mosAtEvent,
                "rssiBefore" to ev.rssiBeforeDbm, "rssiAfter" to ev.rssiAfterDbm, "kind" to ev.kind.name,
                "r" to ev.capabilities.dot11r, "k" to ev.capabilities.dot11k, "v" to ev.capabilities.dot11v
            )
        }
        val deltaPayload = input.deltaGrid?.takeIf { it.cols > 0 && it.rows > 0 }?.let { dg ->
            mapOf(
                "cols" to dg.cols, "rows" to dg.rows, "cellSize" to dg.cellSize,
                "originX" to dg.originX, "originY" to dg.originY,
                "values" to dg.rssiDbm.map { v -> if (v.isFinite()) (v * 10f).roundToInt() / 10f else null }
            )
        }

        val secReport: SecurityAuditReport = input.securityReport ?: run {
            val auditor = WifiSecurityAuditor()
            val obs = if (input.auditObservations.isNotEmpty()) input.auditObservations else {
                val strongest = HashMap<String, PositionedWifiSample>()
                for (ps in wifiPositioned) {
                    val b = WifiRadioModel.normalizeBssid(ps.observation.bssid) ?: ps.observation.bssid.uppercase(Locale.ROOT)
                    val cur = strongest[b]
                    if (cur == null || ps.observation.rssiDbm > cur.observation.rssiDbm) strongest[b] = ps
                }
                strongest.entries.map { (b, ps) ->
                    AuditApObservation(
                        bssid = b, ssid = ps.observation.ssid, rssiDbm = ps.observation.rssiDbm,
                        frequencyMhz = ps.observation.frequencyMhz, capabilities = "[RSN-PSK-CCMP][MFPC][MFPR]",
                        vendor = resolveVendor(b), observedX = ps.localX.toFloat(), observedY = ps.localY.toFloat()
                    )
                }
            }
            auditor.audit(obs, input.knownPolicies, input.perimeterPolygon, heatmapGrid = grid)
        }
        val securityPayload = mapOf(
            "riskScore" to secReport.riskScore,
            "riskGrade" to secReport.riskGrade.name,
            "auditedApCount" to secReport.auditedApCount,
            "malformedIeCount" to secReport.malformedIeCount,
            "findings" to secReport.findings.map { f ->
                mapOf("ruleId" to f.ruleId.name, "severity" to f.severity.name, "bssid" to f.bssid, "ssid" to f.ssid, "title" to f.title, "detail" to f.detail, "remediation" to f.remediation, "scoreImpact" to f.scoreImpact)
            },
            "remediations" to secReport.remediations
        )
        val simCatalogPayload = ApCatalog.BUILTIN_PROFILES.map { p ->
            mapOf(
                "id" to p.id, "name" to p.name, "ipRating" to p.ipRating, "pattern" to p.pattern.name,
                "poeWatts" to p.maxPoeWatts,
                "eirp24" to p.effectiveEirpDbm(RfBand.GHZ_2_4, true),
                "eirp5" to p.effectiveEirpDbm(RfBand.GHZ_5, true),
                "eirp6" to p.effectiveEirpDbm(RfBand.GHZ_6, true),
                "bw24" to p.radio24.horizontalBeamwidthDeg,
                "bw5" to p.radio5.horizontalBeamwidthDeg,
                "bw6" to p.radio6.horizontalBeamwidthDeg,
                "f2bDb" to p.frontToBackRatioDb
            )
        }
        val simWallsPayload = input.predictiveWalls.map { w ->
            mapOf("x1" to w.x1, "y1" to w.y1, "x2" to w.x2, "y2" to w.y2, "material" to w.material.label, "lossDb" to w.effectiveLossDb)
        }
        val simApsPayload = input.placedVirtualAps.map { a ->
            mapOf("id" to a.id, "profileId" to a.profile.id, "x" to a.x, "y" to a.y, "azimuthDeg" to a.azimuthDeg, "band" to a.band.name)
        }

        val payload = mapOf(
            "meta" to mapOf(
                "sessionId" to input.sessionId, "generatedAtMs" to input.generatedAtMs,
                "anchored" to anchored, "crsMode" to crsMode, "anchorCount" to input.anchors.size,
                "rmseMeters" to (transform?.rmseMeters ?: 0.0), "refLat" to transform?.refLatitude, "refLon" to transform?.refLongitude,
                "sampleCount" to input.samples.size, "totalSteps" to (input.summary?.totalSteps ?: 0),
                "totalDistanceMeters" to (input.summary?.totalDistanceMeters ?: 0.0),
                "deadzoneThresholdDbm" to input.idwConfig.deadzoneThresholdDbm,
                "pathLossExponentN" to input.locatorConfig.pathLossExponentN,
                "referenceTxPowerDbm" to txPower,
                "heatmapPalette" to input.settings.heatmapPalette.name,
                "heatmapMinDbm" to input.settings.heatmapMinDbm,
                "heatmapMaxDbm" to input.settings.heatmapMaxDbm
            ),
            "anchors" to input.anchors.map { mapOf("x" to it.localX, "y" to it.localY, "lat" to it.latitude, "lon" to it.longitude) },
            "path" to pathPoints, "wifiSamples" to wifiExport, "cellSamples" to cellExport,
            "aps" to apPayload, "apLinks" to apLinks, "deadzones" to dzPayload,
            "photoPins" to photoPinsPayload, "roamDrops" to roamDropsPayload, "deltaGrid" to deltaPayload,
            "security" to securityPayload, "simCatalog" to simCatalogPayload,
            "simWalls" to simWallsPayload, "simAps" to simApsPayload,
            "downloads" to mapOf("geoJson" to collection, "markdown" to structured.markdown, "structuredJson" to structured.json)
        )
        return BuiltBundle(geoJson, gson.toJson(payload), anchored, features.size, aps.size, dzPayload.size)
    }

    private fun encodeWebpDataUri(path: String): String? = runCatching {
        val f = File(path)
        if (!f.isFile || f.length() !in 1..160_000L) return null
        "data:image/webp;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
    }.getOrNull()

    private fun injectPayload(templateHtml: String, rawJson: String): String {
        require(templateHtml.contains(DATA_PLACEHOLDER)) { "Template missing required placeholder $DATA_PLACEHOLDER" }
        val safeJson = rawJson.replace("</", "<\\/").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return templateHtml.replace(DATA_PLACEHOLDER, safeJson)
    }

    private fun writeAtomicUtf8(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        if (target.exists() && !target.delete()) { tmp.delete(); error("Unable to replace ${target.name}") }
        if (!tmp.renameTo(target)) { tmp.delete(); error("Unable to commit ${target.name}") }
    }

    private fun requireSafeId(raw: String): String {
        require(SAFE_ID_REGEX.matches(raw)) { "Invalid sessionId '$raw'" }
        return raw
    }

    companion object {
        const val TEMPLATE_ASSET_NAME = "report_template.html"
        const val DATA_PLACEHOLDER = "/*__WIPROBER_DATA__*/null"
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        fun loadAssetTemplate(context: Context): String =
            context.assets.open(TEMPLATE_ASSET_NAME).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
}
