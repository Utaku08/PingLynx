package com.example.wiprober.engine.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.data.db.LanHostRecord
import com.example.wiprober.mapper.engine.LanDiscoveryProtocol
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.IOException
import java.net.*
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class NetBiosInfo(val hostname: String, val mac: String?)
data class UbntDeviceInfo(val ip: String?, val mac: String?, val hostname: String, val model: String, val firmware: String, val vendor: String)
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
    fun toRecord(): LanHostRecord = LanHostRecord(ip, mac, hostname, vendor, serviceTags.sorted(), openPorts.sorted(), lastSeenMs)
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
        val parts = ip.trim().split('.'); if (parts.size != 4) return null
        var acc = 0; for (p in parts) { val o = p.toIntOrNull() ?: return null; if (o !in 0..255) return null; acc = (acc shl 8) or o }
        return acc
    }
    fun intToIpv4(v: Int): String = "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
    fun parseCidr(cidr: String, maxHosts: Int = 1_022): List<String> {
        val (ipInt, mask) = parseCidrBounds(cidr) ?: return emptyList()
        val first = (ipInt and mask).toLong() + 1L; val last = ((ipInt and mask) or mask.inv()).toLong() - 1L
        if (last < first) return emptyList()
        return List(minOf((last - first + 1L).toInt(), maxHosts.coerceAtLeast(1))) { i -> intToIpv4((first + i).toInt()) }
    }
    fun broadcastForCidr(cidr: String): String? = parseCidrBounds(cidr)?.let { (ip, mask) -> intToIpv4((ip and mask) or mask.inv()) }
    private fun parseCidrBounds(cidr: String): Pair<Int, Int>? {
        val slash = cidr.indexOf('/').takeIf { it in 1 until cidr.length - 1 } ?: return null
        val ipInt = parseIpv4ToInt(cidr.substring(0, slash)) ?: return null
        val prefix = cidr.substring(slash + 1).trim().toIntOrNull() ?: return null
        return if (prefix in 16..30) ipInt to ((-1) shl (32 - prefix)) else null
    }

    fun buildNetBiosStatQuery(txId: Int = 0x1337): ByteArray = ByteArray(50).also { buf ->
        buf[0] = ((txId ushr 8) and 0xFF).toByte(); buf[1] = (txId and 0xFF).toByte(); buf[5] = 0x01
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
        var off = 4; var mac: String? = null; var ip: String? = null
        var hostname = ""; var model = ""; var firmware = ""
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
        var server = ""; var st = ""; var location = ""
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

private typealias HostMerger = (String, String?, String, String, Set<String>, Set<Int>, Int?, LanDiscoveryProtocol) -> Unit

/** Android 11+ safe parallel LAN discovery engine (ICMP/TCP, mDNS, SSDP, NetBIOS, Ubiquiti). */
class LanDiscoveryEngine(
    context: Context,
    private val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext

    fun detectLocalCidr(): String? = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork ?: return null) ?: return null
        val addr = lp.linkAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress } ?: return null
        addr.address.hostAddress?.let { "$it/${addr.prefixLength.coerceIn(24, 30)}" }
    } catch (_: SecurityException) { null }

    fun discover(settings: MapperSettings, cidrOverride: String? = null): Flow<LanDiscoveryProgress> = channelFlow {
        val s = settings.sanitized()
        val cidr = (cidrOverride ?: s.lanCidr).trim().ifEmpty { detectLocalCidr().orEmpty() }
        val protocols = s.lanProtocols
        val startedMs = SystemClock.elapsedRealtime()
        val targets = LanDiscoveryParsers.parseCidr(cidr)
        if (targets.isEmpty()) { send(LanDiscoveryProgress(cidr, 0, 0, emptyList(), true, 0L, protocols, "Invalid CIDR: $cidr")); return@channelFlow }
        val hosts = ConcurrentHashMap<String, DiscoveredLanHost>(); val scanned = AtomicInteger(0)
        val probeTimeoutMs = s.lanTimeoutMs.coerceIn(100, 450); val sweepLimitMs = minOf(s.lanTimeoutMs.toLong() * 2L, 900L)
        val semaphore = Semaphore(s.lanConcurrency.coerceIn(1, 128))
        val emitSnapshot = { done: Boolean ->
            LanDiscoveryProgress(
                cidr, scanned.get(), targets.size,
                hosts.values.sortedWith(compareBy<DiscoveredLanHost> { LanDiscoveryParsers.parseIpv4ToInt(it.ip) ?: Int.MAX_VALUE }.thenBy { it.ip }),
                done, (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(0L), protocols
            )
        }
        val mergeHost: HostMerger = { ip, mac, host, vendor, tags, ports, rtt, proto ->
            hosts.compute(ip) { _, cur ->
                val resolvedMac = mac ?: cur?.mac
                val resolvedVendor = vendor.ifEmpty { cur?.vendor.orEmpty() }
                    .ifEmpty { ouiRepo.lookupVendor(resolvedMac, s.resolveOuiVendors).orEmpty() }
                DiscoveredLanHost(
                    ip, resolvedMac, host.ifEmpty { cur?.hostname.orEmpty() }, resolvedVendor,
                    cur?.serviceTags.orEmpty() + tags, cur?.openPorts.orEmpty() + ports,
                    rtt ?: cur?.rttMs, cur?.discoveredBy.orEmpty() + proto, System.currentTimeMillis(),
                    cur?.ipv6Addresses.orEmpty(), cur?.snmpSysName.orEmpty(), cur?.snmpSysDescr.orEmpty(),
                    cur?.banners.orEmpty()
                )
            }
        }
        val enrichHost: (String, Set<String>, String, String, Map<Int, String>) -> Unit = { ip, ipv6s, sysName, sysDescr, newBanners ->
            hosts.computeIfPresent(ip) { _, cur ->
                cur.copy(
                    hostname = cur.hostname.ifEmpty { sysName },
                    ipv6Addresses = cur.ipv6Addresses + ipv6s,
                    snmpSysName = sysName.ifEmpty { cur.snmpSysName },
                    snmpSysDescr = sysDescr.ifEmpty { cur.snmpSysDescr },
                    banners = cur.banners + newBanners
                )
            }
        }
        coroutineScope {
            if (LanDiscoveryProtocol.UPNP in protocols) launch { runSsdp(mergeHost) { trySend(emitSnapshot(false)) } }
            if (LanDiscoveryProtocol.UBNT in protocols) launch { runUbnt(cidr, s.resolveOuiVendors, mergeHost) { trySend(emitSnapshot(false)) } }
            if (LanDiscoveryProtocol.MDNS in protocols) launch { runMdns(mergeHost) { trySend(emitSnapshot(false)) } }
            launch { runIpv6Neighbors(minOf(s.lanTimeoutMs, LanProtocolProbes.MAX_PROBE_TIMEOUT_MS), hosts, mergeHost, enrichHost) { trySend(emitSnapshot(false)) } }
            for (ip in targets) launch {
                val found = semaphore.withPermit {
                    withTimeoutOrNull(sweepLimitMs) {
                        probeHost(ip, probeTimeoutMs, LanDiscoveryProtocol.NETBIOS in protocols, LanDiscoveryProtocol.SNMP in protocols, mergeHost, enrichHost)
                    } ?: false
                }
                if (scanned.incrementAndGet() % 16 == 0 || found) trySend(emitSnapshot(false))
            }
        }
        send(emitSnapshot(true))
    }.flowOn(dispatchers.io)

    private fun probeHost(
        ip: String, timeoutMs: Int, queryNetBios: Boolean, querySnmp: Boolean,
        merge: HostMerger, enrich: (String, Set<String>, String, String, Map<Int, String>) -> Unit
    ): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val addr = try { InetAddress.getByName(ip) } catch (_: IOException) { return false }
        var live = try { addr.isReachable(timeoutMs) } catch (_: IOException) { false }
        val openPorts = LinkedHashSet<Int>()
        val banners = LinkedHashMap<Int, String>()
        val bannerTags = LinkedHashSet<String>()
        if (!live) for (p in intArrayOf(80, 443, 22)) {
            if (try {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(addr, p), minOf(timeoutMs, 220))
                        LanProtocolProbes.grabTcpBannerOnSocket(sock, ip, p, minOf(timeoutMs, 350))?.let { info ->
                            banners[p] = info.banner; bannerTags.add(info.protocol)
                        }
                        true
                    }
                } catch (_: IOException) { false }) {
                live = true; openPorts.add(p); break
            }
        }
        if (!live) return false
        val rtt = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(0)
        merge(ip, null, "", "", bannerTags, openPorts, rtt, LanDiscoveryProtocol.ARP)
        if (banners.isNotEmpty()) enrich(ip, emptySet(), "", "", banners)
        var resolvedName = ""
        if (queryNetBios) queryNetBiosStat(addr, minOf(timeoutMs, 250))?.let {
            if (it.hostname.isNotEmpty()) resolvedName = it.hostname
            merge(ip, it.mac, it.hostname, "", setOf("NetBIOS"), emptySet(), rtt, LanDiscoveryProtocol.NETBIOS)
        }
        if (querySnmp) LanProtocolProbes.probeSnmpV2c(addr, timeoutMs = minOf(timeoutMs, 450))?.let { snmp ->
            if (snmp.sysName.isNotEmpty()) resolvedName = resolvedName.ifEmpty { snmp.sysName }
            merge(ip, null, snmp.sysName, "", setOf("SNMP"), emptySet(), rtt, LanDiscoveryProtocol.SNMP)
            enrich(ip, emptySet(), snmp.sysName, snmp.sysDescr, emptyMap())
        }
        if (resolvedName.isEmpty()) LanProtocolProbes.probeLlmnrPtr(ip, minOf(timeoutMs, 300))?.let { llmnr ->
            merge(ip, null, llmnr.hostname, "", setOf("LLMNR"), emptySet(), rtt, LanDiscoveryProtocol.MDNS)
        }
        return true
    }

    private fun runIpv6Neighbors(
        timeoutMs: Int,
        hosts: ConcurrentHashMap<String, DiscoveredLanHost>,
        merge: HostMerger,
        enrich: (String, Set<String>, String, String, Map<Int, String>) -> Unit,
        onUpdate: () -> Unit
    ) {
        val neighbors = LanProtocolProbes.discoverIpv6Neighbors(timeoutMs)
        for (n in neighbors) {
            if (n.isLocal) continue
            val matchedIpv4 = n.derivedMac?.let { mac -> hosts.values.firstOrNull { it.mac.equals(mac, ignoreCase = true) }?.ip }
            if (matchedIpv4 != null) {
                merge(matchedIpv4, n.derivedMac, n.hostname, "", setOf("IPv6"), emptySet(), null, LanDiscoveryProtocol.MDNS)
                enrich(matchedIpv4, setOf(n.ipv6Address), "", "", emptyMap())
            } else {
                merge(n.ipv6Address, n.derivedMac, n.hostname, "", setOf("IPv6"), emptySet(), null, LanDiscoveryProtocol.MDNS)
                enrich(n.ipv6Address, setOf(n.ipv6Address), "", "", emptyMap())
            }
        }
        if (neighbors.any { !it.isLocal }) onUpdate()
    }

    private fun queryNetBiosStat(addr: InetAddress, timeoutMs: Int): NetBiosInfo? = try {
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            val q = LanDiscoveryParsers.buildNetBiosStatQuery()
            sock.send(DatagramPacket(q, q.size, addr, 137))
            val buf = ByteArray(1024); val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            LanDiscoveryParsers.parseNetBiosStatResponse(buf, resp.length)
        }
    } catch (_: IOException) { null }

    private fun runSsdp(merge: HostMerger, onUpdate: () -> Unit) {
        val mSearch = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n"
            .toByteArray(StandardCharsets.US_ASCII)
        receiveUdpReplies(false, listOf("239.255.255.250" to 1900), mSearch) { pkt, buf ->
            val ip = pkt.address?.hostAddress ?: return@receiveUdpReplies
            val info = LanDiscoveryParsers.parseSsdpResponse(String(buf, 0, pkt.length, StandardCharsets.UTF_8)) ?: return@receiveUdpReplies
            merge(ip, null, "", "", buildSet { add("UPnP"); if (info.server.isNotEmpty()) add(info.server.take(32)) }, emptySet(), null, LanDiscoveryProtocol.UPNP)
            onUpdate()
        }
    }

    private fun runUbnt(cidr: String, resolveOui: Boolean, merge: HostMerger, onUpdate: () -> Unit) {
        val targets = listOfNotNull(LanDiscoveryParsers.broadcastForCidr(cidr), "255.255.255.255").distinct().map { it to 10001 }
        receiveUdpReplies(true, targets, LanDiscoveryParsers.buildUbntDiscoveryProbe()) { pkt, buf ->
            val info = LanDiscoveryParsers.parseUbntDiscoveryResponse(buf, pkt.length, ouiRepo, resolveOui) ?: return@receiveUdpReplies
            val ip = info.ip ?: pkt.address?.hostAddress ?: return@receiveUdpReplies
            merge(ip, info.mac, info.hostname, info.vendor, buildSet { add("UBNT"); if (info.model.isNotEmpty()) add(info.model.take(32)) }, emptySet(), null, LanDiscoveryProtocol.UBNT)
            onUpdate()
        }
    }

    private fun receiveUdpReplies(broadcast: Boolean, targets: List<Pair<String, Int>>, payload: ByteArray, onPacket: (DatagramPacket, ByteArray) -> Unit) {
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = broadcast; sock.soTimeout = 350
                for ((host, port) in targets) try { sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), port)) } catch (_: IOException) {}
                val buf = ByteArray(4096); val deadline = SystemClock.elapsedRealtime() + 2_500L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                    onPacket(pkt, buf)
                }
            }
        } catch (c: CancellationException) { throw c } catch (_: IOException) {}
    }

    private suspend fun runMdns(merge: HostMerger, onUpdate: () -> Unit) {
        val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val resolveMutex = Mutex(); val executor = Executors.newSingleThreadExecutor()
        val listeners = ArrayList<NsdManager.DiscoveryListener>(); val api34Cbs = ArrayList<Any>()
        val record: (NsdServiceInfo, String) -> Unit = { info, svcType ->
            val ip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress else @Suppress("DEPRECATION") info.host?.hostAddress
            if (!ip.isNullOrEmpty()) {
                val ports = if (info.port in 1..65535) setOf(info.port) else emptySet()
                merge(ip, null, info.serviceName.orEmpty(), "", setOf("mDNS", svcType.removeSuffix(".").removeSuffix("._tcp")), ports, null, LanDiscoveryProtocol.MDNS); onUpdate()
            }
        }
        try {
            for (svcType in MDNS_SERVICE_TYPES) {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(s: String, c: Int) {}; override fun onStopDiscoveryFailed(s: String, c: Int) {}
                    override fun onDiscoveryStarted(s: String) {}; override fun onDiscoveryStopped(s: String) {}; override fun onServiceLost(i: NsdServiceInfo) {}
                    override fun onServiceFound(i: NsdServiceInfo) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val cb = object : NsdManager.ServiceInfoCallback {
                                override fun onServiceInfoCallbackRegistrationFailed(c: Int) {}; override fun onServiceLost() {}
                                override fun onServiceUpdated(u: NsdServiceInfo) = record(u, svcType); override fun onServiceInfoCallbackUnregistered() {}
                            }
                            synchronized(api34Cbs) { api34Cbs.add(cb) }
                            try { nsd.registerServiceInfoCallback(i, executor, cb) } catch (_: Exception) {}
                        } else if (resolveMutex.tryLock()) {
                            @Suppress("DEPRECATION") nsd.resolveService(i, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, c: Int) { resolveMutex.unlock() }
                                override fun onServiceResolved(info: NsdServiceInfo) { try { record(info, svcType) } finally { resolveMutex.unlock() } }
                            })
                        }
                    }
                }
                listeners.add(listener); try { nsd.discoverServices(svcType, NsdManager.PROTOCOL_DNS_SD, listener) } catch (_: Exception) {}
            }
            delay(3_000L)
        } finally {
            listeners.forEach { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) synchronized(api34Cbs) {
                api34Cbs.forEach { try { nsd.unregisterServiceInfoCallback(it as NsdManager.ServiceInfoCallback) } catch (_: Exception) {} }; api34Cbs.clear()
            }
            executor.shutdownNow()
        }
    }

    companion object {
        private val MDNS_SERVICE_TYPES = listOf("_http._tcp.", "_ssh._tcp.", "_smb._tcp.", "_printer._tcp.")
    }
}
