package com.example.wiprober.engine.guard

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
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
import com.example.wiprober.MainActivity
import com.example.wiprober.R
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.GuardEventSeverity
import com.example.wiprober.data.db.GuardEventType
import com.example.wiprober.data.db.KnownDevice
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.data.db.NetworkGuardCodecs
import com.example.wiprober.data.db.NetworkGuardEvent
import com.example.wiprober.data.db.knownDeviceDao
import com.example.wiprober.data.db.networkGuardEventDao
import com.example.wiprober.engine.network.DeviceClassificationResult
import com.example.wiprober.engine.network.DeviceClassifierEngine
import com.example.wiprober.engine.network.DiscoveredLanHost
import com.example.wiprober.engine.network.LanDiscoveryEngine
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** User-selectable cadence for battery-safe periodic Network Guard sweeps. */
sealed class GuardScheduleMode {
    data class IntervalHours(val hours: Int) : GuardScheduleMode()
    data class FixedHour(val hourOfDay: Int, val minuteOfHour: Int = 0) : GuardScheduleMode()
}

/** Configuration for [NetworkGuardWorker] scheduling, filtering, and retention. */
data class GuardScanConfig(
    val schedule: GuardScheduleMode = GuardScheduleMode.IntervalHours(4),
    val requireUnmeteredWifi: Boolean = true,
    val requireBatteryNotLow: Boolean = true,
    val notifyUnknownJoined: Boolean = true,
    val notifyWatchedOffline: Boolean = true,
    val offlineGraceMs: Long = 0L,
    val retentionDays: Int = 30
)

/** Pure JVM scheduling math for [GuardScheduleMode]. */
object NetworkGuardSchedulePolicy {
    fun clampedIntervalHours(hours: Int): Long = hours.coerceIn(1, 24).toLong()

    fun computeInitialDelayMillis(
        nowMs: Long,
        hourOfDay: Int,
        minuteOfHour: Int = 0,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val targetHour = hourOfDay.coerceIn(0, 23)
        val targetMin = minuteOfHour.coerceIn(0, 59)
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, targetMin)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (cal.timeInMillis - nowMs).coerceAtLeast(0L)
    }
}

/** Output of reconciling a fresh LAN sweep against stored per-SSID history. */
data class GuardDiffResult(
    val updatedDevices: List<KnownDevice>,
    val events: List<NetworkGuardEvent>,
    val unknownJoined: List<KnownDevice>,
    val watchedOffline: List<KnownDevice>,
    val seededBaseline: Boolean
)

/** Pure JVM diff engine detecting unknown joins, watched offline/online transitions, and IP changes. */
object NetworkGuardDiffEngine {
    fun deviceKey(host: DiscoveredLanHost): String {
        val mac = host.mac?.trim()?.uppercase().orEmpty()
        return if (mac.isNotEmpty()) mac.take(32) else "IP:${host.ip.trim()}".take(32)
    }

