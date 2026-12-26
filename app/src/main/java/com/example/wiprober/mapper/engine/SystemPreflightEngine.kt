package com.example.wiprober.mapper.engine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Impact level of a single environment preflight check. */
enum class PreflightSeverity { OK, WARNING, BLOCKING }

/** Remediation action surfaced by the UI for a preflight check item. */
enum class PreflightActionKind { NONE, REQUEST_PERMISSION, OPEN_DEV_OPTIONS, OPEN_LOCATION_SETTINGS, OPEN_BATTERY_SETTINGS, OPEN_APP_SETTINGS }

/** Stable identifier for each zero-config environment check. */
enum class PreflightCheckId {
    WIFI_SCAN_THROTTLE, DEVELOPER_MODE, PERM_FINE_LOCATION, PERM_READ_PHONE_STATE, PERM_BLUETOOTH_SCAN,
    PERM_ACTIVITY_RECOGNITION, PERM_CAMERA, PERM_POST_NOTIFICATIONS, LOCATION_SERVICES,
    ARCORE_AVAILABILITY, NATIVE_VIO_READINESS, STEP_SENSOR, GYRO_ORIENTATION_SENSOR, BATTERY_OPTIMIZATION, ROOT_OR_SHIZUKU
}

/** How Wi-Fi scan throttling was resolved or confirmed disabled. */
enum class ThrottleDisablePath { ALREADY_DISABLED, WRITE_SECURE_SETTINGS, SHIZUKU, ROOT }

/** Outcome of attempting a 1-click Wi-Fi scan-throttling disable cascade. */
sealed interface ThrottleDisableResult {
    val report: PreflightReport

    data class Disabled(val via: ThrottleDisablePath, override val report: PreflightReport) : ThrottleDisableResult

    sealed interface ActionRequired : ThrottleDisableResult {
        val adbGrantCommand: String
        val intentAction: String

        data class OpenDevOptions(
            override val adbGrantCommand: String, override val report: PreflightReport,
            override val intentAction: String = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        ) : ActionRequired

        data class EnableDevMode(
            override val adbGrantCommand: String, override val report: PreflightReport,
            override val intentAction: String = Settings.ACTION_DEVICE_INFO_SETTINGS
        ) : ActionRequired
    }
}

/** Immutable outcome of one preflight check. */
data class PreflightCheckItem(
    val id: PreflightCheckId, val severity: PreflightSeverity, val passed: Boolean,
    val detail: String, val action: PreflightActionKind = PreflightActionKind.NONE, val permission: String? = null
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
            wifiScanThrottleEnabled = true, fineLocationGranted = false, readPhoneStateGranted = false,
            activityRecognitionGranted = false, cameraGranted = false, postNotificationsGranted = false,
            locationEnabled = false, arCoreFallbackReason = ArSlamFallbackReason.ARCORE_NOT_INSTALLED,
            hasStepDetector = false, hasGyroOrRotationSensor = false, ignoringBatteryOptimizations = false,
            switchCapability = SwitchCapability.STOCK_DISABLED, timestampMs = 0L,
            developerModeEnabled = false, writeSecureSettingsGranted = false,
            bluetoothScanGranted = false, nativeVioReady = false, packageName = packageName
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

/** Stock-safe Android implementation of [ThrottleControlBridge] (zero root requirement). */
class AndroidThrottleControlBridge(context: Context) : ThrottleControlBridge {
    private val appContext = context.applicationContext

    override fun tryDisableViaSecureSettings(): Boolean = try {
        Settings.Global.putInt(appContext.contentResolver, SystemPreflightEngine.KEY_WIFI_SCAN_THROTTLE, 0)
    } catch (error: Throwable) {
        CrashAndLogManager.w(TAG, "WRITE_SECURE_SETTINGS putInt failed", error); false
    }

    override fun tryDisableViaShizuku(): Boolean {
        return try {
            val shizuku = Class.forName("rikka.shizuku.Shizuku")
            val alive = shizuku.getMethod("pingBinder").invoke(null) as? Boolean == true
            val perm = shizuku.getMethod("checkSelfPermission").invoke(null) as? Int ?: -1
            if (!alive || perm != PackageManager.PERMISSION_GRANTED) return false
            val newProc = shizuku.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
            ).apply { isAccessible = true }
            val cmd = arrayOf("settings", "put", "global", SystemPreflightEngine.KEY_WIFI_SCAN_THROTTLE, "0")
            val proc = newProc.invoke(null, cmd, null, null) as? Process ?: return false
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor() == 0
        } catch (_: ClassNotFoundException) {
            false
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "Shizuku throttle disable failed", error); false
        }
    }

    override fun tryDisableViaRoot(): Boolean = try {
        val proc = ProcessBuilder("su", "-c", SystemPreflightEngine.CMD_DISABLE_THROTTLE)
            .redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor() == 0
    } catch (error: Throwable) {
        CrashAndLogManager.w(TAG, "Root throttle disable failed", error); false
    }

    private companion object { const val TAG = "ThrottleControlBridge" }
}

