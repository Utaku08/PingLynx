package com.example.wiprober.engine.ai

import com.example.wiprober.JsonModel
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

@JsonModel data class OllamaMessageDto(val role: String, val content: String)
@JsonModel data class OllamaOptionsDto(val temperature: Double, @SerializedName("num_predict") val numPredict: Int)
@JsonModel data class OllamaChatRequestDto(val model: String, val stream: Boolean, val options: OllamaOptionsDto, val messages: List<OllamaMessageDto>)
@JsonModel data class OllamaChatResponseDto(val message: OllamaMessageDto?)

@JsonModel data class GeminiPartDto(val text: String?)
@JsonModel data class GeminiContentDto(val role: String? = null, val parts: List<GeminiPartDto>)
@JsonModel data class GeminiGenerationConfigDto(val temperature: Double, val maxOutputTokens: Int)
@JsonModel data class GeminiGenerateRequestDto(
    @SerializedName("system_instruction") val systemInstruction: GeminiContentDto,
    val contents: List<GeminiContentDto>,
    val generationConfig: GeminiGenerationConfigDto
)
@JsonModel data class GeminiCandidateDto(val content: GeminiContentDto?)
@JsonModel data class GeminiGenerateResponseDto(val candidates: List<GeminiCandidateDto>?)

@JsonModel data class OpenAiChatRequestDto(
    val model: String, val temperature: Double, @SerializedName("max_tokens") val maxTokens: Int, val messages: List<OllamaMessageDto>
)
@JsonModel data class OpenAiChoiceDto(val message: OllamaMessageDto?)
@JsonModel data class OpenAiChatResponseDto(val choices: List<OpenAiChoiceDto>?)

/** SSRF and endpoint validation guards for local Ollama and BYOK cloud providers. */
object AiEndpointGuard {
    private val MODEL_REGEX = Regex("^[A-Za-z0-9._:/-]{2,80}$")
    private val GEMINI_MODEL_REGEX = Regex("^[A-Za-z0-9._-]{2,64}$")

    fun validateModelName(model: String): String? {
        val m = model.trim()
        return m.takeIf { MODEL_REGEX.matches(it) && ".." !in it }
    }

    fun validateOllamaBaseUrl(rawUrl: String): String? {
        val url = parseSafeUrl(rawUrl) ?: return null
        if (url.protocol != "http" && url.protocol != "https") return null
        val addrs = resolveAll(url.host) ?: return null
        if (addrs.any { !isAllowedLocalAddress(it) }) return null
        val port = if (url.port > 0) ":${url.port}" else ""
        return "${url.protocol}://${url.host}$port/api/chat"
    }

    fun validateOpenAiCompatibleUrl(rawUrl: String): String? {
        val url = parseSafeUrl(rawUrl) ?: return null
        if (url.protocol != "http" && url.protocol != "https") return null
        val addrs = resolveAll(url.host) ?: return null
        if (addrs.any { it.isLinkLocalAddress || it.isAnyLocalAddress || it.isMulticastAddress }) return null
        if (url.protocol == "http" && !addrs.all(::isAllowedLocalAddress)) return null
        val port = if (url.port > 0) ":${url.port}" else ""
        val cleanPath = url.path.trimEnd('/')
        val suffix = when {
            cleanPath.endsWith("/chat/completions") -> cleanPath
            cleanPath.endsWith("/v1") -> "$cleanPath/chat/completions"
            cleanPath.isEmpty() -> "/v1/chat/completions"
            else -> "$cleanPath/chat/completions"
        }
        return "${url.protocol}://${url.host}$port$suffix"
    }

    fun buildGeminiEndpoint(model: String): String? {
        val m = model.trim()
        if (!GEMINI_MODEL_REGEX.matches(m) || ".." in m) return null
        return "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent"
    }

    private fun parseSafeUrl(raw: String): URL? {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 256 || t.any { it.isWhitespace() }) return null
        return runCatching { URL(t) }.getOrNull()?.takeIf {
            it.userInfo.isNullOrEmpty() && it.query.isNullOrEmpty() && it.ref.isNullOrEmpty() && it.host.isNotBlank()
        }
    }

    private fun resolveAll(host: String): Array<InetAddress>? =
        runCatching { InetAddress.getAllByName(host) }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun isAllowedLocalAddress(addr: InetAddress): Boolean =
        !addr.isLinkLocalAddress && !addr.isAnyLocalAddress && !addr.isMulticastAddress &&
            (addr.isLoopbackAddress || AiLanAddressGuard.isPrivateLanAddress(addr))
}

