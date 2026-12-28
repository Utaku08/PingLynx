package com.example.wiprober.engine.roaming

import android.net.wifi.ScanResult
import com.example.wiprober.WifiIeDecoder
import com.example.wiprober.WifiInformationElement
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Position snapshot attached to emitted [RoamDropEvent] markers. */
data class GeoPositionSnapshot(val localX: Double = 0.0, val localY: Double = 0.0, val lat: Double? = null, val lon: Double? = null)

/** Current associated Wi-Fi link observed alongside a probe tick. */
data class ActiveWifiLink(
    val bssid: String, val ssid: String, val rssiDbm: Int,
    val frequencyMhz: Int = 0, val capabilities: RoamingCapabilities = RoamingCapabilities()
)

/** Immutable live telemetry snapshot from [RoamingStressEngine] / [RoamingMonitorEngine]. */
data class RoamingStressState(
    val running: Boolean = false, val gatewayIp: String? = null, val currentBssid: String? = null,
    val currentSsid: String = "", val currentRssiDbm: Int? = null, val capabilities: RoamingCapabilities = RoamingCapabilities(),
    val probesSent: Long = 0L, val probesLost: Long = 0L, val packetLossPct: Double = 0.0,
    val lastRttMs: Double? = null, val avgRttMs: Double = 0.0, val jitterMs: Double = 0.0,
    val voipMos: Double = 4.5, val lastHandoffOutageMs: Long = 0L, val events: List<RoamDropEvent> = emptyList()
)

/** Pure-Kotlin ITU-T G.107 E-Model MOS estimator delegating 802.11r/k/v IE decoding to [WifiIeDecoder]. */
object RoamingStressMath {
    fun computeVoipMos(oneWayDelayMs: Double, jitterMs: Double, packetLossPct: Double): Double {
        val d = oneWayDelayMs.coerceAtLeast(0.0) + 2.0 * jitterMs.coerceAtLeast(0.0) + 10.0
        val id = 0.024 * d + if (d > 177.3) 0.11 * (d - 177.3) else 0.0
        val ppl = packetLossPct.coerceIn(0.0, 100.0)
        val ieEff = 95.0 * ppl / (ppl + 10.0)
        val r = (93.2 - id - ieEff).coerceIn(0.0, 100.0)
        return when {
            r <= 0.0 -> 1.0
            r >= 100.0 -> 4.5
            else -> (1.0 + 0.035 * r + r * (r - 60.0) * (100.0 - r) * 7.0e-6).coerceIn(1.0, 4.5)
        }
    }

    fun decodeCapabilities(ies: List<RawIe>): RoamingCapabilities {
        val normalized = ies.map { ie ->
            WifiInformationElement(ie.id, 0, List(ie.bytes.size) { idx -> ie.bytes[idx].toInt() and 0xFF })
        }
        return WifiIeDecoder.decodeRoamingCapabilities(normalized)
    }

    fun decodeScanResultCapabilities(scanResult: ScanResult): RoamingCapabilities = runCatching {
        val normalized = scanResult.informationElements.orEmpty().map { el ->
            val dup = el.bytes.duplicate()
            val arr = ByteArray(dup.remaining())
            dup.get(arr)
            WifiInformationElement(el.id, el.idExt, List(arr.size) { idx -> arr[idx].toInt() and 0xFF })
        }
        WifiIeDecoder.decodeRoamingCapabilities(normalized)
    }.getOrDefault(RoamingCapabilities())
}

fun interface GatewayProbe { suspend fun probeMs(host: String, timeoutMs: Int): Double? }

fun interface ConnectionSnapshotSource { fun readCurrent(): ActiveWifiLink? }

/** Lightweight gateway ICMP/TCP-echo probe with cached [InetAddress] resolution on [ioDispatcher]. */
class DefaultGatewayProbe(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : GatewayProbe {
    @Volatile private var cachedHost: String? = null
    @Volatile private var cachedAddress: InetAddress? = null

    override suspend fun probeMs(host: String, timeoutMs: Int): Double? = withContext(ioDispatcher) {
        val addr = resolveCached(host) ?: return@withContext null
        val budget = timeoutMs.coerceIn(40, 2_000)
        val t0 = System.nanoTime()
        val icmpOk = runCatching { addr.isReachable(budget) }.getOrDefault(false)
        if (icmpOk) return@withContext (System.nanoTime() - t0) / 1_000_000.0
        val remaining = (budget - ((System.nanoTime() - t0) / 1_000_000L).toInt()).coerceAtLeast(30)
        tcpProbeMs(addr, 7, remaining) ?: tcpProbeMs(addr, 80, remaining.coerceAtLeast(30))
    }

    private fun resolveCached(host: String): InetAddress? {
        if (host.isBlank()) return null
        if (host == cachedHost && cachedAddress != null) return cachedAddress
        return runCatching { InetAddress.getByName(host) }.getOrNull()?.also {
            cachedHost = host; cachedAddress = it
        }
    }

    private fun tcpProbeMs(addr: InetAddress, port: Int, timeoutMs: Int): Double? {
        val t0 = System.nanoTime()
        return try {
            Socket().use { s -> s.tcpNoDelay = true; s.connect(InetSocketAddress(addr, port), timeoutMs) }
            (System.nanoTime() - t0) / 1_000_000.0
        } catch (_: ConnectException) {
            // Immediate TCP RST from the gateway still proves L3/L2 reachability and yields exact RTT.
            (System.nanoTime() - t0) / 1_000_000.0
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: IOException) {
            null
        }
    }
}
