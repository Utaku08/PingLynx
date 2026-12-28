package com.example.wiprober.mapper.engine

import android.content.Context
import android.os.SystemClock
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.engine.radio.CellularRadioEngine
import com.example.wiprober.engine.radio.WifiRadioEngine
import com.example.wiprober.mapper.engine.radio.CellularAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Result wrapper returned by a single radio source read. */
data class RadioSourceRead<T>(
    val items: List<T>,
    val granted: Boolean,
    val enabled: Boolean = true,
    val fallbackReasons: Set<RadioFallbackReason> = emptySet(),
    val isFreshScan: Boolean = true,
    val isOsScanThrottled: Boolean = false
)

/** Testable boundary for passive Wi-Fi and cellular collection. */
interface RadioSampleSource {
    fun readWifi(): RadioSourceRead<WifiObservation>
    fun readWifi(settings: MapperSettings): RadioSourceRead<WifiObservation> = readWifi()
    fun readCells(): RadioSourceRead<CellObservation>
}

/**
 * Android passive collector delegating directly to the single authoritative
 * [WifiRadioEngine] and [CellularRadioEngine] (zero duplicate radio readers).
 */
class AndroidRadioSampleSource(
    context: Context,
    private val wifiEngine: WifiRadioEngine = WifiRadioEngine(context, dispatchers = DefaultDispatcherProvider),
    private val cellularEngine: CellularRadioEngine = CellularRadioEngine(context, dispatchers = DefaultDispatcherProvider)
) : RadioSampleSource {

    override fun readWifi(): RadioSourceRead<WifiObservation> = readWifi(MapperSettings())

    override fun readWifi(settings: MapperSettings): RadioSourceRead<WifiObservation> {
        val snap = runBlocking { wifiEngine.captureOnce(settings) }
        return RadioSourceRead(
            items = wifiEngine.toWifiObservations(snap),
            granted = snap.hasPermission,
            enabled = snap.wifiEnabled,
            fallbackReasons = snap.fallbackReasons,
            isFreshScan = wifiEngine.lastScanFresh.value,
            isOsScanThrottled = wifiEngine.isOsScanThrottled.value
        )
    }

    override fun readCells(): RadioSourceRead<CellObservation> {
        val snap = runBlocking { cellularEngine.captureOnce(MapperSettings()) }
        val granted = snap.availability == CellularAvailability.READY
        val reasons = buildSet {
            when (snap.availability) {
                CellularAvailability.PERMISSION_DENIED -> add(RadioFallbackReason.MISSING_LOCATION_PERMISSION)
                CellularAvailability.TELEPHONY_UNAVAILABLE, CellularAvailability.NO_SIM -> add(RadioFallbackReason.TELEPHONY_UNAVAILABLE)
                CellularAvailability.SECURITY_ERROR -> add(RadioFallbackReason.SECURITY_EXCEPTION)
                else -> Unit
            }
        }
        return RadioSourceRead(
            items = snap.toCellObservations(),
            granted = granted,
            enabled = snap.availability != CellularAvailability.DISABLED_BY_SETTINGS,
            fallbackReasons = reasons
        )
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

    suspend fun capture(settings: MapperSettings = MapperSettings()): RfSample = withContext(ioDispatcher) {
        val timestampMs = clock.now()
        val elapsedRealtimeMs = elapsedClock()
        val wifiRead = safeRead { source.readWifi(settings) }
        val cellRead = safeRead { source.readCells() }
        val normalizedWifi = wifiRead.items.mapNotNull { obs ->
            val bssid = WifiRadioCodec.normalizeBssid(obs.bssid) ?: return@mapNotNull null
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
            ),
            isFreshScan = wifiRead.isFreshScan,
            isOsScanThrottled = wifiRead.isOsScanThrottled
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
