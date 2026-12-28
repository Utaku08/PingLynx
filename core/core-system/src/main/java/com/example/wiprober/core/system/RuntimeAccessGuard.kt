package com.example.wiprober.core.system

import android.Manifest
import android.app.AppOpsManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import kotlinx.coroutines.CancellationException

/** Capabilities gated by [RuntimeAccessGuard]'s 3-step pipeline. */
enum class AccessCapability {
    WIFI_SCAN,
    WIFI_STATE,
    CELLULAR_INFO,
    BLE_SCAN,
    CAMERA,
    ACTIVITY_RECOGNITION,
    POST_NOTIFICATIONS,
    USAGE_STATS,
    SYSTEM_OVERLAY
}

/** Outcome of [RuntimeAccessGuard.check]. */
sealed interface AccessCheckResult {
    data object Granted : AccessCheckResult
    data class Denied(val degraded: EngineState.Degraded) : AccessCheckResult

    fun toDegradedOrNull(): EngineState.Degraded? = when (this) {
        Granted -> null
        is Denied -> degraded
    }
}

/** Testable platform probe backing [RuntimeAccessGuard]. */
interface RuntimeAccessProbe {
    val sdkInt: Int
    fun hasSystemFeature(feature: String): Boolean
    fun isPermissionGranted(permission: String): Boolean
    fun isWifiEnabled(): Boolean
    fun isLocationEnabled(): Boolean
    fun isBluetoothEnabled(): Boolean
    fun hasUsageStatsAccess(): Boolean
    fun canDrawOverlays(): Boolean
}

/** API 30-37 safe Android implementation of [RuntimeAccessProbe] with zero `!!`. */
class AndroidRuntimeAccessProbe(context: Context) : RuntimeAccessProbe {
    private val appContext = context.applicationContext

    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    override fun hasSystemFeature(feature: String): Boolean =
        runCatching { appContext.packageManager.hasSystemFeature(feature) }.getOrDefault(false)

    override fun isPermissionGranted(permission: String): Boolean = runCatching {
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun isWifiEnabled(): Boolean = runCatching {
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.isWifiEnabled == true
    }.getOrDefault(false)

    override fun isLocationEnabled(): Boolean = runCatching {
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        lm?.isLocationEnabled == true
    }.getOrDefault(false)

    override fun isBluetoothEnabled(): Boolean = runCatching {
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bm?.adapter?.isEnabled == true
    }.getOrDefault(false)

    override fun hasUsageStatsAccess(): Boolean = runCatching {
        val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return@runCatching false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            appContext.packageName
        )
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    override fun canDrawOverlays(): Boolean = runCatching {
        Settings.canDrawOverlays(appContext)
    }.getOrDefault(false)
}

/**
 * Mandatory 3-step access gate:
 * 1. SDK & hardware feature check
 * 2. Runtime permission check (API-level aware)
 * 3. OS toggle / special access check
 *
 * Returns [AccessCheckResult.Denied] wrapping an [EngineState.Degraded] cleanly instead of crashing.
 */
class RuntimeAccessGuard(private val probe: RuntimeAccessProbe) {

    constructor(context: Context) : this(AndroidRuntimeAccessProbe(context))

