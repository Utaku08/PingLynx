package com.example.wiprober.engine.guard

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.KnownDevice
import com.example.wiprober.data.db.knownDeviceDao
import com.example.wiprober.data.db.networkGuardEventDao
import io.pinglynx.engine.security.R
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Battery-safe [CoroutineWorker] running periodic LAN sweeps, reconciling per-SSID device history
 * strictly through `:core:core-storage` unified [AppDatabase], and posting alerts safely.
 * ZERO ad-hoc SQLite DDL; ZERO `:app` direct dependencies.
 */
class NetworkGuardWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!isWifiConnected()) return Result.success()
        val nowMs = System.currentTimeMillis()
        val notifyUnknown = inputData.getBoolean(KEY_NOTIFY_UNKNOWN, true)
        val notifyOffline = inputData.getBoolean(KEY_NOTIFY_OFFLINE, true)
        val offlineGraceMs = inputData.getLong(KEY_OFFLINE_GRACE_MS, 0L)
        val retentionDays = inputData.getInt(KEY_RETENTION_DAYS, 30).coerceIn(1, 365)

        return try {
            val sweep = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
                NetworkGuardEngine.runRegisteredOrFallbackSweep(applicationContext)
            } ?: return Result.success()

            val db = AppDatabase.getInstance(applicationContext)
            val deviceDao = db.knownDeviceDao()
            val eventDao = db.networkGuardEventDao()

            val previous = deviceDao.getBySsid(sweep.ssid)
            val diff = NetworkGuardDiffEngine.reconcile(
                ssid = sweep.ssid,
                previous = previous,
                discovered = sweep.hosts,
                nowMs = nowMs,
                offlineGraceMs = offlineGraceMs
            )

            deviceDao.upsertAll(diff.updatedDevices)
            if (diff.events.isNotEmpty()) {
                eventDao.insertAll(diff.events)
            }
            val cutoffMs = nowMs - TimeUnit.DAYS.toMillis(retentionDays.toLong())
            eventDao.pruneOlderThan(cutoffMs)
            deviceDao.pruneOlderThan(cutoffMs)

            if (notifyUnknown && diff.unknownJoined.isNotEmpty()) {
                postUnknownJoinedNotifications(diff.unknownJoined, sweep.ssid)
            }
            if (notifyOffline && diff.watchedOffline.isNotEmpty()) {
                postWatchedOfflineNotifications(diff.watchedOffline, sweep.ssid)
            }
            Result.success()
        } catch (t: Throwable) {
            CrashAndLogManager.w(LOG_TAG, "NetworkGuard sweep failed", t)
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    private fun isWifiConnected(): Boolean = try {
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    } catch (_: SecurityException) {
        false
    }

    private fun ensureNotificationChannel() {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Network Guard",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts for unknown devices joining or watched devices going offline"
        }
        nm.createNotificationChannel(channel)
    }

    private fun canPostNotifications(): Boolean {
        val guard = RuntimeAccessGuard(applicationContext)
        return guard.check(AccessCapability.POST_NOTIFICATIONS) is AccessCheckResult.Granted &&
            runCatching { NotificationManagerCompat.from(applicationContext).areNotificationsEnabled() }.getOrDefault(false)
    }

    private fun buildDeepScanIntent(device: KnownDevice, ssid: String): Intent {
        val base = Intent(ACTION_NETWORK_GUARD_DEEP_SCAN).apply {
            setPackage(applicationContext.packageName)
            putExtra(EXTRA_TARGET_IP, device.lastIp)
            putExtra(EXTRA_TARGET_MAC, device.mac)
            putExtra(EXTRA_SSID, ssid)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val resolvable = applicationContext.packageManager.resolveActivity(base, 0) != null
        return if (resolvable) base else {
            applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)?.apply {
                putExtra(EXTRA_TARGET_IP, device.lastIp)
                putExtra(EXTRA_TARGET_MAC, device.mac)
                putExtra(EXTRA_SSID, ssid)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            } ?: base
        }
    }

    private fun postUnknownJoinedNotifications(devices: List<KnownDevice>, ssid: String) {
        if (!canPostNotifications()) return
        ensureNotificationChannel()
        val mgr = NotificationManagerCompat.from(applicationContext)
        for (device in devices.take(MAX_NOTIFICATIONS_PER_RUN)) {
            val reqCode = (device.mac + ":" + device.lastIp).hashCode()
            val pending = PendingIntent.getActivity(
                applicationContext,
                reqCode,
                buildDeepScanIntent(device, ssid),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val label = device.hostname.ifEmpty { device.vendor }.ifEmpty { device.lastIp }
            val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_guard_shield)
                .setContentTitle("Unknown device joined ($ssid)")
                .setContentText("$label • ${device.lastIp} • ${device.deviceType}")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .addAction(0, "Deep Scan", pending)
                .build()
            try {
                mgr.notify(NOTIF_UNKNOWN_BASE + (reqCode and 0x0FFF), notif)
            } catch (_: SecurityException) { }
        }
    }

    private fun postWatchedOfflineNotifications(devices: List<KnownDevice>, ssid: String) {
        if (!canPostNotifications()) return
        ensureNotificationChannel()
        val mgr = NotificationManagerCompat.from(applicationContext)
        for (device in devices.take(MAX_NOTIFICATIONS_PER_RUN)) {
            val reqCode = ("off:" + device.mac).hashCode()
            val label = device.customLabel.ifEmpty { device.hostname }.ifEmpty { device.mac }
            val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_guard_shield)
                .setContentTitle("Watched device offline ($ssid)")
                .setContentText("$label (${device.lastIp}) is unreachable")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
            try {
                mgr.notify(NOTIF_OFFLINE_BASE + (reqCode and 0x0FFF), notif)
            } catch (_: SecurityException) { }
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "pinglynx_network_guard_periodic"
        const val UNIQUE_ONCE_WORK_NAME = "pinglynx_network_guard_once"
        const val CHANNEL_ID = "pinglynx_network_guard"
        const val ACTION_NETWORK_GUARD_DEEP_SCAN = "io.pinglynx.app.ACTION_NETWORK_GUARD_DEEP_SCAN"
        const val EXTRA_TARGET_IP = "extra_target_ip"
        const val EXTRA_TARGET_MAC = "extra_target_mac"
        const val EXTRA_SSID = "extra_ssid"

        private const val KEY_NOTIFY_UNKNOWN = "notify_unknown"
        private const val KEY_NOTIFY_OFFLINE = "notify_offline"
        private const val KEY_OFFLINE_GRACE_MS = "offline_grace_ms"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val SCAN_TIMEOUT_MS = 35_000L
        private const val MAX_NOTIFICATIONS_PER_RUN = 5
        private const val NOTIF_UNKNOWN_BASE = 41000
        private const val NOTIF_OFFLINE_BASE = 45000
        private const val LOG_TAG = "NetworkGuardWorker"

        fun schedulePeriodic(context: Context, config: GuardScanConfig = GuardScanConfig()) {
            val (intervalHours, initialDelayMs) = when (val mode = config.schedule) {
                is GuardScheduleMode.IntervalHours ->
                    NetworkGuardSchedulePolicy.clampedIntervalHours(mode.hours) to 0L
                is GuardScheduleMode.FixedHour ->
                    24L to NetworkGuardSchedulePolicy.computeInitialDelayMillis(
                        System.currentTimeMillis(), mode.hourOfDay, mode.minuteOfHour
                    )
            }
            val flexMinutes = (intervalHours * 10L).coerceIn(15L, 60L)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (config.requireUnmeteredWifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(config.requireBatteryNotLow)
                .build()
            val input = workDataOf(
                KEY_NOTIFY_UNKNOWN to config.notifyUnknownJoined,
                KEY_NOTIFY_OFFLINE to config.notifyWatchedOffline,
                KEY_OFFLINE_GRACE_MS to config.offlineGraceMs.coerceAtLeast(0L),
                KEY_RETENTION_DAYS to config.retentionDays.coerceIn(1, 365)
            )
            val request = PeriodicWorkRequestBuilder<NetworkGuardWorker>(
                intervalHours, TimeUnit.HOURS,
                flexMinutes, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setInputData(input)
                .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(UNIQUE_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun runOnceNow(context: Context, config: GuardScanConfig = GuardScanConfig()) {
            val input = workDataOf(
                KEY_NOTIFY_UNKNOWN to config.notifyUnknownJoined,
                KEY_NOTIFY_OFFLINE to config.notifyWatchedOffline,
                KEY_OFFLINE_GRACE_MS to config.offlineGraceMs.coerceAtLeast(0L),
                KEY_RETENTION_DAYS to config.retentionDays.coerceIn(1, 365)
            )
            val req = OneTimeWorkRequestBuilder<NetworkGuardWorker>()
                .setInputData(input)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_ONCE_WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}
