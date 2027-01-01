<div align="center">

<p>
  <strong>English</strong> · <a href="README.fr.md">Français</a>
</p>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner.svg">
  <img src="docs/assets/banner.jpeg" alt="PingLynx v4.0.0 — Offline-First RF Mapping, Multi-Radio Diagnostics & Sysadmin Suite for Android" width="100%" />
</picture>

<br />

# PingLynx

**100% offline-first industrial RF site-survey, multi-radio network diagnostics, and sysadmin toolkit for Android 11+.**  
Built with Kotlin 2.2, Jetpack Compose Material 3, and 24 isolated Gradle modules — zero Google Play Services, zero telemetry, MIT licensed.

<p>
  <a href="https://github.com/Utaku08/PingLynx/releases/tag/v4.0.0">
    <img src="https://img.shields.io/badge/Release-v4.0.0-00E5FF?style=flat-square&logo=github" alt="Release v4.0.0" />
  </a>
  <a href="https://utaku08.github.io/PingLynx/">
    <img src="https://img.shields.io/badge/Live_Demo-GitHub_Pages-00E676?style=flat-square&logo=googlechrome&logoColor=white" alt="Interactive Live Demo" />
  </a>
  <img src="https://img.shields.io/badge/Android-11%2B%20(API%2030--36)-00E676?style=flat-square&logo=android&logoColor=white" alt="Android 11+" />
  <img src="https://img.shields.io/badge/Kotlin_2.2-Compose_M3-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.2 & Compose M3" />
  <img src="https://img.shields.io/badge/Architecture-24_Gradle_Modules-00E5FF?style=flat-square&logo=gradle&logoColor=white" alt="24 Gradle Modules" />
  <img src="https://img.shields.io/badge/GMS-Play--Store--Free-0B0F14?style=flat-square" alt="Play-Store-Free" />
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT License" />
  </a>
</p>

<p>
  <a href="https://utaku08.github.io/PingLynx/"><strong>Interactive Demo</strong></a> ·
  <a href="#why-pinglynx">Why PingLynx</a> ·
  <a href="#screenshots">Screenshots</a> ·
  <a href="#modular-architecture-v40">Architecture</a> ·
  <a href="#24-sysadmin-tools">24 Tools</a> ·
  <a href="#security--privacy">Security</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="#roadmap">Roadmap</a>
</p>

</div>

---

## Why PingLynx?

PingLynx is engineered for **field RF surveys, multi-radio troubleshooting, and on-site sysadmin interventions** — including steel-heavy warehouses (>150 m), air-gapped sites, and de-Googled Android devices.

| Field Constraint | PingLynx v4.0 Engineering Response |
| :--- | :--- |
| **Multipath & Faraday cages** (15–20 dB steel loss) | Zero-allocation `FloatArray` **IDW** heatmaps, before/after **Δ dB** diff grids, **COST-231** multi-wall predictive simulation, and **ETSI Belgium** EIRP limits. |
| **Magnetometer drift near steel racks** | **Anti-metal gyro-only PDR** and **CameraX Native VIO** with zero compass dependency. |
| **No indoor GPS signal** | Autonomous 3-tier positioning (`ARCore Optional → CameraX Native VIO → PDR`) + affine GPS anchor fitting (`GeoAffineTransform`). |
| **Android Wi-Fi scan throttling** (4 scans / 2 min) | **1-click Preflight** unthrottling without root via `WRITE_SECURE_SETTINGS`. |
| **Hardened / GMS-free handsets** | **100% Play-Store-Free**, Single-Activity Jetpack Compose Material 3, **24 acyclic Gradle modules**, native `libiperf3_exec.so`. |
| **Production crash resilience** | `SafeFeatureHost` UI boundaries, `SafeCoroutineScope`, explicit `EngineState.Degraded` remediation cards, and per-module R8 `consumer-rules.pro`. |

---

## Screenshots

