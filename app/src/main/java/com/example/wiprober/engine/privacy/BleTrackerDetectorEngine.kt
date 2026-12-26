package com.example.wiprober.engine.privacy

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.BleSightingHistory
import com.example.wiprober.data.db.bleSightingHistoryDao
import com.example.wiprober.mapper.engine.BleScanMode
import com.example.wiprober.mapper.engine.radio.BleRadioMath
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Recognized consumer Bluetooth tracker protocols & standards. */
enum class TrackerBrand(val displayName: String) {
    APPLE_AIRTAG("Apple AirTag"),
    APPLE_FIND_MY_ACCESSORY("Apple Find My Accessory"),
    SAMSUNG_SMARTTAG("Samsung SmartTag"),
    TILE("Tile Tracker"),
    GOOGLE_FIND_MY("Google Find My Device"),
    DULT_TRACKER("DULT Unwanted Tracker"),
    UNKNOWN_BLE_TRACKER("Unknown BLE Tracker")
}

/** Intuitive hot/cold proximity band derived from a `0..100` score. */
enum class ProximityZone(val label: String) {
    BURNING_HOT("Burning Hot"),
    HOT("Hot"),
    WARM("Warm"),
    COOL("Cool"),
    COLD("Cold")
}

/** Relative movement direction computed from smoothed RSSI deltas. */
enum class ProximityTrend { APPROACHING, STEADY, RECEDING }

/** Multi-location stalking persistence risk classification. */
enum class StalkingRiskLevel { NONE, LOW, ELEVATED, HIGH }

/** Compact offline Bluetooth SIG 16-bit Company Identifier directory (zero network). */
object BluetoothSigDirectory {
    private val VENDORS: Map<Int, String> = mapOf(
        0x0002 to "Intel", 0x0006 to "Microsoft", 0x000A to "Qualcomm", 0x000F to "Broadcom",
        0x001D to "Qualcomm", 0x002E to "Fujitsu", 0x0040 to "Cisco", 0x0046 to "MediaTek",
        0x004C to "Apple", 0x0057 to "Harman", 0x0059 to "Nordic Semiconductor", 0x005D to "Realtek",
        0x0065 to "HP", 0x0075 to "Samsung", 0x0078 to "Nike", 0x0087 to "Garmin",
        0x008A to "Jawbone", 0x009E to "Bose", 0x00A7 to "UTC", 0x00C4 to "LG Electronics",
        0x00D2 to "Dialog", 0x00E0 to "Google", 0x00E8 to "Sonos", 0x0104 to "Canon",
        0x010F to "HiSilicon", 0x0118 to "Radius", 0x012D to "Sony", 0x0131 to "Cypress",
        0x013A to "NXP", 0x0157 to "Huami/Zebra", 0x015D to "Estimote", 0x0171 to "Amazon",
        0x019D to "Motorola", 0x01AB to "Meta", 0x0265 to "Aruba", 0x02D5 to "HP Inc",
        0x02E5 to "Espressif", 0x0301 to "Bosch", 0x038F to "Xiaomi", 0x0397 to "Tile/Life360",
        0x0499 to "Ruuvi", 0x05A7 to "Sonos", 0x067C to "Tile", 0x072F to "OnePlus",
        0x0767 to "Ubiquiti", 0x079A to "Oppo", 0x08C3 to "Chipolo", 0x0916 to "Pebblebee",
        0x0969 to "Eufy/Anker", 0x0A12 to "Ring"
    )

    fun lookup(companyId: Int): String? = VENDORS[companyId] ?: BleRadioMath.companyIdVendor(companyId)
}

