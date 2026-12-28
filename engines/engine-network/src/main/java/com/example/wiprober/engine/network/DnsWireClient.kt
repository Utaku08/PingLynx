package com.example.wiprober.engine.network

import android.content.Context
import android.net.ConnectivityManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Supported DNS record types for [DnsWireClient] / [DnsRdapEngine]. */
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

/** Parsed raw DNS response metadata returned by [DnsWireCodec.parseResponse]. */
data class ParsedDnsMessage(val rcode: Int, val truncated: Boolean, val answers: List<DnsAnswerRecord>)

/** Pure JVM-testable DNS wire codec (with delegating forwards to [RdapCodec] for backwards compatibility). */
object DnsWireCodec {
    private const val MAX_COMPRESSION_JUMPS = 16
    private const val MAX_NAME_LEN = 253
    private val DOMAIN_REGEX = Regex("^(?!-)[A-Za-z0-9_-]{1,63}(?:\\.(?!-)[A-Za-z0-9_-]{1,63})*\\.?$")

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
        val wireQType = if (recordType == DnsRecordType.SPF) DnsRecordType.TXT.wireCode else recordType.wireCode
        val out = ByteArrayOutputStream(128)
        out.writeU16(txId); out.writeU16(0x0100)
        out.writeU16(1); out.writeU16(0); out.writeU16(0); out.writeU16(1)
        for (lbl in clean.split('.')) {
            val bytes = lbl.toByteArray(StandardCharsets.US_ASCII)
            out.write(bytes.size.coerceAtMost(63))
            out.write(bytes, 0, bytes.size.coerceAtMost(63))
        }
        out.write(0x00); out.writeU16(wireQType); out.writeU16(1)
        out.write(0x00); out.writeU16(41); out.writeU16(1232); out.write(byteArrayOf(0, 0, 0, 0)); out.writeU16(0)
        return out.toByteArray()
    }

    fun parseResponse(data: ByteArray, length: Int, expectedTxId: Int, requestedType: DnsRecordType): ParsedDnsMessage? {
        val end = minOf(length, data.size)
        if (end < 12 || readU16(data, 0) != (expectedTxId and 0xFFFF)) return null
        val flags = readU16(data, 2)
        if ((flags and 0x8000) == 0) return null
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

    fun isPublicRoutableAddress(addr: InetAddress): Boolean = RdapCodec.isPublicRoutableAddress(addr)
    fun classifyRdapQuery(raw: String): Pair<String, String>? = RdapCodec.classifyRdapQuery(raw)
    fun parseRdapJson(json: String, query: String, queryKind: String, endpointUrl: String, elapsedMs: Long): RdapLookupResult =
        RdapCodec.parseRdapJson(json, query, queryKind, endpointUrl, elapsedMs)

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
        val sb = StringBuilder()
        var pos = start
        while (pos < end) {
            val l = data[pos++].toInt() and 0xFF
            if (pos + l > end) break
            sb.append(String(data, pos, l, StandardCharsets.UTF_8))
            pos += l
        }
        return PortServiceCatalog.sanitizeBanner(sb.toString(), 255)
    }

    private fun decodeSvcb(data: ByteArray, start: Int, end: Int, limit: Int): String? {
        if (start + 3 > end) return null
        val prio = readU16(data, start)
        val (rawTarget, afterTarget) = readName(data, start + 2, minOf(end, limit)) ?: return null
        val target = rawTarget.trimEnd('.').ifEmpty { "." }
        val params = ArrayList<String>()
        var pos = afterTarget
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

    private fun ByteArrayOutputStream.writeU16(v: Int) { write((v ushr 8) and 0xFF); write(v and 0xFF) }
    private fun readU16(d: ByteArray, o: Int): Int = ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)
    private fun readU32(d: ByteArray, o: Int): Long =
        ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
            ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)
}

