package com.example.wiprober.engine.privacy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.BleSightingHistory
import com.example.wiprober.data.db.bleSightingHistoryDao
import com.example.wiprober.engine.bus.BusBleSnapshot
import com.example.wiprober.mapper.engine.BleScanMode
import java.util.Locale
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * 100% local Android BLE tracker scanner gated by [RuntimeAccessGuard], emitting bounded
 * hot/cold proximity updates and persisting multi-location sightings solely through `:core:core-storage`.
 */
class BleTrackerDetectorEngine(
    context: Context,
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context)
) {
    private val appContext = context.applicationContext
    private val btManager: BluetoothManager? = appContext.getSystemService(BluetoothManager::class.java)

    /** Returns a typed [EngineState.Degraded] if BLE hardware, permissions, or Bluetooth toggle block scanning. */
    fun checkAccess(): EngineState.Degraded? = accessGuard.check(AccessCapability.BLE_SCAN).toDegradedOrNull()

    @SuppressLint("MissingPermission")
    fun observeTrackers(scanMode: BleScanMode = BleScanMode.LOW_LATENCY): Flow<List<DetectedBleTracker>> = callbackFlow {
        if (accessGuard.check(AccessCapability.BLE_SCAN) is AccessCheckResult.Denied) {
            trySend(emptyList())
            awaitClose { }
            return@callbackFlow
        }
        val adapter: BluetoothAdapter = btManager?.adapter ?: run {
            trySend(emptyList())
            awaitClose { }
            return@callbackFlow
        }
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) {
            trySend(emptyList())
            awaitClose { }
            return@callbackFlow
        }
        val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: run {
            trySend(emptyList())
            awaitClose { }
            return@callbackFlow
        }

        val trackers = LinkedHashMap<String, DetectedBleTracker>(64)
        val smoother = ProximitySessionTracker()
        var lastEmitMs = 0L

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val frame = fromAndroidScanResult(result)
                val match = BleTrackerPayloadParser.parse(frame) ?: return
                val key = BleTrackerPayloadParser.privacySafeKey(match.keySeed)
                val (smoothed, score, trend) = smoother.update(key, frame.rssiDbm, frame.txPowerDbm)
                val prev = trackers[key]
                val nowMs = System.currentTimeMillis()
                val entry = DetectedBleTracker(
                    trackerKey = key,
                    brand = match.brand,
                    vendorName = match.vendorName,
                    macAddress = frame.macAddress,
                    rssiDbm = frame.rssiDbm,
                    smoothedRssiDbm = smoothed,
                    proximityScore = score,
                    proximityZone = BleProximityScorer.zoneFor(score),
                    trend = trend,
                    estimatedDistanceMeters = BleTrackerMath.estimateDistanceMeters(frame.rssiDbm, frame.txPowerDbm, 2.5),
                    isSeparatedFromOwner = match.isSeparated,
                    payloadHint = match.hint,
                    lastSeenMs = nowMs,
                    seenCount = (prev?.seenCount ?: 0) + 1
                )
                if (prev == null && trackers.size >= MAX_TRACKED) {
                    val oldest = trackers.minByOrNull { it.value.lastSeenMs }?.key
                    if (oldest != null) {
                        trackers.remove(oldest)
                        smoother.remove(oldest)
                    }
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
                .setScanMode(toAndroidScanMode(scanMode))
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

    /** Correlates passive M1 `EngineBus.bleSnapshot` beacons by name hints without raw ScanResult access. */
    fun ingestBusBleSnapshot(snapshot: BusBleSnapshot): List<DetectedBleTracker> {
        if (snapshot.beacons.isEmpty()) return emptyList()
        val found = ArrayList<DetectedBleTracker>()
        for (b in snapshot.beacons) {
            val frame = BleAdvFrame(
                macAddress = b.address.uppercase(Locale.ROOT),
                rssiDbm = b.rssiDbm,
                deviceName = b.name.takeIf { it.isNotBlank() },
                timestampMs = if (b.timestampMs > 0L) b.timestampMs else snapshot.timestampMs
            )
            val match = BleTrackerPayloadParser.parse(frame) ?: continue
            val key = BleTrackerPayloadParser.privacySafeKey(match.keySeed)
            val score = BleProximityScorer.computeScore(frame.rssiDbm)
            found += DetectedBleTracker(
                trackerKey = key,
                brand = match.brand,
                vendorName = match.vendorName,
                macAddress = frame.macAddress,
                rssiDbm = frame.rssiDbm,
                smoothedRssiDbm = frame.rssiDbm.toDouble(),
                proximityScore = score,
                proximityZone = BleProximityScorer.zoneFor(score),
                trend = ProximityTrend.STEADY,
                estimatedDistanceMeters = BleTrackerMath.estimateDistanceMeters(frame.rssiDbm, null),
                isSeparatedFromOwner = match.isSeparated,
                payloadHint = match.hint,
                lastSeenMs = frame.timestampMs,
                seenCount = 1
            )
            if (found.size >= MAX_TRACKED) break
        }
        return found.sortedByDescending { it.proximityScore }
    }

    suspend fun recordSighting(tracker: DetectedBleTracker, locationBucket: String) {
        val dao = AppDatabase.getInstance(appContext).bleSightingHistoryDao()
        dao.insert(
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

    suspend fun assessPersistedTracker(
        trackerKey: String,
        brand: String,
        sinceMs: Long = 0L
    ): StalkingAssessment {
        val dao = AppDatabase.getInstance(appContext).bleSightingHistoryDao()
        val sightings = dao.getByTracker(trackerKey, sinceMs = sinceMs, limit = MAX_SIGHTINGS_PER_TRACKER)
        return BleStalkingDetector.assessPersistence(trackerKey, brand, sightings)
    }

    private fun toAndroidScanMode(mode: BleScanMode): Int = when (mode) {
        BleScanMode.LOW_POWER -> ScanSettings.SCAN_MODE_LOW_POWER
        BleScanMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
        BleScanMode.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
    }

    companion object {
        const val MAX_TRACKED = 128
        const val MAX_SIGHTINGS_PER_TRACKER = 256
        private const val STALE_MS = 45_000L
        private const val EMIT_THROTTLE_MS = 400L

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
                macAddress = result.device?.address?.uppercase(Locale.ROOT).orEmpty(),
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
            val lower = uuidStr.lowercase(Locale.ROOT)
            if (!lower.endsWith("-0000-1000-8000-00805f9b34fb")) return null
            return lower.substring(0, 8).toLongOrNull(16)?.toInt()?.and(0xFFFF)
        }
    }
}
