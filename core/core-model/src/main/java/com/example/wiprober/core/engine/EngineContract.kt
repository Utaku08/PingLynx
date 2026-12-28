package com.example.wiprober.core.engine

import kotlinx.coroutines.flow.StateFlow

/** Stable degradation codes emitted by [EngineContract] implementations. */
enum class DegradeCode {
    SDK_UNSUPPORTED,
    PERMISSION_DENIED,
    OS_TOGGLE_OFF,
    HARDWARE_UNAVAILABLE,
    THROTTLED,
    CAMERA_HAL_BUSY,
    IO_ERROR,
    INTERNAL_ERROR
}

/** Typed remediation action surfaced to UI hosts when an engine is [EngineState.Degraded]. */
sealed interface RemediationAction {
    data class RequestPermissions(val permissions: List<String>) : RemediationAction
    data object OpenWifiSettings : RemediationAction
    data object OpenLocationSettings : RemediationAction
    data object OpenBluetoothSettings : RemediationAction
    data object OpenDeveloperOptions : RemediationAction
    data object OpenDeviceInfoSettings : RemediationAction
    data object OpenAppSettings : RemediationAction
    data object OpenUsageAccessSettings : RemediationAction
    data object OpenOverlaySettings : RemediationAction
    data object OpenBatterySettings : RemediationAction
}

/** Lifecycle state exposed by every v4.0 PingLynx engine. */
sealed interface EngineState {
    /** Stable, R8-safe wire label for UI, logs, and diagnostic reports. */
    val wireName: String

    data object Idle : EngineState {
        override val wireName: String = "IDLE"
    }
    data object Starting : EngineState {
        override val wireName: String = "STARTING"
    }
    data object Running : EngineState {
        override val wireName: String = "RUNNING"
    }
    data class Degraded(
        val code: DegradeCode,
        val reason: String,
        val recoverable: Boolean = true,
        val remediation: RemediationAction? = null
    ) : EngineState {
        override val wireName: String = "DEGRADED"
    }
    data object Stopped : EngineState {
        override val wireName: String = "STOPPED"
    }
}

/** Unified pure-JVM contract implemented by all PingLynx engines (`M0..M7`). */
interface EngineContract<T> {
    val id: String
    val state: StateFlow<EngineState>
    val data: StateFlow<T>

    suspend fun start()
    suspend fun stop()
    suspend fun restart() {
        stop()
        start()
    }
}
