package com.example.wiprober.engine.radio

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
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
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.engine.bus.BusBleBeacon
import com.example.wiprober.engine.bus.BusBleSnapshot
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.mapper.engine.BleScanMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.radio.BleAvailability
import com.example.wiprober.mapper.engine.radio.BleDeviceRecord
import com.example.wiprober.mapper.engine.radio.BleRadioMath
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * Strictly **on-demand** [BluetoothLeScanner] engine wrapped in [callbackFlow] with
 * guaranteed [awaitClose] cleanup (`stopScan` + `unregisterReceiver`).
 * Never observed permanently in `MainActivity`. Every BT API call is gated by [RuntimeAccessGuard].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BleRadioEngine(
    context: Context,
    private val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    private val engineBus: EngineBus? = null
) {
    private val appContext = context.applicationContext
    private val btManager: BluetoothManager? = appContext.getSystemService(BluetoothManager::class.java)

    private val _engineState = MutableStateFlow<EngineState>(EngineState.Idle)
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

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

    private fun observeWithConfig(cfg: BleConfig): Flow<BleScanSnapshot> = callbackFlow {
        if (!cfg.enabled) {
            _engineState.value = EngineState.Stopped
            trySend(emptySnapshot(cfg, BleAvailability.DISABLED_BY_SETTINGS))
            awaitClose { }
            return@callbackFlow
        }
        when (val check = accessGuard.check(AccessCapability.BLE_SCAN)) {
            is AccessCheckResult.Denied -> {
                _engineState.value = check.degraded
                trySend(emptySnapshot(cfg, check.degraded.toAvailability()))
                awaitClose { }
                return@callbackFlow
            }
            AccessCheckResult.Granted -> Unit
        }
        val adapter: BluetoothAdapter = btManager?.adapter ?: run {
            _engineState.value = EngineState.Degraded(
                DegradeCode.HARDWARE_UNAVAILABLE, "Bluetooth adapter unavailable", recoverable = false
            )
            trySend(emptySnapshot(cfg, BleAvailability.SCANNER_UNAVAILABLE))
            awaitClose { }
            return@callbackFlow
        }
        val scanner: BluetoothLeScanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: run {
            _engineState.value = EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "BLE scanner unavailable")
            trySend(emptySnapshot(cfg, BleAvailability.SCANNER_UNAVAILABLE))
            awaitClose { }
            return@callbackFlow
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
                val snap = BleScanSnapshot(nowMs, BleAvailability.SCANNING, cfg.scanMode, cfg.minRssiDbm, sorted)
                trySend(snap)
                publishToBus(snap)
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
                _engineState.value = EngineState.Degraded(DegradeCode.INTERNAL_ERROR, "BLE scan failed ($errorCode)")
                trySend(emptySnapshot(cfg, BleAvailability.SCAN_FAILED, errorCode))
            }
        }

        val stateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    stopScanSafe(scanner, scanCallback)
                    devices.clear()
                    _engineState.value = EngineState.Degraded(DegradeCode.OS_TOGGLE_OFF, "Bluetooth turned off")
                    trySend(emptySnapshot(cfg, BleAvailability.BLUETOOTH_OFF))
                }
            }
        }

        var rxRegistered = false
        var scanStarted = false
        try {
            rxRegistered = runCatching {
                ContextCompat.registerReceiver(
                    appContext, stateReceiver,
                    IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED
                )
                true
            }.getOrDefault(false)
            val scanSettings = ScanSettings.Builder()
                .setScanMode(BleRadioMath.toAndroidScanMode(cfg.scanMode))
                .setReportDelay(0L)
                .build()
            if (hasScanPermission()) {
                scanner.startScan(emptyList(), scanSettings, scanCallback)
                scanStarted = true
                _engineState.value = EngineState.Running
                trySend(emptySnapshot(cfg, BleAvailability.SCANNING))
            } else {
                _engineState.value = EngineState.Degraded(DegradeCode.PERMISSION_DENIED, "Missing BLE scan permission")
                trySend(emptySnapshot(cfg, BleAvailability.PERMISSION_DENIED))
            }
        } catch (se: SecurityException) {
            _engineState.value = EngineState.Degraded(DegradeCode.PERMISSION_DENIED, se.message ?: "SecurityException")
            trySend(emptySnapshot(cfg, BleAvailability.PERMISSION_DENIED))
        } catch (ise: IllegalStateException) {
            _engineState.value = EngineState.Degraded(DegradeCode.OS_TOGGLE_OFF, ise.message ?: "Bluetooth off")
            trySend(emptySnapshot(cfg, BleAvailability.BLUETOOTH_OFF))
        }

        awaitClose {
            if (scanStarted) stopScanSafe(scanner, scanCallback)
            if (rxRegistered) runCatching { appContext.unregisterReceiver(stateReceiver) }
            if (_engineState.value == EngineState.Running) _engineState.value = EngineState.Stopped
        }
    }

    private fun stopScanSafe(scanner: BluetoothLeScanner, callback: ScanCallback) {
        if (hasScanPermission()) {
            try { scanner.stopScan(callback) } catch (_: SecurityException) { } catch (_: IllegalStateException) { }
        }
    }

    private fun publishToBus(snap: BleScanSnapshot) {
        val bus = engineBus ?: return
        bus.publishBle(
            BusBleSnapshot(
                beacons = snap.devices.map { d ->
                    BusBleBeacon(
                        address = d.macAddress, name = d.name.orEmpty(),
                        rssiDbm = d.rssiDbm, manufacturerTag = d.vendor.orEmpty(),
                        timestampMs = d.lastSeenMs
                    )
                },
                timestampMs = snap.timestampMs
            )
        )
    }

    private fun resolveManufacturerVendor(record: ScanRecord?): String? {
        val data = record?.manufacturerSpecificData ?: return null
        for (i in 0 until data.size()) {
            BleRadioMath.companyIdVendor(data.keyAt(i))?.let { return it }
        }
        return null
    }

    private fun safeDeviceName(device: BluetoothDevice?): String? {
        if (device == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val connectCheck = accessGuard.checkCustom(
                requiredPermissions = listOf(Manifest.permission.BLUETOOTH_CONNECT)
            )
            if (connectCheck !is AccessCheckResult.Granted) return null
        }
        return try { device.name?.takeIf { it.isNotBlank() } } catch (_: SecurityException) { null }
    }

    private fun hasScanPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN
        else Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun EngineState.Degraded.toAvailability(): BleAvailability = when (code) {
        DegradeCode.HARDWARE_UNAVAILABLE -> BleAvailability.UNSUPPORTED
        DegradeCode.PERMISSION_DENIED -> BleAvailability.PERMISSION_DENIED
        DegradeCode.OS_TOGGLE_OFF -> BleAvailability.BLUETOOTH_OFF
        else -> BleAvailability.SCANNER_UNAVAILABLE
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
