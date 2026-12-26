package com.example.wiprober.engine.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.engine.integrations.LanHostGuard
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class LlmBackend(val isCloud: Boolean, val requiresApiKey: Boolean) {
    LOCAL_EXPERT_ONLY(isCloud = false, requiresApiKey = false),
    OLLAMA_LOCAL(isCloud = false, requiresApiKey = false),
    GEMINI_BYOK(isCloud = true, requiresApiKey = true),
    OPENAI_COMPATIBLE_BYOK(isCloud = true, requiresApiKey = true)
}

/** Keystore-only API key store contract (no export/dump API). */
interface AiApiKeyStore {
    fun saveKey(backend: LlmBackend, apiKey: String)
    fun loadKey(backend: LlmBackend): String?
    fun deleteKey(backend: LlmBackend)
    fun hasKey(backend: LlmBackend): Boolean
}

class InMemoryAiApiKeyStore : AiApiKeyStore {
    private val map = LinkedHashMap<LlmBackend, String>()
    @Synchronized override fun saveKey(backend: LlmBackend, apiKey: String) {
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY || apiKey.isBlank()) return
        map[backend] = apiKey.trim()
    }
    @Synchronized override fun loadKey(backend: LlmBackend): String? = map[backend]
    @Synchronized override fun deleteKey(backend: LlmBackend) { map.remove(backend) }
    @Synchronized override fun hasKey(backend: LlmBackend): Boolean = !map[backend].isNullOrBlank()
    override fun toString(): String = "InMemoryAiApiKeyStore(redacted)"
}

/** Stores AI BYOK keys encrypted exclusively with Android Keystore AES-256-GCM. */
class AndroidKeystoreAiApiKeyStore(context: Context) : AiApiKeyStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun saveKey(backend: LlmBackend, apiKey: String) {
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY || apiKey.isBlank()) return
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, getOrCreateKey()) }
        val iv = cipher.iv
        val plain = apiKey.trim().toByteArray(StandardCharsets.UTF_8)
        val ct = cipher.doFinal(plain); plain.fill(0)
        val packed = ByteArray(1 + iv.size + ct.size).also {
            it[0] = iv.size.toByte(); System.arraycopy(iv, 0, it, 1, iv.size); System.arraycopy(ct, 0, it, 1 + iv.size, ct.size)
        }
        prefs.edit().putString(keyName(backend), Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    override fun loadKey(backend: LlmBackend): String? {
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY) return null
        val encoded = prefs.getString(keyName(backend), null) ?: return null
        return runCatching {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size < 14) return null
            val ivLen = packed[0].toInt() and 0xFF
            if (ivLen !in 12..16 || 1 + ivLen >= packed.size) return null
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, packed.copyOfRange(1, 1 + ivLen)))
            }
            val plain = cipher.doFinal(packed.copyOfRange(1 + ivLen, packed.size))
            val key = String(plain, StandardCharsets.UTF_8); plain.fill(0)
            key.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    override fun deleteKey(backend: LlmBackend) { prefs.edit().remove(keyName(backend)).apply() }
    override fun hasKey(backend: LlmBackend): Boolean = prefs.contains(keyName(backend))

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setRandomizedEncryptionRequired(true).build()
            )
        }.generateKey()
    }

    private fun keyName(backend: LlmBackend): String = "ai_key_${backend.name.lowercase()}"

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "pinglynx_ai_apikey_vault_v1"
        const val PREFS_NAME = "pinglynx_ai_keystore_vault"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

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
        val allLocal = addrs.all(::isAllowedLocalAddress)
        if (url.protocol == "http" && !allLocal) return null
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
            (addr.isLoopbackAddress || LanHostGuard.isPrivateLanAddress(addr))
}

