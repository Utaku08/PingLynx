<div align="center">

<p>
  <a href="README.md">English</a> · <strong>Français</strong>
</p>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner.svg">
  <img src="docs/assets/banner.jpeg" alt="PingLynx v4.0.0 — Cartographie RF, Diagnostic Réseau Multi-Radio & Suite Sysadmin Offline-First pour Android" width="100%" />
</picture>

<br />

# PingLynx

**Suite industrielle 100 % offline-first de cartographie RF, diagnostic réseau multi-radio et outils sysadmin pour Android 11+.**  
Développée en Kotlin 2.2 et Jetpack Compose Material 3 sur une architecture de 24 modules Gradle isolés — zéro Google Play Services, zéro télémétrie, licence MIT.

<p>
  <a href="https://github.com/Utaku08/PingLynx/releases/tag/v4.0.0">
    <img src="https://img.shields.io/badge/Release-v4.0.0-00E5FF?style=flat-square&logo=github" alt="Release v4.0.0" />
  </a>
  <a href="https://utaku08.github.io/PingLynx/">
    <img src="https://img.shields.io/badge/Démo_Interactive-GitHub_Pages-00E676?style=flat-square&logo=googlechrome&logoColor=white" alt="Démo Interactive GitHub Pages" />
  </a>
  <img src="https://img.shields.io/badge/Android-11%2B%20(API%2030--36)-00E676?style=flat-square&logo=android&logoColor=white" alt="Android 11+" />
  <img src="https://img.shields.io/badge/Kotlin_2.2-Compose_M3-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.2 & Compose M3" />
  <img src="https://img.shields.io/badge/Architecture-24_modules_Gradle-00E5FF?style=flat-square&logo=gradle&logoColor=white" alt="24 modules Gradle" />
  <img src="https://img.shields.io/badge/GMS-Play--Store--Free-0B0F14?style=flat-square" alt="Play-Store-Free" />
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/Licence-MIT-blue?style=flat-square" alt="Licence MIT" />
  </a>
</p>

<p>
  <a href="https://utaku08.github.io/PingLynx/"><strong>Démo Interactive</strong></a> ·
  <a href="#pourquoi-pinglynx-">Pourquoi PingLynx</a> ·
  <a href="#aperçu-de-linterface">Captures</a> ·
  <a href="#architecture-modulaire-v40">Architecture</a> ·
  <a href="#catalogue-des-24-outils">24 Outils</a> ·
  <a href="#sécurité--confidentialité">Sécurité</a> ·
  <a href="#démarrage-rapide">Démarrage rapide</a> ·
  <a href="#feuille-de-route">Feuille de route</a>
</p>

</div>

---

## Pourquoi PingLynx ?

PingLynx est conçu pour les **audits RF sur le terrain, diagnostics multi-radio et interventions sysadmin**, y compris dans les entrepôts saturés de structures métalliques (>150 m), sur des sites sans accès Internet ou sur des terminaux Android sans Google Play Services.

| Contrainte terrain | Réponse d'ingénierie PingLynx v4.0 |
| :--- | :--- |
| **Multipath & cages de Faraday** (acier 15–20 dB) | Interpolation **IDW** (`FloatArray` zéro allocation), grille **Δ dB** avant/après, simulation **COST-231** multi-murs et limites **ETSI Belgique**. |
| **Boussole perturbée par le métal** | **PDR gyroscopique anti-métal** et **CameraX Native VIO** sans aucune dépendance au magnétomètre. |
| **Absence de GPS en intérieur** | Tracking 3-niveaux autonome (`ARCore Optional → CameraX Native VIO → PDR`) + recalage affine par ancres GPS (`GeoAffineTransform`). |
| **Bridage Android des scans Wi-Fi** (4 scans / 2 min) | **Preflight 1-clic** avec levée du bridage sans Root via `WRITE_SECURE_SETTINGS`. |
| **Terminaux durcis / sans GMS** | Cœur **100 % Play-Store-Free**, Single-Activity Jetpack Compose Material 3, **24 modules Gradle** acycliques, `libiperf3_exec.so` natif. |
| **Fiabilité en production** | Frontières anti-crash `SafeFeatureHost`, `SafeCoroutineScope`, états dégradés explicites (`EngineState.Degraded`) et règles R8 par module. |

