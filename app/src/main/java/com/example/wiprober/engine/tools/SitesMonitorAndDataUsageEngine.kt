package com.example.wiprober.engine.tools

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.wiprober.R
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.data.db.AppDatabase
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

enum class SiteProbeProtocol { HTTPS, HTTP, TCP }

data class MonitoredSite(
    val id: Long = 0L,
    val label: String,
    val target: String,
    val protocol: SiteProbeProtocol = SiteProbeProtocol.HTTPS,
    val port: Int = when (protocol) {
        SiteProbeProtocol.HTTPS -> 443
        SiteProbeProtocol.HTTP -> 80
        SiteProbeProtocol.TCP -> 22
    },
    val expectedStatusMin: Int = 200,
    val expectedStatusMax: Int = 399,
    val enabled: Boolean = true,
    val lastUp: Boolean? = null,
    val lastLatencyMs: Long? = null,
    val lastStatusCode: Int? = null,
    val lastError: String? = null,
    val lastCheckedMs: Long = 0L,
    val consecutiveFailures: Int = 0
)

data class SiteCheckSample(
    val id: Long = 0L,
    val siteId: Long,
    val up: Boolean,
    val latencyMs: Long,
    val statusCode: Int? = null,
    val error: String? = null,
    val checkedAtMs: Long = System.currentTimeMillis()
)

interface SiteMonitorStore {
    suspend fun upsertSite(site: MonitoredSite): Long
    suspend fun listSites(): List<MonitoredSite>
    fun observeSites(): Flow<List<MonitoredSite>>
    suspend fun deleteSite(siteId: Long)
    suspend fun recordSample(sample: SiteCheckSample): MonitoredSite?
    suspend fun getHistory(siteId: Long, limit: Int = 100): List<SiteCheckSample>
    suspend fun pruneHistoryOlderThan(cutoffMs: Long): Int
}

class InMemorySiteMonitorStore : SiteMonitorStore {
    private var nextSiteId = 1L
    private var nextSampleId = 1L
    private val sites = LinkedHashMap<Long, MonitoredSite>()
    private val history = ArrayList<SiteCheckSample>()
    private val tick = MutableStateFlow(0L)

    override suspend fun upsertSite(site: MonitoredSite): Long = synchronized(this) {
        val id = if (site.id > 0L) site.id else nextSiteId++
        sites[id] = site.copy(id = id); tick.value = tick.value + 1L
        id
    }
    override suspend fun listSites(): List<MonitoredSite> = synchronized(this) { sites.values.toList() }
    override fun observeSites(): Flow<List<MonitoredSite>> = tick.map { listSites() }
    override suspend fun deleteSite(siteId: Long) = synchronized(this) {
        sites.remove(siteId); history.removeAll { it.siteId == siteId }; tick.value = tick.value + 1L
    }
    override suspend fun recordSample(sample: SiteCheckSample): MonitoredSite? = synchronized(this) {
        history.add(sample.copy(id = nextSampleId++))
        val prev = sites[sample.siteId] ?: return@synchronized null
        val updated = prev.copy(
            lastUp = sample.up, lastLatencyMs = sample.latencyMs, lastStatusCode = sample.statusCode,
            lastError = sample.error, lastCheckedMs = sample.checkedAtMs,
            consecutiveFailures = if (sample.up) 0 else prev.consecutiveFailures + 1
        )
        sites[sample.siteId] = updated; tick.value = tick.value + 1L
        updated
    }
    override suspend fun getHistory(siteId: Long, limit: Int): List<SiteCheckSample> = synchronized(this) {
        history.filter { it.siteId == siteId }.sortedByDescending { it.checkedAtMs }.take(limit)
    }
    override suspend fun pruneHistoryOlderThan(cutoffMs: Long): Int = synchronized(this) {
        val before = history.size; history.removeAll { it.checkedAtMs < cutoffMs }; before - history.size
    }
}

