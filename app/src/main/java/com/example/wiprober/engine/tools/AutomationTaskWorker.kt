package com.example.wiprober.engine.tools

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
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
import com.example.wiprober.engine.network.LanDiscoveryEngine
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.network.NetToolsParsers
import com.example.wiprober.mapper.engine.MapperSettings
import com.google.gson.GsonBuilder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class AutomationTaskKind { DEEP_SCAN, PING_WATCH, SITES_CHECK, AUTO_EXPORT }

data class AutomationTaskConfig(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val kind: AutomationTaskKind,
    val intervalMinutes: Long = 60L,
    val enabled: Boolean = true,
    val targetHost: String = "",
    val pingCount: Int = 4,
    val pingMaxLossPct: Double = 50.0,
    val notifyOnAnomaly: Boolean = true,
    val lastRunMs: Long = 0L,
    val lastStatus: String = "IDLE"
)

data class AutomationRunLog(
    val id: Long = 0L,
    val taskId: String,
    val kind: AutomationTaskKind,
    val success: Boolean,
    val summary: String,
    val ranAtMs: Long = System.currentTimeMillis()
)

interface AutomationTaskStore {
    suspend fun upsertTask(task: AutomationTaskConfig)
    suspend fun listTasks(): List<AutomationTaskConfig>
    fun observeTasks(): Flow<List<AutomationTaskConfig>>
    suspend fun deleteTask(taskId: String)
    suspend fun recordRun(log: AutomationRunLog)
    suspend fun getRunLogs(taskId: String? = null, limit: Int = 50): List<AutomationRunLog>
}

class InMemoryAutomationTaskStore : AutomationTaskStore {
    private val tasks = LinkedHashMap<String, AutomationTaskConfig>()
    private val logs = ArrayList<AutomationRunLog>()
    private var nextLogId = 1L
    private val tick = MutableStateFlow(0L)

    override suspend fun upsertTask(task: AutomationTaskConfig) = synchronized(this) { tasks[task.id] = task; tick.value = tick.value + 1L }
    override suspend fun listTasks(): List<AutomationTaskConfig> = synchronized(this) { tasks.values.toList() }
    override fun observeTasks(): Flow<List<AutomationTaskConfig>> = tick.map { listTasks() }
    override suspend fun deleteTask(taskId: String) = synchronized(this) { tasks.remove(taskId); tick.value = tick.value + 1L }
    override suspend fun recordRun(log: AutomationRunLog) = synchronized(this) {
        logs.add(0, log.copy(id = nextLogId++))
        if (logs.size > 200) logs.removeAt(logs.lastIndex)
        tasks[log.taskId]?.let { tasks[log.taskId] = it.copy(lastRunMs = log.ranAtMs, lastStatus = if (log.success) "OK" else "ALERT") }
        tick.value = tick.value + 1L
    }
    override suspend fun getRunLogs(taskId: String?, limit: Int): List<AutomationRunLog> = synchronized(this) {
        logs.filter { taskId == null || it.taskId == taskId }.take(limit)
    }
}

