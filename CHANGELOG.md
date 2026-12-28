# Changelog

All notable changes to **PingLynx** are documented in this file.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning](https://semver.org/).

## [4.0.0] - 2026-12-28

### Architecture & Modularisation (`M0..M7` + `F1..F10`)
- Refactored the single-module codebase into **24 isolated Gradle modules** with a strict acyclic dependency graph (zero `:features:* -> :features:*`, zero `:engines:* -> :features:*`, zero `:core:* -> :engines:*`):
  - **Application shell (1):** `:app` (thin DI container, typed cross-feature navigation callbacks, `MainActivity`, release signing and R8 configuration).
  - **Core layer (4):** `:core:core-model` (pure JVM models/DTOs), `:core:core-system` (permissions, runtime sources, OS coordinators), `:core:core-storage` (unified `AppDatabase`, atomic JSON persistence, Android Keystore), `:core:core-ui` (`PingLynxTheme`, Material 3 primitives, `SafeFeatureHost`).
  - **Engines layer (8 — `M0..M7`):**
    - `M0` `:engines:engine-bus` *(pure JVM)* — typed event bus and state contracts.
    - `M1` `:engines:engine-radio` — Wi-Fi 2.4/5/6 GHz, spectrum/IE decoding, cellular, BLE.
    - `M2` `:engines:engine-network` — LAN discovery, TCP 3-state probes, SNMP, SSH/Telnet, DNS/RDAP, `iperf3`, LAN HTTP transfer.
    - `M3` `:engines:engine-tracking` — 3-tier positioning (`ARCore Optional` -> `CameraX Native VIO` -> anti-metal PDR).
    - `M4` `:engines:engine-spatial-rf` *(pure JVM)* — IDW heatmaps (`FloatArray`), Δ dB diff grids, COST-231 wall attenuation, ETSI BE presets, roaming MOS.
    - `M5` `:engines:engine-security` — RF security audit, Privacy Shield (BLE trackers, IR, EMF), SSRF guards, redaction.
    - `M6` `:engines:engine-export` — `.esx` immutable overlay/export v2.0, offline HTML/PDF/JSON/MD/GeoJSON/ZIP bundles via SAF.
    - `M7` `:engines:engine-ai` — `SmartDiagnoseEngine`, `PingLynxAiOrchestrator` (read-only tool calling), local rules / Ollama / BYOK.
  - **Features layer (11 — `F1..F10`):**
    - `F1` `:features:feature-settings` — settings, field presets, preflight, and debug harness launcher.
    - `F2` `:features:feature-dashboard` — dual Simple/Pro Status Dashboard.
    - `F3` `:features:feature-analyzer` — Wi-Fi / Spectrum / Cellular / BLE RF analyzer.
    - `F4` `:features:feature-net-diag` — Ping, Traceroute, DNS/RDAP, Ethernet, Sites Monitor, Data Usage, Automations.
    - `F5` `:features:feature-speedtest` — WAN speedtest and native LAN `iperf3`.
    - `F6` `:features:feature-lan-discovery` — Deep Scanner (44 types), Port Scan, UPnP/mDNS, NetBIOS/LLMNR, IP Geo, MAC/OUI, Topology 2D/3D, Network Guard.
    - `F7a` `:features:feature-mapper` — Live AR/VIO/PDR RF Mapper, Δ dB diff, AP-on-a-Stick, predictive sim, photo pins, roaming MOS, export bundle.
    - `F7b` `:features:feature-projects-esx` — multi-floor `.esx` project hub.
    - `F8` `:features:feature-sysadmin-tools` — 24-tool hub, SSH/Telnet, SNMP, Wake-on-LAN, LAN Transfer, VLSM/PoE/RF calcs, Wi-Fi QR, Vault, Router Guide, PCAPdroid bridge.
    - `F9` `:features:feature-privacy-shield` — 5-tab Privacy Shield and RF Security Audit.
    - `F10` `:features:feature-ai-assistant` — Smart Diagnose A–F and PingLynx Hybrid AI UI.

### Added
- **Export Engine v2.0 & Offline Viewer** (`:engines:engine-export`, 18/18 tests): enhanced offline interactive HTML/PDF/JSON/MD/GeoJSON/ZIP reporting alongside immutable `.esx` overlay exports.
- **Anti-Crash Feature Host (`SafeFeatureHost`) & `SafeCoroutineScope`**: standardized exception boundaries, structured concurrency (`SupervisorJob + CoroutineExceptionHandler`), and `EngineState.Degraded` remediation surfaces across all 11 feature modules.
- **Isolated Unit Test Suites per Module**: dedicated JVM unit tests and contract tests covering every engine and feature module (`F1..F10` + `M0..M7`).
- **Offline QR Encoder & ViewModels**: self-contained QR generation in `:features:feature-sysadmin-tools` and typed navigation contracts in every feature module.
- **Release Governance**: bumped to `4.0.0` (`versionCode = 302`), refreshed `README.md`, updated `SECURITY.md`, and prepared release notes and checklist.

### Changed
- Wired `:app` exclusively to the modular `:features:*` packages via typed callbacks, eliminating legacy monolith UI and duplicated screens inside `:app`.
- Updated release artifact naming via `archivesName = "PingLynx-v4.0.0"` to produce `PingLynx-v4.0.0-release.apk`.

### Security & Privacy
- Maintained strict **100% local-first / Play-Store-Free** posture: zero GMS, zero ads, zero analytics, zero external CDNs in exported reports.
- Confirmed **Android Keystore (`AES-256-GCM`)** isolation for SSH, Vault, UniFi, SNMP, and AI secrets; enforced AI redaction (`NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD`) and SSRF validation.
- Hardened LAN HTTP file transfer (active Wi-Fi IP binding only, rotating 6-digit PIN, canonical-path anti-traversal, `100 MiB` cap).
- Enforced per-module `consumer-rules.pro` (`@JsonModel`) for R8 release safety and optional `-Pr8Validation` builds.

### Fixed
- Fixed `M5SecuritySuiteTest` assertions and a `SharedFlow` deadlock in `SecurityEngineContractTest` (17/17 green in `:engines:engine-security`).
- Aligned 8 legacy export v2.0 and `M4` spatial RF rounding unit tests in `:app` (0 failures).
- Verified clean cycle-free dependency graph (`CYCLE_OK`) across all 24 modules.

### Removed
- Removed duplicated legacy UI/feature implementations from `:app` as each module (`F1`–`F10`) was wired in (including legacy speedtest sheet, 4 analyzer duplicates, 4 LAN discovery duplicates, 6 sysadmin tool duplicates, and 4 AI assistant duplicates).

## [3.0.1] - 2026-12-26

### Fixed
- **24/24 Tools Hub Wiring**: Replaced silent unwired `onOpenTool` clicks in `AppShell` with compile-time exhaustive `ToolRoute` dispatch (`ToolRouteHost`) and added dedicated Compose M3 screens for Port Scanner, UPnP/mDNS, NetBIOS/LLMNR/IPv6, IP Geo/ASN, MAC/OUI, Ping, Traceroute, DNS/RDAP, Wake-on-LAN, RF Security Audit, and PCAPdroid Capture.
- **Dashboard & Discovery Actions**: `DEEP_SCAN` quick action now switches directly to Discovery and starts scanning; `NetworkGuardScreen.onInspectIp` falls back to search filter when an IP is not yet cached; host detail dialog now exposes `SSH` and `SNMP` shortcuts; `ExportBundleSheet` falls back to `ToolRoute.PcapCapture`.
- **Real ARCore SDK & CameraX VIO Preview**: Added optional `com.google.ar:core:1.48.0` (Apache-2.0, `com.google.ar.core=optional`, `android.hardware.camera.ar required="false"`), single-thread EGL14 pbuffer + OES texture lifecycle (`ArCoreSdkBridge`), live `TrackingStatus` diagnostics, runtime `CAMERA` permission request with PDR fallback, 4-mode selector (`ARCore`, `VIO Caméra`, `Plan / Grille`, `PDR`), and Camera2 HAL exclusivity.
- **Settings JSON Codec Persistence**: Added missing P7/P9/P12/P13 non-secret keys (`aiBackend`, `appLanguage`, `ollamaBaseUrl`, `aiModelName`, `fileTransferPort`, `vaultLockTimeoutSec`, `sitesCheckIntervalMin`, `snmpDefaultVersion`, `sshDefaultPort`, `lanAgentUrl`, `unifi*`, `pdf*`, `etsiPowerEnforcement`, etc.) to `SettingsJsonCodec` allowlists so backups and restarts preserve all user settings.

### Added
- `Phase15WiringAndArCoreTest` covering exhaustive 24-tool route resolution, 3-tier tracking fallback and `TrackingStatus` reporting, and settings presets/codec round-trip persistence.

## [3.0.0] - 2026-12-26

### Added
- **Single-Activity 100% Jetpack Compose Material 3 UI** (`PingLynxTheme` with Dark Industrial & Light High Contrast palettes, colorblind-safe RF ramps, tabular monospace typography, and adaptive/monochrome lynx launcher icons).
- **Dual Simple / Pro Status Dashboard** with live Router Stability percentage (RTT, jitter, packet loss, RSSI variance) and customizable quick-action tiles.
- **RF / AR Site-Survey Mapper** with 3-tier tracking (`ARCore` optional -> CameraX Native VIO -> anti-metal PDR), IDW heatmaps, before/after Δ dB diff grids, predictive multi-wall simulation, WebP photo pins, 5 Hz Roaming Stress MOS tracking, multi-floor site projects, and offline HTML/PDF/JSON/Markdown/GeoJSON/ZIP/`.esx` exports via Android SAF.
- **Multi-Radio & Wired Diagnostics**: Wi-Fi 2.4/5/6 GHz spectrum and Information Elements, Cellular (4G+ CA, 5G NSA/SA), BLE scanning, and standalone Ethernet diagnostics.
- **LAN Discovery, Topology & Network Guard**: Deep device classifier (42+ device types), interactive 2D/3D LAN topology, periodic `WorkManager`-backed Network Guard alerts, and 5-tab Privacy Shield (BLE tracker detection, IR hotspot, and EMF scanner).
- **Smart Diagnose & Hybrid PingLynx AI**: 4-stage automated diagnosis with A–F usage grades and Network Story, plus optional local Ollama / BYOK LLM assistant with configurable telemetry anonymization (`NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD`).
- **24+ Sysadmin Pro Tools**: Native `iperf3` LAN/WAN speedtest, SSH/Telnet client with SHA-256 host key pinning, SNMP v1/v2c/v3 MIB browser, encrypted Wi-Fi Password Vault, 55+ Router Default Guide, Wi-Fi LAN File Transfer with 6-digit PIN, Sites Uptime Monitor, scheduled Automations, VLSM/PoE/RF calculators, offline Wi-Fi QR generator/scanner, and PCAPdroid Intent bridge.

### Changed
- Rebranded application identity to **PingLynx** (`io.pinglynx.app`) with default SAF export directory `Documents/PingLynx/`.
- Removed all legacy XML layouts, `AppCompatActivity` feature screens, and `Fragment`s in favor of pure Compose Material 3 navigation.

### Security
- Encrypted SSH, Vault, UniFi, SNMP, and AI secrets exclusively with **Android Keystore (`AES-256-GCM`)**; secrets are never written to settings, backups, logs, or exports.
- Enforced SSRF validation on outbound probes, RDAP lookups, camera sweeps, and optional AI endpoints.
- Bound the LAN HTTP file transfer server strictly to the active Wi-Fi RFC1918 IP with a rotating 6-digit PIN, 5-failure lockout, and canonical-path anti-traversal guards.
- Maintained zero Google Play Services (GMS), zero ads, zero analytics, and disabled screen-off stealth scanning (`STEALTH_SCAN_ENABLED = false`).
