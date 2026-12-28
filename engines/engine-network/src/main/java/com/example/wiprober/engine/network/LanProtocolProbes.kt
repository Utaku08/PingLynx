package com.example.wiprober.engine.network

import android.os.SystemClock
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

/** Zero-dependency bounded network probes (`<= 500 ms` hard timeout ceiling, guaranteed close). */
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
        } catch (_: IOException) {
            null
        }
    }

    fun probeLlmnrPtr(ipv4: String, timeoutMs: Int = 350): LlmnrHostInfo? {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        val query = LanProtocolCodecs.buildLlmnrPtrQuery(ipv4) ?: return null
        val hostReply = try {
            DatagramSocket().use { sock ->
                sock.soTimeout = minOf(t, 250)
                sock.send(DatagramPacket(query, query.size, InetAddress.getByName(ipv4), LLMNR_PORT))
                val buf = ByteArray(1024)
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                LanProtocolCodecs.parseLlmnrPtrResponse(buf, pkt.length, 0x5355)
            }
        } catch (_: IOException) {
            null
        }
        if (!hostReply.isNullOrEmpty()) return LlmnrHostInfo(ipv4, hostReply)

        return try {
            MulticastSocket().use { sock ->
                sock.soTimeout = t
                sock.send(DatagramPacket(query, query.size, InetAddress.getByName(LLMNR_MULTICAST_IPV4), LLMNR_PORT))
                val buf = ByteArray(1024)
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val name = LanProtocolCodecs.parseLlmnrPtrResponse(buf, pkt.length, 0x5355) ?: return null
                LlmnrHostInfo(pkt.address?.hostAddress ?: ipv4, name)
            }
        } catch (_: IOException) {
            null
        }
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
                            found[clean] = Ipv6NeighborInfo(
                                clean, iface.name.orEmpty(), LanProtocolCodecs.deriveMacFromEui64(clean), isLocal = true
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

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
                    found[clean] = Ipv6NeighborInfo(
                        clean, peer.scopedInterface?.name.orEmpty(), LanProtocolCodecs.deriveMacFromEui64(clean), name, isLocal = false
                    )
                }
            }
        } catch (_: Exception) {
        }
        return found.values.toList()
    }

    fun grabTcpBanner(address: InetAddress, hostHeader: String, port: Int, timeoutMs: Int = 400): TcpBannerInfo? {
        val t = timeoutMs.coerceIn(100, MAX_PROBE_TIMEOUT_MS)
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), t)
                grabTcpBannerOnSocket(socket, hostHeader, port, t)
            }
        } catch (_: IOException) {
            null
        }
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
        } catch (_: IOException) {
            null
        }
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