/** Pure JVM representation of a decoded BLE advertisement frame. */
data class BleAdvFrame(
    val macAddress: String,
    val rssiDbm: Int,
    val txPowerDbm: Int? = null,
    val deviceName: String? = null,
    val manufacturerData: Map<Int, ByteArray> = emptyMap(),
    val serviceUuids16: Set<Int> = emptySet(),
    val serviceData16: Map<Int, ByteArray> = emptyMap(),
    val timestampMs: Long = System.currentTimeMillis()
) {
    companion object {
        fun fromAndroidScanResult(result: ScanResult): BleAdvFrame {
            val record = result.scanRecord
            val mfg = LinkedHashMap<Int, ByteArray>()
            record?.manufacturerSpecificData?.let { sparse ->
                for (i in 0 until sparse.size()) {
                    mfg[sparse.keyAt(i)] = sparse.valueAt(i) ?: ByteArray(0)
                }
            }
            val uuids16 = LinkedHashSet<Int>()
            record?.serviceUuids?.forEach { parcel ->
                extractUuid16(parcel.uuid.toString())?.let { uuids16.add(it) }
            }
            val svcData = LinkedHashMap<Int, ByteArray>()
            record?.serviceData?.forEach { (parcel, bytes) ->
                extractUuid16(parcel.uuid.toString())?.let { uuid16 ->
                    svcData[uuid16] = bytes ?: ByteArray(0)
                    uuids16.add(uuid16)
                }
            }
            val tx = record?.txPowerLevel?.takeIf { it != ScanResult.TX_POWER_NOT_PRESENT && it != Int.MIN_VALUE }
            return BleAdvFrame(
                macAddress = result.device?.address?.uppercase().orEmpty(),
                rssiDbm = result.rssi,
                txPowerDbm = tx,
                deviceName = record?.deviceName?.takeIf { it.isNotBlank() },
                manufacturerData = mfg,
                serviceUuids16 = uuids16,
                serviceData16 = svcData,
                timestampMs = System.currentTimeMillis()
            )
        }

        private fun extractUuid16(uuidStr: String): Int? {
            if (uuidStr.length < 8) return null
            val lower = uuidStr.lowercase()
            if (!lower.endsWith("-0000-1000-8000-00805f9b34fb")) return null
            return lower.substring(0, 8).toLongOrNull(16)?.toInt()?.and(0xFFFF)
        }
    }
}

/** Parsed BLE tracker finding enriched with proximity & stalking persistence status. */
data class DetectedBleTracker(
    val trackerKey: String,
    val brand: TrackerBrand,
    val vendorName: String,
    val macAddress: String,
    val rssiDbm: Int,
    val smoothedRssiDbm: Double,
    val proximityScore: Int,
    val proximityZone: ProximityZone,
    val trend: ProximityTrend,
    val estimatedDistanceMeters: Double,
    val isSeparatedFromOwner: Boolean,
    val payloadHint: String,
    val lastSeenMs: Long,
    val seenCount: Int
)

/** Persistence verdict emitted by [BleStalkingDetector]. */
data class StalkingAssessment(
    val trackerKey: String,
    val brand: String,
    val riskLevel: StalkingRiskLevel,
    val distinctLocations: Int,
    val spanDurationMs: Long,
    val maxDisplacementMeters: Double,
    val sightingCount: Int,
    val reason: String
)

/** Pure JVM parser for Apple Find My/AirTag, Samsung SmartTag, Tile, Google FMDN, and DULT payloads. */
object BleTrackerPayloadParser {
    private const val COMPANY_APPLE = 0x004C
    private const val COMPANY_SAMSUNG = 0x0075
    private const val COMPANY_TILE = 0x067C

    private const val UUID_APPLE_FIND_MY = 0xFD44
    private const val UUID_SAMSUNG_SMARTTAG_A = 0xFD5A
    private const val UUID_SAMSUNG_SMARTTAG_B = 0xFD59
    private const val UUID_TILE_A = 0xFEED
    private const val UUID_TILE_B = 0xFEEC
    private const val UUID_GOOGLE_FMDN = 0xFE2C
    private const val UUID_GOOGLE_EDDYSTONE = 0xFEAA
    private const val UUID_DULT = 0xFCB2

