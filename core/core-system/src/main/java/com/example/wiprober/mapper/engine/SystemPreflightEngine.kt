package com.example.wiprober.mapper.engine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Live zero-config preflight engine exposing [StateFlow]<[PreflightReport]>
 * and a 3-path 1-click Wi-Fi throttling disable cascade (SecureSettings -> Shizuku/Root -> Stock fallback).
 */
class SystemPreflightEngine(
    private val probe: PreflightProbe,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val throttleBridge: ThrottleControlBridge = NoOpThrottleControlBridge,
    initialPackageName: String = PreflightSnapshot.DEFAULT_PACKAGE_NAME
) {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        AndroidPreflightProbe(context),
        ioDispatcher,
        AndroidThrottleControlBridge(context),
        context.applicationContext.packageName
    )

    private val _report = MutableStateFlow(evaluate(PreflightSnapshot.unprobed(initialPackageName)))
    val report: StateFlow<PreflightReport> = _report.asStateFlow()

    suspend fun refresh(): PreflightReport = withContext(ioDispatcher) {
        evaluate(probe.probe()).also { _report.value = it }
    }

    suspend fun disableWifiThrottlingOneClick(): ThrottleDisableResult = withContext(ioDispatcher) {
        val initial = refresh()
        if (!initial.snapshot.wifiScanThrottleEnabled) {
            return@withContext ThrottleDisableResult.Disabled(ThrottleDisablePath.ALREADY_DISABLED, initial)
        }
        val attempts = listOf(
            Triple(initial.snapshot.writeSecureSettingsGranted, ThrottleDisablePath.WRITE_SECURE_SETTINGS, throttleBridge::tryDisableViaSecureSettings),
            Triple(initial.snapshot.switchCapability == SwitchCapability.SHIZUKU_AVAILABLE, ThrottleDisablePath.SHIZUKU, throttleBridge::tryDisableViaShizuku),
            Triple(initial.snapshot.switchCapability == SwitchCapability.ROOT_AVAILABLE, ThrottleDisablePath.ROOT, throttleBridge::tryDisableViaRoot)
        )
        for ((allowed, path, action) in attempts) {
            if (allowed && action()) {
                val after = refresh()
                if (!after.snapshot.wifiScanThrottleEnabled) {
                    return@withContext ThrottleDisableResult.Disabled(path, after)
                }
            }
        }
        val latest = refresh()
        val adbCmd = adbGrantWriteSecureSettingsCommand(latest.snapshot.packageName)
        if (latest.snapshot.developerModeEnabled) {
            ThrottleDisableResult.ActionRequired.OpenDevOptions(adbCmd, latest)
        } else {
            ThrottleDisableResult.ActionRequired.EnableDevMode(adbCmd, latest)
        }
    }

    fun evaluate(snapshot: PreflightSnapshot): PreflightReport {
        val throttleFailDetail = when {
            snapshot.writeSecureSettingsGranted -> "Wi-Fi scan throttling active — tap 1-click disable"
            snapshot.developerModeEnabled -> "Wi-Fi scan throttling active — disable in Developer Options"
            else -> "Wi-Fi scan throttling active — enable Developer Mode or run ADB grant"
        }
        val arFailDetail = when {
            snapshot.nativeVioReady -> "ARCore unavailable (${snapshot.arCoreFallbackReason?.name}); Native VIO ready"
            else -> "ARCore unavailable (${snapshot.arCoreFallbackReason?.name}); PDR fallback active"
        }
        val privSuffix = if (snapshot.writeSecureSettingsGranted) " + WRITE_SECURE_SETTINGS" else ""
        val items = listOf(
            checkItem(PreflightCheckId.PERM_FINE_LOCATION, snapshot.fineLocationGranted, PreflightSeverity.BLOCKING, "FINE_LOCATION granted", "FINE_LOCATION required for Wi-Fi/GPS survey", PreflightActionKind.REQUEST_PERMISSION, Manifest.permission.ACCESS_FINE_LOCATION),
            checkItem(PreflightCheckId.LOCATION_SERVICES, snapshot.locationEnabled, PreflightSeverity.BLOCKING, "Location Services ON", "Location Services OFF (Wi-Fi results blocked)", PreflightActionKind.OPEN_LOCATION_SETTINGS),
            checkItem(PreflightCheckId.WIFI_SCAN_THROTTLE, !snapshot.wifiScanThrottleEnabled, PreflightSeverity.WARNING, "Wi-Fi scan throttling disabled", throttleFailDetail, PreflightActionKind.OPEN_DEV_OPTIONS),
            checkItem(PreflightCheckId.DEVELOPER_MODE, snapshot.developerModeEnabled || !snapshot.wifiScanThrottleEnabled, PreflightSeverity.WARNING, "Developer Mode enabled", "Developer Mode OFF (required to toggle Wi-Fi throttling on stock Android)", PreflightActionKind.OPEN_DEV_OPTIONS),
            checkItem(PreflightCheckId.PERM_READ_PHONE_STATE, snapshot.readPhoneStateGranted, PreflightSeverity.WARNING, "READ_PHONE_STATE granted", "READ_PHONE_STATE missing (GSM/LTE/5G disabled)", PreflightActionKind.REQUEST_PERMISSION, Manifest.permission.READ_PHONE_STATE),
            checkItem(PreflightCheckId.PERM_BLUETOOTH_SCAN, snapshot.bluetoothScanGranted, PreflightSeverity.WARNING, "BLUETOOTH_SCAN granted", "BLUETOOTH_SCAN missing (BLE beacon scanning disabled)", PreflightActionKind.REQUEST_PERMISSION, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN else null),
            checkItem(PreflightCheckId.PERM_ACTIVITY_RECOGNITION, snapshot.activityRecognitionGranted, PreflightSeverity.WARNING, "ACTIVITY_RECOGNITION granted", "ACTIVITY_RECOGNITION missing (PDR step detector limited)", PreflightActionKind.REQUEST_PERMISSION, Manifest.permission.ACTIVITY_RECOGNITION),
            checkItem(PreflightCheckId.PERM_CAMERA, snapshot.cameraGranted, PreflightSeverity.WARNING, "CAMERA granted", "CAMERA missing (AR overlay falls back to floorplan)", PreflightActionKind.REQUEST_PERMISSION, Manifest.permission.CAMERA),
            checkItem(PreflightCheckId.PERM_POST_NOTIFICATIONS, snapshot.postNotificationsGranted, PreflightSeverity.WARNING, "POST_NOTIFICATIONS granted", "POST_NOTIFICATIONS missing (foreground status hidden)", PreflightActionKind.REQUEST_PERMISSION, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null),
            checkItem(PreflightCheckId.ARCORE_AVAILABILITY, snapshot.arCoreFallbackReason == null, PreflightSeverity.WARNING, "ARCore available and installed", arFailDetail, PreflightActionKind.NONE),
            checkItem(PreflightCheckId.NATIVE_VIO_READINESS, snapshot.nativeVioReady, PreflightSeverity.WARNING, "Native VIO sensors ready (camera + accel + gyro)", "Native VIO unavailable (missing camera, accel, or gyro)", PreflightActionKind.NONE),
            checkItem(PreflightCheckId.STEP_SENSOR, snapshot.hasStepDetector, PreflightSeverity.WARNING, "STEP_DETECTOR sensor present", "STEP_DETECTOR sensor absent", PreflightActionKind.NONE),
            checkItem(PreflightCheckId.GYRO_ORIENTATION_SENSOR, snapshot.hasGyroOrRotationSensor, PreflightSeverity.WARNING, "Rotation/Gyroscope sensor present", "No GameRotationVector or Gyroscope sensor", PreflightActionKind.NONE),
            checkItem(PreflightCheckId.BATTERY_OPTIMIZATION, snapshot.ignoringBatteryOptimizations, PreflightSeverity.WARNING, "Battery optimization exempted", "Battery optimization active (may throttle background walks)", PreflightActionKind.OPEN_BATTERY_SETTINGS),
            PreflightCheckItem(PreflightCheckId.ROOT_OR_SHIZUKU, PreflightSeverity.OK, true, "Active capability: ${snapshot.switchCapability.name}$privSuffix", PreflightActionKind.NONE)
        )
        val blockingCount = items.count { !it.passed && it.severity == PreflightSeverity.BLOCKING }
        val warningCount = items.count { !it.passed && it.severity == PreflightSeverity.WARNING }
        val missingPerms = items.mapNotNull { if (!it.passed && it.action == PreflightActionKind.REQUEST_PERMISSION) it.permission else null }
        return PreflightReport(snapshot, items, blockingCount == 0, blockingCount == 0 && !snapshot.wifiScanThrottleEnabled, blockingCount, warningCount, missingPerms)
    }

    private fun checkItem(
        id: PreflightCheckId,
        passed: Boolean,
        failSeverity: PreflightSeverity,
        okDetail: String,
        failDetail: String,
        failAction: PreflightActionKind,
        permission: String? = null
    ) = PreflightCheckItem(
        id,
        if (passed) PreflightSeverity.OK else failSeverity,
        passed,
        if (passed) okDetail else failDetail,
        if (passed) PreflightActionKind.NONE else failAction,
        permission
    )

    companion object {
        const val KEY_WIFI_SCAN_THROTTLE = "wifi_scan_throttle_enabled"
        const val CMD_DISABLE_THROTTLE = "settings put global $KEY_WIFI_SCAN_THROTTLE 0"

        fun adbGrantWriteSecureSettingsCommand(context: Context): String =
            adbGrantWriteSecureSettingsCommand(context.packageName)

        fun adbGrantWriteSecureSettingsCommand(packageName: String): String =
            "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

        fun developerOptionsIntent(): Intent =
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun deviceInfoSettingsIntent(): Intent =
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun locationSettingsIntent(): Intent =
            Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun batteryOptimizationSettingsIntent(): Intent =
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun appDetailsSettingsIntent(packageName: String): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun intentForAction(action: PreflightActionKind, packageName: String): Intent? = when (action) {
            PreflightActionKind.OPEN_DEV_OPTIONS -> developerOptionsIntent()
            PreflightActionKind.OPEN_LOCATION_SETTINGS -> locationSettingsIntent()
            PreflightActionKind.OPEN_BATTERY_SETTINGS -> batteryOptimizationSettingsIntent()
            PreflightActionKind.OPEN_APP_SETTINGS -> appDetailsSettingsIntent(packageName)
            PreflightActionKind.REQUEST_PERMISSION, PreflightActionKind.NONE -> null
        }
    }
}
