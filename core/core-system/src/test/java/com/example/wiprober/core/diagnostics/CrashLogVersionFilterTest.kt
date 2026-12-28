package com.example.wiprober.core.diagnostics

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLogVersionFilterTest {

    @Test
    fun buildDiagnosticsBundleExcludesOldVersionCrashesAndPurgesCleanly() {
        val dir = Files.createTempDirectory("pinglynx-crash-filter").toFile()
        try {
            val oldNoVer = File(dir, "crash_100.txt").apply {
                writeText("timestamp_utc: 2026-12-26T00:00:00Z\njava.lang.RuntimeException: legacy\n")
            }
            val oldVer = File(dir, "crash_200.txt").apply {
                writeText("timestamp_utc: 2026-12-26T01:00:00Z\nversion_code: 300\njava.lang.RuntimeException: old300\n")
            }
            val curVer = File(dir, "crash_300.txt").apply {
                writeText("timestamp_utc: 2026-12-27T01:00:00Z\nversion_code: 301\njava.lang.RuntimeException: cur301\n")
            }

            assertFalse(CrashAndLogManager.isCurrentBuildCrash(oldNoVer, 301L))
            assertFalse(CrashAndLogManager.isCurrentBuildCrash(oldVer, 301L))
            assertTrue(CrashAndLogManager.isCurrentBuildCrash(curVer, 301L))

            val bundle = CrashAndLogManager.buildDiagnosticsBundle(dir, currentVersionCode = 301L)
            assertTrue(bundle.contains("cur301"))
            assertFalse(bundle.contains("old300"))
            assertFalse(bundle.contains("legacy"))

            val purged = CrashAndLogManager.purgeOldCrashFiles(dir, currentVersionCode = 301L)
            assertEquals(2, purged)
            assertTrue(curVer.exists())
            assertFalse(oldNoVer.exists())
            assertFalse(oldVer.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