    data class ParseMatch(
        val brand: TrackerBrand,
        val vendorName: String,
        val isSeparated: Boolean,
        val hint: String,
        val keySeed: String
    )

    fun parse(frame: BleAdvFrame): ParseMatch? {
        val mfg = frame.manufacturerData
        val uuids = frame.serviceUuids16
        val svc = frame.serviceData16

        // 1. Apple AirTag / Find My Continuity (0x004C, type 0x12)
        mfg[COMPANY_APPLE]?.let { payload ->
            if (payload.size >= 2 && (payload[0].toInt() and 0xFF) == 0x12) {
                val len = payload[1].toInt() and 0xFF
                if (len == 0x19 && payload.size >= 3) {
                    val status = payload[2].toInt() and 0xFF
                    val isAirTag = (status and 0x30) == 0x10
                    val brand = if (isAirTag) TrackerBrand.APPLE_AIRTAG else TrackerBrand.APPLE_FIND_MY_ACCESSORY
                    val seed = if (payload.size >= 9) bytesToHex(payload, 3, 6) else frame.macAddress
                    return ParseMatch(brand, "Apple", true, "FindMy 0x12/0x19 separated", "apple:$seed")
                }
                if (len == 0x02) {
                    return ParseMatch(
                        TrackerBrand.APPLE_FIND_MY_ACCESSORY, "Apple", false,
                        "FindMy 0x12/0x02 nearby", "apple:${frame.macAddress}"
                    )
                }
            }
        }
        if (UUID_APPLE_FIND_MY in uuids) {
            return ParseMatch(TrackerBrand.APPLE_FIND_MY_ACCESSORY, "Apple", true, "UUID 0xFD44", "apple:${frame.macAddress}")
        }

        // 2. Samsung SmartTag (0xFD5A / 0xFD59)
        if (UUID_SAMSUNG_SMARTTAG_A in uuids || UUID_SAMSUNG_SMARTTAG_B in uuids) {
            val data = svc[UUID_SAMSUNG_SMARTTAG_A] ?: svc[UUID_SAMSUNG_SMARTTAG_B]
            val separated = data != null && data.isNotEmpty() && ((data[0].toInt() and 0xE0) != 0)
            val seed = if (data != null && data.size >= 5) bytesToHex(data, 1, 4) else frame.macAddress
            return ParseMatch(TrackerBrand.SAMSUNG_SMARTTAG, "Samsung", separated, "SmartTag 0xFD5A/59", "samsung:$seed")
        }
        mfg[COMPANY_SAMSUNG]?.let { payload ->
            if (payload.size >= 2 && (payload[0].toInt() and 0xFF) == 0x42 && (payload[1].toInt() and 0xFF) == 0x0C) {
                return ParseMatch(TrackerBrand.SAMSUNG_SMARTTAG, "Samsung", false, "Samsung 0x420C", "samsung:${frame.macAddress}")
            }
        }

        // 3. Tile (0xFEED / 0xFEEC / 0x067C)
        if (UUID_TILE_A in uuids || UUID_TILE_B in uuids || COMPANY_TILE in mfg) {
            val data = svc[UUID_TILE_A] ?: svc[UUID_TILE_B] ?: mfg[COMPANY_TILE]
            val seed = if (data != null && data.size >= 4) bytesToHex(data, 0, 4) else frame.macAddress
            return ParseMatch(TrackerBrand.TILE, "Tile", false, "Tile UUID/SIG", "tile:$seed")
        }

        // 4. Google Find My Device Network (FMDN: 0xFE2C / 0xFEAA frame 0x40/0x41)
        svc[UUID_GOOGLE_FMDN]?.let { data ->
            val frameType = if (data.isNotEmpty()) data[0].toInt() and 0xFF else -1
            if (frameType == 0x40 || frameType == 0x41) {
                val seed = if (data.size >= 5) bytesToHex(data, 1, 4) else frame.macAddress
                return ParseMatch(TrackerBrand.GOOGLE_FIND_MY, "Google", frameType == 0x41, "FMDN 0xFE2C/0x${frameType.toString(16)}", "gfmd:$seed")
            }
        }
        if (UUID_GOOGLE_FMDN in uuids) {
            return ParseMatch(TrackerBrand.GOOGLE_FIND_MY, "Google", false, "UUID 0xFE2C", "gfmd:${frame.macAddress}")
        }
        svc[UUID_GOOGLE_EDDYSTONE]?.let { data ->
            val frameType = if (data.isNotEmpty()) data[0].toInt() and 0xFF else -1
            if (frameType == 0x40 || frameType == 0x41) {
                return ParseMatch(TrackerBrand.GOOGLE_FIND_MY, "Google", frameType == 0x41, "FMDN 0xFEAA/0x${frameType.toString(16)}", "gfmd:${frame.macAddress}")
            }
        }

        // 5. DULT Unwanted Tracking standard (0xFCB2)
        if (UUID_DULT in uuids) {
            val vendor = mfg.keys.firstNotNullOfOrNull { BluetoothSigDirectory.lookup(it) } ?: "Unknown"
            return ParseMatch(TrackerBrand.DULT_TRACKER, vendor, true, "DULT 0xFCB2", "dult:${frame.macAddress}")
        }

        // 6. Fallback for known tracker company names
        val nameLower = frame.deviceName?.lowercase().orEmpty()
        if ("airtag" in nameLower || "smarttag" in nameLower || "tile" in nameLower || "chipolo" in nameLower || "pebblebee" in nameLower) {
            val vendor = mfg.keys.firstNotNullOfOrNull { BluetoothSigDirectory.lookup(it) } ?: "Tracker"
            return ParseMatch(TrackerBrand.UNKNOWN_BLE_TRACKER, vendor, false, "Name hint", "name:${frame.macAddress}")
        }
        return null
    }

