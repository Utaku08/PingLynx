# PingLynx v4.0 — Exhaustive Engines & Features Specification

> **Architecture Blueprint:** [ARCHITECTURE_GUIDE.md](ARCHITECTURE_GUIDE.md) | **Strategy (Option B):** 100% Kotlin Gradle multi-modules (`core/*` pure JVM & Android Libs → `engines/*` `M0..M7` → `features/*` `F1..F10` → thin `:app`) + preserved C native `libiperf3_exec.so`
> **SDK:** `minSdk = 30`, `targetSdk = 36` (Android 11–17 ready) | **License Policy:** MIT / Apache-2.0 / BSD ONLY (zero GPL copy, zero GMS)

---

## Part A — The 8 Brain Engines (`M0..M7`)

Every engine exposes `EngineContract<T>` (`id`, `state: StateFlow<EngineState>`, `data: StateFlow<T>`, `start()`, `stop()`, `restart()`), runs fallible work inside `SafeCoroutineScope` / `runSafe`, and degrades cleanly to `EngineState.Degraded(DegradeReason, detail, remediation)` without crashing.

### M0 — `:engines:engine-bus` *(Pure JVM)*
- **Public Contract & Flows:**
  ```kotlin
  interface EngineBus {
      val wifiSnapshot: StateFlow<WifiSpectrumSnapshot?>
      val cellularSnapshot: StateFlow<CellularSnapshot?>
      val bleSnapshot: StateFlow<BleScanSnapshot?>
      val trackingPose: StateFlow<Pose2D>
      val trackingStatus: StateFlow<TrackingStatus>
      val preflightReport: StateFlow<PreflightReport?>
      val activeSettings: StateFlow<MapperSettings>
      val events: SharedFlow<EngineEvent> // extraBufferCapacity=64, DROP_OLDEST
      fun publishWifi(snap: WifiSpectrumSnapshot)
      fun publishCellular(snap: CellularSnapshot)
      fun publishBle(snap: BleScanSnapshot)
      fun publishPose(pose: Pose2D, status: TrackingStatus)
      fun publishPreflight(report: PreflightReport)
      fun publishSettings(settings: MapperSettings)
      fun tryEmitEvent(event: EngineEvent): Boolean
  }
  ```
- **Inter-Engine Connections:** Central hub — `M1..M5` publish state/events; `M4`, `M6`, `M7`, and `F1..F10` observe read-only Flows. Zero upward or sibling engine dependencies.
- **Permissions & Degraded Fallback:** None (pure JVM). Overflow drops oldest `EngineEvent` silently rather than blocking radio/sensor threads.
- **Performance Budget:** `<1 ms` zero-copy reference publish; `0` heap allocations on hot `publishPose` path; bounded ring/buffer (`64` events).
- **R8 Consumer Rules:** None required (pure Kotlin interfaces/data classes; no reflection/Gson).
- **Harness Live Verification:** Unit/harness burst of 10k `publishPose` + slow collector verifies zero drop of latest `StateFlow`, zero crash, `<1 ms` emit latency.

### M1 — `:engines:engine-radio` *(Android Lib + pure JVM decoders)*
- **Public Contract & Flows:**
  ```kotlin
  interface RadioEngine : EngineContract<RadioCombinedSnapshot> {
      val wifi: StateFlow<WifiSpectrumSnapshot?>
      val cellular: StateFlow<CellularSnapshot?>
      val ble: StateFlow<BleScanSnapshot?>
      val roaming: StateFlow<RoamingStressState>
      val channelRatings: StateFlow<List<ChannelRating>>
      suspend fun startWifi(); suspend fun stopWifi()
      suspend fun startCellular(); suspend fun stopCellular()
      suspend fun startBle(); suspend fun stopBle()
      fun toggleRoamingStress(gatewayIp: String, poseProvider: () -> GeoPositionSnapshot): AppResult<Unit>
      fun decodeIeBytes(raw: ByteArray): WifiIeDecoded
  }
  ```
  Pure JVM sub-package: `WifiIeDecoder` (IE `48/54/55/70/127` for 802.11r/k/v/RSN), `WifiTechnologyMapper`, `ChannelRatingEngine` (1–5★ + ACI), `RoamingAdvisorEngine`, E-Model MOS (`ITU-T G.107`).
- **Inter-Engine Connections:** Consumes `activeSettings` from `M0`; publishes `wifiSnapshot`, `cellularSnapshot`, `bleSnapshot` to `M0`. Uses `OuiLookupRepository` from `:core:core-storage`.
- **Permissions & Degraded Fallback:**
  - Wi-Fi: `ACCESS_FINE_LOCATION`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, Location Services ON, Wi-Fi ON → `Degraded(PERMISSION_DENIED | OS_TOGGLE_OFF | THROTTLED)`.
  - Cellular: `READ_PHONE_STATE` (+ `ACCESS_FINE_LOCATION` for cell IDs) → NetMonster Core (`app.netmonster:core`) with `TelephonyManager` fallback → `Degraded(HARDWARE_UNAVAILABLE)` on Wi-Fi-only tablets.
  - BLE: `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` (API 31+) or `ACCESS_FINE_LOCATION` (API 30), BT ON, `FEATURE_BLUETOOTH_LE` → `Degraded(PERMISSION_DENIED | OS_TOGGLE_OFF | HARDWARE_UNAVAILABLE)`.
  - Dynamic `BroadcastReceiver` registered with `RECEIVER_EXPORTED`/`NOT_EXPORTED` (API 33+) and idempotent unregister in `stop()`.
- **Performance Budget:** Zero MainThread I/O; BLE emits throttled `<=500 ms` (cap `256` devices); Roaming stress probe `5 Hz` (`200 ms`, `180 ms` socket timeout, `25`-sample window); spectrum math `<=8 ms`.
- **R8 Consumer Rules:** `-keep class app.netmonster.core.** { *; }`, `-keep class cz.mroczis.netmonster.core.** { *; }`, `-dontwarn app.netmonster.core.**`, plus `@JsonModel` on `RfSample`/`WifiObservation`/`CellObservation`.
- **Harness Live Verification:** Start/stop Wi-Fi, Cellular, BLE independently; deny `FINE_LOCATION`/`BLUETOOTH_SCAN`, toggle Wi-Fi/BT/Location OFF → verify clean `Degraded` reason + zero crash + instant recovery when re-enabled.

