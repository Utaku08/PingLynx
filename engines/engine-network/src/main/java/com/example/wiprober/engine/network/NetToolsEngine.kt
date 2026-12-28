package com.example.wiprober.engine.network

import android.os.SystemClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class PingHopResult(val seq: Int, val ip: String, val rttMs: Double?, val ttl: Int?, val reachable: Boolean)

data class PingStats(
    val sent: Int, val received: Int, val lossPercent: Double,
    val minMs: Double?, val avgMs: Double?, val maxMs: Double?, val mdevMs: Double?
)

data class PingProgress(
    val host: String, val resolvedIp: String?, val samples: List<PingHopResult>,
    val stats: PingStats, val isComplete: Boolean, val error: String? = null
)

data class TracerouteHop(
    val ttl: Int, val ip: String?, val hostname: String? = null,
    val rttMs: Double?, val reachedTarget: Boolean, val timedOut: Boolean
)

data class DnsLookupResult(
    val query: String, val ipv4Addresses: List<String>, val ipv6Addresses: List<String>,
    val ptrRecords: List<String>, val elapsedMs: Long, val error: String? = null
)

data class WolResult(val macAddress: String, val broadcastIp: String, val port: Int, val packetBytes: Int)

/** Pure JVM-testable validators, statistics, parsers, and WoL packet builder. */
object NetToolsParsers {
    private val HOST_REGEX = Regex("^[A-Za-z0-9._:-]{1,253}$")
    private val TIME_REGEX = Regex("time[=<]\\s*([0-9]+(?:\\.[0-9]+)?)\\s*ms", RegexOption.IGNORE_CASE)
    private val TTL_REGEX = Regex("ttl=([0-9]+)", RegexOption.IGNORE_CASE)
    private val FROM_IP_REGEX = Regex("(?:from|From)\\s+(?:[^\\s(]+\\s*\\()?([0-9a-fA-F.:]+)\\)?")
    private val MAC_HEX_REGEX = Regex("^[0-9A-Fa-f]{12}$")

    fun isValidHost(host: String): Boolean {
        val h = host.trim()
        return h.isNotEmpty() && !h.startsWith('-') && HOST_REGEX.matches(h)
    }

    fun isValidIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    fun computePingStats(rttsMs: List<Double>, sent: Int): PingStats {
        val safeSent = sent.coerceAtLeast(0)
        val valid = rttsMs.filter { it.isFinite() && it >= 0.0 }
        val recv = valid.size
        val loss = if (safeSent == 0) 0.0 else ((safeSent - recv).coerceAtLeast(0) * 100.0) / safeSent
        if (recv == 0) return PingStats(safeSent, 0, loss, null, null, null, null)
        val avg = valid.average()
        val variance = valid.sumOf { (it - avg) * (it - avg) } / recv
        return PingStats(safeSent, recv, loss, valid.minOrNull(), avg, valid.maxOrNull(), sqrt(variance))
    }

    fun parsePingLine(output: String): Pair<Double?, Int?> =
        TIME_REGEX.find(output)?.groupValues?.getOrNull(1)?.toDoubleOrNull() to
            TTL_REGEX.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()

    fun parseTracerouteHop(ttl: Int, output: String, targetIp: String, fallbackElapsedMs: Double): TracerouteHop {
        val lower = output.lowercase(Locale.ROOT)
        val exceeded = "time to live exceeded" in lower || "exceed" in lower
        val received = "1 received" in lower || "1 packets received" in lower || "bytes from" in lower
        if (!exceeded && !received) {
            return TracerouteHop(ttl, null, null, null, reachedTarget = false, timedOut = true)
        }
        val hopIp = FROM_IP_REGEX.find(output)?.groupValues?.getOrNull(1)?.trimEnd(':')
        val (parsedRtt, _) = parsePingLine(output)
        val reached = !exceeded && (hopIp == null || hopIp == targetIp)
        return TracerouteHop(ttl, if (reached) (hopIp ?: targetIp) else hopIp, null, parsedRtt ?: fallbackElapsedMs, reached, false)
    }

    fun normalizeMac(mac: String): String? {
        val compact = mac.trim().replace(":", "").replace("-", "").replace(".", "")
        if (!MAC_HEX_REGEX.matches(compact)) return null
        val upper = compact.uppercase(Locale.ROOT)
        return (0 until 12 step 2).joinToString(":") { upper.substring(it, it + 2) }
    }

    fun buildWolMagicPacket(mac: String): ByteArray? {
        val norm = normalizeMac(mac) ?: return null
        val parts = norm.split(':')
        val macBytes = ByteArray(6) { i -> parts[i].toInt(16).toByte() }
        return ByteArray(102).also { pkt ->
            for (i in 0 until 6) pkt[i] = 0xFF.toByte()
            for (i in 0 until 16) System.arraycopy(macBytes, 0, pkt, 6 + i * 6, 6)
        }
    }
}