| Status Dashboard (Simple / Pro) | Smart Diagnose & Network Story | RF & Spectrum Analyzer |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/01-dashboard-statut.jpg" width="230" alt="Status Dashboard Simple/Pro" />](docs/screenshots/01-dashboard-statut.jpg) | [<img src="docs/screenshots/02-smart-diagnose.jpg" width="230" alt="Smart Diagnose and Network Story" />](docs/screenshots/02-smart-diagnose.jpg) | [<img src="docs/screenshots/03-analyseur-rf-wifi.jpg" width="230" alt="RF & Wi-Fi Spectrum Analyzer" />](docs/screenshots/03-analyseur-rf-wifi.jpg) |

| LAN Discovery (/24) | 2D / 3D Network Topology | Live RF Mapper & IDW Heatmap |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/04-decouverte-lan-hotes.jpg" width="230" alt="LAN Discovery /24" />](docs/screenshots/04-decouverte-lan-hotes.jpg) | [<img src="docs/screenshots/06-topologie-reseau-2d-3d.jpg" width="230" alt="2D / 3D Network Topology" />](docs/screenshots/06-topologie-reseau-2d-3d.jpg) | [<img src="docs/screenshots/08-mapper-heatmap-rf.jpg" width="230" alt="Live RF Mapper & IDW Heatmap" />](docs/screenshots/08-mapper-heatmap-rf.jpg) |

| 24-Tool Sysadmin Hub | Security & Encrypted Vault | Exhaustive Settings (113 Keys) |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/10-outils-decouvrir.jpg" width="230" alt="24-Tool Sysadmin Hub" />](docs/screenshots/10-outils-decouvrir.jpg) | [<img src="docs/screenshots/14-outils-securite-coffre.jpg" width="230" alt="Security and Encrypted Vault" />](docs/screenshots/14-outils-securite-coffre.jpg) | [<img src="docs/screenshots/15-parametres-exhaustifs.jpg" width="230" alt="Exhaustive Settings" />](docs/screenshots/15-parametres-exhaustifs.jpg) |

