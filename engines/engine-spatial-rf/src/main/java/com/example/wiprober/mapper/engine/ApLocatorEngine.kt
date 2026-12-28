package com.example.wiprober.mapper.engine

import com.example.wiprober.JsonModel
import com.example.wiprober.core.radio.WifiRadioCodec
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Single Wi-Fi AP observation paired with its local indoor coordinate. */
data class PositionedWifiSample(
    val localX: Double,
    val localY: Double,
    val observation: WifiObservation
)

/** Log-Distance path-loss and filtering configuration (default `n = 2.8` for metal warehouses). */
@JsonModel
data class ApLocatorConfig(
    val txPowerAt1mDbm: Double = -40.0,
    val pathLossExponentN: Double = 2.8,
    val minRangeMeters: Double = 0.25,
    val maxRangeMeters: Double = 250.0,
    val minSamplesPerAp: Int = 1,
    val clusterRadiusMeters: Double = 3.0,
    val groupMultiBssidAps: Boolean = true
) {
    init {
        require(txPowerAt1mDbm.isFinite()) { "txPowerAt1mDbm must be finite" }
        require(pathLossExponentN.isFinite() && pathLossExponentN > 0.0) { "pathLossExponentN must be > 0" }
        require(minRangeMeters.isFinite() && minRangeMeters > 0.0) { "minRangeMeters must be > 0" }
        require(maxRangeMeters.isFinite() && maxRangeMeters >= minRangeMeters) { "maxRangeMeters must be >= minRangeMeters" }
        require(minSamplesPerAp >= 1) { "minSamplesPerAp must be >= 1" }
        require(clusterRadiusMeters.isFinite() && clusterRadiusMeters > 0.0) { "clusterRadiusMeters must be > 0" }
    }

    companion object {
        fun fromSettings(settings: MapperSettings): ApLocatorConfig = ApLocatorConfig(
            txPowerAt1mDbm = settings.referenceTxPowerDbm,
            pathLossExponentN = settings.pathLossExponentN,
            clusterRadiusMeters = settings.apClusterRadiusM,
            groupMultiBssidAps = settings.groupMultiBssidAps
        )
    }
}

/** Pairwise metric separation between two estimated access points. */
@JsonModel
data class ApSpacingPair(
    val bssidA: String,
    val bssidB: String,
    val ssidA: String,
    val ssidB: String,
    val band: RfBand,
    val distanceMeters: Double
)

/** Summary statistics of inter-AP spacing across estimated APs. */
@JsonModel
data class ApSpacingSummary(
    val minSpacingMeters: Double? = null,
    val meanSpacingMeters: Double? = null,
    val maxSpacingMeters: Double? = null,
    val pairs: List<ApSpacingPair> = emptyList()
)

/** Combined AP localization, projected deadzone, and inter-AP spacing output. */
data class LocatorReport(
    val aps: List<EstimatedApLocation>,
    val deadzones: List<ProjectedDeadzone>,
    val spacing: ApSpacingSummary = ApSpacingSummary()
)

/**
 * Pure-JVM AP locator using RSSI-weighted barycenter (`w = 10^(rssi/10)`),
 * Log-Distance path-loss range estimation (`d = 10^((TxPower - RSSI)/(10*n))`),
 * pairwise inter-AP spacing, and optional [GeoAffineTransform] projection to GPS.
 */