/** Additive WAL SQLite store for monitored sites and uptime history (zero destructive migrations). */
class SqliteSiteMonitorStore(
    private val database: AppDatabase,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : SiteMonitorStore {
    private val tick = MutableStateFlow(0L)

    private fun ensureTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SITES (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                label TEXT NOT NULL,
                target TEXT NOT NULL,
                protocol TEXT NOT NULL,
                port INTEGER NOT NULL,
                expected_min INTEGER NOT NULL DEFAULT 200,
                expected_max INTEGER NOT NULL DEFAULT 399,
                enabled INTEGER NOT NULL DEFAULT 1,
                last_up INTEGER,
                last_latency_ms INTEGER,
                last_status_code INTEGER,
                last_error TEXT,
                last_checked_ms INTEGER NOT NULL DEFAULT 0,
                consecutive_failures INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_HISTORY (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                site_id INTEGER NOT NULL,
                up INTEGER NOT NULL,
                latency_ms INTEGER NOT NULL,
                status_code INTEGER,
                error TEXT,
                checked_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_site_history_site_ts ON $TABLE_HISTORY(site_id, checked_at_ms DESC)")
    }

    override suspend fun upsertSite(site: MonitoredSite): Long = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        val cv = ContentValues().apply {
            put("label", site.label.take(64)); put("target", site.target.take(253))
            put("protocol", site.protocol.name); put("port", site.port.coerceIn(1, 65535))
            put("expected_min", site.expectedStatusMin); put("expected_max", site.expectedStatusMax)
            put("enabled", if (site.enabled) 1 else 0)
        }
        val id = if (site.id > 0L) {
            db.update(TABLE_SITES, cv, "id = ?", arrayOf(site.id.toString())); site.id
        } else db.insert(TABLE_SITES, null, cv)
        tick.value++; id
    }

    override suspend fun listSites(): List<MonitoredSite> = withContext(dispatchers.io) { querySites() }
    override fun observeSites(): Flow<List<MonitoredSite>> = tick.map { querySites() }.flowOn(dispatchers.io)

    override suspend fun deleteSite(siteId: Long) = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        db.delete(TABLE_HISTORY, "site_id = ?", arrayOf(siteId.toString()))
        db.delete(TABLE_SITES, "id = ?", arrayOf(siteId.toString()))
        tick.value = tick.value + 1L
    }

    override suspend fun recordSample(sample: SiteCheckSample): MonitoredSite? = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        db.insert(TABLE_HISTORY, null, ContentValues().apply {
            put("site_id", sample.siteId); put("up", if (sample.up) 1 else 0)
            put("latency_ms", sample.latencyMs.coerceAtLeast(0L))
            if (sample.statusCode != null) put("status_code", sample.statusCode) else putNull("status_code")
            put("error", sample.error?.take(160)); put("checked_at_ms", sample.checkedAtMs)
        })
        val current = querySites().firstOrNull { it.id == sample.siteId } ?: return@withContext null
        val failures = if (sample.up) 0 else current.consecutiveFailures + 1
        db.update(TABLE_SITES, ContentValues().apply {
            put("last_up", if (sample.up) 1 else 0); put("last_latency_ms", sample.latencyMs.coerceAtLeast(0L))
            if (sample.statusCode != null) put("last_status_code", sample.statusCode) else putNull("last_status_code")
            put("last_error", sample.error?.take(160)); put("last_checked_ms", sample.checkedAtMs)
            put("consecutive_failures", failures)
        }, "id = ?", arrayOf(sample.siteId.toString()))
        tick.value++
        current.copy(lastUp = sample.up, lastLatencyMs = sample.latencyMs, lastStatusCode = sample.statusCode,
            lastError = sample.error, lastCheckedMs = sample.checkedAtMs, consecutiveFailures = failures)
    }

    override suspend fun getHistory(siteId: Long, limit: Int): List<SiteCheckSample> = withContext(dispatchers.io) {
        val db = database.readableDatabase; ensureTables(db)
        val out = ArrayList<SiteCheckSample>()
        db.rawQuery("SELECT id, site_id, up, latency_ms, status_code, error, checked_at_ms FROM $TABLE_HISTORY WHERE site_id = ? ORDER BY checked_at_ms DESC LIMIT ?",
            arrayOf(siteId.toString(), limit.coerceIn(1, 500).toString())).use { c ->
            while (c.moveToNext()) out.add(
                SiteCheckSample(c.getLong(0), c.getLong(1), c.getInt(2) == 1, c.getLong(3),
                    if (c.isNull(4)) null else c.getInt(4), c.getString(5), c.getLong(6))
            )
        }
        out
    }

    override suspend fun pruneHistoryOlderThan(cutoffMs: Long): Int = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        db.delete(TABLE_HISTORY, "checked_at_ms < ?", arrayOf(cutoffMs.toString()))
    }

    private fun querySites(): List<MonitoredSite> = runCatching {
        val db = database.readableDatabase; ensureTables(db)
        val out = ArrayList<MonitoredSite>()
        db.rawQuery("SELECT id,label,target,protocol,port,expected_min,expected_max,enabled,last_up,last_latency_ms,last_status_code,last_error,last_checked_ms,consecutive_failures FROM $TABLE_SITES ORDER BY label ASC", null).use { c ->
            while (c.moveToNext()) out.add(
                MonitoredSite(
                    id = c.getLong(0), label = c.getString(1).orEmpty(), target = c.getString(2).orEmpty(),
                    protocol = SiteProbeProtocol.entries.firstOrNull { it.name == c.getString(3) } ?: SiteProbeProtocol.HTTPS,
                    port = c.getInt(4), expectedStatusMin = c.getInt(5), expectedStatusMax = c.getInt(6),
                    enabled = c.getInt(7) == 1, lastUp = if (c.isNull(8)) null else c.getInt(8) == 1,
                    lastLatencyMs = if (c.isNull(9)) null else c.getLong(9),
                    lastStatusCode = if (c.isNull(10)) null else c.getInt(10),
                    lastError = c.getString(11), lastCheckedMs = c.getLong(12), consecutiveFailures = c.getInt(13)
                )
            )
        }
        out
    }.getOrDefault(emptyList())

    private companion object {
        const val TABLE_SITES = "monitored_sites"
        const val TABLE_HISTORY = "site_check_history"
    }
}