### M2 — `:engines:engine-network` *(Android Lib + pure JVM protocols)*
- **Public Contract & Flows:**
  ```kotlin
  interface NetworkEngine : EngineContract<NetworkEngineState> {
      val lanHosts: StateFlow<List<DiscoveredLanHost>>
      val ethernetState: StateFlow<EthernetSnapshot>
      val transferState: StateFlow<TransferServerState>
      val unifiEnrichments: StateFlow<Map<String, UnifiApEnrichment>>
      fun scanLan(cidr: String): Flow<LanScanProgress>
      fun scanPorts(host: String, ports: List<Int>): Flow<PortScanProgress>
      fun ping(host: String, count: Int): Flow<PingProgress>
      fun traceroute(host: String, maxHops: Int): Flow<TracerouteHop>
      suspend fun queryDnsRdap(query: String, type: DnsRecordType, server: String?): AppResult<DnsQueryResult>
      fun runSpeedtest(mode: SpeedtestMode, iperfHost: String?): Flow<SpeedtestProgress>
      suspend fun sendWol(mac: String, broadcast: String): AppResult<WolResult>
      fun openSsh(profile: SshProfile): AppResult<SshSessionHandle>
      suspend fun snmpQuery(target: SnmpTarget, oid: String, walk: Boolean): AppResult<List<SnmpVarBind>>
      suspend fun startTransferServer(port: Int): AppResult<TransferServerInfo>
      suspend fun stopTransferServer()
      suspend fun fetchUnifiEnrichments(): AppResult<Map<String, UnifiApEnrichment>>
      fun buildPcapIntent(config: PcapCaptureConfig): AppResult<PcapIntentResult>
  }
  ```
  Includes pure JVM `DeviceClassifierEngine` (9 categories / 44 types), `LanDiscoveryParsers`, `PortServiceCatalog`, `SnmpMibBrowserEngine` (v1/v2c/v3 USM BER), `SysadminCalculators` (VLSM IPv4/v6, PoE, RF/FSPL/Fresnel), `IperfCommand`.
