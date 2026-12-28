# PingLynx v4.0 — Central Architecture & Engineering Guide

> **Target:** `v4.0` | **App ID:** `io.pinglynx.app` | **SDK:** `minSdk = 30`, `targetSdk = 36` (Android 11–17 ready) | **Stack:** Kotlin `2.2.10`, AGP `9.3.1`, Compose BOM `2025.05.00`, zero GMS
> **Language Strategy (Option B):** 100% Kotlin Gradle multi-modules — pure JVM Kotlin (`FloatArray`/`ByteArray` hot-loops) for math, protocol, bus, and `.esx` core; Android Library modules for OS/hardware/UI; preserved C native `libiperf3_exec.so`.

---

## 1. Forensic Audit Findings & v3.0.1 Crash Root Causes

> **Logcat note:** `.agent/real_crashes.txt` recorded `(Aucun appareil ADB connecté lors de la collecte)`. All crash vectors below come from a static forensic audit of all **149** main Kotlin files (`42,062 LOC`), **51** unit / **13** instrumented tests, `AndroidManifest.xml`, `proguard-rules.pro`, `app/build.gradle.kts`, and `graphify-out/GRAPH_REPORT.md` (`5,672n / 15,362e / 239c`, `0` import cycles).

### Root Causes & Mandatory v4.0 Fixes

1. **R8 Gson Deserialization Stripping (CRITICAL — Release APK)**
   - `app/proguard-rules.pro` keeps only `@com.example.wiprober.JsonModel`, yet 15 Gson-deserialized models lack it: `MapperSettings`, `SessionSampleRecord`, `SessionSummary`, `RfSample`, `WifiObservation`, `CellObservation`, `GeoAnchor`, `EstimatedApLocation`, `UnifiCredentials`, `SitePhotoPin`, `SshProfileMeta`, `SshProfileSecret`, `VaultWifiEntry`, `ProjectCatalog`, `ImageInfo`. Under `isMinifyEnabled = true`, R8 renames fields and strips constructors, causing silent null-field NPEs or corrupted settings/vault/sessions.
   - **v4.0 Fix:** Per-module `consumer-rules.pro` + mandatory `@JsonModel` (or `kotlinx.serialization`) on every persisted/wire DTO + `-Pr8Validation` smoke gate.

2. **Zero `CoroutineExceptionHandler` & Zero Compose Error Boundary**
   - `0` `CoroutineExceptionHandler` declarations exist across 149 files, alongside `41` unguarded `scope.launch {}` blocks (`AppShell.kt`, `NetworkGuardScreen.kt`, `PrivacyShieldScreen.kt`, `NetworkDiagToolScreens.kt`, `DiscoveryAndSecurityToolScreens.kt`, `SitesAndAutomationsScreens.kt`, `SnmpMibScreen.kt`, `SshTerminalScreen.kt`). Any uncaught `SecurityException`, `IOException`, `SQLiteException`, or `OutOfMemoryError` terminates the app process.
   - **v4.0 Fix:** `SafeCoroutineScope` (`SupervisorJob + CoroutineExceptionHandler`) + `SafeFeatureHost` recoverable M3 UI boundary (Section 3).

3. **Unguarded Intents, Null Assertions (`!!`), & Permission Races**
   - `SitesAndAutomationsScreens.kt:64,118` invokes `ctx.startActivity(usageEngine.buildUsageAccessSettingsIntent())` without `runCatching` (`ActivityNotFoundException` on OEM/Go/TV ROMs).
   - 5 unchecked `!!` operators (`EthernetDiagnostics.kt:110`, `EthernetHardware.kt:153`, `EthernetSockets.kt:73,135`, `PrivacyShieldScreen.kt:364`) risk `NullPointerException`.
   - 13 `@SuppressLint("MissingPermission")` sites exist (`PositioningEngine.kt:195` lacks nearby permission/`SecurityException` guard; `MainActivity.kt:132` permanently observes `bleEngine` on `STARTED`).
   - **v4.0 Fix:** Mandatory `PermissionAndToggleGate` + `safeStartActivity()` + zero `!!` detekt/lint rule + on-demand engine subscriptions.

