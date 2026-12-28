package com.example.wiprober.engine.ai

import android.content.Context
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.storage.KeystoreAesGcmCrypto
import com.example.wiprober.core.storage.SecretCryptoEngine
import java.nio.charset.StandardCharsets

/** Keystore-only API key store contract (zero export/dump API, zero plaintext persistence). */
interface AiApiKeyStore {
    fun saveKey(backend: LlmBackend, apiKey: String)
    fun loadKey(backend: LlmBackend): String?
    fun deleteKey(backend: LlmBackend)
    fun hasKey(backend: LlmBackend): Boolean

    fun saveKeySafe(backend: LlmBackend, apiKey: String): AppResult<Unit> =
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY) {
            AppResult.Failure(ErrorCode.INVALID_INPUT, "Le mode local n'utilise pas de clé API.")
        } else if (apiKey.isBlank()) {
            AppResult.Failure(ErrorCode.INVALID_INPUT, "La clé API ne peut pas être vide.")
        } else {
            runCatching { saveKey(backend, apiKey) }.fold(
                onSuccess = { AppResult.Success(Unit) },
                onFailure = { AppResult.Failure(ErrorCode.SECURITY_EXCEPTION, it.message ?: "Keystore error", it) }
            )
        }
}

class InMemoryAiApiKeyStore : AiApiKeyStore {
    private val map = LinkedHashMap<LlmBackend, String>()

    @Synchronized
    override fun saveKey(backend: LlmBackend, apiKey: String) {
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY || apiKey.isBlank()) return
        map[backend] = apiKey.trim()
    }

    @Synchronized
    override fun loadKey(backend: LlmBackend): String? = map[backend]

    @Synchronized
    override fun deleteKey(backend: LlmBackend) {
        map.remove(backend)
    }

    @Synchronized
    override fun hasKey(backend: LlmBackend): Boolean = !map[backend].isNullOrBlank()

    override fun toString(): String = "InMemoryAiApiKeyStore(redacted)"
}

/**
 * Stores AI BYOK keys encrypted exclusively via `:core:core-storage`'s [KeystoreAesGcmCrypto]
 * (`AES-256-GCM`, Keystore alias [KEY_ALIAS], AAD bound to backend enum name).
 */
class AndroidKeystoreAiApiKeyStore(
    context: Context,
    private val crypto: SecretCryptoEngine = KeystoreAesGcmCrypto()
) : AiApiKeyStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun saveKey(backend: LlmBackend, apiKey: String) {
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY || apiKey.isBlank()) return
        when (val enc = crypto.encrypt(KEY_ALIAS, apiKey.trim(), aadFor(backend))) {
            is AppResult.Success -> prefs.edit().putString(keyName(backend), enc.value).apply()
            is AppResult.Failure -> throw SecurityException(enc.message, enc.cause)
        }
    }

    override fun loadKey(backend: LlmBackend): String? {
        if (backend == LlmBackend.LOCAL_EXPERT_ONLY) return null
        val encoded = prefs.getString(keyName(backend), null) ?: return null
        return when (val dec = crypto.decrypt(KEY_ALIAS, encoded, aadFor(backend))) {
            is AppResult.Success -> dec.value.takeIf { it.isNotBlank() }
            is AppResult.Failure -> null
        }
    }

    override fun deleteKey(backend: LlmBackend) {
        prefs.edit().remove(keyName(backend)).apply()
    }

    override fun hasKey(backend: LlmBackend): Boolean =
        backend != LlmBackend.LOCAL_EXPERT_ONLY && !prefs.getString(keyName(backend), null).isNullOrBlank()

    override fun toString(): String = "AndroidKeystoreAiApiKeyStore(redacted)"

    private fun keyName(backend: LlmBackend): String = "ai_key_${backend.name.lowercase()}"
    private fun aadFor(backend: LlmBackend): ByteArray = backend.name.toByteArray(StandardCharsets.UTF_8)

    private companion object {
        const val KEY_ALIAS = "pinglynx_ai_apikey_vault_v1"
        const val PREFS_NAME = "pinglynx_ai_keystore_vault_v2"
    }
}
