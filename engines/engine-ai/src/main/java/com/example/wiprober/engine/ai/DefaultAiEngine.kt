package com.example.wiprober.engine.ai

import android.content.ContentValues
import android.content.Context
import com.example.wiprober.JsonModel
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.data.db.AiChatSchema
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.mapper.engine.SurveySessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

enum class AiChatRole { USER, ASSISTANT }

@JsonModel
data class AiChatMessage(
    val id: Long = 0L,
    val role: AiChatRole,
    val text: String,
    val backendUsed: LlmBackend? = null,
    val fellBackToLocal: Boolean = false,
    val anonymizationMode: AnonymizationMode? = null,
    val telemetryCards: List<TelemetryCardData> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis()
)

@JsonModel
data class AiEngineState(
    val activeBackend: LlmBackend = LlmBackend.LOCAL_EXPERT_ONLY,
    val hasWifiSnapshot: Boolean = false,
    val hasNetworkSummary: Boolean = false,
    val hasSpatialSummary: Boolean = false,
    val hasSecuritySummary: Boolean = false,
    val lastDiagnoseScore: Int? = null,
    val lastDiagnoseGrade: String? = null,
    val messageCount: Int = 0,
    val timestampMs: Long = 0L
)

/** Authoritative M7 `:engines:engine-ai` contract (`EngineContract<AiEngineState>`). */
interface AiEngine : EngineContract<AiEngineState> {
    val chatHistory: StateFlow<List<AiChatMessage>>
    suspend fun runSmartDiagnose(): AppResult<SmartDiagnoseReport>
    fun ask(query: String, config: LlmProviderConfig, anonymize: AnonymizationMode): Flow<AiOrchestratorEvent>
    suspend fun clearHistory()
    fun saveApiKey(backend: LlmBackend, key: String): AppResult<Unit>
    fun deleteApiKey(backend: LlmBackend)
    fun hasApiKey(backend: LlmBackend): Boolean
}

/**
 * Persistence over unified `AppDatabase` table [AiChatSchema.TABLE_CHAT].
 * Zero ad-hoc `CREATE TABLE` statements allowed.
 */
