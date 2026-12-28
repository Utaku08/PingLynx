package com.example.wiprober.mapper.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import java.io.File

/** Stock-safe Android implementation of [ThrottleControlBridge] (zero root requirement). */
class AndroidThrottleControlBridge(context: Context) : ThrottleControlBridge {
    private val appContext = context.applicationContext

    override fun tryDisableViaSecureSettings(): Boolean = try {
        Settings.Global.putInt(appContext.contentResolver, SystemPreflightEngine.KEY_WIFI_SCAN_THROTTLE, 0)
    } catch (error: Throwable) {
        CrashAndLogManager.w(TAG, "WRITE_SECURE_SETTINGS putInt failed", error)
        false
    }

    override fun tryDisableViaShizuku(): Boolean {
        return try {
            val shizuku = Class.forName("rikka.shizuku.Shizuku")
            val alive = shizuku.getMethod("pingBinder").invoke(null) as? Boolean == true
            val perm = shizuku.getMethod("checkSelfPermission").invoke(null) as? Int ?: -1
            if (!alive || perm != PackageManager.PERMISSION_GRANTED) return false
            val newProc = shizuku.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val cmd = arrayOf("settings", "put", "global", SystemPreflightEngine.KEY_WIFI_SCAN_THROTTLE, "0")
            val proc = newProc.invoke(null, cmd, null, null) as? Process ?: return false
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor() == 0
        } catch (_: ClassNotFoundException) {
            false
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "Shizuku throttle disable failed", error)
            false
        }
    }

    override fun tryDisableViaRoot(): Boolean = try {
        val proc = ProcessBuilder("su", "-c", SystemPreflightEngine.CMD_DISABLE_THROTTLE)
            .redirectErrorStream(true)
            .start()
        proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor() == 0
    } catch (error: Throwable) {
        CrashAndLogManager.w(TAG, "Root throttle disable failed", error)
        false
    }

    private companion object {
        const val TAG = "ThrottleControlBridge"
    }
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
            ?: runCatching {
                Settings.Global.getInt(cr, SystemPreflightEngine.KEY_WIFI_SCAN_THROTTLE, 1) == 1
            }.getOrDefault(true)
        val locationEnabled = runCatching { location?.isLocationEnabled == true }.getOrDefault(false)
        val ignoringBattery = runCatching {
            power?.isIgnoringBatteryOptimizations(appContext.packageName) == true
        }.getOrDefault(false)
        val postNotifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            isGranted(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }
        val btScanGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isGranted(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            true
        }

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
            arCoreFallbackReason = probeArCoreFallbackReason(),
            hasStepDetector = hasStep,
            hasGyroOrRotationSensor = hasGyroOrRot,
            ignoringBatteryOptimizations = ignoringBattery,
            switchCapability = probeSwitchCapability(),
            timestampMs = clock.now(),
            developerModeEnabled = devMode,
            writeSecureSettingsGranted = isGranted(Manifest.permission.WRITE_SECURE_SETTINGS),
            bluetoothScanGranted = btScanGranted,
            nativeVioReady = hasCam && hasGyroOrRot && hasAccel,
            packageName = appContext.packageName
        )
    }

    private fun probeArCoreFallbackReason(): ArSlamFallbackReason? {
        if (!isGranted(Manifest.permission.CAMERA)) {
            return ArSlamFallbackReason.CAMERA_PERMISSION_DENIED
        }
        return try {
            val apkCls = Class.forName("com.google.ar.core.ArCoreApk")
            val apk = apkCls.getMethod("getInstance").invoke(null)
                ?: return ArSlamFallbackReason.ARCORE_UNSUPPORTED_DEVICE
            val avail = apkCls.getMethod("checkAvailability", Context::class.java)
                .invoke(apk, appContext)
                ?: return ArSlamFallbackReason.ARCORE_UNSUPPORTED_DEVICE
            val isSupported = avail.javaClass.getMethod("isSupported").invoke(avail) as? Boolean ?: false
            if (!isSupported) return ArSlamFallbackReason.ARCORE_UNSUPPORTED_DEVICE
            val name = avail.javaClass.getMethod("name").invoke(avail) as? String
            if (name == "SUPPORTED_INSTALLED") null else ArSlamFallbackReason.ARCORE_NOT_INSTALLED
        } catch (_: ClassNotFoundException) {
            ArSlamFallbackReason.ARCORE_NOT_IN_CLASSPATH
        } catch (_: Throwable) {
            ArSlamFallbackReason.SESSION_ERROR
        }
    }

    private fun probeSwitchCapability(): SwitchCapability {
        val hasShizuku = runCatching { Class.forName("rikka.shizuku.Shizuku") }.isSuccess
        if (hasShizuku) return SwitchCapability.SHIZUKU_AVAILABLE
        val hasSu = SU_PATHS.any { File(it).canExecute() }
        return if (hasSu) SwitchCapability.ROOT_AVAILABLE else SwitchCapability.STOCK_DISABLED
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        val SU_PATHS = listOf("/system/xbin/su", "/system/bin/su", "/sbin/su")
    }
}
