package com.example.wiprober.engine.privacy

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class CameraProtocol { ONVIF, RTSP, HIKVISION_SDK, DAHUA_P2P, XIONGMAI_P2P, TUTK_P2P, RTMP, HTTP_CAM }

data class DetectedCameraCandidate(
    val ip: String, val protocols: Set<CameraProtocol>, val openCameraPorts: Set<Int>,
    val serverBanner: String = "", val onvifXAddr: String = "",
    val confidencePercent: Int, val evidenceTags: List<String>
)

data class CameraSweepProgress(
    val scannedHosts: Int,
    val totalHosts: Int,
    val candidates: List<DetectedCameraCandidate>,
    val isComplete: Boolean,
    val error: String? = null
)

/** Pure JVM protocol parsers and strict RFC1918/link-local SSRF guard for local camera sweeps. */
object CameraSweepParsers {
    /** Rejects public, loopback, and multicast addresses; allows RFC1918 & `169.254.0.0/16` only. */
    fun isPrivateOrLinkLocalIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        val o2 = parts[2].toIntOrNull() ?: return false
        val o3 = parts[3].toIntOrNull() ?: return false
        if (o0 !in 0..255 || o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255) return false
        return o0 == 10 || (o0 == 172 && o1 in 16..31) || (o0 == 192 && o1 == 168) || (o0 == 169 && o1 == 254)
    }

    /**
     * Self-contained CIDR expander enforcing strict RFC1918/link-local SSRF guard.
     * Rejects public CIDRs (e.g. `8.8.8.8/24`), loopback, and malformed masks.
     */
    fun parsePrivateCidr(cidr: String, maxHosts: Int = 512): List<String> {
        val trimmed = cidr.trim()
        val slash = trimmed.indexOf('/')
        val ipPart = if (slash > 0) trimmed.substring(0, slash) else trimmed
        val prefix = if (slash > 0) trimmed.substring(slash + 1).toIntOrNull() ?: return emptyList() else 24
        if (prefix !in 16..32) return emptyList()
        if (!isPrivateOrLinkLocalIpv4(ipPart)) return emptyList()
        val octets = ipPart.split('.').map { it.toIntOrNull() ?: return emptyList() }
        val ipLong = ((octets[0].toLong() shl 24) or (octets[1].toLong() shl 16) or
            (octets[2].toLong() shl 8) or octets[3].toLong()) and 0xFFFFFFFFL
        val mask = if (prefix == 0) 0L else ((0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL)
        val network = ipLong and mask
        val broadcast = network or (mask.inv() and 0xFFFFFFFFL)
        if (prefix >= 31) {
            return (network..broadcast).map(::longToIpv4).filter(::isPrivateOrLinkLocalIpv4)
        }
        val first = network + 1L
        val last = broadcast - 1L
        val count = minOf((last - first + 1L).coerceAtLeast(0L), maxHosts.coerceIn(1, 1024).toLong()).toInt()
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            val addr = longToIpv4(first + i)
            if (isPrivateOrLinkLocalIpv4(addr)) out.add(addr)
        }
        return out
    }

    fun buildOnvifProbePayload(messageId: String = UUID.randomUUID().toString()): ByteArray {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
<e:Header><w:MessageID>uuid:$messageId</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04/discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>
<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>
</e:Envelope>"""
        return xml.toByteArray(StandardCharsets.UTF_8)
    }

    fun parseOnvifProbeMatch(xml: String): Pair<String, String>? {
        val xAddr = extractXmlTag(xml, "XAddrs")
        val scopes = extractXmlTag(xml, "Scopes")
        if (xAddr.isEmpty() && scopes.isEmpty()) return null
        return xAddr.take(160) to scopes.take(160)
    }

    fun buildRtspOptionsRequest(): ByteArray =
        "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: PingLynx\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)

    fun parseRtspOptionsResponse(raw: String): String? {
        if (!raw.startsWith("RTSP/1.", ignoreCase = true)) return null
        val server = raw.lineSequence()
            .firstOrNull { it.startsWith("Server:", ignoreCase = true) }
            ?.substringAfter(':', "")
            ?.trim()
            .orEmpty()
        return server.take(96)
    }

    private fun longToIpv4(v: Long): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    private fun extractXmlTag(xml: String, localName: String): String {
        val regex = Regex("""<(?:\w+:)?$localName[^>]*>([^<]{1,256})</(?:\w+:)?$localName>""", RegexOption.IGNORE_CASE)
        return regex.find(xml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }
}

/** Read-only local subnet camera sweeper (ONVIF WS-Discovery, RTSP OPTIONS, P2P/SDK port probes). */
class LocalCameraSweepEngine(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    suspend fun sweepLocalSubnet(
        cidr: String,
        timeoutMs: Int = 350,
        concurrency: Int = 24
    ): List<DetectedCameraCandidate> = withContext(dispatchers.io) {
        val targets = CameraSweepParsers.parsePrivateCidr(cidr)
        if (targets.isEmpty()) return@withContext emptyList()

        val results = ConcurrentHashMap<String, DetectedCameraCandidate>()
        val sem = Semaphore(concurrency.coerceIn(1, 48))
        val safeTimeout = timeoutMs.coerceIn(120, 800)

        fun merge(ip: String, proto: CameraProtocol, port: Int?, banner: String = "", xAddr: String = "", tag: String) {
            mergeCandidate(results, ip, proto, port, banner, xAddr, tag)
        }

        coroutineScope {
            launch { runOnvifDiscovery(safeTimeout) { ip, xAddr -> merge(ip, CameraProtocol.ONVIF, 3702, xAddr = xAddr, tag = "ONVIF WS-Discovery") } }
            for (ip in targets) launch {
                sem.withPermit { probeCameraPorts(ip, safeTimeout, ::merge) }
            }
        }
        results.values.sortedByDescending { it.confidencePercent }
    }

    fun sweepLocalSubnetFlow(
        cidr: String,
        timeoutMs: Int = 350,
        concurrency: Int = 24
    ): Flow<CameraSweepProgress> = channelFlow {
        val targets = CameraSweepParsers.parsePrivateCidr(cidr)
        if (targets.isEmpty()) {
            send(CameraSweepProgress(0, 0, emptyList(), isComplete = true, error = "Refused non-private or invalid CIDR: $cidr"))
            return@channelFlow
        }
        val results = ConcurrentHashMap<String, DetectedCameraCandidate>()
        val scanned = AtomicInteger(0)
        val total = targets.size
        val sem = Semaphore(concurrency.coerceIn(1, 48))
        val safeTimeout = timeoutMs.coerceIn(120, 800)

        fun merge(ip: String, proto: CameraProtocol, port: Int?, banner: String = "", xAddr: String = "", tag: String) {
            mergeCandidate(results, ip, proto, port, banner, xAddr, tag)
        }

        coroutineScope {
            launch(dispatchers.io) {
                runOnvifDiscovery(safeTimeout) { ip, xAddr -> merge(ip, CameraProtocol.ONVIF, 3702, xAddr = xAddr, tag = "ONVIF WS-Discovery") }
            }
            for (ip in targets) launch(dispatchers.io) {
                sem.withPermit {
                    probeCameraPorts(ip, safeTimeout, ::merge)
                    val done = scanned.incrementAndGet()
                    if (done % 8 == 0 || done == total) {
                        send(CameraSweepProgress(done, total, results.values.sortedByDescending { it.confidencePercent }, isComplete = done == total))
                    }
                }
            }
        }
    }

    private fun mergeCandidate(
        results: ConcurrentHashMap<String, DetectedCameraCandidate>,
        ip: String, proto: CameraProtocol, port: Int?, banner: String, xAddr: String, tag: String
    ) {
        results.compute(ip) { _, cur ->
            val protos = cur?.protocols.orEmpty() + proto
            val ports = if (port != null) cur?.openCameraPorts.orEmpty() + port else cur?.openCameraPorts.orEmpty()
            val tags = (cur?.evidenceTags.orEmpty() + tag).distinct().take(10)
            val conf = (protos.size * 30 + ports.size * 12).coerceIn(30, 99)
            DetectedCameraCandidate(
                ip = ip,
                protocols = protos,
                openCameraPorts = ports,
                serverBanner = banner.ifEmpty { cur?.serverBanner.orEmpty() },
                onvifXAddr = xAddr.ifEmpty { cur?.onvifXAddr.orEmpty() },
                confidencePercent = conf,
                evidenceTags = tags
            )
        }
    }

    private fun runOnvifDiscovery(timeoutMs: Int, onFound: (String, String) -> Unit) {
        try {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val payload = CameraSweepParsers.buildOnvifProbePayload()
                val dest = InetAddress.getByName("239.255.255.250")
                sock.send(DatagramPacket(payload, payload.size, dest, 3702))
                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + 1_800L
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                    val ip = pkt.address?.hostAddress ?: continue
                    if (!CameraSweepParsers.isPrivateOrLinkLocalIpv4(ip)) continue
                    val xml = String(buf, 0, minOf(pkt.length, 2048), StandardCharsets.UTF_8)
                    val match = CameraSweepParsers.parseOnvifProbeMatch(xml) ?: continue
                    onFound(ip, match.first)
                }
            }
        } catch (_: IOException) { }
    }

    private fun probeCameraPorts(
        ip: String,
        timeoutMs: Int,
        merge: (String, CameraProtocol, Int?, String, String, String) -> Unit
    ) {
        if (!CameraSweepParsers.isPrivateOrLinkLocalIpv4(ip)) return
        val addr = try { InetAddress.getByName(ip) } catch (_: IOException) { return }
        for ((port, proto, label) in CAMERA_PORTS) {
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(addr, port), timeoutMs)
                    sock.soTimeout = timeoutMs
                    val banner = if (proto == CameraProtocol.RTSP) {
                        sock.getOutputStream().write(CameraSweepParsers.buildRtspOptionsRequest())
                        val buf = ByteArray(1024)
                        val n = sock.getInputStream().read(buf)
                        if (n > 0) CameraSweepParsers.parseRtspOptionsResponse(String(buf, 0, n, StandardCharsets.US_ASCII)).orEmpty()
                        else ""
                    } else ""
                    merge(ip, proto, port, banner, "", label)
                }
            } catch (_: IOException) { }
        }
    }

    companion object {
        private data class PortSpec(val port: Int, val proto: CameraProtocol, val label: String)
        private val CAMERA_PORTS = listOf(
            PortSpec(554, CameraProtocol.RTSP, "RTSP 554"),
            PortSpec(8554, CameraProtocol.RTSP, "RTSP 8554"),
            PortSpec(8000, CameraProtocol.HIKVISION_SDK, "Hikvision SDK 8000"),
            PortSpec(37777, CameraProtocol.DAHUA_P2P, "Dahua P2P 37777"),
            PortSpec(34567, CameraProtocol.XIONGMAI_P2P, "Xiongmai P2P 34567"),
            PortSpec(32100, CameraProtocol.TUTK_P2P, "TUTK P2P 32100"),
            PortSpec(8899, CameraProtocol.ONVIF, "ONVIF HTTP 8899"),
            PortSpec(1935, CameraProtocol.RTMP, "RTMP 1935")
        )
    }
}
