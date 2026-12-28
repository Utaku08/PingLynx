package com.example.wiprober.engine.network

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets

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
            writeTlv(0x02, byteArrayOf(0x00))
            writeTlv(0x02, byteArrayOf(0x00))
            writeTlv(0x30, varBinds.toByteArray())
        }.toByteArray()
        val msgBody = ByteArrayOutputStream().apply {
            writeTlv(0x02, byteArrayOf(0x01)) // SNMP v2c = 1
            writeTlv(0x04, cleanComm)
            writeTlv(0xA0, pduBody)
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
        if (pdu.tag != 0xA2) return null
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
        out.write(byteArrayOf(0x00, 0x0C, 0x00, 0x01))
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
            if (type == 12) {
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
        val line = raw.lineSequence().firstOrNull { it.trimStart().startsWith("SSH-", ignoreCase = true) }
            ?: raw.lineSequence().firstOrNull().orEmpty()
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
        var i = Regex("(?:^|,\\s*)CN=", RegexOption.IGNORE_CASE).find(principalName)?.range?.last?.plus(1) ?: return ""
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

    internal fun sanitize(raw: String, maxLen: Int): String = PortServiceCatalog.sanitizeBanner(raw, maxLen)

    private data class BerTlv(val tag: Int, val valueStart: Int, val valueLen: Int) {
        val valueEnd: Int get() = valueStart + valueLen
        val nextOffset: Int get() = valueStart + valueLen
    }

    private fun readTlv(data: ByteArray, offset: Int, limit: Int): BerTlv? {
        if (offset + 2 > limit) return null
        val tag = data[offset].toInt() and 0xFF
        val lenByte = data[offset + 1].toInt() and 0xFF
        var pos = offset + 2
        val len = if ((lenByte and 0x80) == 0) lenByte else {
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
