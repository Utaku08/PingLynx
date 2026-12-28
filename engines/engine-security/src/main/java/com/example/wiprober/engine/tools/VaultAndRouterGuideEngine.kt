package com.example.wiprober.engine.tools

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wiprober.JsonModel
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import kotlin.math.log2
import kotlinx.coroutines.withContext

/** Stored Wi-Fi credential entry; [toString] always redacts password. */
@JsonModel
data class VaultWifiEntry(
    val id: String = UUID.randomUUID().toString(),
    val ssid: String,
    val security: String = "WPA2/WPA3",
    val password: String,
    val bssid: String = "",
    val locationNote: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    override fun toString(): String = "VaultWifiEntry(id=$id, ssid='$ssid', security='$security', password=***)"
}

/** Non-secret metadata projection safe for UI lists or exports. */
@JsonModel
data class VaultRedactedSummary(
    val id: String,
    val ssid: String,
    val security: String,
    val locationNote: String,
    val updatedAtMs: Long
)

/** Internal encrypted PIN salt/hash metadata stored strictly inside [VaultCipherBackend]. */
@JsonModel
internal data class VaultPinMeta(val s: String, val h: String)

interface VaultCipherBackend {
    fun saveEncrypted(key: String, plain: ByteArray)
    fun loadDecrypted(key: String): ByteArray?
    fun remove(key: String)
    fun hasKey(key: String): Boolean
}

class InMemoryVaultBackend : VaultCipherBackend {
    private val map = HashMap<String, ByteArray>()
    override fun saveEncrypted(key: String, plain: ByteArray) { map[key] = plain.copyOf() }
    override fun loadDecrypted(key: String): ByteArray? = map[key]?.copyOf()
    override fun remove(key: String) { map.remove(key)?.fill(0) }
    override fun hasKey(key: String): Boolean = map.containsKey(key)
}

/** Android Keystore AES-256-GCM backend for the PIN-locked Wi-Fi Password Vault. */
class AndroidKeystoreVaultBackend(context: Context) : VaultCipherBackend {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun saveEncrypted(key: String, plain: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, getOrCreateKey()) }
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        val packed = ByteArray(1 + iv.size + ct.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ct, 0, packed, 1 + iv.size, ct.size)
        prefs.edit().putString(key, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    override fun loadDecrypted(key: String): ByteArray? {
        val encoded = prefs.getString(key, null) ?: return null
        return runCatching {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size < 14) return null
            val ivLen = packed[0].toInt() and 0xFF
            if (ivLen !in 12..16 || 1 + ivLen >= packed.size) return null
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, packed.copyOfRange(1, 1 + ivLen)))
            }
            cipher.doFinal(packed.copyOfRange(1 + ivLen, packed.size))
        }.getOrNull()
    }

    override fun remove(key: String) { prefs.edit().remove(key).apply() }
    override fun hasKey(key: String): Boolean = prefs.contains(key)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
        }.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "pinglynx_wifi_vault_aes256_v1"
        const val PREFS_NAME = "pinglynx_wifi_vault_keystore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** PIN-locked Wi-Fi Password Vault using PBKDF2WithHmacSHA256 (120k) + AES-256-GCM storage. */
