<div align="center">

<img src="docs/assets/pinglynx-logo.svg" width="128" height="128" alt="PingLynx Logo" />

# PingLynx v4.0.0

**Suite industrielle 100 % offline-first de cartographie RF, diagnostic réseau multi-radio et outils sysadmin pour Android 11+.**

![Version](https://img.shields.io/badge/Release-v4.0.0-00E5FF?style=flat-square)
![Android](https://img.shields.io/badge/Android-11%2B%20(API%2030--36)-00E676?style=flat-square&logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin%202.2-Jetpack%20Compose%20M3-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Modules](https://img.shields.io/badge/Architecture-24%20modules%20Gradle-00E5FF?style=flat-square)
![Offline First](https://img.shields.io/badge/100%25-Offline--First-0B0F14?style=flat-square)
![Play Store Free](https://img.shields.io/badge/GMS-Play--Store--Free-00E676?style=flat-square)
![License](https://img.shields.io/badge/License-MIT-blue?style=flat-square)

[Proposition de valeur](#-proposition-de-valeur) ·
[Galerie](#-galerie-visuelle) ·
[Architecture](#-architecture-multi-modules-v40) ·
[Modules](#-inventaire-des-24-modules) ·
[24 Outils](#-catalogue-des-24-outils) ·
[Sécurité](#-sécurité--confidentialité) ·
[Démarrage rapide](#-prérequis--démarrage-rapide-60s) ·
[Gouvernance](#-gouvernance)

</div>

---

## Proposition de valeur

PingLynx est conçu pour les **audits RF, diagnostics réseau et interventions sysadmin sur le terrain**, y compris dans les environnements industriels saturés de structures métalliques (>150 m) et sans connectivité Internet ni Google Play Services.

| Contrainte terrain | Réponse d'ingénierie PingLynx v4.0 |
| :--- | :--- |
| **Multipath & cages de Faraday** (acier 15–20 dB) | Interpolation **IDW** (`FloatArray` zéro allocation), grille **Δ dB**, simulation **COST-231** multi-murs et presets **ETSI BE**. |
| **Boussole faussée par le métal** | **PDR gyroscopique anti-métal** et **CameraX Native VIO** sans dépendance au magnétomètre. |
| **Absence de GPS indoor** | Tracking 3-niveaux autonome (`ARCore Optional -> CameraX Native VIO -> PDR`) + recalage affine par ancres. |
| **Bridage Android des scans Wi-Fi** (4 scans / 2 min) | **Preflight 1-clic** avec levée sans Root via `WRITE_SECURE_SETTINGS`. |
| **Terminaux durcis / sans GMS** | Cœur **Play-Store-Free**, 100 % Compose Material 3, Single-Activity, **24 modules Gradle** isolés. |
| **Fiabilité en production** | Frontières anti-crash `SafeFeatureHost`, `SafeCoroutineScope`, états dégradés explicites (`EngineState.Degraded`) et R8 validé par module. |

---

## Galerie visuelle

| Dashboard Statut (Simple / Pro) | Smart Diagnose & Network Story | Analyseur RF & Spectre |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/01-dashboard-statut.jpg" width="240" alt="Dashboard Statut Simple/Pro" />](docs/screenshots/01-dashboard-statut.jpg) | [<img src="docs/screenshots/02-smart-diagnose.jpg" width="240" alt="Smart Diagnose et Network Story" />](docs/screenshots/02-smart-diagnose.jpg) | [<img src="docs/screenshots/03-analyseur-rf-wifi.jpg" width="240" alt="Analyseur RF et Spectre Wi-Fi" />](docs/screenshots/03-analyseur-rf-wifi.jpg) |

| Découverte LAN (/24) | Topologie Réseau 2D/3D | Mapper RF & Heatmap IDW |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/04-decouverte-lan-hotes.jpg" width="240" alt="Découverte LAN /24" />](docs/screenshots/04-decouverte-lan-hotes.jpg) | [<img src="docs/screenshots/06-topologie-reseau-2d-3d.jpg" width="240" alt="Topologie Réseau 2D/3D" />](docs/screenshots/06-topologie-reseau-2d-3d.jpg) | [<img src="docs/screenshots/08-mapper-heatmap-rf.jpg" width="240" alt="Mapper RF et Heatmap IDW" />](docs/screenshots/08-mapper-heatmap-rf.jpg) |

| Hub Outils (24 outils) | Sécurité & Coffre | Paramètres PingLynx |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/10-outils-decouvrir.jpg" width="240" alt="Hub Outils 24 outils" />](docs/screenshots/10-outils-decouvrir.jpg) | [<img src="docs/screenshots/14-outils-securite-coffre.jpg" width="240" alt="Sécurité et Coffre" />](docs/screenshots/14-outils-securite-coffre.jpg) | [<img src="docs/screenshots/15-parametres-exhaustifs.jpg" width="240" alt="Paramètres exhaustifs" />](docs/screenshots/15-parametres-exhaustifs.jpg) |

---

## Architecture multi-modules v4.0

La v4.0 introduit une **architecture modulaire acyclique de 24 modules Gradle** (`settings.gradle.kts`) :

- **Zéro** dépendance `:features:* -> :features:*`
- **Zéro** dépendance `:engines:* -> :features:*`
- **Zéro** dépendance `:core:* -> :engines:*`
- **Zéro** import Android SDK dans les modules pure-JVM (`:core:core-model`, `:engines:engine-bus`, `:engines:engine-spatial-rf`)
- Navigation inter-features exclusivement par callbacks typés détenus par `:app`
- Isolation UI systématique avec `SafeFeatureHost` et concurrence supervisée via `SafeCoroutineScope`

```mermaid
flowchart TD
    APP[":app (Coquille DI, Navigation typée, MainActivity)"]

    subgraph FEATURES["Couche Features — 11 modules (:features:*)"]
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

    subgraph ENGINES["Couche Engines — 8 modules (:engines:*)"]
        M0["engine-bus (M0 · JVM)"]
        M1["engine-radio (M1)"]
        M2["engine-network (M2)"]
        M3["engine-tracking (M3)"]
        M4["engine-spatial-rf (M4 · JVM)"]
        M5["engine-security (M5)"]
        M6["engine-export (M6)"]
        M7["engine-ai (M7)"]
    end

    subgraph CORE["Couche Core — 4 modules (:core:*)"]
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

---

## Inventaire des 24 modules

| Couche | Module Gradle | Rôle principal |
| :--- | :--- | :--- |
| **App (1)** | `:app` | Coquille DI, `MainActivity` Single-Activity, navigation typée inter-features, signature release & R8 |
| **Core (4)** | `:core:core-model` | Modèles de données, DTOs `@JsonModel` et contrats pure JVM |
| **Core** | `:core:core-system` | Permissions, coordinateurs OS, horloge/IDs injectables, `SafeCoroutineScope` |
| **Core** | `:core:core-storage` | `AppDatabase` SQLite unique (migrations additives), persistance JSON atomique, Keystore AES-256-GCM |
| **Core** | `:core:core-ui` | `PingLynxTheme` (Material 3 Dark/Light), composants réutilisables, `SafeFeatureHost` |
| **Engines (8)** | `:engines:engine-bus` *(M0 · JVM)* | Bus d'événements typé et contrats d'état |
| **Engines** | `:engines:engine-radio` *(M1)* | Wi-Fi 2.4/5/6 GHz, décodage IEs & spectre, Cellulaire 4G+/5G, BLE |
| **Engines** | `:engines:engine-network` *(M2)* | Découverte LAN, sondes TCP 3-états, SNMP, SSH/Telnet, DNS/RDAP, `iperf3` natif, HTTP LAN |
| **Engines** | `:engines:engine-tracking` *(M3)* | Tracking 3-niveaux (`ARCore Optional` -> `CameraX Native VIO` -> PDR gyro anti-métal) |
| **Engines** | `:engines:engine-spatial-rf` *(M4 · JVM)* | Heatmaps IDW (`FloatArray`), grilles Δ dB, COST-231, presets ETSI BE, MOS roaming |
| **Engines** | `:engines:engine-security` *(M5)* | Audit sécurité RF, Privacy Shield (trackers BLE, IR, EMF), gardes SSRF & redaction |
| **Engines** | `:engines:engine-export` *(M6)* | Export v2.0 offline (HTML, PDF, JSON, MD, GeoJSON, ZIP) et overlay `.esx` immuable via SAF |
| **Engines** | `:engines:engine-ai` *(M7)* | `SmartDiagnoseEngine` (A–F), `PingLynxAiOrchestrator` (7 outils lecture seule), règles locales / Ollama / BYOK |
| **Features (11)** | `:features:feature-settings` *(F1)* | Paramètres exhaustifs (9 sections / 113 clés), 4 profils terrain, preflight & lanceur harness |
| **Features** | `:features:feature-dashboard` *(F2)* | Dashboard Statut dual Simple / Pro, stabilité routeur %, actions rapides |
| **Features** | `:features:feature-analyzer` *(F3)* | Analyseur RF multi-radio (Wi-Fi, Spectre, Cellulaire, BLE) & notation canaux |
| **Features** | `:features:feature-net-diag` *(F4)* | Ping, Traceroute, DNS/RDAP, Ethernet, Sites Monitor, Conso Data, Automations |
| **Features** | `:features:feature-speedtest` *(F5)* | Speedtest WAN et `iperf3` LAN natif (`libiperf3_exec.so`) |
| **Features** | `:features:feature-lan-discovery` *(F6)* | Deep Scanner (44 types), Port Scan, UPnP/mDNS, NetBIOS/LLMNR, IP Geo, MAC/OUI, Topologie 2D/3D, Network Guard |
| **Features** | `:features:feature-mapper` *(F7a)* | Mapper RF live AR/VIO/PDR, Δ dB, AP-on-a-Stick, simulateur COST-231, pins photo WebP, Roaming MOS, export |
| **Features** | `:features:feature-projects-esx` *(F7b)* | Gestionnaire multi-étages de projets `.esx` (`base.esx` immuable) |
| **Features** | `:features:feature-sysadmin-tools` *(F8)* | Hub 24 outils, SSH/Telnet, SNMP, WoL, Transfert Wi-Fi LAN, calculateurs VLSM/PoE/RF, QR Wi-Fi, Coffre, Guide Routeurs, PCAPdroid |
| **Features** | `:features:feature-privacy-shield` *(F9)* | Privacy Shield (5 onglets) & Audit Sécurité RF |
| **Features** | `:features:feature-ai-assistant` *(F10)* | Smart Diagnose (4 étapes, A–F) & interface PingLynx AI hybride |

Spécification détaillée : **[docs/FEATURES_SPEC.md](docs/FEATURES_SPEC.md)** · **[docs/FEATURES.md](docs/FEATURES.md)** · **[docs/SETTINGS.md](docs/SETTINGS.md)**.

---

## Catalogue des 24 outils

| Catégorie | Nb | Outils inclus |
| :--- | :---: | :--- |
| **Découvrir** | 6 | Port Scanner TCP 3-états · UPnP/mDNS · NetBIOS/LLMNR/IPv6 · SNMP v1/v2c/v3 & MIB-II/dot11 · IP Geolocation/ASN (opt-in HTTPS) · MAC/OUI offline |
| **Diagnostiquer** | 7 | Smart Diagnose (A–F) · Speedtest WAN/LAN (`iperf3` natif) · Ping · Traceroute · DNS & RDAP · Sites Uptime Monitor · Consommation Data |
| **Gérer & Sysadmin** | 6 | Terminal SSH/Telnet (pin SHA-256, Keystore) · Wake-on-LAN · Transfert Wi-Fi LAN (PIN 6 chiffres) · Automations · Calculateurs VLSM/PoE/RF/Fresnel · Wi-Fi QR offline |
| **Sécurité & Coffre** | 5 | Privacy Shield (caméras IP, trackers BLE, radar, EMF, IR) · Audit Sécurité RF (Rogue AP, Evil Twin, WEP/WPS/PMF) · Coffre Wi-Fi AES-256-GCM · Guide Routeurs (55+ modèles) · Capture PCAP via Intent `PCAPdroid` (SAF) |

---

## Sécurité & Confidentialité

- **Local-first & zéro télémétrie** : zéro publicité, zéro analytics, zéro SDK de crash cloud, zéro backend développeur, zéro Google Play Services.
- **Secrets matériels uniquement** : identifiants SSH, coffre Wi-Fi, UniFi, SNMP et clés API IA chiffrés dans **Android Keystore (`AES-256-GCM`)**. Jamais sérialisés dans les réglages, backups, logs ou exports.
- **Redaction IA configurable** : moteur de règles local par défaut ; anonymisation (`NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD`) et garde SSRF obligatoires avant tout appel Ollama ou BYOK externe.
- **Serveur HTTP LAN durci** : écoute strictement sur l'IP Wi-Fi active (jamais `0.0.0.0`), PIN rotatif à 6 chiffres, blocage après 5 échecs, anti-traversée de chemin canonique et plafond `100 MiB`.
- **Exports SAF 100 % offline** : HTML, PDF, JSON, Markdown, GeoJSON, ZIP et `.esx` sans CDN, police ni script externe. Les archives `.esx` importées restent intactes (`base.esx` immuable).
- **Parsing borné & R8 durci** : limites strictes sur les ZIP/JSON/binaires/images importés, règles `consumer-rules.pro` par module et annotations `@JsonModel`.

Détails complets : **[SECURITY.md](SECURITY.md)** · **[docs/privacy-policy.md](docs/privacy-policy.md)**.

---

## Prérequis & Démarrage rapide (<60s)

### Prérequis
- **JDK 21**
- **Android SDK 36** (`minSdk = 30`, `targetSdk = 36`)
- **Gradle Wrapper** inclus (`./gradlew`)

### 1. Installer l'APK release

```sh
adb install -r PingLynx-v4.0.0-release.apk
```

*(Optionnel, sans Root)* Autoriser la désactivation 1-clic du bridage Android *Wi-Fi scan throttling* :

```sh
adb shell pm grant io.pinglynx.app android.permission.WRITE_SECURE_SETTINGS
```

### 2. Compiler, tester & valider depuis les sources

```sh
# Compilation Kotlin + tests unitaires JVM
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --console=plain

# Suite complète de tests unitaires (24 modules)
./gradlew testDebugUnitTest

# Analyse statique Lint
./gradlew lintDebug

# Build debug isolé (io.pinglynx.app.debug)
./gradlew assembleDebug

# Build release (minify + shrinkResources)
./gradlew assembleRelease

# Build de validation R8 isolé sur appareil
./gradlew assembleR8Validation -Pr8Validation
```

> Les paramètres de signature release se configurent via `keystore.properties` (ignoré par Git) ou les variables d'environnement `PINGLYNX_KEYSTORE_PATH`, `PINGLYNX_KEYSTORE_PASS`, `PINGLYNX_KEY_ALIAS` et `PINGLYNX_KEY_PASS`.

---

## Gouvernance

- **[LICENSE](LICENSE)** — Licence **MIT** (dépendances FOSS propres : MIT / Apache-2.0 / BSD uniquement).
- **[SECURITY.md](SECURITY.md)** — Politique de sécurité, versions supportées et signalement responsable.
- **[CHANGELOG.md](CHANGELOG.md)** — Historique détaillé des versions (format Keep a Changelog).
- **[CONTRIBUTING.md](CONTRIBUTING.md)** — Guide de contribution.
- **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)** — Mentions et licences tierces.