fun interface SiteProbeTransport {
    suspend fun probe(site: MonitoredSite, timeoutMs: Int): SiteCheckSample
}

/** Validates targets and runs bounded HTTP(S)/TCP uptime probes with redirect disabled. */
class SiteUptimeProber(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val transport: SiteProbeTransport = DefaultSiteProbeTransport(dispatchers)
) {
    suspend fun check(site: MonitoredSite, timeoutMs: Int = 5_000): SiteCheckSample {
        if (!isValidTarget(site)) {
            return SiteCheckSample(siteId = site.id, up = false, latencyMs = 0L, error = "Invalid target")
        }
        return transport.probe(site, timeoutMs.coerceIn(500, 15_000))
    }

    companion object {
        fun isValidTarget(site: MonitoredSite): Boolean {
            val t = site.target.trim()
            if (t.isEmpty() || t.any { it.code < 0x20 || it.code == 0x7F } || site.port !in 1..65535) return false
            return when (site.protocol) {
                SiteProbeProtocol.TCP -> !t.contains(" ") && !t.contains("/")
                SiteProbeProtocol.HTTP, SiteProbeProtocol.HTTPS -> {
                    val lower = t.lowercase()
                    if ("://" in lower && !lower.startsWith("http://") && !lower.startsWith("https://")) return false
                    val rawUrl = if (lower.startsWith("http://") || lower.startsWith("https://")) t else "${site.protocol.name.lowercase()}://$t"
                    runCatching { URL(rawUrl).let { (it.protocol == "http" || it.protocol == "https") && it.host.isNotBlank() } }.getOrDefault(false)
                }
            }
        }

        fun computeUptimePercent(samples: List<SiteCheckSample>): Double {
            if (samples.isEmpty()) return 100.0
            return (samples.count { it.up } * 100.0) / samples.size
        }
    }
}

