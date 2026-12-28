package com.example.wiprober.mapper.engine

/** Supported offline export artifact formats. */
enum class ExportFormat(val key: String, val extension: String) {
    HTML("html", "html"),
    JSON("json", "json"),
    MARKDOWN("md", "md"),
    GEOJSON("geojson", "geojson"),
    ESX("esx", "esx"),
    ZIP("zip", "zip")
}

/** Active localization pipeline (`AUTO_AR_PDR`/`GPS_OUTDOOR` kept for UI compatibility). */
enum class TrackingMode {
    AUTO_AR_VIO_PDR,
    NATIVE_VIO,
    PDR_ONLY,
    GPS,
    AUTO_AR_PDR,
    GPS_OUTDOOR;

    fun canonical(): TrackingMode = when (this) {
        AUTO_AR_PDR -> AUTO_AR_VIO_PDR
        GPS_OUTDOOR -> GPS
        else -> this
    }
}

/** Capture resolution for the Native VIO camera pipeline. */
enum class VioResolution(val width: Int, val height: Int) {
    QVGA_320X240(320, 240),
    VGA_640X480(640, 480),
    HD_1280X720(1280, 720)
}

/** Android BLE scan latency/power profile. */
enum class BleScanMode { LOW_POWER, BALANCED, LOW_LATENCY }

/** Color ramp palette for rendered RF heatmaps. */
enum class HeatmapPalette { THERMAL, VIRIDIS, TURBO, HIGH_CONTRAST }

/** LAN discovery protocols supported by the offline network scanner. */
enum class LanDiscoveryProtocol { ARP, MDNS, UPNP, NETBIOS, SNMP, UBNT }

/** Application appearance theme mode. */
enum class UiThemeMode { DARK, LIGHT, SYSTEM }

/** Operator display unit for distances and step length. */
enum class DistanceUnit { METERS, FEET }

/** Application UI language preference (`AUTO` follows system locale). */
enum class AppLanguage { FR, EN, AUTO }

/** File/diagnostic verbosity level. */
enum class AppLogLevel { ERROR, WARN, INFO, DEBUG }

/** Gesture/hardware trigger used to exit Stealth dim-lock mode. */
enum class StealthUnlockMethod { LONG_PRESS, VOLUME_DOUBLE, SWIPE }

/** Dual dashboard presentation mode (Simple vs Pro). */
enum class DashboardMode { SIMPLE, PRO }

/** Customizable quick-action tiles pinned on the Status dashboard strip. */
enum class QuickActionId(val label: String) {
    SMART_DIAGNOSE("Smart Diagnose"),
    ESX_PROJECTS("Projets .esx"),
    DEEP_SCAN("Deep Scan"),
    SPEEDTEST("Speedtest"),
    PRIVACY_SHIELD("Privacy Shield"),
    PINGLYNX_AI("PingLynx AI")
}

/** Preset RF path-loss exponents (`n`) for AP trilateration. */
enum class PathLossEnvironment(val exponent: Double) {
    OPEN_SPACE(2.0),
    METAL_WAREHOUSE(2.8),
    CONCRETE_INDOOR(3.5)
}

/** Logical settings categories supporting targeted section reset. */
enum class SettingsSection {
    SYSTEM_PREFLIGHT,
    WIFI_SPECTRUM,
    CELLULAR_BLE,
    TRACKING,
    RF_HEATMAP,
    ROAMING_ALERTS,
    LAN_SPEEDTEST,
    STORAGE_EXPORT,
    UI_LOGS
}

/** One-click environment presets applied by settings repository. */
enum class SettingsPreset { METAL_WAREHOUSE, OFFICE, OUTDOOR, QUICK_DIAG }
