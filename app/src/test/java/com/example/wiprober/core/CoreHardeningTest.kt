package com.example.wiprober.core

import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreHardeningTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        FeatureFlags.clearAllOverrides()
        CrashAndLogManager.shutdown()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun newTempDir(): File =
        Files.createTempDirectory("wiprober-core-test-").toFile().also { tempDirs += it }

    @Test
    fun stealthScanIsDisabledByDefault() {
        assertFalse(FeatureFlags.STEALTH_SCAN_ENABLED)
        assertFalse(FeatureFlags.isEnabled(FeatureFlags.Flag.STEALTH_SCAN))
    }

    @Test
    fun featureFlagOverridesApplyAndClearCleanly() {
        assertFalse(FeatureFlags.isEnabled(FeatureFlags.Flag.ACTIVE_ROAMING_SWITCH))
        FeatureFlags.setOverride(FeatureFlags.Flag.ACTIVE_ROAMING_SWITCH, true)
        assertTrue(FeatureFlags.isEnabled(FeatureFlags.Flag.ACTIVE_ROAMING_SWITCH))
        FeatureFlags.clearOverride(FeatureFlags.Flag.ACTIVE_ROAMING_SWITCH)
        assertFalse(FeatureFlags.isEnabled(FeatureFlags.Flag.ACTIVE_ROAMING_SWITCH))
    }

    @Test
    fun appResultTransformsSuccessAndPreservesFailure() {
        var successSeen = 0
        var failureSeen: AppResult.Failure? = null

        val mapped = AppResult.Success(21)
            .map { it * 2 }
            .flatMap { AppResult.Success("v=$it") }
            .onSuccess { successSeen++ }
            .onFailure { failureSeen = it }

        assertTrue(mapped.isSuccess)
        assertEquals("v=42", mapped.getOrNull())
        assertNull(mapped.failureOrNull())
        assertEquals(1, successSeen)
        assertNull(failureSeen)

        val failed: AppResult<Int> = AppResult.Failure(ErrorCode.PERMISSION_DENIED, "no gps")
        val afterMap = failed
            .map { it + 1 }
            .onSuccess { successSeen++ }
            .onFailure { failureSeen = it }

        assertTrue(afterMap.isFailure)
        assertNull(afterMap.getOrNull())
        assertEquals(ErrorCode.PERMISSION_DENIED, afterMap.failureOrNull()?.code)
        assertEquals(1, successSeen)
        assertEquals("no gps", failureSeen?.message)
    }

    @Test
    fun appResultCatchingWrapsErrorsAndRethrowsCancellation() {
        val caught = AppResult.catching(ErrorCode.IO_FAILURE) {
            throw IllegalStateException("disk full")
        }
        assertTrue(caught.isFailure)
        assertEquals(ErrorCode.IO_FAILURE, caught.failureOrNull()?.code)
        assertEquals("disk full", caught.failureOrNull()?.message)

        var cancelledRethrown = false
        try {
            runBlocking {
                AppResult.catching {
                    throw CancellationException("cancelled")
                }
            }
        } catch (_: CancellationException) {
            cancelledRethrown = true
        }
        assertTrue(cancelledRethrown)
    }

    @Test
    fun fixedDispatcherProviderExposesSingleDispatcher() {
        val provider = FixedDispatcherProvider(Dispatchers.Unconfined)
        assertSame(Dispatchers.Unconfined, provider.main)
        assertSame(Dispatchers.Unconfined, provider.io)
        assertSame(Dispatchers.Unconfined, provider.default)
    }

    @Test
    fun crashAndLogManagerRotatesLogAtTwoMegabytes() {
        val dir = newTempDir()
        CrashAndLogManager.installForDirectory(
            logsDirProvider = { dir },
            dispatchers = FixedDispatcherProvider(Dispatchers.Unconfined)
        )
        val payload = "X".repeat(2048)
        repeat(1100) { idx ->
            CrashAndLogManager.i("CoreTest", "$idx-$payload")
        }

        val current = File(dir, CrashAndLogManager.LOG_FILE_NAME)
        val backup = File(dir, CrashAndLogManager.BACKUP_LOG_FILE_NAME)
        assertTrue("Expected current log file", current.exists())
        assertTrue("Expected rotated backup log file", backup.exists())
        assertTrue("Current log must stay within MAX_LOG_BYTES", current.length() <= CrashAndLogManager.MAX_LOG_BYTES)
        assertTrue("Backup log must be non-empty", backup.length() > 0L)
    }

    @Test
    fun crashAndLogManagerWritesCrashReportAndPrunesOldFiles() {
        val dir = newTempDir()
        CrashAndLogManager.installForDirectory(
            logsDirProvider = { dir },
            dispatchers = FixedDispatcherProvider(Dispatchers.Unconfined)
        )
        repeat(CrashAndLogManager.MAX_CRASH_FILES) { i ->
            val name = "${CrashAndLogManager.CRASH_PREFIX}100000000000$i${CrashAndLogManager.CRASH_SUFFIX}"
            File(dir, name).writeText("old-$i")
        }

        val written = CrashAndLogManager.writeCrashReport(
            Thread.currentThread(),
            IllegalStateException("step2-regression-boom")
        )
        assertNotNull(written)
        val body = written!!.readText()
        assertTrue(body.contains("IllegalStateException"))
        assertTrue(body.contains("step2-regression-boom"))

        val crashFiles = dir.listFiles { f ->
            f.isFile && f.name.startsWith(CrashAndLogManager.CRASH_PREFIX) && f.name.endsWith(CrashAndLogManager.CRASH_SUFFIX)
        }.orEmpty()
        assertEquals(CrashAndLogManager.MAX_CRASH_FILES, crashFiles.size)
        assertFalse(File(dir, "${CrashAndLogManager.CRASH_PREFIX}1000000000000${CrashAndLogManager.CRASH_SUFFIX}").exists())
    }
}