/** Bounded UDP/TCP DNS wire resolver split from legacy `DnsRdapEngine.kt` (`501L`). */
class DnsWireClient(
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
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    suspend fun query(
        hostOrIp: String, recordType: DnsRecordType,
        customDnsServer: String? = null, dnsPort: Int = 53,
        timeoutMs: Int = 1_500, forceTcp: Boolean = false
    ): DnsQueryResult = withContext(dispatchers.io) {
        val t0 = System.nanoTime() / 1_000_000L
        val qname = if (recordType == DnsRecordType.PTR) DnsWireCodec.toReverseArpa(hostOrIp)
        else hostOrIp.trim().trimEnd('.').takeIf(DnsWireCodec::isValidDomain)
        val server = customDnsServer?.trim()?.takeIf(DnsWireCodec::isValidDnsServer) ?: resolveSystemDnsServers().firstOrNull()
        if (qname == null) return@withContext errResult(hostOrIp, recordType, server.orEmpty(), DnsTransport.UDP, t0, "Invalid query name or IP")
        if (server.isNullOrEmpty()) return@withContext errResult(hostOrIp, recordType, "", DnsTransport.UDP, t0, "No DNS server configured")
        val port = dnsPort.coerceIn(1, 65535)
        val timeout = timeoutMs.coerceIn(150, 5_000)
        val serverAddr = try { InetAddress.getByName(server) } catch (_: IOException) {
            return@withContext errResult(qname, recordType, server, DnsTransport.UDP, t0, "Cannot resolve DNS server $server")
        }
        val txId = rng.nextInt(0x10000)
        val packet = DnsWireCodec.buildQuery(qname, recordType, txId)
        try {
            if (!forceTcp) {
                val udpParsed = sendUdp(serverAddr, port, packet, txId, recordType, timeout)
                if (udpParsed != null && !udpParsed.truncated) {
                    return@withContext DnsQueryResult(qname, recordType, server, DnsTransport.UDP, udpParsed.rcode, DnsWireCodec.rcodeName(udpParsed.rcode), false, udpParsed.answers, elapsedSince(t0))
                }
            }
            val tcpParsed = sendTcp(serverAddr, port, packet, txId, recordType, timeout)
                ?: return@withContext errResult(qname, recordType, server, DnsTransport.TCP, t0, "Malformed DNS response")
            DnsQueryResult(qname, recordType, server, DnsTransport.TCP, tcpParsed.rcode, DnsWireCodec.rcodeName(tcpParsed.rcode), tcpParsed.truncated, tcpParsed.answers, elapsedSince(t0))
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

    private fun sendUdp(server: InetAddress, port: Int, payload: ByteArray, txId: Int, type: DnsRecordType, timeoutMs: Int): ParsedDnsMessage? =
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            sock.send(DatagramPacket(payload, payload.size, server, port))
            val buf = ByteArray(4096)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            DnsWireCodec.parseResponse(buf, resp.length, txId, type)
        }

    private fun sendTcp(server: InetAddress, port: Int, payload: ByteArray, txId: Int, type: DnsRecordType, timeoutMs: Int): ParsedDnsMessage? =
        Socket().use { sock ->
            sock.connect(InetSocketAddress(server, port), timeoutMs)
            sock.soTimeout = timeoutMs
            val out = DataOutputStream(sock.getOutputStream())
            out.writeShort(payload.size); out.write(payload); out.flush()
            val input = DataInputStream(sock.getInputStream())
            val len = input.readUnsignedShort()
            if (len !in 12..MAX_TCP_DNS_BYTES) return null
            val buf = ByteArray(len)
            input.readFully(buf)
            DnsWireCodec.parseResponse(buf, len, txId, type)
        }

    private fun errResult(q: String, type: DnsRecordType, server: String, transport: DnsTransport, t0: Long, err: String) =
        DnsQueryResult(q, type, server, transport, -1, "ERROR", false, emptyList(), elapsedSince(t0), err)
    private fun elapsedSince(t0: Long): Long = ((System.nanoTime() / 1_000_000L) - t0).coerceAtLeast(0L)

    companion object { private const val MAX_TCP_DNS_BYTES = 16_384 }
}
