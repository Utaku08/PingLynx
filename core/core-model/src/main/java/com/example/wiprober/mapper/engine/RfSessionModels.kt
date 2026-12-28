package com.example.wiprober.mapper.engine

import com.example.wiprober.JsonModel
import com.example.wiprober.core.radio.WifiRadioCodec
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** RF band classification shared by mapper and radio engines. */
enum class RfBand { GHZ_2_4, GHZ_5, GHZ_6, UNKNOWN }

/** Supported cellular radio access technologies for passive cell snapshots. */
enum class CellTech { LTE_4G, NR_5G, GSM }

/** Non-fatal reasons why a passive radio read returned partial or empty data. */
enum class RadioFallbackReason {
    MISSING_LOCATION_PERMISSION,
    MISSING_WIFI_STATE_PERMISSION,
    WIFI_DISABLED,
    WIFI_UNAVAILABLE,
    TELEPHONY_UNAVAILABLE,
    SECURITY_EXCEPTION
}

/** Snapshot of permission and hardware availability for a single capture. */
@JsonModel
data class RadioPermissionStatus(
    val wifiGranted: Boolean,
    val cellularGranted: Boolean,
    val wifiEnabled: Boolean,
    val fallbackReasons: Set<RadioFallbackReason>
)

/** Immutable passive Wi-Fi AP observation. */
@JsonModel
data class WifiObservation(
    val bssid: String,
    val ssid: String,
    val rssiDbm: Int,
    val frequencyMhz: Int,
    val band: RfBand,
    val channelWidthMhz: Int?,
    val linkSpeedMbps: Int?,
    val isConnected: Boolean = false,
    val seenAtMicros: Long = 0L,
    val security: String = "",
    val wifiStandard: String = "",
    val ie80211rkv: String = "",
    val vendor: String? = null,
    val centerFreqMhz: Int = 0
)

/** Provenance of geographic coordinates attached to APs, deadzones, and photo pins. */
@JsonModel
enum class CoordinateSource { AFFINE_GPS, AUTO_GNSS_ORIGIN, LOCAL_METRIC }

/** Per-AP co-channel (CCI) and adjacent-channel (ACI) interference metrics. */
@JsonModel
data class ApInterferenceMetrics(
    val bssid: String,
    val channel: Int?,
    val band: RfBand,
    val coChannelCount: Int,
    val adjacentChannelCount: Int,
    val interferenceDbm: Double,
    val congestionScore: Int
)

/** Pure-JVM spectrum, interference, coordinate rounding, and GNSS origin projection helpers. */
object RfSpectrumMath {
    private const val EARTH_RADIUS_M = 6_378_137.0
    private const val NOISE_FLOOR_DBM = -95.0

    /** Rounds finite doubles to 2 decimals and eliminates `-0.0` / `2.22e-16` noise. */
    fun round2(value: Double): Double {
        if (!value.isFinite()) return 0.0
        val r = (value * 100.0).roundToInt() / 100.0
        return if (abs(r) < 1e-9) 0.0 else r
    }

    /** Rounds finite WGS84 coordinates to 6 decimals (~0.11 m resolution). */
    fun round6(value: Double): Double {
        if (!value.isFinite()) return 0.0
        val r = kotlin.math.round(value * 1_000_000.0) / 1_000_000.0
        return if (abs(r) < 1e-12) 0.0 else r
    }

    /** Nominal ETSI EIRP transmit power separated from Log-Distance `refRssi1mDbm` (-40 dBm). */
    fun nominalTxPowerEirpDbm(band: RfBand): Double = when (band) {
        RfBand.GHZ_2_4 -> 20.0
        RfBand.GHZ_5 -> 23.0
        RfBand.GHZ_6 -> 23.0
        RfBand.UNKNOWN -> 20.0
    }

    /** North-aligned local metric ENU projection from a single auto-captured GNSS origin. */
    fun projectFromOrigin(localX: Double, localY: Double, origin: GeoAnchor): GeoPoint {
        val dx = localX - origin.localX
        val dy = localY - origin.localY
        val cosLat = cos(Math.toRadians(origin.latitude)).coerceAtLeast(1e-6)
        val lat = origin.latitude + Math.toDegrees(dy / EARTH_RADIUS_M)
        val lon = origin.longitude + Math.toDegrees(dx / (EARTH_RADIUS_M * cosLat))
        return GeoPoint(round6(lat), round6(lon))
    }