> **Try it in your browser:** explore the interactive simulator (IDW heatmap, COST-231 wall attenuation, 2D/3D topology, Smart Diagnose A–F, VLSM/PoE calculator, and PingLynx AI) on **[GitHub Pages](https://utaku08.github.io/PingLynx/)**.

---

## Key Capabilities

* **RF Site-Survey & `.esx` Projects** — Live IDW heatmaps (Thermal, Viridis, Turbo, High-Contrast colorblind-safe ramps), before/after Δ dB comparison, AP-on-a-Stick multi-session merge, COST-231 predictive walls (`Plaster 3 dB` → `Steel Deck 20 dB`), WebP photo pins, 5 Hz Roaming Stress with ITU-T G.107 E-Model MOS and 802.11r/k/v IE decoding, plus immutable `base.esx` overlay exports and 100% offline SAF bundles (HTML, PDF, JSON, Markdown, GeoJSON, ZIP).
* **Multi-Radio & Wired Telemetry** — Wi-Fi 2.4/5/6 GHz spectrum and 1–5★ channel ratings, Cellular 4G+ CA / 5G NSA-SA (NetMonster Core + Android fallback), BLE scanning, and USB Ethernet hardware diagnostics.
* **LAN Discovery, Topology & Network Guard** — Multi-protocol `/24` scanner (`ARP`, `mDNS`, `UPnP/SSDP`, `NetBIOS/LLMNR`, `SNMP v2c`, `UBNT`, `IPv6 EUI-64`, banner grabbing), 44 device types across 9 categories, interactive 2D Radial / 3D Orbit topology, and `WorkManager`-backed Network Guard alerts.
* **Privacy Shield & RF Security Audit** — 5-tab Privacy Shield (RFC1918-guarded IP camera sweep, BLE tracker detection, real-time proximity radar, zero-alloc EMF meter, CameraX IR hotspot inspection) + passive Rogue AP / Evil Twin / WEP / WPS / PMF audit.
* **Smart Diagnose & Hybrid PingLynx AI** — 4-stage deterministic diagnosis (`Wi-Fi → Gateway → WAN/DNS → Security`) with A–F usage grades (`Web`, `4K Streaming`, `VoIP`, `Gaming`), paired with a read-only 7-tool AI orchestrator supporting `LOCAL_EXPERT_ONLY` (offline default), `OLLAMA_LOCAL`, and BYOK cloud endpoints with strict anonymization.

---

## Modular Architecture (v4.0)

Version 4.0 refactors the entire codebase into **24 isolated, strictly acyclic Gradle modules** (`settings.gradle.kts`):

* **Zero** `:features:* -> :features:*` dependencies (typed navigation callbacks owned by `:app`).
* **Zero** `:engines:* -> :features:*` or `:core:* -> :engines:*` dependencies.
* **Pure JVM** math, event bus, and model cores (`:core:core-model`, `:engines:engine-bus`, `:engines:engine-spatial-rf`) with zero Android SDK imports.

```mermaid
flowchart TD
    APP[":app (Thin DI Shell, Typed Navigation, MainActivity)"]

    subgraph FEATURES["Features Layer — 11 modules (:features:*)"]
        F1["feature-settings (F1)"]
        F2["feature-dashboard (F2)"]
        F3["feature-analyzer (F3)"]
        F4["feature-net-diag (F4)"]
        F5["feature-speedtest (F5)"]
        F6["feature-lan-discovery (F6)"]
        F7a["feature-mapper (F7a)"]
        F7b["feature-projects-esx (F7b)"]
        F8["feature-sysadmin-tools (F8)"]
        F9["feature-privacy-shield (F9)"]
        F10["feature-ai-assistant (F10)"]
    end

    subgraph ENGINES["Engines Layer — 8 modules (:engines:*)"]
        M0["engine-bus (M0 · JVM)"]
        M1["engine-radio (M1)"]
        M2["engine-network (M2)"]
        M3["engine-tracking (M3)"]
        M4["engine-spatial-rf (M4 · JVM)"]
        M5["engine-security (M5)"]
        M6["engine-export (M6)"]
        M7["engine-ai (M7)"]
    end

    subgraph CORE["Core Layer — 4 modules (:core:*)"]
        CM["core-model (JVM)"]
        CS["core-system"]
        CST["core-storage (SQLite WAL + Keystore)"]
        CUI["core-ui (PingLynxTheme M3 + SafeFeatureHost)"]
    end

    APP --> FEATURES
    APP --> ENGINES
    APP --> CORE
    FEATURES --> ENGINES
    FEATURES --> CORE
    ENGINES --> CORE
    ENGINES --> M0
```

<details>
<summary><strong>Full Inventory of All 24 Gradle Modules</strong></summary>

| Layer | Gradle Module | Responsibility |
| :--- | :--- | :--- |
| **App (1)** | `:app` | Thin DI shell, Single-Activity `MainActivity`, typed cross-feature navigation, release signing & R8 |
| **Core (4)** | `:core:core-model` *(JVM)* | Pure JVM DTOs, `@JsonModel`, `AppResult`, `EngineContract`, `EngineState` |
| **Core** | `:core:core-system` | Permissions gate, OS coordinators, `SafeCoroutineScope`, `SystemPreflightEngine`, crash logs |
| **Core** | `:core:core-storage` | Unified SQLite WAL `AppDatabase`, atomic JSON settings (`MapperSettings`), `OuiLookupRepository`, Keystore |
| **Core** | `:core:core-ui` | `PingLynxTheme` (Dark Industrial / Light High Contrast, `RfColorRamp`), `SafeFeatureHost`, Compose primitives |
| **Engines (8)** | `:engines:engine-bus` *(M0 · JVM)* | Typed reactive `StateFlow`/`SharedFlow` telemetry and event bus |
| **Engines** | `:engines:engine-radio` *(M1)* | Wi-Fi 2.4/5/6 GHz, IE & spectrum decoding, Cellular (NetMonster + fallback), BLE, 5 Hz Roaming MOS |
| **Engines** | `:engines:engine-network` *(M2)* | LAN discovery (44 types), 3-state TCP probes, SNMP, SSH/Telnet, DNS/RDAP, native `iperf3`, LAN HTTP transfer |
| **Engines** | `:engines:engine-tracking` *(M3)* | 3-tier positioning (`ARCore Optional → CameraX Native VIO → Anti-Metal PDR`), single CameraX coordinator |
| **Engines** | `:engines:engine-spatial-rf` *(M4 · JVM)* | `FloatArray` IDW heatmaps, Δ dB diff grids, COST-231 walls, ETSI BE presets, affine GPS fitting |
| **Engines** | `:engines:engine-security` *(M5)* | Passive RF security audit, Privacy Shield (BLE trackers, IR, EMF), SSRF guards, Keystore Wi-Fi vault |
| **Engines** | `:engines:engine-export` *(M6)* | Export Engine v2.0 (offline HTML/PDF/JSON/MD/GeoJSON/ZIP via SAF) & immutable `base.esx` overlay |
| **Engines** | `:engines:engine-ai` *(M7)* | `SmartDiagnoseEngine` (A–F), read-only 7-tool `PingLynxAiOrchestrator`, local expert / Ollama / BYOK |
| **Features (11)** | `:features:feature-settings` *(F1)* | 9 sections / 113 validated keys, 4 field presets, 1-click preflight & debug engine harness |
| **Features** | `:features:feature-dashboard` *(F2)* | Simple / Pro Status Dashboard, Router Stability %, customizable quick-action tiles |
| **Features** | `:features:feature-analyzer` *(F3)* | Multi-radio RF analyzer (Wi-Fi, Spectrum, Cellular, BLE), 1–5★ channel ratings, opt-in floating HUD |
| **Features** | `:features:feature-net-diag` *(F4)* | Ping, Traceroute, DNS/RDAP, USB Ethernet, Sites Uptime Monitor, Data Usage, Automations |
| **Features** | `:features:feature-speedtest` *(F5)* | WAN speedtest and native LAN `iperf3` (`libiperf3_exec.so`) |
| **Features** | `:features:feature-lan-discovery` *(F6)* | Deep Scanner, Port Scan, UPnP/mDNS, NetBIOS/LLMNR, IP Geo, MAC/OUI, 2D/3D Topology, Network Guard |
| **Features** | `:features:feature-mapper` *(F7a)* | Live AR/VIO/PDR RF Mapper, Δ dB diff, AP-on-a-Stick, COST-231 predictive sim, photo pins, export bundle |
| **Features** | `:features:feature-projects-esx` *(F7b)* | Multi-floor `.esx` project hub with transactional import/export |
| **Features** | `:features:feature-sysadmin-tools` *(F8)* | 24-tool hub, SSH/Telnet, SNMP MIB browser, WoL, LAN Transfer, VLSM/PoE/RF calcs, Wi-Fi QR, Vault, Router Guide |
| **Features** | `:features:feature-privacy-shield` *(F9)* | 5-tab Privacy Shield & RF Security Audit |
| **Features** | `:features:feature-ai-assistant` *(F10)* | Smart Diagnose UI & PingLynx Hybrid AI chat |

</details>

Deep-dive specifications: **[ARCHITECTURE_GUIDE.md](docs/ARCHITECTURE_GUIDE.md)** · **[FEATURES_SPEC.md](docs/FEATURES_SPEC.md)** · **[FEATURES.md](docs/FEATURES.md)** · **[SETTINGS.md](docs/SETTINGS.md)**.

---

## 24 Sysadmin Tools

| Category | Count | Included Tools |
| :--- | :---: | :--- |
| **Discover** | 6 | 3-State TCP Port Scanner (`OPEN`/`CLOSED`/`FILTERED`) · UPnP/mDNS · NetBIOS/LLMNR/IPv6 · SNMP v1/v2c/v3 & MIB-II/dot11 · IP Geolocation/ASN (opt-in HTTPS) · Offline MAC/OUI lookup |
| **Diagnose** | 7 | Smart Diagnose (A–F) · WAN/LAN Speedtest (`iperf3`) · Ping · Traceroute · DNS & RDAP · Sites Uptime Monitor · Data Usage |
| **Manage & Sysadmin** | 6 | SSH/Telnet Terminal (SHA-256 host pinning) · Wake-on-LAN · Wi-Fi LAN File Transfer (6-digit PIN) · Scheduled Automations · VLSM / PoE / RF & Fresnel Calculators · Offline Wi-Fi QR Generator & Scanner |
| **Security & Vault** | 5 | Privacy Shield (Cameras, BLE Trackers, Radar, EMF, IR) · RF Security Audit · AES-256-GCM Wi-Fi Vault · Offline Router Guide (55+ models) · `PCAPdroid` Intent + SAF Capture Bridge |

---

## Security & Privacy

* **Local-first, zero telemetry**: zero ads, zero analytics, zero cloud crash SDKs, zero developer backend, zero Google Play Services.
* **Hardware-backed secrets only**: SSH credentials, Wi-Fi Vault entries, UniFi/SNMP secrets, and optional AI API keys are encrypted exclusively in **Android Keystore (`AES-256-GCM`)** — never written to settings JSON, backups, logs, or exports.
* **Hardened AI & outbound guards**: offline rule engine by default; configurable anonymization (`NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD`) and SSRF validation (`AiEndpointGuard`) enforced before any Ollama or BYOK call.
* **Hardened LAN HTTP Transfer**: binds strictly to the active Wi-Fi RFC1918 IP (never `0.0.0.0`), rotating 6-digit PIN, 5-attempt lockout, canonical anti-traversal path checks, and `100 MiB` upload cap.
* **100% self-contained SAF exports**: generated HTML/PDF/JSON/MD/GeoJSON/ZIP/`.esx` reports embed zero external CDNs, fonts, or scripts; imported `base.esx` archives remain byte-for-byte immutable.

See **[SECURITY.md](SECURITY.md)** and **[docs/privacy-policy.md](docs/privacy-policy.md)** for full details.

---

## Quick Start

### 1. Install & Verify the Release APK

Download `PingLynx-v4.0.0-release.apk` and `SHA256SUMS` from the **[v4.0.0 GitHub Release](https://github.com/Utaku08/PingLynx/releases/tag/v4.0.0)**:

```sh
# Verify SHA-256 integrity
sha256sum -c SHA256SUMS

# Verify APK v2 cryptographic signature
apksigner verify --verbose --print-certs PingLynx-v4.0.0-release.apk

# Install on Android 11+ (API 30–36)
adb install -r PingLynx-v4.0.0-release.apk
```

*(Optional, no root required)* Enable 1-click Wi-Fi scan unthrottling from Preflight:

```sh
adb shell pm grant io.pinglynx.app android.permission.WRITE_SECURE_SETTINGS
```

### 2. Build & Test from Source

**Prerequisites:** JDK 21 · Android SDK 36 (`minSdk = 30`, `targetSdk = 36`) · included Gradle Wrapper (`./gradlew`).

```sh
# Clone the repository
git clone https://github.com/Utaku08/PingLynx.git
cd PingLynx

# Compile & run full JVM unit test suite across all 24 modules
./gradlew testDebugUnitTest --console=plain

# Run Android Lint checks
./gradlew lintDebug

# Build isolated debug APK (io.pinglynx.app.debug)
./gradlew assembleDebug

# Build minified & resource-shrunk release APK
./gradlew assembleRelease

# Optional: isolated R8 validation smoke build
./gradlew assembleR8Validation -Pr8Validation
```

> Release signing reads `keystore.properties` (gitignored) or environment variables `PINGLYNX_KEYSTORE_PATH`, `PINGLYNX_KEYSTORE_PASS`, `PINGLYNX_KEY_ALIAS`, and `PINGLYNX_KEY_PASS`.

---

## Roadmap

* [x] **v4.0.0** — 24-module acyclic Gradle architecture (`M0..M7` + `F1..F10`), `SafeFeatureHost` anti-crash boundaries, Export Engine v2.0, per-module R8 hardening.
* [ ] **v4.1** — Verified 16 KB native page-size alignment (`libiperf3_exec.so` & ARCore) for Android 15–17, expanded on-device Engine Harness benchmarks.
* [ ] **v4.2** — F-Droid / IzzyOnDroid reproducible build metadata, additional enterprise AP catalog presets, and enhanced 6 GHz / Wi-Fi 7 MLO telemetry.

---

## Governance & License

* **[LICENSE](LICENSE)** — Released under the **MIT License** (clean FOSS dependency tree: MIT / Apache-2.0 / BSD only; zero GPL static linking).
* **[CHANGELOG.md](CHANGELOG.md)** — Full version history following Keep a Changelog.
* **[SECURITY.md](SECURITY.md)** — Supported versions and responsible disclosure policy.
* **[CONTRIBUTING.md](CONTRIBUTING.md)** — Contribution guidelines and module rules.
* **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)** — Third-party attributions and licenses.
