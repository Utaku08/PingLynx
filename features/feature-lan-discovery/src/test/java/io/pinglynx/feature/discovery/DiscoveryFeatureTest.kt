package io.pinglynx.feature.discovery

import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class DiscoveryFeatureTest {

    private class FakeLanDiscoveryPort : LanDiscoveryPort {
        var discoverCalls = 0
        var savedHosts: List<DiscoveredHostDto> = emptyList()
        var cachedHosts: List<DiscoveredHostDto> = emptyList()
        var flowProvider: (String) -> Flow<DiscoveryProgressDto> = { cidr -> flowOf(DiscoveryProgressDto(cidr, 0, 0, emptyList(), true)) }

        override suspend fun detectLocalCidr(): String? = "192.168.10.0/24"
        override suspend fun loadCachedHosts(): List<DiscoveredHostDto> = cachedHosts
        override suspend fun saveHosts(hosts: List<DiscoveredHostDto>) { savedHosts = hosts }
        override suspend fun saveHost(host: DiscoveredHostDto) { savedHosts = savedHosts + host }
        override fun discover(cidr: String): Flow<DiscoveryProgressDto> {
            discoverCalls++
            return flowProvider(cidr)
        }
    }

    private class FakePortScannerPort : PortScannerPort {
        var flowProvider: (String, List<Int>) -> Flow<PortScanProgressDto> = { ip, _ ->
            flowOf(PortScanProgressDto(ip, 0, 0, emptyList(), true))
        }
        override fun scan(ip: String, ports: List<Int>): Flow<PortScanProgressDto> = flowProvider(ip, ports)
    }

    private class FakeNetworkGuardPort : NetworkGuardPort {
        private val _state = MutableStateFlow(GuardSnapshotDto())
        override val state: StateFlow<GuardSnapshotDto> = _state.asStateFlow()

        override suspend fun refresh(): AppResult<GuardSnapshotDto> = AppResult.Success(_state.value)
        override suspend fun setTrust(key: String, trust: TrustStatus): AppResult<Unit> {
            _state.update { s -> s.copy(devices = s.devices.map { if (it.key == key) it.copy(trust = trust) else it }) }
            return AppResult.Success(Unit)
        }
        override suspend fun setWatched(key: String, watched: Boolean): AppResult<Unit> {
            _state.update { s -> s.copy(devices = s.devices.map { if (it.key == key) it.copy(watched = watched) else it }) }
            return AppResult.Success(Unit)
        }
        override suspend fun renameDevice(key: String, label: String): AppResult<Unit> {
            _state.update { s -> s.copy(devices = s.devices.map { if (it.key == key) it.copy(label = label) else it }) }
            return AppResult.Success(Unit)
        }
        override suspend fun setSchedule(enabled: Boolean, intervalMinutes: Int): AppResult<Unit> {
            _state.update { it.copy(isScheduled = enabled, scheduleIntervalMinutes = intervalMinutes) }
            return AppResult.Success(Unit)
        }
        fun emit(snapshot: GuardSnapshotDto) { _state.value = snapshot }
    }

    private class FakeLookupAndWolPort : LookupAndWolPort {
        var geoCalls = 0
        var wolCalls = 0
        var upnpFlow: Flow<List<ServiceRecordDto>> = flowOf(emptyList())
        var netbiosFlow: Flow<List<ServiceRecordDto>> = flowOf(emptyList())

        override fun discoverUpnpMdns(timeoutMs: Long): Flow<List<ServiceRecordDto>> = upnpFlow
        override fun discoverNetbiosLlmnr(cidr: String?): Flow<List<ServiceRecordDto>> = netbiosFlow
        override suspend fun lookupIpGeo(target: String, userOptIn: Boolean): AppResult<IpGeoDto> {
            geoCalls++
            return if (!userOptIn) AppResult.Failure(ErrorCode.PERMISSION_DENIED, "Opt-in requis")
            else AppResult.Success(IpGeoDto(target, "8.8.8.8", "US", "Mountain View", "Google", "AS15169", "UTC"))
        }
        override suspend fun lookupMacOui(mac: String): AppResult<OuiLookupDto> =
            AppResult.Success(OuiLookupDto(mac, mac.take(8), "Cisco Systems", "US"))
        override suspend fun sendWakeOnLan(mac: String, broadcastIp: String, port: Int): AppResult<WolResultDto> {
            wolCalls++
            return AppResult.Success(WolResultDto(mac, broadcastIp, port, 1234L, "Sent to $mac"))
        }
    }

    private fun newDeps(
        lan: FakeLanDiscoveryPort = FakeLanDiscoveryPort(),
        scanner: FakePortScannerPort = FakePortScannerPort(),
        guard: FakeNetworkGuardPort = FakeNetworkGuardPort(),
        lookup: FakeLookupAndWolPort = FakeLookupAndWolPort()
    ): DiscoveryDependencies = DiscoveryDependencies(
        lanDiscovery = lan,
        portScanner = scanner,
        networkGuard = guard,
        lookupAndWol = lookup,
        dispatchers = FixedDispatcherProvider(Dispatchers.Unconfined),
        clockMs = { 10_000L }
    )

    @Test
    fun invalidCidrRejectedWithoutCallingPort() {
        val lan = FakeLanDiscoveryPort()
        val vm = DiscoveryViewModel(newDeps(lan = lan))
        vm.startScan("999.168.1.0/24")
        assertEquals(0, lan.discoverCalls)
        assertFalse(vm.state.value.isScanning)
        assertNotNull(vm.state.value.error)
    }

    @Test
    fun scanStreamsProgressSavesHostsAndStopCancels() = runBlocking {
        val lan = FakeLanDiscoveryPort()
        val host = DiscoveredHostDto("192.168.10.1", "AA:BB:CC:DD:EE:01", "gw", "Ubiquiti", category = DeviceCategoryDto.NETWORK_INFRA)
        val live = MutableSharedFlow<DiscoveryProgressDto>(extraBufferCapacity = 4)
        lan.flowProvider = { live }
        val vm = DiscoveryViewModel(newDeps(lan = lan))

        val received = async(start = CoroutineStart.UNDISPATCHED) {
            vm.state.first { it.hosts.size == 1 && !it.isScanning }
        }
        vm.startScan("192.168.10.0/24")
        assertTrue(vm.state.value.isScanning)
        live.emit(DiscoveryProgressDto("192.168.10.0/24", 128, 254, listOf(host), isComplete = false))
        assertEquals(128, vm.state.value.scannedCount)
        live.emit(DiscoveryProgressDto("192.168.10.0/24", 254, 254, listOf(host), isComplete = true))
        val done = withTimeout(2_000L) { received.await() }
        assertEquals(1, done.hosts.size)
        assertEquals(1, lan.savedHosts.size)

        lan.flowProvider = { flow { awaitCancellation() } }
        vm.startScan("192.168.10.0/24")
        assertTrue(vm.state.value.isScanning)
        vm.stopScan()
        assertFalse(vm.state.value.isScanning)
    }

    @Test
    fun filterAllNineCategoriesAndSearchQuery() {
        val hosts = listOf(
            DiscoveredHostDto("192.168.1.1", hostname = "router", category = DeviceCategoryDto.NETWORK_INFRA),
            DiscoveredHostDto("192.168.1.10", hostname = "nas", category = DeviceCategoryDto.COMPUTE_SERVER, openPorts = setOf(22, 445)),
            DiscoveredHostDto("192.168.1.11", hostname = "pixel", category = DeviceCategoryDto.MOBILE_PERSONAL),
            DiscoveredHostDto("192.168.1.12", hostname = "hp-laser", category = DeviceCategoryDto.OFFICE_COMMS, openPorts = setOf(9100)),
            DiscoveredHostDto("192.168.1.13", hostname = "cam-front", category = DeviceCategoryDto.SECURITY_CAMERA, openPorts = setOf(554)),
            DiscoveredHostDto("192.168.1.14", hostname = "bulb", category = DeviceCategoryDto.IOT_MEDIA, serviceTags = setOf("mdns")),
            DiscoveredHostDto("192.168.1.15", hostname = "web", openPorts = setOf(443))
        )
        val lan = FakeLanDiscoveryPort().apply {
            flowProvider = { cidr -> flowOf(DiscoveryProgressDto(cidr, 7, 7, hosts, true)) }
        }
        val vm = DiscoveryViewModel(newDeps(lan = lan))
        vm.startScan("192.168.1.0/24")

        val expected = mapOf(
            DiscoveryFilterCategory.INFRA to "router",
            DiscoveryFilterCategory.SERVER to "nas",
            DiscoveryFilterCategory.MOBILE to "pixel",
            DiscoveryFilterCategory.PRINTER to "hp-laser",
            DiscoveryFilterCategory.CAMERA to "cam-front",
            DiscoveryFilterCategory.IOT to "bulb",
            DiscoveryFilterCategory.SSH to "nas",
            DiscoveryFilterCategory.HTTP to "web",
            DiscoveryFilterCategory.SMB to "nas"
        )
        assertEquals(9, expected.size)
        expected.forEach { (cat, expectedHost) ->
            vm.selectCategory(cat)
            assertEquals("Category $cat", listOf(expectedHost), vm.state.value.filteredHosts.map { it.hostname })
            vm.selectCategory(cat) // toggle off
        }
        vm.updateSearch("laser")
        assertEquals(listOf("hp-laser"), vm.state.value.filteredHosts.map { it.hostname })
    }

    @Test
    fun buildTopologyNodesDeterministic2DAnd3D() {
        val h1 = DiscoveredHostDto("192.168.1.20", "AA:BB:CC:00:00:20", "srv", category = DeviceCategoryDto.COMPUTE_SERVER)
        val gw = DiscoveredHostDto("192.168.1.1", "AA:BB:CC:00:00:01", "gw", category = DeviceCategoryDto.NETWORK_INFRA)
        val known = mapOf("AA:BB:CC:00:00:20" to KnownDeviceDto("AA:BB:CC:00:00:20", h1.ip, h1.mac, label = "NAS-Main", watched = true))

        val nodesA = buildTopologyNodes(listOf(h1, gw), known)
        val nodesB = buildTopologyNodes(listOf(gw, h1), known)
        assertEquals(nodesA, nodesB)
        assertTrue(nodesA.first().isGateway)
        assertEquals(0, nodesA.first().ringIndex)
        assertEquals(TopologyNodeStatus.TRUSTED, nodesA.first().status)
        assertEquals("NAS-Main", nodesA[1].label)
        assertEquals(2, nodesA[1].ringIndex)
        assertEquals(TopologyNodeStatus.WATCHED, nodesA[1].status)

        val vm = DiscoveryViewModel(newDeps())
        vm.setTopologyMode(TopologyViewMode.RADIAL_2D)
        assertEquals(TopologyViewMode.RADIAL_2D, vm.state.value.topologyMode)
    }

    @Test
    fun guardTrustRenameScheduleAndDegradedState() {
        val guard = FakeNetworkGuardPort()
        val dev = KnownDeviceDto("AA:BB:CC:11:22:33", "192.168.1.50", "AA:BB:CC:11:22:33", label = "Old", trust = TrustStatus.UNKNOWN)
        val degraded = EngineState.Degraded(DegradeCode.PERMISSION_DENIED, "Location off", true, RemediationAction.OpenLocationSettings)
        guard.emit(GuardSnapshotDto(devices = listOf(dev), newDeviceCount = 1, engineState = degraded))

        val vm = DiscoveryViewModel(newDeps(guard = guard))
        assertEquals(degraded, vm.guardState.value.engineState)
        assertEquals(degraded, vm.state.value.engineState)

        vm.setDeviceTrust(dev.key, TrustStatus.TRUSTED)
        vm.renameDevice(dev.key, "Workstation")
        vm.setGuardSchedule(true, 30)
        assertEquals(TrustStatus.TRUSTED, vm.guardState.value.devices.first().trust)
        assertEquals("Workstation", vm.guardState.value.devices.first().label)
        assertTrue(vm.guardState.value.isScheduled)
        assertEquals(30, vm.guardState.value.scheduleIntervalMinutes)
    }

    @Test
    fun exportCsvAndJsonReflectFilteredHosts() {
        val hosts = listOf(
            DiscoveredHostDto("192.168.1.1", "AA:BB:CC:00:00:01", "gw,main", "Vendor\"X", openPorts = setOf(80)),
            DiscoveredHostDto("192.168.1.2", hostname = "other")
        )
        val lan = FakeLanDiscoveryPort().apply {
            flowProvider = { cidr -> flowOf(DiscoveryProgressDto(cidr, 2, 2, hosts, true)) }
        }
        val vm = DiscoveryViewModel(newDeps(lan = lan))
        vm.startScan("192.168.1.0/24")
        vm.updateSearch("gw")

        val csv = vm.exportCsv()
        assertTrue(csv.contains("\"gw,main\""))
        assertTrue(csv.contains("\"Vendor\"\"X\""))
        assertFalse(csv.contains("other"))

        val json = vm.exportJson()
        assertTrue(json.contains("\"ip\":\"192.168.1.1\""))
        assertTrue(json.contains("\"openPorts\":[80]"))
        assertFalse(json.contains("192.168.1.2"))
    }

    @Test
    fun portScanThreeStatesIdleRunningComplete() = runBlocking {
        val scanner = FakePortScannerPort()
        val live = MutableSharedFlow<PortScanProgressDto>(extraBufferCapacity = 4)
        scanner.flowProvider = { _, _ -> live }
        val vm = DiscoveryToolsViewModel(newDeps(scanner = scanner))

        // Idle
        assertFalse(vm.state.value.isPortScanning)
        assertFalse(vm.state.value.portScanComplete)

        // Running
        val done = async(start = CoroutineStart.UNDISPATCHED) {
            vm.state.first { it.portScanComplete }
        }
        vm.startPortScan("192.168.1.10", listOf(22, 80))
        assertTrue(vm.state.value.isPortScanning)
        live.emit(PortScanProgressDto("192.168.1.10", 1, 2, listOf(OpenPortDto(22, "SSH", "OpenSSH")), false))
        assertEquals(1, vm.state.value.openPorts.size)

        // Complete
        live.emit(PortScanProgressDto("192.168.1.10", 2, 2, listOf(OpenPortDto(22, "SSH", "OpenSSH")), true))
        val finalState = withTimeout(2_000L) { done.await() }
        assertFalse(finalState.isPortScanning)
        assertTrue(finalState.portScanComplete)
        assertNull(finalState.portScanError)
    }

    @Test
    fun ipGeoRequiresExplicitOptIn() {
        val lookup = FakeLookupAndWolPort()
        val vm = DiscoveryToolsViewModel(newDeps(lookup = lookup))

        vm.lookupIpGeo("8.8.8.8")
        assertEquals(0, lookup.geoCalls)
        assertNotNull(vm.state.value.ipGeoError)

        vm.setIpGeoOptIn(true)
        vm.lookupIpGeo("8.8.8.8")
        assertEquals(1, lookup.geoCalls)
        assertEquals("US", vm.state.value.ipGeoResult?.country)
    }

    @Test
    fun macOuiAndWolValidateAndResolve() {
        val lookup = FakeLookupAndWolPort()
        val vm = DiscoveryToolsViewModel(newDeps(lookup = lookup))

        vm.lookupMacOui("bad-mac")
        assertNotNull(vm.state.value.ouiError)
        vm.lookupMacOui("aa-bb-cc-11-22-33")
        assertEquals("AA:BB:CC:11:22:33", vm.state.value.ouiResult?.mac)
        assertEquals("Cisco Systems", vm.state.value.ouiResult?.vendor)

        vm.sendWakeOnLan("not-a-mac")
        assertEquals(0, lookup.wolCalls)
        vm.sendWakeOnLan("aa:bb:cc:11:22:33", "192.168.1.255", 9)
        assertEquals(1, lookup.wolCalls)
        assertEquals("AA:BB:CC:11:22:33", vm.state.value.wolResult?.mac)
    }

    @Test
    fun toolsStopAllCancelsActiveFlows() {
        val scanner = FakePortScannerPort().apply { flowProvider = { _, _ -> flow { awaitCancellation() } } }
        val lookup = FakeLookupAndWolPort().apply {
            upnpFlow = flow { awaitCancellation() }
            netbiosFlow = flow { awaitCancellation() }
        }
        val vm = DiscoveryToolsViewModel(newDeps(scanner = scanner, lookup = lookup))
        vm.startPortScan("192.168.1.10")
        vm.startUpnpMdns()
        vm.startNetbiosLlmnr("192.168.1.0/24")
        assertEquals(3, vm.state.value.activeToolCount)
        vm.stopAll()
        assertEquals(0, vm.state.value.activeToolCount)
    }
}