class WifiPasswordVault(
    private val backend: VaultCipherBackend,
    private val autoLockMs: Long = 180_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val gson = Gson()
    private val listType = object : TypeToken<List<VaultWifiEntry>>() {}.type
    private val rng = SecureRandom()
    @Volatile private var unlockedEntries: MutableList<VaultWifiEntry>? = null
    @Volatile private var lastActivityMs: Long = 0L
    private var failedAttempts = 0
    private var lockoutUntilMs = 0L

    fun isPinConfigured(): Boolean = backend.hasKey(KEY_PIN_META)

    fun isUnlocked(): Boolean {
        val list = unlockedEntries ?: return false
        if (clockMs() - lastActivityMs > autoLockMs) { lock(); return false }
        return list.size >= 0
    }

    fun remainingLockoutMs(): Long = (lockoutUntilMs - clockMs()).coerceAtLeast(0L)

    fun configurePin(pin: String): Boolean {
        if (!isValidPin(pin)) return false
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val hash = pbkdf2(pin, salt)
        val meta = VaultPinMeta(
            s = java.util.Base64.getEncoder().encodeToString(salt),
            h = java.util.Base64.getEncoder().encodeToString(hash)
        )
        val bytes = gson.toJson(meta).toByteArray(StandardCharsets.UTF_8)
        backend.saveEncrypted(KEY_PIN_META, bytes)
        bytes.fill(0); salt.fill(0); hash.fill(0)
        failedAttempts = 0; lockoutUntilMs = 0L
        return true
    }

    fun unlock(pin: String): Boolean {
        if (clockMs() < lockoutUntilMs || !isValidPin(pin)) return false
        val metaBytes = backend.loadDecrypted(KEY_PIN_META) ?: return false
        val ok = runCatching {
            val meta = gson.fromJson(String(metaBytes, StandardCharsets.UTF_8), VaultPinMeta::class.java)
            val salt = java.util.Base64.getDecoder().decode(meta.s)
            val expected = java.util.Base64.getDecoder().decode(meta.h)
            val actual = pbkdf2(pin, salt)
            MessageDigest.isEqual(expected, actual).also {
                actual.fill(0); expected.fill(0); salt.fill(0)
            }
        }.getOrDefault(false)
        metaBytes.fill(0)
        if (!ok) {
            failedAttempts++
            lockoutUntilMs = clockMs() + when {
                failedAttempts >= 8 -> 300_000L
                failedAttempts >= 5 -> 60_000L
                else -> 0L
            }
            return false
        }
        failedAttempts = 0; lockoutUntilMs = 0L
        unlockedEntries = loadEntriesLocked().toMutableList()
        lastActivityMs = clockMs()
        return true
    }

    fun lock() {
        unlockedEntries?.clear()
        unlockedEntries = null
        lastActivityMs = 0L
    }

    fun listEntries(): List<VaultWifiEntry>? {
        if (!isUnlocked()) return null
        lastActivityMs = clockMs()
        return unlockedEntries?.sortedBy { it.ssid.lowercase() }
    }

    fun upsertEntry(entry: VaultWifiEntry): Boolean {
        if (!isUnlocked()) return false
        val list = unlockedEntries ?: return false
        list.removeAll { it.id == entry.id }
        list.add(entry.copy(updatedAtMs = clockMs()))
        persistEntries(list)
        lastActivityMs = clockMs()
        return true
    }

    fun deleteEntry(id: String): Boolean {
        if (!isUnlocked()) return false
        val list = unlockedEntries ?: return false
        val removed = list.removeAll { it.id == id }
        if (removed) persistEntries(list)
        lastActivityMs = clockMs()
        return removed
    }

    /** Returns metadata ONLY — never exports passwords. */
    fun exportRedactedSummaries(): List<VaultRedactedSummary> =
        (unlockedEntries ?: emptyList()).map { VaultRedactedSummary(it.id, it.ssid, it.security, it.locationNote, it.updatedAtMs) }

    private fun loadEntriesLocked(): List<VaultWifiEntry> {
        val bytes = backend.loadDecrypted(KEY_ENTRIES) ?: return emptyList()
        return runCatching<List<VaultWifiEntry>> {
            gson.fromJson(String(bytes, StandardCharsets.UTF_8), listType) ?: emptyList()
        }.getOrDefault(emptyList()).also { bytes.fill(0) }
    }

    private fun persistEntries(entries: List<VaultWifiEntry>) {
        val bytes = gson.toJson(entries).toByteArray(StandardCharsets.UTF_8)
        backend.saveEncrypted(KEY_ENTRIES, bytes); bytes.fill(0)
    }

    private fun pbkdf2(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    companion object {
        private const val KEY_PIN_META = "vault_pin_meta_v1"
        private const val KEY_ENTRIES = "vault_wifi_entries_v1"
        private const val PBKDF2_ITERATIONS = 120_000
        fun isValidPin(pin: String): Boolean = pin.length in 4..12 && pin.all { it.isDigit() }
    }
}

/** SecureRandom WPA2/WPA3 password and passphrase generator with Shannon entropy estimate. */
object WifiPasswordGenerator {
    private val rng = SecureRandom()
    private const val LOWER = "abcdefghijkmnopqrstuvwxyz"
    private const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val DIGITS = "23456789"
    private const val SYMBOLS = "!@#$%^&*-_=+?"
    private val WORDS = listOf(
        "lynx", "pulse", "fiber", "beacon", "prism", "node", "signal", "atlas",
        "cipher", "orbit", "ridge", "vector", "comet", "crest", "mesh", "turbo",
        "zenith", "cobalt", "matrix", "quartz", "nexus", "delta", "radar", "solar"
    )

    fun generatePassword(length: Int = 20, includeSymbols: Boolean = true): String {
        val n = length.coerceIn(8, 63)
        val pools = buildList { add(LOWER); add(UPPER); add(DIGITS); if (includeSymbols) add(SYMBOLS) }
        val chars = ArrayList<Char>(n)
        for (p in pools) chars.add(p[rng.nextInt(p.length)])
        val all = pools.joinToString("")
        while (chars.size < n) chars.add(all[rng.nextInt(all.length)])
        for (i in chars.lastIndex downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = chars[i]; chars[i] = chars[j]; chars[j] = tmp
        }
        return chars.joinToString("")
    }

    fun generatePassphrase(words: Int = 4, separator: String = "-"): String {
        val count = words.coerceIn(3, 8)
        return (1..count).joinToString(separator) { WORDS[rng.nextInt(WORDS.size)] } + separator + (10 + rng.nextInt(90))
    }

    fun estimateEntropyBits(password: String): Double {
        if (password.isEmpty()) return 0.0
        var pool = 0
        if (password.any { it.isLowerCase() }) pool += 26
        if (password.any { it.isUpperCase() }) pool += 26
        if (password.any { it.isDigit() }) pool += 10
        if (password.any { !it.isLetterOrDigit() }) pool += 32
        return if (pool == 0) 0.0 else password.length * log2(pool.toDouble())
    }
}

data class IpGeoInfo(
    val ip: String, val country: String = "", val countryCode: String = "", val region: String = "",
    val city: String = "", val isp: String = "", val asn: String = "",
    val latitude: Double? = null, val longitude: Double? = null, val error: String? = null
)

fun interface IpGeoHttpTransport {
    suspend fun getJson(url: String, timeoutMs: Int): String?
}

/** Optional opt-in HTTPS IP geolocation client with SSRF guard rejecting non-public IPs. */
class IpGeolocationClient(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val transport: IpGeoHttpTransport = DefaultIpGeoTransport(dispatchers)
) {
    suspend fun lookup(ip: String?, userOptIn: Boolean, timeoutMs: Int = 5_000): IpGeoInfo {
        if (!userOptIn) return IpGeoInfo(ip.orEmpty(), error = "Online lookup requires user opt-in")
        val target = ip?.trim().orEmpty()
        if (target.isNotEmpty() && !isPublicRoutableIp(target)) {
            return IpGeoInfo(target, error = "Refusing lookup for non-public IP address")
        }
        val endpoint = if (target.isEmpty()) "https://ipwho.is/" else "https://ipwho.is/$target"
        val raw = transport.getJson(endpoint, timeoutMs.coerceIn(1_000, 10_000))
            ?: return IpGeoInfo(target, error = "Geolocation request failed")
        return parseResponse(target, raw)
    }

    companion object {
        fun isPublicRoutableIp(raw: String): Boolean = runCatching {
            val addr = InetAddress.getByName(raw.trim())
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress) return false
            when (addr) {
                is Inet4Address -> {
                    val b0 = addr.address[0].toInt() and 0xFF
                    val b1 = addr.address[1].toInt() and 0xFF
                    !(b0 == 10 || b0 == 127 || b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 169 && b1 == 254) || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168))
                }
                is Inet6Address -> (addr.address[0].toInt() and 0xFE) != 0xFC
                else -> false
            }
        }.getOrDefault(false)

        internal fun parseResponse(fallbackIp: String, rawJson: String): IpGeoInfo = runCatching {
            val obj = JsonParser.parseString(rawJson).asJsonObject
            if (obj.has("success") && !obj.get("success").asBoolean) {
                return IpGeoInfo(fallbackIp, error = obj.get("message")?.asString ?: "Lookup failed")
            }
            val conn = obj.getAsJsonObject("connection")
            IpGeoInfo(
                ip = obj.get("ip")?.asString ?: fallbackIp,
                country = obj.get("country")?.asString.orEmpty(),
                countryCode = obj.get("country_code")?.asString.orEmpty(),
                region = obj.get("region")?.asString.orEmpty(),
                city = obj.get("city")?.asString.orEmpty(),
                isp = conn?.get("isp")?.asString.orEmpty(),
                asn = conn?.get("asn")?.asString.orEmpty(),
                latitude = obj.get("latitude")?.takeIf { !it.isJsonNull }?.asDouble,
                longitude = obj.get("longitude")?.takeIf { !it.isJsonNull }?.asDouble
            )
        }.getOrElse { IpGeoInfo(fallbackIp, error = "Invalid JSON response") }
    }
}

private class DefaultIpGeoTransport(private val dispatchers: DispatcherProvider) : IpGeoHttpTransport {
    override suspend fun getJson(url: String, timeoutMs: Int): String? = withContext(dispatchers.io) {
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = timeoutMs; readTimeout = timeoutMs
                instanceFollowRedirects = false; useCaches = false
                setRequestProperty("User-Agent", "PingLynx/4.0")
            }
            val code = conn.responseCode
            val text = if (code in 200..299) {
                conn.inputStream.use { input ->
                    val buf = ByteArray(16_384)
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    String(buf, 0, total, StandardCharsets.UTF_8)
                }
            } else null
            conn.disconnect()
            text
        }.getOrNull()
    }
}