    fun formatIeRkv(dot11r: Boolean, dot11k: Boolean, dot11v: Boolean): String {
        val parts = ArrayList<String>(3)
        if (dot11r) parts += "r"
        if (dot11k) parts += "k"
        if (dot11v) parts += "v"
        return if (parts.isEmpty()) "" else "802.11" + parts.joinToString("/")
    }

    /** Computes CCI/ACI counts, linear interference power (dBm), and 0..100 congestion per AP. */
    fun computeApInterference(observations: List<WifiObservation>): Map<String, ApInterferenceMetrics> {
        if (observations.isEmpty()) return emptyMap()
        val dedup = LinkedHashMap<String, WifiObservation>(observations.size)
        for (obs in observations) {
            val bssid = WifiRadioCodec.normalizeBssid(obs.bssid) ?: continue
            val prev = dedup[bssid]
            if (prev == null || obs.rssiDbm > prev.rssiDbm) dedup[bssid] = obs.copy(bssid = bssid)
        }
        val list = dedup.values.toList()
        val out = LinkedHashMap<String, ApInterferenceMetrics>(list.size)
        for (i in list.indices) {
            val a = list[i]
            val aCh = WifiRadioCodec.channel(a.frequencyMhz)
            val aWidth = if (a.band == RfBand.GHZ_2_4 && (a.channelWidthMhz ?: 20) <= 20) 22.0 else (a.channelWidthMhz ?: 20).coerceAtLeast(20).toDouble()
            val aCenter = if (a.centerFreqMhz > 0) a.centerFreqMhz.toDouble() else a.frequencyMhz.toDouble()
            val aHalf = aWidth * 0.5
            var coCount = 0
            var adjCount = 0
            var mwSum = 0.0
            var scoreAcc = 0.0
            for (j in list.indices) {
                if (i == j) continue
                val b = list[j]
                if (a.band != b.band || b.rssiDbm < -95) continue
                val bCh = WifiRadioCodec.channel(b.frequencyMhz)
                val bWidth = if (b.band == RfBand.GHZ_2_4 && (b.channelWidthMhz ?: 20) <= 20) 22.0 else (b.channelWidthMhz ?: 20).coerceAtLeast(20).toDouble()
                val bCenter = if (b.centerFreqMhz > 0) b.centerFreqMhz.toDouble() else b.frequencyMhz.toDouble()
                val bHalf = bWidth * 0.5
                val overlap = (min(aCenter + aHalf, bCenter + bHalf) - max(aCenter - aHalf, bCenter - bHalf)).coerceAtLeast(0.0)
                val strengthNorm = ((b.rssiDbm + 95.0) / 60.0).coerceIn(0.0, 1.0)
                if (overlap > 0.0) {
                    val frac = (overlap / aWidth).coerceIn(0.0, 1.0)
                    if (frac >= 0.99 || (aCh != null && aCh == bCh)) {
                        coCount++
                        mwSum += 10.0.pow(b.rssiDbm / 10.0) * frac
                        scoreAcc += strengthNorm * 22.0 * frac
                    } else {
                        adjCount++
                        val mult = if (a.band == RfBand.GHZ_2_4) 1.3 else 1.1
                        mwSum += 10.0.pow(b.rssiDbm / 10.0) * frac
                        scoreAcc += strengthNorm * 18.0 * frac * mult
                    }
                } else if (a.band != RfBand.GHZ_2_4 && b.rssiDbm > -72 && abs(aCenter - bCenter) <= (aHalf + bHalf + 2.0)) {
                    adjCount++
                    mwSum += 10.0.pow(b.rssiDbm / 10.0) * 0.12
                    scoreAcc += strengthNorm * 4.0
                }
            }
            val interfDbm = if (mwSum > 0.0) (10.0 * log10(mwSum)).coerceIn(NOISE_FLOOR_DBM, 0.0) else NOISE_FLOOR_DBM
            val congestion = scoreAcc.roundToInt().coerceIn(0, 100)
            out[a.bssid] = ApInterferenceMetrics(a.bssid, aCh, a.band, coCount, adjCount, round2(interfDbm), congestion)
        }
        return out
    }
}

