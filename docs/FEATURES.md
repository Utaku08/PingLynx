# PingLynx — Documentation Technique des Fonctionnalités

Référence technique détaillée des moteurs embarqués dans **PingLynx v3.0.0** (`io.pinglynx.app`, Android 11+ / API 30–36, 100 % Compose M3, zéro GMS).

---

## 1. Tableau de bord Statut & Projets `.esx`

- **Modes de vue (`DashboardMode`)** : bascule persistée `SIMPLE` / `PRO` avec métriques temps réel (lien Wi-Fi, bande, largeur de canal, PHY Rx/Tx, RSSI).
- **Router Stability %** : score glissant agrégeant RTT, gigue, perte de paquets et variance RSSI sur fenêtre circulaire.
- **Actions rapides personnalisables (`QuickActionId`)** : tuiles réorganisables (`SMART_DIAGNOSE`, `ESX_PROJECTS`, `DEEP_SCAN`, `SPEEDTEST`, `PRIVACY_SHIELD`, `PINGLYNX_AI`).
- **Projets multi-étages `.esx`** :
  - **Nouveaux projets** : génération complète du sous-ensemble `.esx` (JSON, plans, notes, pistes Wi-Fi binaires big-endian `02 01`).
  - **Projets importés** : archive source `base.esx` conservée **immuable** ; les ajouts PingLynx sont superposés en overlay sans décoder ni régénérer les mesures Wi-Fi ou spectre d'origine.

---

## 2. Tracking Hybride 3-Niveaux & Recalage Géographique

Chaîne de repli automatique adaptée aux entrepôts métalliques et terminaux dé-Googlisés :

| Niveau | Moteur | Conditions / Caractéristiques |
| :---: | :--- | :--- |
| **1** | **ARCore Optional** | Déclaré `com.google.ar.core=optional` ; aucune dépendance obligatoire Play Services. |
| **2** | **CameraX Native VIO** | Odométrie visuelle locale : résolutions `QVGA (320×240)`, `VGA (640×480)`, `HD (1280×720)`, `10–60 FPS`. |
| **3** | **PDR Anti-Métal** | Comptage de pas calibrable (`stepLengthCm`, 30–150 cm) + gyroscope seul (`antiMetalGyroOnly = true`) pour éliminer la dérive magnétique près des rayonnages acier. |

- **Ancrage GPS affine (`GeoAffineTransform`)** : recalage sur plan à partir d'ancres GPS filtrées (`gpsMaxAccuracyM`, défaut `8.0 m`) avec vérification d'erreur quadratique (`affineRmseToleranceM`, défaut `2.5 m`).

---

## 3. Cartographie RF : IDW, Δ dB, AP-on-a-Stick & COST-231

### Moteur IDW (`IdwHeatmapEngine`)
- Calculs sur buffers `FloatArray` (zéro allocation en boucle chaude, budget rendu ≤ 16–25 ms).
- Paramètres : pas de grille (`idwCellSizeM`), exposant de pondération (`idwPowerP`), rayon de masquage (`idwMaskRadiusM`).
- Palettes adaptées au daltonisme : `THERMAL`, `VIRIDIS`, `TURBO`, `HIGH_CONTRAST`.
- **Mode Diff Avant/Après (`computeDeltaGrid`)** : soustraction dB cellule par cellule entre deux relevés du même étage.

### Simulateur Prédictif Multi-Murs (`WallAttenuationEngine` & `ApCatalog`)
Atténuation par traversée de mur (**COST-231**) :

| Matériau (`WallMaterial`) | Perte unitaire (dB) |
| :--- | :---: |
| `PLACO` (Placo) | `3 dB` |
| `BRIQUE` (Brique) | `8 dB` |
| `BETON` (Béton) | `12 dB` |
| `METAL_RACK` (Rack / Tube Métal) | `15 dB` |
| `BAC_ACIER` (Bac Acier) | `20 dB` |

Limites réglementaires **ETSI Belgique (`EtsiBelgiumLimits`)** appliquées si `etsiPowerEnforcement = true` :

| Bande / Sous-bande | Norme ETSI | EIRP max |
| :--- | :--- | :---: |
| 2.4 GHz | EN 300 328 | `20.0 dBm` (100 mW) |
| 5 GHz UNII-1/2A | EN 301 893 | `23.0 dBm` (200 mW) |
| 5 GHz UNII-2C (canaux 100–140, DFS+TPC) | EN 301 893 | `30.0 dBm` (1 W) |
| 5 GHz SRD | EN 301 893 | `14.0 dBm` (25 mW) |
| 6 GHz LPI (indoor) | EN 303 687 | `23.0 dBm` (200 mW) |

