# Changelog

All notable changes to **PingLynx** are documented in this file.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning](https://semver.org/).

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
