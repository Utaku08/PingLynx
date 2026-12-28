package com.example.wiprober.engine.network

import com.example.wiprober.EthernetAttempt
import com.example.wiprober.EthernetIssue
import com.example.wiprober.EthernetMethod
import com.example.wiprober.EthernetProbes
import com.example.wiprober.EthernetStatus
import com.example.wiprober.EthernetTiming
import com.example.wiprober.gateways
import com.example.wiprober.IperfCommand
import com.example.wiprober.engine.predictive.ApCatalog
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
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM contract tests for `:engines:engine-network` (M2). */
class EngineNetworkContractTest {

    @Test
    fun dnsWireCodecAndRdapSsrfGuardValidateInputs() {
        assertTrue(DnsWireCodec.isValidDomain("example.com"))
        assertFalse(DnsWireCodec.isValidDomain("-invalid.com"))
        assertEquals("1.0.0.1.in-addr.arpa", DnsWireCodec.toReverseArpa("1.0.0.1"))
        val query = DnsWireCodec.buildQuery("example.com", DnsRecordType.A, 0x1234)
        assertTrue(query.size > 12)
        assertEquals("NXDOMAIN", DnsWireCodec.rcodeName(3))

        assertFalse(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("192.168.1.10")))
        assertFalse(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(RdapCodec.isPublicRoutableAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test
    fun ethernetTimingAndGatewaysHandleNullsWithoutThrowing() = runBlocking {
        val timing = EthernetTiming()
        timing.observe("eth0" to 1, carrier = false, hasAddress = false, elapsed = 100L, wall = 1_000L)
        timing.observe("eth0" to 1, carrier = true, hasAddress = false, elapsed = 200L, wall = 1_100L)
        timing.observe("eth0" to 1, carrier = true, hasAddress = true, elapsed = 550L, wall = 1_450L)
        assertEquals(350L, timing.addressDelay)

        val probes = object : EthernetProbes {
            override suspend fun echo(ip: InetAddress) = EthernetAttempt("192.0.2.1", EthernetMethod.ICMP, 2.5)
            override suspend fun tcp(literal: String, port: Int) = EthernetAttempt(literal, EthernetMethod.TCP53, 3.0)
            override suspend fun resolve(host: String) = EthernetAttempt(host, EthernetMethod.DNS, 4.0)
            override suspend fun https(host: String, address: InetAddress) = EthernetAttempt(host, EthernetMethod.HTTPS, http = 200)
        }
        val res = probes.gateways(listOf(InetAddress.getByName("192.0.2.1")))
        assertEquals(EthernetStatus.PASS, res.status)
    }

    @Test
    fun deviceClassifierAndPortStatusClassifyAccurately() {
        val host = DiscoveredLanHost(
            ip = "192.168.1.50",
            mac = "24:A4:3C:11:22:33",
            hostname = "uap-lobby",
            vendor = "Ubiquiti",
            openPorts = setOf(22, 10001),
            serviceTags = setOf("UBNT", "UAP-AC-PRO")
        )
        val result = DeviceClassifierEngine.classify(host)
        assertEquals(DeviceType.ACCESS_POINT, result.primaryType)
        assertTrue(result.confidencePercent >= 60)
        assertEquals(PortStatus.FILTERED, PortServiceCatalog.classifySocketException(SocketTimeoutException("timeout")))
        assertEquals(listOf("-c", "192.168.1.1", "-t", "5"), IperfCommand.arguments("iperf3 -c 192.168.1.1 -t 5"))
    }

    @Test
    fun fileTransferGuardsEnforcePrivateBindAntiTraversalAndPinLockout() {
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("0.0.0.0") as Inet4Address))
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("127.0.0.1") as Inet4Address))
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("192.168.10.25") as Inet4Address))

        val root = File(System.getProperty("java.io.tmpdir"), "pinglynx_xfer_test")
        assertNull(WifiTransferPathGuard.resolveSafeChild(root, "../secret.txt"))
        assertNull(WifiTransferPathGuard.sanitizeUploadFilename("%2e%2e/evil"))
        assertEquals("report.esx", WifiTransferPathGuard.sanitizeUploadFilename("report.esx"))

        var now = 1_000L
        val auth = TransferPinAuthGuard(maxFailures = 3, lockoutMs = 60_000L, clockMs = { now })
        val pin = auth.currentPin()
        assertEquals(6, pin.length)
        repeat(3) { assertNull(auth.verifyPinAndCreateSession("192.168.1.5", "000000")) }
        assertTrue(auth.isLockedOut("192.168.1.5"))
        assertNull(auth.verifyPinAndCreateSession("192.168.1.5", pin))
        now += 61_000L
        assertNotNull(auth.verifyPinAndCreateSession("192.168.1.5", pin))
    }

    @Test
    fun calculatorsCoverVlsmPoeRfAndWifiQr() {
        val vlsm = VlsmCalculator.allocateIpv4(
            "192.168.10.0/24",
            listOf(
                com.example.wiprober.engine.tools.Ipv4SubnetRequest("Corp", 50),
                com.example.wiprober.engine.tools.Ipv4SubnetRequest("IoT", 20)
            )
        ).getOrThrow()
        assertEquals(2, vlsm.allocations.size)
        assertEquals(26, vlsm.allocations[0].prefix)

        val poe = PoeBudgetPlanner.fromCatalogQuantities(ApCatalog(), mapOf("u7-pro" to 2))
        assertEquals(2, poe.totalPorts)
        assertTrue(poe.requiredBudgetWatts > 42f)

        val rf = RfLinkBudgetCalculator.computeLinkBudget(
            RfLinkBudgetInput(txPowerDbm = 17.0, distanceMeters = 50.0, frequencyMhz = 5180.0)
        )
        assertTrue(rf.linkViable)

        val qr = WifiQrCodec.encode(WifiQrConfig("OfficeNet", WifiQrAuthType.WPA, "Secret;Pass"))
        assertEquals("OfficeNet", WifiQrCodec.parse(qr)?.ssid)
        assertEquals("Secret;Pass", WifiQrCodec.parse(qr)?.password)
    }

    @Test
    fun ethernetIssueEnumStaysAccessible() {
        assertEquals(EthernetIssue.NO_ROUTE, EthernetIssue.NO_ROUTE)
    }
}