data class LlmProviderConfig(
    val backend: LlmBackend = LlmBackend.LOCAL_EXPERT_ONLY,
    val baseUrl: String = "http://127.0.0.1:11434",
    val model: String = "",
    val temperature: Double = 0.2,
    val maxOutputTokens: Int = 700,
    val connectTimeoutMs: Int = 8_000,
    val readTimeoutMs: Int = 25_000
)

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
            val body = stream?.use { readBounded(it, MAX_RESPONSE_BYTES) }.orEmpty()
            LlmHttpResponse(code, body)
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): String {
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

/** Lightweight multi-backend client (Offline Expert, Ollama LAN, Gemini BYOK, OpenAI-compatible BYOK). */
class LlmProviderClient(
    private val apiKeyStore: AiApiKeyStore,
    private val transport: LlmHttpTransport = DefaultLlmHttpTransport(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    suspend fun complete(config: LlmProviderConfig, request: LlmCompletionRequest): LlmCompletionResult =
        withContext(dispatchers.io) {
            val t0 = System.currentTimeMillis()
            val elapsed = { (System.currentTimeMillis() - t0).coerceAtLeast(0L) }
            when (config.backend) {
                LlmBackend.LOCAL_EXPERT_ONLY -> LlmCompletionResult.Success(
                    text = sanitizeModelOutput(LocalExpertSynthesizer.synthesize(request.localContext)),
                    backend = LlmBackend.LOCAL_EXPERT_ONLY, modelUsed = "pinglynx-offline-rules-v1", latencyMs = elapsed()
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
        val msgs = JsonArray().apply {
            add(msgObj("system", req.systemPrompt))
            req.messages.forEach { add(msgObj(it.role, it.content)) }
        }
        val body = JsonObject().apply {
            addProperty("model", model); addProperty("stream", false)
            add("options", JsonObject().apply {
                addProperty("temperature", config.temperature.coerceIn(0.0, 1.5))
                addProperty("num_predict", config.maxOutputTokens.coerceIn(64, 2_048))
            })
            add("messages", msgs)
        }.toString()
        val headers = apiKeyStore.loadKey(config.backend)?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
        return execute(config, endpoint, headers, body, model, elapsed) { json ->
            json.getAsJsonObject("message")?.get("content")?.asString
        }
    }

    private suspend fun callGemini(config: LlmProviderConfig, req: LlmCompletionRequest, elapsed: () -> Long): LlmCompletionResult {
        val key = apiKeyStore.loadKey(config.backend)
            ?: return LlmCompletionResult.Failure(config.backend, "Clé API Gemini absente du Keystore.")
        val model = config.model.ifBlank { "gemini-2.5-flash" }
        val endpoint = AiEndpointGuard.buildGeminiEndpoint(model)
            ?: return LlmCompletionResult.Failure(config.backend, "Nom de modèle Gemini invalide.")
        val contents = JsonArray().apply {
            req.messages.forEach { m ->
                val role = if (m.role == "assistant") "model" else "user"
                add(JsonObject().apply {
                    addProperty("role", role)
                    add("parts", JsonArray().apply { add(JsonObject().apply { addProperty("text", m.content) }) })
                })
            }
        }
        val body = JsonObject().apply {
            add("system_instruction", JsonObject().apply {
                add("parts", JsonArray().apply { add(JsonObject().apply { addProperty("text", req.systemPrompt) }) })
            })
            add("contents", contents)
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", config.temperature.coerceIn(0.0, 1.5))
                addProperty("maxOutputTokens", config.maxOutputTokens.coerceIn(64, 2_048))
            })
        }.toString()
        return execute(config, endpoint, mapOf("x-goog-api-key" to key), body, model, elapsed) { json ->
            json.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("content")?.getAsJsonArray("parts")
                ?.mapNotNull { it.asJsonObject?.get("text")?.asString }?.joinToString("")
        }
    }

    private suspend fun callOpenAiCompatible(config: LlmProviderConfig, req: LlmCompletionRequest, elapsed: () -> Long): LlmCompletionResult {
        val key = apiKeyStore.loadKey(config.backend)
            ?: return LlmCompletionResult.Failure(config.backend, "Clé API absente du Keystore.")
        val endpoint = AiEndpointGuard.validateOpenAiCompatibleUrl(config.baseUrl)
            ?: return LlmCompletionResult.Failure(config.backend, "URL refusée (HTTPS requis en public; pas de link-local).")
        val model = AiEndpointGuard.validateModelName(config.model.ifBlank { "gpt-4o-mini" })
            ?: return LlmCompletionResult.Failure(config.backend, "Nom de modèle invalide.")
        val msgs = JsonArray().apply {
            add(msgObj("system", req.systemPrompt))
            req.messages.forEach { add(msgObj(it.role, it.content)) }
        }
        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", config.temperature.coerceIn(0.0, 1.5))
            addProperty("max_tokens", config.maxOutputTokens.coerceIn(64, 2_048))
            add("messages", msgs)
        }.toString()
        return execute(config, endpoint, mapOf("Authorization" to "Bearer $key"), body, model, elapsed) { json ->
            json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject?.getAsJsonObject("message")?.get("content")?.asString
        }
    }

    private suspend fun execute(
        config: LlmProviderConfig, url: String, headers: Map<String, String>, body: String,
        model: String, elapsed: () -> Long, extract: (JsonObject) -> String?
    ): LlmCompletionResult = try {
        val resp = transport.postJson(url, headers, body, config.connectTimeoutMs, config.readTimeoutMs)
        if (resp.code !in 200..299) {
            LlmCompletionResult.Failure(config.backend, "Erreur HTTP ${resp.code} du fournisseur IA.", resp.code)
        } else {
            val text = runCatching { extract(JsonParser.parseString(resp.body).asJsonObject) }.getOrNull()
            if (text.isNullOrBlank()) LlmCompletionResult.Failure(config.backend, "Réponse IA vide ou invalide.")
            else LlmCompletionResult.Success(sanitizeModelOutput(text), config.backend, model, elapsed())
        }
    } catch (_: Exception) {
        LlmCompletionResult.Failure(config.backend, "Fournisseur IA inaccessible (réseau ou délai dépassé).")
    }

    private fun msgObj(role: String, content: String) = JsonObject().apply {
        addProperty("role", role); addProperty("content", content)
    }

    private fun sanitizeModelOutput(raw: String): String =
        raw.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]"), "").trim().take(8_000)
}

internal object LocalExpertSynthesizer {
    fun synthesize(ctx: LocalExpertContext?): String {
        if (ctx == null) return "Aucune donnée locale disponible pour générer le diagnostic."
        return buildString {
            val report = ctx.diagnoseReport
            if (report != null) {
                appendLine("**${report.story.headline}**")
                appendLine(report.story.narrative)
                appendLine()
                appendLine("Notes d'usage : " + report.usageGrades.joinToString(" · ") { "${it.category.labelFr}: ${it.grade.letter} (${it.score})" })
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
                }
            }
        }.trim()
    }
}
