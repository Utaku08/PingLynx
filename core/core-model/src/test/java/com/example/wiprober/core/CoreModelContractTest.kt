package com.example.wiprober.core

import com.example.wiprober.JsonModel
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.mapper.engine.CellObservation
import com.example.wiprober.mapper.engine.DeadzoneCluster
import com.example.wiprober.mapper.engine.EstimatedApLocation
import com.example.wiprober.mapper.engine.GeoAnchor
import com.example.wiprober.mapper.engine.GeoPoint
import com.example.wiprober.mapper.engine.LocalPoint
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.ProjectedDeadzone
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.SessionSampleRecord
import com.example.wiprober.mapper.engine.SessionSummary
import com.example.wiprober.mapper.engine.WifiObservation
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreModelContractTest {

    @After
    fun tearDown() {
        FeatureFlags.clearAllOverrides()
    }

    @Test
    fun runSafeWrapsSuccessAndExceptionsWithoutSwallowingCancellation() {
        val ok = runSafe(ErrorCode.IO_FAILURE) { 21 * 2 }
        assertTrue(ok.isSuccess)
        assertEquals(42, ok.getOrNull())
        assertNull(ok.failureOrNull())

        val boom = IllegalStateException("corrupted frame")
        val failed = runSafe(ErrorCode.IO_FAILURE, recoverable = false) { throw boom }
        assertTrue(failed.isFailure)
        val failure = failed.failureOrNull()
        assertNotNull(failure)
        assertEquals(ErrorCode.IO_FAILURE, failure?.code)
        assertEquals("corrupted frame", failure?.message)
        assertFalse(failure?.recoverable ?: true)
        assertEquals(boom, failure?.cause)

        var cancellationRethrown = false
        try {
            runBlocking {
                runSafe(ErrorCode.INTERNAL) {
                    throw CancellationException("aborted")
                }
            }
        } catch (_: CancellationException) {
            cancellationRethrown = true
        }
        assertTrue("runSafe must rethrow CancellationException", cancellationRethrown)
    }

    @Test
    fun featureFlagsKeepStealthScanDisabledByDefault() {
        assertFalse(FeatureFlags.STEALTH_SCAN_ENABLED)
        assertFalse(FeatureFlags.isEnabled(FeatureFlags.Flag.STEALTH_SCAN))
    }

    @Test
    fun engineStateDegradedCarriesCodeReasonAndRecoverableFlag() {
        val state = EngineState.Degraded(
            code = DegradeCode.OS_TOGGLE_OFF,
            reason = "Wi-Fi disabled",
            recoverable = true
        )
        assertEquals(DegradeCode.OS_TOGGLE_OFF, state.code)
        assertEquals("Wi-Fi disabled", state.reason)
        assertTrue(state.recoverable)
        assertEquals("DEGRADED", state.wireName)
        assertEquals("IDLE", EngineState.Idle.wireName)
        assertEquals("STARTING", EngineState.Starting.wireName)
        assertEquals("RUNNING", EngineState.Running.wireName)
        assertEquals("STOPPED", EngineState.Stopped.wireName)
    }

    @Test
    fun allCoreModelGsonDtosCarryRuntimeJsonModelAnnotation() {
        val coreDtos: List<Class<*>> = listOf(
            MapperSettings::class.java,
            SessionSampleRecord::class.java,
            SessionSummary::class.java,
            RfSample::class.java,
            WifiObservation::class.java,
            CellObservation::class.java,
            GeoAnchor::class.java,
            EstimatedApLocation::class.java,
            RadioPermissionStatus::class.java,
            LocalPoint::class.java,
            GeoPoint::class.java,
            DeadzoneCluster::class.java,
            ProjectedDeadzone::class.java
        )
        for (dto in coreDtos) {
            assertTrue(
                "Missing @JsonModel on ${dto.name}",
                dto.isAnnotationPresent(JsonModel::class.java)
            )
        }
    }

    @Test
    fun allRemainingAppModuleGsonDtosCarryJsonModelAnnotation() {
        // The remaining 7 audited DTOs live across engine modules (outside :core:core-model's dependency graph).
        val appDtoSources = listOf(
            "UnifiCredentials" to "engines/engine-network/src/main/java/com/example/wiprober/engine/integrations/UnifiModelsAndStore.kt",
            "SitePhotoPin" to "engines/engine-export/src/main/java/com/example/wiprober/engine/mapper/PhotoPinManager.kt",
            "SshProfileMeta" to "engines/engine-network/src/main/java/com/example/wiprober/engine/tools/SshTelnetModels.kt",
            "SshProfileSecret" to "engines/engine-network/src/main/java/com/example/wiprober/engine/tools/SshTelnetModels.kt",
            "VaultWifiEntry" to "engines/engine-security/src/main/java/com/example/wiprober/engine/tools/VaultAndRouterGuideEngine.kt",
            "ProjectCatalog" to "engines/engine-export/src/main/java/com/example/wiprober/EsxProjectModels.kt",
            "ImageInfo" to "engines/engine-export/src/main/java/com/example/wiprober/EsxProjectModels.kt"
        )
        val repoRoot = findRepoRoot()
        assertNotNull("Could not locate repository root to verify :app DTOs", repoRoot)
        for ((dtoName, relPath) in appDtoSources) {
            val file = File(repoRoot, relPath)
            assertTrue("Expected source file missing: $relPath", file.isFile)
            val pattern = Regex("@JsonModel\\s+(?:private\\s+)?data\\s+class\\s+$dtoName\\b")
            assertTrue(
                "Missing @JsonModel directly above $dtoName in $relPath",
                pattern.containsMatchIn(file.readText())
            )
        }
    }

    private fun findRepoRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val current = dir ?: return null
            if (File(current, "settings.gradle.kts").isFile) return current
            dir = current.parentFile
        }
        return null
    }
}
