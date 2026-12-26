package com.example.wiprober.engine.integrations

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wiprober.WifiRadioModel
import com.example.wiprober.engine.network.LanProtocolCodecs
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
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
enum class EnrichmentSource { UNIFI_API, SNMP_FALLBACK }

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

data class UnifiApEnrichment(
    val bssid: String, val apName: String, val apModel: String = "", val apMac: String = "",
    val apIp: String = "", val ssid: String = "", val switchName: String = "", val switchMac: String = "",
    val uplinkPort: Int? = null, val poeWatts: Double? = null, val vapClientCount: Int? = null,
    val apTotalClients: Int? = null, val source: EnrichmentSource = EnrichmentSource.UNIFI_API
)

sealed interface UnifiEnrichmentOutcome {
    data class Success(val byBssid: Map<String, UnifiApEnrichment>, val source: EnrichmentSource, val warnings: List<String> = emptyList()) : UnifiEnrichmentOutcome
    data class UntrustedCertificate(val cert: UntrustedCertInfo) : UnifiEnrichmentOutcome
    data class Failure(val reason: String) : UnifiEnrichmentOutcome
}

/** Keystore-only secret storage contract (no export/serialization API). */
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
            ssl.soTimeout = timeoutMs.coerceIn(500, 10_000); ssl.startHandshake()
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

/** Pure JVM-testable UniFi `stat/device` JSON and SNMP v2c BER fallback parsers. */
object UnifiPayloadParser {
    val OID_SYS_DESCR = intArrayOf(1, 3, 6, 1, 2, 1, 1, 1, 0)
    val OID_SYS_NAME = intArrayOf(1, 3, 6, 1, 2, 1, 1, 5, 0)
    val OID_IF_PHYS_ADDR = intArrayOf(1, 3, 6, 1, 2, 1, 2, 2, 1, 6, 1)
    val OID_UBNT_MODEL = intArrayOf(1, 3, 6, 1, 4, 1, 41112, 1, 6, 3, 3, 0)
    val OID_UBNT_VAP_CLIENTS = intArrayOf(1, 3, 6, 1, 4, 1, 41112, 1, 6, 1, 2, 1, 8, 1)
    val OID_POE_POWER_MW = intArrayOf(1, 3, 6, 1, 2, 1, 105, 1, 3, 1, 1, 4, 1)
    val SNMP_OIDS: List<IntArray> = listOf(OID_SYS_NAME, OID_SYS_DESCR, OID_IF_PHYS_ADDR, OID_UBNT_MODEL, OID_UBNT_VAP_CLIENTS, OID_POE_POWER_MW)

    private data class SwitchIndex(val name: String, val poeByPort: Map<Int, Double>)

