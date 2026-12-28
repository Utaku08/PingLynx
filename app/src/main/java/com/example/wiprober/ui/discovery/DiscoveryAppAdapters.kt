package com.example.wiprober.ui.discovery

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.data.db.*
import com.example.wiprober.engine.guard.GuardScanConfig
import com.example.wiprober.engine.guard.GuardScheduleMode
import com.example.wiprober.engine.guard.NetworkGuardWorker
import com.example.wiprober.engine.network.*
import com.example.wiprober.engine.tools.IpGeolocationClient
import com.example.wiprober.mapper.engine.LanDiscoveryProtocol
import com.example.wiprober.mapper.engine.MapperSettings
import io.pinglynx.feature.discovery.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

/**
 * Thin `:app` adapter bridging M2/M5 engines and `:core:core-storage` DAOs to
 * `:features:feature-lan-discovery`. Zero engines are constructed inside `@Composable`.
 */
object DiscoveryAppAdapters {

    fun createDependencies(
        context: Context,
        settingsProvider: () -> MapperSettings = { MapperSettings() }
    ): DiscoveryDependencies {
        val app = context.applicationContext
        val db = AppDatabase.getInstance(app)
        val lanHostDao = db.lanHostDao()
        val knownDeviceDao = db.knownDeviceDao()
        val ouiRepo = OuiLookupRepository.getInstance(app)
        val lanEngine = LanDiscoveryEngine(app, ouiRepo)
        val portScanner = PortScannerEngine()
        val netTools = NetToolsEngine()
        val ipGeoClient = IpGeolocationClient()
        val guardState = MutableStateFlow(
            GuardSnapshotDto(engineState = checkNotificationDegraded(app) ?: EngineState.Idle)
        )

        val lanPort = object : LanDiscoveryPort {
            override suspend fun detectLocalCidr(): String? =
                withContext(DefaultDispatcherProvider.io) { lanEngine.detectLocalCidr() }

            override suspend fun loadCachedHosts(): List<DiscoveredHostDto> =
                lanHostDao.getAll(256).map(::toHostDto)

            override suspend fun saveHosts(hosts: List<DiscoveredHostDto>) {
                if (hosts.isNotEmpty()) lanHostDao.upsertAll(hosts.map(::toLanHostRecord))
            }

            override suspend fun saveHost(host: DiscoveredHostDto) {
                lanHostDao.upsert(toLanHostRecord(host))
            }

            override fun discover(cidr: String): Flow<DiscoveryProgressDto> =
                lanEngine.discover(settingsProvider().sanitized(), cidr).map { p ->
                    DiscoveryProgressDto(
                        p.cidr, p.scannedCount, p.totalCount,
                        p.hosts.map(::toHostDto), p.isComplete, p.error
                    )
                }
        }

        val portPort = object : PortScannerPort {
            override fun scan(ip: String, ports: List<Int>): Flow<PortScanProgressDto> {
                val base = settingsProvider().sanitized()
                val cfg = if (ports.isNotEmpty()) base.copy(lanTcpPorts = ports) else base
                return portScanner.scan(ip, cfg, includeCommonPorts = ports.isEmpty()).map { p ->
                    PortScanProgressDto(
                        p.host, p.scannedCount, p.totalCount,
                        p.openPorts.map { OpenPortDto(it.port, it.serviceName, it.banner, it.latencyMs.toLong()) },
                        p.isComplete, p.error
                    )
                }
            }
        }

        val guardPort = object : NetworkGuardPort {
            override val state: StateFlow<GuardSnapshotDto> = guardState.asStateFlow()

            private suspend fun reload(
                isScheduled: Boolean = guardState.value.isScheduled,
                intervalMinutes: Int = guardState.value.scheduleIntervalMinutes,
                lastScanMs: Long = guardState.value.lastScanMs
            ): GuardSnapshotDto {
                val ssid = resolveCurrentSsid(app, lanEngine.detectLocalCidr().orEmpty())
                val mapped = knownDeviceDao.getBySsid(ssid, 512).map(::toKnownDeviceDto)
                return GuardSnapshotDto(
                    devices = mapped,
                    newDeviceCount = mapped.count { it.trust == TrustStatus.UNKNOWN },
                    isScheduled = isScheduled,
                    scheduleIntervalMinutes = intervalMinutes,
                    lastScanMs = lastScanMs,
                    engineState = checkNotificationDegraded(app) ?: EngineState.Idle
                ).also { guardState.value = it }
            }

            override suspend fun refresh(): AppResult<GuardSnapshotDto> =
                runSafe(ErrorCode.IO_FAILURE) { reload(lastScanMs = System.currentTimeMillis()) }

            override suspend fun setTrust(key: String, trust: TrustStatus): AppResult<Unit> =
                runSafe(ErrorCode.IO_FAILURE) {
                    val (ssid, mac) = splitKey(app, lanEngine, key)
                    val cur = knownDeviceDao.getByKey(ssid, mac)
                    val dbTrust = when (trust) {
                        TrustStatus.TRUSTED -> KnownDeviceTrust.TRUSTED
                        TrustStatus.WATCHED -> KnownDeviceTrust.WATCHED
                        TrustStatus.UNKNOWN -> KnownDeviceTrust.UNKNOWN
                    }
                    knownDeviceDao.setTrust(ssid, mac, dbTrust, cur?.watched == true || trust == TrustStatus.WATCHED)
                    reload()
                }

            override suspend fun setWatched(key: String, watched: Boolean): AppResult<Unit> =
                runSafe(ErrorCode.IO_FAILURE) {
                    val (ssid, mac) = splitKey(app, lanEngine, key)
                    val trust = knownDeviceDao.getByKey(ssid, mac)?.trust ?: KnownDeviceTrust.UNKNOWN
                    knownDeviceDao.setTrust(ssid, mac, trust, watched)
                    reload()
                }

            override suspend fun renameDevice(key: String, label: String): AppResult<Unit> =
                runSafe(ErrorCode.IO_FAILURE) {
                    val (ssid, mac) = splitKey(app, lanEngine, key)
                    val cur = knownDeviceDao.getByKey(ssid, mac) ?: return@runSafe
                    knownDeviceDao.upsert(cur.copy(customLabel = label.trim().take(96)))
                    reload()
                }

            override suspend fun setSchedule(enabled: Boolean, intervalMinutes: Int): AppResult<Unit> =
                runSafe(ErrorCode.INTERNAL) {
                    val hours = (intervalMinutes / 60).coerceIn(1, 24)
                    if (enabled) NetworkGuardWorker.schedulePeriodic(app, GuardScanConfig(GuardScheduleMode.IntervalHours(hours)))
                    else NetworkGuardWorker.cancel(app)
                    reload(isScheduled = enabled, intervalMinutes = hours * 60)
                }
        }

        val lookupPort = object : LookupAndWolPort {
            override fun discoverUpnpMdns(timeoutMs: Long): Flow<List<ServiceRecordDto>> {
                val base = settingsProvider().sanitized()
                    .copy(lanProtocols = setOf(LanDiscoveryProtocol.UPNP, LanDiscoveryProtocol.MDNS, LanDiscoveryProtocol.UBNT))
                val cidr = base.lanCidr.ifBlank { lanEngine.detectLocalCidr().orEmpty() }
                return lanEngine.discover(base, cidr).map { p ->
                    p.hosts.map { h ->
                        ServiceRecordDto(
                            protocol = h.discoveredBy.joinToString("/") { it.name }.ifBlank { "mDNS" },
                            name = h.hostname.ifBlank { h.ip },
                            ip = h.ip,
                            port = h.openPorts.minOrNull(),
                            details = (listOfNotNull(h.vendor.ifBlank { null }) + h.serviceTags).joinToString(" · ")
                        )
                    }
                }
            }

            override fun discoverNetbiosLlmnr(cidr: String?): Flow<List<ServiceRecordDto>> {
                val base = settingsProvider().sanitized()
                    .copy(lanProtocols = setOf(LanDiscoveryProtocol.NETBIOS, LanDiscoveryProtocol.MDNS))
                val targetCidr = cidr?.trim().orEmpty().ifBlank { base.lanCidr.ifBlank { "192.168.1.0/24" } }
                return lanEngine.discover(base, targetCidr).map { p ->
                    p.hosts.map { h ->
                        ServiceRecordDto(
                            protocol = h.discoveredBy.joinToString("/") { it.name }.ifBlank { "NetBIOS" },
                            name = h.hostname.ifBlank { h.ip },
                            ip = h.ip,
                            port = h.openPorts.minOrNull(),
                            details = listOfNotNull(h.mac, h.vendor.ifBlank { null }).joinToString(" · ")
                        )
                    }
                }
            }

            override suspend fun lookupIpGeo(target: String, userOptIn: Boolean): AppResult<IpGeoDto> =
                runSafe(ErrorCode.IO_FAILURE) {
                    val res = ipGeoClient.lookup(target.trim().ifBlank { null }, userOptIn)
                    if (res.error != null) throw IllegalStateException(res.error)
                    IpGeoDto(target.trim(), res.ip, res.country, res.city, res.isp, res.asn, "", res.latitude, res.longitude)
                }

            override suspend fun lookupMacOui(mac: String): AppResult<OuiLookupDto> =
                withContext(DefaultDispatcherProvider.io) {
                    val res = ouiRepo.lookup(mac.trim(), enabled = true)
                        ?: return@withContext AppResult.Failure(ErrorCode.INVALID_INPUT, "Format MAC/OUI invalide")
                    AppResult.Success(OuiLookupDto(mac.trim().uppercase(), res.ouiHex, res.vendor ?: "Inconnu"))
                }

            override suspend fun sendWakeOnLan(mac: String, broadcastIp: String, port: Int): AppResult<WolResultDto> =
                netTools.sendWakeOnLan(mac, broadcastIp, port).map { r ->
                    WolResultDto(
                        r.macAddress, r.broadcastIp, r.port, System.currentTimeMillis(),
                        "Magic packet (${r.packetBytes} B) envoyé à ${r.macAddress} via ${r.broadcastIp}:${r.port}"
                    )
                }
        }

        return DiscoveryDependencies(lanPort, portPort, guardPort, lookupPort, DefaultDispatcherProvider)
    }