class ApLocatorEngine(
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    fun estimateRangeMeters(
        rssiDbm: Double,
        txPowerAt1mDbm: Double = -40.0,
        pathLossExponentN: Double = 2.8,
        minRangeMeters: Double = 0.25,
        maxRangeMeters: Double = 250.0
    ): Double {
        require(rssiDbm.isFinite() && txPowerAt1mDbm.isFinite()) { "RSSI and TxPower must be finite" }
        require(pathLossExponentN.isFinite() && pathLossExponentN > 0.0) { "pathLossExponentN must be > 0" }
        val distance = 10.0.pow((txPowerAt1mDbm - rssiDbm) / (10.0 * pathLossExponentN))
        return if (distance.isFinite()) distance.coerceIn(minRangeMeters, maxRangeMeters) else maxRangeMeters
    }

    fun estimateApPositions(
        samples: List<PositionedWifiSample>,
        settings: MapperSettings,
        geoTransform: GeoAffineTransform? = null,
        vendorLookup: ((String) -> String?)? = null
    ): List<EstimatedApLocation> = estimateApPositions(samples, ApLocatorConfig.fromSettings(settings), geoTransform, vendorLookup)

    fun estimateApPositions(
        samples: List<PositionedWifiSample>,
        config: ApLocatorConfig = ApLocatorConfig(),
        geoTransform: GeoAffineTransform? = null,
        vendorLookup: ((String) -> String?)? = null
    ): List<EstimatedApLocation> {
        val grouped = linkedMapOf<String, MutableList<PositionedWifiSample>>()
        val seenTimestampsByBssid = HashMap<String, HashSet<Long>>()
        for (sample in samples) {
            if (!sample.localX.isFinite() || !sample.localY.isFinite()) continue
            val bssid = WifiRadioCodec.normalizeBssid(sample.observation.bssid) ?: continue
            val tsMicros = sample.observation.seenAtMicros
            if (tsMicros > 0L) {
                val seenSet = seenTimestampsByBssid.getOrPut(bssid) { HashSet() }
                if (!seenSet.add(tsMicros)) continue
            }
            grouped.getOrPut(bssid) { mutableListOf() } += sample
        }

        val estimates = ArrayList<EstimatedApLocation>(grouped.size)
        for ((bssid, group) in grouped) {
            if (group.size < config.minSamplesPerAp) continue
            var weightedX = 0.0
            var weightedY = 0.0
            var weightSum = 0.0
            var rssiSum = 0.0
            var strongest = group[0]
            var firstNonBlankSsid = ""
            for (i in group.indices) {
                val entry = group[i]
                val obs = entry.observation
                val rssi = obs.rssiDbm
                rssiSum += rssi
                if (rssi > strongest.observation.rssiDbm) strongest = entry
                if (firstNonBlankSsid.isEmpty() && obs.ssid.isNotBlank()) firstNonBlankSsid = obs.ssid
                val w = exp(rssi * LN10_DIV_10)
                if (w.isFinite() && w > 0.0) {
                    weightedX += w * entry.localX
                    weightedY += w * entry.localY
                    weightSum += w
                }
            }
            if (weightSum <= 0.0) continue
            val estX = RfSpectrumMath.round2(weightedX / weightSum)
            val estY = RfSpectrumMath.round2(weightedY / weightSum)
            val maxRssi = strongest.observation.rssiDbm
            val ssid = strongest.observation.ssid.ifBlank { firstNonBlankSsid }
            estimates += EstimatedApLocation(
                bssid = bssid,
                ssid = ssid,
                band = strongest.observation.band,
                frequencyMhz = strongest.observation.frequencyMhz,
                localX = estX,
                localY = estY,
                geoPoint = geoTransform?.localToGeo(estX, estY),
                maxRssiDbm = maxRssi,
                meanRssiDbm = RfSpectrumMath.round2(rssiSum / group.size),
                estimatedRangeMeters = RfSpectrumMath.round2(
                    estimateRangeMeters(
                        rssiDbm = maxRssi.toDouble(),
                        txPowerAt1mDbm = config.txPowerAt1mDbm,
                        pathLossExponentN = config.pathLossExponentN,
                        minRangeMeters = config.minRangeMeters,
                        maxRangeMeters = config.maxRangeMeters
                    )
                ),
                sampleCount = group.size,
                vendor = vendorLookup?.invoke(bssid) ?: strongest.observation.vendor
            )
        }
        val merged = if (config.groupMultiBssidAps) mergeMultiBssidClusters(estimates, geoTransform, config) else estimates
        return merged.sortedWith(compareByDescending<EstimatedApLocation> { it.maxRssiDbm }.thenBy { it.bssid })
    }

    private fun mergeMultiBssidClusters(
        aps: List<EstimatedApLocation>,
        geoTransform: GeoAffineTransform?,
        config: ApLocatorConfig
    ): List<EstimatedApLocation> {
        if (aps.size < 2) return aps
        val used = BooleanArray(aps.size)
        val out = ArrayList<EstimatedApLocation>(aps.size)
        for (i in aps.indices) {
            if (used[i]) continue
            used[i] = true
            val cluster = mutableListOf(aps[i])
            for (j in i + 1 until aps.size) {
                if (used[j]) continue
                if (cluster.any { areSamePhysicalAp(it, aps[j]) }) {
                    used[j] = true
                    cluster += aps[j]
                }
            }
            if (cluster.size == 1) {
                out += cluster[0]
                continue
            }
            val primary = cluster.sortedWith(
                compareByDescending<EstimatedApLocation> { it.ssid.isNotBlank() }
                    .thenByDescending { it.maxRssiDbm }
                    .thenBy { it.bssid }
            ).first()
            val totalSamples = cluster.sumOf { it.sampleCount }.coerceAtLeast(1)
            val wx = RfSpectrumMath.round2(cluster.sumOf { it.localX * it.sampleCount } / totalSamples)
            val wy = RfSpectrumMath.round2(cluster.sumOf { it.localY * it.sampleCount } / totalSamples)
            val maxRssi = cluster.maxOf { it.maxRssiDbm }
            val meanRssi = RfSpectrumMath.round2(cluster.sumOf { it.meanRssiDbm * it.sampleCount } / totalSamples)
            val secondaries = cluster.asSequence().filter { it.bssid != primary.bssid }.map { it.bssid }.sorted().toList()
            out += primary.copy(
                localX = wx,
                localY = wy,
                geoPoint = geoTransform?.localToGeo(wx, wy),
                maxRssiDbm = maxRssi,
                meanRssiDbm = meanRssi,
                estimatedRangeMeters = RfSpectrumMath.round2(
                    estimateRangeMeters(
                        maxRssi.toDouble(), config.txPowerAt1mDbm, config.pathLossExponentN, config.minRangeMeters, config.maxRangeMeters
                    )
                ),
                sampleCount = totalSamples,
                vendor = primary.vendor ?: cluster.firstNotNullOfOrNull { it.vendor },
                groupedBssids = secondaries
            )
        }
        return out
    }

    internal fun areSamePhysicalAp(a: EstimatedApLocation, b: EstimatedApLocation): Boolean {
        if (a.band != b.band) return false
        val chA = WifiRadioCodec.channel(a.frequencyMhz)
        val chB = WifiRadioCodec.channel(b.frequencyMhz)
        if (chA == null || chB == null || chA != chB) return false
        if (hypot(a.localX - b.localX, a.localY - b.localY) >= 1.0) return false
        val bytesA = parseMacBytes(a.bssid) ?: return false
        val bytesB = parseMacBytes(b.bssid) ?: return false
        if ((bytesA[0] and 0xFC) != (bytesB[0] and 0xFC)) return false
        if (bytesA[1] != bytesB[1] || bytesA[2] != bytesB[2] || bytesA[3] != bytesB[3] || bytesA[4] != bytesB[4]) return false
        return (bytesA[5] and 0xF0) == (bytesB[5] and 0xF0)
    }

    private fun parseMacBytes(mac: String): IntArray? {
        val parts = mac.trim().split(':')
        if (parts.size != 6) return null
        val out = IntArray(6)
        for (i in 0 until 6) {
            out[i] = parts[i].toIntOrNull(16) ?: return null
        }
        return out
    }

    fun computeInterApSpacing(
        aps: List<EstimatedApLocation>,
        sameBandOnly: Boolean = true
    ): ApSpacingSummary {
        if (aps.size < 2) return ApSpacingSummary()
        val pairs = mutableListOf<ApSpacingPair>()
        var minD = Double.POSITIVE_INFINITY
        var maxD = Double.NEGATIVE_INFINITY
        var sumD = 0.0
        for (i in 0 until aps.size) {
            val a = aps[i]
            for (j in i + 1 until aps.size) {
                val b = aps[j]
                if (sameBandOnly && a.band != b.band) continue
                val d = RfSpectrumMath.round2(hypot(a.localX - b.localX, a.localY - b.localY))
                if (!d.isFinite()) continue
                if (d < minD) minD = d
                if (d > maxD) maxD = d
                sumD += d
                pairs += ApSpacingPair(a.bssid, b.bssid, a.ssid, b.ssid, a.band, d)
            }
        }
        if (pairs.isEmpty()) return ApSpacingSummary()
        pairs.sortBy { it.distanceMeters }
        return ApSpacingSummary(RfSpectrumMath.round2(minD), RfSpectrumMath.round2(sumD / pairs.size), RfSpectrumMath.round2(maxD), pairs)
    }

    fun projectDeadzones(deadzones: List<DeadzoneCluster>, geoTransform: GeoAffineTransform?): List<ProjectedDeadzone> =
        deadzones.map { ProjectedDeadzone(it, geoTransform?.localToGeo(it.centroidX, it.centroidY)) }

    fun locateAll(
        samples: List<PositionedWifiSample>,
        deadzones: List<DeadzoneCluster> = emptyList(),
        settings: MapperSettings,
        geoTransform: GeoAffineTransform? = null,
        vendorLookup: ((String) -> String?)? = null
    ): LocatorReport = locateAll(samples, deadzones, ApLocatorConfig.fromSettings(settings), geoTransform, vendorLookup)

    fun locateAll(
        samples: List<PositionedWifiSample>,
        deadzones: List<DeadzoneCluster> = emptyList(),
        config: ApLocatorConfig = ApLocatorConfig(),
        geoTransform: GeoAffineTransform? = null,
        vendorLookup: ((String) -> String?)? = null
    ): LocatorReport {
        val aps = estimateApPositions(samples, config, geoTransform, vendorLookup)
        return LocatorReport(aps, projectDeadzones(deadzones, geoTransform), computeInterApSpacing(aps))
    }

    suspend fun locateAllAsync(
        samples: List<PositionedWifiSample>,
        deadzones: List<DeadzoneCluster> = emptyList(),
        settings: MapperSettings,
        geoTransform: GeoAffineTransform? = null
    ): LocatorReport = locateAllAsync(samples, deadzones, ApLocatorConfig.fromSettings(settings), geoTransform)

    suspend fun locateAllAsync(
        samples: List<PositionedWifiSample>,
        deadzones: List<DeadzoneCluster> = emptyList(),
        config: ApLocatorConfig = ApLocatorConfig(),
        geoTransform: GeoAffineTransform? = null
    ): LocatorReport = withContext(computeDispatcher) { locateAll(samples, deadzones, config, geoTransform) }

    private companion object {
        val LN10_DIV_10 = ln(10.0) / 10.0
    }
}
