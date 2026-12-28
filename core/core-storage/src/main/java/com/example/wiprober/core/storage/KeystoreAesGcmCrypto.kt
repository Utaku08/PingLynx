package com.example.wiprober.core.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Contract for hardware-backed secret encryption.
 * Encrypted payloads live strictly in app-private Keystore-protected stores and must NEVER be
 * written to JSON backups, exports, or diagnostic logs.
 */
interface SecretCryptoEngine {
    fun encrypt(alias: String, plaintext: String, aad: ByteArray? = null): AppResult<String>
    fun decrypt(alias: String, encodedPayload: String, aad: ByteArray? = null): AppResult<String>
    fun deleteKey(alias: String): AppResult<Unit>
    fun hasKey(alias: String): Boolean
}

/**
 * Android Keystore `AES-256-GCM` implementation (12-byte random IV + 128-bit auth tag, Base64 NO_WRAP).
 */
class KeystoreAesGcmCrypto : SecretCryptoEngine {

    override fun encrypt(alias: String, plaintext: String, aad: ByteArray?): AppResult<String> =
        runSafe(ErrorCode.SECURITY_EXCEPTION, recoverable = false) {
            require(alias.isNotBlank()) { "Keystore alias must not be blank" }
            val key = getOrCreateKey(alias)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        }

    override fun decrypt(alias: String, encodedPayload: String, aad: ByteArray?): AppResult<String> =
        runSafe(ErrorCode.SECURITY_EXCEPTION, recoverable = true) {
            require(alias.isNotBlank()) { "Keystore alias must not be blank" }
            val raw = Base64.decode(encodedPayload, Base64.NO_WRAP)
            require(raw.size > 13) { "Corrupted encrypted payload" }
            val ivLen = raw[0].toInt() and 0xFF
            require(ivLen in 12..16 && raw.size > 1 + ivLen) { "Invalid GCM IV length" }
            val key = getExistingKey(alias) ?: error("Missing Keystore key for alias")
            val spec = GCMParameterSpec(GCM_TAG_BITS, raw, 1, ivLen)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
            val plainBytes = cipher.doFinal(raw, 1 + ivLen, raw.size - 1 - ivLen)
            String(plainBytes, StandardCharsets.UTF_8)
        }

    override fun deleteKey(alias: String): AppResult<Unit> =
        runSafe(ErrorCode.IO_FAILURE, recoverable = true) {
            val ks = loadKeyStore()
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }

    override fun hasKey(alias: String): Boolean = runCatching {
        loadKeyStore().containsAlias(alias)
    }.getOrDefault(false)

    private fun getOrCreateKey(alias: String): SecretKey {
        getExistingKey(alias)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(KEY_SIZE_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun getExistingKey(alias: String): SecretKey? {
        val ks = loadKeyStore()
        return if (ks.containsAlias(alias)) ks.getKey(alias, null) as? SecretKey else null
    }

    private fun loadKeyStore(): KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_BITS = 128
    }
}