private class DefaultSiteProbeTransport(private val dispatchers: DispatcherProvider) : SiteProbeTransport {
    override suspend fun probe(site: MonitoredSite, timeoutMs: Int): SiteCheckSample = withContext(dispatchers.io) {
        val start = System.currentTimeMillis()
        try {
            if (site.protocol == SiteProbeProtocol.TCP) {
                Socket().use { s -> s.connect(InetSocketAddress(site.target.trim(), site.port), timeoutMs) }
                SiteCheckSample(siteId = site.id, up = true, latencyMs = System.currentTimeMillis() - start, checkedAtMs = System.currentTimeMillis())
            } else {
                val raw = site.target.trim()
                val url = URL(if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "${site.protocol.name.lowercase()}://$raw:${site.port}/")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = timeoutMs; readTimeout = timeoutMs
                    instanceFollowRedirects = false; useCaches = false
                    setRequestProperty("User-Agent", "PingLynx-SitesMonitor/3.1")
                }
                val code = conn.responseCode
                runCatching { conn.inputStream?.use { it.read(ByteArray(4096)) } }
                conn.disconnect()
                val ok = code in site.expectedStatusMin..site.expectedStatusMax
                SiteCheckSample(siteId = site.id, up = ok, latencyMs = System.currentTimeMillis() - start, statusCode = code,
                    error = if (ok) null else "HTTP $code", checkedAtMs = System.currentTimeMillis())
            }
        } catch (t: Throwable) {
            SiteCheckSample(siteId = site.id, up = false, latencyMs = System.currentTimeMillis() - start,
                error = (t.message ?: t::class.java.simpleName).take(120), checkedAtMs = System.currentTimeMillis())
        }
    }
}

