package com.example.wiprober.engine.network

import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.data.db.LanHostRecord
import com.example.wiprober.mapper.engine.LanDiscoveryProtocol
import java.nio.charset.StandardCharsets

data class NetBiosInfo(val hostname: String, val mac: String?)
data class UbntDeviceInfo(
    val ip: String?, val mac: String?, val hostname: String,
    val model: String, val firmware: String, val vendor: String
)
data class SsdpInfo(val server: String, val serviceType: String, val location: String)

/** Merged discovery record for one active LAN host (never relies on `/proc/net/arp`). */
data class DiscoveredLanHost(
    val ip: String, val mac: String? = null, val hostname: String = "", val vendor: String = "",
    val serviceTags: Set<String> = emptySet(), val openPorts: Set<Int> = emptySet(),
    val rttMs: Int? = null, val discoveredBy: Set<LanDiscoveryProtocol> = emptySet(),
    val lastSeenMs: Long = System.currentTimeMillis(),
    val ipv6Addresses: Set<String> = emptySet(),
    val snmpSysName: String = "",
    val snmpSysDescr: String = "",
    val banners: Map<Int, String> = emptyMap()
) {
    fun toRecord(): LanHostRecord =
        LanHostRecord(ip, mac, hostname, vendor, serviceTags.sorted(), openPorts.sorted(), lastSeenMs)
}

data class LanDiscoveryProgress(
    val cidr: String, val scannedCount: Int, val totalCount: Int,
    val hosts: List<DiscoveredLanHost>, val isComplete: Boolean,
    val elapsedMs: Long, val activeProtocols: Set<LanDiscoveryProtocol>, val error: String? = null
)

/** Pure JVM-testable CIDR & binary protocol parsers for LAN discovery. */
object LanDiscoveryParsers {
    private const val MAX_HEADER_LEN = 120
    private val NBSTAT_TAIL = byteArrayOf(
        0x20, 0x43, 0x4B, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
        0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
        0x41, 0x00, 0x00, 0x21, 0x00, 0x01
    )

