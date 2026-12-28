package com.example.wiprober.engine.integrations

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wiprober.JsonModel
import com.google.gson.Gson
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

enum class UnifiApiStyle { AUTO, UNIFI_OS, LEGACY_8443 }

/** Non-secret UniFi controller metadata. Credentials live ONLY in [UnifiCredentialStore]. */
data class UnifiConnectionProfile(
    val id: String = "default", val host: String, val port: Int = 443, val site: String = "default",
    val apiStyle: UnifiApiStyle = UnifiApiStyle.AUTO, val trustedCertSha256: String? = null,
    val snmpFallbackEnabled: Boolean = true, val snmpPort: Int = 161,
    val connectTimeoutMs: Int = 3_000, val readTimeoutMs: Int = 4_000
) {
    init {
        require(port in 1..65535 && snmpPort in 1..65535) { "Invalid port" }
        require(site.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid UniFi site slug" }
    }
}

/** Secret UniFi/SNMP credentials — Keystore ONLY, never logged or exported. */
@JsonModel
data class UnifiCredentials(
    val apiKey: String = "", val username: String = "", val password: String = "", val snmpCommunity: String = "public"
) {
    fun hasApiAuth(): Boolean = apiKey.isNotBlank() || (username.isNotBlank() && password.isNotBlank())
    override fun toString(): String = "UnifiCredentials(redacted)"
}

data class UntrustedCertInfo(
    val host: String, val port: Int, val sha256Fingerprint: String,
    val subject: String, val issuer: String, val notBeforeMs: Long, val notAfterMs: Long
)

sealed interface UnifiEnrichmentOutcome {
    data class Success(val byBssid: Map<String, UnifiApEnrichment>, val source: EnrichmentSource, val warnings: List<String> = emptyList()) : UnifiEnrichmentOutcome
    data class UntrustedCertificate(val cert: UntrustedCertInfo) : UnifiEnrichmentOutcome
    data class Failure(val reason: String) : UnifiEnrichmentOutcome
}

interface UnifiCredentialStore {
    fun save(profileId: String, credentials: UnifiCredentials)
    fun load(profileId: String): UnifiCredentials?
    fun delete(profileId: String)
}

class InMemoryUnifiCredentialStore : UnifiCredentialStore {
    private val map = LinkedHashMap<String, UnifiCredentials>()
    @Synchronized override fun save(profileId: String, credentials: UnifiCredentials) { map[profileId] = credentials }
    @Synchronized override fun load(profileId: String): UnifiCredentials? = map[profileId]
    @Synchronized override fun delete(profileId: String) { map.remove(profileId) }
}

/** Stores UniFi/SNMP credentials strictly encrypted with Android Keystore AES-256-GCM. */
class AndroidKeystoreUnifiCredentialStore(context: Context) : UnifiCredentialStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    override fun save(profileId: String, credentials: UnifiCredentials) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, getOrCreateKey()) }
        val iv = cipher.iv
        val plaintext = gson.toJson(credentials).toByteArray(StandardCharsets.UTF_8)
        val ct = cipher.doFinal(plaintext); plaintext.fill(0)
        val packed = ByteArray(1 + iv.size + ct.size).also {
            it[0] = iv.size.toByte(); System.arraycopy(iv, 0, it, 1, iv.size); System.arraycopy(ct, 0, it, 1 + iv.size, ct.size)
        }
        prefs.edit().putString(sanitizeKey(profileId), Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    override fun load(profileId: String): UnifiCredentials? {
        val encoded = prefs.getString(sanitizeKey(profileId), null) ?: return null
        return runCatching {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size < 14) return null
            val ivLen = packed[0].toInt() and 0xFF
            if (ivLen !in 12..16 || 1 + ivLen >= packed.size) return null
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, packed.copyOfRange(1, 1 + ivLen)))
            }
            val plain = cipher.doFinal(packed.copyOfRange(1 + ivLen, packed.size))
            val json = String(plain, StandardCharsets.UTF_8); plain.fill(0)
            gson.fromJson(json, UnifiCredentials::class.java)
        }.getOrNull()
    }

    override fun delete(profileId: String) { prefs.edit().remove(sanitizeKey(profileId)).apply() }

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

    private fun sanitizeKey(id: String): String = "u_" + id.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifEmpty { "default" }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"; const val KEY_ALIAS = "pinglynx_unifi_vault_v1"
        const val PREFS_NAME = "pinglynx_unifi_keystore_vault"; const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** Strict LAN-only SSRF guard: allows RFC 1918 IPv4 and IPv6 ULA only. */
