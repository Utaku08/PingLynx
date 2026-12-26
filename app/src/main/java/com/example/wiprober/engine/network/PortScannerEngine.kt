package com.example.wiprober.engine.network

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 3-state TCP port reachability status. */
enum class PortStatus { OPEN, CLOSED, FILTERED }

/** Per-port probe result covering OPEN, CLOSED, and FILTERED outcomes. */
data class PortProbeResult(
    val port: Int,
    val status: PortStatus,
    val serviceName: String,
    val banner: String = "",
    val latencyMs: Int,
    val tlsCommonName: String = "",
    val httpTitle: String = ""
)

/** Single open TCP port discovered during a scan. */
data class OpenPortResult(
    val port: Int,
    val serviceName: String,
    val banner: String = "",
    val latencyMs: Int,
    val status: PortStatus = PortStatus.OPEN,
    val tlsCommonName: String = "",
    val httpTitle: String = ""
)

/** Incremental or final snapshot emitted by [PortScannerEngine.scan]. */
data class PortScanProgress(
    val host: String,
    val scannedCount: Int,
    val totalCount: Int,
    val openPorts: List<OpenPortResult>,
    val isComplete: Boolean,
    val elapsedMs: Long,
    val error: String? = null,
    val portResults: List<PortProbeResult> = emptyList(),
    val closedCount: Int = 0,
    val filteredCount: Int = 0
)

/** Pure JVM-testable service mapping, target validation, and banner heuristics. */
object PortServiceCatalog {
    val COMMON_INFRA_PORTS: List<Int> = listOf(
        22, 23, 53, 80, 139, 161, 443, 445, 554, 1883, 3389, 5201, 8080, 8443, 9100
    )
    const val MAX_PORTS_PER_SCAN = 1_024
    private const val MAX_HOST_LEN = 253
    private val HOST_REGEX = Regex("^[A-Za-z0-9._:-]+$")
    private val BANNER_PUSH_PORTS = setOf(21, 22, 23, 25, 110, 143)
    private val HTTP_PROBE_PORTS = setOf(80, 8080, 8000, 8888)
    private val TLS_PROBE_PORTS = setOf(443, 8443, 636, 993, 995, 8006)

    fun isValidTarget(host: String): Boolean {
        val h = host.trim()
        return h.isNotEmpty() && h.length <= MAX_HOST_LEN && !h.startsWith('-') && HOST_REGEX.matches(h)
    }

    fun buildPortList(
        settingsPorts: List<Int>,
        customRange: IntRange? = null,
        includeCommon: Boolean = true
    ): List<Int> {
        val merged = LinkedHashSet<Int>()
        if (includeCommon) merged.addAll(COMMON_INFRA_PORTS)
        for (p in settingsPorts) if (p in 1..65535) merged.add(p)
        if (customRange != null && !customRange.isEmpty()) {
            val lo = customRange.first.coerceIn(1, 65535)
            val hi = customRange.last.coerceIn(1, 65535)
            if (lo <= hi) {
                var p = lo
                while (p <= hi && merged.size < MAX_PORTS_PER_SCAN) {
                    merged.add(p)
                    p++
                }
            }
        }
        return merged.toList().sorted().take(MAX_PORTS_PER_SCAN)
    }

    fun serviceNameFor(port: Int): String = when (port) {
        21 -> "FTP"
        22 -> "SSH"
        23 -> "Telnet"
        25 -> "SMTP"
        53 -> "DNS"
        80 -> "HTTP"
        139 -> "NetBIOS-SSN"
        161 -> "SNMP"
        443 -> "HTTPS"
        445 -> "SMB"
        554 -> "RTSP"
        1883 -> "MQTT"
        3306 -> "MySQL"
        3389 -> "RDP"
        5201 -> "iperf3"
        5432 -> "PostgreSQL"
        6379 -> "Redis"
        8080 -> "HTTP-Alt"
        8443 -> "HTTPS-Alt"
        9100 -> "JetDirect"
        27017 -> "MongoDB"
        else -> "TCP/$port"
    }

