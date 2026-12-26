package com.example.wiprober.engine.network

import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class SnmpSystemInfo(val sysName: String, val sysDescr: String)
data class LlmnrHostInfo(val ip: String, val hostname: String)
data class Ipv6NeighborInfo(
    val ipv6Address: String,
    val scopeInterface: String,
    val derivedMac: String? = null,
    val hostname: String = "",
    val isLocal: Boolean = false
)
data class TcpBannerInfo(
    val protocol: String,
    val banner: String,
    val httpServer: String = "",
    val httpTitle: String = "",
    val tlsCommonName: String = "",
    val tlsIssuer: String = ""
)

/** Pure JVM-testable codecs and parsers for SNMP v2c BER, LLMNR, IPv6 EUI-64, SSH/HTTP/TLS banners. */
object LanProtocolCodecs {
    val OID_SYS_DESCR = intArrayOf(1, 3, 6, 1, 2, 1, 1, 1, 0)
    val OID_SYS_NAME = intArrayOf(1, 3, 6, 1, 2, 1, 1, 5, 0)
    private const val MAX_BER_VALUE_LEN = 128
    private const val MAX_COMPRESSION_JUMPS = 16
    private val TITLE_REGEX = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SERVER_REGEX = Regex("^Server:\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val IPV4_LITERAL_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun buildSnmpV2cGetRequest(
        community: String = "public",
        requestId: Int = 1,
        oids: List<IntArray> = listOf(OID_SYS_DESCR, OID_SYS_NAME)
    ): ByteArray {
        val cleanComm = community.filter { it.code in 0x20..0x7E }.ifEmpty { "public" }.take(32)
            .toByteArray(StandardCharsets.US_ASCII)
        val varBinds = ByteArrayOutputStream()
        for (oid in oids) {
            val encodedOid = encodeBerOid(oid)
            val vbBody = ByteArrayOutputStream().apply {
                writeTlv(0x06, encodedOid)
                write(byteArrayOf(0x05, 0x00)) // ASN.1 NULL
            }.toByteArray()
            varBinds.writeTlv(0x30, vbBody)
        }
        val pduBody = ByteArrayOutputStream().apply {
            writeTlv(0x02, encodeBerInt(requestId))
            writeTlv(0x02, byteArrayOf(0x00)) // error-status
            writeTlv(0x02, byteArrayOf(0x00)) // error-index
            writeTlv(0x30, varBinds.toByteArray())
        }.toByteArray()
        val msgBody = ByteArrayOutputStream().apply {
            writeTlv(0x02, byteArrayOf(0x01)) // SNMP v2c = 1
            writeTlv(0x04, cleanComm)
            writeTlv(0xA0, pduBody) // GetRequest-PDU
        }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(0x30, msgBody) }.toByteArray()
    }

    fun parseSnmpV2cGetResponse(data: ByteArray, length: Int): SnmpSystemInfo? {
        val end = minOf(length, data.size)
        val msg = readTlv(data, 0, end) ?: return null
        if (msg.tag != 0x30) return null
        val version = readTlv(data, msg.valueStart, msg.valueEnd) ?: return null
        if (version.tag != 0x02 || readBerInt(data, version) != 1) return null
        val comm = readTlv(data, version.nextOffset, msg.valueEnd) ?: return null
        if (comm.tag != 0x04) return null
        val pdu = readTlv(data, comm.nextOffset, msg.valueEnd) ?: return null
        if (pdu.tag != 0xA2) return null // GetResponse-PDU
        val reqId = readTlv(data, pdu.valueStart, pdu.valueEnd) ?: return null
        val errStatus = readTlv(data, reqId.nextOffset, pdu.valueEnd) ?: return null
        if (errStatus.tag != 0x02 || readBerInt(data, errStatus) != 0) return null
        val errIdx = readTlv(data, errStatus.nextOffset, pdu.valueEnd) ?: return null
        val vbList = readTlv(data, errIdx.nextOffset, pdu.valueEnd) ?: return null
        if (vbList.tag != 0x30) return null

        var sysName = ""
        var sysDescr = ""
        var off = vbList.valueStart
        while (off < vbList.valueEnd) {
            val vb = readTlv(data, off, vbList.valueEnd) ?: break
            off = vb.nextOffset
            if (vb.tag != 0x30) continue
            val oidTlv = readTlv(data, vb.valueStart, vb.valueEnd) ?: continue
            if (oidTlv.tag != 0x06) continue
            val valTlv = readTlv(data, oidTlv.nextOffset, vb.valueEnd) ?: continue
            if (valTlv.tag != 0x04) continue
            val oid = decodeBerOid(data, oidTlv.valueStart, oidTlv.valueEnd) ?: continue
            val text = sanitize(String(data, valTlv.valueStart, valTlv.valueLen, StandardCharsets.UTF_8), MAX_BER_VALUE_LEN)
            when {
                oid.contentEquals(OID_SYS_NAME) -> sysName = text
                oid.contentEquals(OID_SYS_DESCR) -> sysDescr = text
            }
        }
        return if (sysName.isNotEmpty() || sysDescr.isNotEmpty()) SnmpSystemInfo(sysName, sysDescr) else null
    }

    fun buildLlmnrPtrQuery(ipv4: String, txId: Int = 0x5355): ByteArray? {
        val parts = ipv4.trim().split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull()?.let { n -> n in 0..255 } != true }) return null
        val labels = parts.reversed() + listOf("in-addr", "arpa")
        val out = ByteArrayOutputStream(64)
        out.write((txId ushr 8) and 0xFF); out.write(txId and 0xFF)
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (lbl in labels) {
            val b = lbl.toByteArray(StandardCharsets.US_ASCII)
            out.write(b.size); out.write(b)
        }
        out.write(0x00)
        out.write(byteArrayOf(0x00, 0x0C, 0x00, 0x01)) // QTYPE=PTR(12), QCLASS=IN(1)
        return out.toByteArray()
    }

    fun parseLlmnrPtrResponse(data: ByteArray, length: Int, expectedTxId: Int? = null): String? {
        val end = minOf(length, data.size)
        if (end < 12) return null
        val txId = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (expectedTxId != null && txId != (expectedTxId and 0xFFFF)) return null
        val flags = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        if ((flags and 0x8000) == 0 || (flags and 0x000F) != 0) return null
        val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val anCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        if (anCount <= 0) return null
        var off = 12
        repeat(qdCount) {
            off = skipDnsName(data, off, end) ?: return null
            if (off + 4 > end) return null
            off += 4
        }
        repeat(anCount) {
            off = skipDnsName(data, off, end) ?: return null
            if (off + 10 > end) return null
            val type = ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
            val rdLen = ((data[off + 8].toInt() and 0xFF) shl 8) or (data[off + 9].toInt() and 0xFF)
            off += 10
            if (off + rdLen > end) return null
            if (type == 12) { // PTR
                val name = readDnsName(data, off, end)?.first?.trimEnd('.') ?: return null
                val clean = sanitize(name, 96)
                if (clean.isNotEmpty()) return clean
            }
            off += rdLen
        }
        return null
    }

    fun stripIpv6Scope(raw: String): String = raw.substringBefore('%').trim().lowercase()
    fun isLinkLocalIpv6(ip: String): Boolean = stripIpv6Scope(ip).startsWith("fe80:")

    fun deriveMacFromEui64(ipv6: String): String? {
        val clean = stripIpv6Scope(ipv6)
        if (':' !in clean) return null
        val bytes = try { InetAddress.getByName(clean).address } catch (_: Exception) { return null }
        if (bytes.size != 16) return null
        if ((bytes[11].toInt() and 0xFF) != 0xFF || (bytes[12].toInt() and 0xFF) != 0xFE) return null
        val mac = byteArrayOf(
            (bytes[8].toInt() xor 0x02).toByte(), bytes[9], bytes[10], bytes[13], bytes[14], bytes[15]
        )
        return mac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }

    fun parseSshBanner(raw: String): String {
        val line = raw.lineSequence().firstOrNull { it.trimStart().startsWith("SSH-", ignoreCase = true) } ?: raw.lineSequence().firstOrNull().orEmpty()
        return sanitize(line, 96)
    }

    fun parseHttpHeadersAndTitle(raw: String): Pair<String, String> {
        val server = SERVER_REGEX.find(raw)?.groupValues?.getOrNull(1)?.let { sanitize(it, 64) }.orEmpty()
        val rawTitle = TITLE_REGEX.find(raw)?.groupValues?.getOrNull(1).orEmpty()
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        return server to sanitize(rawTitle, 96)
    }

    fun parseX500CommonName(principalName: String): String {
        val sb = StringBuilder()
        var i = 0
        val idx = Regex("(?:^|,\\s*)CN=", RegexOption.IGNORE_CASE).find(principalName)?.range?.last?.plus(1) ?: return ""
        i = idx
        while (i < principalName.length && sb.length < 96) {
            val ch = principalName[i]
            if (ch == '\\' && i + 1 < principalName.length) { sb.append(principalName[i + 1]); i += 2; continue }
            if (ch == ',') break
            sb.append(ch); i++
        }
        return sanitize(sb.toString(), 96)
    }

    internal fun isDnsHostHeader(host: String): Boolean =
        host.isNotBlank() && !IPV4_LITERAL_REGEX.matches(host) && ':' !in host

    internal fun sanitize(raw: String, maxLen: Int): String =
        PortServiceCatalog.sanitizeBanner(raw, maxLen)

    private data class BerTlv(val tag: Int, val valueStart: Int, val valueLen: Int) {
        val valueEnd: Int get() = valueStart + valueLen
        val nextOffset: Int get() = valueStart + valueLen
    }

    private fun readTlv(data: ByteArray, offset: Int, limit: Int): BerTlv? {
        if (offset + 2 > limit) return null
        val tag = data[offset].toInt() and 0xFF
        val lenByte = data[offset + 1].toInt() and 0xFF
        var pos = offset + 2
        val len = if ((lenByte and 0x80) == 0) {
            lenByte
        } else {
            val numBytes = lenByte and 0x7F
            if (numBytes !in 1..4 || pos + numBytes > limit) return null
            var acc = 0
            repeat(numBytes) { acc = (acc shl 8) or (data[pos++].toInt() and 0xFF) }
            acc
        }
        if (len < 0 || pos + len > limit) return null
        return BerTlv(tag, pos, len)
    }

    private fun readBerInt(data: ByteArray, tlv: BerTlv): Int {
        var v = 0
        for (i in tlv.valueStart until tlv.valueEnd) v = (v shl 8) or (data[i].toInt() and 0xFF)
        return v
    }

    private fun encodeBerInt(value: Int): ByteArray {
        val b = ByteArrayOutputStream()
        if (value == 0) return byteArrayOf(0x00)
        var v = value
        val tmp = ArrayList<Byte>(4)
        while (v != 0) { tmp.add((v and 0xFF).toByte()); v = v ushr 8 }
        if ((tmp.last().toInt() and 0x80) != 0) tmp.add(0x00)
        for (i in tmp.indices.reversed()) b.write(tmp[i].toInt() and 0xFF)
        return b.toByteArray()
    }

    private fun encodeBerOid(oid: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(oid[0] * 40 + oid[1])
        for (i in 2 until oid.size) {
            var v = oid[i]
            val stack = ArrayList<Int>(4)
            stack.add(v and 0x7F); v = v ushr 7
            while (v > 0) { stack.add((v and 0x7F) or 0x80); v = v ushr 7 }
            for (j in stack.indices.reversed()) out.write(stack[j])
        }
        return out.toByteArray()
    }

    private fun decodeBerOid(data: ByteArray, start: Int, end: Int): IntArray? {
        if (start >= end) return null
        val list = ArrayList<Int>(10)
        val first = data[start].toInt() and 0xFF
        list.add(first / 40); list.add(first % 40)
        var i = start + 1
        while (i < end) {
            var acc = 0; var more = true; var steps = 0
            while (more && i < end && steps < 5) {
                val b = data[i++].toInt() and 0xFF
                acc = (acc shl 7) or (b and 0x7F)
                more = (b and 0x80) != 0
                steps++
            }
            if (more) return null
            list.add(acc)
        }
        return list.toIntArray()
    }

    private fun ByteArrayOutputStream.writeTlv(tag: Int, value: ByteArray) {
        write(tag)
        val len = value.size
        when {
            len < 0x80 -> write(len)
            len <= 0xFF -> { write(0x81); write(len) }
            else -> { write(0x82); write((len ushr 8) and 0xFF); write(len and 0xFF) }
        }
        write(value)
    }

    private fun skipDnsName(data: ByteArray, start: Int, end: Int): Int? {
        var pos = start
        while (pos < end) {
            val l = data[pos].toInt() and 0xFF
            if (l == 0) return pos + 1
            if ((l and 0xC0) == 0xC0) return if (pos + 1 < end) pos + 2 else null
            pos += 1 + l
        }
        return null
    }

    private fun readDnsName(data: ByteArray, start: Int, end: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var pos = start; var jumped = false; var afterPtr = -1; var jumps = 0
        while (pos < end) {
            val l = data[pos].toInt() and 0xFF
            if (l == 0) { if (!jumped) afterPtr = pos + 1; break }
            if ((l and 0xC0) == 0xC0) {
                if (pos + 1 >= end || ++jumps > MAX_COMPRESSION_JUMPS) return null
                val ptr = ((l and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (ptr >= end) return null
                if (!jumped) afterPtr = pos + 2
                pos = ptr; jumped = true; continue
            }
            if (pos + 1 + l > end || sb.length + l > 255) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(data, pos + 1, l, StandardCharsets.US_ASCII))
            pos += 1 + l
        }
        return sb.toString() to (if (afterPtr >= 0) afterPtr else pos)
    }
}