/** Android API 30+ implementation of [PreflightProbe] with zero GMS compile dependency. */
class AndroidPreflightProbe(
    context: Context,
    private val clock: MillisClock = SystemMillisClock
) : PreflightProbe {
    private val appContext = context.applicationContext

    override fun probe(): PreflightSnapshot {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val location = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val sensors = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val power = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val cr = appContext.contentResolver

        val devMode = runCatching {
            Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val throttled = runCatching { wifi?.isScanThrottleEnabled }.getOrNull()
            ?: runCatching { Settings.Global.getInt(cr, SystemPreflightEngine.KEY_WIFI_SCAN_THROTTLE, 1) == 1 }.getOrDefault(true)
        val locationEnabled = runCatching { location?.isLocationEnabled == true }.getOrDefault(false)
        val ignoringBattery = runCatching { power?.isIgnoringBatteryOptimizations(appContext.packageName) == true }.getOrDefault(false)
        val postNotifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) isGranted(Manifest.permission.POST_NOTIFICATIONS) else true
        val btScanGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) isGranted(Manifest.permission.BLUETOOTH_SCAN) else true

        val hasStep = sensors?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null
        val hasGyroOrRot = sensors?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null ||
            sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
        val hasAccel = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        val hasCam = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

        return PreflightSnapshot(
            wifiScanThrottleEnabled = throttled,
            fineLocationGranted = isGranted(Manifest.permission.ACCESS_FINE_LOCATION),
            readPhoneStateGranted = isGranted(Manifest.permission.READ_PHONE_STATE),
            activityRecognitionGranted = isGranted(Manifest.permission.ACTIVITY_RECOGNITION),
            cameraGranted = isGranted(Manifest.permission.CAMERA),
            postNotificationsGranted = postNotifGranted,
            locationEnabled = locationEnabled,
            arCoreFallbackReason = ReflectiveArCorePoseSource(appContext).checkAvailability(),
            hasStepDetector = hasStep,
            hasGyroOrRotationSensor = hasGyroOrRot,
            ignoringBatteryOptimizations = ignoringBattery,
            switchCapability = DefaultActiveSwitchExecutor(activeSwitchEnabled = true).detectCapability(),
            timestampMs = clock.now(),
            developerModeEnabled = devMode,
            writeSecureSettingsGranted = isGranted(Manifest.permission.WRITE_SECURE_SETTINGS),
            bluetoothScanGranted = btScanGranted,
            nativeVioReady = hasCam && hasGyroOrRot && hasAccel,
            packageName = appContext.packageName
        )
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
}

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
        if (!initial.snapshot.wifiScanThrottleEnabled) return@withContext ThrottleDisableResult.Disabled(ThrottleDisablePath.ALREADY_DISABLED, initial)
        val attempts = listOf(
            Triple(initial.snapshot.writeSecureSettingsGranted, ThrottleDisablePath.WRITE_SECURE_SETTINGS, throttleBridge::tryDisableViaSecureSettings),
            Triple(initial.snapshot.switchCapability == SwitchCapability.SHIZUKU_AVAILABLE, ThrottleDisablePath.SHIZUKU, throttleBridge::tryDisableViaShizuku),
            Triple(initial.snapshot.switchCapability == SwitchCapability.ROOT_AVAILABLE, ThrottleDisablePath.ROOT, throttleBridge::tryDisableViaRoot)
        )
        for ((allowed, path, action) in attempts) {
            if (allowed && action()) {
                val after = refresh()
                if (!after.snapshot.wifiScanThrottleEnabled) return@withContext ThrottleDisableResult.Disabled(path, after)
            }
        }
        val latest = refresh()
        val adbCmd = adbGrantWriteSecureSettingsCommand(latest.snapshot.packageName)
        if (latest.snapshot.developerModeEnabled) ThrottleDisableResult.ActionRequired.OpenDevOptions(adbCmd, latest)
        else ThrottleDisableResult.ActionRequired.EnableDevMode(adbCmd, latest)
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
        id: PreflightCheckId, passed: Boolean, failSeverity: PreflightSeverity,
        okDetail: String, failDetail: String, failAction: PreflightActionKind, permission: String? = null
    ) = PreflightCheckItem(id, if (passed) PreflightSeverity.OK else failSeverity, passed, if (passed) okDetail else failDetail, if (passed) PreflightActionKind.NONE else failAction, permission)

    companion object {
        const val KEY_WIFI_SCAN_THROTTLE = "wifi_scan_throttle_enabled"
        const val CMD_DISABLE_THROTTLE = "settings put global $KEY_WIFI_SCAN_THROTTLE 0"

        fun adbGrantWriteSecureSettingsCommand(context: Context): String =
            adbGrantWriteSecureSettingsCommand(context.packageName)

        fun adbGrantWriteSecureSettingsCommand(packageName: String): String =
            "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

        fun developerOptionsIntent(): Intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun deviceInfoSettingsIntent(): Intent = Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun locationSettingsIntent(): Intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun batteryOptimizationSettingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun appDetailsSettingsIntent(packageName: String): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun intentForAction(action: PreflightActionKind, packageName: String): Intent? = when (action) {
            PreflightActionKind.OPEN_DEV_OPTIONS -> developerOptionsIntent()
            PreflightActionKind.OPEN_LOCATION_SETTINGS -> locationSettingsIntent()
            PreflightActionKind.OPEN_BATTERY_SETTINGS -> batteryOptimizationSettingsIntent()
            PreflightActionKind.OPEN_APP_SETTINGS -> appDetailsSettingsIntent(packageName)
            PreflightActionKind.REQUEST_PERMISSION, PreflightActionKind.NONE -> null
        }
    }
}
