package com.example.wiprober.data.db

/**
 * Canonical additive v2 -> v3 DDL registry executed STRICTLY inside [AppDatabase.onCreate]
 * and [AppDatabase.onUpgrade]. Zero runtime ad-hoc `CREATE TABLE IF NOT EXISTS` allowed elsewhere.
 */
object SitesMonitorSchema {
    const val TABLE_SITES = "monitored_sites"
    const val TABLE_HISTORY = "site_check_history"

    val CREATE_STATEMENTS: List<String> = listOf(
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
        """.trimIndent(),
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
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_site_history_site_ts ON $TABLE_HISTORY(site_id, checked_at_ms DESC)"
    )
}

object AutomationSchema {
    const val TABLE_TASKS = "automation_tasks"
    const val TABLE_LOGS = "automation_run_logs"

    val CREATE_STATEMENTS: List<String> = listOf(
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
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS $TABLE_LOGS (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            task_id TEXT NOT NULL,
            kind TEXT NOT NULL,
            success INTEGER NOT NULL,
            summary TEXT NOT NULL,
            ran_at_ms INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_automation_logs_task_ts ON $TABLE_LOGS(task_id, ran_at_ms DESC)"
    )
}

object AiChatSchema {
    const val TABLE_CHAT = "ai_chat_messages"

    val CREATE_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $TABLE_CHAT (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            role TEXT NOT NULL,
            body TEXT NOT NULL,
            backend TEXT,
            fell_back INTEGER NOT NULL DEFAULT 0,
            anon_mode TEXT,
            timestamp_ms INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_ai_chat_ts ON $TABLE_CHAT(timestamp_ms DESC)"
    )
}

object UnifiedV3Schema {
    val MIGRATION_2_TO_3: List<String> =
        NetworkGuardSchema.CREATE_STATEMENTS +
            SitesMonitorSchema.CREATE_STATEMENTS +
            AutomationSchema.CREATE_STATEMENTS +
            AiChatSchema.CREATE_STATEMENTS
}