4. **Camera HAL Contention, MainThread GL Shutdown Block, & Dual Tracking Stacks**
   - Two competing tracking stacks exist: active `TrackingOrchestrator` (`ArCoreOptionalProvider` + `NativeVioProvider` + `PdrProvider`) vs orphaned reflection-only `ArSlamTracker` (no headless EGL -> `MissingGlContextException`) + `PositioningEngine` inside orphaned `SurveyForegroundService`.
   - `MapperScreen.kt` binds CameraX `Preview` while `NativeVioProvider` independently binds `ImageAnalysis` on the same `LifecycleOwner`, racing ARCore's native Camera2 ownership on `LEGACY`/`LIMITED` HAL devices.
   - `ArCoreSdkBridge.closeSession()` blocks caller thread up to `3.0s` (`future.get(2500ms) + awaitTermination(500ms)`), invoked from `MapperViewModel.onCleared()` on MainThread (ANR risk).
   - **v4.0 Fix:** Drop `ArSlamTracker`, `PositioningEngine`, and `SurveyForegroundService`; use one CameraX session coordinator (`Preview + ImageAnalysis` bound together, mutually exclusive with ARCore); run GL teardown asynchronously off MainThread.

5. **Compose Lifecycle Leaks & God-Composable Coupling**
   - `AppShell.kt` (`612L`, 65+ params) creates `SmartDiagnoseEngine`, `NetToolsEngine`, `AndroidKeystoreAiApiKeyStore`, `PingLynxAiOrchestrator`, and `PingLynxAiViewModel` inside `remember(context) {}` (leaks/resets on rotation, never calls `onCleared()`).
   - 6 tool screens construct live engines inside `remember {}` (`ComposeSettingsAndTools`, `DiscoveryAndSecurityToolScreens`, `NetworkDiagToolScreens`, `SshTerminalScreen`).
   - `MapperScreen.kt:107` reads `LocalViewModelStoreOwner` directly; `AppShell.kt:299` leaves 12 `MapperScreen` callbacks defaulting to no-op `{}`.
   - **v4.0 Fix:** Delete `AppShell.kt`; each feature brick owns a scoped `ViewModel` consuming `EngineBus`; zero engine instantiation inside `@Composable`.

6. **Ad-Hoc SQLite DDL Outside Schema Migrations**
   - `AppDatabase.kt` remains at `DB_VERSION = 2` while `NetworkGuardEntities` (`TARGET_DB_VERSION = 3`), `AutomationTaskWorker`, `SitesMonitorAndDataUsageEngine`, and `PingLynxAiViewModel` execute ad-hoc `CREATE TABLE IF NOT EXISTS` at runtime — risking schema drift and concurrent WAL DDL contention with WorkManager.
   - **v4.0 Fix:** Single unified additive schema registry in `:core:core-storage` (`AppDatabase` v3+) executed strictly inside `onCreate`/`onUpgrade`.

7. **Monoliths (`>500L`) & Unmounted / Orphaned Code Bloat**
   - 4 files exceed the `500L` hard cap: `ProjectRepository.kt` (`1132L`), `AppShell.kt` (`612L`), `MapperViewModel.kt` (`517L`), `DnsRdapEngine.kt` (`501L`).
   - `23/149` files are unreachable from Manifest/Worker entrypoints, plus unmounted `PredictiveSimSheet`, `(stub)` label in `SettingsSectionCards.kt:263`, and legacy `AndroidView(SpectrumChannelView)` in `AppShell.kt:488`.
   - **v4.0 Fix:** Drop dead WiProber v1 files and obsolete tracking stack; split all `>350L` files; mount every active feature brick via typed routes.

8. **Duplicate Radio & OUI Readers**
   - 4 overlapping Wi-Fi readers (`WifiScanner`, `WifiMonitorSource`, `RadioSnapshotEngine`, `WifiStatusAndSpectrumEngine`) and 2 OUI tables (`MacVendorRegistry`, `OuiLookupRepository`).
   - **v4.0 Fix:** Single `engine-radio` snapshot owner + single `OuiLookupRepository` in `:core:core-storage`.

### Codebase Disposition Summary

