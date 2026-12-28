package com.example.wiprober.engine.network

import com.example.wiprober.EthernetAttempt
import com.example.wiprober.EthernetHardware
import com.example.wiprober.EthernetIssue
import com.example.wiprober.EthernetMethod
import com.example.wiprober.EthernetPath
import com.example.wiprober.EthernetProbes
import com.example.wiprober.EthernetStatus
import com.example.wiprober.EthernetTargets
import com.example.wiprober.EthernetTiming
import com.example.wiprober.EthernetAddress
import com.example.wiprober.gateways
import com.example.wiprober.internet
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.tools.Ipv4SubnetRequest
import com.example.wiprober.engine.tools.Ipv6SubnetRequest
import com.example.wiprober.engine.tools.PoeBudgetPlanner
import com.example.wiprober.engine.tools.RfLinkBudgetCalculator
import com.example.wiprober.engine.tools.RfLinkBudgetInput
import com.example.wiprober.engine.tools.TransferPinAuthGuard
import com.example.wiprober.engine.tools.VlsmCalculator
import com.example.wiprober.engine.tools.WifiLanAddressResolver
import com.example.wiprober.engine.tools.WifiQrAuthType
import com.example.wiprober.engine.tools.WifiQrCodec
import com.example.wiprober.engine.tools.WifiQrConfig
import com.example.wiprober.engine.tools.WifiTransferPathGuard
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.File
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Isolated JVM unit, loopback & degraded-mode tests for `:engines:engine-network` (M2):
 * null-safe Ethernet, DnsWireClient/RdapClient, 44-type DeviceClassifierEngine,
 * 3-state PortScanner on loopback ServerSocket(0), WifiFileTransferEngine PIN & `../` guards,
 * VLSM/PoE/RF/QR math, and EngineBus publication.
 */
class NetworkDegradedAndLoopbackTest {

    @Test
    fun ethernetHandlesMissingIfaceLinkAndNullEdgesWithoutNpe() = runBlocking {
        val timing = EthernetTiming()
        timing.observe(null, null, hasAddress = false, elapsed = 10L, wall = 100L)
        timing.observe("eth0" to 1, carrier = true, hasAddress = true, elapsed = 50L, wall = 140L)
        assertNull(timing.addressDelay) // No carrier-up transition observed => must stay null, zero NPE.

        timing.observe("eth0" to 1, carrier = false, hasAddress = false, elapsed = 100L, wall = 200L)
        timing.observe("eth0" to 1, carrier = true, hasAddress = false, elapsed = 150L, wall = 250L)
        timing.observe("eth0" to 1, carrier = true, hasAddress = true, elapsed = 400L, wall = 500L)
        assertEquals(250L, timing.addressDelay)

        assertNull(EthernetHardware.validSpeed(null))
        assertNull(EthernetHardware.validSpeed("65535"))
        assertNull(EthernetHardware.validSpeed("0"))
        assertEquals(1000, EthernetHardware.validSpeed("1000"))
        assertTrue(EthernetTargets.validHost("www.android.com"))
        assertFalse(EthernetTargets.validHost("-bad-.123"))

        val fakeProbes = object : EthernetProbes {
            override suspend fun echo(ip: InetAddress) = EthernetAttempt(ip.hostAddress ?: "unknown", EthernetMethod.ICMP, issue = EthernetIssue.TIMEOUT)
            override suspend fun tcp(literal: String, port: Int) = EthernetAttempt(literal, EthernetMethod.TCP53, 3.0)
            override suspend fun resolve(host: String) = EthernetAttempt(host, EthernetMethod.DNS, 4.0)
            override suspend fun https(host: String, address: InetAddress) = EthernetAttempt(host, EthernetMethod.HTTPS, http = 200)
        }
        assertEquals(EthernetIssue.NO_GATEWAY, fakeProbes.gateways(emptyList()).issue)
        val linkLocalPath = EthernetPath(1L, "eth0", listOf(EthernetAddress(InetAddress.getByName("169.254.1.2"), 16)), emptyList())
        assertEquals(EthernetStatus.LIMITED, fakeProbes.internet(linkLocalPath, EthernetTargets(), v4 = true).status)
        assertEquals(EthernetIssue.LOCAL_ONLY, fakeProbes.internet(linkLocalPath, EthernetTargets(), v4 = true).issue)
        assertEquals(EthernetIssue.NO_ADDRESS, fakeProbes.internet(linkLocalPath, EthernetTargets(), v4 = false).issue)
    }

