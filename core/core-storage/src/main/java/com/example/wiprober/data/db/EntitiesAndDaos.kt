package com.example.wiprober.data.db

import kotlinx.coroutines.flow.Flow

/** Origin mode for persisted throughput measurements. */
enum class SpeedtestMode {
    WAN,
    IPERF3_LAN
}

/** Persisted WAN or iperf3 LAN throughput test result. */
data class SpeedtestRecord(
    val id: Long = 0L,
    val mode: SpeedtestMode = SpeedtestMode.WAN,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val pingMs: Double,
    val jitterMs: Double,
    val ssid: String = "",
    val bssid: String = "",
    val targetHost: String = "",
    val timestampMs: Long = System.currentTimeMillis()
)

/** Persisted LAN discovery entry keyed by IPv4 address. */
data class LanHostRecord(
    val ip: String,
    val mac: String? = null,
    val hostname: String = "",
    val vendor: String = "",
    val serviceTags: List<String> = emptyList(),
    val openPorts: List<Int> = emptyList(),
    val lastSeenMs: Long = System.currentTimeMillis()
)

/** Lightweight index row pointing at an exported survey session directory. */
data class SurveyIndexRecord(
    val id: Long = 0L,
    val siteName: String,
    val startTs: Long,
    val distanceM: Double,
    val apCount: Int,
    val deadzoneCount: Int,
    val exportDir: String
)

/** Pure JVM-testable codecs for serializing list/enum columns inside SQLite. */
object DbCodecs {
    private const val TAG_DELIMITER = "|"
    private const val PORT_DELIMITER = ","
    private const val MAX_TAGS = 64
    private const val MAX_PORTS = 128

