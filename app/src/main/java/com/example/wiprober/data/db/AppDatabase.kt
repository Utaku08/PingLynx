package com.example.wiprober.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Lightweight zero-dependency SQLite database (WAL mode, parameterized queries, reactive [Flow]s)
 * storing speedtest history, discovered LAN hosts, and exported survey index entries.
 */
class AppDatabase internal constructor(
    context: Context,
    dbName: String? = DB_NAME,
    internal val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : SQLiteOpenHelper(context.applicationContext, dbName, null, DB_VERSION) {

    private val speedtestTick = MutableStateFlow(0L)
    private val lanHostTick = MutableStateFlow(0L)
    private val surveyIndexTick = MutableStateFlow(0L)
    internal val siteProjectTick = MutableStateFlow(0L)
    internal val floorSurveyTick = MutableStateFlow(0L)

    private val speedtestDaoImpl = SpeedtestDaoImpl()
    private val lanHostDaoImpl = LanHostDaoImpl()
    private val surveyIndexDaoImpl = SurveyIndexDaoImpl()
    private val siteProjectDaoImpl = SiteProjectDaoImpl(this)
    private val floorSurveyDaoImpl = FloorSurveyDaoImpl(this)

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (sql in DbSchema.CREATE_STATEMENTS) {
            db.execSQL(sql)
        }
        for (sql in SiteProjectSchema.CREATE_STATEMENTS) {
            db.execSQL(sql)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            for (sql in SiteProjectSchema.MIGRATION_1_TO_2) {
                db.execSQL(sql)
            }
        }
    }

    fun speedtestDao(): SpeedtestDao = speedtestDaoImpl
    fun lanHostDao(): LanHostDao = lanHostDaoImpl
    fun surveyIndexDao(): SurveyIndexDao = surveyIndexDaoImpl
    fun siteProjectDao(): SiteProjectDao = siteProjectDaoImpl
    fun floorSurveyDao(): FloorSurveyDao = floorSurveyDaoImpl

    internal fun clampLimit(limit: Int): Int = limit.coerceIn(1, MAX_QUERY_LIMIT)

    internal fun bump(tick: MutableStateFlow<Long>) {
        tick.update { it + 1L }
    }

    internal fun <T> safeRead(tag: String, fallback: T, block: (SQLiteDatabase) -> T): T = try {
        block(readableDatabase)
    } catch (e: SQLiteException) {
        CrashAndLogManager.e(LOG_TAG, "$tag read failed", e)
        fallback
    }

    internal fun <T> safeWrite(tag: String, fallback: T, block: (SQLiteDatabase) -> T): T = try {
        block(writableDatabase)
    } catch (e: SQLiteException) {
        CrashAndLogManager.e(LOG_TAG, "$tag write failed", e)
        fallback
    }

    private inner class SpeedtestDaoImpl : SpeedtestDao {
        override suspend fun insert(record: SpeedtestRecord): Long = withContext(dispatchers.io) {
            val id = safeWrite("speedtest.insert", -1L) { db ->
                val cv = ContentValues().apply {
                    put(DbSchema.COL_MODE, record.mode.name)
                    put(DbSchema.COL_DOWN_MBPS, DbCodecs.finiteOrZero(record.downloadMbps))
                    put(DbSchema.COL_UP_MBPS, DbCodecs.finiteOrZero(record.uploadMbps))
                    put(DbSchema.COL_PING_MS, DbCodecs.finiteOrZero(record.pingMs))
                    put(DbSchema.COL_JITTER_MS, DbCodecs.finiteOrZero(record.jitterMs))
                    put(DbSchema.COL_SSID, record.ssid.take(128))
                    put(DbSchema.COL_BSSID, record.bssid.take(32))
                    put(DbSchema.COL_TARGET_HOST, record.targetHost.take(253))
                    put(DbSchema.COL_TIMESTAMP_MS, record.timestampMs)
                }
                db.insert(DbSchema.TABLE_SPEEDTEST, null, cv)
            }
            if (id >= 0L) bump(speedtestTick)
            id
        }

        override suspend fun getRecent(limit: Int): List<SpeedtestRecord> = withContext(dispatchers.io) {
            queryRecent(limit)
        }

        override fun observeRecent(limit: Int): Flow<List<SpeedtestRecord>> =
            speedtestTick.map { queryRecent(limit) }.flowOn(dispatchers.io)

        override suspend fun deleteById(id: Long): Int = withContext(dispatchers.io) {
            val rows = safeWrite("speedtest.delete", 0) { db ->
                db.delete(DbSchema.TABLE_SPEEDTEST, "${DbSchema.COL_ID} = ?", arrayOf(id.toString()))
            }
            if (rows > 0) bump(speedtestTick)
            rows
        }

        override suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(dispatchers.io) {
            val rows = safeWrite("speedtest.prune", 0) { db ->
                db.delete(
                    DbSchema.TABLE_SPEEDTEST,
                    "${DbSchema.COL_TIMESTAMP_MS} < ?",
                    arrayOf(cutoffMs.toString())
                )
            }
            if (rows > 0) bump(speedtestTick)
            rows
        }

        override suspend fun clearAll() = withContext(dispatchers.io) {
            safeWrite("speedtest.clear", 0) { db -> db.delete(DbSchema.TABLE_SPEEDTEST, null, null) }
            bump(speedtestTick)
        }

        private fun queryRecent(limit: Int): List<SpeedtestRecord> = safeRead("speedtest.query", emptyList()) { db ->
            val out = ArrayList<SpeedtestRecord>()
            db.query(
                DbSchema.TABLE_SPEEDTEST, null, null, null, null, null,
                "${DbSchema.COL_TIMESTAMP_MS} DESC, ${DbSchema.COL_ID} DESC", clampLimit(limit).toString()
            ).use { c -> while (c.moveToNext()) out.add(c.toSpeedtestRecord()) }
            out
        }
    }

    private inner class LanHostDaoImpl : LanHostDao {
        override suspend fun upsert(record: LanHostRecord) = upsertAll(listOf(record))

        override suspend fun upsertAll(records: List<LanHostRecord>) = withContext(dispatchers.io) {
            if (records.isEmpty()) return@withContext
            val wrote = safeWrite("lanHost.upsertAll", false) { db ->
                db.beginTransactionNonExclusive()
                try {
                    for (r in records) {
                        val ip = r.ip.trim().take(64)
                        if (ip.isEmpty()) continue
                        val cv = ContentValues().apply {
                            put(DbSchema.COL_IP, ip)
                            put(DbSchema.COL_MAC, r.mac?.trim()?.take(32))
                            put(DbSchema.COL_HOSTNAME, r.hostname.trim().take(253))
                            put(DbSchema.COL_VENDOR, r.vendor.trim().take(96))
                            put(DbSchema.COL_SERVICE_TAGS, DbCodecs.encodeTags(r.serviceTags))
                            put(DbSchema.COL_OPEN_PORTS, DbCodecs.encodePorts(r.openPorts))
                            put(DbSchema.COL_LAST_SEEN_MS, r.lastSeenMs)
                        }
                        db.insertWithOnConflict(DbSchema.TABLE_LAN_HOSTS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    db.setTransactionSuccessful()
                    true
                } finally {
                    db.endTransaction()
                }
            }
            if (wrote) bump(lanHostTick)
        }

        override suspend fun getAll(limit: Int): List<LanHostRecord> = withContext(dispatchers.io) {
            queryAll(limit)
        }

        override fun observeAll(limit: Int): Flow<List<LanHostRecord>> =
            lanHostTick.map { queryAll(limit) }.flowOn(dispatchers.io)

        override suspend fun getByIp(ip: String): LanHostRecord? = withContext(dispatchers.io) {
            safeRead("lanHost.getByIp", null) { db ->
                db.query(
                    DbSchema.TABLE_LAN_HOSTS, null, "${DbSchema.COL_IP} = ?",
                    arrayOf(ip.trim()), null, null, null, "1"
                ).use { c -> if (c.moveToFirst()) c.toLanHostRecord() else null }
            }
        }

        override suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(dispatchers.io) {
            val rows = safeWrite("lanHost.prune", 0) { db ->
                db.delete(DbSchema.TABLE_LAN_HOSTS, "${DbSchema.COL_LAST_SEEN_MS} < ?", arrayOf(cutoffMs.toString()))
            }
            if (rows > 0) bump(lanHostTick)
            rows
        }

        override suspend fun clearAll() = withContext(dispatchers.io) {
            safeWrite("lanHost.clear", 0) { db -> db.delete(DbSchema.TABLE_LAN_HOSTS, null, null) }
            bump(lanHostTick)
        }

        private fun queryAll(limit: Int): List<LanHostRecord> = safeRead("lanHost.query", emptyList()) { db ->
            val out = ArrayList<LanHostRecord>()
            db.query(
                DbSchema.TABLE_LAN_HOSTS, null, null, null, null, null,
                "${DbSchema.COL_LAST_SEEN_MS} DESC, ${DbSchema.COL_IP} ASC", clampLimit(limit).toString()
            ).use { c -> while (c.moveToNext()) out.add(c.toLanHostRecord()) }
            out
        }
    }

    private inner class SurveyIndexDaoImpl : SurveyIndexDao {
        override suspend fun insert(record: SurveyIndexRecord): Long = withContext(dispatchers.io) {
            val id = safeWrite("survey.insert", -1L) { db ->
                val cv = ContentValues().apply {
                    put(DbSchema.COL_SITE_NAME, record.siteName.trim().take(128))
                    put(DbSchema.COL_START_TS, record.startTs)
                    put(DbSchema.COL_DISTANCE_M, DbCodecs.finiteOrZero(record.distanceM).coerceAtLeast(0.0))
                    put(DbSchema.COL_AP_COUNT, record.apCount.coerceAtLeast(0))
                    put(DbSchema.COL_DEADZONE_COUNT, record.deadzoneCount.coerceAtLeast(0))
                    put(DbSchema.COL_EXPORT_DIR, record.exportDir.trim().take(512))
                }
                db.insert(DbSchema.TABLE_SURVEY_INDEX, null, cv)
            }
            if (id >= 0L) bump(surveyIndexTick)
            id
        }

        override suspend fun updateExportDir(id: Long, exportDir: String): Int = withContext(dispatchers.io) {
            val rows = safeWrite("survey.updateExportDir", 0) { db ->
                val cv = ContentValues().apply { put(DbSchema.COL_EXPORT_DIR, exportDir.trim().take(512)) }
                db.update(DbSchema.TABLE_SURVEY_INDEX, cv, "${DbSchema.COL_ID} = ?", arrayOf(id.toString()))
            }
            if (rows > 0) bump(surveyIndexTick)
            rows
        }

        override suspend fun getRecent(limit: Int): List<SurveyIndexRecord> = withContext(dispatchers.io) {
            queryRecent(limit)
        }

        override fun observeRecent(limit: Int): Flow<List<SurveyIndexRecord>> =
            surveyIndexTick.map { queryRecent(limit) }.flowOn(dispatchers.io)

        override suspend fun deleteById(id: Long): Int = withContext(dispatchers.io) {
            val rows = safeWrite("survey.delete", 0) { db ->
                db.delete(DbSchema.TABLE_SURVEY_INDEX, "${DbSchema.COL_ID} = ?", arrayOf(id.toString()))
            }
            if (rows > 0) bump(surveyIndexTick)
            rows
        }

        override suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(dispatchers.io) {
            val rows = safeWrite("survey.prune", 0) { db ->
                db.delete(DbSchema.TABLE_SURVEY_INDEX, "${DbSchema.COL_START_TS} < ?", arrayOf(cutoffMs.toString()))
            }
            if (rows > 0) bump(surveyIndexTick)
            rows
        }

        override suspend fun clearAll() = withContext(dispatchers.io) {
            safeWrite("survey.clear", 0) { db -> db.delete(DbSchema.TABLE_SURVEY_INDEX, null, null) }
            bump(surveyIndexTick)
        }

        private fun queryRecent(limit: Int): List<SurveyIndexRecord> = safeRead("survey.query", emptyList()) { db ->
            val out = ArrayList<SurveyIndexRecord>()
            db.query(
                DbSchema.TABLE_SURVEY_INDEX, null, null, null, null, null,
                "${DbSchema.COL_START_TS} DESC, ${DbSchema.COL_ID} DESC", clampLimit(limit).toString()
            ).use { c -> while (c.moveToNext()) out.add(c.toSurveyIndexRecord()) }
            out
        }
    }

    private fun Cursor.toSpeedtestRecord() = SpeedtestRecord(
        id = getLong(getColumnIndexOrThrow(DbSchema.COL_ID)),
        mode = DbCodecs.parseSpeedtestMode(getString(getColumnIndexOrThrow(DbSchema.COL_MODE))),
        downloadMbps = getDouble(getColumnIndexOrThrow(DbSchema.COL_DOWN_MBPS)),
        uploadMbps = getDouble(getColumnIndexOrThrow(DbSchema.COL_UP_MBPS)),
        pingMs = getDouble(getColumnIndexOrThrow(DbSchema.COL_PING_MS)),
        jitterMs = getDouble(getColumnIndexOrThrow(DbSchema.COL_JITTER_MS)),
        ssid = getString(getColumnIndexOrThrow(DbSchema.COL_SSID)).orEmpty(),
        bssid = getString(getColumnIndexOrThrow(DbSchema.COL_BSSID)).orEmpty(),
        targetHost = getString(getColumnIndexOrThrow(DbSchema.COL_TARGET_HOST)).orEmpty(),
        timestampMs = getLong(getColumnIndexOrThrow(DbSchema.COL_TIMESTAMP_MS))
    )

    private fun Cursor.toLanHostRecord(): LanHostRecord {
        val macIdx = getColumnIndexOrThrow(DbSchema.COL_MAC)
        return LanHostRecord(
            ip = getString(getColumnIndexOrThrow(DbSchema.COL_IP)).orEmpty(),
            mac = if (isNull(macIdx)) null else getString(macIdx),
            hostname = getString(getColumnIndexOrThrow(DbSchema.COL_HOSTNAME)).orEmpty(),
            vendor = getString(getColumnIndexOrThrow(DbSchema.COL_VENDOR)).orEmpty(),
            serviceTags = DbCodecs.decodeTags(getString(getColumnIndexOrThrow(DbSchema.COL_SERVICE_TAGS))),
            openPorts = DbCodecs.decodePorts(getString(getColumnIndexOrThrow(DbSchema.COL_OPEN_PORTS))),
            lastSeenMs = getLong(getColumnIndexOrThrow(DbSchema.COL_LAST_SEEN_MS))
        )
    }

    private fun Cursor.toSurveyIndexRecord() = SurveyIndexRecord(
        id = getLong(getColumnIndexOrThrow(DbSchema.COL_ID)),
        siteName = getString(getColumnIndexOrThrow(DbSchema.COL_SITE_NAME)).orEmpty(),
        startTs = getLong(getColumnIndexOrThrow(DbSchema.COL_START_TS)),
        distanceM = getDouble(getColumnIndexOrThrow(DbSchema.COL_DISTANCE_M)),
        apCount = getInt(getColumnIndexOrThrow(DbSchema.COL_AP_COUNT)),
        deadzoneCount = getInt(getColumnIndexOrThrow(DbSchema.COL_DEADZONE_COUNT)),
        exportDir = getString(getColumnIndexOrThrow(DbSchema.COL_EXPORT_DIR)).orEmpty()
    )

    companion object {
        const val DB_NAME = "wiprober_pro.db"
        const val DB_VERSION = 2
        private const val MAX_QUERY_LIMIT = 2_000
        private const val LOG_TAG = "AppDatabase"

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: AppDatabase(context.applicationContext).also { instance = it }
            }
        }

        /** Creates an isolated in-memory database instance for instrumentation/Robolectric tests. */
        fun createInMemory(
            context: Context,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): AppDatabase = AppDatabase(context.applicationContext, dbName = null, dispatchers = dispatchers)
    }
}