    @Test
    fun dnsWireClientRoundTripsLoopbackUdpAndRdapBlocksPrivateAddresses() = runBlocking {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 2_000
            val responder = launch(Dispatchers.IO) {
                val reqBuf = ByteArray(512)
                val reqPkt = DatagramPacket(reqBuf, reqBuf.size)
                server.receive(reqPkt)
                val txId0 = reqBuf[0]; val txId1 = reqBuf[1]
                // Minimal DNS response: header (12B) + 1 answer (owner example.com, type A, class IN, TTL 60, len 4, 93.184.216.34)
                val resp = byteArrayOf(
                    txId0, txId1, 0x81.toByte(), 0x80.toByte(),
                    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
                    0x07, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
                    0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0x00,
                    0x00, 0x01, 0x00, 0x01,
                    0x00, 0x00, 0x00, 0x3C, 0x00, 0x04,
                    93.toByte(), 184.toByte(), 216.toByte(), 34.toByte()
                )
                server.send(DatagramPacket(resp, resp.size, reqPkt.address, reqPkt.port))
            }
            val result = DnsWireClient().query("example.com", DnsRecordType.A, "127.0.0.1", dnsPort = server.localPort, timeoutMs = 1_500)
            responder.join()
            assertNull(result.error)
            assertEquals(DnsTransport.UDP, result.transport)
            assertEquals(0, result.rcode)
            assertEquals("93.184.216.34", result.answers.single().value)
        }

        assertNull(DnsWireCodec.parseResponse(byteArrayOf(1, 2, 3), 3, 0x0102, DnsRecordType.A))