    fun check(capability: AccessCapability): AccessCheckResult = when (capability) {
        AccessCapability.WIFI_SCAN -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = PackageManager.FEATURE_WIFI,
            requiredPermissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            toggleChecks = listOf(
                ToggleCheck(probe::isWifiEnabled, "Wi-Fi is turned off", RemediationAction.OpenWifiSettings),
                ToggleCheck(probe::isLocationEnabled, "Location Services are turned off", RemediationAction.OpenLocationSettings)
            )
        )
        AccessCapability.WIFI_STATE -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = PackageManager.FEATURE_WIFI,
            requiredPermissions = emptyList(),
            toggleChecks = listOf(
                ToggleCheck(probe::isWifiEnabled, "Wi-Fi is turned off", RemediationAction.OpenWifiSettings)
            )
        )
        AccessCapability.CELLULAR_INFO -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = PackageManager.FEATURE_TELEPHONY,
            requiredPermissions = listOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.ACCESS_FINE_LOCATION
            ),
            toggleChecks = listOf(
                ToggleCheck(probe::isLocationEnabled, "Location Services are turned off", RemediationAction.OpenLocationSettings)
            )
        )
        AccessCapability.BLE_SCAN -> {
            val perms = if (probe.sdkInt >= Build.VERSION_CODES.S) {
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION)
            } else {
                listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            checkCustom(
                minSdk = Build.VERSION_CODES.R,
                requiredFeature = PackageManager.FEATURE_BLUETOOTH_LE,
                requiredPermissions = perms,
                toggleChecks = listOf(
                    ToggleCheck(probe::isBluetoothEnabled, "Bluetooth is turned off", RemediationAction.OpenBluetoothSettings),
                    ToggleCheck(probe::isLocationEnabled, "Location Services are turned off", RemediationAction.OpenLocationSettings)
                )
            )
        }
        AccessCapability.CAMERA -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = PackageManager.FEATURE_CAMERA_ANY,
            requiredPermissions = listOf(Manifest.permission.CAMERA),
            toggleChecks = emptyList()
        )
        AccessCapability.ACTIVITY_RECOGNITION -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = null,
            requiredPermissions = listOf(Manifest.permission.ACTIVITY_RECOGNITION),
            toggleChecks = emptyList()
        )
        AccessCapability.POST_NOTIFICATIONS -> {
            val perms = if (probe.sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                listOf(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                emptyList()
            }
            checkCustom(
                minSdk = Build.VERSION_CODES.R,
                requiredFeature = null,
                requiredPermissions = perms,
                toggleChecks = emptyList()
            )
        }
        AccessCapability.USAGE_STATS -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = null,
            requiredPermissions = emptyList(),
            toggleChecks = listOf(
                ToggleCheck(probe::hasUsageStatsAccess, "Usage Access permission is not enabled", RemediationAction.OpenUsageAccessSettings)
            )
        )
        AccessCapability.SYSTEM_OVERLAY -> checkCustom(
            minSdk = Build.VERSION_CODES.R,
            requiredFeature = null,
            requiredPermissions = emptyList(),
            toggleChecks = listOf(
                ToggleCheck(probe::canDrawOverlays, "Display over other apps is not enabled", RemediationAction.OpenOverlaySettings)
            )
        )
    }

    /** Executes the 3-step pipeline for custom requirements. */
    fun checkCustom(
        minSdk: Int = Build.VERSION_CODES.R,
        requiredFeature: String? = null,
        requiredPermissions: List<String> = emptyList(),
        toggleChecks: List<ToggleCheck> = emptyList()
    ): AccessCheckResult {
        // Step 1: SDK & hardware feature check
        if (probe.sdkInt < minSdk) {
            return AccessCheckResult.Denied(
                EngineState.Degraded(
                    code = DegradeCode.SDK_UNSUPPORTED,
                    reason = "Requires Android API $minSdk (current API ${probe.sdkInt})",
                    recoverable = false
                )
            )
        }
        if (requiredFeature != null && !probe.hasSystemFeature(requiredFeature)) {
            return AccessCheckResult.Denied(
                EngineState.Degraded(
                    code = DegradeCode.HARDWARE_UNAVAILABLE,
                    reason = "Required hardware feature unavailable: $requiredFeature",
                    recoverable = false
                )
            )
        }

        // Step 2: Runtime permission check
        val missing = requiredPermissions.filterNot { probe.isPermissionGranted(it) }
        if (missing.isNotEmpty()) {
            return AccessCheckResult.Denied(
                EngineState.Degraded(
                    code = DegradeCode.PERMISSION_DENIED,
                    reason = "Missing runtime permissions: ${missing.joinToString()}",
                    recoverable = true,
                    remediation = RemediationAction.RequestPermissions(missing)
                )
            )
        }

        // Step 3: OS toggle / special access check
        for (toggle in toggleChecks) {
            if (!toggle.isEnabled()) {
                return AccessCheckResult.Denied(
                    EngineState.Degraded(
                        code = DegradeCode.OS_TOGGLE_OFF,
                        reason = toggle.reason,
                        recoverable = true,
                        remediation = toggle.remediation
                    )
                )
            }
        }
        return AccessCheckResult.Granted
    }

    /** Runs [block] only if [capability] passes all 3 steps, catching platform security/state failures. */
    inline fun <T> guard(
        capability: AccessCapability,
        code: ErrorCode = ErrorCode.INTERNAL,
        block: () -> T
    ): AppResult<T> {
        when (val result = check(capability)) {
            AccessCheckResult.Granted -> Unit
            is AccessCheckResult.Denied -> {
                val mappedCode = when (result.degraded.code) {
                    DegradeCode.SDK_UNSUPPORTED -> ErrorCode.UNSUPPORTED
                    DegradeCode.HARDWARE_UNAVAILABLE -> ErrorCode.HARDWARE_UNAVAILABLE
                    DegradeCode.PERMISSION_DENIED -> ErrorCode.PERMISSION_DENIED
                    DegradeCode.OS_TOGGLE_OFF -> ErrorCode.OS_TOGGLE_OFF
                    DegradeCode.THROTTLED -> ErrorCode.THROTTLED
                    DegradeCode.CAMERA_HAL_BUSY -> ErrorCode.CAMERA_HAL_BUSY
                    DegradeCode.IO_ERROR -> ErrorCode.IO_FAILURE
                    DegradeCode.INTERNAL_ERROR -> ErrorCode.INTERNAL
                }
                return AppResult.Failure(
                    code = mappedCode,
                    message = result.degraded.reason,
                    recoverable = result.degraded.recoverable
                )
            }
        }
        return try {
            AppResult.Success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (security: SecurityException) {
            AppResult.Failure(ErrorCode.SECURITY_EXCEPTION, security.message ?: "SecurityException", security)
        } catch (illegalState: IllegalStateException) {
            AppResult.Failure(ErrorCode.STATE_CONFLICT, illegalState.message ?: "IllegalStateException", illegalState)
        } catch (error: Throwable) {
            AppResult.Failure(code, error.message ?: error::class.java.simpleName ?: code.name, error)
        }
    }

    data class ToggleCheck(
        val isEnabled: () -> Boolean,
        val reason: String,
        val remediation: RemediationAction
    )
}