    fun parseIpv4ToInt(ip: String): Int? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var acc = 0
        for (p in parts) {
            val o = p.toIntOrNull() ?: return null
            if (o !in 0..255) return null
            acc = (acc shl 8) or o
        }
        return acc
    }

    fun intToIpv4(v: Int): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    fun parseCidr(cidr: String, maxHosts: Int = 1_022): List<String> {
        val (ipInt, mask) = parseCidrBounds(cidr) ?: return emptyList()
        val first = (ipInt and mask).toLong() + 1L
        val last = ((ipInt and mask) or mask.inv()).toLong() - 1L
        if (last < first) return emptyList()
        return List(minOf((last - first + 1L).toInt(), maxHosts.coerceAtLeast(1))) { i ->
            intToIpv4((first + i).toInt())
        }
    }

    fun broadcastForCidr(cidr: String): String? =
        parseCidrBounds(cidr)?.let { (ip, mask) -> intToIpv4((ip and mask) or mask.inv()) }

    private fun parseCidrBounds(cidr: String): Pair<Int, Int>? {
        val slash = cidr.indexOf('/').takeIf { it in 1 until cidr.length - 1 } ?: return null
        val ipInt = parseIpv4ToInt(cidr.substring(0, slash)) ?: return null
        val prefix = cidr.substring(slash + 1).trim().toIntOrNull() ?: return null
        return if (prefix in 16..30) ipInt to ((-1) shl (32 - prefix)) else null
    }

    fun buildNetBiosStatQuery(txId: Int = 0x1337): ByteArray = ByteArray(50).also { buf ->
        buf[0] = ((txId ushr 8) and 0xFF).toByte()
        buf[1] = (txId and 0xFF).toByte()
        buf[5] = 0x01
        System.arraycopy(NBSTAT_TAIL, 0, buf, 12, NBSTAT_TAIL.size)
    }

    fun parseNetBiosStatResponse(data: ByteArray, length: Int): NetBiosInfo? {
        val end = minOf(length, data.size)
        if (end < 57) return null
        var idx = 12
        while (idx < end && data[idx].toInt() != 0) {
            val l = data[idx].toInt() and 0xFF
            if (l == 0xC0 || idx + 1 + l > end) { idx += 2; break }
            idx += 1 + l
        }
        if (idx < end && data[idx].toInt() == 0) idx++
        idx += 10
        if (idx >= end) return null
        val numNames = data[idx++].toInt() and 0xFF
        var hostname = ""
        repeat(numNames) {
            if (idx + 18 <= end) {
                val suffix = data[idx + 15].toInt() and 0xFF
                val flags = ((data[idx + 16].toInt() and 0xFF) shl 8) or (data[idx + 17].toInt() and 0xFF)
                if (hostname.isEmpty() && suffix == 0x00 && (flags and 0x8000) == 0) {
                    hostname = String(data, idx, 15, StandardCharsets.US_ASCII).trim()
                }
                idx += 18
            }
        }
        val mac = if (idx + 6 <= end) formatMacIfNonZero(data, idx) else null
        return if (hostname.isNotEmpty() || mac != null) NetBiosInfo(hostname, mac) else null
    }

    fun buildUbntDiscoveryProbe(): ByteArray = byteArrayOf(0x01, 0x00, 0x00, 0x00)

    fun parseUbntDiscoveryResponse(
        data: ByteArray, length: Int, ouiRepo: OuiLookupRepository? = null, resolveOui: Boolean = true
    ): UbntDeviceInfo? {
        val end = minOf(length, data.size)
        if (end < 4 || (data[0].toInt() and 0xFF) != 0x01) return null
        val payloadLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val limit = minOf(end, 4 + payloadLen)
        var off = 4
        var mac: String? = null
        var ip: String? = null
        var hostname = ""
        var model = ""
        var firmware = ""
        while (off + 3 <= limit) {
            val type = data[off].toInt() and 0xFF
            val len = ((data[off + 1].toInt() and 0xFF) shl 8) or (data[off + 2].toInt() and 0xFF)
            off += 3
            if (off + len > limit) break
            when (type) {
                0x01 -> if (len == 6) mac = formatMacIfNonZero(data, off)
                0x02 -> if (len == 10) {
                    if (mac == null) mac = formatMacIfNonZero(data, off)
                    ip = "${data[off + 6].toInt() and 0xFF}.${data[off + 7].toInt() and 0xFF}.${data[off + 8].toInt() and 0xFF}.${data[off + 9].toInt() and 0xFF}"
                }
                0x03 -> firmware = safeAscii(data, off, len)
                0x0B -> hostname = safeAscii(data, off, len)
                0x0C -> if (model.isEmpty()) model = safeAscii(data, off, len)
                0x14 -> model = safeAscii(data, off, len)
            }
            off += len
        }
        if (mac == null && ip == null && hostname.isEmpty() && model.isEmpty()) return null
        return UbntDeviceInfo(ip, mac, hostname, model, firmware, ouiRepo?.lookupVendor(mac, resolveOui) ?: "Ubiquiti")
    }

    fun parseSsdpResponse(raw: String): SsdpInfo? {
        if (!raw.startsWith("HTTP/1.", true) && !raw.startsWith("NOTIFY", true)) return null
        var server = ""
        var st = ""
        var location = ""
        for (line in raw.lineSequence()) {
            val colon = line.indexOf(':').takeIf { it > 0 } ?: continue
            val value = line.substring(colon + 1).trim().take(MAX_HEADER_LEN)
            when (line.substring(0, colon).trim().uppercase()) {
                "SERVER" -> if (server.isEmpty()) server = value
                "ST", "NT" -> if (st.isEmpty()) st = value
                "LOCATION" -> if (location.isEmpty()) location = value
            }
        }
        return if (server.isNotEmpty() || st.isNotEmpty() || location.isNotEmpty()) SsdpInfo(server, st, location) else null
    }

    private fun formatMacIfNonZero(data: ByteArray, offset: Int): String? {
        if ((0 until 6).all { data[offset + it].toInt() == 0 }) return null
        val hex = "0123456789ABCDEF"
        return String(CharArray(17) { i ->
            if (i % 3 == 2) ':' else {
                val b = data[offset + i / 3].toInt() and 0xFF
                hex[if (i % 3 == 0) b ushr 4 else b and 0x0F]
            }
        })
    }

    private fun safeAscii(data: ByteArray, offset: Int, len: Int): String =
        PortServiceCatalog.sanitizeBanner(String(data, offset, len, StandardCharsets.UTF_8), 64)
}
