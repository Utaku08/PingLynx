package com.example.wiprober.engine.network

import android.content.Context
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.withContext

enum class RdapStatus {
    OK, OFFLINE_DISABLED, INVALID_QUERY, PRIVATE_ADDRESS, NOT_FOUND, NETWORK_ERROR, SECURITY_BLOCKED
}

data class RdapEntitySummary(val handle: String, val roles: List<String>, val organization: String)

data class RdapLookupResult(
    val query: String, val queryKind: String, val status: RdapStatus,
    val endpointUrl: String = "", val handle: String = "", val name: String = "",
    val country: String = "", val cidr: String = "",
    val statuses: List<String> = emptyList(), val nameservers: List<String> = emptyList(),
    val events: Map<String, String> = emptyMap(), val entities: List<RdapEntitySummary> = emptyList(),
    val elapsedMs: Long = 0L, val error: String? = null
)

/** Pure JVM SSRF validation and RDAP JSON parser split from legacy `DnsRdapEngine.kt` (`501L`). */
object RdapCodec {
    private const val MAX_NAME_LEN = 253
    private val ASN_REGEX = Regex("^(?:AS)?([0-9]{1,10})$", RegexOption.IGNORE_CASE)

    fun isPublicRoutableAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return false
        val b = addr.address
        if (addr is Inet4Address && b.size == 4) {
            val o0 = b[0].toInt() and 0xFF; val o1 = b[1].toInt() and 0xFF
            if (o0 == 0 || o0 == 10 || o0 == 127 || o0 >= 224) return false
            if (o0 == 100 && o1 in 64..127) return false
            if (o0 == 169 && o1 == 254) return false
            if (o0 == 172 && o1 in 16..31) return false
            if (o0 == 192 && o1 == 168) return false
            return true
        }
        if (addr is Inet6Address && b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return false
            val isMapped = (0..9).all { b[it].toInt() == 0 } && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
            if (isMapped) return isPublicRoutableAddress(InetAddress.getByAddress(b.copyOfRange(12, 16)))
            return true
        }
        return false
    }

    fun classifyRdapQuery(raw: String): Pair<String, String>? {
        val q = raw.trim()
        if (q.isEmpty() || q.length > MAX_NAME_LEN) return null
        ASN_REGEX.matchEntire(q)?.groupValues?.getOrNull(1)?.let { asn ->
            return if (asn.toLongOrNull() != null) "autnum" to asn else null
        }
        if (':' in q || q.split('.').let { p -> p.size == 4 && p.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true } }) {
            return try { InetAddress.getByName(q); "ip" to q } catch (_: Exception) { null }
        }
        return if (DnsWireCodec.isValidDomain(q)) "domain" to q.trimEnd('.').lowercase() else null
    }

    fun parseRdapJson(json: String, query: String, queryKind: String, endpointUrl: String, elapsedMs: Long): RdapLookupResult =
        try {
            val root = JsonParser.parseString(json).asJsonObject
            val handle = root.getStr("handle")
            val name = root.getStr("ldhName").ifEmpty { root.getStr("name") }
            val country = root.getStr("country")
            val start = root.getStr("startAddress"); val end = root.getStr("endAddress")
            val cidr = root.getAsJsonArray("cidr0_cidrs")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.let { c ->
                val prefix = c.getStr("v4prefix").ifEmpty { c.getStr("v6prefix") }
                val len = c.getStr("length")
                if (prefix.isNotEmpty() && len.isNotEmpty()) "$prefix/$len" else ""
            }.orEmpty().ifEmpty { if (start.isNotEmpty() && end.isNotEmpty()) "$start - $end" else "" }
            val statuses = root.getAsJsonArray("status")?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString?.take(48) }.orEmpty()
            val nameservers = root.getAsJsonArray("nameservers")?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject?.getStr("ldhName")?.ifEmpty { null } }.orEmpty()
            val events = LinkedHashMap<String, String>()
            root.getAsJsonArray("events")?.forEach { el ->
                if (!el.isJsonObject) return@forEach
                val o = el.asJsonObject
                val act = o.getStr("eventAction"); val date = o.getStr("eventDate")
                if (act.isNotEmpty() && date.isNotEmpty()) events[act] = date.take(32)
            }
            val entities = ArrayList<RdapEntitySummary>()
            root.getAsJsonArray("entities")?.take(8)?.forEach { el ->
                if (!el.isJsonObject) return@forEach
                val o = el.asJsonObject
                val roles = o.getAsJsonArray("roles")?.mapNotNull { r -> r.takeIf { it.isJsonPrimitive }?.asString }.orEmpty()
                entities.add(RdapEntitySummary(o.getStr("handle"), roles, extractVcardOrg(o)))
            }
            RdapLookupResult(query, queryKind, RdapStatus.OK, endpointUrl, handle, name, country, cidr, statuses, nameservers, events, entities, elapsedMs)
        } catch (_: Exception) {
            RdapLookupResult(query, queryKind, RdapStatus.NETWORK_ERROR, endpointUrl, elapsedMs = elapsedMs, error = "Invalid RDAP response")
        }

    private fun extractVcardOrg(entityObj: JsonObject): String {
        val vcard = entityObj.getAsJsonArray("vcardArray")?.takeIf { it.size() >= 2 }?.get(1)?.takeIf { it.isJsonArray }?.asJsonArray ?: return ""
        var fn = ""
        for (item in vcard) {
            val row = item.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            if (row.size() < 4 || !row[0].isJsonPrimitive || !row[3].isJsonPrimitive) continue
            when (row[0].asString.lowercase()) {
                "org" -> return PortServiceCatalog.sanitizeBanner(row[3].asString, 96)
                "fn" -> if (fn.isEmpty()) fn = PortServiceCatalog.sanitizeBanner(row[3].asString, 96)
            }
        }
        return fn
    }

    private fun JsonObject.getStr(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
}