    fun encodeTags(tags: List<String>): String = tags
        .asSequence()
        .map { sanitizeTag(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(MAX_TAGS)
        .joinToString(TAG_DELIMITER)

    fun decodeTags(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(TAG_DELIMITER)
            .asSequence()
            .map { sanitizeTag(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_TAGS)
            .toList()
    }

    fun encodePorts(ports: List<Int>): String = ports
        .asSequence()
        .filter { it in 1..65535 }
        .distinct()
        .sorted()
        .take(MAX_PORTS)
        .joinToString(PORT_DELIMITER)

    fun decodePorts(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(PORT_DELIMITER)
            .asSequence()
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..65535 }
            .distinct()
            .sorted()
            .take(MAX_PORTS)
            .toList()
    }

    fun parseSpeedtestMode(raw: String?): SpeedtestMode = when (raw) {
        SpeedtestMode.IPERF3_LAN.name -> SpeedtestMode.IPERF3_LAN
        else -> SpeedtestMode.WAN
    }

    fun finiteOrZero(value: Double): Double = if (value.isFinite()) value else 0.0

    private fun sanitizeTag(raw: String): String = raw
        .replace(TAG_DELIMITER, " ")
        .replace('\r', ' ')
        .replace('\n', ' ')
        .trim()
        .take(48)
}

/** Reactive DAO contract for WAN and iperf3 LAN speedtest history. */
interface SpeedtestDao {
    suspend fun insert(record: SpeedtestRecord): Long
    suspend fun getRecent(limit: Int = 50): List<SpeedtestRecord>
    fun observeRecent(limit: Int = 50): Flow<List<SpeedtestRecord>>
    suspend fun deleteById(id: Long): Int
    suspend fun pruneOlderThan(cutoffMs: Long): Int
    suspend fun clearAll()
}

/** Reactive DAO contract for discovered LAN hosts. */
interface LanHostDao {
    suspend fun upsert(record: LanHostRecord)
    suspend fun upsertAll(records: List<LanHostRecord>)
    suspend fun getAll(limit: Int = 512): List<LanHostRecord>
    fun observeAll(limit: Int = 512): Flow<List<LanHostRecord>>
    suspend fun getByIp(ip: String): LanHostRecord?
    suspend fun pruneOlderThan(cutoffMs: Long): Int
    suspend fun clearAll()
}

/** Reactive DAO contract for survey session index entries. */
interface SurveyIndexDao {
    suspend fun insert(record: SurveyIndexRecord): Long
    suspend fun updateExportDir(id: Long, exportDir: String): Int
    suspend fun getRecent(limit: Int = 100): List<SurveyIndexRecord>
    fun observeRecent(limit: Int = 100): Flow<List<SurveyIndexRecord>>
    suspend fun deleteById(id: Long): Int
    suspend fun pruneOlderThan(cutoffMs: Long): Int
    suspend fun clearAll()
}

/** SQLite v1 schema constants and DDL statements for [AppDatabase]. */
internal object DbSchema {
    const val TABLE_SPEEDTEST = "speedtest_records"
    const val COL_ID = "id"
    const val COL_MODE = "mode"
    const val COL_DOWN_MBPS = "download_mbps"
    const val COL_UP_MBPS = "upload_mbps"
    const val COL_PING_MS = "ping_ms"
    const val COL_JITTER_MS = "jitter_ms"
    const val COL_SSID = "ssid"
    const val COL_BSSID = "bssid"
    const val COL_TARGET_HOST = "target_host"
    const val COL_TIMESTAMP_MS = "timestamp_ms"

    const val TABLE_LAN_HOSTS = "lan_host_records"
    const val COL_IP = "ip"
    const val COL_MAC = "mac"
    const val COL_HOSTNAME = "hostname"
    const val COL_VENDOR = "vendor"
    const val COL_SERVICE_TAGS = "service_tags"
    const val COL_OPEN_PORTS = "open_ports"
    const val COL_LAST_SEEN_MS = "last_seen_ms"

    const val TABLE_SURVEY_INDEX = "survey_index_records"
    const val COL_SITE_NAME = "site_name"
    const val COL_START_TS = "start_ts"
    const val COL_DISTANCE_M = "distance_m"
    const val COL_AP_COUNT = "ap_count"
    const val COL_DEADZONE_COUNT = "deadzone_count"
    const val COL_EXPORT_DIR = "export_dir"

    val CREATE_STATEMENTS = listOf(
        """
        CREATE TABLE IF NOT EXISTS $TABLE_SPEEDTEST (
            $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_MODE TEXT NOT NULL,
            $COL_DOWN_MBPS REAL NOT NULL,
            $COL_UP_MBPS REAL NOT NULL,
            $COL_PING_MS REAL NOT NULL,
            $COL_JITTER_MS REAL NOT NULL,
            $COL_SSID TEXT NOT NULL DEFAULT '',
            $COL_BSSID TEXT NOT NULL DEFAULT '',
            $COL_TARGET_HOST TEXT NOT NULL DEFAULT '',
            $COL_TIMESTAMP_MS INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_speedtest_ts ON $TABLE_SPEEDTEST($COL_TIMESTAMP_MS DESC)",
        """
        CREATE TABLE IF NOT EXISTS $TABLE_LAN_HOSTS (
            $COL_IP TEXT PRIMARY KEY,
            $COL_MAC TEXT,
            $COL_HOSTNAME TEXT NOT NULL DEFAULT '',
            $COL_VENDOR TEXT NOT NULL DEFAULT '',
            $COL_SERVICE_TAGS TEXT NOT NULL DEFAULT '',
            $COL_OPEN_PORTS TEXT NOT NULL DEFAULT '',
            $COL_LAST_SEEN_MS INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_lan_hosts_seen ON $TABLE_LAN_HOSTS($COL_LAST_SEEN_MS DESC)",
        """
        CREATE TABLE IF NOT EXISTS $TABLE_SURVEY_INDEX (
            $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_SITE_NAME TEXT NOT NULL,
            $COL_START_TS INTEGER NOT NULL,
            $COL_DISTANCE_M REAL NOT NULL,
            $COL_AP_COUNT INTEGER NOT NULL,
            $COL_DEADZONE_COUNT INTEGER NOT NULL,
            $COL_EXPORT_DIR TEXT NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_survey_start_ts ON $TABLE_SURVEY_INDEX($COL_START_TS DESC)"
    )
}