    fun parseStatDeviceJson(json: String): Map<String, UnifiApEnrichment> {
        val data = runCatching { JsonParser.parseString(json).asJsonObject.getAsJsonArray("data") }.getOrNull() ?: return emptyMap()
        val switches = HashMap<String, SwitchIndex>()
        for (el in data) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val pt = obj.getAsJsonArray("port_table")
            if (obj.str("type").lowercase(Locale.ROOT) == "usw" || pt != null) {
                val mac = WifiRadioModel.normalizeBssid(obj.str("mac")) ?: continue
                val poeMap = HashMap<Int, Double>()
                pt?.forEach { pe -> pe.takeIf { it.isJsonObject }?.asJsonObject?.let { p -> p.int("port_idx")?.let { i -> p.dbl("poe_power")?.let { poeMap[i] = it } } } }
                switches[mac] = SwitchIndex(obj.str("name").ifBlank { obj.str("hostname") }, poeMap)
            }
        }
        val out = LinkedHashMap<String, UnifiApEnrichment>()
        for (el in data) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val vt = obj.getAsJsonArray("vap_table")
            if (obj.str("type").lowercase(Locale.ROOT) != "uap" && vt == null) continue
            val apName = obj.str("name").ifBlank { obj.str("hostname") }.ifBlank { "UniFi-AP" }
            val apMac = WifiRadioModel.normalizeBssid(obj.str("mac")).orEmpty()
            val uplink = obj.getAsJsonObject("uplink") ?: obj.getAsJsonObject("last_uplink")
            val swMac = WifiRadioModel.normalizeBssid(uplink?.str("uplink_mac").orEmpty()).orEmpty()
            val upPort = uplink?.int("uplink_remote_port")
            val sw = switches[swMac]
            val swName = uplink?.str("uplink_device_name")?.ifBlank { null } ?: sw?.name.orEmpty()
            val poeW = upPort?.let { sw?.poeByPort?.get(it) } ?: uplink?.dbl("poe_power")
            val apModel = obj.str("model"); val apIp = obj.str("ip"); val totSta = obj.int("num_sta")
            if (vt != null && vt.size() > 0) {
                for (ve in vt) {
                    val v = ve.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val bssid = WifiRadioModel.normalizeBssid(v.str("bssid")) ?: continue
                    out[bssid] = UnifiApEnrichment(bssid, apName, apModel, apMac, apIp, v.str("essid"), swName, swMac, upPort, poeW, v.int("num_sta"), totSta, EnrichmentSource.UNIFI_API)
                }
            } else if (apMac.isNotEmpty()) {
                out[apMac] = UnifiApEnrichment(apMac, apName, apModel, apMac, apIp, "", swName, swMac, upPort, poeW, null, totSta, EnrichmentSource.UNIFI_API)
            }
        }
        return out
    }

    fun parseSnmpDeviceResponse(data: ByteArray, length: Int, hostIp: String): UnifiApEnrichment? {
        val end = minOf(length, data.size)
        val msg = readTlv(data, 0, end)?.takeIf { it.tag == 0x30 } ?: return null
        val ver = readTlv(data, msg.vs, msg.ve) ?: return null
        val comm = readTlv(data, ver.ve, msg.ve) ?: return null
        val pdu = readTlv(data, comm.ve, msg.ve)?.takeIf { it.tag == 0xA2 } ?: return null
        val reqId = readTlv(data, pdu.vs, pdu.ve) ?: return null
        val errStat = readTlv(data, reqId.ve, pdu.ve) ?: return null
        if (readBerInt(data, errStat) != 0) return null
        val errIdx = readTlv(data, errStat.ve, pdu.ve) ?: return null
        val vbList = readTlv(data, errIdx.ve, pdu.ve)?.takeIf { it.tag == 0x30 } ?: return null
        var sysName = ""; var model = ""; var mac = ""; var clients: Int? = null; var poeW: Double? = null; var off = vbList.vs
        while (off < vbList.ve) {
            val vb = readTlv(data, off, vbList.ve) ?: break; off = vb.ve
            val oidT = readTlv(data, vb.vs, vb.ve)?.takeIf { it.tag == 0x06 } ?: continue
            val valT = readTlv(data, oidT.ve, vb.ve) ?: continue
            val oid = decodeOid(data, oidT.vs, oidT.ve) ?: continue
            when {
                oid.contentEquals(OID_SYS_NAME) && valT.tag == 0x04 -> sysName = String(data, valT.vs, valT.len, StandardCharsets.UTF_8).trim().take(96)
                oid.contentEquals(OID_UBNT_MODEL) && valT.tag == 0x04 -> model = String(data, valT.vs, valT.len, StandardCharsets.UTF_8).trim().take(64)
                oid.contentEquals(OID_IF_PHYS_ADDR) && valT.tag == 0x04 && valT.len == 6 -> mac = (0..5).joinToString(":") { "%02X".format(data[valT.vs + it].toInt() and 0xFF) }
                oid.contentEquals(OID_UBNT_VAP_CLIENTS) && (valT.tag == 0x02 || valT.tag == 0x41 || valT.tag == 0x42) -> clients = readBerInt(data, valT)
                oid.contentEquals(OID_POE_POWER_MW) && (valT.tag == 0x02 || valT.tag == 0x42) -> poeW = readBerInt(data, valT) / 1000.0
            }
        }
        if (mac.isEmpty() || (sysName.isEmpty() && model.isEmpty() && clients == null && poeW == null)) return null
        return UnifiApEnrichment(mac, sysName.ifEmpty { model.ifEmpty { hostIp } }, model, mac, hostIp, poeWatts = poeW, apTotalClients = clients, source = EnrichmentSource.SNMP_FALLBACK)
    }

    private fun JsonObject.str(k: String): String = get(k)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
    private fun JsonObject.int(k: String): Int? = get(k)?.takeIf { it.isJsonPrimitive }?.runCatching { asInt }?.getOrNull()
    private fun JsonObject.dbl(k: String): Double? = get(k)?.takeIf { it.isJsonPrimitive }?.runCatching { asDouble }?.getOrNull()?.takeIf { it.isFinite() }
    private data class Tlv(val tag: Int, val vs: Int, val len: Int) { val ve: Int get() = vs + len }
    private fun readTlv(d: ByteArray, o: Int, lim: Int): Tlv? {
        if (o + 2 > lim) return null
        val tag = d[o].toInt() and 0xFF; val lb = d[o + 1].toInt() and 0xFF; var p = o + 2
        val len = if ((lb and 0x80) == 0) lb else {
            val n = lb and 0x7F; if (n !in 1..4 || p + n > lim) return null
            var a = 0; repeat(n) { a = (a shl 8) or (d[p++].toInt() and 0xFF) }; a
        }
        return if (len < 0 || p + len > lim) null else Tlv(tag, p, len)
    }
    private fun readBerInt(d: ByteArray, t: Tlv): Int { var v = 0; for (i in t.vs until t.ve) v = (v shl 8) or (d[i].toInt() and 0xFF); return v }
    private fun decodeOid(d: ByteArray, s: Int, e: Int): IntArray? {
        if (s >= e) return null
        val out = ArrayList<Int>(12); val f = d[s].toInt() and 0xFF; out += f / 40; out += f % 40; var i = s + 1
        while (i < e) {
            var a = 0; var more = true; var steps = 0
            while (more && i < e && steps < 5) { val b = d[i++].toInt() and 0xFF; a = (a shl 7) or (b and 0x7F); more = (b and 0x80) != 0; steps++ }
            if (more) return null; out += a
        }
        return out.toIntArray()
    }
}

