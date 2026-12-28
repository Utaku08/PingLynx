package com.example.wiprober.mapper.engine

/** Non-fatal reasons ARCore degraded to PDR/VIO fallback. */
enum class ArSlamFallbackReason {
    ARCORE_NOT_IN_CLASSPATH,
    ARCORE_UNSUPPORTED_DEVICE,
    ARCORE_NOT_INSTALLED,
    CAMERA_PERMISSION_DENIED,
    LOW_LIGHT_OR_TRACKING_LOST,
    SESSION_ERROR
}

/** Capability status for optional active BSSID switching hooks. */
enum class SwitchCapability { STOCK_DISABLED, ROOT_AVAILABLE, SHIZUKU_AVAILABLE }
