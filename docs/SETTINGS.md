# PingLynx — Référence Exhaustive des Paramètres (`MapperSettings`)

Inventaire complet audité directement sur `MapperSettings.kt` (**Schéma v2 — 113 clés**) et `MapperSettingsRepository.kt`.

---

## Persistance, Sécurité & Réinitialisation

- **Stockage atomique** : fichier privé `mapper_settings.json` (écriture `.tmp` + `fsync` + `ATOMIC_MOVE`).
- **Validation stricte** : chaque mise à jour passe par `sanitized()` qui borne toutes les valeurs numériques, filtre les ports TCP (`1..65535`) et assainit les modèles de noms de fichiers.
- **Zéro secret** : aucun mot de passe, clé SSH, clé API IA, secret SNMP v3 ou entrée du coffre n'est stocké dans `MapperSettings` ; ces éléments vivent exclusivement dans **Android Keystore (`AES-256-GCM`)**.
- **Réinitialisation ciblée** : chaque catégorie `SettingsSection` peut être réinitialisée indépendamment sans affecter les autres.

---

## Profils Terrain 1-Clic (`SettingsPreset`)

| Clé modifiée | `METAL_WAREHOUSE` (Entrepôt Métallique) | `OFFICE` (Bureau) | `OUTDOOR` (Extérieur) | `QUICK_DIAG` (Diagnostic Rapide) |
| :--- | :---: | :---: | :---: | :---: |
| `scanIntervalMs` | `1200` | `1500` | `2000` | `1000` |
| `trackingMode` | `AUTO_AR_VIO_PDR` | `AUTO_AR_VIO_PDR` | `GPS` | `PDR_ONLY` |
| `antiMetalGyroOnly` | `true` | `false` | `false` | *(inchangé)* |
| `deadzoneThresholdDbm` | `-75` | `-70` | `-80` | *(inchangé)* |
| `pathLossExponentN` | `2.8` | `3.5` | `2.0` | *(inchangé)* |
| `idwCellSizeM` | `1.0` | `0.75` | `2.0` | *(inchangé)* |
| `roamDeltaDbm` | `8` | `6` | *(inchangé)* | *(inchangé)* |
| `roamHoldSec` | `3` | `2` | *(inchangé)* | *(inchangé)* |
| `gpsMaxAccuracyM` | *(inchangé)* | *(inchangé)* | `6.0` | *(inchangé)* |
| `enableBleScan` | *(inchangé)* | *(inchangé)* | *(inchangé)* | `true` |
| `bleScanMode` | *(inchangé)* | *(inchangé)* | *(inchangé)* | `LOW_LATENCY` |
| `spectrumGraphHz` | *(inchangé)* | *(inchangé)* | *(inchangé)* | `10` |
| `lanTimeoutMs` | *(inchangé)* | *(inchangé)* | *(inchangé)* | `400` |
| `lanConcurrency` | *(inchangé)* | *(inchangé)* | *(inchangé)* | `48` |

---

## 1. Système & Préflight (`SYSTEM_PREFLIGHT` — 3 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `autoPreflightOnLaunch` | `Boolean` | `true` | `true` / `false` | Vérifie permissions, localisation, Wi-Fi et bridage dès l'ouverture. |
| `preferOneClickThrottleDisable` | `Boolean` | `true` | `true` / `false` | Utilise `WRITE_SECURE_SETTINGS` si accordé pour lever le bridage en 1 clic. |
| `warnBatteryOptimization` | `Boolean` | `true` | `true` / `false` | Alerte si le mode économie d'énergie risque de suspendre un relevé. |

## 2. Wi-Fi & Spectre (`WIFI_SPECTRUM` — 7 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `scanIntervalMs` | `Long` | `1500` | `500..60000` ms | Cadence de scan Wi-Fi en mode actif. |
| `enabledBands` | `Set<RfBand>` | `2.4, 5, 6 GHz` | non vide (`GHZ_2_4`, `GHZ_5`, `GHZ_6`) | Bandes radio affichées et enregistrées. |
| `ssidFilter` | `String` | `""` | texte libre | Filtre de sous-chaîne SSID (cible un réseau précis). |
| `bssidFilter` | `String` | `""` | hexadécimal majuscule | Filtre par adresse BSSID / préfixe OUI. |
| `minRssiDbm` | `Int` | `-95` | `-110..-30` dBm | Élimine le bruit radio trop faible des listes et graphes. |
| `spectrumGraphHz` | `Int` | `5` | `1..30` Hz | Fréquence de rafraîchissement du graphe de spectre. |
| `resolveOuiVendors` | `Boolean` | `true` | `true` / `false` | Résout les fabricants via la base OUI offline intégrée. |