/** Additive WAL SQLite persistence for automation tasks and bounded run history. */
class SqliteAutomationTaskStore(
    private val database: AppDatabase,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : AutomationTaskStore {
    private val tick = MutableStateFlow(0L)

    private fun ensureTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_TASKS (
                id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                kind TEXT NOT NULL,
                interval_min INTEGER NOT NULL DEFAULT 60,
                enabled INTEGER NOT NULL DEFAULT 1,
                target_host TEXT NOT NULL DEFAULT '',
                ping_count INTEGER NOT NULL DEFAULT 4,
                ping_max_loss REAL NOT NULL DEFAULT 50.0,
                notify INTEGER NOT NULL DEFAULT 1,
                last_run_ms INTEGER NOT NULL DEFAULT 0,
                last_status TEXT NOT NULL DEFAULT 'IDLE'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_LOGS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                success INTEGER NOT NULL,
                summary TEXT NOT NULL,
                ran_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override suspend fun upsertTask(task: AutomationTaskConfig) = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        db.insertWithOnConflict(TABLE_TASKS, null, ContentValues().apply {
            put("id", task.id); put("label", task.label.take(64)); put("kind", task.kind.name)
            put("interval_min", task.intervalMinutes.coerceAtLeast(15L)); put("enabled", if (task.enabled) 1 else 0)
            put("target_host", task.targetHost.take(253)); put("ping_count", task.pingCount.coerceIn(1, 20))
            put("ping_max_loss", task.pingMaxLossPct.coerceIn(1.0, 100.0))
            put("notify", if (task.notifyOnAnomaly) 1 else 0)
            put("last_run_ms", task.lastRunMs); put("last_status", task.lastStatus.take(16))
        }, SQLiteDatabase.CONFLICT_REPLACE)
        tick.value = tick.value + 1L
    }

    override suspend fun listTasks(): List<AutomationTaskConfig> = withContext(dispatchers.io) { queryTasks() }
    override fun observeTasks(): Flow<List<AutomationTaskConfig>> = tick.map { queryTasks() }.flowOn(dispatchers.io)

    override suspend fun deleteTask(taskId: String) = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        db.delete(TABLE_TASKS, "id = ?", arrayOf(taskId))
        db.delete(TABLE_LOGS, "task_id = ?", arrayOf(taskId))
        tick.value = tick.value + 1L
    }

    override suspend fun recordRun(log: AutomationRunLog) = withContext(dispatchers.io) {
        val db = database.writableDatabase; ensureTables(db)
        db.insert(TABLE_LOGS, null, ContentValues().apply {
            put("task_id", log.taskId); put("kind", log.kind.name)
            put("success", if (log.success) 1 else 0); put("summary", log.summary.take(240)); put("ran_at_ms", log.ranAtMs)
        })
        db.update(TABLE_TASKS, ContentValues().apply {
            put("last_run_ms", log.ranAtMs); put("last_status", if (log.success) "OK" else "ALERT")
        }, "id = ?", arrayOf(log.taskId))
        db.execSQL("DELETE FROM $TABLE_LOGS WHERE id NOT IN (SELECT id FROM $TABLE_LOGS ORDER BY id DESC LIMIT 200)")
        tick.value = tick.value + 1L
    }

    override suspend fun getRunLogs(taskId: String?, limit: Int): List<AutomationRunLog> = withContext(dispatchers.io) {
        val db = database.readableDatabase; ensureTables(db)
        val out = ArrayList<AutomationRunLog>()
        val sql = if (taskId == null) "SELECT id,task_id,kind,success,summary,ran_at_ms FROM $TABLE_LOGS ORDER BY id DESC LIMIT ?"
        else "SELECT id,task_id,kind,success,summary,ran_at_ms FROM $TABLE_LOGS WHERE task_id = ? ORDER BY id DESC LIMIT ?"
        val args = if (taskId == null) arrayOf(limit.coerceIn(1, 200).toString()) else arrayOf(taskId, limit.coerceIn(1, 200).toString())
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(
                AutomationRunLog(c.getLong(0), c.getString(1).orEmpty(),
                    AutomationTaskKind.entries.firstOrNull { it.name == c.getString(2) } ?: AutomationTaskKind.SITES_CHECK,
                    c.getInt(3) == 1, c.getString(4).orEmpty(), c.getLong(5))
            )
        }
        out
    }

    private fun queryTasks(): List<AutomationTaskConfig> = runCatching {
        val db = database.readableDatabase; ensureTables(db)
        val out = ArrayList<AutomationTaskConfig>()
        db.rawQuery("SELECT id,label,kind,interval_min,enabled,target_host,ping_count,ping_max_loss,notify,last_run_ms,last_status FROM $TABLE_TASKS ORDER BY label ASC", null).use { c ->
            while (c.moveToNext()) out.add(
                AutomationTaskConfig(c.getString(0).orEmpty(), c.getString(1).orEmpty(),
                    AutomationTaskKind.entries.firstOrNull { it.name == c.getString(2) } ?: AutomationTaskKind.SITES_CHECK,
                    c.getLong(3), c.getInt(4) == 1, c.getString(5).orEmpty(), c.getInt(6), c.getDouble(7),
                    c.getInt(8) == 1, c.getLong(9), c.getString(10).orEmpty())
            )
        }
        out
    }.getOrDefault(emptyList())

    private companion object {
        const val TABLE_TASKS = "automation_tasks"
        const val TABLE_LOGS = "automation_run_logs"
    }
}