/** Built-in network diagnostics: Ping, TTL Traceroute, DNS A/AAAA/PTR Lookup, and Wake-on-LAN. */
class NetToolsEngine(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    fun ping(host: String, count: Int = 4, intervalMs: Long = 500L, timeoutMs: Int = 1_500): Flow<PingProgress> = flow {
        val cleanHost = host.trim()
        val safeCount = count.coerceIn(1, MAX_PING_COUNT)
        val safeInterval = intervalMs.coerceIn(100L, 5_000L)
        val safeTimeout = timeoutMs.coerceIn(200, 5_000)
        if (!NetToolsParsers.isValidHost(cleanHost)) {
            emit(PingProgress(cleanHost, null, emptyList(), PingStats(0, 0, 0.0, null, null, null, null), true, "Invalid host"))
            return@flow
        }
        val resolved = resolveAddress(cleanHost)
        val targetIp = resolved?.hostAddress
        if (resolved == null || targetIp == null) {
            emit(PingProgress(cleanHost, null, emptyList(), PingStats(0, 0, 0.0, null, null, null, null), true, "Unable to resolve $cleanHost"))
            return@flow
        }
        val pingBin = if (resolved is Inet6Address) "/system/bin/ping6" else "/system/bin/ping"
        val timeoutSec = ceil(safeTimeout / 1_000.0).toInt().coerceAtLeast(1)
        val samples = ArrayList<PingHopResult>(safeCount)
        val rtts = ArrayList<Double>(safeCount)
        for (seq in 1..safeCount) {
            val t0 = SystemClock.elapsedRealtime()
            val out = runPingProcess(listOf(pingBin, "-c", "1", "-W", timeoutSec.toString(), targetIp))
            val hop = if (out != null) {
                val (rtt, ttl) = NetToolsParsers.parsePingLine(out)
                val ok = rtt != null || "bytes from" in out.lowercase(Locale.ROOT)
                if (ok) PingHopResult(seq, targetIp, rtt ?: (SystemClock.elapsedRealtime() - t0).toDouble(), ttl, true)
                else PingHopResult(seq, targetIp, null, null, false)
            } else {
                val ok = try { resolved.isReachable(safeTimeout) } catch (_: IOException) { false }
                PingHopResult(seq, targetIp, if (ok) (SystemClock.elapsedRealtime() - t0).toDouble() else null, null, ok)
            }
            samples.add(hop)
            if (hop.reachable && hop.rttMs != null) rtts.add(hop.rttMs)
            emit(PingProgress(cleanHost, targetIp, samples.toList(), NetToolsParsers.computePingStats(rtts, seq), seq == safeCount))
            if (seq < safeCount) delay(safeInterval)
        }
    }.flowOn(dispatchers.io)

    fun traceroute(
        host: String, maxHops: Int = 20, timeoutMs: Int = 1_500, maxConsecutiveTimeouts: Int = 5
    ): Flow<TracerouteHop> = flow {
        val cleanHost = host.trim()
        if (!NetToolsParsers.isValidHost(cleanHost)) return@flow
        val resolved = resolveAddress(cleanHost) ?: return@flow
        val targetIp = resolved.hostAddress ?: return@flow
        val pingBin = if (resolved is Inet6Address) "/system/bin/ping6" else "/system/bin/ping"
        val timeoutSec = ceil(timeoutMs.coerceIn(300, 5_000) / 1_000.0).toInt().coerceAtLeast(1)
        val limit = maxHops.coerceIn(1, MAX_TRACEROUTE_HOPS)
        var consecutiveTimeouts = 0
        for (ttl in 1..limit) {
            val t0 = SystemClock.elapsedRealtime()
            val out = runPingProcess(listOf(pingBin, "-c", "1", "-t", ttl.toString(), "-W", timeoutSec.toString(), targetIp))
            val elapsed = (SystemClock.elapsedRealtime() - t0).toDouble()
            val hop = if (out != null) NetToolsParsers.parseTracerouteHop(ttl, out, targetIp, elapsed)
            else TracerouteHop(ttl, null, null, null, reachedTarget = false, timedOut = true)
            val namedHop = if (hop.ip != null) {
                val ptr = runCatching { InetAddress.getByName(hop.ip).canonicalHostName }.getOrNull()
                if (ptr != null && ptr != hop.ip) hop.copy(hostname = ptr) else hop
            } else hop
            emit(namedHop)
            if (namedHop.reachedTarget) break
            consecutiveTimeouts = if (namedHop.timedOut) consecutiveTimeouts + 1 else 0
            if (consecutiveTimeouts >= maxConsecutiveTimeouts.coerceAtLeast(1)) break
        }
    }.flowOn(dispatchers.io)

    suspend fun dnsLookup(host: String, timeoutMs: Int = 3_000): DnsLookupResult = withContext(dispatchers.io) {
        val cleanHost = host.trim()
        val t0 = SystemClock.elapsedRealtime()
        if (!NetToolsParsers.isValidHost(cleanHost)) {
            return@withContext DnsLookupResult(cleanHost, emptyList(), emptyList(), emptyList(), 0L, "Invalid host")
        }
        val result = withTimeoutOrNull(timeoutMs.coerceIn(300, 5_000).toLong()) {
            try {
                val addrs = InetAddress.getAllByName(cleanHost)
                val v4 = addrs.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.distinct()
                val v6 = addrs.filterIsInstance<Inet6Address>().mapNotNull { it.hostAddress }.distinct()
                val ptr = addrs.mapNotNull { addr -> addr.canonicalHostName.takeIf { it != addr.hostAddress && it.isNotBlank() } }.distinct()
                DnsLookupResult(cleanHost, v4, v6, ptr, (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L))
            } catch (e: IOException) {
                DnsLookupResult(cleanHost, emptyList(), emptyList(), emptyList(), (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L), e.message ?: "DNS error")
            }
        }
        result ?: DnsLookupResult(cleanHost, emptyList(), emptyList(), emptyList(), (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L), "DNS timeout")
    }

    suspend fun sendWakeOnLan(
        macAddress: String, broadcastIp: String = "255.255.255.255", port: Int = 9
    ): AppResult<WolResult> = withContext(dispatchers.io) {
        val normMac = NetToolsParsers.normalizeMac(macAddress)
            ?: return@withContext AppResult.Failure(ErrorCode.INVALID_INPUT, "Invalid MAC address")
        val packetBytes = NetToolsParsers.buildWolMagicPacket(normMac)
            ?: return@withContext AppResult.Failure(ErrorCode.INVALID_INPUT, "Unable to build magic packet")
        val cleanIp = broadcastIp.trim()
        if (!NetToolsParsers.isValidIpv4(cleanIp)) {
            return@withContext AppResult.Failure(ErrorCode.INVALID_INPUT, "Invalid IPv4 broadcast address")
        }
        val safePort = port.coerceIn(1, 65535)
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 1_500
                socket.broadcast = true
                socket.send(DatagramPacket(packetBytes, packetBytes.size, InetAddress.getByName(cleanIp), safePort))
            }
            AppResult.Success(WolResult(normMac, cleanIp, safePort, packetBytes.size))
        } catch (c: CancellationException) {
            throw c
        } catch (e: IOException) {
            AppResult.Failure(ErrorCode.IO_FAILURE, e.message ?: "Wake-on-LAN send failed", e)
        }
    }

    private fun resolveAddress(host: String): InetAddress? = try { InetAddress.getByName(host) } catch (_: IOException) { null }

    private fun runPingProcess(command: List<String>): String? {
        var process: Process? = null
        return try {
            process = ProcessBuilder(command).redirectErrorStream(true).start()
            val buf = CharArray(MAX_PROCESS_OUTPUT_CHARS)
            val sb = StringBuilder()
            process.inputStream.bufferedReader().use { reader ->
                while (sb.length < MAX_PROCESS_OUTPUT_CHARS) {
                    val n = reader.read(buf, 0, minOf(buf.size, MAX_PROCESS_OUTPUT_CHARS - sb.length))
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
            }
            process.waitFor()
            sb.toString()
        } catch (c: CancellationException) {
            throw c
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } finally {
            process?.destroyForcibly()
        }
    }

    /**
     * Lightweight gateway fallback used when ICMP echo is filtered:
     * tries TCP connect on ports 53/80/443 (connect or RST proves reachability),
     * then inspects the local ARP table for an active non-zero MAC entry.
     */
    suspend fun probeGatewayFallback(
        gatewayIp: String,
        timeoutMs: Int = 300,
        arpTableProvider: () -> String? = ::readProcArp
    ): Double? = withContext(dispatchers.io) {
        val cleanIp = gatewayIp.trim()
        if (!NetToolsParsers.isValidHost(cleanIp)) return@withContext null
        val safeTimeout = timeoutMs.coerceIn(100, 1_000)
        for (port in GATEWAY_FALLBACK_PORTS) {
            val t0 = System.nanoTime()
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(cleanIp, port), safeTimeout)
                }
                return@withContext ((System.nanoTime() - t0) / 1_000_000.0).coerceAtLeast(0.5)
            } catch (_: ConnectException) {
                // TCP RST from the gateway proves L3/L4 reachability.
                return@withContext ((System.nanoTime() - t0) / 1_000_000.0).coerceAtLeast(0.5)
            } catch (_: IOException) {
                // Try next port or ARP fallback.
            }
        }
        val arp = arpTableProvider() ?: return@withContext null
        val matched = arp.lineSequence().any { line ->
            val cols = line.trim().split(WHITESPACE_REGEX)
            cols.size >= 4 && cols[0] == cleanIp && cols[3] != ZERO_MAC
        }
        if (matched) 1.0 else null
    }

    private fun readProcArp(): String? = runCatching {
        java.io.File("/proc/net/arp").takeIf { it.canRead() }?.readText()
    }.getOrNull()

    companion object {
        private const val MAX_PING_COUNT = 50
        private const val MAX_TRACEROUTE_HOPS = 30
        private const val MAX_PROCESS_OUTPUT_CHARS = 4_096
        private const val ZERO_MAC = "00:00:00:00:00:00"
        private val GATEWAY_FALLBACK_PORTS = intArrayOf(53, 80, 443)
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