| Disposition | Count / Scope | Key Assets & Files | Target |
| :--- | :--- | :--- | :--- |
| **KEEP AS-IS** | JNI, assets, icon, valid tests, core ESX codecs | `jniLibs/*/libiperf3_exec.so`, `assets/*` (incl. `oui_compact.tsv`, `report_template.html`, Ekahau JSON payloads), `ic_pinglynx_*`, `BinaryDataSerializer`, `BinaryTrackReader`, `BoundedIO`, `EkahauModels`, `EkahauReportBuilder`, `EsxArchiveIO`, `EsxArchiveOverlayWriter`, `EsxIdFactory`, `EsxProjectImporter`, `EsxReportValidator`, `GeneratedEsxArchiveWriter`, `FloorScalePolicy`, `JsonFileIO`, `JsonModel`, `IperfCommand`, 51 unit / 13 instrumented tests | `:app` (JNI/assets/icon), `:core:core-model`, `:engines:engine-export` |
| **REFACTOR INTO MODULE** | ~108 active `.kt` files | `core/*` -> `:core:*`; `engine/radio`, `WifiIeDecoder`, `WifiTechnologyMapper`, `engine/roaming` -> `M1`; `engine/network`, `Ethernet*`, `engine/tools` (non-vault), `engine/integrations` -> `M2`; `mapper/engine/tracking/*` -> `M3`; `IdwHeatmapEngine`, `GeoAffineTransform`, `ApLocatorEngine`, `ApOnStickMerger`, `ApCatalog`, `WallAttenuationEngine` -> `M4`; `WifiSecurityAuditor`, `BleTrackerDetectorEngine`, `EmfAndIrEngine`, `NetworkGuardWorker`, `VaultAndRouterGuideEngine` -> `M5`; `ProjectRepository` (split), `Esx*Service`, `StorageExportManager`, `InteractiveMapExporter`, `StructuredReportExporter`, `AuditPdfExporter`, `PhotoPinManager` -> `M6`; `engine/ai/*` -> `M7`; `ui/features/*` -> `F1..F10` | See Section 2 |
| **REPLACE / DROP** | ~21 dead / legacy / coupled files | `AppShell.kt` (612L), `MainViewModel.kt`, `WifiMonitor*.kt` (8 files), `WifiScanner.kt`, `WifiScanOperation.kt`, `WifiEventJournal.kt`, `WifiNetworkDetailsText.kt`, `MacVendorRegistry.kt`, `IperfViewModel.kt`, `EthernetViewModel.kt`, `EthernetText.kt`, `ArSlamTracker.kt`, `PositioningEngine.kt`, `SurveyForegroundService.kt`, legacy `SurveyControlsPresenter.kt` / `SurveyScreenState.kt` / `SurveySummary.kt`, legacy `AndroidView(SpectrumChannelView)` | Replaced by `M0..M7` + `F1..F10` + thin `:app` |

---

## 2. Gradle Multi-Module Tree & Strict Dependency Matrix

