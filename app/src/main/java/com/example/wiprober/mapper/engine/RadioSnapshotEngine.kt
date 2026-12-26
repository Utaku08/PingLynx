package com.example.wiprober.mapper.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.WifiBand
import com.example.wiprober.WifiRadioModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** RF band classification shared by mapper engines. */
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
data class RadioPermissionStatus(
    val wifiGranted: Boolean,
    val cellularGranted: Boolean,
    val wifiEnabled: Boolean,
    val fallbackReasons: Set<RadioFallbackReason>
)

/** Immutable passive Wi-Fi AP observation. */
data class WifiObservation(
    val bssid: String, val ssid: String, val rssiDbm: Int, val frequencyMhz: Int,
    val band: RfBand, val channelWidthMhz: Int?, val linkSpeedMbps: Int?,
    val isConnected: Boolean = false, val seenAtMicros: Long = 0L
)

/** Immutable passive cellular observation (LTE / 5G NR / GSM). */
data class CellObservation(
    val tech: CellTech, val rsrpDbm: Int?, val rsrqDbm: Int?, val rssnrDb: Int?,
    val rssiDbm: Int?, val cellId: Long?, val pci: Int?, val operator: String,
    val isRegistered: Boolean = false, val timestampMs: Long = 0L
) {
    /** Best single-scalar signal strength available for sorting and mapping. */
    val primarySignalDbm: Int? get() = rsrpDbm ?: rssiDbm
}

/** Timestamp-synchronized passive RF snapshot combining Wi-Fi and cellular radios. */
data class RfSample(
    val timestampMs: Long, val elapsedRealtimeMs: Long,
    val wifi: List<WifiObservation>, val cells: List<CellObservation>,
    val permissionStatus: RadioPermissionStatus
)

/** Result wrapper returned by a single radio source read. */
data class RadioSourceRead<T>(
    val items: List<T>, val granted: Boolean, val enabled: Boolean = true,
    val fallbackReasons: Set<RadioFallbackReason> = emptySet()
)

/** Testable boundary for passive Wi-Fi and cellular collection. */
interface RadioSampleSource {
    fun readWifi(): RadioSourceRead<WifiObservation>
    fun readCells(): RadioSourceRead<CellObservation>
}

/**
 * Android passive collector using cached [WifiManager] results and
 * [TelephonyManager.getAllCellInfo]. Never calls `startScan()`.
 */
class AndroidRadioSampleSource(context: Context) : RadioSampleSource {
    private val appContext = context.applicationContext
    private val wifiManager: WifiManager? = appContext.getSystemService(WifiManager::class.java)
    private val telephonyManager: TelephonyManager? = appContext.getSystemService(TelephonyManager::class.java)

    override fun readWifi(): RadioSourceRead<WifiObservation> {
        val manager = wifiManager ?: return RadioSourceRead(
            emptyList(), granted = false, enabled = false,
            fallbackReasons = setOf(RadioFallbackReason.WIFI_UNAVAILABLE)
        )
        val hasLocation = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val hasWifiState = hasPermission(Manifest.permission.ACCESS_WIFI_STATE)
        val missingReasons = buildSet {
            if (!hasLocation) add(RadioFallbackReason.MISSING_LOCATION_PERMISSION)
            if (!hasWifiState) add(RadioFallbackReason.MISSING_WIFI_STATE_PERMISSION)
        }
        val wifiEnabled = runCatching { manager.isWifiEnabled }.getOrDefault(false)
        if (missingReasons.isNotEmpty()) {
            return RadioSourceRead(emptyList(), granted = false, enabled = wifiEnabled, fallbackReasons = missingReasons)
        }
        if (!wifiEnabled) {
            return RadioSourceRead(emptyList(), granted = true, enabled = false, fallbackReasons = setOf(RadioFallbackReason.WIFI_DISABLED))
        }
        return try {
            RadioSourceRead(readWifiObservations(manager), granted = true, enabled = true)
        } catch (_: SecurityException) {
            RadioSourceRead(emptyList(), granted = false, enabled = true, fallbackReasons = setOf(RadioFallbackReason.SECURITY_EXCEPTION))
        }
    }