- **Inter-Engine Connections:** Reads `activeSettings` from `M0`; persists speedtest/LAN hosts/sites/automations via `:core:core-storage` (unified `AppDatabase`); consumes `OuiLookupRepository`. Emits `EngineEvent.LanScanCompleted` / `EngineEvent.SpeedtestFinished` to `M0`.
- **Permissions & Degraded Fallback:** `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, USB Host (optional for Ethernet). Strict RFC1918/ULA SSRF guard on UniFi/RDAP/camera probes. LAN HTTP Transfer binds strictly to active Wi-Fi IP (never `0.0.0.0`), rotating 6-digit PIN (lockout after 5 failures), canonical anti-traversal, `100 MiB` cap. Missing `PCAPdroid` → `Degraded(HARDWARE_UNAVAILABLE)` with Play/F-Droid info. `iperf3` binary error → clean `AppResult.Failure`.
- **Performance Budget:** Bounded LAN scan concurrency (`1..128`, default `32`, socket timeout `100..10000 ms`); HTTP response caps `<=256 KiB`; SSH/Transfer IO strictly on `Dispatchers.IO`.
- **R8 Consumer Rules:** `-keep class com.jcraft.jsch.** { *; }`, `-keepclassmembers class com.jcraft.jsch.** { *; }`, `-keep class org.snmp4j.** { *; }`, `-dontwarn` optional JSch deps; `@JsonModel` on `SshProfileMeta`, `SshProfileSecret`, `UnifiCredentials`.
- **Harness Live Verification:** Run ICMP/TCP ping, DNS query, 1 `/24` LAN scan, `iperf3` loopback/LAN check, Ethernet plug/unplug (if adapter available), and transfer server start/stop confirming non-`0.0.0.0` bind.

### M3 — `:engines:engine-tracking` *(Android Lib + pure JVM kernels)*
- **Public Contract & Flows:**
  ```kotlin
  interface TrackingEngine : EngineContract<Pose2D> {
      val status: StateFlow<TrackingStatus>
      val diagnostics: StateFlow<TrackingDiagnostics>
      val calibration: StateFlow<StepCalibrationState>
      fun selectMode(mode: TrackingMode)
      fun attachCameraLifecycle(owner: LifecycleOwner?)
      fun bindPreviewSurface(provider: Preview.SurfaceProvider?) // Single CameraX mutex owner
      fun ingestGpsFix(lat: Double, lon: Double, accuracyM: Float, timestampMs: Long)
      fun startStepCalibration(targetMeters: Double = 10.0)
      fun finishStepCalibration(): AppResult<Int>
      fun reset(xM: Double = 0.0, yM: Double = 0.0, yawRad: Double = 0.0)
  }
  ```
  Pure JVM kernels: `TrackingFusionStateMachine` (C0-continuous handoff, hysteresis), `OpticalFlowKernel` (`160x120` Y-plane SAD + Lucas-Kanade), `PdrReducer` (anti-metal gyro-only heading).
- **Inter-Engine Connections:** Reads `activeSettings` from `M0`; publishes `trackingPose` & `trackingStatus` to `M0` (`M4` consumes for live IDW).
- **Permissions & Degraded Fallback:** `CAMERA`, `ACTIVITY_RECOGNITION`, `ACCESS_FINE_LOCATION` (GPS mode). Strict 3-tier fallback: `ARCore Optional` (`com.google.ar.core=optional`, zero forced Play Store prompt) → `CameraX Native VIO` → `Anti-Metal PDR`. **Single CameraX coordinator** binds `Preview + ImageAnalysis` together and is strictly mutually exclusive with ARCore. `ArCoreSdkBridge.closeSession()` executes **asynchronously off MainThread** (fixes v3.0.1 3.0s ANR risk).
- **Performance Budget:** `OpticalFlowKernel` `15–20 FPS` zero-alloc (`ByteArray(19200)` + `FloatArray(35)`); fusion tick `66 ms` (`<2 ms` CPU); `16 KB` native page alignment check for `libarcore_sdk_*.so`.
- **R8 Consumer Rules:** `-keep class com.google.ar.core.** { *; }`, `-dontwarn com.google.ar.core.**`.
- **Harness Live Verification:** Verify live switching `ARCore -> VIO -> PDR` without Camera HAL crash, deny `CAMERA` → clean `PDR` fallback, close/rotate screen → zero ANR in `logcat`, 10m step calibration round-trip.

### M4 — `:engines:engine-spatial-rf` *(Pure JVM — Zero Android Imports)*
- **Public Contract & Flows:**
  ```kotlin
  interface SpatialRfEngine : EngineContract<HeatmapGrid?> {
      val deltaGrid: StateFlow<HeatmapGrid?>
      val estimatedAps: StateFlow<List<EstimatedApLocation>>
      val deadzones: StateFlow<List<DeadzoneCluster>>
      val apCatalog: StateFlow<List<ApProfile>>
      fun resetLive()
      fun pushLiveSample(sample: HeatmapSample, settings: MapperSettings): HeatmapGrid
      fun computeGrid(samples: List<HeatmapSample>, cfg: IdwConfig, bounds: HeatmapBounds? = null): HeatmapGrid
      fun computeDeltaGrid(gridA: HeatmapGrid, gridB: HeatmapGrid, clampDb: Float = 30f): HeatmapGrid
      fun fitGeoAffine(anchors: List<GeoAnchor>, settings: MapperSettings): AppResult<GeoAffineTransform>
      fun estimateApLocations(samples: List<PositionedWifiSample>, settings: MapperSettings, tx: GeoAffineTransform?): List<EstimatedApLocation>
      fun mergeApOnStick(surveys: List<ApOnStickSurvey>, cfg: IdwConfig): CompositeApHeatmap
      fun solvePredictiveCost231(bounds: HeatmapBounds, aps: List<PlacedAp>, walls: List<WallSegment>, cfg: PredictiveConfig): PredictiveResult
  }
  ```
- **Inter-Engine Connections:** Consumes `activeSettings` from `M0`; called directly by `M6` (export grids/PDF) and `F7a` (Mapper/Predictive Sim). Zero Android SDK dependencies.
- **Permissions & Degraded Fallback:** None (pure math). Rejects `NaN`/`Infinite`/collinear GPS anchors cleanly via `AppResult.Failure`. Clamps grid bounds and cell sizes to prevent OOM.
- **Performance Budget:** Hot-loops use primitive `FloatArray` backing buffers with **zero per-pixel allocations**; IDW live push & COST-231 solve `<=16–25 ms` on mid-range ARM64.
- **R8 Consumer Rules:** `@JsonModel` on `GeoAnchor`, `EstimatedApLocation` (if persisted via Gson in `M6`).
- **Harness Live Verification:** Pure-JVM benchmark + live harness feeding 500 synthetic samples → `<=25 ms` IDW update, non-empty `deltaGrid`, valid ETSI Belgium power caps on `U7-LR`/`U7-Outdoor`.

### M5 — `:engines:engine-security` *(Android Lib + pure JVM auditors)*
- **Public Contract & Flows:**
  ```kotlin
  interface SecurityEngine : EngineContract<SecuritySnapshot> {
      val rfAudit: StateFlow<SecurityAuditReport?>
      val bleTrackers: StateFlow<List<DetectedBleTracker>>
      val emfReading: StateFlow<EmfReading?>
      val irAnalysis: StateFlow<IrAnalysisResult?>
      val guardEvents: StateFlow<List<GuardEvent>>
      fun auditWifi(aps: List<AuditApObservation>, settings: MapperSettings): SecurityAuditReport
      fun sweepCameras(cidr: String): Flow<CameraSweepProgress>
      fun startBleTrackerWatch(); fun stopBleTrackerWatch()
      fun startEmf(); fun stopEmf()
      fun analyzeIrFrame(yBuffer: ByteBuffer, w: Int, h: Int, rowStride: Int): IrAnalysisResult
      fun scheduleGuard(config: GuardScanConfig): AppResult<Unit>
      fun vaultUnlock/Lock/List/Save/Delete(...) // Keystore AES-256-GCM + PBKDF2 120k
      fun queryRouterGuide(query: String): List<RouterDefaultEntry>
  }
  ```
- **Inter-Engine Connections:** Observes `wifiSnapshot` & `bleSnapshot` from `M0`; persists `KnownDevice`/`GuardEvent`/`BleSightingHistory` in unified `AppDatabase` (`:core:core-storage`).
- **Permissions & Degraded Fallback:** `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` (trackers), `CAMERA` (IR), `Sensor.TYPE_MAGNETIC_FIELD` (EMF), `POST_NOTIFICATIONS` (Guard alerts, API 33+). Missing magnetometer or camera → `Degraded(HARDWARE_UNAVAILABLE)`. `sweepCameras` enforces RFC1918-only SSRF guard. Vault never exposes secrets to logs/exports/backups.
- **Performance Budget:** Zero-alloc EMF rolling delta (`FloatArray`); IR kernel operates on bounded Y-plane luma; BLE tracker cache capped (`<=256` sightings).
- **R8 Consumer Rules:** `@JsonModel` on `VaultWifiEntry`; `-keep` any serialized Guard DTOs.
- **Harness Live Verification:** Trigger RF audit on live Wi-Fi snapshot, start/stop EMF (confirm µT readout or clean `HARDWARE_UNAVAILABLE`), vault save/unlock/lock round-trip, RFC1918 guard rejects `8.8.8.8/24`.

### M6 — `:engines:engine-export` *(Android Lib + pure JVM `.esx` core)*
- **Public Contract & Flows:**
  ```kotlin
  interface ExportEngine : EngineContract<ExportJobState> {
      val projects: StateFlow<List<LocalSurveyProject>>
      fun refreshProjects()
      suspend fun createEsxProject(planUri: String, name: String, floorName: String): AppResult<LocalSurveyProject>
      suspend fun importEsx(uri: String): AppResult<LocalSurveyProject> // immutable base.esx preserved
      suspend fun openProject(projectId: String): AppResult<OpenedSurveyProject>
      suspend fun renameProject(projectId: String, newName: String): AppResult<Unit>
      suspend fun deleteProject(projectId: String): AppResult<Unit> // atomic hide + cleanup
      fun checkExportPreflight(projectId: String): AppResult<ExportScalePreflight>
      suspend fun exportEsx(projectId: String, destSafUri: String, allowAssumedScale: Boolean): AppResult<ExportSummary>
      suspend fun exportBundle(input: StructuredReportInput, formats: Set<ExportFormat>, safTreeUri: String?): AppResult<StorageExportResult>
      suspend fun verifyBaseEsxIntegrity(projectId: String): AppResult<EsxSourceCompatibility>
      suspend fun addPhotoPin(projectId: String, floorId: String?, srcUri: String?, anchor: PhotoPinAnchor, note: String): AppResult<SitePhotoPin>
  }
  ```
- **Inter-Engine Connections:** Consumes `M4` (`HeatmapGrid`, `GeoAffineTransform`) for PDF/HTML/GeoJSON rendering; reads/writes `:core:core-storage` (`ProjectWorkspaceStore`, `SurveySessionStore`, `AppDatabase`).
- **Permissions & Degraded Fallback:** SAF `content://` URIs with persistable permissions (zero raw external storage permissions). Missing input/output streams or missing payload files return `AppResult.Failure` (never silent partial success). Uncalibrated scale requires explicit per-export consent (never persisted as calibration).
- **Performance Budget:** Bounded ZIP entries/sizes (`EsxArchiveLimits`), streaming copy (`BoundedIO`), floorplan/photo decode downsampled (`<=1536 px`, WebP `<150 KB`), 100% offline HTML/PDF (zero external CDN/fonts).
- **R8 Consumer Rules:** `@JsonModel` on **ALL** `EkahauModels`, `EsxArchiveIO` manifests, `ProjectCatalog`, `ImageInfo`, `SessionSampleRecord`, `SessionSummary`, `SitePhotoPin`.
- **Harness Live Verification:** Create + export generated `.esx` (valid UUIDs, `02 01` big-endian binary track); import fixture `.esx`, append local point, re-export, verify **byte-for-byte identity** of untouched source entries; export offline HTML + PDF + ZIP to SAF.

