package com.example.wiprober.engine.tools

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wiprober.JsonModel
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class TerminalProtocol { SSH, TELNET }
enum class SshAuthMode { PASSWORD, PRIVATE_KEY, NONE }
enum class HostKeyStatus { MATCHED, UNKNOWN_NEW, CHANGED_MISMATCH }
enum class HostKeyDecision { ACCEPT_ONCE, TRUST_AND_SAVE, REJECT }
enum class TerminalSessionState { IDLE, CONNECTING, CONNECTED, DISCONNECTED, ERROR }

data class HostKeyChallenge(
    val host: String, val port: Int, val keyType: String,
    val sha256Fingerprint: String, val previousFingerprint: String?, val status: HostKeyStatus
)

@JsonModel
data class SshProfileMeta(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val protocol: TerminalProtocol = TerminalProtocol.SSH,
    val host: String,
    val port: Int = if (protocol == TerminalProtocol.SSH) 22 else 23,
    val username: String = "",
    val authMode: SshAuthMode = SshAuthMode.PASSWORD,
    val createdAtMs: Long = System.currentTimeMillis()
)

/** Sensitive profile credentials; [toString] always redacts secret fields. */
@JsonModel
data class SshProfileSecret(
    val password: String = "", val privateKeyPem: String = "", val passphrase: String = ""
) {
    override fun toString(): String = "SshProfileSecret(redacted)"
}

data class SshConnectRequest(
    val protocol: TerminalProtocol = TerminalProtocol.SSH,
    val host: String,
    val port: Int = if (protocol == TerminalProtocol.SSH) 22 else 23,
    val username: String = "",
    val authMode: SshAuthMode = SshAuthMode.PASSWORD,
    val secret: SshProfileSecret = SshProfileSecret(),
    val connectTimeoutMs: Int = 5_000,
    val termType: String = "vt100"
) {
    override fun toString(): String =
        "SshConnectRequest(protocol=$protocol, host=$host, port=$port, username=$username, authMode=$authMode, secret=redacted)"
}

fun interface HostKeyVerifier {
    fun onVerify(challenge: HostKeyChallenge): HostKeyDecision
}

/** Validates host, port, and username before any SSH/Telnet socket attempt. */
object SshHostValidator {
    private val HOST_REGEX = Regex("^[A-Za-z0-9._:\\[\\]-]{1,253}$")

    fun validate(host: String, port: Int, username: String = ""): String? {
        val h = host.trim()
        if (h.isEmpty() || h.startsWith("-") || !HOST_REGEX.matches(h)) return "Invalid host"
        if (port !in 1..65535) return "Port must be 1..65535"
        if (username.length > 64 || username.any { it.code < 0x20 || it.code == 0x7F }) return "Invalid username"
        return null
    }
}

/** Computes canonical OpenSSH-style `SHA256:<base64>` host-key fingerprints. */
object SshFingerprintUtil {
    fun sha256(keyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
        val b64 = java.util.Base64.getEncoder().withoutPadding().encodeToString(digest)
        return "SHA256:$b64"
    }

    fun hostKeyId(host: String, port: Int): String = "${host.trim().lowercase()}:$port"
}

interface KnownHostStore {
    fun getFingerprint(host: String, port: Int): String?
    fun saveFingerprint(host: String, port: Int, sha256: String)
    fun removeFingerprint(host: String, port: Int)
    fun all(): Map<String, String>
}

class InMemoryKnownHostStore : KnownHostStore {
    private val map = LinkedHashMap<String, String>()
    @Synchronized override fun getFingerprint(host: String, port: Int): String? = map[SshFingerprintUtil.hostKeyId(host, port)]
    @Synchronized override fun saveFingerprint(host: String, port: Int, sha256: String) {
        map[SshFingerprintUtil.hostKeyId(host, port)] = sha256
    }
    @Synchronized override fun removeFingerprint(host: String, port: Int) {
        map.remove(SshFingerprintUtil.hostKeyId(host, port))
    }
    @Synchronized override fun all(): Map<String, String> = map.toMap()
}

class SharedPreferencesKnownHostStore(context: Context) : KnownHostStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    override fun getFingerprint(host: String, port: Int): String? = prefs.getString(SshFingerprintUtil.hostKeyId(host, port), null)
    override fun saveFingerprint(host: String, port: Int, sha256: String) {
        prefs.edit().putString(SshFingerprintUtil.hostKeyId(host, port), sha256).apply()
    }
    override fun removeFingerprint(host: String, port: Int) {
        prefs.edit().remove(SshFingerprintUtil.hostKeyId(host, port)).apply()
    }
    override fun all(): Map<String, String> = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
    private companion object { const val PREFS_NAME = "pinglynx_ssh_known_hosts" }
}

/** Keystore-encrypted SSH/Telnet profile store (no bulk secret export API). */
interface SshProfileStore {
    fun saveProfile(meta: SshProfileMeta, secret: SshProfileSecret)
    fun listProfiles(): List<SshProfileMeta>
    fun loadSecret(profileId: String): SshProfileSecret?
    fun deleteProfile(profileId: String)
}