/** WorkManager runner for `Deep Scan`, `Ping Watch`, `Sites Check`, and secret-free `Auto-Export`. */
class AutomationTaskWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val kind = inputData.getString(KEY_TASK_KIND)?.let { k -> AutomationTaskKind.entries.firstOrNull { it.name == k } }
            ?: return Result.failure()
        val label = inputData.getString(KEY_LABEL).orEmpty().ifBlank { kind.name }
        val targetHost = inputData.getString(KEY_TARGET_HOST).orEmpty()
        val pingCount = inputData.getInt(KEY_PING_COUNT, 4).coerceIn(1, 20)
        val maxLoss = inputData.getDouble(KEY_MAX_LOSS_PCT, 50.0)
        val notify = inputData.getBoolean(KEY_NOTIFY, true)
        val db = AppDatabase.getInstance(applicationContext)
        val taskStore = SqliteAutomationTaskStore(db)

        return try {
            val (ok, summary) = when (kind) {
                AutomationTaskKind.DEEP_SCAN -> runDeepScan(db)
                AutomationTaskKind.PING_WATCH -> runPingWatch(targetHost, pingCount, maxLoss)
                AutomationTaskKind.SITES_CHECK -> runSitesCheck(db)
                AutomationTaskKind.AUTO_EXPORT -> runAutoExport(db)
            }
            taskStore.recordRun(AutomationRunLog(taskId = taskId, kind = kind, success = ok, summary = summary))
            if (!ok && notify) postNotification(taskId, label, summary)
            Result.success()
        } catch (t: Throwable) {
            CrashAndLogManager.w(LOG_TAG, "AutomationTaskWorker failed ($kind)", t)
            taskStore.recordRun(AutomationRunLog(taskId = taskId, kind = kind, success = false, summary = t.message?.take(120) ?: "Error"))
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    private suspend fun runDeepScan(db: AppDatabase): Pair<Boolean, String> {
        if (!isWifiConnected()) return true to "Skipped: Wi-Fi disconnected"
        val engine = LanDiscoveryEngine(applicationContext)
        val cidr = engine.detectLocalCidr() ?: return true to "Skipped: no LAN CIDR"
        val settings = MapperSettings(lanCidr = cidr, lanConcurrency = 32, lanTimeoutMs = 250, resolveOuiVendors = true)
        val res = withTimeoutOrNull(35_000L) { engine.discover(settings, cidr).lastOrNull() }
            ?: return false to "Deep scan timed out"
        db.lanHostDao().upsertAll(res.hosts.map { it.toRecord() })
        return true to "Deep scan found ${res.hosts.size} hosts on $cidr"
    }

    private suspend fun runPingWatch(host: String, count: Int, maxLossPct: Double): Pair<Boolean, String> {
        if (!NetToolsParsers.isValidHost(host)) return false to "Invalid target host"
        val progress = NetToolsEngine().ping(host.trim(), count = count).lastOrNull()
            ?: return false to "No ping output"
        val ok = progress.error == null && progress.stats.lossPercent < maxLossPct
        val avg = progress.stats.avgMs?.let { "%.1f ms".format(it) } ?: "n/a"
        return ok to "Ping $host: loss=${"%.0f".format(progress.stats.lossPercent)}%, avg=$avg"
    }

    private suspend fun runSitesCheck(db: AppDatabase): Pair<Boolean, String> {
        val store = SqliteSiteMonitorStore(db)
        val prober = SiteUptimeProber()
        val sites = store.listSites().filter { it.enabled }
        var down = 0
        for (site in sites) {
            val sample = prober.check(site)
            store.recordSample(sample)
            if (!sample.up) down++
        }
        return (down == 0) to "Checked ${sites.size} sites ($down down)"
    }

    private suspend fun runAutoExport(db: AppDatabase): Pair<Boolean, String> {
        val exportDir = File(applicationContext.filesDir, EXPORT_DIR_NAME).apply { mkdirs() }.canonicalFile
        val target = File(exportDir, "auto_export_${System.currentTimeMillis()}.json").canonicalFile
        if (target.parentFile != exportDir) return false to "Blocked unsafe export path"
        val payload = mapOf(
            "schema" to "pinglynx-auto-export-v1",
            "exportedAtMs" to System.currentTimeMillis(),
            "recentSpeedtests" to db.speedtestDao().getRecent(20),
            "lanHosts" to db.lanHostDao().getAll(100),
            "monitoredSites" to SqliteSiteMonitorStore(db).listSites()
        )
        target.writeText(GsonBuilder().setPrettyPrinting().create().toJson(payload), StandardCharsets.UTF_8)
        exportDir.listFiles()?.filter { it.isFile && it.name.startsWith("auto_export_") }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_AUTO_EXPORTS)?.forEach { runCatching { it.delete() } }
        return true to "Exported ${target.name} (secret-free)"
    }

    private fun isWifiConnected(): Boolean = runCatching {
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    private fun postNotification(taskId: String, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.createNotificationChannel(NotificationChannel(CHANNEL_ID, "PingLynx Automation", NotificationManager.IMPORTANCE_DEFAULT))
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher).setContentTitle("Automation Alert: $title").setContentText(text)
            .setAutoCancel(true).build()
        try {
            NotificationManagerCompat.from(applicationContext).notify(NOTIF_BASE + (taskId.hashCode() and 0x0FFF), notif)
        } catch (_: SecurityException) {
            // Permission revoked between check and notify.
        }
    }

    companion object {
        const val CHANNEL_ID = "pinglynx_automation"
        const val EXPORT_DIR_NAME = "auto_exports"
        private const val MAX_AUTO_EXPORTS = 20
        private const val NOTIF_BASE = 56000
        private const val LOG_TAG = "AutomationTaskWorker"
        const val KEY_TASK_ID = "task_id"
        const val KEY_TASK_KIND = "task_kind"
        const val KEY_LABEL = "task_label"
        const val KEY_TARGET_HOST = "target_host"
        const val KEY_PING_COUNT = "ping_count"
        const val KEY_MAX_LOSS_PCT = "max_loss_pct"
        const val KEY_NOTIFY = "notify"
    }
}