```text
PingLynx/
├── app/                          # Thin shell: MainActivity (<=180L), AppNavHost, DI wiring, Manifest, jniLibs, assets, icons
├── core/
│   ├── core-model/               # PURE JVM — DTOs, AppResult, EngineContract, EngineState, DispatcherProvider, FeatureFlags, @JsonModel, RfBand
│   ├── core-system/              # Android Lib — CrashAndLogManager, SafeCoroutineScope, PermissionAndToggleGate, SystemPreflightEngine, AppCacheMaintenance
│   ├── core-storage/             # Android Lib — Unified AppDatabase (SQLite WAL v3+), MapperSettingsRepository, SurveySessionStore, OuiLookupRepository, ProjectWorkspaceStore
│   └── core-ui/                  # Android Lib — PingLynxTheme (M3 + RfColorRamp), SafeFeatureHost, SpectrumChannelCanvas (Compose), shared HUD/cards
├── engines/
│   ├── engine-bus/               # M0 · PURE JVM — EngineBus StateFlow/SharedFlow hub & cross-engine telemetry/event contracts
│   ├── engine-radio/             # M1 · Android Lib (+ pure JVM decoders) — Wi-Fi/Spectrum, Cellular (NetMonster+fallback), BLE, IE decoder, ChannelRating, RoamingStress/Advisor
│   ├── engine-network/           # M2 · Android Lib (+ pure JVM protocols) — LAN discovery/classifier, PortScanner, Ping/Trace/WoL, DNS/RDAP, Speedtest+iperf3, Ethernet, SSH, SNMP, Calculators, LAN Transfer, SitesMonitor, Automations, UniFi, PCAPdroid bridge
│   ├── engine-tracking/          # M3 · Android Lib (+ pure JVM kernels) — TrackingOrchestrator, ArCoreOptionalProvider (headless EGL, async close), NativeVioProvider (OpticalFlowKernel), PdrProvider (PdrReducer), CameraX mutex
│   ├── engine-spatial-rf/        # M4 · PURE JVM (zero Android imports, FloatArray) — IdwHeatmapEngine, GeoAffineTransform, ApLocatorEngine, ApOnStickMerger, ApCatalog, WallAttenuationEngine (COST-231)
│   ├── engine-security/          # M5 · Android Lib (+ pure JVM auditors) — WifiSecurityAuditor, BleTrackerDetectorEngine, EmfAndIrEngine (split), NetworkGuardWorker, VaultAndRouterGuideEngine (Keystore AES-256-GCM)
│   ├── engine-export/            # M6 · Android Lib (+ pure JVM ESX core) — Immutable base.esx overlay + generated writers/validators/importers, StorageExportManager (SAF), InteractiveMapExporter, StructuredReportExporter, AuditPdfExporter, PhotoPinManager
│   └── engine-ai/                # M7 · Android Lib (+ pure JVM rules/orchestrator) — SmartDiagnoseEngine, AiToolRegistry (read-only + anonymizer), LlmProviderClient (Offline/Ollama/BYOK + SSRF guard), PingLynxAiOrchestrator
└── features/
    ├── feature-settings/         # F1 — Settings (incl. AiSettingsSectionCard, ProToolsSettingsSectionCard, ARCore status) + Preflight
    ├── feature-dashboard/        # F2 — Status Dashboard (Simple/Pro, stability %, quick actions)
    ├── feature-analyzer/         # F3 — Wi-Fi/Spectrum/Cellular/BLE + mounted CellularDetailPanel, SecurityAuditCard, FloatingRfHudService
    ├── feature-net-diag/         # F4 — Ping, Traceroute, DNS/RDAP, Ethernet, Sites Monitor, Data Usage, Automations
    ├── feature-speedtest/        # F5 — WAN + iperf3 LAN speedtest
    ├── feature-lan-discovery/    # F6 — Deep Scanner, UPnP/mDNS/NetBIOS, Topology 2D/3D, Network Guard
    ├── feature-mapper/           # F7a — Live AR/VIO/PDR RF Mapper, Diff, AP-on-a-Stick, PredictiveSimSheet, Photo Pins, Export Bundle
    ├── feature-projects-esx/     # F7b — Multi-floor .esx Project Hub (Create/Import/Export/Preflight, cleanly separated from Mapper)
    ├── feature-sysadmin-tools/   # F8 — Tools Hub, SSH, SNMP, Vault, Router Guide, LAN HTTP Transfer, VLSM/PoE/RF Calcs, Wi-Fi QR, PCAPdroid
    ├── feature-privacy-shield/   # F9 — BLE Trackers, Proximity Radar, EMF/IR, Camera Sweep, RF Security Audit
    └── feature-ai-assistant/     # F10 — Smart Diagnose + PingLynx Hybrid AI Chat
```

```mermaid
flowchart TD
  App[":app (Thin Shell)"] --> Features[":features:F1..F10"]
  App --> Engines[":engines:M0..M7"]
  App --> Core[":core:*"]
  Features --> CoreUI[":core:core-ui"]
  Features --> CoreSys[":core:core-system"]
  Features --> CoreModel[":core:core-model"]
  Features --> M0[":engines:engine-bus (M0)"]
  Features --> Engines
  Engines --> M0
  Engines --> CoreStorage[":core:core-storage"]
  Engines --> CoreSys
  Engines --> CoreModel
  M6[":engines:engine-export (M6)"] --> M4[":engines:engine-spatial-rf (M4)"]
  M4 --> M0
  M4 --> CoreModel
  M7[":engines:engine-ai (M7)"] --> M0
  CoreStorage --> CoreSys
  CoreUI --> CoreSys
  CoreSys --> CoreModel
```

