package com.example.wiprober.ui.features.ai

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.engine.ai.AiOrchestratorEvent
import com.example.wiprober.engine.ai.AiOrchestratorPhase
import com.example.wiprober.engine.ai.AnonymizationMode
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.engine.ai.LlmProviderConfig
import com.example.wiprober.engine.ai.PingLynxAiOrchestrator
import com.example.wiprober.engine.ai.SmartDiagnoseReport
import com.example.wiprober.engine.ai.TelemetryCardData
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AiChatRole { USER, ASSISTANT }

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

data class PingLynxAiUiState(
    val messages: List<AiChatMessage> = emptyList(),
    val inputText: String = "",
    val isRunning: Boolean = false,
    val phaseLabel: String = "",
    val liveTelemetryCards: List<TelemetryCardData> = emptyList(),
    val backend: LlmBackend = LlmBackend.LOCAL_EXPERT_ONLY,
    val anonymizeIdentifiers: Boolean = true,
    val autoRunTools: Boolean = true,
    val lastDiagnoseReport: SmartDiagnoseReport? = null,
    val errorMessage: String? = null
)

/**
 * Additive SQLite chat history store using existing [AppDatabase] (WAL, parameterized queries).
 * Stores message text & non-secret metadata only; never persists API keys.
 */
class AiChatHistoryStore(
    private val database: AppDatabase,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private fun ensureTable(db: SQLiteDatabase) {
        db.execSQL(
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
            """.trimIndent()
        )
    }

    suspend fun loadRecent(limit: Int = 80): List<AiChatMessage> = withContext(dispatchers.io) {
        runCatching {
            val db = database.writableDatabase
            ensureTable(db)
            val rows = ArrayList<AiChatMessage>()
            db.rawQuery(
                "SELECT id, role, body, backend, fell_back, anon_mode, timestamp_ms FROM $TABLE_CHAT ORDER BY id DESC LIMIT ?",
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
        }.getOrDefault(emptyList())
    }

    suspend fun insert(msg: AiChatMessage): Long = withContext(dispatchers.io) {
        runCatching {
            val db = database.writableDatabase
            ensureTable(db)
            val cv = ContentValues().apply {
                put("role", msg.role.name)
                put("body", msg.text.take(8_000))
                put("backend", msg.backendUsed?.name)
                put("fell_back", if (msg.fellBackToLocal) 1 else 0)
                put("anon_mode", msg.anonymizationMode?.name)
                put("timestamp_ms", msg.timestampMs)
            }
            db.insert(TABLE_CHAT, null, cv)
        }.getOrDefault(0L)
    }

    suspend fun clearAll() = withContext(dispatchers.io) {
        runCatching {
            val db = database.writableDatabase
            ensureTable(db)
            db.delete(TABLE_CHAT, null, null)
        }
    }

    private companion object {
        const val TABLE_CHAT = "ai_chat_messages"
    }
}

/** ViewModel driving PingLynx AI chat, live tool telemetry cards, privacy badge, and persisted history. */
class PingLynxAiViewModel(
    private val orchestrator: PingLynxAiOrchestrator,
    private val historyStore: AiChatHistoryStore? = null,
    initialSettings: MapperSettings = MapperSettings()
) : ViewModel() {
    private val _state = MutableStateFlow(
        PingLynxAiUiState(
            backend = initialSettings.aiBackend,
            anonymizeIdentifiers = initialSettings.aiAnonymizeIdentifiers,
            autoRunTools = initialSettings.aiAutoRunTools
        )
    )
    val state: StateFlow<PingLynxAiUiState> = _state.asStateFlow()

    private var activeConfig = LlmProviderConfig(
        backend = initialSettings.aiBackend,
        baseUrl = initialSettings.ollamaBaseUrl,
        model = initialSettings.aiModelName
    )
    private var activeJob: Job? = null

    init {
        historyStore?.let { store ->
            viewModelScope.launch {
                val loaded = store.loadRecent()
                if (loaded.isNotEmpty()) _state.update { it.copy(messages = loaded) }
            }
        }
    }

    fun syncSettings(settings: MapperSettings) {
        activeConfig = LlmProviderConfig(
            backend = settings.aiBackend,
            baseUrl = settings.ollamaBaseUrl,
            model = settings.aiModelName
        )
        _state.update {
            it.copy(
                backend = settings.aiBackend,
                anonymizeIdentifiers = settings.aiAnonymizeIdentifiers,
                autoRunTools = settings.aiAutoRunTools
            )
        }
    }

    fun onInputChange(text: String) {
        _state.update { it.copy(inputText = text.take(1_000), errorMessage = null) }
    }

    fun toggleAnonymizeIdentifiers() {
        _state.update { it.copy(anonymizeIdentifiers = !it.anonymizeIdentifiers) }
    }

    fun sendQuery(prompt: String = _state.value.inputText) {
        val clean = prompt.trim()
        if (clean.isEmpty() || _state.value.isRunning) return
        val anonOverride = if (_state.value.anonymizeIdentifiers) {
            if (_state.value.backend.isCloud) AnonymizationMode.STRICT_CLOUD else AnonymizationMode.MASK_MAC_AND_IP
        } else {
            if (_state.value.backend.isCloud) AnonymizationMode.STRICT_CLOUD else AnonymizationMode.NONE
        }
        val userMsg = AiChatMessage(role = AiChatRole.USER, text = clean)
        _state.update {
            it.copy(
                messages = it.messages + userMsg,
                inputText = "",
                isRunning = true,
                phaseLabel = "Initialisation...",
                liveTelemetryCards = emptyList(),
                errorMessage = null
            )
        }
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            historyStore?.insert(userMsg)
            orchestrator.ask(clean, activeConfig, anonymizationOverride = anonOverride).collect { event ->
                when (event) {
                    is AiOrchestratorEvent.PhaseChanged -> _state.update {
                        it.copy(
                            phaseLabel = event.label,
                            isRunning = event.phase != AiOrchestratorPhase.COMPLETED && event.phase != AiOrchestratorPhase.ERROR
                        )
                    }
                    is AiOrchestratorEvent.ToolStarted -> Unit
                    is AiOrchestratorEvent.TelemetryCardEmitted -> _state.update {
                        it.copy(liveTelemetryCards = it.liveTelemetryCards + event.card)
                    }
                    is AiOrchestratorEvent.FinalAnswer -> {
                        val r = event.response
                        val assistantMsg = AiChatMessage(
                            role = AiChatRole.ASSISTANT,
                            text = r.text,
                            backendUsed = r.backendUsed,
                            fellBackToLocal = r.fellBackToLocal,
                            anonymizationMode = r.anonymizationMode,
                            telemetryCards = r.telemetryCards
                        )
                        historyStore?.insert(assistantMsg)
                        _state.update {
                            it.copy(
                                messages = it.messages + assistantMsg,
                                liveTelemetryCards = emptyList(),
                                isRunning = false,
                                lastDiagnoseReport = r.smartDiagnoseReport ?: it.lastDiagnoseReport
                            )
                        }
                    }
                    is AiOrchestratorEvent.Error -> _state.update {
                        it.copy(isRunning = false, errorMessage = event.message, liveTelemetryCards = emptyList())
                    }
                }
            }
        }
    }

    fun clearHistory() {
        activeJob?.cancel()
        viewModelScope.launch {
            historyStore?.clearAll()
            _state.update { it.copy(messages = emptyList(), liveTelemetryCards = emptyList(), errorMessage = null, isRunning = false) }
        }
    }
}