class AiChatHistoryRepository(
    private val database: AppDatabase,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    suspend fun loadRecent(limit: Int = 80): List<AiChatMessage> = withContext(dispatchers.io) {
        try {
            val db = database.readableDatabase
            val rows = ArrayList<AiChatMessage>()
            db.rawQuery(
                "SELECT id, role, body, backend, fell_back, anon_mode, timestamp_ms FROM ${AiChatSchema.TABLE_CHAT} ORDER BY id DESC LIMIT ?",
                arrayOf(limit.coerceIn(1, 200).toString())
            ).use { c ->
                while (c.moveToNext()) {
                    rows.add(
                        AiChatMessage(
                            id = c.getLong(0),
                            role = if (c.getString(1) == AiChatRole.USER.name) AiChatRole.USER else AiChatRole.ASSISTANT,
                            text = c.getString(2).orEmpty(),
                            backendUsed = c.getString(3)?.let { n -> LlmBackend.entries.firstOrNull { it.name == n } },
                            fellBackToLocal = c.getInt(4) == 1,
                            anonymizationMode = c.getString(5)?.let { n -> AnonymizationMode.entries.firstOrNull { it.name == n } },
                            timestampMs = c.getLong(6)
                        )
                    )
                }
            }
            rows.asReversed()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun insert(msg: AiChatMessage): Long = withContext(dispatchers.io) {
        try {
            val cv = ContentValues().apply {
                put("role", msg.role.name)
                put("body", msg.text.take(8_000))
                put("backend", msg.backendUsed?.name)
                put("fell_back", if (msg.fellBackToLocal) 1 else 0)
                put("anon_mode", msg.anonymizationMode?.name)
                put("timestamp_ms", msg.timestampMs)
            }
            database.writableDatabase.insert(AiChatSchema.TABLE_CHAT, null, cv)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            0L
        }
    }

    suspend fun clearAll() = withContext(dispatchers.io) {
        try {
            database.writableDatabase.delete(AiChatSchema.TABLE_CHAT, null, null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Unit
        }
    }
}

/**
 * Default M7 `:engines:engine-ai` implementation grounded strictly on `EngineBus` (`M0`) snapshots
 * emitted by `M1`, `M2`, `M4`, and `M5`.
 */
class DefaultAiEngine(
    private val engineBus: EngineBus,
    private val dataSource: AiTelemetryDataSource,
    private val smartDiagnose: SmartDiagnoseEngine = SmartDiagnoseEngine(),
    private val apiKeyStore: AiApiKeyStore = InMemoryAiApiKeyStore(),
    private val transport: LlmHttpTransport = DefaultLlmHttpTransport(),
    private val historyRepository: AiChatHistoryRepository? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : AiEngine {

    override val id: String = EngineId.M7_AI.key

    private val toolRegistry = AiToolRegistry(dataSource, smartDiagnose, dispatchers)
    private val llmClient = LlmProviderClient(apiKeyStore, transport, dispatchers)
    val orchestrator = PingLynxAiOrchestrator(toolRegistry, llmClient, dispatchers)

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(AiEngineState(activeBackend = engineBus.activeSettings.value.aiBackend))
    override val data: StateFlow<AiEngineState> = _data.asStateFlow()

    private val _chatHistory = MutableStateFlow<List<AiChatMessage>>(emptyList())
    override val chatHistory: StateFlow<List<AiChatMessage>> = _chatHistory.asStateFlow()

    private var scope: SafeCoroutineScope? = null

    override suspend fun start() {
        updateState(EngineState.Starting)
        val activeScope = SafeCoroutineScope("DefaultAiEngine", dispatchers.default).also { scope = it }
        historyRepository?.let { repo ->
            activeScope.launchSafe {
                val loaded = repo.loadRecent()
                _chatHistory.value = loaded
                _data.update { it.copy(messageCount = loaded.size, timestampMs = clockMs()) }
            }
        }
        activeScope.launchSafe {
            engineBus.activeSettings.collect { s ->
                _data.update { it.copy(activeBackend = s.aiBackend, timestampMs = clockMs()) }
            }
        }
        activeScope.launchSafe {
            engineBus.wifiSnapshot.collect { snap ->
                _data.update { it.copy(hasWifiSnapshot = snap != null, timestampMs = clockMs()) }
            }
        }
        activeScope.launchSafe {
            engineBus.networkSummary.collect { snap ->
                _data.update { it.copy(hasNetworkSummary = snap != null, timestampMs = clockMs()) }
            }
        }
        activeScope.launchSafe {
            engineBus.spatialSummary.collect { snap ->
                _data.update { it.copy(hasSpatialSummary = snap != null, timestampMs = clockMs()) }
            }
        }
        activeScope.launchSafe {
            engineBus.securitySummary.collect { snap ->
                _data.update { it.copy(hasSecuritySummary = snap != null, timestampMs = clockMs()) }
            }
        }
        updateState(EngineState.Running)
    }

    override suspend fun stop() {
        scope?.close()
        scope = null
        updateState(EngineState.Stopped)
    }

    override suspend fun runSmartDiagnose(): AppResult<SmartDiagnoseReport> =
        runSafe(ErrorCode.INTERNAL) {
            val report = smartDiagnose.runLive(dataSource, dispatchers = dispatchers)
            _data.update {
                it.copy(
                    lastDiagnoseScore = report.story.overallScore,
                    lastDiagnoseGrade = report.story.overallGrade.letter,
                    timestampMs = clockMs()
                )
            }
            report
        }

    override fun ask(
        query: String,
        config: LlmProviderConfig,
        anonymize: AnonymizationMode
    ): Flow<AiOrchestratorEvent> {
        val userMsg = AiChatMessage(role = AiChatRole.USER, text = query.trim().take(1_000), timestampMs = clockMs())
        if (userMsg.text.isNotEmpty()) appendMessage(userMsg)
        return orchestrator.ask(query, config, anonymizationOverride = anonymize).onEach { event ->
            if (event is AiOrchestratorEvent.FinalAnswer) {
                val r = event.response
                appendMessage(
                    AiChatMessage(
                        role = AiChatRole.ASSISTANT,
                        text = r.text,
                        backendUsed = r.backendUsed,
                        fellBackToLocal = r.fellBackToLocal,
                        anonymizationMode = r.anonymizationMode,
                        telemetryCards = r.telemetryCards,
                        timestampMs = clockMs()
                    )
                )
                r.smartDiagnoseReport?.let { rep ->
                    _data.update {
                        it.copy(
                            lastDiagnoseScore = rep.story.overallScore,
                            lastDiagnoseGrade = rep.story.overallGrade.letter,
                            timestampMs = clockMs()
                        )
                    }
                }
            }
        }
    }

    override suspend fun clearHistory() {
        historyRepository?.clearAll()
        _chatHistory.value = emptyList()
        _data.update { it.copy(messageCount = 0, timestampMs = clockMs()) }
    }

    override fun saveApiKey(backend: LlmBackend, key: String): AppResult<Unit> = apiKeyStore.saveKeySafe(backend, key)
    override fun deleteApiKey(backend: LlmBackend) = apiKeyStore.deleteKey(backend)
    override fun hasApiKey(backend: LlmBackend): Boolean = apiKeyStore.hasKey(backend)

    private fun appendMessage(msg: AiChatMessage) {
        val next = _chatHistory.value + msg
        _chatHistory.value = next
        _data.update { it.copy(messageCount = next.size, timestampMs = msg.timestampMs) }
        historyRepository?.let { repo -> scope?.launchSafe { repo.insert(msg) } }
    }

    private fun updateState(next: EngineState) {
        if (_state.value == next) return
        _state.value = next
        engineBus.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, clockMs()))
    }

    companion object {
        fun create(
            context: Context,
            engineBus: EngineBus,
            probes: AiLiveProbes = AiLiveProbes.Default,
            sessionStore: SurveySessionStore? = null,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): DefaultAiEngine {
            val appCtx = context.applicationContext
            val db = AppDatabase.getInstance(appCtx)
            val dataSource = EngineBusAiTelemetryDataSource(
                engineBus = engineBus,
                accessGuard = RuntimeAccessGuard(appCtx),
                probes = probes,
                database = db,
                sessionStore = sessionStore,
                dispatchers = dispatchers
            )
            return DefaultAiEngine(
                engineBus = engineBus,
                dataSource = dataSource,
                apiKeyStore = AndroidKeystoreAiApiKeyStore(appCtx),
                historyRepository = AiChatHistoryRepository(db, dispatchers),
                dispatchers = dispatchers
            )
        }
    }
}
