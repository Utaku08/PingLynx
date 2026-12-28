package io.pinglynx.feature.ai

import com.example.wiprober.MillisClock
import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.ai.AnonymizationMode
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiAssistantViewModelTest {

    private val dispatchers = FixedDispatcherProvider(Dispatchers.Unconfined)
    private val clock = MillisClock { 1_700_000_000_000L }

    @Test
    fun smartDiagnose_emitsReportAndExportsRedactedMarkdown() = runBlocking {
        val report = sampleReport(
            headline = "Débit bridé avec clé sk-1234567890abcdef",
            narrative = "Auth Bearer secret.token.xyz et AIzaSyDummyKey12345 plus ghp_abcdef123456789"
        )
        val shared = mutableListOf<String>()
        val vm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = object : AiSmartDiagnosePort {
                    override fun runDiagnose(config: AiPrivacyConfig): Flow<AiDiagnoseEvent> = flow {
                        emit(AiDiagnoseEvent.StepChanged(1, 2, "Analyse radio"))
                        emit(AiDiagnoseEvent.TelemetryEmitted(AiTelemetryCard("c1", "RSSI", "-62 dBm", "Bon")))
                        emit(AiDiagnoseEvent.Completed(report))
                    }
                },
                chatPort = noopChatPort(),
                markdownSharePort = object : AiMarkdownSharePort {
                    override suspend fun shareMarkdown(title: String, markdown: String): AppResult<Unit> {
                        shared += markdown
                        return AppResult.Success(Unit)
                    }
                },
                dispatchers = dispatchers,
                clock = clock
            )
        )

        vm.runSmartDiagnose()
        assertEquals(AiAssistantPhase.COMPLETED, vm.state.value.phase)
        assertNotNull(vm.state.value.lastDiagnoseReport)
        assertEquals(AiUsageGrade.A, vm.state.value.lastDiagnoseReport?.usageGrades?.first()?.grade)
        assertEquals(AiUsageGrade.F, vm.state.value.lastDiagnoseReport?.usageGrades?.last()?.grade)

        vm.exportLastDiagnoseMarkdown()
        assertEquals(1, shared.size)
        val md = shared.single()
        assertTrue(md.contains("# PingLynx Smart Diagnose"))
        assertTrue(md.contains("## Notes d'usage"))
        assertFalse(md.contains("sk-1234567890abcdef"))
        assertFalse(md.contains("secret.token.xyz"))
        assertFalse(md.contains("AIzaSyDummyKey12345"))
        assertFalse(md.contains("ghp_abcdef123456789"))
        assertTrue(md.contains("[REDACTED]"))
    }

    @Test
    fun cloudBackend_forcesStrictCloudEvenWhenAnonymizationToggledOff() = runBlocking {
        var capturedMode: AnonymizationMode? = null
        val vm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = noopDiagnosePort(),
                chatPort = object : AiChatAssistantPort {
                    override fun ask(
                        prompt: String,
                        config: AiPrivacyConfig,
                        anonymizationMode: AnonymizationMode
                    ): Flow<AiChatStreamEvent> = flow {
                        capturedMode = anonymizationMode
                        emit(
                            AiChatStreamEvent.FinalAnswer(
                                text = "Réponse cloud anonymisée",
                                backendUsed = config.backend,
                                anonymizationMode = anonymizationMode
                            )
                        )
                    }
                },
                apiKeyStatusPort = object : AiApiKeyStatusPort {
                    override suspend fun hasApiKey(backend: LlmBackend): Boolean = true
                },
                dispatchers = dispatchers,
                clock = clock
            )
        )

        assertEquals(LlmBackend.LOCAL_EXPERT_ONLY, vm.state.value.privacyConfig.backend)
        vm.syncSettings(MapperSettings(aiBackend = LlmBackend.GEMINI_BYOK, aiAnonymizeIdentifiers = false))
        assertEquals(AnonymizationMode.STRICT_CLOUD, vm.state.value.effectiveAnonymizationMode)

        vm.toggleAnonymizeIdentifiers()
        assertEquals(AnonymizationMode.STRICT_CLOUD, vm.state.value.effectiveAnonymizationMode)

        vm.sendQuery("Analyser la latence")
        assertEquals(AnonymizationMode.STRICT_CLOUD, capturedMode)
    }

    @Test
    fun missingByokKey_degradesWithoutCallingCloudPort() = runBlocking {
        var chatCalled = false
        val vm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = noopDiagnosePort(),
                chatPort = object : AiChatAssistantPort {
                    override fun ask(
                        prompt: String,
                        config: AiPrivacyConfig,
                        anonymizationMode: AnonymizationMode
                    ): Flow<AiChatStreamEvent> = flow {
                        chatCalled = true
                    }
                },
                apiKeyStatusPort = object : AiApiKeyStatusPort {
                    override suspend fun hasApiKey(backend: LlmBackend): Boolean = false
                },
                dispatchers = dispatchers,
                clock = clock
            ),
            initialSettings = MapperSettings(aiBackend = LlmBackend.OPENAI_COMPATIBLE_BYOK)
        )

        vm.sendQuery("Hello")
        assertFalse(chatCalled)
        assertTrue(vm.state.value.engineState is EngineState.Degraded)
        val degraded = vm.state.value.engineState as EngineState.Degraded
        assertEquals(DegradeCode.PERMISSION_DENIED, degraded.code)
    }

    @Test
    fun streaming_isBoundedAndStopCancelsCleanly() = runBlocking {
        val stream = MutableSharedFlow<AiChatStreamEvent>(extraBufferCapacity = 4)
        val vm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = noopDiagnosePort(),
                chatPort = object : AiChatAssistantPort {
                    override fun ask(
                        prompt: String,
                        config: AiPrivacyConfig,
                        anonymizationMode: AnonymizationMode
                    ): Flow<AiChatStreamEvent> = stream
                },
                dispatchers = dispatchers,
                clock = clock
            )
        )

        vm.sendQuery("Stream test")
        assertTrue(vm.state.value.isRunning)

        val oversized = "A".repeat(AiAssistantLimits.MAX_STREAM_CHARS + 500)
        assertTrue(stream.tryEmit(AiChatStreamEvent.TextDelta(oversized)))
        assertEquals(AiAssistantLimits.MAX_STREAM_CHARS, vm.state.value.streamingBuffer.length)
        assertTrue(vm.state.value.streamTruncated)

        vm.stop()
        assertFalse(vm.state.value.isRunning)
        assertFalse(vm.state.value.isStreaming)
        assertEquals(AiAssistantPhase.IDLE, vm.state.value.phase)
    }

    @Test
    fun cloudFallbackAndOfflineDegraded_areSurfacedCleanly() = runBlocking {
        val vm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = noopDiagnosePort(),
                chatPort = object : AiChatAssistantPort {
                    override fun ask(
                        prompt: String,
                        config: AiPrivacyConfig,
                        anonymizationMode: AnonymizationMode
                    ): Flow<AiChatStreamEvent> = flow {
                        emit(
                            AiChatStreamEvent.FinalAnswer(
                                text = "Réponse locale de secours",
                                backendUsed = LlmBackend.LOCAL_EXPERT_ONLY,
                                fellBackToLocal = true,
                                anonymizationMode = anonymizationMode
                            )
                        )
                    }
                },
                dispatchers = dispatchers,
                clock = clock
            )
        )

        vm.sendQuery("Diagnostic 401")
        assertTrue(vm.state.value.engineState is EngineState.Degraded)
        assertTrue(vm.state.value.messages.last().fellBackToLocal)

        val offlineVm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = noopDiagnosePort(),
                chatPort = object : AiChatAssistantPort {
                    override fun ask(
                        prompt: String,
                        config: AiPrivacyConfig,
                        anonymizationMode: AnonymizationMode
                    ): Flow<AiChatStreamEvent> = flow {
                        emit(AiChatStreamEvent.Degraded(EngineState.Degraded(DegradeCode.IO_ERROR, "HTTP 401")))
                    }
                },
                dispatchers = dispatchers,
                clock = clock
            )
        )
        offlineVm.sendQuery("Test 401")
        assertEquals(AiAssistantPhase.ERROR, offlineVm.state.value.phase)
        assertEquals("HTTP 401", offlineVm.state.value.errorMessage)
    }

    @Test
    fun historyAndTelemetry_areBoundedAndNavigationDispatchesTool() = runBlocking {
        val stored = (1..120).map { i ->
            AiChatMessage(id = i.toLong(), role = AiChatRole.USER, text = "msg $i", timestampMs = i.toLong())
        }.toMutableList()
        var openedTool: AiRecommendedTool? = null
        val vm = AiAssistantViewModel(
            deps = AiAssistantDependencies(
                diagnosePort = object : AiSmartDiagnosePort {
                    override fun runDiagnose(config: AiPrivacyConfig): Flow<AiDiagnoseEvent> = flow {
                        for (i in 1..15) {
                            emit(AiDiagnoseEvent.TelemetryEmitted(AiTelemetryCard("id$i", "T$i", "$i", "d")))
                        }
                        delay(1)
                    }
                },
                chatPort = noopChatPort(),
                historyPort = object : AiChatHistoryPort {
                    override suspend fun loadRecent(limit: Int): AppResult<List<AiChatMessage>> =
                        AppResult.Success(stored.takeLast(limit))
                    override suspend fun append(message: AiChatMessage): AppResult<Long> {
                        stored += message
                        return AppResult.Success(stored.size.toLong())
                    }
                    override suspend fun clearAll(): AppResult<Unit> {
                        stored.clear()
                        return AppResult.Success(Unit)
                    }
                },
                dispatchers = dispatchers,
                clock = clock
            )
        )

        assertEquals(AiAssistantLimits.MAX_HISTORY_MESSAGES, vm.state.value.messages.size)
        vm.runSmartDiagnose()
        assertEquals(AiAssistantLimits.MAX_TELEMETRY_CARDS, vm.state.value.liveTelemetryCards.size)
        vm.stop()

        vm.openRecommendedTool(
            AiRecommendedTool.SPEEDTEST,
            AiAssistantNavigationCallbacks(onOpenTool = { openedTool = it })
        )
        assertEquals(AiRecommendedTool.SPEEDTEST, openedTool)

        vm.clearHistory()
        assertTrue(vm.state.value.messages.isEmpty())
        assertNull(vm.state.value.errorMessage)
    }

    private fun noopDiagnosePort() = object : AiSmartDiagnosePort {
        override fun runDiagnose(config: AiPrivacyConfig): Flow<AiDiagnoseEvent> = flow {}
    }

    private fun noopChatPort() = object : AiChatAssistantPort {
        override fun ask(
            prompt: String,
            config: AiPrivacyConfig,
            anonymizationMode: AnonymizationMode
        ): Flow<AiChatStreamEvent> = flow {}
    }

    private fun sampleReport(headline: String, narrative: String) = AiSmartDiagnoseReport(
        story = AiDiagnoseStory(headline, narrative),
        usageGrades = listOf(
            AiUsageGradeCard(AiUsageCategory.STREAMING_4K, AiUsageGrade.A, 95, "Aucun"),
            AiUsageGradeCard(AiUsageCategory.GENERAL_WEB, AiUsageGrade.F, 18, "Perte de paquets")
        ),
        rootCauses = listOf(
            AiRootCauseItem(AiRootCauseSeverity.HIGH, "Canal saturé", "SNR 12 dB", "Passer canal 36", AiRecommendedTool.ANALYZER)
        ),
        prioritizedFixes = listOf(
            AiPrioritizedFix(1, "Changer canal 5 GHz", "Faible", "+40 % débit", "Sélectionner canal 36", AiRecommendedTool.ANALYZER)
        ),
        generatedAtMs = 1_700_000_000_000L
    )
}