## 3. Cellulaire, BLE & Privacy Shield (`CELLULAR_BLE` — 11 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `enableGsm` | `Boolean` | `true` | `true` / `false` | Active la collecte cellulaire 4G+/5G en parallèle du Wi-Fi. |
| `cellularPollIntervalMs` | `Long` | `2000` | `500..60000` ms | Cadence de lecture radio cellulaire. |
| `includeNeighborCells` | `Boolean` | `true` | `true` / `false` | Inclut les cellules voisines détectées dans le snapshot. |
| `enableBleScan` | `Boolean` | `false` | `true` / `false` | Active le scan Bluetooth Low Energy continu. |
| `bleScanMode` | `BleScanMode` | `BALANCED` | `LOW_POWER`, `BALANCED`, `LOW_LATENCY` | Compromis latence/batterie du scan BLE. |
| `bleMinRssiDbm` | `Int` | `-90` | `-110..-30` dBm | Seuil de sensibilité minimal BLE. |
| `bleTrackerAlertThreshold` | `Int` | `2` | `2..10` | Nombre de détections avant alerte tracker suspect (Privacy Shield). |
| `radarHapticsEnabled` | `Boolean` | `true` | `true` / `false` | Retour vibratoire proportionnel au signal dans le radar de proximité. |
| `radarAudioEnabled` | `Boolean` | `false` | `true` / `false` | Bip sonore de localisation dans le radar de proximité. |
| `emfBaselineMicroTesla` | `Float` | `45.0` | `0.0..200.0` µT | Champ magnétique ambiant de référence. |
| `emfAlertDeltaUt` | `Float` | `45.0` | `5.0..200.0` µT | Écart déclenchant une alerte anomalie EMF. |

## 4. Tracking & Capteurs (`TRACKING` — 7 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `trackingMode` | `TrackingMode` | `AUTO_AR_VIO_PDR` | `AUTO_AR_VIO_PDR`, `NATIVE_VIO`, `PDR_ONLY`, `GPS` | Chaîne de localisation active (repli automatique). |
| `vioResolution` | `VioResolution` | `VGA_640X480` | `QVGA_320X240`, `VGA_640X480`, `HD_1280X720` | Résolution de capture caméra pour CameraX Native VIO. |
| `vioTargetFps` | `Int` | `30` | `10..60` FPS | Cadence cible du flux VIO. |
| `stepLengthCm` | `Int` | `72` | `30..150` cm | Longueur de pas calibrée pour le moteur PDR. |
| `antiMetalGyroOnly` | `Boolean` | `true` | `true` / `false` | Désactive le magnétomètre (recommandé en entrepôt métallique). |
| `gpsMaxAccuracyM` | `Float` | `8.0` | `1.0..50.0` m | Précision GPS maximale acceptée pour une ancre affine. |
| `affineRmseToleranceM` | `Double` | `2.5` | `0.25..25.0` m | Tolérance RMSE avant avertissement de recalage imprécis. |