Profils intégrés (`ApCatalog`) : **`U7-LR`** (omni, 802.3af, 14 W), **`U7-Outdoor`** (directionnel 45°/90°, F/B 20 dB, IP66, 802.3at, 19 W), **`U6-LR`** (omni, IP54, 16.5 W), **`U7-Pro`**, **`U7-Industrial`**, ainsi que profils personnalisés via `customApProfilesJson`.

### AP-on-a-Stick, Pins Photo & Exports Offline SAF
- **AP-on-a-Stick** : fusion multi-sessions pour simuler la couverture complète avant câblage définitif.
- **Pins photo WebP** : redimensionnement borné (`photoMaxWidthPx`, défaut `1280 px`) et compression WebP (`photoWebpQuality`, défaut `78`).
- **Formats exportables via SAF (`Documents/PingLynx/`)** : `.esx`, **HTML interactif** 100 % autonome (zéro CDN, lightbox intégrée), **PDF** natif (`PdfDocument`), **JSON**, **Markdown**, **GeoJSON**, **ZIP** multi-étages.

---

## 4. Roaming Stress Engine (5 Hz, E-Model MOS & 802.11r/k/v)

- **Cadence de sonde** : `5 Hz` (`200 ms`, configurable `1–10 Hz`), timeout `180 ms`, fenêtre glissante `25` sondes (`5 s`).
- **Seuil de handover transparent** : `≤ 150 ms`.
- **Qualité voix ITU-T G.107 (E-Model MOS)** : calcul pur Kotlin sans dépendance native, alerte sous `roamMosAlertThreshold` (défaut `3.5`).
- **Décodage passif des IE 802.11r/k/v** :
  - `IE 48` (RSN)
  - `IE 54` (MDE — Mobility Domain Element)
  - `IE 55` (FTE — Fast Transition Element)
  - `IE 70` (RM Capabilities — 802.11k)
  - `IE 127` (Extended Capabilities — 802.11v)

---

## 5. Analyseur Multi-Radio & Diagnostics Filaires

- **Wi-Fi & Spectre** : bandes 2.4 / 5 / 6 GHz, géométrie de canaux, résolution OUI offline (`oui_compact.tsv`), notation canaux **1–5★** (congestion + interférence adjacente ACI).
- **Audit Sécurité RF passif** : détection Rogue AP, Evil Twin, WEP, réseaux ouverts, WPA1/TKIP, WPS actif, PMF absent, fuite de signal périmétrique (`leakageThresholdDbm`).
- **Cellulaire** : moteur hybride `NetMonster Core` + fallback Android (4G+ CA, 5G NSA/SA, eNB/gNB, SINR, CQI, Timing Advance, cellules voisines).
- **BLE** : profils `LOW_POWER`, `BALANCED`, `LOW_LATENCY`, filtre RSSI minimal.
- **Ethernet USB / Filaires** : détection USB Host VID:PID, lien/vitesse/duplex, IPv4/IPv6, ICMP, TCP 53/443, DNS sans cache, HTTPS HEAD. Détails complets : [docs/ethernet-diagnostics.md](ethernet-diagnostics.md).

---

## 6. Deep Scanner (44 Types), Topologie 2D/3D & Network Guard

### Découverte multi-protocoles
- `ARP`, `mDNS` (Bonjour), `UPnP/SSDP`, `UBNT`, `NetBIOS/LLMNR`, `SNMP v2c` (BER), `IPv6 EUI-64`, récupération de bannières (SSH/HTTP/TLS-CN).
- Scanner TCP **3-états** : `OPEN`, `CLOSED`, `FILTERED`.

### Classification (`DeviceClassifierEngine`)
**9 catégories** couvrant **44 types concrets** (+ `UNKNOWN`) :

| Catégorie (`DeviceCategory`) | Exemples de types détectés |
| :--- | :--- |
| `NETWORK_INFRA` | Routeur/Gateway, Switch managé, Point d'accès, Firewall/UTM, Modem/ONT, Nœud Mesh |
| `COMPUTE_SERVER` | NAS, Serveur, Hyperviseur, SBC (Raspberry Pi, etc.) |
| `PERSONAL_MOBILE` | PC Windows, Mac, Linux, Chromebook, iPhone, Android, Tablette, Wearable |
| `MEDIA_GAMING` | Smart TV, Streaming Box, Console, Enceinte connectée, Ampli AV |
| `SECURITY_BUILDING` | Caméra IP, NVR/DVR, Sonnette connectée |
| `OFFICE_COMMS` | Imprimante, Scanner, Téléphone VoIP, Système de conférence |
| `SMART_HOME_IOT` | Thermostat, Prise, Ampoule, Robot aspirateur, Hub domotique, Serrure, Électroménager, Capteur météo |
| `INDUSTRIAL_POWER` | Automate/équipements industriels et alimentation/énergie |
| `UNKNOWN` | Hôte non encore identifié |

