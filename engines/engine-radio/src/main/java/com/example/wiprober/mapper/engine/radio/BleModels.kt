package com.example.wiprober.mapper.engine.radio

import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import com.example.wiprober.mapper.engine.BleScanMode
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

/** Pure BLE path-loss math and Bluetooth SIG company-ID vendor fallback. */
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