/** Immutable passive cellular observation (LTE / 5G NR / GSM). */
@JsonModel
data class CellObservation(
    val tech: CellTech,
    val rsrpDbm: Int?,
    val rsrqDbm: Int?,
    val rssnrDb: Int?,
    val rssiDbm: Int?,
    val cellId: Long?,
    val pci: Int?,
    val operator: String,
    val isRegistered: Boolean = false,
    val timestampMs: Long = 0L
) {
    /** Best single-scalar signal strength available for sorting and mapping. */
    val primarySignalDbm: Int? get() = rsrpDbm ?: rssiDbm
}

/** Timestamp-synchronized passive RF snapshot combining Wi-Fi and cellular radios. */
@JsonModel
data class RfSample(
    val timestampMs: Long,
    val elapsedRealtimeMs: Long,
    val wifi: List<WifiObservation>,
    val cells: List<CellObservation>,
    val permissionStatus: RadioPermissionStatus,
    val isFreshScan: Boolean = true,
    val isOsScanThrottled: Boolean = false
)

/** Local floor-plan or PDR coordinate in arbitrary consistent linear units (typically meters). */
@JsonModel
data class LocalPoint(val x: Double, val y: Double)

/** Geographic WGS84 latitude/longitude coordinate in decimal degrees. */
@JsonModel
data class GeoPoint(val latitude: Double, val longitude: Double)

/** Pairing of a local indoor coordinate with an outdoor GPS anchor fix. */
@JsonModel
data class GeoAnchor(
    val localX: Double,
    val localY: Double,
    val latitude: Double,
    val longitude: Double
) {
    init {
        require(localX.isFinite() && localY.isFinite()) { "GeoAnchor local coordinates must be finite" }
        require(latitude.isFinite() && latitude in -89.9..89.9) { "GeoAnchor latitude must be in -89.9..89.9" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "GeoAnchor longitude must be in -180.0..180.0" }
    }
}

/** Severity classification for detected weak-signal clusters. */
enum class DeadzoneSeverity { MODERATE, SEVERE, CRITICAL }

/** Contiguous 8-connected (optionally radius-merged) region of cells below the deadzone threshold. */
@JsonModel
data class DeadzoneCluster(
    val centroidX: Double,
    val centroidY: Double,
    val cellCount: Int,
    val areaSqUnits: Double,
    val minRssiDbm: Double,
    val meanRssiDbm: Double,
    val severity: DeadzoneSeverity
)

/** Estimated BSSID location in local and optional WGS84 GPS coordinates. */
@JsonModel
data class EstimatedApLocation(
    val bssid: String,
    val ssid: String,
    val band: RfBand,
    val frequencyMhz: Int,
    val localX: Double,
    val localY: Double,
    val geoPoint: GeoPoint?,
    val maxRssiDbm: Int,
    val meanRssiDbm: Double,
    val estimatedRangeMeters: Double,
    val sampleCount: Int,
    val vendor: String? = null,
    val groupedBssids: List<String> = emptyList()
)

@JsonModel
data class ProjectedDeadzone(val cluster: DeadzoneCluster, val geoCentroid: GeoPoint?)

/** Single timestamped & positioned RF sample written as one NDJSON line. */
@JsonModel
data class SessionSampleRecord(
    val seq: Long,
    val localX: Double,
    val localY: Double,
    val headingRad: Double,
    val sample: RfSample
)

/** Compact session metadata and derived results stored atomically in `summary.json`. */
@JsonModel
data class SessionSummary(
    val sessionId: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val sampleCount: Long = 0L,
    val totalSteps: Int = 0,
    val totalDistanceMeters: Double = 0.0,
    val anchors: List<GeoAnchor> = emptyList(),
    val estimatedAps: List<EstimatedApLocation> = emptyList(),
    val deadzones: List<ProjectedDeadzone> = emptyList()
)

/** Lock-free in-memory snapshot exposed to UI/SLAM while NDJSON drains asynchronously. */
data class SessionReadSnapshot(
    val sessionId: String,
    val sampleCount: Long = 0L,
    val recentSamples: List<SessionSampleRecord> = emptyList(),
    val summary: SessionSummary? = null,
    val droppedCount: Long = 0L,
    val lastUpdatedMs: Long = 0L,
    val writeErrorCount: Long = 0L
)
