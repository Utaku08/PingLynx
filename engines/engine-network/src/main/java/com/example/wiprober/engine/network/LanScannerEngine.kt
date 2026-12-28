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
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.mapper.engine.LanDiscoveryProtocol
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

private typealias HostMerger = (String, String?, String, String, Set<String>, Set<Int>, Int?, LanDiscoveryProtocol) -> Unit

/** Compatibility alias preserving `:app` references to `LanDiscoveryEngine`. */
typealias LanDiscoveryEngine = LanScannerEngine

/** Android 11+ safe parallel LAN discovery engine (ICMP/TCP, mDNS, SSDP, NetBIOS, Ubiquiti, SNMP, LLMNR, IPv6). */
class LanScannerEngine(
    context: Context,
    private val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    private val engineBus: EngineBus? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext

    fun detectLocalCidr(): String? = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork ?: return null) ?: return null
        val addr = lp.linkAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress } ?: return null
        addr.address.hostAddress?.let { "$it/${addr.prefixLength.coerceIn(24, 30)}" }
    } catch (_: SecurityException) {
        null
    }

    fun discover(settings: MapperSettings, cidrOverride: String? = null): Flow<LanDiscoveryProgress> = channelFlow {
        val s = settings.sanitized()
        val cidr = (cidrOverride ?: s.lanCidr).trim().ifEmpty { detectLocalCidr().orEmpty() }
        val protocols = s.lanProtocols
        val startedMs = SystemClock.elapsedRealtime()
        val targets = LanDiscoveryParsers.parseCidr(cidr)
        if (targets.isEmpty()) {
            send(LanDiscoveryProgress(cidr, 0, 0, emptyList(), true, 0L, protocols, "Invalid CIDR: $cidr"))
            return@channelFlow
        }
        val hosts = ConcurrentHashMap<String, DiscoveredLanHost>()
        val scanned = AtomicInteger(0)
        val probeTimeoutMs = s.lanTimeoutMs.coerceIn(100, 450)
        val sweepLimitMs = minOf(s.lanTimeoutMs.toLong() * 2L, 900L)
        val semaphore = Semaphore(s.lanConcurrency.coerceIn(1, 128))
        val emitSnapshot = { done: Boolean ->
            LanDiscoveryProgress(
                cidr, scanned.get(), targets.size,
                hosts.values.sortedWith(
                    compareBy<DiscoveredLanHost> { LanDiscoveryParsers.parseIpv4ToInt(it.ip) ?: Int.MAX_VALUE }.thenBy { it.ip }
                ),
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
        val enrichHost: (String, Set<String>, String, String, Map<Int, String>) -> Unit =
            { ip, ipv6s, sysName, sysDescr, newBanners ->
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
            launch {
                runIpv6Neighbors(minOf(s.lanTimeoutMs, LanProtocolProbes.MAX_PROBE_TIMEOUT_MS), hosts, mergeHost, enrichHost) {
                    trySend(emitSnapshot(false))
                }
            }
            for (ip in targets) launch {
                val found = semaphore.withPermit {
                    withTimeoutOrNull(sweepLimitMs) {
                        probeHost(ip, probeTimeoutMs, LanDiscoveryProtocol.NETBIOS in protocols, LanDiscoveryProtocol.SNMP in protocols, mergeHost, enrichHost)
                    } ?: false
                }
                if (scanned.incrementAndGet() % 16 == 0 || found) trySend(emitSnapshot(false))
            }
        }
        val finalProgress = emitSnapshot(true)
        publishSummary(finalProgress.hosts.size)
        send(finalProgress)
    }.flowOn(dispatchers.io)

    private fun publishSummary(hostCount: Int) {
        val bus = engineBus ?: return
        val cur = bus.networkSummary.value ?: BusNetworkSummary()
        bus.publishNetwork(cur.copy(lanHostCount = hostCount, timestampMs = System.currentTimeMillis()))
    }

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
            val buf = ByteArray(1024)
            val resp = DatagramPacket(buf, buf.size)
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

    private fun receiveUdpReplies(
        broadcast: Boolean, targets: List<Pair<String, Int>>, payload: ByteArray,
        onPacket: (DatagramPacket, ByteArray) -> Unit
    ) {
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = broadcast
                sock.soTimeout = 350
                for ((host, port) in targets) {
                    try { sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), port)) } catch (_: IOException) {}
                }
                val buf = ByteArray(4096)
                val deadline = SystemClock.elapsedRealtime() + 2_500L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                    onPacket(pkt, buf)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: IOException) {}
    }

    private val nsdExecutor = SafeNsdExecutor(dispatchers.io.asExecutor())

    private suspend fun runMdns(merge: HostMerger, onUpdate: () -> Unit) {
        val nsd = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val resolveMutex = Mutex()
        val isActive = AtomicBoolean(true)
        val listeners = ArrayList<NsdManager.DiscoveryListener>()
        val api34Cbs = ArrayList<Any>()
        val record: (NsdServiceInfo, String) -> Unit = { info, svcType ->
            if (isActive.get()) {
                val ip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                } else {
                    @Suppress("DEPRECATION") info.host?.hostAddress
                }
                if (!ip.isNullOrEmpty()) {
                    val ports = if (info.port in 1..65535) setOf(info.port) else emptySet()
                    merge(ip, null, info.serviceName.orEmpty(), "", setOf("mDNS", svcType.removeSuffix(".").removeSuffix("._tcp")), ports, null, LanDiscoveryProtocol.MDNS)
                    onUpdate()
                }
            }
        }
        try {
            for (svcType in MDNS_SERVICE_TYPES) {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(s: String, c: Int) {}
                    override fun onStopDiscoveryFailed(s: String, c: Int) {}
                    override fun onDiscoveryStarted(s: String) {}
                    override fun onDiscoveryStopped(s: String) {}
                    override fun onServiceLost(i: NsdServiceInfo) {}
                    override fun onServiceFound(i: NsdServiceInfo) {
                        if (!isActive.get()) return
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val cb = object : NsdManager.ServiceInfoCallback {
                                override fun onServiceInfoCallbackRegistrationFailed(c: Int) {}
                                override fun onServiceLost() {}
                                override fun onServiceUpdated(u: NsdServiceInfo) {
                                    if (isActive.get()) record(u, svcType)
                                }
                                override fun onServiceInfoCallbackUnregistered() {}
                            }
                            synchronized(api34Cbs) { api34Cbs.add(cb) }
                            try { nsd.registerServiceInfoCallback(i, nsdExecutor, cb) } catch (_: IllegalArgumentException) {} catch (_: Exception) {}
                        } else if (resolveMutex.tryLock()) {
                            @Suppress("DEPRECATION")
                            nsd.resolveService(i, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, c: Int) { resolveMutex.unlock() }
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    try { record(info, svcType) } finally { resolveMutex.unlock() }
                                }
                            })
                        }
                    }
                }
                listeners.add(listener)
                try { nsd.discoverServices(svcType, NsdManager.PROTOCOL_DNS_SD, listener) } catch (_: IllegalArgumentException) {} catch (_: Exception) {}
            }
            delay(3_000L)
        } finally {
            isActive.set(false)
            listeners.forEach {
                try { nsd.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) {} catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) synchronized(api34Cbs) {
                api34Cbs.forEach {
                    try { nsd.unregisterServiceInfoCallback(it as NsdManager.ServiceInfoCallback) } catch (_: IllegalArgumentException) {} catch (_: Exception) {}
                }
                api34Cbs.clear()
            }
        }
    }

    /** Persistent, non-throwing executor for NsdManager async callbacks (never shuts down per scan). */
    internal class SafeNsdExecutor(private val delegate: Executor) : Executor {
        private val active = AtomicBoolean(true)

        fun deactivate() { active.set(false) }
        fun activate() { active.set(true) }

        override fun execute(command: Runnable) {
            if (!active.get()) return
            try {
                delegate.execute(command)
            } catch (_: RejectedExecutionException) {
                // Silently discard late NsdManager callbacks posted after shutdown/cancellation.
            }
        }
    }

    companion object {
        private val MDNS_SERVICE_TYPES = listOf("_http._tcp.", "_ssh._tcp.", "_smb._tcp.", "_printer._tcp.")
    }
}
