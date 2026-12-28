package com.example.wiprober.engine.network

import android.content.Context
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.example.wiprober.EthernetAddress
import com.example.wiprober.EthernetDriver
import com.example.wiprober.EthernetHardware
import com.example.wiprober.EthernetHardwareSnapshot
import com.example.wiprober.EthernetPath
import com.example.wiprober.EthernetReport
import com.example.wiprober.EthernetSession
import com.example.wiprober.EthernetSockets
import com.example.wiprober.EthernetTargets
import com.example.wiprober.EthernetTiming
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.system.SafeCoroutineScope
import java.net.Inet4Address
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Immutable M2 Ethernet diagnostics snapshot backed by hardened null-safe probes. */
data class EthernetSnapshot(
    val connected: Boolean = false,
    val iface: String? = null,
    val ipv4: String? = null,
    val gatewayIp: String? = null,
    val hardware: EthernetHardwareSnapshot = EthernetHardwareSnapshot(),
    val driver: EthernetDriver? = null,
    val report: EthernetReport = EthernetReport(),
    val lastUpdatedMs: Long = 0L
)

/**
 * M2 Ethernet engine uniting USB/driver inventory, timing edges, and bounded Ethernet probes
 * inside a [SafeCoroutineScope] with zero unchecked `!!` assertions.
 */
class EthernetEngine(
    context: Context,
    dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext
    private val cm: ConnectivityManager? = appContext.getSystemService(ConnectivityManager::class.java)
    private val hardware = EthernetHardware(appContext.getSystemService(UsbManager::class.java))
    private val timing = EthernetTiming()
    private val scope = SafeCoroutineScope("EthernetEngine", dispatchers.io)

    private val _state = MutableStateFlow(EthernetSnapshot())
    val state: StateFlow<EthernetSnapshot> = _state.asStateFlow()

    private val session = EthernetSession(scope, System::currentTimeMillis) { report ->
        _state.update { it.copy(report = report, lastUpdatedMs = System.currentTimeMillis()) }
    }

    fun refreshInventory(knownInterfaces: Set<String> = emptySet(), excludedInterfaces: Set<String> = emptySet()): EthernetHardwareSnapshot {
        val snap = runCatching { hardware.read(knownInterfaces, excludedInterfaces) }.getOrDefault(EthernetHardwareSnapshot())
        _state.update { it.copy(hardware = snap, lastUpdatedMs = System.currentTimeMillis()) }
        return snap
    }

    fun probeActiveEthernet(targets: EthernetTargets = EthernetTargets()): EthernetSnapshot {
        val manager = cm ?: return _state.value
        val active: Network? = runCatching {
            manager.activeNetwork?.takeIf { net ->
                manager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            }
        }.getOrNull()
        if (active == null) {
            session.clear()
            timing.observe(null, null, false, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis())
            val next = _state.value.copy(connected = false, iface = null, ipv4 = null, gatewayIp = null, lastUpdatedMs = System.currentTimeMillis())
            _state.value = next
            return next
        }
        val lp = runCatching { manager.getLinkProperties(active) }.getOrNull()
        val addresses = lp?.linkAddresses.orEmpty().map { EthernetAddress(it.address, it.prefixLength) }
        val gateways = lp?.routes.orEmpty().mapNotNull { it.gateway }
        val path = EthernetPath(
            handle = active.networkHandle,
            iface = lp?.interfaceName,
            addresses = addresses,
            gateways = gateways,
            dns = lp?.dnsServers.orEmpty().mapNotNull { it.hostAddress },
            mtu = lp?.mtu ?: 0
        )
        val ipv4 = addresses.firstOrNull { it.ip is Inet4Address }?.ip?.hostAddress
        val gw4 = gateways.firstOrNull { it is Inet4Address }?.hostAddress
        val next = _state.value.copy(
            connected = true, iface = path.iface, ipv4 = ipv4, gatewayIp = gw4,
            lastUpdatedMs = System.currentTimeMillis()
        )
        _state.value = next
        session.start(path, targets, EthernetSockets(active, path.iface))
        return next
    }

    fun stop() {
        session.clear()
    }

    fun close() {
        session.clear()
        scope.close()
    }
}