## 5. Heatmap RF, Prédictif & Audit Sécurité (`RF_HEATMAP` — 16 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `deadzoneThresholdDbm` | `Int` | `-75` | `-95..-50` dBm | Seuil d'identification des zones mortes RF. |
| `heatmapMinDbm` | `Int` | `-90` | `-110..-45` dBm | Borne basse de la palette de couleur. |
| `heatmapMaxDbm` | `Int` | `-35` | `-85..-10` dBm (`> min`) | Borne haute de la palette de couleur. |
| `heatmapPalette` | `HeatmapPalette` | `THERMAL` | `THERMAL`, `VIRIDIS`, `TURBO`, `HIGH_CONTRAST` | Palette RF (options adaptées aux daltoniens). |
| `idwCellSizeM` | `Double` | `1.0` | `0.25..10.0` m | Résolution spatiale de la grille IDW temps réel. |
| `idwPowerP` | `Double` | `2.0` | `0.5..6.0` | Exposant de décroissance spatiale IDW. |
| `idwMaskRadiusM` | `Double` | `12.0` | `1.0..50.0` m | Rayon maximal d'interpolation autour des mesures. |
| `pathLossExponentN` | `Double` | `2.8` | `1.5..6.0` | Exposant de propagation (`2.0` libre, `2.8` métal, `3.5` béton). |
| `referenceTxPowerDbm` | `Double` | `-40.0` | `-80.0..-10.0` dBm | Puissance de référence à 1 m pour trilatération AP. |
| `apClusterRadiusM` | `Double` | `3.0` | `0.5..25.0` m | Rayon de regroupement des estimations AP. |
| `etsiPowerEnforcement` | `Boolean` | `true` | `true` / `false` | Plafonne la simulation aux limites EIRP ETSI Belgique. |
| `defaultWallAttenuationDb` | `Float` | `12.0` | `0.0..60.0` dB | Perte par défaut appliquée aux murs tracés. |
| `targetCoverageDbm` | `Int` | `-65` | `-90..-40` dBm | Objectif minimal de couverture en simulation prédictive. |
| `authorizedSsidsAndOuis` | `String` | `""` | ≤ 2048 car. | Liste blanche SSID/OUI pour détecter Rogue AP / Evil Twin. |
| `leakageThresholdDbm` | `Int` | `-72` | `-95..-45` dBm | Seuil d'alerte de fuite RF hors périmètre. |
| `customApProfilesJson` | `String` | `""` | ≤ 16384 car. JSON | Profils de bornes Wi-Fi personnalisés ajoutés au catalogue. |

## 6. Roaming & Alertes (`ROAMING_ALERTS` — 7 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `roamDeltaDbm` | `Int` | `8` | `1..40` dB | Écart minimal avec une meilleure borne avant alerte *sticky client*. |
| `roamHoldSec` | `Int` | `3` | `0..60` s | Durée de maintien de l'écart avant signalement. |
| `roamStressProbeHz` | `Int` | `5` | `1..10` Hz | Cadence des sondes ICMP/RTT en test de roaming actif. |
| `roamMosAlertThreshold` | `Double` | `3.5` | `1.0..4.5` | Seuil minimal MOS (ITU-T G.107) avant alerte qualité voix. |
| `roamAlertSound` | `Boolean` | `false` | `true` / `false` | Alerte sonore lors d'une coupure ou dégradation roaming. |
| `roamAlertVibrate` | `Boolean` | `true` | `true` / `false` | Alerte vibratoire lors d'un événement roaming critique. |
| `enableRootSwitch` | `Boolean` | `false` | `true` / `false` | Option expérimentale pour terminaux rootés (off par défaut). |