class InMemorySshProfileStore : SshProfileStore {
    private val metas = LinkedHashMap<String, SshProfileMeta>()
    private val secrets = HashMap<String, SshProfileSecret>()
    @Synchronized override fun saveProfile(meta: SshProfileMeta, secret: SshProfileSecret) {
        metas[meta.id] = meta; secrets[meta.id] = secret
    }
    @Synchronized override fun listProfiles(): List<SshProfileMeta> = metas.values.sortedBy { it.label.lowercase() }
    @Synchronized override fun loadSecret(profileId: String): SshProfileSecret? = secrets[profileId]
    @Synchronized override fun deleteProfile(profileId: String) { metas.remove(profileId); secrets.remove(profileId) }
    override fun toString(): String = "InMemorySshProfileStore(redacted)"
}

/** Stores SSH/Telnet credentials encrypted with Android Keystore AES-256-GCM (randomized IV). */
class AndroidKeystoreSshProfileStore(context: Context) : SshProfileStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val metaListType = object : TypeToken<List<SshProfileMeta>>() {}.type

    override fun saveProfile(meta: SshProfileMeta, secret: SshProfileSecret) {
        val current = listProfiles().filterNot { it.id == meta.id } + meta
        val secretJson = gson.toJson(secret).toByteArray(StandardCharsets.UTF_8)
        val encrypted = encrypt(secretJson)
        secretJson.fill(0)
        prefs.edit().putString(KEY_META, gson.toJson(current)).putString(secretKey(meta.id), encrypted).apply()
    }

    override fun listProfiles(): List<SshProfileMeta> {
        val raw = prefs.getString(KEY_META, null) ?: return emptyList()
        return runCatching<List<SshProfileMeta>> { gson.fromJson(raw, metaListType) ?: emptyList() }.getOrDefault(emptyList())
    }

    override fun loadSecret(profileId: String): SshProfileSecret? {
        val encoded = prefs.getString(secretKey(profileId), null) ?: return null
        return runCatching {
            val plain = decrypt(encoded) ?: return null
            val secret = gson.fromJson(String(plain, StandardCharsets.UTF_8), SshProfileSecret::class.java)
            plain.fill(0)
            secret
        }.getOrNull()
    }

    override fun deleteProfile(profileId: String) {
        val current = listProfiles().filterNot { it.id == profileId }
        prefs.edit().putString(KEY_META, gson.toJson(current)).remove(secretKey(profileId)).apply()
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, getOrCreateKey()) }
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        val packed = ByteArray(1 + iv.size + ct.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ct, 0, packed, 1 + iv.size, ct.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): ByteArray? {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        if (packed.size < 14) return null
        val ivLen = packed[0].toInt() and 0xFF
        if (ivLen !in 12..16 || 1 + ivLen >= packed.size) return null
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, packed.copyOfRange(1, 1 + ivLen)))
        }
        return cipher.doFinal(packed.copyOfRange(1 + ivLen, packed.size))
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setRandomizedEncryptionRequired(true).build()
            )
        }.generateKey()
    }

    private fun secretKey(id: String): String = "ssh_sec_$id"

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "pinglynx_ssh_profile_key_v1"
        const val PREFS_NAME = "pinglynx_ssh_keystore_vault"
        const val KEY_META = "ssh_profiles_meta_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** RFC 854 Telnet IAC filter that strips negotiation/subnegotiation and refuses all options. */
object TelnetIacCodec {
    private const val IAC = 0xFF; private const val DONT = 0xFE; private const val DO = 0xFD
    private const val WONT = 0xFC; private const val WILL = 0xFB; private const val SB = 0xFA; private const val SE = 0xF0

    data class ProcessedChunk(val cleanBytes: ByteArray, val replyBytes: ByteArray)

    fun processIncoming(data: ByteArray, length: Int = data.size): ProcessedChunk {
        val limit = minOf(length, data.size)
        val text = ByteArrayOutputStream(limit)
        val replies = ByteArrayOutputStream(16)
        var i = 0
        while (i < limit) {
            val b = data[i].toInt() and 0xFF
            if (b != IAC) { text.write(b); i++; continue }
            if (i + 1 >= limit) break
            val cmd = data[i + 1].toInt() and 0xFF
            when (cmd) {
                IAC -> { text.write(IAC); i += 2 }
                DO -> {
                    if (i + 2 < limit) { replies.write(IAC); replies.write(WONT); replies.write(data[i + 2].toInt() and 0xFF) }
                    i += 3
                }
                WILL -> {
                    if (i + 2 < limit) { replies.write(IAC); replies.write(DONT); replies.write(data[i + 2].toInt() and 0xFF) }
                    i += 3
                }
                DONT, WONT -> i += 3
                SB -> {
                    var j = i + 2
                    while (j + 1 < limit) {
                        if ((data[j].toInt() and 0xFF) == IAC && (data[j + 1].toInt() and 0xFF) == SE) { j += 2; break }
                        j++
                    }
                    i = if (j >= limit) limit else j
                }
                else -> i += 2
            }
        }
        return ProcessedChunk(text.toByteArray(), replies.toByteArray())
    }
}