    /** Privacy-safe stable SHA-256 truncated identifier (16 hex chars). */
    fun privacySafeKey(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        return bytesToHex(digest, 0, 8)
    }

    private fun bytesToHex(bytes: ByteArray, offset: Int, len: Int): String {
        val hex = "0123456789abcdef"
        val count = minOf(len, (bytes.size - offset).coerceAtLeast(0))
        val out = CharArray(count * 2)
        for (i in 0 until count) {
            val b = bytes[offset + i].toInt() and 0xFF
            out[i * 2] = hex[b ushr 4]
            out[i * 2 + 1] = hex[b and 0x0F]
        }
        return String(out)
    }
}

/** Pure hot/cold proximity score (`0..100%`) and smoothed trend tracker. */
object BleProximityScorer {
    fun computeScore(rssiDbm: Int, txPowerDbm: Int? = null): Int {
        val compensation = if (txPowerDbm != null && txPowerDbm in -100..-30) (-59 - txPowerDbm) else 0
        val effective = (rssiDbm + compensation).coerceIn(-105, -30)
        return (((effective + 100) / 65f) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun zoneFor(score: Int): ProximityZone = when {
        score >= 85 -> ProximityZone.BURNING_HOT
        score >= 65 -> ProximityZone.HOT
        score >= 42 -> ProximityZone.WARM
        score >= 22 -> ProximityZone.COOL
        else -> ProximityZone.COLD
    }
}

/** Stateful EMA smoother computing hot/cold score and approaching/receding trend per tracker. */
class ProximitySessionTracker(private val alpha: Double = 0.35) {
    private val smoothedMap = HashMap<String, Double>()

    fun update(key: String, rssiDbm: Int, txPowerDbm: Int? = null): Triple<Double, Int, ProximityTrend> {
        val prev = smoothedMap[key]
        val next = if (prev == null) rssiDbm.toDouble() else prev * (1.0 - alpha) + rssiDbm * alpha
        smoothedMap[key] = next
        val trend = when {
            prev == null -> ProximityTrend.STEADY
            next - prev >= 2.0 -> ProximityTrend.APPROACHING
            prev - next >= 2.0 -> ProximityTrend.RECEDING
            else -> ProximityTrend.STEADY
        }
        return Triple(next, BleProximityScorer.computeScore(next.roundToInt(), txPowerDbm), trend)
    }

    fun remove(key: String) { smoothedMap.remove(key) }
    fun clear() { smoothedMap.clear() }
}

/** Pure JVM multi-location stalking persistence detector using coarse location buckets. */
object BleStalkingDetector {
    fun quantizeLocationBucket(latDeg: Double, lonDeg: Double, gridMeters: Double = 150.0): String {
        val safeGrid = gridMeters.coerceIn(50.0, 2_000.0)
        val degLat = safeGrid / 111_320.0
        val cosLat = cos(latDeg * PI / 180.0).coerceAtLeast(0.1)
        val degLon = safeGrid / (111_320.0 * cosLat)
        val qLat = (latDeg / degLat).roundToInt() * degLat
        val qLon = (lonDeg / degLon).roundToInt() * degLon
        return "%.5f,%.5f".format(java.util.Locale.US, qLat, qLon)
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val a = sin(dLat / 2).pow(2) + cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) * sin(dLon / 2).pow(2)
        return 2.0 * r * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }

    fun assessPersistence(
        trackerKey: String,
        brand: String,
        sightings: List<BleSightingHistory>,
        minLocations: Int = 2,
        minDurationMs: Long = 15L * 60_000L,
        minDisplacementMeters: Double = 250.0,
        minSightings: Int = 3
    ): StalkingAssessment {
        if (sightings.isEmpty()) {
            return StalkingAssessment(trackerKey, brand, StalkingRiskLevel.NONE, 0, 0L, 0.0, 0, "No sightings")
        }
        val minTs = sightings.minOf { it.timestampMs }
        val maxTs = sightings.maxOf { it.timestampMs }
        val spanMs = (maxTs - minTs).coerceAtLeast(0L)
        val buckets = sightings.map { it.locationBucket }.filter { it.isNotBlank() }.distinct()
        val coords = buckets.mapNotNull(::parseBucket)
        var maxDist = 0.0
        for (i in coords.indices) {
            for (j in i + 1 until coords.size) {
                val d = haversineMeters(coords[i].first, coords[i].second, coords[j].first, coords[j].second)
                if (d > maxDist) maxDist = d
            }
        }
        val count = sightings.size
        val risk = when {
            buckets.size >= minLocations && spanMs >= minDurationMs && maxDist >= minDisplacementMeters && count >= minSightings ->
                StalkingRiskLevel.HIGH
            buckets.size >= minLocations && (spanMs >= minDurationMs / 2 || maxDist >= minDisplacementMeters / 2) ->
                StalkingRiskLevel.ELEVATED
            spanMs >= minDurationMs && count >= minSightings ->
                StalkingRiskLevel.LOW
            else -> StalkingRiskLevel.NONE
        }
        val reason = when (risk) {
            StalkingRiskLevel.HIGH -> "Seen in ${buckets.size} locations (${maxDist.roundToInt()}m) over ${spanMs / 60_000L}m"
            StalkingRiskLevel.ELEVATED -> "Repeated across ${buckets.size} buckets (${maxDist.roundToInt()}m)"
            StalkingRiskLevel.LOW -> "Persistent nearby for ${spanMs / 60_000L}m"
            StalkingRiskLevel.NONE -> "Insufficient persistence evidence"
        }
        return StalkingAssessment(trackerKey, brand, risk, buckets.size, spanMs, maxDist, count, reason)
    }

    private fun parseBucket(bucket: String): Pair<Double, Double>? {
        val parts = bucket.split(',')
        if (parts.size != 2) return null
        val lat = parts[0].trim().toDoubleOrNull() ?: return null
        val lon = parts[1].trim().toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }
}

/** 100% local Android BLE tracker scanner emitting hot/cold proximity updates and optional DB sightings. */
class BleTrackerDetectorEngine(context: Context) {
    private val appContext = context.applicationContext
    private val btManager: BluetoothManager? = appContext.getSystemService(BluetoothManager::class.java)