### Strict Dependency Matrix

| Module | Type | Allowed Dependencies | Forbidden Dependencies |
| :--- | :--- | :--- | :--- |
| `:core:core-model` | Pure JVM | Kotlin stdlib, coroutines | Android SDK, Gson-free unless `@JsonModel` annotation only, any sibling/upper module |
| `:core:core-system` | Android Lib | `core-model` | `core-storage`, `core-ui`, `:engines:*`, `:features:*` |
| `:core:core-storage` | Android Lib | `core-model`, `core-system` | `core-ui`, `:engines:*`, `:features:*` |
| `:core:core-ui` | Android Lib | `core-model`, `core-system` | `core-storage`, `:engines:*`, `:features:*` |
| `:engines:engine-bus` (M0) | Pure JVM | `core-model` | Android SDK, any other engine or feature |
| `:engines:engine-spatial-rf` (M4) | Pure JVM | `core-model`, `engine-bus` | Android SDK, `core-storage`, `core-ui`, `:features:*` |
| `:engines:M1..M3, M5..M7` | Android Lib | `core-model`, `core-system`, `core-storage` (only if persisting), `engine-bus` (+ `M6 -> M4` grids/PDF) | `:core:core-ui`, `:features:*`, third-party UI |
| `:features:F1..F10` | Android Lib | `core-model`, `core-system`, `core-ui`, `engine-bus`, required `:engines:*` contracts | **ANY other `:features:*` module** (cross-feature navigation uses `:app`-owned typed callbacks) |
| `:app` | Application | All `:core:*`, `:engines:*`, `:features:*` | Business logic, direct engine polling outside `AppNavHost`/DI |

---

## 3. Engine & Anti-Crash Contracts

### 3.1 `EngineState` & `EngineContract<T>` (`:core:core-model`)

```kotlin
enum class DegradeReason {
    PERMISSION_DENIED, OS_TOGGLE_OFF, HARDWARE_UNAVAILABLE,
    THROTTLED, CAMERA_HAL_BUSY, IO_ERROR, INTERNAL_ERROR
}

sealed interface EngineState {
    data object Idle : EngineState
    data object Starting : EngineState
    data object Running : EngineState
    data class Degraded(
        val reason: DegradeReason,
        val detail: String,
        val remediation: RemediationAction? = null
    ) : EngineState
    data object Stopped : EngineState
}

interface EngineContract<T> {
    val id: String
    val state: StateFlow<EngineState>
    val data: StateFlow<T>
    suspend fun start()
    suspend fun stop()
    suspend fun restart() { stop(); start() }
}
```

### 3.2 `AppResult<T>` & `runSafe` (`:core:core-model`)

```kotlin
sealed interface AppResult<out T> {
    data class Success<T>(val value: T) : AppResult<T>
    data class Failure(
        val code: ErrorCode,
        val message: String,
        val cause: Throwable? = null,
        val recoverable: Boolean = true
    ) : AppResult<Nothing>
}

inline fun <T> runSafe(code: ErrorCode, block: () -> T): AppResult<T> = try {
    AppResult.Success(block())
} catch (c: CancellationException) {
    throw c // Never swallow structured coroutine cancellation.
} catch (t: Throwable) {
    AppResult.Failure(code, t.message ?: code.name, t)
}
```

### 3.3 `EngineBus` (`:engines:engine-bus`)

Central pure-JVM reactive hub decoupling producers (`M1..M7`) from consumers (`F1..F10` and `M7` AI telemetry):
- Read-only `StateFlow` snapshots: `wifiSnapshot`, `cellularSnapshot`, `bleSnapshot`, `trackingPose`, `trackingStatus`, `preflightReport`, `activeSettings`.
- Bounded `MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)` so slow UI collectors never backpressure radio/sensor loops.
- `M7` reads telemetry snapshots strictly through `EngineBus` (never imports feature UI or radio internals).

