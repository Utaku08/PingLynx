package com.example.wiprober.engine.guard

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.wiprober.JsonModel
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.GuardEventSeverity
import com.example.wiprober.data.db.GuardEventType
import com.example.wiprober.data.db.KnownDevice
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.data.db.NetworkGuardCodecs
import com.example.wiprober.data.db.NetworkGuardEvent
import com.example.wiprober.data.db.knownDeviceDao
import com.example.wiprober.data.db.networkGuardEventDao
import com.example.wiprober.engine.privacy.CameraSweepParsers
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** User-selectable cadence for battery-safe periodic Network Guard sweeps. */
@JsonModel
sealed class GuardScheduleMode {
    @JsonModel
    data class IntervalHours(val hours: Int) : GuardScheduleMode()

    @JsonModel
    data class FixedHour(val hourOfDay: Int, val minuteOfHour: Int = 0) : GuardScheduleMode()
}

/** Configuration for [NetworkGuardWorker] scheduling, filtering, and retention. */
@JsonModel
data class GuardScanConfig(
    val schedule: GuardScheduleMode = GuardScheduleMode.IntervalHours(4),
    val requireUnmeteredWifi: Boolean = true,
    val requireBatteryNotLow: Boolean = true,
    val notifyUnknownJoined: Boolean = true,
    val notifyWatchedOffline: Boolean = true,
    val offlineGraceMs: Long = 0L,
    val retentionDays: Int = 30
)

/** Engine-agnostic LAN host observation consumed by [NetworkGuardDiffEngine] (zero M2 coupling). */
@JsonModel
data class GuardHostObservation(
    val ip: String,
    val mac: String? = null,
    val hostname: String = "",
    val vendor: String = "",
    val deviceType: String = "UNKNOWN",
    val confidencePercent: Int = 0
)

/** Result of one background LAN sweep executed by a registered M2 bridge or standalone fallback. */
data class GuardSweepSnapshot(
    val cidr: String,
    val ssid: String,
    val hosts: List<GuardHostObservation>
)

/** Optional host-injected provider allowing `:app` to plug M2's rich classifier into [NetworkGuardWorker]. */
fun interface GuardLanSweepProvider {
    suspend fun sweep(context: Context): GuardSweepSnapshot?
}

/** Pure JVM scheduling math for [GuardScheduleMode]. */
object NetworkGuardSchedulePolicy {
    fun clampedIntervalHours(hours: Int): Long = hours.coerceIn(1, 24).toLong()

    fun computeInitialDelayMillis(
        nowMs: Long,
        hourOfDay: Int,
        minuteOfHour: Int = 0,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val targetHour = hourOfDay.coerceIn(0, 23)
        val targetMin = minuteOfHour.coerceIn(0, 59)
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, targetMin)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (cal.timeInMillis - nowMs).coerceAtLeast(0L)
    }
}

/** Output of reconciling a fresh LAN sweep against stored per-SSID history. */
data class GuardDiffResult(
    val updatedDevices: List<KnownDevice>,
    val events: List<NetworkGuardEvent>,
    val unknownJoined: List<KnownDevice>,
    val watchedOffline: List<KnownDevice>,
    val seededBaseline: Boolean
)

/** Pure JVM diff engine detecting unknown joins, watched offline/online transitions, and IP changes. */
object NetworkGuardDiffEngine {
    fun deviceKey(host: GuardHostObservation): String {
        val mac = host.mac?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return if (mac.isNotEmpty()) mac.take(32) else "IP:${host.ip.trim()}".take(32)
    }

