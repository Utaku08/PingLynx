package com.example.wiprober.mapper.engine

import android.provider.Settings

/** Impact level of a single environment preflight check. */
enum class PreflightSeverity { OK, WARNING, BLOCKING }

/** Remediation action surfaced by the UI for a preflight check item. */
enum class PreflightActionKind {
    NONE,
    REQUEST_PERMISSION,
    OPEN_DEV_OPTIONS,
    OPEN_LOCATION_SETTINGS,
    OPEN_BATTERY_SETTINGS,
    OPEN_APP_SETTINGS
}

/** Stable identifier for each zero-config environment check. */
enum class PreflightCheckId {
    WIFI_SCAN_THROTTLE,
    DEVELOPER_MODE,
    PERM_FINE_LOCATION,
    PERM_READ_PHONE_STATE,
    PERM_BLUETOOTH_SCAN,
    PERM_ACTIVITY_RECOGNITION,
    PERM_CAMERA,
    PERM_POST_NOTIFICATIONS,
    LOCATION_SERVICES,
    ARCORE_AVAILABILITY,
    NATIVE_VIO_READINESS,
    STEP_SENSOR,
    GYRO_ORIENTATION_SENSOR,
    BATTERY_OPTIMIZATION,
    ROOT_OR_SHIZUKU
}

/** How Wi-Fi scan throttling was resolved or confirmed disabled. */
enum class ThrottleDisablePath { ALREADY_DISABLED, WRITE_SECURE_SETTINGS, SHIZUKU, ROOT }

/** Outcome of attempting a 1-click Wi-Fi scan-throttling disable cascade. */
sealed interface ThrottleDisableResult {
    val report: PreflightReport

    data class Disabled(
        val via: ThrottleDisablePath,
        override val report: PreflightReport
    ) : ThrottleDisableResult

    sealed interface ActionRequired : ThrottleDisableResult {
        val adbGrantCommand: String
        val intentAction: String

        data class OpenDevOptions(
            override val adbGrantCommand: String,
            override val report: PreflightReport,
            override val intentAction: String = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        ) : ActionRequired

        data class EnableDevMode(
            override val adbGrantCommand: String,
            override val report: PreflightReport,
            override val intentAction: String = Settings.ACTION_DEVICE_INFO_SETTINGS
        ) : ActionRequired
    }
}

/** Immutable outcome of one preflight check. */
data class PreflightCheckItem(
    val id: PreflightCheckId,
    val severity: PreflightSeverity,
    val passed: Boolean,
    val detail: String,
    val action: PreflightActionKind = PreflightActionKind.NONE,
    val permission: String? = null
)

/** Raw platform snapshot collected off the main thread by [PreflightProbe]. */
data class PreflightSnapshot(
    val wifiScanThrottleEnabled: Boolean,
    val fineLocationGranted: Boolean,
    val readPhoneStateGranted: Boolean,
    val activityRecognitionGranted: Boolean,
    val cameraGranted: Boolean,
    val postNotificationsGranted: Boolean,
    val locationEnabled: Boolean,
    val arCoreFallbackReason: ArSlamFallbackReason?,
    val hasStepDetector: Boolean,
    val hasGyroOrRotationSensor: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val switchCapability: SwitchCapability,
    val timestampMs: Long,
    val developerModeEnabled: Boolean = true,
    val writeSecureSettingsGranted: Boolean = false,
    val bluetoothScanGranted: Boolean = true,
    val nativeVioReady: Boolean = true,
    val packageName: String = DEFAULT_PACKAGE_NAME
) {
    companion object {
        const val DEFAULT_PACKAGE_NAME = "io.pinglynx.app"

        fun unprobed(packageName: String = DEFAULT_PACKAGE_NAME) = PreflightSnapshot(
            wifiScanThrottleEnabled = true,
            fineLocationGranted = false,
            readPhoneStateGranted = false,
            activityRecognitionGranted = false,
            cameraGranted = false,
            postNotificationsGranted = false,
            locationEnabled = false,
            arCoreFallbackReason = ArSlamFallbackReason.ARCORE_NOT_INSTALLED,
            hasStepDetector = false,
            hasGyroOrRotationSensor = false,
            ignoringBatteryOptimizations = false,
            switchCapability = SwitchCapability.STOCK_DISABLED,
            timestampMs = 0L,
            developerModeEnabled = false,
            writeSecureSettingsGranted = false,
            bluetoothScanGranted = false,
            nativeVioReady = false,
            packageName = packageName
        )
    }
}

/** Evaluated live preflight report consumed by the Mapper UI before/during walks. */
data class PreflightReport(
    val snapshot: PreflightSnapshot,
    val items: List<PreflightCheckItem>,
    val readyForSurvey: Boolean,
    val readyForFastWalk: Boolean,
    val blockingCount: Int,
    val warningCount: Int,
    val missingPermissions: List<String>
) {
    val developerModeEnabled: Boolean get() = snapshot.developerModeEnabled
    val writeSecureSettingsGranted: Boolean get() = snapshot.writeSecureSettingsGranted
    val nativeVioReady: Boolean get() = snapshot.nativeVioReady
    val adbGrantCommand: String get() = SystemPreflightEngine.adbGrantWriteSecureSettingsCommand(snapshot.packageName)

    fun item(id: PreflightCheckId): PreflightCheckItem? = items.firstOrNull { it.id == id }
}

/** Testable hardware/permission probe boundary. */
interface PreflightProbe {
    fun probe(): PreflightSnapshot
}

/** Privileged/direct bridge for disabling Wi-Fi scan throttling. */
interface ThrottleControlBridge {
    fun tryDisableViaSecureSettings(): Boolean
    fun tryDisableViaShizuku(): Boolean
    fun tryDisableViaRoot(): Boolean
}

object NoOpThrottleControlBridge : ThrottleControlBridge {
    override fun tryDisableViaSecureSettings(): Boolean = false
    override fun tryDisableViaShizuku(): Boolean = false
    override fun tryDisableViaRoot(): Boolean = false
}