### 3.4 `SafeCoroutineScope` & `SafeFeatureHost` (`:core:core-system` / `:core:core-ui`)

```kotlin
fun safeCoroutineScope(
    tag: String,
    dispatcher: CoroutineDispatcher,
    onError: (Throwable) -> Unit = {}
): CoroutineScope {
    val handler = CoroutineExceptionHandler { _, t ->
        CrashAndLogManager.e(tag, "Uncaught coroutine failure", t)
        onError(t)
    }
    return CoroutineScope(SupervisorJob() + dispatcher + handler)
}
```

- **`SafeFeatureHost(featureId, state, onRetry, content)`:** Wraps every feature brick route in `:app`.
  - Renders a deterministic M3 recovery card (reason + `RemediationAction` button + **Retry**) whenever `state` is `EngineState.Degraded`.
  - **Compose constraint:** Jetpack Compose does **not** permit `try/catch` around `@Composable` invocations. Safety is therefore enforced structurally: (a) `@Composable` functions render pure, immutable `UiState` with zero `!!` or I/O; (b) all fallible work runs inside `SafeCoroutineScope` / `runSafe`; (c) `CrashAndLogManager` installs a last-resort `Thread.UncaughtExceptionHandler` to record `crash_<ts>.txt` cleanly.

---

## 4. Android 11–17 (API 30–37) Permission & R8 Safety Rules

### Mandatory 3-Step Pre-Check Pipeline
Before **every** radio, camera, sensor, FGS, or settings call:
1. **Runtime permission check:** `ContextCompat.checkSelfPermission(...)`.
2. **OS toggle / capability check:** Wi-Fi enabled, Location Services ON, Bluetooth adapter enabled, `Settings.canDrawOverlays`, `AppOpsManager` usage access, hardware feature presence.
3. **Exception containment:** Catch `SecurityException`, `IllegalStateException`, `CameraAccessException`, and `ActivityNotFoundException` -> emit `AppResult.Failure` or `EngineState.Degraded(reason, remediation)`. Never crash; never stall silently.

### API 30–37 Compatibility Delta Matrix

| API Range | Android | Mandatory Rules |
| :--- | :--- | :--- |
| `30` | 11 | `ACCESS_FINE_LOCATION` + `BLUETOOTH`/`BLUETOOTH_ADMIN`; `WifiManager.isScanThrottleEnabled` baseline; `registerReceiver` without exported flag. |
| `31–32` | 12 | `BLUETOOTH_SCAN` + `BLUETOOTH_CONNECT`; `ConnectivityManager.NetworkCallback` `WifiInfo`; `TelephonyCallback`; `LocationManager.FUSED_PROVIDER`. |
| `33` | 13 | `POST_NOTIFICATIONS`; explicit `RECEIVER_EXPORTED` / `RECEIVER_NOT_EXPORTED` on all dynamic receivers; Wi-Fi MLO fields (`apMldMacAddress`). |
| `34` | 14 | Strict typed FGS (`location`, `camera`, `specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`); handle `ForegroundServiceStartNotAllowedException`; `NsdManager.ServiceInfoCallback`. |
| `35–37` | 15–17 | Mandatory edge-to-edge (`enableEdgeToEdge()`); predictive back (`BackHandler` everywhere); guard `802.11az`/TWT/ranging at `>=35`/`>=36`; stricter FGS quotas & camera HAL exclusivity; verify **16 KB native page-size alignment** for `libiperf3_exec.so` and ARCore `.so` libs. |

### Per-Module R8 Safety (`consumer-rules.pro`)
Every module owning persisted/wire DTOs, reflection targets, or native bindings MUST declare `consumerProguardFiles("consumer-rules.pro")`:
- `:core:core-model` — `-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*` + `-keep @...JsonModel class * { *; }` (annotate all 15 currently missing Gson DTOs).
- `:engines:engine-radio` — `-keep class app.netmonster.core.** { *; }` and `cz.mroczis.netmonster.core.**`.
- `:engines:engine-network` — `-keep class com.jcraft.jsch.** { *; }`, `org.snmp4j.**`.
- `:engines:engine-tracking` — `-keep class com.google.ar.core.** { *; }`.
- `:engines:engine-export` — `@JsonModel` ESX DTOs + `EkahauModels` enums/fields.
- **Gate:** Validate every release cut with `-Pr8Validation` and Gson round-trip tests against the minified APK.

