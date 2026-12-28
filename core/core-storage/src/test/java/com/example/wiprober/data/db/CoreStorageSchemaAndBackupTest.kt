package com.example.wiprober.data.db

import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.SettingsJsonCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreStorageSchemaAndBackupTest {

    @Test
    fun appDatabaseVersionIsThreeAndUnifiedSchemaIncludesAllV3TablesAdditively() {
        assertEquals(3, AppDatabase.DB_VERSION)
        assertEquals(3, NetworkGuardSchema.TARGET_DB_VERSION)

        val migrationSql = UnifiedV3Schema.MIGRATION_2_TO_3
        val allDdl = migrationSql.joinToString("\n")
        val requiredV3Tables = listOf(
            NetworkGuardSchema.TABLE_KNOWN_DEVICES,
            NetworkGuardSchema.TABLE_GUARD_EVENTS,
            NetworkGuardSchema.TABLE_BLE_SIGHTINGS,
            SitesMonitorSchema.TABLE_SITES,
            SitesMonitorSchema.TABLE_HISTORY,
            AutomationSchema.TABLE_TASKS,
            AutomationSchema.TABLE_LOGS,
            AiChatSchema.TABLE_CHAT
        )
        for (table in requiredV3Tables) {
            assertTrue(
                "Missing CREATE TABLE IF NOT EXISTS for $table in MIGRATION_2_TO_3",
                allDdl.contains("CREATE TABLE IF NOT EXISTS $table")
            )
        }

        // Strict zero-data-loss contract: no destructive DDL anywhere in v1, v2, or v3 migrations.
        val allSchemas = DbSchema.CREATE_STATEMENTS + SiteProjectSchema.MIGRATION_1_TO_2 + migrationSql
        val forbiddenTokens = listOf("DROP TABLE", "DROP INDEX", "TRUNCATE", "DELETE FROM", "ALTER TABLE RENAME")
        for (statement in allSchemas) {
            val upper = statement.uppercase()
            for (token in forbiddenTokens) {
                assertFalse("Forbidden destructive SQL '$token' in: $statement", upper.contains(token))
            }
        }
    }

    @Test
    fun v1V2V3SchemasCoverAllThirteenUnifiedTablesWithNoDuplicates() {
        val allStatements = DbSchema.CREATE_STATEMENTS +
            SiteProjectSchema.CREATE_STATEMENTS +
            UnifiedV3Schema.MIGRATION_2_TO_3
        val createdTables = allStatements.mapNotNull { sql ->
            Regex("CREATE TABLE IF NOT EXISTS\\s+([a-z_]+)").find(sql)?.groupValues?.get(1)
        }
        assertEquals("Expected 13 distinct tables across v1..v3", 13, createdTables.toSet().size)
        assertEquals("Duplicate CREATE TABLE detected across schemas", createdTables.size, createdTables.toSet().size)
    }

    @Test
    fun settingsJsonBackupAndPersistenceNeverContainKeystoreSecrets() {
        val codec = SettingsJsonCodec()
        val settings = MapperSettings(
            unifiControllerUrl = "https://192.168.1.10:8443",
            unifiSiteName = "warehouse-a",
            ollamaBaseUrl = "http://127.0.0.1:11434",
            snmpCommunity = "public"
        )
        val persisted = codec.encodePersisted(settings)
        val backup = codec.encodeBackup(settings, exportedAtMs = 1_700_000_000_000L)

        val forbiddenSecretKeys = listOf(
            "apiKey",
            "password",
            "privateKeyPem",
            "passphrase",
            "vaultPassword",
            "unifiPassword",
            "sshSecret",
            "keystoreAlias",
            "encryptedPayload"
        )
        for (key in forbiddenSecretKeys) {
            assertFalse("Persisted settings JSON must not contain '$key'", persisted.contains("\"$key\""))
            assertFalse("Backup JSON must not contain '$key'", backup.contains("\"$key\""))
        }

        val restored = codec.decode(backup)
        assertNotNull(restored)
        assertEquals(settings.unifiControllerUrl, restored?.unifiControllerUrl)
        assertEquals(settings.unifiSiteName, restored?.unifiSiteName)
        assertEquals(settings.ollamaBaseUrl, restored?.ollamaBaseUrl)
    }

    @Test
    fun networkGuardAndDbCodecsNormalizeAndFilterSafely() {
        assertEquals("AA:BB:CC:DD:EE:FF", NetworkGuardCodecs.normalizeMacOrKey("  aa:bb:cc:dd:ee:ff "))
        assertEquals("default", NetworkGuardCodecs.normalizeSsid("   "))
        assertEquals(KnownDeviceTrust.UNKNOWN, NetworkGuardCodecs.parseTrust("INVALID"))
        assertEquals(listOf(22, 80, 443), DbCodecs.decodePorts("443,0,70000,80,22,80,bad"))
        assertEquals(listOf("http", "ssh"), DbCodecs.decodeTags("http|ssh|http|  "))
    }
}