    fun reconcile(
        ssid: String,
        previous: List<KnownDevice>,
        discovered: List<DiscoveredLanHost>,
        nowMs: Long,
        offlineGraceMs: Long = 0L,
        seedBaselineIfEmpty: Boolean = true,
        classify: (DiscoveredLanHost) -> DeviceClassificationResult = DeviceClassifierEngine::classify
    ): GuardDiffResult {
        val cleanSsid = NetworkGuardCodecs.normalizeSsid(ssid)
        val prevMap = previous.associateBy { NetworkGuardCodecs.normalizeMacOrKey(it.mac) }
        val isBaselineSeed = seedBaselineIfEmpty && prevMap.isEmpty()

        val updated = LinkedHashMap<String, KnownDevice>()
        val events = ArrayList<NetworkGuardEvent>()
        val unknownJoined = ArrayList<KnownDevice>()
        val watchedOffline = ArrayList<KnownDevice>()
        val seenKeys = HashSet<String>()

        for (host in discovered) {
            val key = deviceKey(host)
            seenKeys.add(key)
            val prev = prevMap[key]
            val cls = classify(host)
            val resolvedType = cls.primaryType.name
            val resolvedLabel = host.hostname.ifEmpty { prev?.hostname.orEmpty() }
            val resolvedVendor = host.vendor.ifEmpty { prev?.vendor.orEmpty() }

            if (prev == null) {
                val trust = if (isBaselineSeed) KnownDeviceTrust.TRUSTED else KnownDeviceTrust.UNKNOWN
                val rec = KnownDevice(
                    mac = key, ssid = cleanSsid, lastIp = host.ip, hostname = resolvedLabel,
                    vendor = resolvedVendor, deviceType = resolvedType, confidencePercent = cls.confidencePercent,
                    trust = trust, watched = false, isOnline = true,
                    firstSeenTs = nowMs, lastSeenTs = nowMs, seenCount = 1
                )
                updated[key] = rec
                if (!isBaselineSeed) {
                    unknownJoined.add(rec)
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.UNKNOWN_DEVICE_JOINED,
                            severity = GuardEventSeverity.ALERT,
                            title = "Unknown device joined",
                            details = buildDeviceSummary(rec),
                            timestampMs = nowMs
                        )
                    )
                }
            } else {
                val rec = prev.copy(
                    lastIp = host.ip, hostname = resolvedLabel, vendor = resolvedVendor,
                    deviceType = if (cls.confidencePercent >= prev.confidencePercent) resolvedType else prev.deviceType,
                    confidencePercent = maxOf(prev.confidencePercent, cls.confidencePercent),
                    isOnline = true, lastSeenTs = nowMs, seenCount = prev.seenCount + 1
                )
                updated[key] = rec

                if (!prev.isOnline && prev.watched) {
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.WATCHED_DEVICE_ONLINE,
                            severity = GuardEventSeverity.INFO,
                            title = "Watched device online",
                            details = buildDeviceSummary(rec),
                            timestampMs = nowMs
                        )
                    )
                }
                if (prev.lastIp.isNotEmpty() && prev.lastIp != host.ip) {
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.IP_CHANGED,
                            severity = GuardEventSeverity.INFO,
                            title = "Device IP changed",
                            details = "${displayName(rec)}: ${prev.lastIp} -> ${host.ip}",
                            timestampMs = nowMs
                        )
                    )
                }
                if (prev.deviceType != "UNKNOWN" && resolvedType != "UNKNOWN" &&
                    prev.deviceType != resolvedType && cls.confidencePercent >= 70
                ) {
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.DEVICE_TYPE_CHANGED,
                            severity = GuardEventSeverity.INFO,
                            title = "Device type updated",
                            details = "${displayName(rec)}: ${prev.deviceType} -> $resolvedType",
                            timestampMs = nowMs
                        )
                    )
                }
            }
        }

        for ((key, prev) in prevMap) {
            if (key in seenKeys) continue
            val pastGrace = (nowMs - prev.lastSeenTs) >= offlineGraceMs.coerceAtLeast(0L)
            if (prev.isOnline && pastGrace) {
                val offline = prev.copy(isOnline = false)
                updated[key] = offline
                if (prev.watched) {
                    watchedOffline.add(offline)
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = prev.lastIp,
                            eventType = GuardEventType.WATCHED_DEVICE_OFFLINE,
                            severity = GuardEventSeverity.WARNING,
                            title = "Watched device offline",
                            details = buildDeviceSummary(offline),
                            timestampMs = nowMs
                        )
                    )
                }
            } else {
                updated[key] = prev
            }
        }

        return GuardDiffResult(updated.values.toList(), events, unknownJoined, watchedOffline, isBaselineSeed)
    }

    private fun displayName(d: KnownDevice): String =
        d.customLabel.ifEmpty { d.hostname }.ifEmpty { d.vendor }.ifEmpty { d.lastIp.ifEmpty { d.mac } }

    private fun buildDeviceSummary(d: KnownDevice): String =
        "${displayName(d)} (${d.lastIp} | ${d.mac} | ${d.deviceType})"
}