object LanHostGuard {
    fun validateLanHost(host: String): InetAddress? {
        val h = host.trim()
        if (h.isEmpty() || h.length > 253 || h.contains("://") || h.any { it.isWhitespace() || it == '/' || it == '@' || it == '?' || it == '#' }) return null
        val addrs = try { InetAddress.getAllByName(h) } catch (_: Exception) { return null }
        if (addrs.isEmpty() || addrs.any { !isPrivateLanAddress(it) }) return null
        return addrs.first()
    }

    fun isPrivateLanAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) return false
        val b = addr.address
        return when (addr) {
            is Inet4Address -> {
                val a0 = b[0].toInt() and 0xFF; val a1 = b[1].toInt() and 0xFF
                a0 == 10 || (a0 == 172 && a1 in 16..31) || (a0 == 192 && a1 == 168)
            }
            is Inet6Address -> (b[0].toInt() and 0xFE) == 0xFC
            else -> false
        }
    }
}

internal class UntrustedCertException(val certInfo: UntrustedCertInfo, cause: Throwable? = null) :
    CertificateException("Untrusted LAN certificate: ${certInfo.sha256Fingerprint}", cause)

/** Explicit SHA-256 leaf fingerprint pinning for self-signed LAN TLS controllers (fail-closed). */
object UnifiTlsSupport {
    fun normalizeSha256(raw: String): String? {
        val hex = raw.replace(":", "").replace(" ", "").trim().uppercase(Locale.ROOT)
        if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return hex.chunked(2).joinToString(":")
    }

    fun sha256Bytes(hexNormalized: String): ByteArray? {
        val clean = hexNormalized.replace(":", ""); if (clean.length != 64) return null
        return ByteArray(32) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun certSha256Bytes(cert: X509Certificate): ByteArray = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
    fun certSha256Hex(cert: X509Certificate): String = certSha256Bytes(cert).joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    fun toCertInfo(host: String, port: Int, cert: X509Certificate) = UntrustedCertInfo(
        host, port, certSha256Hex(cert), cert.subjectX500Principal.name, cert.issuerX500Principal.name, cert.notBefore.time, cert.notAfter.time
    )

    fun probeCertificateFingerprint(host: String, port: Int, timeoutMs: Int = 3_000): Result<UntrustedCertInfo> = runCatching {
        val resolved = LanHostGuard.validateLanHost(host) ?: throw SecurityException("Host refused (RFC1918/ULA LAN only): $host")
        var captured: X509Certificate? = null
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) { captured = chain?.firstOrNull() }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val ctx = SSLContext.getInstance("TLS").apply { init(null, tm, SecureRandom()) }
        (ctx.socketFactory.createSocket(resolved, port) as SSLSocket).use { ssl ->
            ssl.soTimeout = timeoutMs.coerceIn(500, 5_000); ssl.startHandshake()
            val leaf = captured ?: (ssl.session.peerCertificates.firstOrNull() as? X509Certificate) ?: throw IOException("No peer cert")
            toCertInfo(host, port, leaf)
        }
    }

    internal fun buildPinnedTls(host: String, port: Int, trustedSha256: String?): Pair<SSLContext, HostnameVerifier> {
        val pinnedBytes = trustedSha256?.let(::normalizeSha256)?.let(::sha256Bytes)
        val sysTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        val customTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = sysTm.checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("Empty certificate chain")
                try { sysTm.checkServerTrusted(chain, authType) } catch (ce: CertificateException) {
                    if (pinnedBytes != null && runCatching { leaf.checkValidity() }.isSuccess &&
                        MessageDigest.isEqual(certSha256Bytes(leaf), pinnedBytes)) return
                    throw UntrustedCertException(toCertInfo(host, port, leaf), ce)
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = sysTm.acceptedIssuers
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(customTm), SecureRandom()) }
        val defaultHv = HttpsURLConnection.getDefaultHostnameVerifier()
        val hv = HostnameVerifier { h, session ->
            if (defaultHv.verify(h, session)) return@HostnameVerifier true
            val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull() ?: return@HostnameVerifier false
            pinnedBytes != null && MessageDigest.isEqual(certSha256Bytes(leaf), pinnedBytes)
        }
        return ctx to hv
    }
}