### Topologie 2D/3D & Network Guard
- **Topologie** : rendu interactif `Topology3DCanvas` (bascule 2D/3D) coloré par statut (*Connu*, *Surveillé*, *Inconnu*, *Hors ligne*).
- **Network Guard (`NetworkGuardWorker`)** : tâche `WorkManager` périodique (`1–24 h` ou heure fixe), détection des arrivées inconnues et déconnexions, notification avec action directe Deep Scan (`PendingIntent`).

---

## 7. Privacy Shield (5 Onglets)

| Onglet | Fonctionnalité |
| :--- | :--- |
| **Caméras** | Balayage SSRF-safe (plages RFC1918 uniquement) des ports et bannières caméras IP sur le LAN actif. |
| **Trackers BLE** | Détection de balises indésirables (AirTag / FindMy, SmartTag, Tile, Google FMDN, DULT) avec seuil d'alerte configurable. |
| **Radar Proximité** | Radar RSSI temps réel pour localiser physiquement un tracker BLE (retour haptique & audio optionnels). |
| **EMF** | Détecteur électromagnétique zéro allocation basé sur le magnétomètre (baseline µT + seuil delta d'alerte). |
| **Inspection IR** | Détection visuelle par caméra (`CameraX`) des points chauds infrarouges. |

---

## 8. Smart Diagnose & PingLynx AI Hybride

### Smart Diagnose (`SmartDiagnoseEngine`)
Pipeline déterministe en **4 étapes** : `WIFI_LINK` → `GATEWAY` → `WAN_DNS` → `SECURITY`.
- **Notes par usage (`A` à `F`)** : `Web`, `Streaming 4K`, `Appels/VoIP`, `Gaming` (`A ≥ 88`, `B ≥ 74`, `C ≥ 58`, `D ≥ 42`, `E ≥ 25`, `F < 25`).
- **Network Story** : synthèse lisible + causes racines classées par sévérité (`INFO` à `CRITICAL`) et effort de correction (`QUICK`, `ROUTER_CONFIG`, `HARDWARE`).

### PingLynx AI (`PingLynxAiOrchestrator`)
- **4 backends (`LlmBackend`)** : `LOCAL_EXPERT_ONLY` (défaut, 100 % offline), `OLLAMA_LOCAL`, `GEMINI_BYOK`, `OPENAI_COMPATIBLE_BYOK`.
- **7 outils en lecture seule (`AiToolRegistry`)** (max 4 outils/tour, `≤ 3500` car./résultat, encapsulés `<telemetry_json>`) :
  `get_wifi_status`, `run_smart_diagnose`, `scan_channels`, `ping_gateway_and_wan`, `get_security_audit`, `get_lan_summary`, `get_latest_survey_stats`.
- **Confidentialité & sécurité** : modes `NONE`, `MASK_MAC_AND_IP`, `STRICT_CLOUD` ; garde SSRF (`AiEndpointGuard`) ; clés API chiffrées exclusivement dans **Android Keystore (`AES-256-GCM`)**.

---

## 9. Suite Pro Sysadmin (24 Outils + Calculateurs Inline)

| Section | Outils intégrés (`ToolsHubCatalog`) |
| :--- | :--- |
| **Découvrir (6)** | Port Scanner TCP 3-états · UPnP / mDNS · NetBIOS / LLMNR · SNMP & MIB (`v1/v2c/v3` GET/WALK, USM MD5/SHA1/SHA256 + AES128-CFB, MIB-II/dot11) · IP Geolocation (opt-in HTTPS) · MAC / OUI (base offline) |
| **Diagnostiquer (7)** | Smart Diagnose · Speedtest WAN/LAN (`iperf3` natif `libiperf3_exec.so`) · Ping · Traceroute · DNS & RDAP (HTTPS SSRF-safe) · Sites Monitor (HTTP(S)/TCP uptime ≥ 15 min) · Conso Data (`NetworkStatsManager` / `TrafficStats`) |
| **Gérer (6)** | Terminal SSH/Telnet (`JSch` BSD-3-Clause, pin SHA-256, profils Keystore) · Wake-on-LAN · Transfert Wi-Fi LAN (IP Wi-Fi RFC1918, PIN 6 chiffres, blocage 5 échecs, anti-traversée, cap 100 Mo) · Automations (`DEEP_SCAN`, `PING_WATCH`, `SITES_CHECK`, `AUTO_EXPORT`) · Calculateurs VLSM (IPv4/IPv6), Budget PoE & RF/FSPL/Fresnel · Wi-Fi QR offline & scan CameraX |
| **Sécurité & Coffre (5)** | Privacy Shield · Audit Sécurité RF · Coffre Wi-Fi PIN (Keystore `AES-256-GCM` + PBKDF2 120k + générateur) · Guide Routeurs (55+ modèles BE/EU/Global offline) · Capture PCAP (pont Intent vers `PCAPdroid` + SAF) |