@JsonModel
data class LlmProviderConfig(
    val backend: LlmBackend = LlmBackend.LOCAL_EXPERT_ONLY,
    val baseUrl: String = "http://127.0.0.1:11434",
    val model: String = "",
    val temperature: Double = 0.2,
    val maxOutputTokens: Int = 700,
    val connectTimeoutMs: Int = 8_000,
    val readTimeoutMs: Int = 25_000
)

@JsonModel
data class LlmMessage(val role: String, val content: String)

data class LocalExpertContext(
    val query: String,
    val diagnoseReport: SmartDiagnoseReport?,
    val toolCards: List<TelemetryCardData>,
    val toolJsonByName: Map<AiToolName, String>
)

data class LlmCompletionRequest(
    val systemPrompt: String,
    val messages: List<LlmMessage>,
    val localContext: LocalExpertContext? = null
)

sealed interface LlmCompletionResult {
    data class Success(val text: String, val backend: LlmBackend, val modelUsed: String, val latencyMs: Long) : LlmCompletionResult
    data class Failure(val backend: LlmBackend, val userMessage: String, val httpCode: Int? = null) : LlmCompletionResult
}

@JsonModel
data class LlmHttpResponse(val code: Int, val body: String)

fun interface LlmHttpTransport {
    suspend fun postJson(
        url: String, headers: Map<String, String>, bodyJson: String, connectTimeoutMs: Int, readTimeoutMs: Int
    ): LlmHttpResponse
}