/** Scheduler helpers wrapping WorkManager for recurring & one-shot automation tasks. */
object AutomationTaskScheduler {
    private fun uniqueName(taskId: String) = "pinglynx_auto_$taskId"

    private fun buildData(config: AutomationTaskConfig): Data = Data.Builder()
        .putString(AutomationTaskWorker.KEY_TASK_ID, config.id)
        .putString(AutomationTaskWorker.KEY_TASK_KIND, config.kind.name)
        .putString(AutomationTaskWorker.KEY_LABEL, config.label)
        .putString(AutomationTaskWorker.KEY_TARGET_HOST, config.targetHost)
        .putInt(AutomationTaskWorker.KEY_PING_COUNT, config.pingCount)
        .putDouble(AutomationTaskWorker.KEY_MAX_LOSS_PCT, config.pingMaxLossPct)
        .putBoolean(AutomationTaskWorker.KEY_NOTIFY, config.notifyOnAnomaly)
        .build()

    fun schedulePeriodic(context: Context, config: AutomationTaskConfig) {
        if (!config.enabled) { cancel(context, config.id); return }
        val req = PeriodicWorkRequestBuilder<AutomationTaskWorker>(config.intervalMinutes.coerceAtLeast(15L), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(buildData(config))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(uniqueName(config.id), ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    fun runOnceNow(context: Context, config: AutomationTaskConfig) {
        val req = OneTimeWorkRequestBuilder<AutomationTaskWorker>().setInputData(buildData(config)).build()
        WorkManager.getInstance(context).enqueue(req)
    }

    fun cancel(context: Context, taskId: String) {
        WorkManager.getInstance(context).cancelUniqueWork(uniqueName(taskId))
    }
}
