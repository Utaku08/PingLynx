package com.example.wiprober.engine.radio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.PhoneStateListener
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.bus.BusCellularSnapshot
import com.example.wiprober.engine.bus.BusPose2D
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.SessionSampleRecord
import com.example.wiprober.mapper.engine.SurveySessionStore
import com.example.wiprober.mapper.engine.radio.CellularAvailability
import com.example.wiprober.mapper.engine.radio.CellularConnectionRole
import com.example.wiprober.mapper.engine.radio.CellularMapper
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.CellularTelemetrySource
import cz.mroczis.netmonster.core.INetMonster
import cz.mroczis.netmonster.core.factory.NetMonsterFactory
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Passive cellular collector powered by NetMonster Core (Apache 2.0) with transparent
 * `TelephonyManager` fallback (4G+ CA, 5G NSA/SA, eNB/gNB, SINR/CQI).
 * Every telephony API call is routed through [RuntimeAccessGuard] + [SafeCoroutineScope].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CellularRadioEngine(
    context: Context,
    private val sessionStore: SurveySessionStore? = null,
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    private val engineBus: EngineBus? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext
    private val tm: TelephonyManager? = appContext.getSystemService(TelephonyManager::class.java)
    private val netMonster: INetMonster? by lazy { runCatching { NetMonsterFactory.get(appContext) }.getOrNull() }
    private val seqCounter = AtomicLong(0L)
    private val lastDisplayOverride = AtomicInteger(TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE)

    private val _engineState = MutableStateFlow<EngineState>(EngineState.Idle)
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private data class CellConfig(val enabled: Boolean, val intervalMs: Long, val includeNeighbors: Boolean)

    fun observe(
        settingsFlow: StateFlow<MapperSettings>,
        sessionIdProvider: () -> String? = { null },
        poseProvider: () -> BusPose2D? = { null }
    ): Flow<CellularSnapshot> = settingsFlow
        .map { val s = it.sanitized(); CellConfig(s.enableGsm, s.cellularPollIntervalMs, s.includeNeighborCells) }
        .distinctUntilChanged()
        .flatMapLatest { cfg -> observeWithConfig(cfg, sessionIdProvider, poseProvider) }

    private fun observeWithConfig(
        cfg: CellConfig, sessionIdProvider: () -> String?, poseProvider: () -> BusPose2D?
    ): Flow<CellularSnapshot> = callbackFlow {
        if (!cfg.enabled) {
            _engineState.value = EngineState.Stopped
            trySend(emptySnapshot(CellularAvailability.DISABLED_BY_SETTINGS))
            awaitClose { }
            return@callbackFlow
        }
        val manager = tm ?: run {
            _engineState.value = EngineState.Degraded(
                DegradeCode.HARDWARE_UNAVAILABLE, "Telephony unavailable", recoverable = false
            )
            trySend(emptySnapshot(CellularAvailability.TELEPHONY_UNAVAILABLE))
            awaitClose { }
            return@callbackFlow
        }
        when (val check = accessGuard.check(AccessCapability.CELLULAR_INFO)) {
            is AccessCheckResult.Denied -> {
                _engineState.value = check.degraded
                trySend(emptySnapshot(check.degraded.toAvailability()))
                awaitClose { }
                return@callbackFlow
            }
            AccessCheckResult.Granted -> Unit
        }
        if (runCatching { manager.simState }.getOrDefault(TelephonyManager.SIM_STATE_UNKNOWN) == TelephonyManager.SIM_STATE_ABSENT) {
            _engineState.value = EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "No SIM card inserted")
            trySend(emptySnapshot(CellularAvailability.NO_SIM))
            awaitClose { }
            return@callbackFlow
        }

        val executor = dispatchers.io.asExecutor()
        val emitCells: (List<CellInfo>?) -> Unit = { rawList ->
            val snap = buildSnapshot(manager, rawList, cfg.includeNeighbors)
            _engineState.value = if (snap.availability == CellularAvailability.READY) {
                EngineState.Running
            } else {
                EngineState.Degraded(DegradeCode.PERMISSION_DENIED, snap.availability.name)
            }
            trySend(snap)
            publishToBus(snap)
            val sid = sessionIdProvider()
            if (sid != null && snap.availability == CellularAvailability.READY) {
                syncToSessionStore(snap, sid, poseProvider())
            }
        }

        val cleanupCell = try {
            registerCellListener(manager, executor, emitCells)
        } catch (se: SecurityException) {
            _engineState.value = EngineState.Degraded(DegradeCode.PERMISSION_DENIED, se.message ?: "SecurityException")
            trySend(emptySnapshot(CellularAvailability.SECURITY_ERROR))
            awaitClose { }
            return@callbackFlow
        }
        val cleanupDisplay = if (hasPhoneStatePermission()) {
            runCatching { registerDisplayInfoListener(manager, executor) }.getOrNull()
        } else null

        val safeScope = SafeCoroutineScope("CellularRadioEngine", dispatchers.io)
        safeScope.launchSafe {
            while (isActive) {
                requestSnapshot(manager, executor, emitCells)
                delay(cfg.intervalMs)
            }
        }

        awaitClose {
            safeScope.close()
            runCatching { cleanupCell() }
            runCatching { cleanupDisplay?.invoke() }
        }
    }

    suspend fun captureOnce(settings: MapperSettings = MapperSettings()): CellularSnapshot =
        withContext(dispatchers.io) {
            val s = settings.sanitized()
            if (!s.enableGsm) {
                _engineState.value = EngineState.Stopped
                return@withContext emptySnapshot(CellularAvailability.DISABLED_BY_SETTINGS)
            }
            val manager = tm ?: run {
                _engineState.value = EngineState.Degraded(
                    DegradeCode.HARDWARE_UNAVAILABLE, "Telephony unavailable", recoverable = false
                )
                return@withContext emptySnapshot(CellularAvailability.TELEPHONY_UNAVAILABLE)
            }
            when (val check = accessGuard.check(AccessCapability.CELLULAR_INFO)) {
                is AccessCheckResult.Denied -> {
                    _engineState.value = check.degraded
                    return@withContext emptySnapshot(check.degraded.toAvailability())
                }
                AccessCheckResult.Granted -> Unit
            }
            if (runCatching { manager.simState }.getOrDefault(TelephonyManager.SIM_STATE_UNKNOWN) == TelephonyManager.SIM_STATE_ABSENT) {
                _engineState.value = EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "No SIM card inserted")
                return@withContext emptySnapshot(CellularAvailability.NO_SIM)
            }
            try {
                val snap = buildSnapshot(manager, readAllCellInfoSafe(manager), s.includeNeighborCells)
                _engineState.value = EngineState.Running
                publishToBus(snap)
                snap
            } catch (se: SecurityException) {
                _engineState.value = EngineState.Degraded(DegradeCode.PERMISSION_DENIED, se.message ?: "SecurityException")
                emptySnapshot(CellularAvailability.SECURITY_ERROR)
            }
        }

    /** Enqueues [snapshot] into [sessionStore] using the latest [pose] when a store is attached. */
    fun syncToSessionStore(snapshot: CellularSnapshot, sessionId: String, pose: BusPose2D?): Boolean {
        val store = sessionStore ?: return false
        val p = pose ?: BusPose2D()
        val sample = RfSample(
            timestampMs = snapshot.timestampMs, elapsedRealtimeMs = snapshot.elapsedRealtimeMs,
            wifi = emptyList(), cells = snapshot.toCellObservations(),
            permissionStatus = RadioPermissionStatus(false, snapshot.availability == CellularAvailability.READY, false, emptySet())
        )
        return store.enqueueSample(
            sessionId,
            SessionSampleRecord(seqCounter.incrementAndGet(), p.xMeters, p.yMeters, p.yawRad, sample)
        )
    }

    private fun publishToBus(snap: CellularSnapshot) {
        val bus = engineBus ?: return
        val obs = snap.toCellObservations()
        val primary = obs.firstOrNull { it.isRegistered } ?: obs.firstOrNull()
        val neighbors = if (primary != null) obs.filterNot { it === primary } else emptyList()
        bus.publishCellular(BusCellularSnapshot(primaryCell = primary, neighbors = neighbors, timestampMs = snap.timestampMs))
    }

    private fun registerCellListener(
        manager: TelephonyManager, executor: Executor, onCells: (List<CellInfo>?) -> Unit
    ): () -> Unit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val cb = @RequiresApi(Build.VERSION_CODES.S) object : TelephonyCallback(), TelephonyCallback.CellInfoListener {
            override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>) = onCells(cellInfo)
        }
        manager.registerTelephonyCallback(executor, cb)
        val unregister: () -> Unit = { manager.unregisterTelephonyCallback(cb) }
        unregister
    } else {
        @Suppress("DEPRECATION")
        val listener = object : PhoneStateListener(executor) {
            @Deprecated("Deprecated in Java")
            override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>?) = onCells(cellInfo)
        }
        @Suppress("DEPRECATION")
        manager.listen(listener, PhoneStateListener.LISTEN_CELL_INFO)
        val unregister: () -> Unit = { @Suppress("DEPRECATION") manager.listen(listener, PhoneStateListener.LISTEN_NONE) }
        unregister
    }

    private fun registerDisplayInfoListener(manager: TelephonyManager, executor: Executor): () -> Unit =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = @RequiresApi(Build.VERSION_CODES.S) object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
                override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                    lastDisplayOverride.set(info.overrideNetworkType)
                }
            }
            manager.registerTelephonyCallback(executor, cb)
            val unregister: () -> Unit = { manager.unregisterTelephonyCallback(cb) }
            unregister
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener(executor) {
                @Deprecated("Deprecated in Java")
                override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                    lastDisplayOverride.set(info.overrideNetworkType)
                }
            }
            @Suppress("DEPRECATION")
            manager.listen(listener, PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED)
            val unregister: () -> Unit = { @Suppress("DEPRECATION") manager.listen(listener, PhoneStateListener.LISTEN_NONE) }
            unregister
        }

    private fun requestSnapshot(manager: TelephonyManager, executor: Executor, onCells: (List<CellInfo>?) -> Unit) {
        if (!hasFineLocation()) { onCells(null); return }
        try {
            manager.requestCellInfoUpdate(executor, object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: MutableList<CellInfo>) = onCells(cellInfo)
                override fun onError(errorCode: Int, detail: Throwable?) = onCells(readAllCellInfoSafe(manager))
            })
        } catch (_: SecurityException) {
            onCells(null)
        }
    }

    private fun readAllCellInfoSafe(manager: TelephonyManager): List<CellInfo> {
        if (!hasFineLocation()) return emptyList()
        return try { manager.allCellInfo.orEmpty() } catch (_: SecurityException) { emptyList() }
    }

    private fun buildSnapshot(manager: TelephonyManager, raw: List<CellInfo>?, includeNeighbors: Boolean): CellularSnapshot {
        val nowMs = System.currentTimeMillis()
        val operator = runCatching { manager.networkOperatorName.orEmpty().trim() }.getOrDefault("")
        val stockRecords = raw.orEmpty().mapNotNull { CellularMapper.mapCellInfo(it, operator) }
        val nmCells = try { netMonster?.getCells().orEmpty() }
        catch (_: SecurityException) { emptyList() }
        catch (_: RuntimeException) { emptyList() }
        val mappedNm = if (nmCells.isNotEmpty()) {
            nmCells.mapNotNull { CellularMapper.mapNetMonsterCell(it, operator, nowMs) }
                .let { CellularMapper.mergeStockNrMetrics(it, stockRecords) }
        } else emptyList()

        val source = if (mappedNm.isNotEmpty()) CellularTelemetrySource.NETMONSTER else CellularTelemetrySource.TELEPHONY_FALLBACK
        val records = if (mappedNm.isNotEmpty()) mappedNm else stockRecords
        val (serving, neighbors) = CellularMapper.splitServingAndNeighbors(records, includeNeighbors)
        val secondary = serving.filter {
            it.connectionRole == CellularConnectionRole.SECONDARY_CA || it.connectionRole == CellularConnectionRole.SECONDARY_NR_NSA
        }
        val nmTypeName = if (source == CellularTelemetrySource.NETMONSTER && hasPhoneStatePermission()) {
            try { netMonster?.getNetworkType(SubscriptionManager.getDefaultDataSubscriptionId())?.javaClass?.name }
            catch (_: SecurityException) { null }
            catch (_: RuntimeException) { null }
        } else null
        val dataNetType = if (hasPhoneStatePermission()) {
            try { manager.dataNetworkType }
            catch (_: SecurityException) { TelephonyManager.NETWORK_TYPE_UNKNOWN }
            catch (_: RuntimeException) { TelephonyManager.NETWORK_TYPE_UNKNOWN }
        } else TelephonyManager.NETWORK_TYPE_UNKNOWN
        val radio = CellularMapper.resolveRadioState(serving, nmTypeName, lastDisplayOverride.get(), dataNetType)

        return CellularSnapshot(
            timestampMs = nowMs, elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            availability = CellularAvailability.READY, servingCells = serving, neighborCells = neighbors,
            operatorName = operator, radioMode = radio.radioMode,
            carrierAggregationActive = radio.carrierAggregationActive, caComponentCount = radio.caComponentCount,
            is5gNsaActive = radio.is5gNsaActive, is5gSaActive = radio.is5gSaActive,
            telemetrySource = source, secondaryCells = secondary
        )
    }

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasPhoneStatePermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    private fun EngineState.Degraded.toAvailability(): CellularAvailability = when (code) {
        DegradeCode.HARDWARE_UNAVAILABLE -> CellularAvailability.TELEPHONY_UNAVAILABLE
        DegradeCode.PERMISSION_DENIED -> CellularAvailability.PERMISSION_DENIED
        else -> CellularAvailability.SECURITY_ERROR
    }

    private fun emptySnapshot(availability: CellularAvailability) = CellularSnapshot(
        System.currentTimeMillis(), SystemClock.elapsedRealtime(), availability, emptyList(), emptyList(), ""
    )
}