        val rdap = RdapClient()
        assertEquals(RdapStatus.PRIVATE_ADDRESS, rdap.lookupRdap("192.168.1.1", allowOnlineLookup = true).status)
        assertEquals(RdapStatus.OFFLINE_DISABLED, rdap.lookupRdap("example.com", allowOnlineLookup = false).status)
        assertFalse(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("169.254.10.2")))
        assertFalse(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("fc00::1")))
        assertTrue(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("1.1.1.1")))
        assertEquals("autnum" to "13335", RdapCodec.classifyRdapQuery("AS13335"))
    }

    @Test
    fun deviceClassifierCovers44TypesAndHandlesEmptyHost() {
        assertEquals(45, DeviceType.entries.size) // 44 concrete + UNKNOWN
        assertEquals(DeviceType.UNKNOWN, DeviceClassifierEngine.classify(DiscoveredLanHost("192.168.1.99")).primaryType)

        val nas = DeviceClassifierEngine.classify(
            DiscoveredLanHost("192.168.1.10", vendor = "Synology", hostname = "nas-hq", openPorts = setOf(5000, 5001), snmpSysDescr = "Synology DSM")
        )
        assertEquals(DeviceType.NAS, nas.primaryType)

        val cam = DeviceClassifierEngine.classify(
            DiscoveredLanHost("192.168.1.20", vendor = "Hikvision", openPorts = setOf(554, 8000), banners = mapOf(554 to "RTSP/1.0"))
        )
        assertEquals(DeviceType.IP_CAMERA, cam.primaryType)

        val plc = DeviceClassifierEngine.classify(
            DiscoveredLanHost("192.168.1.30", vendor = "Siemens AG", openPorts = setOf(502, 102), snmpSysDescr = "SIMATIC S7-1500")
        )
        assertEquals(DeviceType.INDUSTRIAL_PLC, plc.primaryType)
    }

    @Test
    fun portScannerDetectsOpenClosedAndFilteredStatesOnLoopback() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { openServer ->
            val openPort = openServer.localPort
            val scanner = PortScannerEngine()
            val settings = MapperSettings(lanTcpPorts = listOf(openPort, closedPort), lanTimeoutMs = 400, lanConcurrency = 8)
            val progress = scanner.scanOnce("127.0.0.1", settings, includeCommonPorts = false, grabBanner = false)
            assertTrue(progress.isComplete)
            val openRes = progress.portResults.first { it.port == openPort }
            val closedRes = progress.portResults.first { it.port == closedPort }
            assertEquals(PortStatus.OPEN, openRes.status)
            assertEquals(PortStatus.CLOSED, closedRes.status)
        }
        assertEquals(PortStatus.FILTERED, PortServiceCatalog.classifySocketException(SocketTimeoutException("timed out")))
        assertEquals(PortStatus.FILTERED, PortServiceCatalog.classifySocketException(NoRouteToHostException("no route")))
        assertEquals(PortStatus.CLOSED, PortServiceCatalog.classifySocketException(ConnectException("Connection refused")))
    }

    @Test
    fun wifiFileTransferGuardsEnforceRfc1918BindAntiTraversalAndPinLockout() {
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("0.0.0.0") as Inet4Address))
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("127.0.0.1") as Inet4Address))
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("169.254.1.2") as Inet4Address))
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("10.0.0.5") as Inet4Address))
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("172.16.0.1") as Inet4Address))
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("192.168.1.20") as Inet4Address))

        val root = File(System.getProperty("java.io.tmpdir"), "pinglynx_m2_xfer_guard")
        assertNull(WifiTransferPathGuard.resolveSafeChild(root, "../passwd"))
        assertNull(WifiTransferPathGuard.resolveSafeChild(root, "..%2Fpasswd"))
        assertNull(WifiTransferPathGuard.resolveSafeChild(root, "%252e%252e/passwd"))
        assertNull(WifiTransferPathGuard.resolveSafeChild(root, "sub/file.txt"))
        assertNull(WifiTransferPathGuard.resolveSafeChild(root, "bad\u0000name"))
        assertEquals("survey.esx", WifiTransferPathGuard.resolveSafeChild(root, "survey.esx")?.name)

        var clock = 10_000L
        val guard = TransferPinAuthGuard(maxFailures = 5, lockoutMs = 60_000L, clockMs = { clock })
        val pin = guard.currentPin()
        assertEquals(6, pin.length)
        repeat(5) { assertNull(guard.verifyPinAndCreateSession("192.168.1.44", "999999")) }
        assertTrue(guard.isLockedOut("192.168.1.44"))
        assertNull(guard.verifyPinAndCreateSession("192.168.1.44", pin))
        clock += 61_000L
        val token = guard.verifyPinAndCreateSession("192.168.1.44", pin)
        assertNotNull(token)
        assertTrue(guard.isValidSession(token))
        guard.rotatePin()
        assertFalse(guard.isValidSession(token))
    }

    @Test
    fun calculatorsAndEngineBusPublicationWorkDeterministically() {
        val v4 = VlsmCalculator.allocateIpv4(
            "10.10.0.0/24",
            listOf(Ipv4SubnetRequest("Staff", 100), Ipv4SubnetRequest("Guests", 25))
        ).getOrThrow()
        assertEquals(25, v4.allocations[0].prefix)
        assertEquals(27, v4.allocations[1].prefix)
        assertTrue(v4.freeBlocks.isNotEmpty())

        val v6 = VlsmCalculator.allocateIpv6(
            "2001:db8:1::/48",
            listOf(Ipv6SubnetRequest.forSubnetCount("Core", 4), Ipv6SubnetRequest("Mgmt", 64))
        ).getOrThrow()
        assertEquals(2, v6.allocations.size)

        val poe = PoeBudgetPlanner.fromCatalogQuantities(ApCatalog(), mapOf("u7-pro" to 4), headroomPercent = 20f)
        assertEquals(4, poe.totalPorts)
        assertNotNull(poe.recommendedSwitch)

        val mw = RfLinkBudgetCalculator.dbmToMw(20.0)
        assertEquals(20.0, RfLinkBudgetCalculator.mwToDbm(mw), 0.001)
        val link = RfLinkBudgetCalculator.computeLinkBudget(
            RfLinkBudgetInput(txPowerDbm = 17.0, txAntennaGainDbi = 5.0, distanceMeters = 30.0, frequencyMhz = 5180.0)
        )
        assertTrue(link.linkViable && link.fsplDb > 0.0 && link.fresnel1MidpointMeters > 0.0)

        val qr = WifiQrCodec.encode(WifiQrConfig("Site;A", WifiQrAuthType.SAE, "P@ss:w\\d", hidden = true))
        val parsed = WifiQrCodec.parse(qr)
        assertEquals("Site;A", parsed?.ssid)
        assertEquals(WifiQrAuthType.SAE, parsed?.authType)
        assertEquals("P@ss:w\\d", parsed?.password)
        assertTrue(parsed?.hidden == true)

        val bus = DefaultEngineBus()
        val summary = BusNetworkSummary("192.168.1.50", "192.168.1.1", 14, 420.5, 180.2, 3.1, 1_700_000_000_000L)
        bus.publishNetwork(summary)
        assertEquals(summary, bus.networkSummary.value)
        assertTrue(bus.tryEmitEvent(EngineEvent.EngineStateChanged(EngineId.M2_NETWORK.key, EngineState.Running, 1_700_000_000_000L)))
    }

    @Test
    fun safeNsdExecutorHandlesRapidStartCancelAndLateCallbacksWithoutRejection() {
        val backing = java.util.concurrent.Executors.newSingleThreadExecutor()
        val safeExec = LanScannerEngine.SafeNsdExecutor(backing)
        val executed = java.util.concurrent.atomic.AtomicInteger(0)

        repeat(20) {
            safeExec.activate()
            safeExec.execute { executed.incrementAndGet() }
            safeExec.deactivate()
            // Late callback posted right after cancellation must be discarded silently.
            safeExec.execute { executed.incrementAndGet() }
        }

        backing.shutdownNow()
        safeExec.activate()
        // Late callback posted after underlying executor is terminated must NOT throw RejectedExecutionException.
        safeExec.execute { executed.incrementAndGet() }
    }
}
