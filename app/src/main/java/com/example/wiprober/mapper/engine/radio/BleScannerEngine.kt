package com.example.wiprober.mapper.engine.radio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.flowWithLifecycle
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.mapper.engine.BleScanMode
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlin.math.pow

/** Runtime availability state for BLE beacon scanning. */
enum class BleAvailability {
    SCANNING, DISABLED_BY_SETTINGS, BLUETOOTH_OFF, PERMISSION_DENIED,
    UNSUPPORTED, SCANNER_UNAVAILABLE, SCAN_FAILED
}

/** Normalized BLE advertisement record enriched with vendor and log-distance estimate. */
data class BleDeviceRecord(
    val macAddress: String, val name: String?, val vendor: String?,
    val rssiDbm: Int, val txPowerDbm: Int?, val estimatedDistanceMeters: Double,
    val isRandomizedMac: Boolean, val lastSeenMs: Long, val seenCount: Int
)

/** Immutable BLE scan snapshot ordered strongest-RSSI first. */
data class BleScanSnapshot(
    val timestampMs: Long, val availability: BleAvailability, val scanMode: BleScanMode,
    val minRssiDbm: Int, val devices: List<BleDeviceRecord>, val scanErrorCode: Int? = null
)

/** Pure JVM BLE path-loss math and Bluetooth SIG company-ID vendor fallback. */
object BleRadioMath {
    private const val DEFAULT_REF_TX_1M_DBM = -59.0
    private const val TX_TO_1M_OFFSET_DBM = 41.0

    /**
     * Log-distance path-loss estimate: `d = 10 ^ ((txAt1m - rssi) / (10 * n))`.
     * When [txPowerDbm] is a positive/small advertising power (`> -20 dBm`), converts it to a
     * 1m reference by subtracting 41 dB; otherwise treats it directly as a 1m reference.
     */
    fun estimateDistanceMeters(rssiDbm: Int, txPowerDbm: Int?, pathLossExponentN: Double): Double {
        val n = if (pathLossExponentN.isFinite()) pathLossExponentN.coerceIn(1.5, 6.0) else 2.8
        val refAt1m = when {
            txPowerDbm == null || txPowerDbm == ScanResult.TX_POWER_NOT_PRESENT -> DEFAULT_REF_TX_1M_DBM
            txPowerDbm > -20 -> txPowerDbm - TX_TO_1M_OFFSET_DBM
            else -> txPowerDbm.toDouble()
        }
        val exponent = (refAt1m - rssiDbm) / (10.0 * n)
        return 10.0.pow(exponent).coerceIn(0.1, 100.0)
    }

    fun toAndroidScanMode(mode: BleScanMode): Int = when (mode) {
        BleScanMode.LOW_POWER -> ScanSettings.SCAN_MODE_LOW_POWER
        BleScanMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
        BleScanMode.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
    }

    /** Offline Bluetooth SIG manufacturer ID fallback used when BLE MACs are randomized (LAA). */
    fun companyIdVendor(companyId: Int): String? = when (companyId) {
        0x0006 -> "Microsoft"
        0x0040 -> "Cisco"
        0x004C -> "Apple"
        0x0059 -> "Nordic Semiconductor"
        0x0075 -> "Samsung"
        0x0087 -> "Garmin"
        0x009E -> "Bose"
        0x00E0 -> "Google"
        0x012D -> "Sony"
        0x0157 -> "Zebra"
        0x0265 -> "Aruba"
        0x02E5 -> "Espressif"
        0x038F -> "Xiaomi"
        0x0767 -> "Ubiquiti"
        else -> null
    }
}