/**
 * Battery-safe [CoroutineWorker] running periodic LAN sweeps, reconciling per-SSID device history,
 * and posting notifications with a 1-tap Deep Scan action for newly joined unknown hosts.
 */
class NetworkGuardWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!isWifiConnected()) return Result.success()
        val discovery = LanDiscoveryEngine(applicationContext)
        val cidr = discovery.detectLocalCidr() ?: return Result.success()
        val ssid = resolveCurrentSsid(cidr)
        val nowMs = System.currentTimeMillis()
        val notifyUnknown = inputData.getBoolean(KEY_NOTIFY_UNKNOWN, true)
        val notifyOffline = inputData.getBoolean(KEY_NOTIFY_OFFLINE, true)
        val offlineGraceMs = inputData.getLong(KEY_OFFLINE_GRACE_MS, 0L)
        val retentionDays = inputData.getInt(KEY_RETENTION_DAYS, 30).coerceIn(1, 365)

        return try {
            val scanSettings = MapperSettings(
                lanCidr = cidr,
                lanConcurrency = 32,
                lanTimeoutMs = 250,
                resolveOuiVendors = true
            )
            val progress = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
                discovery.discover(scanSettings, cidr).lastOrNull()
            } ?: return Result.success()

            val db = AppDatabase.getInstance(applicationContext)
            val deviceDao = db.knownDeviceDao()
            val eventDao = db.networkGuardEventDao()

            val previous = deviceDao.getBySsid(ssid)
            val diff = NetworkGuardDiffEngine.reconcile(
                ssid = ssid,
                previous = previous,
                discovered = progress.hosts,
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
                postUnknownJoinedNotifications(diff.unknownJoined, ssid)
            }
            if (notifyOffline && diff.watchedOffline.isNotEmpty()) {
                postWatchedOfflineNotifications(diff.watchedOffline, ssid)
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

    @Suppress("DEPRECATION")
    private fun resolveCurrentSsid(cidrFallback: String): String {
        val raw = runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.connectionInfo?.ssid?.trim()?.removeSurrounding("\"")
        }.getOrNull()
        return if (raw.isNullOrBlank() || raw == "<unknown ssid>") {
            "lan:$cidrFallback"
        } else {
            NetworkGuardCodecs.normalizeSsid(raw)
        }
    }

    private fun ensureNotificationChannel() {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return NotificationManagerCompat.from(applicationContext).areNotificationsEnabled()
    }

    private fun postUnknownJoinedNotifications(devices: List<KnownDevice>, ssid: String) {
        if (!canPostNotifications()) return
        ensureNotificationChannel()
        val mgr = NotificationManagerCompat.from(applicationContext)
        for (device in devices.take(MAX_NOTIFICATIONS_PER_RUN)) {
            val deepScanIntent = Intent(applicationContext, MainActivity::class.java).apply {
                action = ACTION_NETWORK_GUARD_DEEP_SCAN
                putExtra(EXTRA_TARGET_IP, device.lastIp)
                putExtra(EXTRA_TARGET_MAC, device.mac)
                putExtra(EXTRA_SSID, ssid)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val reqCode = (device.mac + ":" + device.lastIp).hashCode()
            val pending = PendingIntent.getActivity(
                applicationContext,
                reqCode,
                deepScanIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val label = device.hostname.ifEmpty { device.vendor }.ifEmpty { device.lastIp }
            val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Unknown device joined ($ssid)")
                .setContentText("$label • ${device.lastIp} • ${device.deviceType}")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .addAction(0, "Deep Scan", pending)
                .build()
            try {
                mgr.notify(NOTIF_UNKNOWN_BASE + (reqCode and 0x0FFF), notif)
            } catch (_: SecurityException) {
                // Permission revoked between check and notify.
            }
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
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Watched device offline ($ssid)")
                .setContentText("$label (${device.lastIp}) is unreachable")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
            try {
                mgr.notify(NOTIF_OFFLINE_BASE + (reqCode and 0x0FFF), notif)
            } catch (_: SecurityException) {
                // Permission revoked between check and notify.
            }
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