/** WorkManager periodic checker for monitored HTTP(S)/TCP sites with downtime/recovery notifications. */
class SitesMonitorWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val store = SqliteSiteMonitorStore(AppDatabase.getInstance(applicationContext))
        val prober = SiteUptimeProber()
        return try {
            for (site in store.listSites().filter { it.enabled }) {
                val wasUp = site.lastUp
                val sample = prober.check(site)
                val updated = store.recordSample(sample) ?: continue
                if (!sample.up && wasUp != false) postAlert(updated, isDown = true)
                else if (sample.up && wasUp == false) postAlert(updated, isDown = false)
            }
            store.pruneHistoryOlderThan(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30))
            Result.success()
        } catch (t: Throwable) {
            CrashAndLogManager.w(LOG_TAG, "SitesMonitorWorker failed", t)
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    private fun postAlert(site: MonitoredSite, isDown: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Sites Uptime Monitor", NotificationManager.IMPORTANCE_HIGH))
        val title = if (isDown) "Site DOWN: ${site.label}" else "Site RECOVERED: ${site.label}"
        val text = if (isDown) "${site.target} • ${site.lastError ?: "unreachable"}" else "${site.target} • ${site.lastLatencyMs ?: 0} ms"
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(text)
            .setPriority(if (isDown) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true).build()
        try {
            NotificationManagerCompat.from(applicationContext).notify(NOTIF_BASE + (site.id.toInt() and 0x0FFF), notif)
        } catch (_: SecurityException) {
            // Permission revoked between check and notify.
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "pinglynx_sites_monitor_periodic"
        const val CHANNEL_ID = "pinglynx_sites_monitor"
        private const val NOTIF_BASE = 51000
        private const val LOG_TAG = "SitesMonitorWorker"

        fun schedulePeriodic(context: Context, intervalMinutes: Long = 15L) {
            val req = PeriodicWorkRequestBuilder<SitesMonitorWorker>(intervalMinutes.coerceAtLeast(15L), TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(UNIQUE_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
        fun runOnceNow(context: Context) {
            WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<SitesMonitorWorker>().build())
        }
        fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME) }
    }
}

enum class UsageAccessStatus { GRANTED, DENIED_NEEDS_SETTINGS, UNSUPPORTED }
data class TrafficTotals(val rxBytes: Long = 0L, val txBytes: Long = 0L) { val totalBytes: Long get() = rxBytes + txBytes }
data class AppTrafficUsage(val uid: Int, val wifi: TrafficTotals, val mobile: TrafficTotals)
data class DataUsageSnapshot(
    val accessStatus: UsageAccessStatus,
    val wifiTotals: TrafficTotals,
    val mobileTotals: TrafficTotals,
    val topApps: List<AppTrafficUsage> = emptyList(),
    val windowMs: Long = 0L,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val usedFallbackTrafficStats: Boolean = false
)

/** Wi-Fi & Mobile Rx/Tx usage engine with graceful `PACKAGE_USAGE_STATS` flow and `TrafficStats` fallback. */
class DataUsageEngine(private val dispatchers: DispatcherProvider = DefaultDispatcherProvider) {
    fun checkUsageAccessStatus(context: Context): UsageAccessStatus = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return UsageAccessStatus.UNSUPPORTED
        val mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        if (mode == AppOpsManager.MODE_ALLOWED) UsageAccessStatus.GRANTED else UsageAccessStatus.DENIED_NEEDS_SETTINGS
    } catch (_: Throwable) {
        UsageAccessStatus.UNSUPPORTED
    }

    fun buildUsageAccessSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    @Suppress("DEPRECATION")
    suspend fun queryUsage(context: Context, windowMs: Long = TimeUnit.DAYS.toMillis(1)): DataUsageSnapshot = withContext(dispatchers.io) {
        val now = System.currentTimeMillis()
        val start = (now - windowMs.coerceAtLeast(60_000L)).coerceAtLeast(0L)
        val status = checkUsageAccessStatus(context)
        if (status == UsageAccessStatus.GRANTED) {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
            if (nsm != null) {
                val res = runCatching {
                    val wifiDev = nsm.querySummaryForDevice(ConnectivityManager.TYPE_WIFI, null, start, now)
                    val mobDev = nsm.querySummaryForDevice(ConnectivityManager.TYPE_MOBILE, null, start, now)
                    val perUid = HashMap<Int, Pair<TrafficTotals, TrafficTotals>>()
                    collectPerUid(nsm, ConnectivityManager.TYPE_WIFI, start, now, isWifi = true, perUid)
                    collectPerUid(nsm, ConnectivityManager.TYPE_MOBILE, start, now, isWifi = false, perUid)
                    val apps = perUid.entries.map { (uid, pair) -> AppTrafficUsage(uid, pair.first, pair.second) }
                        .sortedByDescending { it.wifi.totalBytes + it.mobile.totalBytes }.take(25)
                    DataUsageSnapshot(status, TrafficTotals(wifiDev.rxBytes, wifiDev.txBytes), TrafficTotals(mobDev.rxBytes, mobDev.txBytes), apps, windowMs, now, false)
                }
                if (res.isSuccess) return@withContext res.getOrThrow()
            }
        }
        val mobRx = clampTraffic(TrafficStats.getMobileRxBytes())
        val mobTx = clampTraffic(TrafficStats.getMobileTxBytes())
        val allRx = clampTraffic(TrafficStats.getTotalRxBytes())
        val allTx = clampTraffic(TrafficStats.getTotalTxBytes())
        DataUsageSnapshot(status, TrafficTotals((allRx - mobRx).coerceAtLeast(0L), (allTx - mobTx).coerceAtLeast(0L)), TrafficTotals(mobRx, mobTx), emptyList(), windowMs, now, true)
    }

    private fun collectPerUid(nsm: NetworkStatsManager, netType: Int, start: Long, end: Long, isWifi: Boolean, out: MutableMap<Int, Pair<TrafficTotals, TrafficTotals>>) {
        val stats = nsm.querySummary(netType, null, start, end)
        val bucket = NetworkStats.Bucket()
        while (stats.hasNextBucket()) {
            stats.getNextBucket(bucket)
            val prev = out[bucket.uid] ?: (TrafficTotals() to TrafficTotals())
            out[bucket.uid] = if (isWifi) {
                prev.first.copy(rxBytes = prev.first.rxBytes + bucket.rxBytes, txBytes = prev.first.txBytes + bucket.txBytes) to prev.second
            } else {
                prev.first to prev.second.copy(rxBytes = prev.second.rxBytes + bucket.rxBytes, txBytes = prev.second.txBytes + bucket.txBytes)
            }
        }
        stats.close()
    }

    private fun clampTraffic(v: Long): Long = if (v == TrafficStats.UNSUPPORTED.toLong() || v < 0L) 0L else v
}