    fun reconcile(
        ssid: String,
        previous: List<KnownDevice>,
        discovered: List<GuardHostObservation>,
        nowMs: Long,
        offlineGraceMs: Long = 0L,
        seedBaselineIfEmpty: Boolean = true
    ): GuardDiffResult {
        val cleanSsid = NetworkGuardCodecs.normalizeSsid(ssid)
        val prevMap = previous.associateBy { NetworkGuardCodecs.normalizeMacOrKey(it.mac) }
        val isBaselineSeed = seedBaselineIfEmpty && prevMap.isEmpty()

        val updated = LinkedHashMap<String, KnownDevice>()
        val events = ArrayList<NetworkGuardEvent>()
        val unknownJoined = ArrayList<KnownDevice>()
        val watchedOffline = ArrayList<KnownDevice>()
        val seenKeys = HashSet<String>()

        for (host in discovered) {
            val key = deviceKey(host)
            seenKeys.add(key)
            val prev = prevMap[key]
            val resolvedType = host.deviceType.ifBlank { "UNKNOWN" }
            val resolvedLabel = host.hostname.ifEmpty { prev?.hostname.orEmpty() }
            val resolvedVendor = host.vendor.ifEmpty { prev?.vendor.orEmpty() }
            val confidence = host.confidencePercent.coerceIn(0, 100)

            if (prev == null) {
                val trust = if (isBaselineSeed) KnownDeviceTrust.TRUSTED else KnownDeviceTrust.UNKNOWN
                val rec = KnownDevice(
                    mac = key, ssid = cleanSsid, lastIp = host.ip, hostname = resolvedLabel,
                    vendor = resolvedVendor, deviceType = resolvedType, confidencePercent = confidence,
                    trust = trust, watched = false, isOnline = true,
                    firstSeenTs = nowMs, lastSeenTs = nowMs, seenCount = 1
                )
                updated[key] = rec
                if (!isBaselineSeed) {
                    unknownJoined.add(rec)
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.UNKNOWN_DEVICE_JOINED,
                            severity = GuardEventSeverity.ALERT,
                            title = "Unknown device joined",
                            details = buildDeviceSummary(rec),
                            timestampMs = nowMs
                        )
                    )
                }
            } else {
                val rec = prev.copy(
                    lastIp = host.ip, hostname = resolvedLabel, vendor = resolvedVendor,
                    deviceType = if (confidence >= prev.confidencePercent) resolvedType else prev.deviceType,
                    confidencePercent = maxOf(prev.confidencePercent, confidence),
                    isOnline = true, lastSeenTs = nowMs, seenCount = prev.seenCount + 1
                )
                updated[key] = rec

                if (!prev.isOnline && prev.watched) {
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.WATCHED_DEVICE_ONLINE,
                            severity = GuardEventSeverity.INFO,
                            title = "Watched device online",
                            details = buildDeviceSummary(rec),
                            timestampMs = nowMs
                        )
                    )
                }
                if (prev.lastIp.isNotEmpty() && prev.lastIp != host.ip) {
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.IP_CHANGED,
                            severity = GuardEventSeverity.INFO,
                            title = "Device IP changed",
                            details = "${displayName(rec)}: ${prev.lastIp} -> ${host.ip}",
                            timestampMs = nowMs
                        )
                    )
                }
                if (prev.deviceType != "UNKNOWN" && resolvedType != "UNKNOWN" &&
                    prev.deviceType != resolvedType && confidence >= 70
                ) {
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = host.ip,
                            eventType = GuardEventType.DEVICE_TYPE_CHANGED,
                            severity = GuardEventSeverity.INFO,
                            title = "Device type updated",
                            details = "${displayName(rec)}: ${prev.deviceType} -> $resolvedType",
                            timestampMs = nowMs
                        )
                    )
                }
            }
        }

        for ((key, prev) in prevMap) {
            if (key in seenKeys) continue
            val pastGrace = (nowMs - prev.lastSeenTs) >= offlineGraceMs.coerceAtLeast(0L)
            if (prev.isOnline && pastGrace) {
                val offline = prev.copy(isOnline = false)
                updated[key] = offline
                if (prev.watched) {
                    watchedOffline.add(offline)
                    events.add(
                        NetworkGuardEvent(
                            ssid = cleanSsid, deviceMac = key, deviceIp = prev.lastIp,
                            eventType = GuardEventType.WATCHED_DEVICE_OFFLINE,
                            severity = GuardEventSeverity.WARNING,
                            title = "Watched device offline",
                            details = buildDeviceSummary(offline),
                            timestampMs = nowMs
                        )
                    )
                }
            } else {
                updated[key] = prev
            }
        }

        return GuardDiffResult(updated.values.toList(), events, unknownJoined, watchedOffline, isBaselineSeed)
    }

    private fun displayName(d: KnownDevice): String =
        d.customLabel.ifEmpty { d.hostname }.ifEmpty { d.vendor }.ifEmpty { d.lastIp.ifEmpty { d.mac } }

    private fun buildDeviceSummary(d: KnownDevice): String =
        "${displayName(d)} (${d.lastIp} | ${d.mac} | ${d.deviceType})"
}