---

## 5. GitHub "Curated Adapter" Policy

- **Allowed Licenses:** **MIT**, **Apache-2.0**, **BSD-2-Clause**, **BSD-3-Clause**, **ISC**, **Public Domain / CC0** ONLY.
- **Forbidden:** **ZERO GPL / AGPL / LGPL / SSPL / Proprietary** code copy or static linking. External FOSS apps (e.g. PCAPdroid) may be integrated **only** via explicit Android `Intent` + SAF `content://` URI handoff.
- **Integration Hierarchy:**
  1. **Direct Maven Central Gradle dependency** (preferred — e.g. `app.netmonster:core`, `com.github.mwiede:jsch`, `com.google.ar:core`) wrapped behind an internal PingLynx interface in `:engines:*`.
  2. **Surgical algorithm extraction** (only when no clean artifact exists) behind an internal adapter with unit tests, zero UI dependencies, and attribution added to `THIRD_PARTY_NOTICES.md`.
- **Hard Bans:** Never import third-party Activities, Fragments, XML layouts, or UI toolkits. Never leak third-party SDK types into `:core:core-model` or `:engines:engine-bus` public APIs.

---

## 6. Mandatory Delivery Order & Definition of Done

### Build Sequence
1. **Phase 0 — Foundations:** Multi-module `settings.gradle.kts`, shared Gradle conventions, `:core:core-model`, `:core:core-system`, `:core:core-storage`, `:core:core-ui`.
2. **Phase 1 — Engines (`M0..M7`) + On-Device Engine Harness (BEFORE any UI feature):**
   - `M0 engine-bus` -> `M1 engine-radio` -> `M2 engine-network` -> `M3 engine-tracking` -> `M4 engine-spatial-rf` -> `M5 engine-security` -> `M6 engine-export` -> `M7 engine-ai`.
   - **On-Device Engine Harness** (`:app` debug-only screen): live test bench validating `M0..M7` start/stop/`Degraded` transitions, permission denial/grant recovery, ARCore/CameraX switch, `iperf3`, and `.esx` round-trip on a real phone before migrating UI.
3. **Phase 2 — Isolated Feature Bricks (`F1..F10`, one by one via `SafeFeatureHost`):**
   `F1 settings` -> `F2 dashboard` -> `F3 analyzer` -> `F4 net-diag` -> `F5 speedtest` -> `F6 lan-discovery` -> `F7a mapper` -> `F7b projects-esx` -> `F8 sysadmin-tools` -> `F9 privacy-shield` -> `F10 ai-assistant` -> delete dead legacy files & shrink `:app`.

### Definition of Done (Every Module / Feature Slice)
1. **Architecture:** Target `<=350L/file` (hard cap `<=500L`); zero `:features:* -> :features:*` deps; zero MainThread I/O; zero hot-loop allocs; per-module `consumer-rules.pro` present; `THIRD_PARTY_NOTICES.md` updated for any new dep.
2. **JVM Tests:** `./gradlew testDebugUnitTest` + pure-JVM `:core:core-model:test`, `:engines:engine-bus:test`, `:engines:engine-spatial-rf:test` PASS (incl. `.esx` overlay/round-trip & serialization contracts).
3. **Static Analysis:** `./gradlew lintDebug` -> `0` errors.
4. **Signed R8 Release Gate:** `./gradlew assembleRelease` (`isMinifyEnabled = true`, `isShrinkResources = true`, `apksigner verify` PASS, ARCore/NetMonster/JSch/Gson keep checks green).
5. **Real Phone ADB Smoke Check:** `adb install -r` Release APK; exercise touched flows (deny+grant permissions, rotate screen, background/foreground, toggle Wi-Fi/BT/Location OFF); `0` `FATAL EXCEPTION` / `ANR` in `adb logcat`.