---

## Aperçu de l'interface

| Dashboard Statut (Simple / Pro) | Smart Diagnose & Network Story | Analyseur RF & Spectre |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/01-dashboard-statut.jpg" width="230" alt="Dashboard Statut Simple/Pro" />](docs/screenshots/01-dashboard-statut.jpg) | [<img src="docs/screenshots/02-smart-diagnose.jpg" width="230" alt="Smart Diagnose et Network Story" />](docs/screenshots/02-smart-diagnose.jpg) | [<img src="docs/screenshots/03-analyseur-rf-wifi.jpg" width="230" alt="Analyseur RF et Spectre Wi-Fi" />](docs/screenshots/03-analyseur-rf-wifi.jpg) |

| Découverte LAN (/24) | Topologie Réseau 2D/3D | Mapper RF & Heatmap IDW |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/04-decouverte-lan-hotes.jpg" width="230" alt="Découverte LAN /24" />](docs/screenshots/04-decouverte-lan-hotes.jpg) | [<img src="docs/screenshots/06-topologie-reseau-2d-3d.jpg" width="230" alt="Topologie Réseau 2D/3D" />](docs/screenshots/06-topologie-reseau-2d-3d.jpg) | [<img src="docs/screenshots/08-mapper-heatmap-rf.jpg" width="230" alt="Mapper RF et Heatmap IDW" />](docs/screenshots/08-mapper-heatmap-rf.jpg) |

| Hub Outils (24 outils) | Sécurité & Coffre chiffré | Paramètres exhaustifs (113 clés) |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/10-outils-decouvrir.jpg" width="230" alt="Hub Outils 24 outils" />](docs/screenshots/10-outils-decouvrir.jpg) | [<img src="docs/screenshots/14-outils-securite-coffre.jpg" width="230" alt="Sécurité et Coffre" />](docs/screenshots/14-outils-securite-coffre.jpg) | [<img src="docs/screenshots/15-parametres-exhaustifs.jpg" width="230" alt="Paramètres exhaustifs" />](docs/screenshots/15-parametres-exhaustifs.jpg) |

