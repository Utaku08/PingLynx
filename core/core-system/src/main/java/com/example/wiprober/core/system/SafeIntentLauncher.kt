package com.example.wiprober.core.system

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import kotlinx.coroutines.CancellationException

/**
 * Wraps every `startActivity()` call with [ActivityNotFoundException] / [SecurityException]
 * recovery, optional fallback intents, and structured logging via [CrashAndLogManager].
 */
object SafeIntentLauncher {
    private const val DEFAULT_TAG = "SafeIntentLauncher"

    fun startActivity(
        context: Context,
        intent: Intent,
        fallbackIntent: Intent? = null,
        tag: String = DEFAULT_TAG
    ): AppResult<Unit> {
        val primary = prepareIntent(context, intent)
        return try {
            context.startActivity(primary)
            AppResult.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (notFound: ActivityNotFoundException) {
            if (fallbackIntent != null) {
                CrashAndLogManager.w(tag, "Activity not found for ${primary.action}; trying fallback", notFound)
                return startActivity(context, fallbackIntent, fallbackIntent = null, tag = tag)
            }
            CrashAndLogManager.w(tag, "Activity not found for ${primary.action}", notFound)
            AppResult.Failure(
                code = ErrorCode.ACTIVITY_NOT_FOUND,
                message = notFound.message ?: "No activity found to handle intent",
                cause = notFound,
                recoverable = true
            )
        } catch (security: SecurityException) {
            CrashAndLogManager.w(tag, "SecurityException launching ${primary.action}", security)
            AppResult.Failure(
                code = ErrorCode.SECURITY_EXCEPTION,
                message = security.message ?: "Permission denied launching activity",
                cause = security,
                recoverable = true
            )
        } catch (error: Throwable) {
            CrashAndLogManager.e(tag, "Unexpected failure launching ${primary.action}", error)
            AppResult.Failure(
                code = ErrorCode.INTERNAL,
                message = error.message ?: error::class.java.simpleName ?: "Intent launch failed",
                cause = error,
                recoverable = true
            )
        }
    }

    fun startActivityForAction(
        context: Context,
        action: String,
        data: Uri? = null,
        fallbackAction: String? = null,
        tag: String = DEFAULT_TAG
    ): AppResult<Unit> {
        val primary = Intent(action).apply { if (data != null) setData(data) }
        val fallback = fallbackAction?.let { Intent(it) }
        return startActivity(context, primary, fallback, tag)
    }

    /** Routes a typed [RemediationAction] to the matching Android Settings screen safely. */
    fun launchRemediation(
        context: Context,
        remediation: RemediationAction,
        packageName: String = context.packageName
    ): AppResult<Unit> = when (remediation) {
        is RemediationAction.RequestPermissions -> AppResult.Failure(
            code = ErrorCode.INVALID_INPUT,
            message = "RequestPermissions must be handled by an Activity Result launcher",
            recoverable = true
        )
        RemediationAction.OpenWifiSettings -> startActivityForAction(
            context, Settings.ACTION_WIFI_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenLocationSettings -> startActivityForAction(
            context, Settings.ACTION_LOCATION_SOURCE_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenBluetoothSettings -> startActivityForAction(
            context, Settings.ACTION_BLUETOOTH_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenDeveloperOptions -> startActivityForAction(
            context, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, fallbackAction = Settings.ACTION_DEVICE_INFO_SETTINGS
        )
        RemediationAction.OpenDeviceInfoSettings -> startActivityForAction(
            context, Settings.ACTION_DEVICE_INFO_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenAppSettings -> startActivityForAction(
            context,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            data = Uri.fromParts("package", packageName, null),
            fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenUsageAccessSettings -> startActivityForAction(
            context, Settings.ACTION_USAGE_ACCESS_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenOverlaySettings -> startActivityForAction(
            context,
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            data = Uri.fromParts("package", packageName, null),
            fallbackAction = Settings.ACTION_SETTINGS
        )
        RemediationAction.OpenBatterySettings -> startActivityForAction(
            context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS
        )
    }

    private fun prepareIntent(context: Context, intent: Intent): Intent =
        if (context is Activity) intent else Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Extension wrapper around [SafeIntentLauncher.startActivity]. */
fun Context.safeStartActivity(
    intent: Intent,
    fallbackIntent: Intent? = null,
    tag: String = "SafeIntentLauncher"
): AppResult<Unit> = SafeIntentLauncher.startActivity(this, intent, fallbackIntent, tag)
