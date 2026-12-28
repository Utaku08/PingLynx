package com.example.wiprober.di

import android.content.Context
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.engine.ai.AiDnsMetrics
import com.example.wiprober.engine.ai.AiLiveProbes
import com.example.wiprober.engine.ai.AiPingMetrics
import com.example.wiprober.engine.ai.DefaultAiEngine
import com.example.wiprober.engine.ai.toAiDnsMetrics
import com.example.wiprober.engine.ai.toAiPingMetrics
import com.example.wiprober.engine.ai.toBusWifiSnapshot
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineRegistry
import com.example.wiprober.engine.export.DefaultExportEngine
import com.example.wiprober.engine.guard.NetworkGuardEngine
import com.example.wiprober.engine.network.DefaultNetworkEngine
import com.example.wiprober.engine.radio.DefaultRadioEngine
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.DefaultSecurityEngine
import com.example.wiprober.engine.security.NetworkGuardM2Bridge
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.security.fromBusWifiSnapshot
import com.example.wiprober.engine.spatial.DefaultSpatialRfEngine
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.SurveySessionStore
import com.example.wiprober.mapper.engine.tracking.ArCoreOptionalProvider
import com.example.wiprober.mapper.engine.tracking.CameraSessionCoordinator
import com.example.wiprober.mapper.engine.tracking.NativeVioProvider
import com.example.wiprober.mapper.engine.tracking.PdrProvider
import com.example.wiprober.mapper.engine.tracking.TrackingOrchestrator
import java.io.File
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Single Application-scoped DI container instantiating `:core:*` and all 8 brain engines (`M0..M7`)
 * once per process lifecycle with ZERO MainThread disk/network I/O in its constructor.
 */