/**
 * Facade managing WorkManager scheduling and unified `:core:core-storage` (`AppDatabase`)
 * persistence for Network Guard. Zero ad-hoc SQLite DDL; zero sibling engine dependencies.
 */
class NetworkGuardEngine(
    context: Context,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext
    private val db: AppDatabase get() = AppDatabase.getInstance(appContext)

    fun observeRecentEvents(limit: Int = 100): Flow<List<NetworkGuardEvent>> =
        db.networkGuardEventDao().observeRecent(limit)

    fun observeDevicesBySsid(ssid: String, limit: Int = 512): Flow<List<KnownDevice>> =
        db.knownDeviceDao().observeBySsid(ssid, limit)

    fun schedulePeriodic(config: GuardScanConfig = GuardScanConfig()): AppResult<Unit> =
        runSafe(ErrorCode.SECURITY_EXCEPTION) {
            NetworkGuardWorker.schedulePeriodic(appContext, config)
        }

    fun runOnceNow(config: GuardScanConfig = GuardScanConfig()): AppResult<Unit> =
        runSafe(ErrorCode.SECURITY_EXCEPTION) {
            NetworkGuardWorker.runOnceNow(appContext, config)
        }

    fun cancel(): AppResult<Unit> =
        runSafe(ErrorCode.SECURITY_EXCEPTION) {
            NetworkGuardWorker.cancel(appContext)
        }

    companion object {
        @Volatile
        private var sweepProvider: GuardLanSweepProvider? = null

        fun registerSweepProvider(provider: GuardLanSweepProvider?) {
            sweepProvider = provider
        }

        internal suspend fun runRegisteredOrFallbackSweep(
            context: Context,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): GuardSweepSnapshot? {
            sweepProvider?.let { return it.sweep(context) }
            return withContext(dispatchers.io) { defaultFallbackSweep(context) }
        }

        @Suppress("DEPRECATION")
        private fun defaultFallbackSweep(context: Context): GuardSweepSnapshot? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val activeNet = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(activeNet) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
            val link = cm.getLinkProperties(activeNet) ?: return null
            val ipv4 = link.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
            val hostIp = ipv4.address.hostAddress ?: return null
            if (!CameraSweepParsers.isPrivateOrLinkLocalIpv4(hostIp)) return null
            val prefix = ipv4.prefixLength.coerceIn(16, 30)
            val cidr = "$hostIp/$prefix"
            val ssid = resolveSsid(context, cidr)
            val ouiRepo = runCatching { OuiLookupRepository.getInstance(context) }.getOrNull()
            val hosts = ArrayList<GuardHostObservation>()
            for (target in CameraSweepParsers.parsePrivateCidr(cidr, maxHosts = 254)) {
                val reachable = runCatching {
                    val addr = InetAddress.getByName(target)
                    if (addr.isReachable(120)) true else tcpAlive(addr, 80, 120) || tcpAlive(addr, 443, 120)
                }.getOrDefault(false)
                if (reachable) {
                    val hostName = runCatching { InetAddress.getByName(target).hostName }
                        .getOrDefault("").takeUnless { it == target }.orEmpty()
                    hosts += GuardHostObservation(
                        ip = target,
                        hostname = hostName,
                        vendor = ouiRepo?.lookupVendor(null, false).orEmpty(),
                        deviceType = "UNKNOWN",
                        confidencePercent = if (hostName.isNotEmpty()) 20 else 10
                    )
                }
            }
            return GuardSweepSnapshot(cidr = cidr, ssid = ssid, hosts = hosts)
        }

        private fun tcpAlive(addr: InetAddress, port: Int, timeoutMs: Int): Boolean = runCatching {
            Socket().use { s -> s.connect(InetSocketAddress(addr, port), timeoutMs) }
            true
        }.getOrDefault(false)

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
}