/** Zero-dependency bounded network probes (`<= 500 ms` hard timeout ceiling). */
object LanProtocolProbes {
    const val MAX_PROBE_TIMEOUT_MS = 500
    const val LLMNR_MULTICAST_IPV4 = "224.0.0.252"
    const val LLMNR_MULTICAST_IPV6 = "ff02::1:3"
    const val LLMNR_PORT = 5355
    private const val SNMP_PORT = 161
    private val TLS_PROBE_PORTS = setOf(443, 8443, 636, 993, 995, 8006)
    private val HTTP_PROBE_PORTS = setOf(80, 8000, 8080, 8888)
    private val BANNER_PUSH_PORTS = setOf(21, 22, 23, 25, 110, 143)

    private val diagSslContext: SSLContext by lazy {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
    }

    fun probeSnmpV2c(address: InetAddress, community: String = "public", timeoutMs: Int = 400): SnmpSystemInfo? {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = t
                val req = LanProtocolCodecs.buildSnmpV2cGetRequest(community)
                sock.send(DatagramPacket(req, req.size, address, SNMP_PORT))
                val buf = ByteArray(1500)
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                LanProtocolCodecs.parseSnmpV2cGetResponse(buf, pkt.length)
            }
        } catch (_: IOException) { null }
    }

    fun probeLlmnrPtr(ipv4: String, timeoutMs: Int = 350): LlmnrHostInfo? {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        val query = LanProtocolCodecs.buildLlmnrPtrQuery(ipv4) ?: return null
        val hostReply = try {
            DatagramSocket().use { sock ->
                sock.soTimeout = minOf(t, 250)
                sock.send(DatagramPacket(query, query.size, InetAddress.getByName(ipv4), LLMNR_PORT))
                val buf = ByteArray(1024); val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                LanProtocolCodecs.parseLlmnrPtrResponse(buf, pkt.length, 0x5355)
            }
        } catch (_: IOException) { null }
        if (!hostReply.isNullOrEmpty()) return LlmnrHostInfo(ipv4, hostReply)

        return try {
            MulticastSocket().use { sock ->
                sock.soTimeout = t
                sock.send(DatagramPacket(query, query.size, InetAddress.getByName(LLMNR_MULTICAST_IPV4), LLMNR_PORT))
                val buf = ByteArray(1024); val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val name = LanProtocolCodecs.parseLlmnrPtrResponse(buf, pkt.length, 0x5355) ?: return null
                LlmnrHostInfo(pkt.address?.hostAddress ?: ipv4, name)
            }
        } catch (_: IOException) { null }
    }

    fun discoverIpv6Neighbors(timeoutMs: Int = 450): List<Ipv6NeighborInfo> {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        val found = LinkedHashMap<String, Ipv6NeighborInfo>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet6Address && !addr.isLoopbackAddress && !addr.isMulticastAddress) {
                        val clean = LanProtocolCodecs.stripIpv6Scope(addr.hostAddress.orEmpty())
                        if (clean.isNotEmpty()) {
                            found[clean] = Ipv6NeighborInfo(clean, iface.name.orEmpty(), LanProtocolCodecs.deriveMacFromEui64(clean), isLocal = true)
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        val probe = LanProtocolCodecs.buildLlmnrPtrQuery("0.0.0.0", 0x6006)
        if (probe != null) try {
            MulticastSocket().use { sock ->
                sock.soTimeout = minOf(t, 250)
                val target = InetAddress.getByName(LLMNR_MULTICAST_IPV6)
                sock.send(DatagramPacket(probe, probe.size, target, LLMNR_PORT))
                val deadline = SystemClock.elapsedRealtime() + t.toLong()
                val buf = ByteArray(1024)
                while (SystemClock.elapsedRealtime() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { break }
                    val peer = pkt.address as? Inet6Address ?: continue
                    val clean = LanProtocolCodecs.stripIpv6Scope(peer.hostAddress.orEmpty())
                    if (clean.isEmpty() || clean in found) continue
                    val name = LanProtocolCodecs.parseLlmnrPtrResponse(buf, pkt.length, 0x6006).orEmpty()
                    found[clean] = Ipv6NeighborInfo(clean, peer.scopedInterface?.name.orEmpty(), LanProtocolCodecs.deriveMacFromEui64(clean), name, isLocal = false)
                }
            }
        } catch (_: Exception) {}
        return found.values.toList()
    }

    fun grabTcpBanner(address: InetAddress, hostHeader: String, port: Int, timeoutMs: Int = 400): TcpBannerInfo? {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), t)
                grabTcpBannerOnSocket(socket, hostHeader, port, t)
            }
        } catch (_: IOException) { null }
    }

    /** Reuses an already-connected TCP [socket] for bounded SSH / HTTP / TLS-CN banner inspection. */
    fun grabTcpBannerOnSocket(socket: Socket, hostHeader: String, port: Int, timeoutMs: Int = 400): TcpBannerInfo? {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        return try {
            socket.soTimeout = t
            when {
                port in TLS_PROBE_PORTS -> grabTlsCertInfo(socket, hostHeader, t)
                port in HTTP_PROBE_PORTS -> {
                    val safeHost = hostHeader.filter { it.code in 0x21..0x7E }.take(120)
                    val req = "GET / HTTP/1.0\r\nHost: $safeHost\r\nUser-Agent: PingLynx\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(req.toByteArray(StandardCharsets.US_ASCII))
                    socket.getOutputStream().flush()
                    val buf = ByteArray(4096)
                    val read = socket.getInputStream().read(buf)
                    if (read <= 0) return null
                    val (server, title) = LanProtocolCodecs.parseHttpHeadersAndTitle(String(buf, 0, read, StandardCharsets.UTF_8))
                    val banner = listOfNotNull(server.ifEmpty { null }, title.ifEmpty { null }).joinToString(" | ")
                    if (banner.isEmpty()) null else TcpBannerInfo("HTTP", banner.take(96), httpServer = server, httpTitle = title)
                }
                port in BANNER_PUSH_PORTS -> {
                    val buf = ByteArray(512)
                    val read = socket.getInputStream().read(buf)
                    if (read <= 0) return null
                    val raw = String(buf, 0, read, StandardCharsets.US_ASCII)
                    val banner = if (port == 22 || raw.startsWith("SSH-", true)) LanProtocolCodecs.parseSshBanner(raw)
                    else LanProtocolCodecs.sanitize(raw, 96)
                    if (banner.isEmpty()) null else TcpBannerInfo(if (port == 22) "SSH" else "TCP/$port", banner)
                }
                else -> null
            }
        } catch (_: IOException) { null }
    }

    private fun grabTlsCertInfo(plainSocket: Socket, hostHeader: String, timeoutMs: Int): TcpBannerInfo? {
        val ssl = diagSslContext.socketFactory.createSocket(plainSocket, hostHeader, plainSocket.port, false) as SSLSocket
        return try {
            ssl.soTimeout = timeoutMs
            if (LanProtocolCodecs.isDnsHostHeader(hostHeader)) {
                ssl.sslParameters = ssl.sslParameters.apply { serverNames = listOf(SNIHostName(hostHeader)) }
            }
            ssl.startHandshake()
            val cert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate ?: return null
            val cn = LanProtocolCodecs.parseX500CommonName(cert.subjectX500Principal.name)
            val issuer = LanProtocolCodecs.parseX500CommonName(cert.issuerX500Principal.name)
            val banner = cn.ifEmpty { issuer }.take(96)
            if (banner.isEmpty()) null else TcpBannerInfo("TLS", "CN=$banner", tlsCommonName = cn, tlsIssuer = issuer)
        } finally {
            runCatching { ssl.close() }
        }
    }
}