### M7 — `:engines:engine-ai` *(Android Lib + pure JVM rules/orchestrator)*
- **Public Contract & Flows:**
  ```kotlin
  interface AiEngine : EngineContract<AiEngineState> {
      val chatHistory: StateFlow<List<AiChatMessage>>
      suspend fun runSmartDiagnose(): AppResult<SmartDiagnoseReport> // 4 stages + A-F grades
      fun ask(query: String, config: LlmProviderConfig, anonymize: AnonymizationMode): Flow<AiOrchestratorEvent>
      suspend fun clearHistory()
      fun saveApiKey(backend: LlmBackend, key: String): AppResult<Unit> // Keystore AES-256-GCM
      fun deleteApiKey(backend: LlmBackend)
      fun hasApiKey(backend: LlmBackend): Boolean
  }
  ```
- **Inter-Engine Connections:** Reads telemetry snapshots **exclusively** via `M0` (`EngineBus`) + read-only `AiToolRegistry` (7 tools: `get_wifi_status`, `run_smart_diagnose`, `scan_channels`, `ping_gateway_and_wan`, `get_security_audit`, `get_lan_summary`, `get_latest_survey_stats`). Persists chat messages via `:core:core-storage` (unified `AppDatabase`).
- **Permissions & Degraded Fallback:** `INTERNET` only when `OLLAMA_LOCAL` / `GEMINI_BYOK` / `OPENAI_COMPATIBLE_BYOK` selected. Default `LOCAL_EXPERT_ONLY` runs 100% offline. Unreachable endpoint / HTTP 4xx-5xx / missing API key → automatic fallback summary from `LocalExpertSynthesizer` + explicit status notice. `AiEndpointGuard` blocks link-local/non-HTTPS public/redirect SSRF.
- **Performance Budget:** Tool JSON capped `<=3500 chars/result`, max `4` tool calls/turn, HTTP response capped `<=256 KiB`, connect `8 s` / read `25 s`, offline Smart Diagnose `<150 ms`.
- **R8 Consumer Rules:** Keystore/Gson DTOs annotated with `@JsonModel` (no external AI SDK required).
- **Harness Live Verification:** Run offline `SmartDiagnose` (verify 4 stages + A–F grades); send query in `LOCAL_EXPERT_ONLY` (returns grounded `<telemetry_json>`); test invalid Ollama URL (blocked by `AiEndpointGuard`, zero crash); confirm API key absent from settings JSON export.

---

## Part B — The 11 Isolated Feature Modules (`F1..F10`)

> Every feature module lives in `:features:*`, is wrapped in `SafeFeatureHost` by `:app`, has **ZERO** dependencies on any other `:features:*` module, and instantiates **zero** engines inside `@Composable`.

### F1 — `:features:feature-settings` (Settings, Preflight & Debug Harness Launcher)
- **Connected Engines:** `M0` (`activeSettings`, `preflightReport`), `M3` (ARCore status), `core-system` (`SystemPreflightEngine`, `CrashAndLogManager`), `core-storage` (`MapperSettingsRepository`).
- **Permissions & Edge Cases:** `WRITE_SECURE_SETTINGS` (optional ADB grant), `POST_NOTIFICATIONS`, Developer Mode check. Missing OEM settings intents handled via `safeStartActivity()` + ADB command copy. Mounts previously unmounted `AiSettingsSectionCard` + `ProToolsSettingsSectionCard` + ARCore status card; removes `(stub)` label (`SettingsSectionCards.kt:263`).
- **Linked `MapperSettings` Keys:** All 11 sections (`autoPreflightOnLaunch`, `preferOneClickThrottleDisable`, `warnBatteryOptimization`, `uiTheme`, `appLanguage`, `distanceUnit`, `keepScreenOn`, `logLevel`, `aiBackend`, `aiModelName`, `ollamaBaseUrl`, `aiAnonymizeIdentifiers`, `aiAutoRunTools`, `safTreeUri`, `fileTransferPort`, `vaultLockTimeoutSec`, `sitesCheckIntervalMin`, `snmpDefaultVersion`, `sshDefaultPort`).
- **OSS Libs/Algos (MIT/Apache/BSD):** Keep pure Kotlin `MapperSettingsRepository` (Gson + `@JsonModel`); evaluate optional `androidx.datastore` (Apache-2.0) or `kotlinx.serialization` (Apache-2.0) in later pass.
- **On-Device Acceptance:** Search settings → toggle theme/unit → restart app (persisted) → run 1-click Preflight (throttle disabled or ADB command copied) → export backup JSON (zero API keys/vault passwords inside) → launch debug Engine Harness.

### F2 — `:features:feature-dashboard` (Status Dashboard Simple/Pro)
- **Connected Engines:** `M0` (`wifiSnapshot`, `activeSettings`, `preflightReport`), `M1` (`wifi` PHY/link metrics), `M2` (`unifiEnrichments`).
- **Permissions & Edge Cases:** `ACCESS_FINE_LOCATION` / `ACCESS_WIFI_STATE`. Wi-Fi OFF / airplane mode / captive portal → clean offline card with `RemediationAction` (zero blank screen or `NPE`).
- **Linked `MapperSettings` Keys:** `dashboardMode`, `pinnedQuickActions`, `uiTheme`, `distanceUnit`, `keepScreenOn`.
- **OSS Libs/Algos:** Pure Compose M3 (`androidx.compose.material3`, Apache-2.0); zero extra deps.
- **On-Device Acceptance:** Toggle `SIMPLE ↔ PRO`, pin/reorder quick actions, turn Wi-Fi OFF/ON → Router Stability % updates smoothly with zero crash.

