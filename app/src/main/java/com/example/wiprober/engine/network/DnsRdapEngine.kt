package com.example.wiprober.engine.network

import android.content.Context
import android.net.ConnectivityManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Supported DNS record types for [DnsRdapEngine]. */
enum class DnsRecordType(val wireCode: Int) {
    A(1), PTR(12), MX(15), TXT(16), AAAA(28), SRV(33), SVCB(64), HTTPS(65), SPF(99);

    companion object {
        fun fromWireCode(code: Int): DnsRecordType? = entries.firstOrNull { it.wireCode == code }
    }
}

enum class DnsTransport { UDP, TCP }

data class DnsAnswerRecord(
    val name: String, val type: DnsRecordType, val rawTypeCode: Int, val ttlSeconds: Long, val value: String
)

data class DnsQueryResult(
    val query: String, val recordType: DnsRecordType, val dnsServer: String, val transport: DnsTransport,
    val rcode: Int, val rcodeName: String, val truncated: Boolean,
    val answers: List<DnsAnswerRecord>, val elapsedMs: Long, val error: String? = null
)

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

/** Parsed raw DNS response metadata returned by [DnsWireCodec.parseResponse]. */
data class ParsedDnsMessage(
    val rcode: Int, val truncated: Boolean, val answers: List<DnsAnswerRecord>
)

/** Pure JVM-testable DNS wire codec, RDAP JSON parser, and SSRF validation helpers. */
object DnsWireCodec {
    private const val MAX_COMPRESSION_JUMPS = 16
    private const val MAX_NAME_LEN = 253
    private val DOMAIN_REGEX = Regex("^(?!-)[A-Za-z0-9_-]{1,63}(?:\\.(?!-)[A-Za-z0-9_-]{1,63})*\\.?$")
    private val ASN_REGEX = Regex("^(?:AS)?([0-9]{1,10})$", RegexOption.IGNORE_CASE)

    fun isValidDomain(name: String): Boolean {
        val clean = name.trim().trimEnd('.')
        return clean.isNotEmpty() && clean.length <= MAX_NAME_LEN && DOMAIN_REGEX.matches(clean)
    }

    fun isValidDnsServer(server: String): Boolean {
        val clean = server.trim()
        return clean.isNotEmpty() && clean.length <= MAX_NAME_LEN &&
            (isValidDomain(clean) || ':' in clean) && !clean.startsWith('-')
    }