    fun guessServiceFromBanner(port: Int, rawBanner: String?): String {
        val b = rawBanner?.lowercase().orEmpty()
        return when {
            "openssh" in b -> "SSH (OpenSSH)"
            "dropbear" in b -> "SSH (Dropbear)"
            "unifi" in b -> "UniFi"
            "mikrotik" in b || "routeros" in b -> "MikroTik"
            "nginx" in b -> "HTTP (nginx)"
            "apache" in b -> "HTTP (Apache)"
            "caddy" in b -> "HTTP (Caddy)"
            "iis" in b -> "HTTP (IIS)"
            "rtsp/" in b -> "RTSP"
            "jetdirect" in b || "hp laserjet" in b -> "JetDirect"
            "mqtt" in b -> "MQTT"
            "cn=" in b -> "HTTPS (TLS)"
            else -> serviceNameFor(port)
        }
    }

    fun sanitizeBanner(raw: String, maxLen: Int = 96): String {
        val sb = StringBuilder(minOf(raw.length, maxLen))
        var lastSpace = false
        for (i in 0 until raw.length) {
            if (sb.length >= maxLen) break
            val c = raw[i]
            if (c.code in 0x20..0x7E) {
                if (c == ' ') {
                    if (!lastSpace && sb.isNotEmpty()) {
                        sb.append(' ')
                        lastSpace = true
                    }
                } else {
                    sb.append(c)
                    lastSpace = false
                }
            } else if ((c == '\r' || c == '\n' || c == '\t') && !lastSpace && sb.isNotEmpty()) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trim()
    }

    fun isTlsProbePort(port: Int): Boolean = port in TLS_PROBE_PORTS

    fun classifySocketException(error: IOException): PortStatus = when (error) {
        is SocketTimeoutException, is NoRouteToHostException -> PortStatus.FILTERED
        is ConnectException -> {
            val msg = error.message?.lowercase().orEmpty()
            if ("refused" in msg || "econnrefused" in msg) PortStatus.CLOSED else PortStatus.FILTERED
        }
        else -> PortStatus.FILTERED
    }

    internal fun isBannerPushPort(port: Int): Boolean = port in BANNER_PUSH_PORTS
    internal fun isHttpProbePort(port: Int): Boolean = port in HTTP_PROBE_PORTS
}

/**
 * Bounded async TCP connect port scanner with lightweight banner grabbing and cooperative cancellation.
 */
class PortScannerEngine(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    fun scan(
        host: String,
        settings: MapperSettings = MapperSettings(),
        customRange: IntRange? = null,
        includeCommonPorts: Boolean = true,
        grabBanner: Boolean = true,
        concurrencyOverride: Int? = null
    ): Flow<PortScanProgress> = channelFlow {
        val cleanHost = host.trim()
        val s = settings.sanitized()
        val startedMs = nowMs()
        if (!PortServiceCatalog.isValidTarget(cleanHost)) {
            send(PortScanProgress(cleanHost, 0, 0, emptyList(), true, 0L, "Invalid target host"))
            return@channelFlow
        }
        val ports = PortServiceCatalog.buildPortList(s.lanTcpPorts, customRange, includeCommonPorts)
        if (ports.isEmpty()) {
            send(PortScanProgress(cleanHost, 0, 0, emptyList(), true, 0L, "No valid ports"))
            return@channelFlow
        }
        val address = try {
            InetAddress.getByName(cleanHost)
        } catch (e: IOException) {
            send(
                PortScanProgress(
                    cleanHost, 0, ports.size, emptyList(), true,
                    elapsedSince(startedMs), "Unable to resolve $cleanHost"
                )
            )
            return@channelFlow
        }

        val timeoutMs = s.lanTimeoutMs.coerceIn(150, 2_000)
        val concurrency = (concurrencyOverride ?: s.lanConcurrency).coerceIn(1, MAX_CONCURRENCY)
        val semaphore = Semaphore(concurrency)
        val openMap = ConcurrentHashMap<Int, OpenPortResult>()
        val resultsMap = ConcurrentHashMap<Int, PortProbeResult>()
        val closedCount = AtomicInteger(0)
        val filteredCount = AtomicInteger(0)
        val scanned = AtomicInteger(0)

        fun snapshot(done: Boolean) = PortScanProgress(
            host = cleanHost,
            scannedCount = scanned.get(),
            totalCount = ports.size,
            openPorts = openMap.values.sortedBy { it.port },
            isComplete = done,
            elapsedMs = elapsedSince(startedMs),
            portResults = resultsMap.values.sortedBy { it.port },
            closedCount = closedCount.get(),
            filteredCount = filteredCount.get()
        )

        coroutineScope {
            for (port in ports) {
                launch {
                    val result = semaphore.withPermit {
                        probePort(address, cleanHost, port, timeoutMs, grabBanner)
                    }
                    resultsMap[port] = result
                    when (result.status) {
                        PortStatus.OPEN -> openMap[port] = OpenPortResult(
                            port = result.port, serviceName = result.serviceName,
                            banner = result.banner, latencyMs = result.latencyMs,
                            status = PortStatus.OPEN, tlsCommonName = result.tlsCommonName,
                            httpTitle = result.httpTitle
                        )
                        PortStatus.CLOSED -> closedCount.incrementAndGet()
                        PortStatus.FILTERED -> filteredCount.incrementAndGet()
                    }
                    val count = scanned.incrementAndGet()
                    if (result.status == PortStatus.OPEN || count % EMIT_EVERY_PORTS == 0) {
                        trySend(snapshot(done = false))
                    }
                }
            }
        }
        send(snapshot(done = true))
    }.flowOn(dispatchers.io)

    suspend fun scanOnce(
        host: String,
        settings: MapperSettings = MapperSettings(),
        customRange: IntRange? = null,
        includeCommonPorts: Boolean = true,
        grabBanner: Boolean = true,
        concurrencyOverride: Int? = null
    ): PortScanProgress = scan(
        host = host,
        settings = settings,
        customRange = customRange,
        includeCommonPorts = includeCommonPorts,
        grabBanner = grabBanner,
        concurrencyOverride = concurrencyOverride
    ).last()

    private fun probePort(
        address: InetAddress,
        hostHeader: String,
        port: Int,
        timeoutMs: Int,
        grabBanner: Boolean
    ): PortProbeResult {
        val t0 = nowMs()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                val latency = (nowMs() - t0).toInt().coerceAtLeast(0)
                val info = if (grabBanner && (
                        PortServiceCatalog.isBannerPushPort(port) ||
                            PortServiceCatalog.isHttpProbePort(port) ||
                            PortServiceCatalog.isTlsProbePort(port)
                        )
                ) {
                    LanProtocolProbes.grabTcpBannerOnSocket(
                        socket, hostHeader, port, minOf(timeoutMs, MAX_BANNER_TIMEOUT_MS)
                    )
                } else null
                val banner = info?.banner.orEmpty()
                PortProbeResult(
                    port = port,
                    status = PortStatus.OPEN,
                    serviceName = PortServiceCatalog.guessServiceFromBanner(port, banner),
                    banner = banner,
                    latencyMs = latency,
                    tlsCommonName = info?.tlsCommonName.orEmpty(),
                    httpTitle = info?.httpTitle.orEmpty()
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: IOException) {
            val latency = (nowMs() - t0).toInt().coerceAtLeast(0)
            PortProbeResult(
                port = port,
                status = PortServiceCatalog.classifySocketException(e),
                serviceName = PortServiceCatalog.serviceNameFor(port),
                latencyMs = latency
            )
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private fun elapsedSince(startMs: Long): Long = (nowMs() - startMs).coerceAtLeast(0L)

    companion object {
        private const val MAX_CONCURRENCY = 64
        private const val MAX_BANNER_TIMEOUT_MS = LanProtocolProbes.MAX_PROBE_TIMEOUT_MS
        private const val EMIT_EVERY_PORTS = 8
    }
}