    override fun readCells(): RadioSourceRead<CellObservation> {
        val manager = telephonyManager ?: return RadioSourceRead(
            emptyList(), granted = false, enabled = false,
            fallbackReasons = setOf(RadioFallbackReason.TELEPHONY_UNAVAILABLE)
        )
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            return RadioSourceRead(emptyList(), granted = false, enabled = true, fallbackReasons = setOf(RadioFallbackReason.MISSING_LOCATION_PERMISSION))
        }
        return try {
            val fallbackOperator = runCatching { manager.networkOperatorName.orEmpty().trim() }.getOrDefault("")
            val observations = manager.allCellInfo.orEmpty().mapNotNull { info -> mapCellInfo(info, fallbackOperator) }
            RadioSourceRead(observations, granted = true, enabled = true)
        } catch (_: SecurityException) {
            RadioSourceRead(emptyList(), granted = false, enabled = true, fallbackReasons = setOf(RadioFallbackReason.SECURITY_EXCEPTION))
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun readWifiObservations(manager: WifiManager): List<WifiObservation> {
        val connInfo = runCatching { manager.connectionInfo }.getOrNull()
        val isCompleted = connInfo?.supplicantState == SupplicantState.COMPLETED
        val connectedBssid = if (isCompleted) WifiRadioModel.normalizeBssid(connInfo?.bssid) else null
        val connectedLinkSpeed = if (isCompleted) connInfo?.linkSpeed?.takeIf { it > 0 } else null
        val connectedSsid = if (isCompleted) {
            connInfo?.ssid.orEmpty().removeSurrounding("\"").takeUnless { it == "<unknown ssid>" }.orEmpty()
        } else {
            ""
        }
        val observations = mutableListOf<WifiObservation>()
        var sawConnected = false
        for (result in manager.scanResults.orEmpty()) {
            val bssid = WifiRadioModel.normalizeBssid(result.BSSID) ?: continue
            val isConnected = bssid == connectedBssid
            if (isConnected) sawConnected = true
            observations += WifiObservation(
                bssid = bssid,
                ssid = result.SSID.orEmpty(),
                rssiDbm = result.level,
                frequencyMhz = result.frequency,
                band = WifiRadioModel.band(result.frequency).toRfBand(),
                channelWidthMhz = WifiRadioModel.widthMhz(result.channelWidth),
                linkSpeedMbps = if (isConnected) connectedLinkSpeed else null,
                isConnected = isConnected,
                seenAtMicros = result.timestamp
            )
        }
        if (connectedBssid != null && !sawConnected && connInfo != null && connInfo.rssi in -126..0) {
            observations += WifiObservation(
                bssid = connectedBssid,
                ssid = connectedSsid,
                rssiDbm = connInfo.rssi,
                frequencyMhz = connInfo.frequency,
                band = WifiRadioModel.band(connInfo.frequency).toRfBand(),
                channelWidthMhz = null,
                linkSpeedMbps = connectedLinkSpeed,
                isConnected = true
            )
        }
        return observations
    }

    private fun mapCellInfo(info: CellInfo, fallbackOperator: String): CellObservation? = when (info) {
        is CellInfoLte -> {
            val id = info.cellIdentity
            val ss = info.cellSignalStrength
            CellObservation(
                tech = CellTech.LTE_4G,
                rsrpDbm = ss.rsrp.validMetric(),
                rsrqDbm = ss.rsrq.validMetric(),
                rssnrDb = ss.rssnr.validMetric(),
                rssiDbm = ss.rssi.validMetric(),
                cellId = id.ci.validInt()?.toLong(),
                pci = id.pci.validInt(),
                operator = resolveOperator(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator),
                isRegistered = info.isRegistered,
                timestampMs = info.timestampMillis
            )
        }
        is CellInfoNr -> {
            val id = info.cellIdentity as? CellIdentityNr ?: return null
            val ss = info.cellSignalStrength as? CellSignalStrengthNr ?: return null
            CellObservation(
                tech = CellTech.NR_5G,
                rsrpDbm = ss.ssRsrp.validMetric() ?: ss.csiRsrp.validMetric(),
                rsrqDbm = ss.ssRsrq.validMetric() ?: ss.csiRsrq.validMetric(),
                rssnrDb = ss.ssSinr.validMetric() ?: ss.csiSinr.validMetric(),
                rssiDbm = null,
                cellId = id.nci.takeIf { it != CellInfo.UNAVAILABLE_LONG },
                pci = id.pci.validInt(),
                operator = resolveOperator(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator),
                isRegistered = info.isRegistered,
                timestampMs = info.timestampMillis
            )
        }
        is CellInfoGsm -> {
            val id = info.cellIdentity
            val ss = info.cellSignalStrength
            CellObservation(
                tech = CellTech.GSM,
                rsrpDbm = null,
                rsrqDbm = null,
                rssnrDb = null,
                rssiDbm = ss.rssi.validMetric() ?: ss.dbm.takeIf { it in -140..0 },
                cellId = id.cid.validInt()?.toLong(),
                pci = id.bsic.validInt(),
                operator = resolveOperator(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator),
                isRegistered = info.isRegistered,
                timestampMs = info.timestampMillis
            )
        }
        else -> null
    }

    private fun resolveOperator(longName: CharSequence?, shortName: CharSequence?, fallback: String): String =
        longName?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: shortName?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: fallback

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    private fun Int.validMetric(): Int? = takeIf { it != CellInfo.UNAVAILABLE }
    private fun Int.validInt(): Int? = takeIf { it != CellInfo.UNAVAILABLE && it >= 0 }

    private fun WifiBand.toRfBand(): RfBand = when (this) {
        WifiBand.GHZ_2_4 -> RfBand.GHZ_2_4
        WifiBand.GHZ_5 -> RfBand.GHZ_5
        WifiBand.GHZ_6 -> RfBand.GHZ_6
        WifiBand.UNKNOWN -> RfBand.UNKNOWN
    }
}

/**
 * Passive RF snapshot engine combining Wi-Fi and cellular readings under one synchronized timestamp.
 */
class RadioSnapshotEngine(
    private val source: RadioSampleSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: MillisClock = SystemMillisClock,
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(AndroidRadioSampleSource(context), ioDispatcher)

    suspend fun capture(): RfSample = withContext(ioDispatcher) {
        val timestampMs = clock.now()
        val elapsedRealtimeMs = elapsedClock()
        val wifiRead = safeRead { source.readWifi() }
        val cellRead = safeRead { source.readCells() }
        val normalizedWifi = wifiRead.items.mapNotNull { obs ->
            val bssid = WifiRadioModel.normalizeBssid(obs.bssid) ?: return@mapNotNull null
            obs.copy(bssid = bssid)
        }.sortedWith(compareByDescending<WifiObservation> { it.rssiDbm }.thenBy { it.bssid })
        val sortedCells = cellRead.items.sortedWith(
            compareByDescending<CellObservation> { it.isRegistered }
                .thenByDescending { it.primarySignalDbm ?: Int.MIN_VALUE }
        )
        RfSample(
            timestampMs = timestampMs,
            elapsedRealtimeMs = elapsedRealtimeMs,
            wifi = normalizedWifi,
            cells = sortedCells,
            permissionStatus = RadioPermissionStatus(
                wifiGranted = wifiRead.granted,
                cellularGranted = cellRead.granted,
                wifiEnabled = wifiRead.enabled,
                fallbackReasons = (wifiRead.fallbackReasons + cellRead.fallbackReasons).toSet()
            )
        )
    }

    fun observe(intervalMs: Long = 1_000L): Flow<RfSample> {
        require(intervalMs >= 100L) { "intervalMs must be >= 100" }
        return flow {
            while (currentCoroutineContext().isActive) {
                emit(capture())
                delay(intervalMs)
            }
        }
    }

    private fun <T> safeRead(block: () -> RadioSourceRead<T>): RadioSourceRead<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        RadioSourceRead(
            items = emptyList(),
            granted = false,
            enabled = true,
            fallbackReasons = setOf(RadioFallbackReason.SECURITY_EXCEPTION)
        )
    }
}