class PingLynxEngineContainer private constructor(
    context: Context,
    val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    val appContext: Context = context.applicationContext
    val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(appContext)
    val cameraCoordinator: CameraSessionCoordinator = CameraSessionCoordinator(appContext, accessGuard, dispatchers)

    val database: AppDatabase by lazy { AppDatabase.getInstance(appContext) }
    val settingsRepository: MapperSettingsRepository by lazy { MapperSettingsRepository(appContext, dispatchers.io) }
    val ouiRepository: OuiLookupRepository by lazy { OuiLookupRepository.getInstance(appContext) }
    val sessionStore: SurveySessionStore by lazy {
        SurveySessionStore(File(appContext.filesDir, "survey_sessions"), dispatchers.io)
    }

    /** M0 — Pure-JVM reactive telemetry/event bus connecting all producers and consumers. */
    val engineBus: DefaultEngineBus = DefaultEngineBus()

    /** M1 — Radio engine (Wi-Fi/Spectrum, Cellular, on-demand BLE, RoamingMonitor). */
    val radioEngine: DefaultRadioEngine by lazy {
        DefaultRadioEngine(appContext, engineBus, ouiRepository, accessGuard, dispatchers)
    }

    /** M2 — Network engine (LAN, Ping/Trace/DNS/RDAP, Speedtest/iperf3, SSH/SNMP, Transfer). */
    val networkEngine: DefaultNetworkEngine by lazy {
        DefaultNetworkEngine(appContext, engineBus, dispatchers)
    }

    /** M3 — 3-tier Tracking engine sharing the single mutex-guarded [cameraCoordinator] with M5. */
    val trackingEngine: TrackingOrchestrator by lazy {
        val initial = engineBus.activeSettings.value
        val pdr = PdrProvider(appContext, initial, accessGuard)
        val vio = NativeVioProvider(
            context = appContext,
            cameraCoordinator = cameraCoordinator,
            yawProvider = { pdr.pose.value.yawRad },
            pdrDistanceProvider = { pdr.pose.value.distanceM },
            initialSettings = initial,
            accessGuard = accessGuard,
            dispatchers = dispatchers
        )
        val ar = ArCoreOptionalProvider(appContext, cameraCoordinator, dispatchers)
        TrackingOrchestrator(
            pdrProvider = pdr,
            nativeVioProvider = vio,
            arCoreProvider = ar,
            cameraCoordinator = cameraCoordinator,
            engineBus = engineBus,
            initialSettings = initial,
            dispatchers = dispatchers
        )
    }

    /** M4 — Pure-JVM Spatial RF engine (IDW, Delta, GeoAffine, COST-231, AP-on-a-Stick). */
    val spatialRfEngine: DefaultSpatialRfEngine by lazy {
        DefaultSpatialRfEngine(engineBus)
    }

    /** M5 — Security & Privacy engine (RF Audit, BLE Trackers, EMF, IR, Vault, Network Guard). */
    val securityEngine: DefaultSecurityEngine by lazy {
        DefaultSecurityEngine.create(appContext, engineBus, cameraCoordinator, dispatchers)
    }

    /** M6 — Export & `.esx` engine (immutable overlay, PDF/HTML/JSON/MD/GeoJSON/ZIP, Photo Pins). */
    val exportEngine: DefaultExportEngine by lazy {
        DefaultExportEngine(appContext, engineBus)
    }

    /** M7 — AI & Smart Diagnose engine grounded on live `EngineBus` snapshots + [ContainerAiLiveProbes]. */
    val aiEngine: DefaultAiEngine by lazy {
        DefaultAiEngine.create(
            context = appContext,
            engineBus = engineBus,
            probes = ContainerAiLiveProbes(),
            sessionStore = sessionStore,
            dispatchers = dispatchers
        )
    }

    val containerScope: SafeCoroutineScope = SafeCoroutineScope("PingLynxEngineContainer", dispatchers.default)

    val registry: EngineRegistry by lazy {
        EngineRegistry(engineBus, containerScope).also { reg ->
            NetworkGuardEngine.registerSweepProvider(NetworkGuardM2Bridge)
            allEngines.forEach { reg.register(it) }
        }
    }

    val allEngines: List<EngineContract<*>> by lazy {
        listOf(
            engineBus,
            radioEngine,
            networkEngine,
            trackingEngine,
            spatialRfEngine,
            securityEngine,
            exportEngine,
            aiEngine
        )
    }

    suspend fun syncSettingsToBus(): MapperSettings {
        val loaded = settingsRepository.load()
        engineBus.publishSettings(loaded)
        trackingEngine.updateSettings(loaded)
        return loaded
    }

    suspend fun startAllEngines(): Map<String, AppResult<Unit>> = registry.startAll()

    suspend fun stopAllEngines(): Map<String, AppResult<Unit>> = registry.stopAll()

    fun shutdown() {
        NetworkGuardEngine.registerSweepProvider(null)
        containerScope.launchSafe(dispatchers.default) {
            runCatching { registry.stopAll() }
            runCatching { registry.shutdown() }
            containerScope.close()
        }
    }

    private inner class ContainerAiLiveProbes : AiLiveProbes {
        override suspend fun refreshWifi(): BusWifiSnapshot =
            radioEngine.wifiEngine.captureOnce(engineBus.activeSettings.value).toBusWifiSnapshot()

        override suspend fun pingHost(host: String, count: Int): AiPingMetrics? =
            withTimeoutOrNull(4_500L) {
                networkEngine.portAndDiag.netTools
                    .ping(host, count = count, intervalMs = 250L, timeoutMs = 1_000)
                    .lastOrNull()?.stats?.toAiPingMetrics()
            }

        override suspend fun measureDns(domain: String): AiDnsMetrics? =
            withTimeoutOrNull(3_500L) {
                networkEngine.portAndDiag.netTools
                    .dnsLookup(domain, timeoutMs = 3_000)
                    .toAiDnsMetrics()
            }

        override suspend fun refreshSecurityAudit(wifi: BusWifiSnapshot?): SecurityAuditReport? =
            wifi?.let {
                securityEngine.auditWifi(
                    AuditApObservation.fromBusWifiSnapshot(it),
                    engineBus.activeSettings.value
                )
            }
    }

    companion object {
        @Volatile
        private var instance: PingLynxEngineContainer? = null

        fun getInstance(context: Context): PingLynxEngineContainer =
            instance ?: synchronized(this) {
                instance ?: PingLynxEngineContainer(context.applicationContext).also { instance = it }
            }

        fun resetForTests() {
            synchronized(this) {
                instance?.shutdown()
                instance = null
            }
        }
    }
}