    /** Routes degraded-state remediation safely without bare `startActivity`. */
    fun handleRemediation(
        context: Context,
        action: RemediationAction,
        onRequestPermissions: ((Array<String>) -> Unit)? = null
    ) {
        if (action is RemediationAction.RequestPermissions && onRequestPermissions != null) {
            onRequestPermissions(action.permissions.toTypedArray())
        } else {
            SafeIntentLauncher.launchRemediation(context, action)
        }
    }

    private fun checkNotificationDegraded(context: Context): EngineState.Degraded? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        return if (granted) null else EngineState.Degraded(
            code = com.example.wiprober.core.engine.DegradeCode.PERMISSION_DENIED,
            reason = "Notifications désactivées : autorisez POST_NOTIFICATIONS pour recevoir les alertes Network Guard (Android 13+).",
            recoverable = true,
            remediation = RemediationAction.RequestPermissions(listOf(Manifest.permission.POST_NOTIFICATIONS))
        )
    }

    @Suppress("DEPRECATION")
    private fun resolveCurrentSsid(context: Context, cidrFallback: String): String {
        val raw = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.connectionInfo?.ssid?.trim()?.removeSurrounding("\"")
        }.getOrNull()
        return if (raw.isNullOrBlank() || raw == "<unknown ssid>") {
            if (cidrFallback.isNotBlank()) "lan:$cidrFallback" else "default"
        } else NetworkGuardCodecs.normalizeSsid(raw)
    }

    private fun splitKey(context: Context, lanEngine: LanDiscoveryEngine, key: String): Pair<String, String> {
        val sep = key.indexOf('|')
        return if (sep in 1 until key.lastIndex) key.substring(0, sep) to key.substring(sep + 1)
        else resolveCurrentSsid(context, lanEngine.detectLocalCidr().orEmpty()) to key
    }

    private fun toHostDto(h: DiscoveredLanHost): DiscoveredHostDto {
        val cls = DeviceClassifierEngine.classify(h)
        return DiscoveredHostDto(
            h.ip, h.mac, h.hostname, h.vendor, h.serviceTags, h.openPorts,
            h.discoveredBy.map(::toDiscoverySource).toSet(), h.rttMs?.toDouble(),
            toCategoryDto(cls.category), cls.primaryType.label, h.lastSeenMs
        )
    }

    private fun toHostDto(r: LanHostRecord) = DiscoveredHostDto(
        r.ip, r.mac, r.hostname, r.vendor, r.serviceTags.toSet(), r.openPorts.toSet(),
        setOf(DiscoverySource.CACHE), lastSeenMs = r.lastSeenMs
    )

    private fun toLanHostRecord(h: DiscoveredHostDto) = LanHostRecord(
        h.ip, h.mac, h.hostname, h.vendor, h.serviceTags.sorted(), h.openPorts.sorted(), h.lastSeenMs
    )

    private fun toKnownDeviceDto(d: KnownDevice) = KnownDeviceDto(
        "${d.ssid}|${d.mac}", d.lastIp, d.mac, d.customLabel.ifBlank { d.hostname }, d.vendor,
        when (d.trust) {
            KnownDeviceTrust.TRUSTED -> TrustStatus.TRUSTED
            KnownDeviceTrust.WATCHED -> TrustStatus.WATCHED
            KnownDeviceTrust.UNKNOWN, KnownDeviceTrust.BLOCKED -> TrustStatus.UNKNOWN
        },
        d.watched, d.isOnline, d.lastSeenTs
    )

    private fun toDiscoverySource(p: LanDiscoveryProtocol) = when (p) {
        LanDiscoveryProtocol.ARP -> DiscoverySource.ARP
        LanDiscoveryProtocol.MDNS -> DiscoverySource.MDNS
        LanDiscoveryProtocol.UPNP -> DiscoverySource.SSDP
        LanDiscoveryProtocol.NETBIOS -> DiscoverySource.NETBIOS
        LanDiscoveryProtocol.SNMP, LanDiscoveryProtocol.UBNT -> DiscoverySource.TCP
    }

    private fun toCategoryDto(cat: DeviceCategory) = when (cat) {
        DeviceCategory.NETWORK_INFRA -> DeviceCategoryDto.NETWORK_INFRA
        DeviceCategory.COMPUTE_SERVER -> DeviceCategoryDto.COMPUTE_SERVER
        DeviceCategory.OFFICE_COMMS -> DeviceCategoryDto.OFFICE_COMMS
        DeviceCategory.PERSONAL_MOBILE -> DeviceCategoryDto.MOBILE_PERSONAL
        DeviceCategory.MEDIA_GAMING, DeviceCategory.SMART_HOME_IOT -> DeviceCategoryDto.IOT_MEDIA
        DeviceCategory.SECURITY_BUILDING -> DeviceCategoryDto.SECURITY_CAMERA
        DeviceCategory.INDUSTRIAL_POWER, DeviceCategory.UNKNOWN -> DeviceCategoryDto.UNKNOWN
    }
}