### F3 — `:features:feature-analyzer` (RF Analyzer: Wi-Fi / Spectrum / Cellular / BLE)
- **Connected Engines:** `M0`, `M1` (`wifi`, `cellular`, `ble`, `channelRatings`), `M5` (`rfAudit`), `M2` (`unifiEnrichments`).
- **Permissions & Edge Cases:** `ACCESS_FINE_LOCATION`, `READ_PHONE_STATE`, `BLUETOOTH_SCAN`/`CONNECT`, `SYSTEM_ALERT_WINDOW` (opt-in `FloatingRfHudService`, OFF by default). No SIM / BT OFF / denied perms → per-tab `Degraded` card. Replaces legacy `AndroidView(SpectrumChannelView)` with pure Compose `SpectrumChannelCanvas`. Mounts `CellularDetailPanel`, `SecurityAuditCard`, `ChannelStarBadgesRow`.
- **Linked `MapperSettings` Keys:** `scanIntervalMs`, `enabledBands`, `ssidFilter`, `bssidFilter`, `minRssiDbm`, `spectrumGraphHz`, `resolveOuiVendors`, `enableGsm`, `cellularPollIntervalMs`, `includeNeighborCells`, `enableBleScan`, `bleScanMode`, `bleMinRssiDbm`, `enableFloatingHud`, `floatingHudOpacity`, `floatingHudFields`.
- **OSS Libs/Algos:** `app.netmonster:core:1.3.0` (Apache-2.0, already integrated).
- **On-Device Acceptance:** Switch all 4 tabs (`Wi-Fi`, `Spectre 2.4/5/6G`, `Cellulaire` w/ CA/eNB/gNB, `BLE`), toggle BT/Location OFF → inline `Degraded` card; enable opt-in Floating HUD pill, drag, close with `X`.

