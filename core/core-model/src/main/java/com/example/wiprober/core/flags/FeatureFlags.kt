package com.example.wiprober.core.flags

import java.util.concurrent.ConcurrentHashMap

/**
 * Central compile-time constants and thread-safe runtime overrides for modular rollout.
 */
object FeatureFlags {
    /** Temporarily disable screen-off stealth scan controls until P1 hardening completes. */
    const val STEALTH_SCAN_ENABLED: Boolean = false

    const val RF_AR_MAPPER_ENABLED: Boolean = true
    const val ARCORE_SLAM_ENABLED: Boolean = true
    const val ACTIVE_ROAMING_SWITCH_ENABLED: Boolean = false
    const val STORAGE_EXPORT_V2_ENABLED: Boolean = true
    const val DIAGNOSTICS_FILE_LOGGING_ENABLED: Boolean = true
    const val STRICT_MODE_DEBUG_ENABLED: Boolean = true

    enum class Flag(val defaultValue: Boolean) {
        STEALTH_SCAN(STEALTH_SCAN_ENABLED),
        RF_AR_MAPPER(RF_AR_MAPPER_ENABLED),
        ARCORE_SLAM(ARCORE_SLAM_ENABLED),
        ACTIVE_ROAMING_SWITCH(ACTIVE_ROAMING_SWITCH_ENABLED),
        STORAGE_EXPORT_V2(STORAGE_EXPORT_V2_ENABLED),
        DIAGNOSTICS_FILE_LOGGING(DIAGNOSTICS_FILE_LOGGING_ENABLED),
        STRICT_MODE_DEBUG(STRICT_MODE_DEBUG_ENABLED)
    }

    private val overrides = ConcurrentHashMap<Flag, Boolean>()

    fun isEnabled(flag: Flag): Boolean = overrides[flag] ?: flag.defaultValue

    fun setOverride(flag: Flag, enabled: Boolean) {
        overrides[flag] = enabled
    }

    fun clearOverride(flag: Flag) {
        overrides.remove(flag)
    }

    fun clearAllOverrides() {
        overrides.clear()
    }
}