/** HTTPS-only RDAP Whois client with strict SSRF checks on every redirect and bounded response reads. */
class RdapClient(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    suspend fun lookupRdap(
        query: String, allowOnlineLookup: Boolean = false, timeoutMs: Int = 4_000
    ): RdapLookupResult = withContext(dispatchers.io) {
        val t0 = System.nanoTime() / 1_000_000L
        val (kind, normalized) = RdapCodec.classifyRdapQuery(query)
            ?: return@withContext RdapLookupResult(query, "unknown", RdapStatus.INVALID_QUERY, elapsedMs = elapsedSince(t0), error = "Invalid domain, IP, or ASN")
        if (kind == "ip") {
            val addr = try { InetAddress.getByName(normalized) } catch (_: Exception) {
                return@withContext RdapLookupResult(normalized, kind, RdapStatus.INVALID_QUERY, elapsedMs = elapsedSince(t0), error = "Invalid IP")
            }
            if (!RdapCodec.isPublicRoutableAddress(addr)) {
                return@withContext RdapLookupResult(normalized, kind, RdapStatus.PRIVATE_ADDRESS, elapsedMs = elapsedSince(t0), error = "Private/reserved IP cannot be queried via RDAP")
            }
        }
        if (!allowOnlineLookup) {
            return@withContext RdapLookupResult(normalized, kind, RdapStatus.OFFLINE_DISABLED, elapsedMs = elapsedSince(t0), error = "Online RDAP lookup disabled")
        }
        val t = timeoutMs.coerceIn(500, 5_000)
        var currentUrl = "https://rdap.org/$kind/${URLEncoder.encode(normalized, "UTF-8")}"
        try {
            repeat(MAX_RDAP_REDIRECTS + 1) {
                val url = URL(currentUrl)
                if (!url.protocol.equals("https", true)) {
                    return@withContext RdapLookupResult(normalized, kind, RdapStatus.SECURITY_BLOCKED, currentUrl, elapsedMs = elapsedSince(t0), error = "Non-HTTPS redirect blocked")
                }
                val resolved = InetAddress.getAllByName(url.host)
                if (resolved.isEmpty() || resolved.any { !RdapCodec.isPublicRoutableAddress(it) }) {
                    return@withContext RdapLookupResult(normalized, kind, RdapStatus.SECURITY_BLOCKED, currentUrl, elapsedMs = elapsedSince(t0), error = "Private/reserved RDAP host blocked")
                }
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = t; readTimeout = t; requestMethod = "GET"
                    setRequestProperty("Accept", "application/rdap+json, application/json")
                    setRequestProperty("User-Agent", "PingLynx/4.0")
                }
                try {
                    val code = conn.responseCode
                    if (code in REDIRECT_CODES) {
                        val loc = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                            ?: return@withContext RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = "Redirect missing Location")
                        currentUrl = URL(url, loc).toString(); return@repeat
                    }
                    if (code == 404) return@withContext RdapLookupResult(normalized, kind, RdapStatus.NOT_FOUND, currentUrl, elapsedMs = elapsedSince(t0), error = "Not found")
                    if (code !in 200..299) return@withContext RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = "HTTP $code")
                    val body = readBounded(conn.inputStream, MAX_RDAP_BYTES)
                    return@withContext RdapCodec.parseRdapJson(body, normalized, kind, currentUrl, elapsedSince(t0))
                } finally { conn.disconnect() }
            }
            RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = "Too many redirects")
        } catch (e: IOException) {
            RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = e.message ?: "Network error")
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        stream.use { s ->
            while (total < maxBytes) {
                val n = s.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun elapsedSince(t0: Long): Long = ((System.nanoTime() / 1_000_000L) - t0).coerceAtLeast(0L)

    companion object {
        private val REDIRECT_CODES = listOf(301, 302, 303, 307, 308)
        private const val MAX_RDAP_BYTES = 131_072
        private const val MAX_RDAP_REDIRECTS = 3
    }
}

/** Compatibility facade delegating DNS queries to [DnsWireClient] and RDAP lookups to [RdapClient]. */
class DnsRdapEngine(
    context: Context? = null,
    dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val dnsClient: DnsWireClient = DnsWireClient(context, dispatchers),
    private val rdapClient: RdapClient = RdapClient(dispatchers)
) {
    fun resolveSystemDnsServers(): List<String> = dnsClient.resolveSystemDnsServers()
    suspend fun query(
        hostOrIp: String, recordType: DnsRecordType, customDnsServer: String? = null,
        dnsPort: Int = 53, timeoutMs: Int = 1_500, forceTcp: Boolean = false
    ): DnsQueryResult = dnsClient.query(hostOrIp, recordType, customDnsServer, dnsPort, timeoutMs, forceTcp)

    suspend fun queryBatch(
        hostOrIp: String, recordTypes: List<DnsRecordType>,
        customDnsServer: String? = null, timeoutMs: Int = 1_500
    ): List<DnsQueryResult> = dnsClient.queryBatch(hostOrIp, recordTypes, customDnsServer, timeoutMs)

    suspend fun lookupRdap(
        query: String, allowOnlineLookup: Boolean = false, timeoutMs: Int = 4_000
    ): RdapLookupResult = rdapClient.lookupRdap(query, allowOnlineLookup, timeoutMs)
}