class DefaultLlmHttpTransport(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : LlmHttpTransport {
    override suspend fun postJson(
        url: String, headers: Map<String, String>, bodyJson: String, connectTimeoutMs: Int, readTimeoutMs: Int
    ): LlmHttpResponse = withContext(dispatchers.io) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                doOutput = true
                this.connectTimeout = connectTimeoutMs.coerceIn(1_000, 20_000)
                this.readTimeout = readTimeoutMs.coerceIn(2_000, 60_000)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { it.write(bodyJson.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            LlmHttpResponse(code, stream?.use { readBounded(it, MAX_RESPONSE_BYTES) }.orEmpty())
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4_096)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 262_144
    }
}

/** Multi-backend LLM client: Offline Expert, Ollama LAN, Gemini BYOK, OpenAI-compatible BYOK. */
class LlmProviderClient(
    private val apiKeyStore: AiApiKeyStore,
    private val transport: LlmHttpTransport = DefaultLlmHttpTransport(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val gson = Gson()

    suspend fun complete(config: LlmProviderConfig, request: LlmCompletionRequest): LlmCompletionResult =
        withContext(dispatchers.io) {
            val t0 = System.currentTimeMillis()
            val elapsed = { (System.currentTimeMillis() - t0).coerceAtLeast(0L) }
            when (config.backend) {
                LlmBackend.LOCAL_EXPERT_ONLY -> LlmCompletionResult.Success(
                    text = sanitizeModelOutput(LocalExpertSynthesizer.synthesize(request.localContext)),
                    backend = LlmBackend.LOCAL_EXPERT_ONLY,
                    modelUsed = "pinglynx-offline-rules-v2",
                    latencyMs = elapsed()
                )
                LlmBackend.OLLAMA_LOCAL -> callOllama(config, request, elapsed)
                LlmBackend.GEMINI_BYOK -> callGemini(config, request, elapsed)
                LlmBackend.OPENAI_COMPATIBLE_BYOK -> callOpenAiCompatible(config, request, elapsed)
            }
        }

    private suspend fun callOllama(config: LlmProviderConfig, req: LlmCompletionRequest, elapsed: () -> Long): LlmCompletionResult {
        val endpoint = AiEndpointGuard.validateOllamaBaseUrl(config.baseUrl)
            ?: return LlmCompletionResult.Failure(config.backend, "URL Ollama refusée (LAN RFC1918/loopback uniquement).")
        val model = AiEndpointGuard.validateModelName(config.model.ifBlank { "llama3.2" })
            ?: return LlmCompletionResult.Failure(config.backend, "Nom de modèle Ollama invalide.")
        val msgs = listOf(OllamaMessageDto("system", req.systemPrompt)) + req.messages.map { OllamaMessageDto(it.role, it.content) }
        val body = gson.toJson(
            OllamaChatRequestDto(model, false, OllamaOptionsDto(config.temperature.coerceIn(0.0, 1.5), config.maxOutputTokens.coerceIn(64, 2_048)), msgs)
        )
        val headers = apiKeyStore.loadKey(config.backend)?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
        return execute(config, endpoint, headers, body, model, elapsed) { raw ->
            gson.fromJson(raw, OllamaChatResponseDto::class.java)?.message?.content
        }
    }

    private suspend fun callGemini(config: LlmProviderConfig, req: LlmCompletionRequest, elapsed: () -> Long): LlmCompletionResult {
        val key = apiKeyStore.loadKey(config.backend)
            ?: return LlmCompletionResult.Failure(config.backend, "Clé API Gemini absente du Keystore.")
        val model = config.model.ifBlank { "gemini-2.5-flash" }
        val endpoint = AiEndpointGuard.buildGeminiEndpoint(model)
            ?: return LlmCompletionResult.Failure(config.backend, "Nom de modèle Gemini invalide.")
        val contents = req.messages.map { m ->
            GeminiContentDto(if (m.role == "assistant") "model" else "user", listOf(GeminiPartDto(m.content)))
        }
        val body = gson.toJson(
            GeminiGenerateRequestDto(
                systemInstruction = GeminiContentDto(parts = listOf(GeminiPartDto(req.systemPrompt))),
                contents = contents,
                generationConfig = GeminiGenerationConfigDto(config.temperature.coerceIn(0.0, 1.5), config.maxOutputTokens.coerceIn(64, 2_048))
            )
        )
        return execute(config, endpoint, mapOf("x-goog-api-key" to key), body, model, elapsed) { raw ->
            gson.fromJson(raw, GeminiGenerateResponseDto::class.java)?.candidates?.firstOrNull()?.content?.parts
                ?.mapNotNull { it.text }?.joinToString("")
        }
    }

    private suspend fun callOpenAiCompatible(config: LlmProviderConfig, req: LlmCompletionRequest, elapsed: () -> Long): LlmCompletionResult {
        val key = apiKeyStore.loadKey(config.backend)
            ?: return LlmCompletionResult.Failure(config.backend, "Clé API absente du Keystore.")
        val endpoint = AiEndpointGuard.validateOpenAiCompatibleUrl(config.baseUrl)
            ?: return LlmCompletionResult.Failure(config.backend, "URL refusée (HTTPS requis en public; pas de link-local).")
        val model = AiEndpointGuard.validateModelName(config.model.ifBlank { "gpt-4o-mini" })
            ?: return LlmCompletionResult.Failure(config.backend, "Nom de modèle invalide.")
        val msgs = listOf(OllamaMessageDto("system", req.systemPrompt)) + req.messages.map { OllamaMessageDto(it.role, it.content) }
        val body = gson.toJson(
            OpenAiChatRequestDto(model, config.temperature.coerceIn(0.0, 1.5), config.maxOutputTokens.coerceIn(64, 2_048), msgs)
        )
        return execute(config, endpoint, mapOf("Authorization" to "Bearer $key"), body, model, elapsed) { raw ->
            gson.fromJson(raw, OpenAiChatResponseDto::class.java)?.choices?.firstOrNull()?.message?.content
        }
    }

    private suspend fun execute(
        config: LlmProviderConfig, url: String, headers: Map<String, String>, body: String,
        model: String, elapsed: () -> Long, extract: (String) -> String?
    ): LlmCompletionResult = try {
        val resp = transport.postJson(url, headers, body, config.connectTimeoutMs, config.readTimeoutMs)
        if (resp.code !in 200..299) {
            LlmCompletionResult.Failure(config.backend, "Erreur HTTP ${resp.code} du fournisseur IA.", resp.code)
        } else {
            val text = runCatching { extract(resp.body) }.getOrNull()
            if (text.isNullOrBlank()) LlmCompletionResult.Failure(config.backend, "Réponse IA vide ou invalide.")
            else LlmCompletionResult.Success(sanitizeModelOutput(text), config.backend, model, elapsed())
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        LlmCompletionResult.Failure(config.backend, "Fournisseur IA inaccessible (réseau ou délai dépassé).")
    }

    private fun sanitizeModelOutput(raw: String): String =
        raw.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]"), "").trim().take(8_000)
}

/** Deterministic offline French rule-synthesizer grounded strictly in live tool telemetry. */
internal object LocalExpertSynthesizer {
    fun synthesize(ctx: LocalExpertContext?): String {
        if (ctx == null) return "Aucune télémétrie locale disponible : relancez le diagnostic après activation Wi-Fi."
        return buildString {
            val report = ctx.diagnoseReport
            if (report != null) {
                appendLine("**${report.story.headline}**")
                appendLine(report.story.narrative)
                appendLine()
                appendLine("Notes d'usage : " + report.usageGrades.joinToString(" · ") { "${it.category.labelFr}: ${it.grade.letter} (${it.score})" })
                if (report.spatialStage.sampleCount > 0 || report.spatialStage.estimatedApCount > 0 || report.spatialStage.deadzoneCount > 0) {
                    val sp = report.spatialStage
                    appendLine("\nRelevé spatial M4 : ${sp.estimatedApCount} APs, ${sp.deadzoneCount} zone(s) morte(s)" +
                        (sp.meanApSpacingMeters?.let { ", espacement moy. ${"%.1f".format(Locale.US, it)} m" } ?: "") +
                        (sp.coveragePct?.let { ", couverture ${"%.0f".format(Locale.US, it)}%" } ?: "") + ".")
                }
                if (report.rootCauses.isNotEmpty()) {
                    appendLine("\nCauses prioritaires :")
                    report.rootCauses.take(4).forEach { appendLine("- [${it.severity}] ${it.title} — ${it.evidence}") }
                }
                if (report.prioritizedFixes.isNotEmpty()) {
                    appendLine("\nActions recommandées :")
                    report.prioritizedFixes.take(4).forEach { appendLine("${it.priority}. ${it.title} : ${it.action} (${it.expectedGain})") }
                }
            } else {
                appendLine("**Synthèse locale (100% hors-ligne)**")
                ctx.toolCards.forEach { card ->
                    val kv = card.metrics.entries.joinToString(", ") { "${it.key}: ${it.value}" }
                    appendLine("- ${card.title} [${card.badge}] — $kv")
                    card.degraded?.let { appendLine("  ↳ Mode dégradé (${it.code}) : ${it.remediation ?: it.reason}") }
                }
                val actions = buildTargetedActions(ctx.toolJsonByName)
                if (actions.isNotEmpty()) {
                    appendLine("\nActions concrètes :")
                    actions.forEachIndexed { idx, act -> appendLine("${idx + 1}. $act") }
                }
            }
        }.trim()
    }

    private fun buildTargetedActions(toolJsonByName: Map<AiToolName, String>): List<String> = buildList {
        toolJsonByName[AiToolName.SCAN_CHANNELS]?.let { raw ->
            runCatching {
                val bands = JsonParser.parseString(raw).asJsonObject.getAsJsonObject("bands")
                bands?.entrySet()?.forEach { (band, el) ->
                    val obj = el.asJsonObject
                    val ch = obj.get("bestCh")?.takeIf { !it.isJsonNull }?.asInt ?: return@forEach
                    val stars = obj.get("stars")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                    add("Bande $band : privilégiez le canal $ch ($stars★).")
                }
            }
        }
        toolJsonByName[AiToolName.GET_SECURITY_AUDIT]?.let { raw ->
            runCatching {
                val obj = JsonParser.parseString(raw).asJsonObject
                val grade = obj.get("riskGrade")?.asString
                if (grade == "HIGH" || grade == "CRITICAL") {
                    add("Sécurité RF $grade : passez en WPA2-AES/WPA3-SAE, activez PMF et désactivez WPS.")
                }
            }
        }
        toolJsonByName[AiToolName.GET_LATEST_SURVEY_STATS]?.let { raw ->
            runCatching {
                val sp = JsonParser.parseString(raw).asJsonObject.getAsJsonObject("liveSpatial")
                val dz = sp?.get("deadzones")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                if (dz > 0) add("Couverture M4 : $dz zone(s) morte(s) détectée(s) — repositionnez ou ajoutez un AP filaire.")
            }
        }
    }
}