## 7. LAN, Speedtest `iperf3`, UniFi & Network Guard (`LAN_SPEEDTEST` — 23 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `lanCidr` | `String` | `"192.168.1.0/24"` | notation CIDR | Sous-réseau cible par défaut du scanner LAN. |
| `lanTimeoutMs` | `Int` | `600` | `100..10000` ms | Timeout de sonde réseau par hôte/port. |
| `lanConcurrency` | `Int` | `32` | `1..128` | Nombre maximal de sondes parallèles. |
| `lanProtocols` | `Set<LanDiscoveryProtocol>` | tous (6) | `ARP`, `MDNS`, `UPNP`, `NETBIOS`, `SNMP`, `UBNT` | Protocoles activés pendant la découverte LAN. |
| `lanTcpPorts` | `List<Int>` | `22,53,80,443,161,445,554,8080,8443` | ≤ 64 ports (`1..65535`) | Liste de ports TCP sondés lors du Deep Scan. |
| `snmpEnabled` | `Boolean` | `true` | `true` / `false` | Active la sonde SNMP v2c durant la découverte. |
| `snmpCommunity` | `String` | `"public"` | ASCII ≤ 32 car. | Communauté SNMP en lecture seule pour la découverte. |
| `enableIpv6Discovery` | `Boolean` | `true` | `true` / `false` | Active la résolution IPv6 EUI-64 / voisins. |
| `enableBannerGrab` | `Boolean` | `true` | `true` / `false` | Lit les bannières SSH/HTTP/TLS-CN pour affiner la classification. |
| `customDnsServer` | `String` | `""` | ≤ 253 car. | Serveur DNS personnalisé utilisé par les diagnostics. |
| `enablePcapDroidBridge` | `Boolean` | `false` | `true` / `false` | Active le raccourci Intent/SAF vers `PCAPdroid`. |
| `unifiControllerUrl` | `String` | `""` | ≤ 253 car. (RFC1918/ULA) | URL locale du contrôleur (identifiants dans Keystore). |
| `unifiSiteName` | `String` | `"default"` | `[A-Za-z0-9_-]` ≤ 64 car. | Nom du site interrogé sur le contrôleur local. |
| `unifiTrustLocalCert` | `Boolean` | `false` | `true` / `false` | Autorise un certificat auto-signé épinglé (SHA-256). |
| `speedtestUrl` | `String` | `""` | URL HTTP(S) | Point de terminaison speedtest WAN personnalisé. |
| `iperf3Host` | `String` | `""` | IP / hôte | Serveur `iperf3` LAN cible par défaut. |
| `iperf3Port` | `Int` | `5201` | `1..65535` | Port TCP/UDP du serveur `iperf3`. |
| `iperf3DurationSec` | `Int` | `10` | `1..300` s | Durée par défaut d'un test `iperf3`. |
| `iperf3Streams` | `Int` | `4` | `1..16` | Nombre de flux parallèles `iperf3`. |
| `guardEnabled` | `Boolean` | `false` | `true` / `false` | Active la surveillance périodique Network Guard. |
| `guardIntervalHours` | `Int` | `4` | `1..24` h | Intervalle entre deux exécutions Network Guard. |
| `guardNotifyUnknown` | `Boolean` | `true` | `true` / `false` | Notifie l'apparition d'un nouvel hôte inconnu. |
| `guardNotifyOffline` | `Boolean` | `true` | `true` / `false` | Notifie le passage hors ligne d'un hôte surveillé. |

## 8. Stockage SAF, Exports & PDF/PoE (`STORAGE_EXPORT` — 13 clés)

| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `safTreeUri` | `String?` | `null` | URI `DocumentFile` | Dossier SAF choisi (défaut : `Documents/PingLynx/`). |
| `filenameTemplate` | `String` | `"pinglynx_{session}_{date}"` | ≤ 80 car. (assaini) | Gabarit de nommage des fichiers exportés. |
| `enabledExportFormats` | `Set<ExportFormat>` | `HTML, JSON, GEOJSON` | `HTML`, `JSON`, `MARKDOWN`, `GEOJSON`, `ESX`, `ZIP` | Formats générés par défaut lors d'un export groupé. |
| `autoExportOnStop` | `Boolean` | `false` | `true` / `false` | Exporte automatiquement la session à l'arrêt du relevé. |
| `exportHeatmapCellSizeM` | `Double` | `0.5` | `0.2..5.0` m | Résolution fine des cartes exportées. |
| `exportIncludeRawSamples` | `Boolean` | `true` | `true` / `false` | Inclut les échantillons bruts dans JSON/GeoJSON/ZIP. |
| `sessionRetentionDays` | `Int` | `30` | `1..365` jours | Durée de rétention des journaux et exports temporaires. |
| `photoMaxWidthPx` | `Int` | `1280` | `320..2560` px | Largeur maximale des pins photo redimensionnés. |
| `photoWebpQuality` | `Int` | `78` | `30..95` | Qualité de compression WebP des pins photo. |
| `pdfCompanyHeader` | `String` | `""` | ≤ 120 car. | En-tête client ou société imprimé dans les rapports PDF. |
| `pdfIncludePhotos` | `Boolean` | `true` | `true` / `false` | Intègre les miniatures WebP dans l'export PDF. |
| `pdfIncludeRawTables` | `Boolean` | `true` | `true` / `false` | Inclut les tableaux détaillés (APs, sécurité, PoE) dans le PDF. |
| `poeHeadroomPercent` | `Float` | `20.0` | `0.0..100.0` % | Marge de sécurité ajoutée au calcul de budget PoE. |

## 9. Interface, HUD Flottant, IA & Outils Pro (`UI_LOGS` — 26 clés)