### F4 — `:features:feature-net-diag` (Ping, Traceroute, DNS/RDAP, Ethernet, Sites Monitor, Data Usage, Automations)
- **Connected Engines:** `M2` (`ping`, `traceroute`, `queryDnsRdap`, `ethernetState`, `sitesMonitor`, `dataUsage`, `automations`), `M0` (`activeSettings`).
- **Permissions & Edge Cases:** `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `PACKAGE_USAGE_STATS` (Settings intent wrapped in `safeStartActivity()` — fixes v3.0.1 crash!), `POST_NOTIFICATIONS` (API 33+). No USB Ethernet adapter → clean empty state; offline DNS/RDAP timeout → typed `AppResult.Failure`.
- **Linked `MapperSettings` Keys:** `customDnsServer`, `sitesCheckIntervalMin`, `lanTimeoutMs`.
- **OSS Libs/Algos:** Keep existing pure-Kotlin UDP/TCP DNS + HTTPS RDAP + Ethernet probes. Optional evaluation: `dnsjava` (BSD-3-Clause) only if DNSSEC/extra RR types needed later.
- **On-Device Acceptance:** Run Ping + Traceroute to gateway & `1.1.1.1`, DNS `A/AAAA/PTR` + RDAP query, open Data Usage without permission (opens settings safely, zero crash), plug USB Ethernet (or confirm absent state), add 1 Sites Monitor check & 1 Automation task.

### F5 — `:features:feature-speedtest` (WAN Speedtest & LAN `iperf3`)
- **Connected Engines:** `M2` (`runSpeedtest`), `M0` (`wifiSnapshot`, `activeSettings`), `:core:core-storage` (speedtest SQLite history).
- **Permissions & Edge Cases:** `INTERNET`, `ACCESS_NETWORK_STATE`. Missing/unreachable `iperf3` server or native binary exit != 0 → clean inline error. Cancel mid-test kills `iperf3` subprocess cleanly (zero zombie process).
- **Linked `MapperSettings` Keys:** `speedtestUrl`, `iperf3Host`, `iperf3Port`, `iperf3DurationSec`, `iperf3Streams`.
- **OSS Libs/Algos:** Preserved `libiperf3_exec.so` (BSD-3-Clause, `useLegacyPackaging=true`, verify 16 KB alignment on API 35+).
- **On-Device Acceptance:** Run WAN test + local `iperf3 -s` test → throughput/jitter plotted, saved to SQLite history, cancel mid-run leaves zero stray processes.

### F6 — `:features:feature-lan-discovery` (Deep Scanner 44 Types, Port Scan, UPnP/mDNS, NetBIOS/LLMNR, IP Geo, MAC/OUI, Topology 2D/3D, Network Guard)
- **Connected Engines:** `M2` (`scanLan`, `scanPorts`, `unifiEnrichments`), `M5` (`guardEvents`, `scheduleGuard`), `core-storage` (`OuiLookupRepository`, unified `AppDatabase`).
- **Permissions & Edge Cases:** `INTERNET`, `ACCESS_WIFI_STATE`, `POST_NOTIFICATIONS` (Guard, API 33+). Invalid CIDR or non-Wi-Fi mobile-only connection → validation error (no crash). Cancel scan stops sockets immediately. WorkManager Guard runs safely with `SecurityException` catch.
- **Linked `MapperSettings` Keys:** `lanCidr`, `lanTimeoutMs`, `lanConcurrency`, `lanProtocols`, `lanTcpPorts`, `snmpEnabled`, `snmpCommunity`, `enableIpv6Discovery`, `enableBannerGrab`, `resolveOuiVendors`, `guardEnabled`, `guardIntervalHours`, `guardNotifyUnknown`, `guardNotifyOffline`.
- **OSS Libs/Algos:** Keep existing pure-Kotlin `LanDiscoveryEngine` + `DeviceClassifierEngine` (44 types) + `Topology3DCanvas`. Optional evaluation: `jmdns` (Apache-2.0) if mDNS coverage gaps arise.
- **On-Device Acceptance:** Scan active `/24` → hosts classified into 9 categories, open host sheet → 3-state Port Scan (`OPEN/CLOSED/FILTERED`), toggle `Topology 2D/3D`, tap host → route to SSH/SNMP via `:app` callback, enable Network Guard & inspect event log.

### F7a — `:features:feature-mapper` (Live AR/VIO/PDR RF Mapper, Diff, AP-on-a-Stick, Predictive Sim, Photo Pins, Roaming MOS, Export Bundle)
- **Connected Engines:** `M3` (`TrackingEngine`), `M1` (`wifi`, `cellular`, `roaming`), `M4` (`SpatialRfEngine`), `M6` (`exportBundle`, `addPhotoPin`, `projects`). **Fixes v3.0.1 gap:** all 12 previously no-op `MapperScreen` callbacks wired to `MapperViewModel`.
- **Permissions & Edge Cases:** `CAMERA`, `ACCESS_FINE_LOCATION`, `ACTIVITY_RECOGNITION`, Location ON. Missing ARCore / Play Store → silent fallback to Native VIO → PDR (zero forced Play prompt). Low light / low texture → automatic PDR handoff. CameraX `Preview + ImageAnalysis` bound in ONE coordinator (no HAL contention). All `!!` and MainThread GL blocks eliminated.
- **Linked `MapperSettings` Keys:** `trackingMode`, `vioResolution`, `vioTargetFps`, `stepLengthCm`, `antiMetalGyroOnly`, `gpsMaxAccuracyM`, `affineRmseToleranceM`, `deadzoneThresholdDbm`, `heatmapMinDbm`, `heatmapMaxDbm`, `heatmapPalette`, `idwCellSizeM`, `idwPowerP`, `idwMaskRadiusM`, `pathLossExponentN`, `referenceTxPowerDbm`, `apClusterRadiusM`, `etsiPowerEnforcement`, `defaultWallAttenuationDb`, `targetCoverageDbm`, `customApProfilesJson`, `roamDeltaDbm`, `roamHoldSec`, `roamStressProbeHz`, `roamMosAlertThreshold`, `roamAlertSound`, `roamAlertVibrate`, `photoMaxWidthPx`, `photoWebpQuality`, `enabledExportFormats`, `exportHeatmapCellSizeM`, `exportIncludeRawSamples`, `pdfCompanyHeader`, `pdfIncludePhotos`, `pdfIncludeRawTables`, `poeHeadroomPercent`, `safTreeUri`, `undoStackMaxSize`.
- **OSS Libs/Algos:** `com.google.ar:core:1.48.0` (Apache-2.0, optional), CameraX `1.4.2` (Apache-2.0), pure JVM `OpticalFlowKernel` & `IdwHeatmapEngine` & `WallAttenuationEngine` (COST-231).
- **On-Device Acceptance:** Walk 15 m in `ARCore` → `VIO` → `PDR` modes, Pause/Resume, Undo/Remeasure, drop 1 WebP Photo Pin, enable 5 Hz Roaming MOS, open `PredictiveSimSheet` (place virtual `U7-LR` + `BETON` wall), run `Diff Avant/Après`, merge 2 AP-on-a-Stick scans, export HTML+PDF+ZIP bundle to SAF.

### F7b — `:features:feature-projects-esx` (Multi-Floor `.esx` Project Hub)
- **Connected Engines:** `M6` (`projects`, `createEsxProject`, `importEsx`, `openProject`, `renameProject`, `deleteProject`, `checkExportPreflight`, `exportEsx`, `verifyBaseEsxIntegrity`). Cleanly separated from `F7a` (hands off active project via `:app` navigation callback).
- **Permissions & Edge Cases:** SAF `OpenDocument` / `CreateDocument` only. Malformed/truncated `.esx` ZIP → rejected transactionally without corrupting loaded project. Uncalibrated floor scale → explicit per-export consent dialog (0.025 remains calibrated). Deletion requires explicit confirmation + atomic hide.
- **Linked `MapperSettings` Keys:** `safTreeUri`, `filenameTemplate`, `sessionRetentionDays`.
- **OSS Libs/Algos:** Preserved internal MIT/Apache `.esx` stack (`EsxArchiveIO`, `EsxArchiveOverlayWriter`, `GeneratedEsxArchiveWriter`, `EsxProjectImporter`, `EsxReportValidator`, `BinaryDataSerializer`).
- **On-Device Acceptance:** Create 1 new multi-floor project from floorplan image, import 1 `.esx` fixture (verify `base.esx` intact), add note/point in `F7a`, re-export `.esx` via SAF, confirm untouched entries byte-identical, rename & delete disposable test project.

### F8 — `:features:feature-sysadmin-tools` (Tools Hub 24-Catalog, SSH, SNMP, WoL, LAN Transfer, VLSM/PoE/RF Calcs, Wi-Fi QR, Vault, Router Guide, PCAPdroid)
- **Connected Engines:** `M2` (`openSsh`, `snmpQuery`, `sendWol`, `startTransferServer`, `calculators`, `buildPcapIntent`), `M5` (`vault`, `queryRouterGuide`), `M0` (`wifiSnapshot`, `activeSettings`).
- **Permissions & Edge Cases:** `INTERNET`, `CAMERA` (QR scan only). SSH host key mismatch → explicit SHA-256 prompt (never blind accept). LAN HTTP Transfer refuses `0.0.0.0`/cellular-only and locks out after 5 wrong PINs; caps uploads at `100 MiB` with anti-traversal. Vault auto-locks on `vaultLockTimeoutSec`. PCAPdroid missing → friendly fallback card (zero crash).
- **Linked `MapperSettings` Keys:** `fileTransferPort`, `fileTransferRequirePin`, `vaultLockTimeoutSec`, `snmpDefaultVersion`, `snmpCommunity`, `sshDefaultPort`, `poeHeadroomPercent`, `enablePcapDroidBridge`.
- **OSS Libs/Algos:** `com.github.mwiede:jsch:0.2.25` (BSD-3-Clause, active). Optional evaluation: `com.google.zxing:core` (Apache-2.0) to replace/augment inline QR matrix/decode. **PCAPdroid strictly Intent + SAF (zero GPL code).**
- **On-Device Acceptance:** Search Tools Hub (all 24 destinations launch via typed routes), connect SSH (pin SHA-256), run SNMP GET, calculate VLSM IPv4/v6 + PoE + Fresnel, generate & scan Wi-Fi QR, start LAN HTTP Transfer (verify PIN prompt + active Wi-Fi IP), store/retrieve/delete secret in Vault, filter Router Guide (55+ models).

### F9 — `:features:feature-privacy-shield` (5 Tabs + RF Security Audit)
- **Connected Engines:** `M5` (`bleTrackers`, `emfReading`, `irAnalysis`, `sweepCameras`, `rfAudit`), `M1` (`wifi`, `ble`).
- **Permissions & Edge Cases:** `BLUETOOTH_SCAN`/`CONNECT`, `CAMERA` (IR tab), `Sensor.TYPE_MAGNETIC_FIELD` (EMF tab), `INTERNET` (RFC1918 camera sweep). Fixes unchecked `!!` at `PrivacyShieldScreen.kt:364`. Denied perm or absent magnetometer → tab-local `Degraded` recovery card.
- **Linked `MapperSettings` Keys:** `bleTrackerAlertThreshold`, `radarHapticsEnabled`, `radarAudioEnabled`, `emfBaselineMicroTesla`, `emfAlertDeltaUt`, `authorizedSsidsAndOuis`, `leakageThresholdDbm`.
- **OSS Libs/Algos:** Pure Kotlin parsers (`BleTrackerDetectorEngine`, `EmfAndIrEngine`, `WifiSecurityAuditor`).
- **On-Device Acceptance:** Open all 5 tabs (`Caméras`, `Trackers BLE`, `Radar`, `EMF`, `IR`) + `Audit Sécurité RF`; deny `CAMERA` on IR tab (other 4 tabs keep running); move magnet near phone (EMF delta triggers alert).

### F10 — `:features:feature-ai-assistant` (Smart Diagnose A–F & PingLynx Hybrid AI)
- **Connected Engines:** `M7` (`runSmartDiagnose`, `ask`, `chatHistory`, `saveApiKey`/`deleteApiKey`), `M0` (live telemetry snapshots). **Fixes v3.0.1 leak:** real lifecycle-scoped `PingLynxAiViewModel` (no `remember(context) {}` inside `AppShell.kt`).
- **Permissions & Edge Cases:** `INTERNET` only for Ollama/BYOK modes. Offline default `LOCAL_EXPERT_ONLY` works with airplane mode ON. Cloud timeout / HTTP 401 / missing Keystore key → clean message + offline expert fallback. Strict anonymizer (`NONE|MASK_MAC_AND_IP|STRICT_CLOUD`) enforced before cloud egress.
- **Linked `MapperSettings` Keys:** `aiBackend`, `aiModelName`, `ollamaBaseUrl`, `aiAnonymizeIdentifiers`, `aiAutoRunTools`.
- **OSS Libs/Algos:** Keep lightweight `HttpURLConnection` + Gson `LlmProviderClient` (zero bloated SDKs, zero GMS).
- **On-Device Acceptance:** Airplane mode → run `Smart Diagnose` (4 stages + A–F grades + export `.md`) → ask AI question in `LOCAL_EXPERT_ONLY` → rotate screen (chat history persists from SQLite) → verify API key never appears in logs/exports.

---

## Part C — Existing Asset Reuse Map (`v3.0.1` → `v4.0`)

| v3.0.1 Path / Asset | v4.0 Target Module | Action / Migration Note |
| :--- | :--- | :--- |
| `core/flags/FeatureFlags.kt`, `core/dispatchers/DispatcherProvider.kt`, `core/result/AppResult.kt`, `JsonModel.kt`, `ScanData.kt`, `SurveyRuntimeSources.kt`, `FloorScalePolicy.kt` | `:core:core-model` | Move as pure JVM; add `EngineContract`, `EngineState`, `runSafe`, `RemediationAction`; apply `@JsonModel` to all persisted DTOs. |
| `core/diagnostics/CrashAndLogManager.kt`, `AppCacheMaintenance.kt`, `NoteImageMetadataReader.kt`, `ImageCoordinateMapper.kt`, `LegacyFloorCoordinates.kt`, `FloorPlanImage.kt`, `mapper/engine/SystemPreflightEngine.kt`, `WiProberApplication.kt` | `:core:core-system` | Add `SafeCoroutineScope`, `PermissionAndToggleGate`, `safeStartActivity()`; keep `WiProberApplication` thin in `:app`. |
| `data/db/{AppDatabase,EntitiesAndDaos,NetworkGuardEntities,SiteProjectEntities}.kt`, `core/oui/OuiLookupRepository.kt`, `mapper/engine/MapperSettings.kt`, `mapper/engine/MapperSettingsRepository.kt`, `mapper/engine/SurveySessionStore.kt`, `ProjectRepository.kt` (split!) | `:core:core-storage` | Unify all tables into `AppDatabase` v3+ additive migrations (no runtime DDL); split `ProjectRepository.kt` (`1132L`) into `ProjectWorkspaceStore` + `ProjectMigrationStore`; keep single `OuiLookupRepository`. |
| `ui/theme/PingLynxTheme.kt`, `ui/components/SpectrumChannelCanvas.kt` | `:core:core-ui` | Add `SafeFeatureHost`; convert `SpectrumChannelView` to pure Compose `SpectrumChannelCanvas`. |
| *(new)* | `M0 :engines:engine-bus` | New pure-JVM `EngineBus` + `EngineEvent` contracts. |
| `mapper/engine/radio/{WifiStatusAndSpectrumEngine,CellularEngine,BleScannerEngine}.kt`, `mapper/engine/RadioSnapshotEngine.kt`, `engine/radio/ChannelRatingEngine.kt`, `engine/roaming/RoamingStressEngine.kt`, `mapper/engine/RoamingAdvisorEngine.kt`, `WifiIeDecoder.kt`, `WifiTechnologyMapper.kt` | `M1 :engines:engine-radio` | Consolidate duplicate Wi-Fi readers into single `RadioEngine`; add `consumer-rules.pro` for NetMonster. |
| `engine/network/*` (7 files, split `DnsRdapEngine.kt` `501L`), `Ethernet{Diagnostics,Hardware,Sockets}.kt` (fix `!!`), `IperfCommand.kt`, `engine/tools/{SshTelnetClientEngine,SnmpMibBrowserEngine,SysadminCalculators,WifiFileTransferServer,AutomationTaskWorker,SitesMonitorAndDataUsageEngine}.kt`, `engine/integrations/{UnifiLocalClient,PcapDroidBridge}.kt` | `M2 :engines:engine-network` | Wrap in `NetworkEngine`; fix unguarded `startActivity` & `!!`; add JSch/SNMP4J `consumer-rules.pro`. |
| `mapper/engine/tracking/{TrackingOrchestrator,TrackingTypes,ArCoreOptionalProvider,NativeVioProvider,PdrProvider}.kt` | `M3 :engines:engine-tracking` | Unify CameraX `Preview+ImageAnalysis`; make ARCore EGL close async off MainThread; add ARCore `consumer-rules.pro`. |
| `mapper/engine/{IdwHeatmapEngine,GeoAffineTransform,ApLocatorEngine}.kt`, `engine/mapper/ApOnStickMerger.kt`, `engine/predictive/{ApCatalog,WallAttenuationEngine}.kt` | `M4 :engines:engine-spatial-rf` | Pure JVM `FloatArray` kernels; zero Android imports. |
| `engine/security/WifiSecurityAuditor.kt`, `engine/privacy/{BleTrackerDetectorEngine,EmfAndIrEngine}.kt`, `engine/guard/NetworkGuardWorker.kt`, `engine/tools/VaultAndRouterGuideEngine.kt` | `M5 :engines:engine-security` | Wrap in `SecurityEngine`; split `EmfAndIrEngine` (`495L`) if needed; preserve Keystore AES-256-GCM vault. |
| `EkahauModels.kt`, `EkahauReportBuilder.kt`, `EsxArchiveIO.kt`, `EsxArchiveOverlayWriter.kt`, `EsxExportService.kt`, `EsxIdFactory.kt`, `EsxImportService.kt`, `EsxProjectImporter.kt`, `EsxReportValidator.kt`, `GeneratedEsxArchiveWriter.kt`, `BinaryDataSerializer.kt`, `BinaryTrackReader.kt`, `BoundedIO.kt`, `JsonFileIO.kt`, `mapper/engine/{StorageExportManager,InteractiveMapExporter,StructuredReportExporter}.kt`, `engine/export/AuditPdfExporter.kt`, `engine/mapper/PhotoPinManager.kt` | `M6 :engines:engine-export` | Preserve immutable `base.esx` overlay & generated `.esx` codecs untouched; annotate all DTOs `@JsonModel`; keep `consumer-rules.pro`. |
| `engine/ai/{SmartDiagnoseEngine,AiToolRegistry,LlmProviderClient,PingLynxAiOrchestrator}.kt` | `M7 :engines:engine-ai` | Rewire `AiToolRegistry` to read snapshots from `M0` `EngineBus`. |
| `ui/features/settings/{ComposeSettingsAndTools,SettingsSectionCards}.kt`, `mapper/ui/MapperSettingsViewModel.kt` | `F1 :features:feature-settings` | Mount `AiSettingsSectionCard` + `ProToolsSettingsSectionCard` + ARCore card; drop `(stub)` label. |
| `ui/features/dashboard/{StatusDashboardScreen,StatusDashboardViewModel}.kt` | `F2 :features:feature-dashboard` | Bind to `M0`/`M1`/`M2`. |
| `ui/features/analyzer/{AnalyzerViewModel,CellularDetailPanel,SecurityAuditCard}.kt`, `ui/overlay/FloatingRfHudService.kt` | `F3 :features:feature-analyzer` | Mount `CellularDetailPanel` & `SecurityAuditCard`; sync `FloatingRfHudService`. |
| `ui/features/tools/{NetworkDiagToolScreens,SitesAndAutomationsScreens}.kt` (diag slice) | `F4 :features:feature-net-diag` | Split from monolithic tool screens; fix `startActivity` guard. |
| Speedtest sheet slice from `ComposeSettingsAndTools.kt` | `F5 :features:feature-speedtest` | Dedicated WAN + `iperf3` feature module. |
| `ui/features/discovery/{DiscoveryViewModel,Topology3DCanvas}.kt`, `ui/features/guard/NetworkGuardScreen.kt`, `DiscoveryAndSecurityToolScreens.kt` (discovery slice) | `F6 :features:feature-lan-discovery` | Scoped `ViewModel`; zero `remember { Engine() }`. |
| `ui/features/mapper/{MapperViewModel,MapperScreen,MapperOverlays,PredictiveSimSheet,ExportBundleSheet}.kt` | `F7a :features:feature-mapper` | Split `MapperViewModel.kt` (`517L`); wire all 12 missing callbacks; remove `LocalViewModelStoreOwner` lookup. |
| `ui/features/projects/{EsxProjectsScreen,EsxProjectsViewModel}.kt` | `F7b :features:feature-projects-esx` | Isolated `.esx` hub; routes to `F7a` via `:app`. |
| `ui/features/tools/{ToolsHubScreen,ToolRouteHost,SshTerminalScreen,SnmpMibScreen,VaultAndTransferScreens,QrWifiDialog}.kt` | `F8 :features:feature-sysadmin-tools` | Scoped `ViewModel` per interactive tool; zero `remember { Engine() }`. |
| `ui/features/privacy/{PrivacyShieldScreen,ProximityRadarCanvas}.kt`, `DiscoveryAndSecurityToolScreens.kt` (RF security slice) | `F9 :features:feature-privacy-shield` | Fix `!!` at line `364`; guard CameraX IR & EMF tabs independently. |
| `ui/features/ai/{SmartDiagnoseScreen,PingLynxAiScreen,PingLynxAiViewModel}.kt` | `F10 :features:feature-ai-assistant` | Real lifecycle-scoped `ViewModel` (removed from `AppShell.kt`). |
| `MainActivity.kt` (`<=180L`), `jniLibs/*/libiperf3_exec.so`, `assets/*`, `res/mipmap*`, `ic_pinglynx_*`, `AndroidManifest.xml`, `51` unit + `13` instrumented tests | `:app` (+ module `src/test/`) | Thin shell `AppNavHost` + DI wiring + debug-only Engine Harness. Move unit tests alongside owning modules. |
| `AppShell.kt` (`612L`), `MainViewModel.kt`, `WifiMonitor*.kt` (8), `WifiScanner.kt`, `WifiScanOperation.kt`, `WifiEventJournal.kt`, `WifiNetworkDetailsText.kt`, `MacVendorRegistry.kt`, `IperfViewModel.kt`, `EthernetViewModel.kt`, `EthernetText.kt`, `ArSlamTracker.kt`, `PositioningEngine.kt`, `SurveyForegroundService.kt`, legacy `SurveyControlsPresenter.kt` / `SurveyScreenState.kt` / `SurveySummary.kt` | **DROP / REPLACE** | Dead, duplicated, or coupled v1/v3 monoliths replaced by `M0..M7`, `F1..F10`, and thin `:app`. |