/** Optional read-only LAN client: UniFi OS local HTTPS API (pinned cert) + SNMP v2c fallback. */
class UnifiLocalClient(
    private val credentialStore: UnifiCredentialStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    suspend fun probeCertificate(host: String, port: Int = 443): Result<UntrustedCertInfo> =
        withContext(ioDispatcher) { UnifiTlsSupport.probeCertificateFingerprint(host, port) }

    suspend fun fetchEnrichments(
        profile: UnifiConnectionProfile,
        snmpFallbackHosts: List<String> = emptyList()
    ): UnifiEnrichmentOutcome = withContext(ioDispatcher) {
        val creds = credentialStore.load(profile.id) ?: UnifiCredentials()
        val apiError: String? = if (creds.hasApiAuth()) {
            val resolved = LanHostGuard.validateLanHost(profile.host)
                ?: return@withContext UnifiEnrichmentOutcome.Failure("Hôte refusé (LAN RFC1918/ULA uniquement): ${profile.host}")
            try {
                return@withContext UnifiEnrichmentOutcome.Success(fetchViaUnifiApi(profile, resolved.hostAddress ?: profile.host, creds), EnrichmentSource.UNIFI_API)
            } catch (uce: UntrustedCertException) { return@withContext UnifiEnrichmentOutcome.UntrustedCertificate(uce.certInfo) }
            catch (t: Throwable) {
                findCause<UntrustedCertException>(t)?.let { return@withContext UnifiEnrichmentOutcome.UntrustedCertificate(it.certInfo) }
                t.message ?: t.javaClass.simpleName
            }
        } else "Aucun identifiant UniFi configuré dans le Keystore"

        if (profile.snmpFallbackEnabled && snmpFallbackHosts.isNotEmpty()) {
            val snmpMap = fetchViaSnmpFallback(snmpFallbackHosts, creds.snmpCommunity, profile.snmpPort)
            if (snmpMap.isNotEmpty()) return@withContext UnifiEnrichmentOutcome.Success(snmpMap, EnrichmentSource.SNMP_FALLBACK,
                listOfNotNull(apiError?.let { "UniFi API indisponible ($it); fallback SNMP utilisé." }))
        }
        UnifiEnrichmentOutcome.Failure(apiError ?: "Échec enrichissement UniFi/SNMP")
    }

    fun enrichBssids(bssids: Collection<String>, map: Map<String, UnifiApEnrichment>): Map<String, UnifiApEnrichment> = buildMap {
        for (raw in bssids) WifiRadioModel.normalizeBssid(raw)?.let { norm -> map[norm]?.let { put(norm, it) } }
    }

    private fun fetchViaUnifiApi(profile: UnifiConnectionProfile, hostIp: String, creds: UnifiCredentials): Map<String, UnifiApEnrichment> {
        val (sslCtx, hv) = UnifiTlsSupport.buildPinnedTls(profile.host, profile.port, profile.trustedCertSha256)
        val styles = when (profile.apiStyle) { UnifiApiStyle.UNIFI_OS -> listOf(true); UnifiApiStyle.LEGACY_8443 -> listOf(false); UnifiApiStyle.AUTO -> listOf(true, false) }
        var lastErr: Throwable? = null
        for (isUnifiOs in styles) {
            try {
                val cookie = if (creds.apiKey.isBlank()) loginCookie(profile, hostIp, isUnifiOs, creds, sslCtx, hv) else null
                val path = if (isUnifiOs) "/proxy/network/api/s/${profile.site}/stat/device" else "/api/s/${profile.site}/stat/device"
                return UnifiPayloadParser.parseStatDeviceJson(httpGetBounded("https://$hostIp:${profile.port}$path", profile, creds.apiKey, cookie, sslCtx, hv))
            } catch (uce: UntrustedCertException) { throw uce }
            catch (t: Throwable) { findCause<UntrustedCertException>(t)?.let { throw it }; lastErr = t }
        }
        throw lastErr ?: IOException("UniFi API request failed")
    }

    private fun loginCookie(profile: UnifiConnectionProfile, hostIp: String, isUnifiOs: Boolean, creds: UnifiCredentials, sslCtx: SSLContext, hv: HostnameVerifier): String {
        val conn = (URL("https://$hostIp:${profile.port}${if (isUnifiOs) "/api/auth/login" else "/api/login"}").openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslCtx.socketFactory; hostnameVerifier = hv; instanceFollowRedirects = false
            requestMethod = "POST"; doOutput = true
            connectTimeout = profile.connectTimeoutMs.coerceIn(500, 10_000); readTimeout = profile.readTimeoutMs.coerceIn(500, 15_000)
            setRequestProperty("Content-Type", "application/json"); setRequestProperty("Accept", "application/json")
        }
        return try {
            val body = JsonObject().apply { addProperty("username", creds.username); addProperty("password", creds.password) }.toString().toByteArray(StandardCharsets.UTF_8)
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) throw IOException("Auth HTTP ${conn.responseCode}")
            conn.headerFields["Set-Cookie"].orEmpty().map { it.substringBefore(';').trim() }.filter { it.isNotEmpty() }
                .joinToString("; ").ifEmpty { throw IOException("No session cookie returned") }
        } finally { conn.disconnect() }
    }

    private fun httpGetBounded(url: String, profile: UnifiConnectionProfile, apiKey: String, cookie: String?, sslCtx: SSLContext, hv: HostnameVerifier): String {
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslCtx.socketFactory; hostnameVerifier = hv; instanceFollowRedirects = false; requestMethod = "GET"
            connectTimeout = profile.connectTimeoutMs.coerceIn(500, 10_000); readTimeout = profile.readTimeoutMs.coerceIn(500, 15_000)
            setRequestProperty("Accept", "application/json")
            if (apiKey.isNotBlank()) setRequestProperty("X-API-KEY", apiKey)
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
        }
        return try {
            if (conn.responseCode !in 200..299) throw IOException("GET HTTP ${conn.responseCode}")
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(8192); val buf = ByteArray(8192); var total = 0
                while (true) {
                    val n = input.read(buf); if (n <= 0) break; total += n
                    if (total > MAX_RESPONSE_BYTES) throw IOException("UniFi response exceeds 4 MiB limit")
                    out.write(buf, 0, n)
                }
                out.toString(StandardCharsets.UTF_8.name())
            }
        } finally { conn.disconnect() }
    }

    private fun fetchViaSnmpFallback(hosts: List<String>, community: String, port: Int): Map<String, UnifiApEnrichment> {
        val req = LanProtocolCodecs.buildSnmpV2cGetRequest(community, 0x42, UnifiPayloadParser.SNMP_OIDS)
        val out = LinkedHashMap<String, UnifiApEnrichment>()
        for (rawHost in hosts.distinct().take(MAX_SNMP_HOSTS)) {
            val addr = LanHostGuard.validateLanHost(rawHost) ?: continue
            val item = runCatching {
                DatagramSocket().use { sock ->
                    sock.soTimeout = 450; sock.send(DatagramPacket(req, req.size, addr, port))
                    val buf = ByteArray(1500); val pkt = DatagramPacket(buf, buf.size); sock.receive(pkt)
                    UnifiPayloadParser.parseSnmpDeviceResponse(buf, pkt.length, addr.hostAddress ?: rawHost)
                }
            }.getOrNull() ?: continue
            out[item.bssid] = item
        }
        return out
    }

    private inline fun <reified T : Throwable> findCause(t: Throwable): T? {
        var cur: Throwable? = t; var depth = 0
        while (cur != null && depth++ < 8) { if (cur is T) return cur; cur = cur.cause }
        return null
    }

    private companion object { const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024; const val MAX_SNMP_HOSTS = 32 }
}