    @SuppressLint("MissingPermission")
    fun observeTrackers(scanMode: BleScanMode = BleScanMode.LOW_LATENCY): Flow<List<DetectedBleTracker>> = callbackFlow {
        if (!hasScanPermission()) { trySend(emptyList()); awaitClose { }; return@callbackFlow }
        val adapter: BluetoothAdapter = btManager?.adapter ?: run { trySend(emptyList()); awaitClose { }; return@callbackFlow }
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) { trySend(emptyList()); awaitClose { }; return@callbackFlow }
        val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: run { trySend(emptyList()); awaitClose { }; return@callbackFlow }

        val trackers = LinkedHashMap<String, DetectedBleTracker>(64)
        val smoother = ProximitySessionTracker()
        var lastEmitMs = 0L

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val frame = BleAdvFrame.fromAndroidScanResult(result)
                val match = BleTrackerPayloadParser.parse(frame) ?: return
                val key = BleTrackerPayloadParser.privacySafeKey(match.keySeed)
                val (smoothed, score, trend) = smoother.update(key, frame.rssiDbm, frame.txPowerDbm)
                val prev = trackers[key]
                val nowMs = System.currentTimeMillis()
                val entry = DetectedBleTracker(
                    trackerKey = key, brand = match.brand, vendorName = match.vendorName,
                    macAddress = frame.macAddress, rssiDbm = frame.rssiDbm, smoothedRssiDbm = smoothed,
                    proximityScore = score, proximityZone = BleProximityScorer.zoneFor(score),
                    trend = trend,
                    estimatedDistanceMeters = BleRadioMath.estimateDistanceMeters(frame.rssiDbm, frame.txPowerDbm, 2.5),
                    isSeparatedFromOwner = match.isSeparated, payloadHint = match.hint,
                    lastSeenMs = nowMs, seenCount = (prev?.seenCount ?: 0) + 1
                )
                if (prev == null && trackers.size >= MAX_TRACKED) {
                    val oldest = trackers.minByOrNull { it.value.lastSeenMs }?.key
                    if (oldest != null) { trackers.remove(oldest); smoother.remove(oldest) }
                }
                trackers[key] = entry
                val elapsed = SystemClock.elapsedRealtime()
                if (prev == null || elapsed - lastEmitMs >= EMIT_THROTTLE_MS) {
                    lastEmitMs = elapsed
                    val cutoff = nowMs - STALE_MS
                    trackers.entries.removeAll { it.value.lastSeenMs < cutoff }
                    trySend(trackers.values.sortedByDescending { it.proximityScore })
                }
            }
        }

        var started = false
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(BleRadioMath.toAndroidScanMode(scanMode))
                .setReportDelay(0L)
                .build()
            scanner.startScan(emptyList(), settings, callback)
            started = true
        } catch (_: SecurityException) {
            trySend(emptyList())
        } catch (_: IllegalStateException) {
            trySend(emptyList())
        }
        awaitClose {
            if (started) runCatching { scanner.stopScan(callback) }
            smoother.clear()
        }
    }

    suspend fun recordSighting(tracker: DetectedBleTracker, locationBucket: String) {
        val db = AppDatabase.getInstance(appContext)
        db.bleSightingHistoryDao().insert(
            BleSightingHistory(
                trackerKey = tracker.trackerKey,
                trackerBrand = tracker.brand.name,
                macAddress = tracker.macAddress,
                rssiDbm = tracker.rssiDbm,
                proximityScore = tracker.proximityScore,
                locationBucket = locationBucket,
                timestampMs = tracker.lastSeenMs
            )
        )
    }

    private fun hasScanPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN
        else Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val MAX_TRACKED = 128
        private const val STALE_MS = 45_000L
        private const val EMIT_THROTTLE_MS = 400L
    }
}