### Interface, Journaux & HUD (13 clés)
| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `uiTheme` | `UiThemeMode` | `DARK` | `DARK`, `LIGHT`, `SYSTEM` | Thème *Dark Industrial*, *Light High Contrast* ou système. |
| `dashboardMode` | `DashboardMode` | `SIMPLE` | `SIMPLE`, `PRO` | Vue par défaut de l'onglet `Statut`. |
| `pinnedQuickActions` | `List<QuickActionId>` | 5 tuiles défaut | `QuickActionId` distincts | Actions épinglées sur l'écran d'accueil. |
| `distanceUnit` | `DistanceUnit` | `METERS` | `METERS`, `FEET` | Unité d'affichage des distances et longueurs de pas. |
| `keepScreenOn` | `Boolean` | `true` | `true` / `false` | Empêche la mise en veille pendant un relevé actif. |
| `enableFloatingHud` | `Boolean` | `false` | `true` / `false` | Affiche un bandeau RF flottant compact en superposition. |
| `floatingHudOpacity` | `Float` | `0.90` | `0.40..1.0` | Opacité du HUD flottant. |
| `floatingHudFields` | `String` | `"SSID,RSSI,CH,PING,CELL"` | ≤ 120 car. | Champs affichés dans le HUD flottant. |
| `undoStackMaxSize` | `Int` | `128` | `8..512` | Profondeur de l'historique d'annulation (Undo). |
| `logLevel` | `AppLogLevel` | `INFO` | `ERROR`, `WARN`, `INFO`, `DEBUG` | Verbosité des journaux de diagnostic locaux. |
| `stealthMinBrightness` | `Float` | `0.01` | `0.01..0.25` | Luminosité héritée (désactivé par `STEALTH_SCAN_ENABLED = false`). |
| `stealthUnlockMethod` | `StealthUnlockMethod` | `LONG_PRESS` | `LONG_PRESS`, `VOLUME_DOUBLE`, `SWIPE` | Geste hérité (désactivé par `STEALTH_SCAN_ENABLED = false`). |
| `stealthAutoDimSec` | `Int` | `15` | `0..600` s | Délai hérité (désactivé par `STEALTH_SCAN_ENABLED = false`). |

### PingLynx AI (5 clés — clés API dans Keystore uniquement)
| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `aiBackend` | `LlmBackend` | `LOCAL_EXPERT_ONLY` | `LOCAL_EXPERT_ONLY`, `OLLAMA_LOCAL`, `GEMINI_BYOK`, `OPENAI_COMPATIBLE_BYOK` | Moteur de diagnostic IA actif (offline par défaut). |
| `aiModelName` | `String` | `""` | ≤ 80 car. | Identifiant du modèle Ollama ou BYOK sélectionné. |
| `ollamaBaseUrl` | `String` | `"http://127.0.0.1:11434"` | ≤ 256 car. | Adresse locale/LAN du serveur Ollama. |
| `aiAnonymizeIdentifiers` | `Boolean` | `true` | `true` / `false` | Masque MAC/IP/SSID avant tout appel vers un endpoint externe. |
| `aiAutoRunTools` | `Boolean` | `true` | `true` / `false` | Autorise l'orchestrateur à exécuter automatiquement les sondes lecture seule. |

### Outils Pro Sysadmin (8 clés — zéro secret)
| Clé | Type | Défaut | Plage / Valeurs | Usage terrain |
| :--- | :--- | :--- | :--- | :--- |
| `fileTransferPort` | `Int` | `8080` | `1024..65535` | Port du serveur HTTP LAN de transfert de fichiers. |
| `fileTransferRequirePin` | `Boolean` | `true` | `true` / `false` | Exige un PIN rotatif à 6 chiffres pour chaque transfert LAN. |
| `vaultLockTimeoutSec` | `Int` | `180` | `30..1800` s | Délai de verrouillage automatique du coffre Wi-Fi AES-256-GCM. |
| `sitesCheckIntervalMin` | `Int` | `15` | `15..1440` min | Cadence de vérification du moniteur HTTP(S)/TCP. |
| `snmpDefaultVersion` | `Int` | `2` | `1..3` | Version SNMP pré-sélectionnée dans le navigateur MIB (`v1`/`v2c`/`v3`). |
| `sshDefaultPort` | `Int` | `22` | `1..65535` | Port par défaut du client terminal SSH. |
| `lanAgentUrl` | `String` | `""` | ≤ 256 car. | URL optionnelle d'un agent LAN local. |
| `appLanguage` | `AppLanguage` | `AUTO` | `FR`, `EN`, `AUTO` | Langue de l'interface (`AUTO` suit la locale Android). |
