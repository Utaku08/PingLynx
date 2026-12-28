package com.example.wiprober.engine.security

import android.content.Context
import android.net.wifi.WifiManager
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.data.db.NetworkGuardCodecs
import com.example.wiprober.engine.guard.GuardHostObservation
import com.example.wiprober.engine.guard.GuardLanSweepProvider
import com.example.wiprober.engine.guard.GuardSweepSnapshot
import com.example.wiprober.engine.network.DeviceClassificationResult
import com.example.wiprober.engine.network.DeviceClassifierEngine
import com.example.wiprober.engine.network.DiscoveredLanHost
import com.example.wiprober.engine.network.LanScannerEngine
import com.example.wiprober.engine.roaming.RawIe
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.radio.ScannedAp
import kotlinx.coroutines.flow.lastOrNull

/** Bridges M1 [ScannedAp] to M5 [AuditApObservation] inside `:app` (zero sibling engine deps). */
fun ScannedAp.toAuditObservation(
    ies: List<RawIe> = emptyList(),
    observedX: Float? = null,
    observedY: Float? = null
): AuditApObservation = AuditApObservation(
    bssid = bssid,
    ssid = ssid,
    rssiDbm = rssiDbm,
    frequencyMhz = frequencyMhz,
    capabilities = security,
    ies = ies,
    vendor = vendor,
    observedX = observedX,
    observedY = observedY
)

/** Bridges M2 [DiscoveredLanHost] + [DeviceClassifierEngine] to M5 [GuardHostObservation]. */
fun DiscoveredLanHost.toGuardObservation(
    cls: DeviceClassificationResult = DeviceClassifierEngine.classify(this)
): GuardHostObservation = GuardHostObservation(
    ip = ip,
    mac = mac,
    hostname = hostname,
    vendor = vendor,
    deviceType = cls.primaryType.name,
    confidencePercent = cls.confidencePercent
)

/** Host bridge plugging M2 [LanScannerEngine] into M5 [NetworkGuardWorker] at app startup. */
object NetworkGuardM2Bridge : GuardLanSweepProvider {
    override suspend fun sweep(context: Context): GuardSweepSnapshot? {
        val scanner = LanScannerEngine(context, OuiLookupRepository.getInstance(context))
        val cidr = scanner.detectLocalCidr() ?: return null
        val settings = MapperSettings(
            lanCidr = cidr,
            lanConcurrency = 32,
            lanTimeoutMs = 250,
            resolveOuiVendors = true
        )
        val progress = scanner.discover(settings, cidr).lastOrNull() ?: return null
        val ssid = resolveSsid(context, cidr)
        return GuardSweepSnapshot(
            cidr = cidr,
            ssid = ssid,
            hosts = progress.hosts.map { it.toGuardObservation() }
        )
    }

    @Suppress("DEPRECATION")
    private fun resolveSsid(context: Context, cidrFallback: String): String {
        val raw = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.connectionInfo?.ssid?.trim()?.removeSurrounding("\"")
        }.getOrNull()
        return if (raw.isNullOrBlank() || raw == "<unknown ssid>") {
            "lan:$cidrFallback"
        } else {
            NetworkGuardCodecs.normalizeSsid(raw)
        }
    }
}