    fun toReverseArpa(input: String): String? {
        val clean = input.trim().lowercase()
        if (clean.endsWith(".in-addr.arpa") || clean.endsWith(".ip6.arpa")) return clean.trimEnd('.')
        if ('.' in clean && clean.split('.').let { p -> p.size == 4 && p.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true } }) {
            return clean.split('.').reversed().joinToString(".") + ".in-addr.arpa"
        }
        if (':' in clean) {
            val addr = try { InetAddress.getByName(clean) } catch (_: Exception) { return null }
            if (addr !is Inet6Address) return null
            val nibbles = StringBuilder(64)
            for (b in addr.address.reversed()) {
                val v = b.toInt() and 0xFF
                nibbles.append("%x.%x.".format(v and 0x0F, v ushr 4))
            }
            return nibbles.append("ip6.arpa").toString()
        }
        return null
    }

    fun buildQuery(qname: String, recordType: DnsRecordType, txId: Int): ByteArray {
        val clean = qname.trim().trimEnd('.')
        // RFC 7208: SPF records live in TXT (16); query TXT and filter `v=spf1` on decode.
        val wireQType = if (recordType == DnsRecordType.SPF) DnsRecordType.TXT.wireCode else recordType.wireCode
        val out = ByteArrayOutputStream(128)
        out.writeU16(txId)
        out.writeU16(0x0100) // Standard query, RD=1
        out.writeU16(1); out.writeU16(0); out.writeU16(0); out.writeU16(1) // QD=1, AR=1 (EDNS0)
        for (lbl in clean.split('.')) {
            val bytes = lbl.toByteArray(StandardCharsets.US_ASCII)
            out.write(bytes.size.coerceAtMost(63))
            out.write(bytes, 0, bytes.size.coerceAtMost(63))
        }
        out.write(0x00)
        out.writeU16(wireQType)
        out.writeU16(1) // QCLASS=IN
        // EDNS0 OPT RR (type=41, UDP payload=1232)
        out.write(0x00); out.writeU16(41); out.writeU16(1232); out.write(byteArrayOf(0, 0, 0, 0)); out.writeU16(0)
        return out.toByteArray()
    }

    fun parseResponse(data: ByteArray, length: Int, expectedTxId: Int, requestedType: DnsRecordType): ParsedDnsMessage? {
        val end = minOf(length, data.size)
        if (end < 12) return null
        val txId = readU16(data, 0)
        if (txId != (expectedTxId and 0xFFFF)) return null
        val flags = readU16(data, 2)
        if ((flags and 0x8000) == 0) return null // Not a response
        val truncated = (flags and 0x0200) != 0
        val rcode = flags and 0x000F
        val qdCount = readU16(data, 4)
        val anCount = readU16(data, 6)
        var off = 12
        repeat(qdCount) {
            off = skipName(data, off, end) ?: return null
            if (off + 4 > end) return null
            off += 4
        }
        val answers = ArrayList<DnsAnswerRecord>(anCount.coerceAtMost(64))
        repeat(anCount) {
            val (owner, afterName) = readName(data, off, end) ?: return null
            off = afterName
            if (off + 10 > end) return null
            val rrType = readU16(data, off)
            val ttl = readU32(data, off + 4)
            val rdLen = readU16(data, off + 8)
            off += 10
            if (off + rdLen > end) return null
            val value = decodeRdata(data, off, rdLen, end, rrType)
            off += rdLen
            if (value != null) {
                val mappedType = if (requestedType == DnsRecordType.SPF && rrType == DnsRecordType.TXT.wireCode) {
                    if (!value.lowercase().contains("v=spf1")) return@repeat
                    DnsRecordType.SPF
                } else DnsRecordType.fromWireCode(rrType) ?: requestedType
                answers.add(DnsAnswerRecord(owner.trimEnd('.'), mappedType, rrType, ttl, value))
            }
        }
        return ParsedDnsMessage(rcode, truncated, answers)
    }

    fun rcodeName(rcode: Int): String = when (rcode) {
        0 -> "NOERROR"; 1 -> "FORMERR"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"
        4 -> "NOTIMP"; 5 -> "REFUSED"; else -> "RCODE_$rcode"
    }

    fun isPublicRoutableAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return false
        val b = addr.address
        if (addr is Inet4Address && b.size == 4) {
            val o0 = b[0].toInt() and 0xFF; val o1 = b[1].toInt() and 0xFF
            if (o0 == 0 || o0 == 10 || o0 == 127 || o0 >= 224) return false
            if (o0 == 100 && o1 in 64..127) return false // CGNAT 100.64.0.0/10
            if (o0 == 169 && o1 == 254) return false // Link-local
            if (o0 == 172 && o1 in 16..31) return false // RFC1918
            if (o0 == 192 && o1 == 168) return false // RFC1918
            return true
        }
        if (addr is Inet6Address && b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return false // ULA fc00::/7
            // Reject IPv4-mapped ::ffff:a.b.c.d pointing at private/reserved IPv4.
            val isMapped = (0..9).all { b[it].toInt() == 0 } && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
            if (isMapped) {
                val v4 = InetAddress.getByAddress(b.copyOfRange(12, 16))
                return isPublicRoutableAddress(v4)
            }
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
        return if (isValidDomain(q)) "domain" to q.trimEnd('.').lowercase() else null
    }

    fun parseRdapJson(json: String, query: String, queryKind: String, endpointUrl: String, elapsedMs: Long): RdapLookupResult {
        return try {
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
                val org = extractVcardOrg(o)
                entities.add(RdapEntitySummary(o.getStr("handle"), roles, org))
            }
            RdapLookupResult(query, queryKind, RdapStatus.OK, endpointUrl, handle, name, country, cidr, statuses, nameservers, events, entities, elapsedMs)
        } catch (e: Exception) {
            RdapLookupResult(query, queryKind, RdapStatus.NETWORK_ERROR, endpointUrl, elapsedMs = elapsedMs, error = "Invalid RDAP response")
        }
    }

    private fun extractVcardOrg(entityObj: com.google.gson.JsonObject): String {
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

    private fun decodeRdata(data: ByteArray, start: Int, len: Int, limit: Int, rrType: Int): String? = when (rrType) {
        1 -> if (len == 4) runCatching { InetAddress.getByAddress(data.copyOfRange(start, start + 4)).hostAddress }.getOrNull() else null
        28 -> if (len == 16) runCatching { InetAddress.getByAddress(data.copyOfRange(start, start + 16)).hostAddress }.getOrNull() else null
        2, 5, 12 -> readName(data, start, minOf(start + len, limit))?.first?.trimEnd('.')
        15 -> if (len > 2) readName(data, start + 2, minOf(start + len, limit))?.first?.trimEnd('.')?.let { "${readU16(data, start)} $it" } else null
        16, 99 -> decodeTxtStrings(data, start, start + len)
        33 -> if (len > 6) readName(data, start + 6, minOf(start + len, limit))?.first?.trimEnd('.')?.let { "${readU16(data, start)} ${readU16(data, start + 2)} ${readU16(data, start + 4)} $it" } else null
        64, 65 -> decodeSvcb(data, start, start + len, limit)
        else -> null
    }

    private fun decodeTxtStrings(data: ByteArray, start: Int, end: Int): String {
        val sb = StringBuilder(); var pos = start
        while (pos < end) { val l = data[pos++].toInt() and 0xFF; if (pos + l > end) break; sb.append(String(data, pos, l, StandardCharsets.UTF_8)); pos += l }
        return PortServiceCatalog.sanitizeBanner(sb.toString(), 255)
    }

    private fun decodeSvcb(data: ByteArray, start: Int, end: Int, limit: Int): String? {
        if (start + 3 > end) return null
        val prio = readU16(data, start)
        val (rawTarget, afterTarget) = readName(data, start + 2, minOf(end, limit)) ?: return null
        val target = rawTarget.trimEnd('.').ifEmpty { "." }
        val params = ArrayList<String>(); var pos = afterTarget
        while (pos + 4 <= end) {
            val key = readU16(data, pos); val vLen = readU16(data, pos + 2); pos += 4
            if (pos + vLen > end) break
            when (key) {
                1 -> {
                    val alpns = ArrayList<String>(); var p = pos
                    while (p < pos + vLen) { val l = data[p++].toInt() and 0xFF; if (p + l > pos + vLen) break; alpns.add(String(data, p, l, StandardCharsets.US_ASCII)); p += l }
                    if (alpns.isNotEmpty()) params.add("alpn=${alpns.joinToString(",")}")
                }
                2 -> params.add("no-default-alpn")
                3 -> if (vLen == 2) params.add("port=${readU16(data, pos)}")
                4 -> if (vLen % 4 == 0) params.add("ipv4hint=${(0 until vLen step 4).mapNotNull { i -> runCatching { InetAddress.getByAddress(data.copyOfRange(pos + i, pos + i + 4)).hostAddress }.getOrNull() }.joinToString(",")}")
                5 -> params.add("ech=${Base64.getEncoder().encodeToString(data.copyOfRange(pos, pos + minOf(vLen, 24)))}")
                6 -> if (vLen % 16 == 0) params.add("ipv6hint=${(0 until vLen step 16).mapNotNull { i -> runCatching { InetAddress.getByAddress(data.copyOfRange(pos + i, pos + i + 16)).hostAddress }.getOrNull() }.joinToString(",")}")
            }
            pos += vLen
        }
        return if (params.isEmpty()) "$prio $target" else "$prio $target ${params.joinToString(" ")}"
    }

    private fun skipName(data: ByteArray, start: Int, end: Int): Int? {
        var pos = start
        while (pos < end) {
            val l = data[pos].toInt() and 0xFF
            if (l == 0) return pos + 1
            if ((l and 0xC0) == 0xC0) return if (pos + 1 < end) pos + 2 else null
            pos += 1 + l
        }
        return null
    }

    private fun readName(data: ByteArray, start: Int, end: Int): Pair<String, Int>? {
        val sb = StringBuilder(); var pos = start; var jumped = false; var afterPtr = -1; var jumps = 0
        while (pos < end) {
            val l = data[pos].toInt() and 0xFF
            if (l == 0) { if (!jumped) afterPtr = pos + 1; break }
            if ((l and 0xC0) == 0xC0) {
                if (pos + 1 >= end || ++jumps > MAX_COMPRESSION_JUMPS) return null
                val ptr = ((l and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (ptr >= end) return null
                if (!jumped) afterPtr = pos + 2; pos = ptr; jumped = true; continue
            }
            if (pos + 1 + l > end || sb.length + l > 255) return null
            if (sb.isNotEmpty()) sb.append('.'); sb.append(String(data, pos + 1, l, StandardCharsets.US_ASCII)); pos += 1 + l
        }
        return sb.toString() to (if (afterPtr >= 0) afterPtr else pos)
    }

    private fun com.google.gson.JsonObject.getStr(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
    private fun ByteArrayOutputStream.writeU16(v: Int) { write((v ushr 8) and 0xFF); write(v and 0xFF) }
    private fun readU16(d: ByteArray, o: Int): Int = ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)
    private fun readU32(d: ByteArray, o: Int): Long =
        ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
            ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)
}

/** Lightweight UDP/TCP DNS resolver + optional online HTTPS RDAP Whois client. */
class DnsRdapEngine(
    context: Context? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context?.applicationContext
    private val rng = SecureRandom()

    fun resolveSystemDnsServers(): List<String> {
        return try {
            val ctx = appContext ?: return emptyList()
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptyList()
            val active = cm.activeNetwork ?: return emptyList()
            cm.getLinkProperties(active)?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        } catch (_: SecurityException) { emptyList() }
    }

    suspend fun query(
        hostOrIp: String, recordType: DnsRecordType,
        customDnsServer: String? = null, dnsPort: Int = 53,
        timeoutMs: Int = 1_500, forceTcp: Boolean = false
    ): DnsQueryResult = withContext(dispatchers.io) {
        val t0 = System.nanoTime() / 1_000_000L
        val qname = if (recordType == DnsRecordType.PTR) DnsWireCodec.toReverseArpa(hostOrIp)
        else hostOrIp.trim().trimEnd('.').takeIf(DnsWireCodec::isValidDomain)
        val server = customDnsServer?.trim()?.takeIf(DnsWireCodec::isValidDnsServer)
            ?: resolveSystemDnsServers().firstOrNull()
        if (qname == null) return@withContext errResult(hostOrIp, recordType, server.orEmpty(), DnsTransport.UDP, t0, "Invalid query name or IP")
        if (server.isNullOrEmpty()) return@withContext errResult(hostOrIp, recordType, "", DnsTransport.UDP, t0, "No DNS server configured")
        val port = dnsPort.coerceIn(1, 65535); val timeout = timeoutMs.coerceIn(150, 5_000)
        val serverAddr = try { InetAddress.getByName(server) } catch (_: IOException) {
            return@withContext errResult(qname, recordType, server, DnsTransport.UDP, t0, "Cannot resolve DNS server $server")
        }
        val txId = rng.nextInt(0x10000)
        val packet = DnsWireCodec.buildQuery(qname, recordType, txId)
        try {
            if (!forceTcp) {
                val udpParsed = sendUdp(serverAddr, port, packet, txId, recordType, timeout)
                if (udpParsed != null && !udpParsed.truncated) {
                    return@withContext DnsQueryResult(
                        qname, recordType, server, DnsTransport.UDP, udpParsed.rcode,
                        DnsWireCodec.rcodeName(udpParsed.rcode), false, udpParsed.answers, elapsedSince(t0)
                    )
                }
            }
            val tcpParsed = sendTcp(serverAddr, port, packet, txId, recordType, timeout)
                ?: return@withContext errResult(qname, recordType, server, DnsTransport.TCP, t0, "Malformed DNS response")
            DnsQueryResult(
                qname, recordType, server, DnsTransport.TCP, tcpParsed.rcode,
                DnsWireCodec.rcodeName(tcpParsed.rcode), tcpParsed.truncated, tcpParsed.answers, elapsedSince(t0)
            )
        } catch (e: IOException) {
            errResult(qname, recordType, server, if (forceTcp) DnsTransport.TCP else DnsTransport.UDP, t0, e.message ?: "DNS I/O error")
        }
    }

    suspend fun queryBatch(
        hostOrIp: String, recordTypes: List<DnsRecordType>,
        customDnsServer: String? = null, timeoutMs: Int = 1_500
    ): List<DnsQueryResult> = coroutineScope {
        recordTypes.distinct().map { type -> async { query(hostOrIp, type, customDnsServer, timeoutMs = timeoutMs) } }.awaitAll()
    }

    suspend fun lookupRdap(
        query: String, allowOnlineLookup: Boolean = false, timeoutMs: Int = 4_000
    ): RdapLookupResult = withContext(dispatchers.io) {
        val t0 = System.nanoTime() / 1_000_000L
        val (kind, normalized) = DnsWireCodec.classifyRdapQuery(query)
            ?: return@withContext RdapLookupResult(query, "unknown", RdapStatus.INVALID_QUERY, elapsedMs = elapsedSince(t0), error = "Invalid domain, IP, or ASN")
        if (kind == "ip") {
            val addr = try { InetAddress.getByName(normalized) } catch (_: Exception) {
                return@withContext RdapLookupResult(normalized, kind, RdapStatus.INVALID_QUERY, elapsedMs = elapsedSince(t0), error = "Invalid IP")
            }
            if (!DnsWireCodec.isPublicRoutableAddress(addr)) {
                return@withContext RdapLookupResult(normalized, kind, RdapStatus.PRIVATE_ADDRESS, elapsedMs = elapsedSince(t0), error = "Private/reserved IP cannot be queried via RDAP")
            }
        }
        if (!allowOnlineLookup) {
            return@withContext RdapLookupResult(normalized, kind, RdapStatus.OFFLINE_DISABLED, elapsedMs = elapsedSince(t0), error = "Online RDAP lookup disabled")
        }
        val t = timeoutMs.coerceIn(500, 10_000)
        var currentUrl = "https://rdap.org/$kind/${URLEncoder.encode(normalized, "UTF-8")}"
        try {
            repeat(MAX_RDAP_REDIRECTS + 1) {
                val url = URL(currentUrl)
                if (!url.protocol.equals("https", true)) {
                    return@withContext RdapLookupResult(normalized, kind, RdapStatus.SECURITY_BLOCKED, currentUrl, elapsedMs = elapsedSince(t0), error = "Non-HTTPS redirect blocked")
                }
                val resolved = InetAddress.getAllByName(url.host)
                if (resolved.isEmpty() || resolved.any { !DnsWireCodec.isPublicRoutableAddress(it) }) {
                    return@withContext RdapLookupResult(normalized, kind, RdapStatus.SECURITY_BLOCKED, currentUrl, elapsedMs = elapsedSince(t0), error = "Private/reserved RDAP host blocked")
                }
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = t; readTimeout = t; requestMethod = "GET"
                    setRequestProperty("Accept", "application/rdap+json, application/json")
                    setRequestProperty("User-Agent", "PingLynx/3.0")
                }
                try {
                    val code = conn.responseCode
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        val loc = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                            ?: return@withContext RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = "Redirect missing Location")
                        currentUrl = URL(url, loc).toString(); return@repeat
                    }
                    if (code == 404) return@withContext RdapLookupResult(normalized, kind, RdapStatus.NOT_FOUND, currentUrl, elapsedMs = elapsedSince(t0), error = "Not found")
                    if (code !in 200..299) return@withContext RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = "HTTP $code")
                    val body = readBounded(conn.inputStream, MAX_RDAP_BYTES)
                    return@withContext DnsWireCodec.parseRdapJson(body, normalized, kind, currentUrl, elapsedSince(t0))
                } finally { conn.disconnect() }
            }
            RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = "Too many redirects")
        } catch (e: IOException) {
            RdapLookupResult(normalized, kind, RdapStatus.NETWORK_ERROR, currentUrl, elapsedMs = elapsedSince(t0), error = e.message ?: "Network error")
        }
    }

    private fun sendUdp(server: InetAddress, port: Int, payload: ByteArray, txId: Int, type: DnsRecordType, timeoutMs: Int): ParsedDnsMessage? =
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            sock.send(DatagramPacket(payload, payload.size, server, port))
            val buf = ByteArray(4096); val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            DnsWireCodec.parseResponse(buf, resp.length, txId, type)
        }

    private fun sendTcp(server: InetAddress, port: Int, payload: ByteArray, txId: Int, type: DnsRecordType, timeoutMs: Int): ParsedDnsMessage? =
        Socket().use { sock ->
            sock.connect(InetSocketAddress(server, port), timeoutMs); sock.soTimeout = timeoutMs
            val out = DataOutputStream(sock.getOutputStream())
            out.writeShort(payload.size); out.write(payload); out.flush()
            val input = DataInputStream(sock.getInputStream())
            val len = input.readUnsignedShort()
            if (len !in 12..MAX_TCP_DNS_BYTES) return null
            val buf = ByteArray(len); input.readFully(buf)
            DnsWireCodec.parseResponse(buf, len, txId, type)
        }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream(); val buf = ByteArray(4096); var total = 0
        stream.use { s ->
            while (total < maxBytes) {
                val n = s.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n); total += n
            }
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun errResult(q: String, type: DnsRecordType, server: String, transport: DnsTransport, t0: Long, err: String) =
        DnsQueryResult(q, type, server, transport, -1, "ERROR", false, emptyList(), elapsedSince(t0), err)
    private fun elapsedSince(t0: Long): Long = ((System.nanoTime() / 1_000_000L) - t0).coerceAtLeast(0L)

    companion object {
        private const val MAX_TCP_DNS_BYTES = 16_384
        private const val MAX_RDAP_BYTES = 131_072
        private const val MAX_RDAP_REDIRECTS = 3
    }
}