/**
 * [BluetoothLeScanner] engine wrapped in [callbackFlow] with [awaitClose] cleanup,
 * Bluetooth state-change resilience, bounded device cache, and lifecycle pause auto-stop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BleScannerEngine(
    context: Context,
    private val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext
    private val btManager: BluetoothManager? = appContext.getSystemService(BluetoothManager::class.java)

    private data class BleConfig(
        val enabled: Boolean, val scanMode: BleScanMode, val minRssiDbm: Int,
        val resolveOui: Boolean, val pathLossN: Double
    )

    fun observe(settingsFlow: StateFlow<MapperSettings>): Flow<BleScanSnapshot> = settingsFlow
        .map {
            val s = it.sanitized()
            BleConfig(s.enableBleScan, s.bleScanMode, s.bleMinRssiDbm, s.resolveOuiVendors, s.pathLossExponentN)
        }
        .distinctUntilChanged()
        .flatMapLatest { cfg -> observeWithConfig(cfg) }

    /** Auto-stops BLE scanning whenever the host [lifecycleOwner] moves below `RESUMED` (pause). */
    fun observeWhileResumed(lifecycleOwner: LifecycleOwner, settingsFlow: StateFlow<MapperSettings>): Flow<BleScanSnapshot> =
        observe(settingsFlow).flowWithLifecycle(lifecycleOwner.lifecycle, Lifecycle.State.RESUMED)

    /** Auto-stops BLE scanning whenever [lifecycle] moves below `RESUMED` (pause). */
    fun observeWhileResumed(lifecycle: Lifecycle, settingsFlow: StateFlow<MapperSettings>): Flow<BleScanSnapshot> =
        observe(settingsFlow).flowWithLifecycle(lifecycle, Lifecycle.State.RESUMED)

    @SuppressLint("MissingPermission")
    private fun observeWithConfig(cfg: BleConfig): Flow<BleScanSnapshot> = callbackFlow {
        if (!cfg.enabled) {
            trySend(emptySnapshot(cfg, BleAvailability.DISABLED_BY_SETTINGS))
            awaitClose { }; return@callbackFlow
        }
        if (!appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            trySend(emptySnapshot(cfg, BleAvailability.UNSUPPORTED))
            awaitClose { }; return@callbackFlow
        }
        if (!hasScanPermission()) {
            trySend(emptySnapshot(cfg, BleAvailability.PERMISSION_DENIED))
            awaitClose { }; return@callbackFlow
        }
        val adapter: BluetoothAdapter = btManager?.adapter ?: run {
            trySend(emptySnapshot(cfg, BleAvailability.SCANNER_UNAVAILABLE))
            awaitClose { }; return@callbackFlow
        }
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) {
            trySend(emptySnapshot(cfg, BleAvailability.BLUETOOTH_OFF))
            awaitClose { }; return@callbackFlow
        }
        val scanner: BluetoothLeScanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: run {
            trySend(emptySnapshot(cfg, BleAvailability.SCANNER_UNAVAILABLE))
            awaitClose { }; return@callbackFlow
        }

        val devices = LinkedHashMap<String, BleDeviceRecord>(64)
        var lastEmitElapsed = 0L
        val emitSorted: (Boolean) -> Unit = { force ->
            val nowElapsed = SystemClock.elapsedRealtime()
            val nowMs = System.currentTimeMillis()
            val staleCutoff = nowMs - STALE_DEVICE_MS
            val iter = devices.entries.iterator()
            while (iter.hasNext()) { if (iter.next().value.lastSeenMs < staleCutoff) iter.remove() }
            if (force || nowElapsed - lastEmitElapsed >= EMIT_THROTTLE_MS) {
                lastEmitElapsed = nowElapsed
                val sorted = devices.values.sortedByDescending { it.rssiDbm }
                trySend(BleScanSnapshot(nowMs, BleAvailability.SCANNING, cfg.scanMode, cfg.minRssiDbm, sorted))
            }
        }

        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val rssi = result.rssi
                if (rssi < cfg.minRssiDbm) return
                val mac = result.device?.address?.uppercase() ?: return
                val nowMs = System.currentTimeMillis()
                val record = result.scanRecord
                val tx = record?.txPowerLevel?.takeIf { it != ScanResult.TX_POWER_NOT_PRESENT && it != Int.MIN_VALUE }
                val isLaa = OuiLookupRepository.isLocallyAdministered(mac)
                val vendor = ouiRepo.lookupVendor(mac, cfg.resolveOui) ?: resolveManufacturerVendor(record)
                val name = record?.deviceName?.takeIf { it.isNotBlank() } ?: safeDeviceName(result.device)
                val prev = devices[mac]
                val isNew = prev == null
                val entry = BleDeviceRecord(
                    macAddress = mac, name = name ?: prev?.name, vendor = vendor ?: prev?.vendor,
                    rssiDbm = rssi, txPowerDbm = tx ?: prev?.txPowerDbm,
                    estimatedDistanceMeters = BleRadioMath.estimateDistanceMeters(rssi, tx ?: prev?.txPowerDbm, cfg.pathLossN),
                    isRandomizedMac = isLaa, lastSeenMs = nowMs, seenCount = (prev?.seenCount ?: 0) + 1
                )
                if (isNew && devices.size >= MAX_DEVICES) {
                    val oldestKey = devices.minByOrNull { it.value.lastSeenMs }?.key
                    if (oldestKey != null) devices.remove(oldestKey)
                }
                devices[mac] = entry
                emitSorted(isNew)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (r in results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r)
            }

            override fun onScanFailed(errorCode: Int) {
                trySend(emptySnapshot(cfg, BleAvailability.SCAN_FAILED, errorCode))
            }
        }

        val stateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    runCatching { scanner.stopScan(scanCallback) }
                    devices.clear()
                    trySend(emptySnapshot(cfg, BleAvailability.BLUETOOTH_OFF))
                }
            }
        }

        var rxRegistered = false
        var scanStarted = false
        try {
            rxRegistered = runCatching {
                ContextCompat.registerReceiver(appContext, stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
                true
            }.getOrDefault(false)
            val scanSettings = ScanSettings.Builder()
                .setScanMode(BleRadioMath.toAndroidScanMode(cfg.scanMode))
                .setReportDelay(0L).build()
            scanner.startScan(emptyList(), scanSettings, scanCallback)
            scanStarted = true
            trySend(emptySnapshot(cfg, BleAvailability.SCANNING))
        } catch (_: SecurityException) {
            trySend(emptySnapshot(cfg, BleAvailability.PERMISSION_DENIED))
        } catch (_: IllegalStateException) {
            trySend(emptySnapshot(cfg, BleAvailability.BLUETOOTH_OFF))
        }

        awaitClose {
            if (scanStarted) runCatching { scanner.stopScan(scanCallback) }
            if (rxRegistered) runCatching { appContext.unregisterReceiver(stateReceiver) }
        }
    }

    private fun resolveManufacturerVendor(record: android.bluetooth.le.ScanRecord?): String? {
        val data = record?.manufacturerSpecificData ?: return null
        for (i in 0 until data.size()) {
            BleRadioMath.companyIdVendor(data.keyAt(i))?.let { return it }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice?): String? {
        if (device == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return null
        return runCatching { device.name?.takeIf { it.isNotBlank() } }.getOrNull()
    }

    private fun hasScanPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN
        else Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun emptySnapshot(cfg: BleConfig, availability: BleAvailability, err: Int? = null) = BleScanSnapshot(
        System.currentTimeMillis(), availability, cfg.scanMode, cfg.minRssiDbm, emptyList(), err
    )

    companion object {
        private const val MAX_DEVICES = 256
        private const val STALE_DEVICE_MS = 30_000L
        private const val EMIT_THROTTLE_MS = 500L
    }
}