> **Tester dans le navigateur :** explorez le simulateur interactif (heatmap IDW, atténuation murale COST-231, topologie 2D/3D, Smart Diagnose A–F, calculateur VLSM/PoE et PingLynx AI) sur **[GitHub Pages](https://utaku08.github.io/PingLynx/)**.

---

## Capacités clés

* **Cartographie RF & Projets `.esx`** — Heatmaps IDW en temps réel (palettes Thermal, Viridis, Turbo, High-Contrast adaptées au daltonisme), comparatif Δ dB avant/après, fusion AP-on-a-Stick, simulation prédictive multi-murs COST-231 (`Placo 3 dB` → `Bac Acier 20 dB`), pins photo WebP, Roaming Stress 5 Hz (MOS ITU-T G.107 et décodage IE 802.11r/k/v), overlay `.esx` immuable et exports SAF 100 % hors-ligne (HTML, PDF, JSON, Markdown, GeoJSON, ZIP).
* **Télémétrie Multi-Radio & Filaire** — Spectre Wi-Fi 2.4/5/6 GHz et notation de canaux 1–5★, cellulaire 4G+ CA / 5G NSA-SA (NetMonster Core + fallback Android), scan BLE et diagnostic Ethernet USB.
* **Découverte LAN, Topologie & Network Guard** — Scanner `/24` multi-protocoles (`ARP`, `mDNS`, `UPnP/SSDP`, `NetBIOS/LLMNR`, `SNMP v2c`, `UBNT`, `IPv6 EUI-64`, récupération de bannières), classification sur 44 types d'équipements (9 catégories), topologie interactive 2D Radial / 3D Orbit et alertes périodiques `WorkManager`.
* **Privacy Shield & Audit Sécurité RF** — Privacy Shield 5 onglets (balayage caméras IP RFC1918, trackers BLE, radar de proximité, détecteur EMF zéro-allocation, inspection IR CameraX) + audit passif Rogue AP / Evil Twin / WEP / WPS / PMF.
* **Smart Diagnose & PingLynx AI Hybride** — Diagnostic déterministe en 4 étapes (`Wi-Fi → Passerelle → WAN/DNS → Sécurité`) avec notes A–F par usage (`Web`, `Streaming 4K`, `Appels`, `Gaming`), couplé à un orchestrateur IA à 7 outils en lecture seule (`LOCAL_EXPERT_ONLY` par défaut hors-ligne, `OLLAMA_LOCAL` ou BYOK avec anonymisation stricte).

---

## Architecture modulaire (v4.0)

La version 4.0 découpe l'intégralité du projet en **24 modules Gradle isolés et strictement acycliques** (`settings.gradle.kts`) :

* **Zéro** dépendance `:features:* -> :features:*` (navigation inter-features par callbacks typés dans `:app`).
* **Zéro** dépendance `:engines:* -> :features:*` ni `:core:* -> :engines:*`.
* **Noyaux pure JVM** (`:core:core-model`, `:engines:engine-bus`, `:engines:engine-spatial-rf`) sans aucun import Android SDK.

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

<details>
<summary><strong>Inventaire complet des 24 modules Gradle</strong></summary>

| Couche | Module Gradle | Rôle principal |
| :--- | :--- | :--- |
| **App (1)** | `:app` | Coquille DI, `MainActivity` Single-Activity, navigation typée, signature release & R8 |
| **Core (4)** | `:core:core-model` *(JVM)* | Modèles DTO `@JsonModel`, `AppResult`, `EngineContract`, `EngineState` |
| **Core** | `:core:core-system` | Garde permissions, coordinateurs OS, `SafeCoroutineScope`, `SystemPreflightEngine`, logs crash |
| **Core** | `:core:core-storage` | `AppDatabase` SQLite WAL unifiée, réglages JSON atomiques (`MapperSettings`), `OuiLookupRepository`, Keystore |
| **Core** | `:core:core-ui` | `PingLynxTheme` (Dark Industrial / Light High Contrast, `RfColorRamp`), `SafeFeatureHost`, primitives Compose |
| **Engines (8)** | `:engines:engine-bus` *(M0 · JVM)* | Bus réactif typé `StateFlow`/`SharedFlow` pour la télémétrie inter-moteurs |
| **Engines** | `:engines:engine-radio` *(M1)* | Wi-Fi 2.4/5/6 GHz, décodage IEs & spectre, Cellulaire (NetMonster + fallback), BLE, Roaming MOS 5 Hz |
| **Engines** | `:engines:engine-network` *(M2)* | Découverte LAN (44 types), sondes TCP 3-états, SNMP, SSH/Telnet, DNS/RDAP, `iperf3` natif, HTTP LAN |
| **Engines** | `:engines:engine-tracking` *(M3)* | Tracking 3-niveaux (`ARCore Optional → CameraX Native VIO → PDR anti-métal`), coordinateur CameraX unique |
| **Engines** | `:engines:engine-spatial-rf` *(M4 · JVM)* | Heatmaps IDW (`FloatArray`), grilles Δ dB, COST-231, presets ETSI BE, recalage affine GPS |
| **Engines** | `:engines:engine-security` *(M5)* | Audit sécurité RF passif, Privacy Shield (trackers BLE, IR, EMF), gardes SSRF, coffre Wi-Fi Keystore |
| **Engines** | `:engines:engine-export` *(M6)* | Export v2.0 hors-ligne (HTML/PDF/JSON/MD/GeoJSON/ZIP via SAF) et overlay `base.esx` immuable |
| **Engines** | `:engines:engine-ai` *(M7)* | `SmartDiagnoseEngine` (A–F), orchestrateur `PingLynxAiOrchestrator` (7 outils lecture seule), local / Ollama / BYOK |
| **Features (11)** | `:features:feature-settings` *(F1)* | 9 sections / 113 clés validées, 4 profils terrain, preflight 1-clic & lanceur harness |
| **Features** | `:features:feature-dashboard` *(F2)* | Dashboard Statut dual Simple / Pro, stabilité routeur %, tuiles d'actions rapides |
| **Features** | `:features:feature-analyzer` *(F3)* | Analyseur RF multi-radio (Wi-Fi, Spectre, Cellulaire, BLE), notation canaux 1–5★, HUD flottant optionnel |
| **Features** | `:features:feature-net-diag` *(F4)* | Ping, Traceroute, DNS/RDAP, Ethernet USB, Sites Monitor, Conso Data, Automations |
| **Features** | `:features:feature-speedtest` *(F5)* | Speedtest WAN et `iperf3` LAN natif (`libiperf3_exec.so`) |
| **Features** | `:features:feature-lan-discovery` *(F6)* | Deep Scanner, Port Scan, UPnP/mDNS, NetBIOS/LLMNR, IP Geo, MAC/OUI, Topologie 2D/3D, Network Guard |
| **Features** | `:features:feature-mapper` *(F7a)* | Mapper RF live AR/VIO/PDR, Δ dB, AP-on-a-Stick, simulateur COST-231, pins photo WebP, export groupé |
| **Features** | `:features:feature-projects-esx` *(F7b)* | Gestionnaire multi-étages `.esx` avec import/export transactionnel |
| **Features** | `:features:feature-sysadmin-tools` *(F8)* | Hub 24 outils, SSH/Telnet, SNMP, WoL, Transfert Wi-Fi LAN, calculateurs VLSM/PoE/RF, QR Wi-Fi, Coffre, Guide Routeurs |
| **Features** | `:features:feature-privacy-shield` *(F9)* | Privacy Shield (5 onglets) & Audit Sécurité RF |
| **Features** | `:features:feature-ai-assistant` *(F10)* | Interface Smart Diagnose & chat PingLynx AI hybride |

</details>

Spécifications complètes : **[ARCHITECTURE_GUIDE.md](docs/ARCHITECTURE_GUIDE.md)** · **[FEATURES_SPEC.md](docs/FEATURES_SPEC.md)** · **[FEATURES.md](docs/FEATURES.md)** · **[SETTINGS.md](docs/SETTINGS.md)**.

---

## Catalogue des 24 outils

| Catégorie | Nb | Outils inclus |
| :--- | :---: | :--- |
| **Découvrir** | 6 | Port Scanner TCP 3-états (`OPEN`/`CLOSED`/`FILTERED`) · UPnP/mDNS · NetBIOS/LLMNR/IPv6 · SNMP v1/v2c/v3 & MIB-II/dot11 · IP Geolocation/ASN (opt-in HTTPS) · MAC/OUI offline |
| **Diagnostiquer** | 7 | Smart Diagnose (A–F) · Speedtest WAN/LAN (`iperf3` natif) · Ping · Traceroute · DNS & RDAP · Sites Uptime Monitor · Consommation Data |
| **Gérer & Sysadmin** | 6 | Terminal SSH/Telnet (pin SHA-256) · Wake-on-LAN · Transfert Wi-Fi LAN (PIN 6 chiffres) · Automations planifiées · Calculateurs VLSM / PoE / RF & Fresnel · Wi-Fi QR offline |
| **Sécurité & Coffre** | 5 | Privacy Shield (Caméras, Trackers BLE, Radar, EMF, IR) · Audit Sécurité RF · Coffre Wi-Fi AES-256-GCM · Guide Routeurs (55+ modèles) · Pont Capture `PCAPdroid` (Intent + SAF) |

---

## Sécurité & Confidentialité

* **Local-first & zéro télémétrie** : aucune publicité, aucun traceur analytique, aucun SDK de crash cloud, aucun backend développeur et zéro Google Play Services.
* **Secrets matériels uniquement** : identifiants SSH, coffre Wi-Fi, UniFi, SNMP et clés API IA chiffrés exclusivement dans **Android Keystore (`AES-256-GCM`)**, jamais écrits dans les réglages, backups, logs ou exports.
* **Garde IA & anti-SSRF** : moteur de règles local par défaut ; anonymisation configurable (`NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD`) et validation SSRF (`AiEndpointGuard`) avant tout appel Ollama ou BYOK.
* **Transfert HTTP LAN durci** : écoute strictement sur l'IP Wi-Fi RFC1918 active (jamais `0.0.0.0`), PIN rotatif à 6 chiffres, blocage après 5 échecs, protection anti-traversée de chemin canonique et limite `100 MiB`.
* **Exports SAF 100 % autonomes** : rapports HTML/PDF/JSON/MD/GeoJSON/ZIP/`.esx` sans CDN, police ni script externe ; les archives `base.esx` importées restent strictement immuables.

Détails complets : **[SECURITY.md](SECURITY.md)** · **[docs/privacy-policy.md](docs/privacy-policy.md)**.

---

## Démarrage rapide

### 1. Installer et vérifier l'APK Release

Téléchargez `PingLynx-v4.0.0-release.apk` et `SHA256SUMS` depuis la **[Release GitHub v4.0.0](https://github.com/Utaku08/PingLynx/releases/tag/v4.0.0)** :

```sh
# Vérifier l'empreinte SHA-256
sha256sum -c SHA256SUMS

# Vérifier la signature cryptographique APK v2
apksigner verify --verbose --print-certs PingLynx-v4.0.0-release.apk

# Installer sur Android 11+ (API 30–36)
adb install -r PingLynx-v4.0.0-release.apk
```

*(Optionnel, sans Root)* Autoriser la désactivation 1-clic du bridage des scans Wi-Fi depuis le Preflight :

```sh
adb shell pm grant io.pinglynx.app android.permission.WRITE_SECURE_SETTINGS
```

### 2. Compiler et tester depuis les sources

**Prérequis :** JDK 21 · Android SDK 36 (`minSdk = 30`, `targetSdk = 36`) · Gradle Wrapper inclus (`./gradlew`).

```sh
# Cloner le dépôt
git clone https://github.com/Utaku08/PingLynx.git
cd PingLynx

# Compiler et exécuter toute la suite de tests JVM (24 modules)
./gradlew testDebugUnitTest --console=plain

# Lancer l'analyse statique Lint
./gradlew lintDebug

# Construire l'APK debug isolé (io.pinglynx.app.debug)
./gradlew assembleDebug

# Construire l'APK release (minify + shrinkResources)
./gradlew assembleRelease

# Optionnel : build de validation R8 isolé
./gradlew assembleR8Validation -Pr8Validation
```

> La signature release utilise `keystore.properties` (ignoré par Git) ou les variables d'environnement `PINGLYNX_KEYSTORE_PATH`, `PINGLYNX_KEYSTORE_PASS`, `PINGLYNX_KEY_ALIAS` et `PINGLYNX_KEY_PASS`.

---

## Feuille de route

* [x] **v4.0.0** — Architecture Gradle acyclique 24 modules (`M0..M7` + `F1..F10`), frontières anti-crash `SafeFeatureHost`, Export Engine v2.0 et durcissement R8 par module.
* [ ] **v4.1** — Alignement natif 16 KB (`libiperf3_exec.so` & ARCore) vérifié pour Android 15–17 et campagne complète sur Engine Harness matériel.
* [ ] **v4.2** — Métadonnées de build reproductible F-Droid / IzzyOnDroid, enrichissement du catalogue AP entreprise et télémétrie Wi-Fi 7 MLO / 6 GHz étendue.

---

## Gouvernance & Licence

* **[LICENSE](LICENSE)** — Distribué sous licence **MIT** (dépendances FOSS propres : MIT / Apache-2.0 / BSD uniquement, zéro code GPL intégré).
* **[CHANGELOG.md](CHANGELOG.md)** — Historique complet au format Keep a Changelog.
* **[SECURITY.md](SECURITY.md)** — Versions supportées et signalement responsable.
* **[CONTRIBUTING.md](CONTRIBUTING.md)** — Guide de contribution et règles de modularité.
* **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)** — Mentions et licences tierces.
