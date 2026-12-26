<div align="center">

<img src="docs/assets/pinglynx-logo.svg" width="128" height="128" alt="PingLynx Logo" />

# PingLynx

**Suite industrielle 100 % offline-first de cartographie RF, diagnostic réseau multi-radio et outils sysadmin pour Android 11+.**

![Android 11+](https://img.shields.io/badge/Android-11%2B%20(API%2030--36)-00E676?style=flat-square&logo=android&logoColor=white)
![Kotlin Compose](https://img.shields.io/badge/Kotlin%202.2-Jetpack%20Compose%20M3-00E5FF?style=flat-square&logo=kotlin&logoColor=white)
![MIT License](https://img.shields.io/badge/License-MIT-blue?style=flat-square)
![Offline First](https://img.shields.io/badge/100%25-Offline--First-0B0F14?style=flat-square)
![Play Store Free](https://img.shields.io/badge/GMS-Play--Store--Free-00E676?style=flat-square)
![Release v3.0.0](https://img.shields.io/badge/Release-v3.0.0-00E5FF?style=flat-square)

[Genèse](#-genèse--motivation) ·
[Galerie](#-galerie-visuelle-complète) ·
[Architecture](#-architecture-technique) ·
[Fonctionnalités](#-inventaire-structuré-des-fonctionnalités) ·
[Réglages & Profils](#-réglages--profils-terrain) ·
[Installation](#-installation--déploiement) ·
[Sécurité](#-sécurité--confidentialité)

</div>

---

## Genèse & Motivation

PingLynx est né d'un besoin terrain concret : réaliser des **audits RF et diagnostics réseau fiables dans un site industriel de plus de 150 m** saturé de **structures métalliques, rayonnages haute densité et tubes en fer**.

Dans ce type d'environnement, les outils grand public échouent sur cinq points précis :

| Contrainte terrain | Réponse d'ingénierie dans PingLynx |
| :--- | :--- |
| **Multipath & cages de Faraday** (atténuation 15–20 dB sur acier) | Interpolation **IDW masquée** (`FloatArray` zéro allocation), grille différentielle **Δ dB**, simulateur prédictif multi-murs **COST-231** (`Placo`, `Brique`, `Béton`, `Rack/Tube Métal`, `Bac Acier`). |
| **Boussole magnétique faussée par le fer** | Mode **PDR gyroscopique anti-métal** (`antiMetalGyroOnly = true`) et pipeline optique **CameraX Native VIO** sans dépendre du magnétomètre. |
| **Absence de GPS indoor** | Tracking autonome 3-niveaux + recalage affine par ancres (`GeoAffineTransform`, RMSE vérifiée). |
| **Bridage Android des scans Wi-Fi** (4 scans / 2 min) | **Preflight 1-clic** détectant la limitation avec levée sans Root via `WRITE_SECURE_SETTINGS`. |
| **Terminaux durcis / sans Google Play Services** | Cœur **Play-Store-Free** : repli automatique `ARCore Optional -> CameraX Native VIO -> PDR anti-métal`. |

---

## Galerie Visuelle Complète

Les captures ci-dessous sont organisées par flux opérationnel (`scripts/organize_screens.sh` génère `docs/screenshots/01..15-*.jpg` depuis les originaux locaux).

| Dashboard Statut (Simple / Pro) | Smart Diagnose & Network Story | Analyseur RF & Spectre |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/01-dashboard-statut.jpg" width="240" alt="Dashboard Statut Simple/Pro" />](docs/screenshots/01-dashboard-statut.jpg) | [<img src="docs/screenshots/02-smart-diagnose.jpg" width="240" alt="Smart Diagnose et Network Story" />](docs/screenshots/02-smart-diagnose.jpg) | [<img src="docs/screenshots/03-analyseur-rf-wifi.jpg" width="240" alt="Analyseur RF et Spectre Wi-Fi" />](docs/screenshots/03-analyseur-rf-wifi.jpg) |
| Tableau de bord dual Simple/Pro avec qualité Wi-Fi 6, jauge de stabilité routeur et actions rapides personnalisables. | Diagnostic automatisé en 4 étapes (Wi-Fi, passerelle, WAN/DNS, sécurité RF) avec notes A–F par usage. | Inventaire radio temps réel 2.4/5/6 GHz, largeur de canal, RSSI, sécurité WPA et onglets Spectre, Cellulaire & BLE. |

| Découverte LAN (/24) | Découverte LAN ciblée (/30) | Topologie Réseau 2D/3D |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/04-decouverte-lan-hotes.jpg" width="240" alt="Découverte LAN /24" />](docs/screenshots/04-decouverte-lan-hotes.jpg) | [<img src="docs/screenshots/05-decouverte-lan-cidr.jpg" width="240" alt="Découverte LAN /30" />](docs/screenshots/05-decouverte-lan-cidr.jpg) | [<img src="docs/screenshots/06-topologie-reseau-2d-3d.jpg" width="240" alt="Topologie Réseau 2D/3D" />](docs/screenshots/06-topologie-reseau-2d-3d.jpg) |
| Scanner de sous-réseau CIDR avec recherche IP/vendeur et filtres protocoles rapides (SSH, HTTP, SMB, UBNT, Printer). | Ciblage de plage CIDR personnalisée pour audits rapides sur sous-réseaux restreints. | Cartographie interactive des nœuds LAN par statut (Connu, Surveillé, Inconnu, Hors ligne). |

| Network Guard | Mapper RF & Heatmap IDW | Mapper RF — Grille & Export SAF |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/07-network-guard.jpg" width="240" alt="Network Guard" />](docs/screenshots/07-network-guard.jpg) | [<img src="docs/screenshots/08-mapper-heatmap-rf.jpg" width="240" alt="Mapper RF et Heatmap IDW" />](docs/screenshots/08-mapper-heatmap-rf.jpg) | [<img src="docs/screenshots/09-mapper-export-saf.jpg" width="240" alt="Mapper RF Grille et Export SAF" />](docs/screenshots/09-mapper-export-saf.jpg) |
| Surveillance périodique configurable (1h à 24h), suivi des hôtes connus/inconnus et alertes de déconnexion. | Relevé multi-étages avec heatmap RSSI/Diff/Drops/GSM, ancrage GPS (1/3), import de plan et diff Avant/Après. | Superposition grille/plan et export hors-ligne vers le dossier SAF `Documents/PingLynx`. |

| Hub Outils — Découvrir (Tous 24) | Hub Outils — Filtre Découvrir | Hub Outils — Diagnostiquer (7) |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/10-outils-decouvrir.jpg" width="240" alt="Hub Outils Découvrir tous les 24 outils" />](docs/screenshots/10-outils-decouvrir.jpg) | [<img src="docs/screenshots/11-outils-decouvrir-filtre.jpg" width="240" alt="Hub Outils filtre Découvrir" />](docs/screenshots/11-outils-decouvrir-filtre.jpg) | [<img src="docs/screenshots/12-outils-diagnostiquer.jpg" width="240" alt="Hub Outils Diagnostiquer" />](docs/screenshots/12-outils-diagnostiquer.jpg) |
| Boîte à outils sysadmin unifiée (24 outils) : Port Scanner 3-états, UPnP/mDNS, NetBIOS/LLMNR, SNMP/MIB, IP Geo & MAC/OUI. | Vue filtrée sur les 6 sondes de découverte réseau avec badges Pro (SNMP v1/v2c/v3 GET/WALK). | Smart Diagnose, Speedtest WAN/LAN (`iperf3` natif), Ping, Traceroute, DNS & RDAP et supervision de sites. |

| Hub Outils — Gérer & Sysadmin (6) | Hub Outils — Sécurité & Coffre (5) | Paramètres PingLynx |
| :---: | :---: | :---: |
| [<img src="docs/screenshots/13-outils-gerer-sysadmin.jpg" width="240" alt="Hub Outils Gérer et Sysadmin" />](docs/screenshots/13-outils-gerer-sysadmin.jpg) | [<img src="docs/screenshots/14-outils-securite-coffre.jpg" width="240" alt="Hub Outils Sécurité et Coffre" />](docs/screenshots/14-outils-securite-coffre.jpg) | [<img src="docs/screenshots/15-parametres-exhaustifs.jpg" width="240" alt="Paramètres exhaustifs PingLynx" />](docs/screenshots/15-parametres-exhaustifs.jpg) |
| Terminal SSH/Telnet (pin SHA-256 & Keystore), Wake-on-LAN, Transfert Wi-Fi LAN avec PIN 6 chiffres et Automations. | Privacy Shield (trackers BLE, caméras IR, EMF), Audit Sécurité RF, Coffre Wi-Fi AES-256-GCM et Guide Routeurs (55+ modèles). | Préréglages terrain (Entrepôt Métal, Bureau, Extérieur, Diag Rapide) et 9 sections de configuration détaillées. |

---

## Architecture Technique

Application **Single-Activity 100 % Jetpack Compose Material 3** (`PingLynxTheme` Dark Industrial / Light High Contrast, zéro XML layout, zéro `Fragment`, zéro GMS).

```mermaid
flowchart TD
    UI["MainActivity (100% Compose M3 / PingLynxTheme)"] --> T1["Onglet Statut (Simple/Pro + .esx)"]
    UI --> T2["Onglet Réseau (RF/Cell/BLE, LAN, Guard)"]
    UI --> T3["Onglet Mapper (Heatmaps, Simu, Roaming)"]
    UI --> T4["Onglet Outils (24 outils + calculateurs)"]
    UI --> TB["TopBar (Preflight 1-Clic, PingLynx AI, Paramètres)"]

    T3 --> TRK["Tracking 3-Niveaux"]
    TRK --> AR["ARCore Optional"]
    TRK --> VIO["CameraX Native VIO"]
    TRK --> PDR["PDR Gyro Anti-Métal"]

    T3 --> RF["Moteurs RF & Prédictif"]
    RF --> IDW["IdwHeatmapEngine (FloatArray + Δ dB)"]
    RF --> COST["WallAttenuationEngine (COST-231 / ETSI BE)"]
    RF --> ROAM["RoamingStressEngine (5 Hz MOS / 11r-k-v)"]

    T2 --> NET["Réseau & Sécurité"]
    NET --> SCAN["Deep Scanner (44 types + 3-états TCP)"]
    NET --> TOPO["Topologie 2D/3D + NetworkGuardWorker"]
    NET --> PRIV["Privacy Shield (5 onglets)"]

    TB --> AI["Intelligence Hybride"]
    AI --> DIAG["SmartDiagnoseEngine (4 étapes, A-F)"]
    AI --> ORCH["PingLynxAiOrchestrator (7 outils read-only)"]
    ORCH --> LLM["Offline Expert / Ollama / BYOK anonymisé"]

    IDW --> EXP["Exports SAF 100% Offline"]
    COST --> EXP
    ROAM --> EXP
    T1 --> EXP
    EXP --> FILES[".esx immuable · HTML · PDF · JSON · MD · GeoJSON · ZIP"]

    UI --> STORE["SQLite WAL + Android Keystore (AES-256-GCM)"]
```

---

## Inventaire Structuré des Fonctionnalités

| Zone | Composants clés | Référence technique |
| :--- | :--- | :--- |
| **Onglet 1 — Statut** | Dashboard dual Simple/Pro, Router Stability %, actions rapides, projets `.esx` multi-étages | [docs/FEATURES.md](docs/FEATURES.md#1-tableau-de-bord-statut--projets-esx) |
| **Onglet 2 — Réseau** | Spectre Wi-Fi 2.4/5/6 GHz, Cellulaire 4G+/5G, BLE, Ethernet, Deep Scanner (44 types), Topologie 2D/3D, Network Guard | [docs/FEATURES.md](docs/FEATURES.md#5-analyseur-multi-radio--diagnostics-filaires) |
| **Onglet 3 — Mapper** | Tracking 3-niveaux, IDW + Δ dB, COST-231 / ETSI BE, AP-on-a-Stick, pins WebP, Roaming 5 Hz MOS | [docs/FEATURES.md](docs/FEATURES.md#3-cartographie-rf--idw--dB-ap-on-a-stick--cost-231) |
| **Onglet 4 — Outils** | 24 outils catalogués + calculateurs inline (VLSM, PoE, RF/Fresnel, Wi-Fi QR) + pont `PCAPdroid` | [docs/FEATURES.md](docs/FEATURES.md#9-suite-pro-sysadmin-24-outils--calculateurs-inline) |
| **TopBar** | Preflight 1-clic (anti-bridage Wi-Fi), **PingLynx AI** hybride, **Paramètres** (9 sections / 113 clés) | [docs/FEATURES.md](docs/FEATURES.md#8-smart-diagnose--pinglynx-ai-hybride) |

<details>
<summary><strong>Onglet Statut & Projets <code>.esx</code></strong></summary>

- Bascule persistée **Simple / Pro** avec jauge de stabilité routeur (RTT, gigue, perte, variance RSSI).
- Ruban d'actions rapides épinglables (`Smart Diagnose`, `Projets .esx`, `Deep Scan`, `Speedtest`, `Privacy Shield`, `PingLynx AI`).
- Projets multi-étages avec conservation intégrale des archives `.esx` importées (`base.esx` immuable, ajout en overlay sans décoder les mesures opaques).

</details>

<details>
<summary><strong>Onglet Réseau, Network Guard & Privacy Shield</strong></summary>

- Analyseur radio temps réel **2.4 / 5 / 6 GHz** (largeurs de canal, RSSI, sécurité WPA/WPA2/WPA3/OWE, IE bruts), notation canaux **1–5★** et audit sécurité RF passif (Rogue AP, Evil Twin, WEP, Open, WPS, PMF, fuite périmétrique).
- Télémétrie **Cellulaire** (4G+ CA, 5G NSA/SA, eNB/gNB, SINR, CQI, TA) et **BLE**.
- **Deep Scanner** multi-protocoles (ARP, mDNS, UPnP, UBNT, NetBIOS/LLMNR, SNMP, IPv6 EUI-64, bannières) classant **44 types concrets** d'appareils dans 9 catégories.
- **Topologie 2D/3D** interactive et **Network Guard** planifié (`WorkManager`, 1h à 24h ou heure fixe).
- **Privacy Shield** (5 onglets : Caméras IP, Trackers BLE, Radar de proximité, EMF, Inspection IR).

</details>

<details>
<summary><strong>Onglet Mapper RF, AP-on-a-Stick & Simulateur Prédictif</strong></summary>

- Tracking automatique 3-niveaux : `ARCore Optional` → `CameraX Native VIO` → `PDR Anti-Métal`.
- Heatmaps **IDW** (`FloatArray` zéro allocation) avec palettes daltoniennes (`Thermal`, `Viridis`, `Turbo`, `High Contrast`) et mode **Diff Avant/Après (Δ dB)**.
- **Simulateur prédictif multi-murs** COST-231 avec catalogue **ETSI Belgique** (`U7-LR`, `U7-Outdoor`, `U6-LR`, `U7-Pro`, `U7-Industrial`).
- **Roaming Stress Engine** à 5 Hz (MOS ITU-T G.107, décodage 802.11r/k/v), fusion **AP-on-a-Stick**, pins photo **WebP** et exports **SAF** 100 % offline (`.esx`, HTML interactif + lightbox, PDF, JSON, Markdown, GeoJSON, ZIP).

</details>

<details>
<summary><strong>Onglet Outils & TopBar (Preflight, PingLynx AI, Paramètres)</strong></summary>

- **Découvrir (6)** : Port Scanner TCP 3-états, UPnP/mDNS, NetBIOS/LLMNR, SNMP v1/v2c/v3 & MIB-II/dot11, IP Geolocation (opt-in HTTPS), MAC/OUI offline.
- **Diagnostiquer (7)** : Smart Diagnose, Speedtest WAN/LAN (`iperf3` natif), Ping, Traceroute, DNS & RDAP, Sites Monitor, Conso Data.
- **Gérer (6)** : Terminal SSH/Telnet (JSch BSD-3-Clause, pin SHA-256, Keystore), Wake-on-LAN, Transfert Wi-Fi LAN (IP Wi-Fi + PIN 6 chiffres), Automations, Calculateurs VLSM/PoE/RF, Wi-Fi QR offline.
- **Sécurité & Coffre (5)** : Privacy Shield, Audit Sécurité RF, Coffre Wi-Fi AES-256-GCM, Guide Routeurs (55+ modèles BE/EU/Global), Capture PCAP via Intent `PCAPdroid` (SAF).
- **TopBar** : Preflight 1-clic, **PingLynx AI** (Règles locales / Ollama / BYOK avec 7 outils lecture seule et anonymisation), Paramètres exhaustifs.

</details>

Documentation technique détaillée : **[docs/FEATURES.md](docs/FEATURES.md)**.

---

## Réglages & Profils Terrain

PingLynx expose **9 sections** et **113 clés persistées atomiquement** (`mapper_settings.json`, zéro secret). Quatre profils 1-clic préconfigurent immédiatement l'application selon le site :

| Profil | Scan Wi-Fi | Tracking | Anti-Métal | Seuil zone morte | Exposant `n` | Cellule IDW | Usage cible |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| **Entrepôt Métallique** (`METAL_WAREHOUSE`) | `1200 ms` | `AUTO_AR_VIO_PDR` | Oui (gyro seul) | `-75 dBm` | `2.8` | `1.0 m` | Sites >150 m, racks acier |
| **Bureau** (`OFFICE`) | `1500 ms` | `AUTO_AR_VIO_PDR` | Non | `-70 dBm` | `3.5` | `0.75 m` | Cloisons, béton, open space |
| **Extérieur** (`OUTDOOR`) | `2000 ms` | `GPS` | Non | `-80 dBm` | `2.0` | `2.0 m` | Cours, parkings, liaisons |
| **Diagnostic Rapide** (`QUICK_DIAG`) | `1000 ms` | `PDR_ONLY` | (inchangé) | (inchangé) | (inchangé) | (inchangé) | Audit éclair (BLE `LOW_LATENCY`, spectre 10 Hz, LAN 48 threads) |

Référence complète clé par clé : **[docs/SETTINGS.md](docs/SETTINGS.md)**.

---

## Installation & Déploiement

### 1. APK Release (recommandé)
Téléchargez le dernier APK depuis **GitHub Releases**, puis installez via ADB :

```sh
adb install -r PingLynx-v3.0.0.apk
```

### 2. Activer le bouton 1-clic anti-limitation Wi-Fi (sans Root)
Pour autoriser PingLynx à désactiver directement le bridage Android *Wi-Fi scan throttling* (4 scans / 2 min) :

```sh
adb shell pm grant io.pinglynx.app android.permission.WRITE_SECURE_SETTINGS
```

### 3. Compiler depuis les sources
Prérequis : **JDK 21**, **Android SDK 36**, **Gradle wrapper** inclus.

```sh
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleRelease
```

Pour un build de développement séparé (`io.pinglynx.app.debug`) :

```sh
./gradlew assembleDebug
```

---

## Sécurité & Confidentialité

- **100 % local-first** : zéro pub, zéro analytics, zéro backend développeur, zéro Google Play Services.
- **Secrets matériels** : identifiants SSH, coffre Wi-Fi, UniFi, SNMP et clés API IA chiffrés exclusivement dans **Android Keystore (`AES-256-GCM`)** — jamais écrits dans les réglages, sauvegardes, logs ou exports.
- **Exports sous contrôle SAF** : aucune écriture hors stockage privé sans sélection explicite de dossier (`DocumentFile`).
- **IA hybride maîtrisée** : moteur expert local par défaut ; anonymisation configurable (`NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD`) et garde SSRF avant toute requête externe.
- **Transfert Wi-Fi LAN durci** : écoute strictement sur l'IP Wi-Fi RFC1918 (jamais `0.0.0.0`), PIN rotatif à 6 chiffres, blocage après 5 échecs et vérification anti-traversée de chemin canonique.

Documents : **[SECURITY.md](SECURITY.md)** · **[docs/privacy-policy.md](docs/privacy-policy.md)** · **[docs/ethernet-diagnostics.md](docs/ethernet-diagnostics.md)** · **[CHANGELOG.md](CHANGELOG.md)** · **[CONTRIBUTING.md](CONTRIBUTING.md)** · **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)** · **[LICENSE](LICENSE)** (MIT).
