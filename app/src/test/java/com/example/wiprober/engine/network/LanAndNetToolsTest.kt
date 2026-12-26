package com.example.wiprober.engine.network

import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanAndNetToolsTest {

    @Test
    fun parseCidrEnumeratesSlash24AndSlash28AndClampsLargeSubnets() {
        val s24 = LanDiscoveryParsers.parseCidr("192.168.10.5/24")
        assertEquals(254, s24.size)
        assertEquals("192.168.10.1", s24.first())
        assertEquals("192.168.10.254", s24.last())
        assertEquals("192.168.10.255", LanDiscoveryParsers.broadcastForCidr("192.168.10.5/24"))

        val s28 = LanDiscoveryParsers.parseCidr("10.0.0.17/28")
        assertEquals(14, s28.size)
        assertEquals("10.0.0.17", s28.first())
        assertEquals("10.0.0.30", s28.last())

        val s16Clamped = LanDiscoveryParsers.parseCidr("10.10.0.0/16", maxHosts = 500)
        assertEquals(500, s16Clamped.size)
        assertEquals("10.10.0.1", s16Clamped.first())

        assertTrue(LanDiscoveryParsers.parseCidr("not-a-cidr").isEmpty())
        assertTrue(LanDiscoveryParsers.parseCidr("192.168.1.0/32").isEmpty())
        assertTrue(LanDiscoveryParsers.parseCidr("192.168.1.0/8").isEmpty())
    }

    @Test
    fun parseUbntDiscoveryTlvFrameAndResolveOui() {
        val tlv = ByteArrayOutputStream()
        fun addTlv(type: Int, payload: ByteArray) {
            tlv.write(type)
            tlv.write((payload.size ushr 8) and 0xFF)
            tlv.write(payload.size and 0xFF)
            tlv.write(payload)
        }
        // 0x01: MAC (Ubiquiti OUI 24:5A:4C)
        addTlv(0x01, byteArrayOf(0x24, 0x5A, 0x4C, 0x11, 0x22, 0x33))
        // 0x02: MAC + IPv4
        addTlv(0x02, byteArrayOf(0x24, 0x5A, 0x4C, 0x11, 0x22, 0x33, 192.toByte(), 168.toByte(), 1, 50))
        // 0x03: Firmware, 0x0B: Hostname, 0x14: Full Model
        addTlv(0x03, "BZ.6.6.73".toByteArray(Charsets.UTF_8))
        addTlv(0x0B, "U6-Pro-Office".toByteArray(Charsets.UTF_8))
        addTlv(0x14, "U6-Pro".toByteArray(Charsets.UTF_8))

        val payload = tlv.toByteArray()
        val frame = ByteArrayOutputStream().apply {
            write(0x01)
            write(0x00)
            write((payload.size ushr 8) and 0xFF)
            write(payload.size and 0xFF)
            write(payload)
        }.toByteArray()

        val ouiRepo = OuiLookupRepository.fromLines(sequenceOf("245A4C\tUbiquiti Inc."))
        val parsed = LanDiscoveryParsers.parseUbntDiscoveryResponse(frame, frame.size, ouiRepo, resolveOui = true)
        assertNotNull(parsed)
        assertEquals("24:5A:4C:11:22:33", parsed?.mac)
        assertEquals("192.168.1.50", parsed?.ip)
        assertEquals("U6-Pro-Office", parsed?.hostname)
        assertEquals("U6-Pro", parsed?.model)
        assertEquals("BZ.6.6.73", parsed?.firmware)
        assertEquals("Ubiquiti Inc.", parsed?.vendor)

        assertNull(LanDiscoveryParsers.parseUbntDiscoveryResponse(byteArrayOf(0x02, 0x00, 0x00, 0x00), 4))
    }

    @Test
    fun parseNetBiosStatResponseAndSsdpHeaders() {
        val query = LanDiscoveryParsers.buildNetBiosStatQuery(0x4242)
        assertEquals(50, query.size)
        assertEquals(0x42.toByte(), query[0])
        assertEquals(0x42.toByte(), query[1])

        val ssdp = """
            HTTP/1.1 200 OK
            LOCATION: http://192.168.1.1:1900/desc.xml
            SERVER: Linux/5.4 UPnP/1.1 MiniUPnPd/2.2
            ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1
        """.trimIndent()
        val info = LanDiscoveryParsers.parseSsdpResponse(ssdp)
        assertNotNull(info)
        assertEquals("http://192.168.1.1:1900/desc.xml", info?.location)
        assertTrue(info?.server?.contains("MiniUPnPd") == true)
        assertNull(LanDiscoveryParsers.parseSsdpResponse("GARBAGE"))
    }

    @Test
    fun buildWolMagicPacketProduces102BytesAndValidatesMac() {
        val packet = NetToolsParsers.buildWolMagicPacket("aa-bb-cc-dd-ee-ff")
        assertNotNull(packet)
        assertEquals(102, packet!!.size)
        val expectedMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        for (i in 0 until 6) assertEquals(0xFF.toByte(), packet[i])
        for (rep in 0 until 16) {
            val slice = packet.copyOfRange(6 + rep * 6, 12 + rep * 6)
            assertArrayEquals(expectedMac, slice)
        }
        assertEquals("AA:BB:CC:DD:EE:FF", NetToolsParsers.normalizeMac("aabb.ccdd.eeff"))
        assertNull(NetToolsParsers.buildWolMagicPacket("invalid-mac"))
    }

    @Test
    fun netToolsHostValidationAndPingTracerouteParsers() {
        assertTrue(NetToolsParsers.isValidHost("192.168.1.1"))
        assertTrue(NetToolsParsers.isValidHost("router.local"))
        assertFalse(NetToolsParsers.isValidHost("-f 192.168.1.1"))
        assertFalse(NetToolsParsers.isValidHost("8.8.8.8; rm -rf /"))

        val stats = NetToolsParsers.computePingStats(listOf(10.0, 20.0, 30.0), sent = 4)
        assertEquals(4, stats.sent)
        assertEquals(3, stats.received)
        assertEquals(25.0, stats.lossPercent, 0.01)
        assertEquals(10.0, stats.minMs!!, 0.01)
        assertEquals(20.0, stats.avgMs!!, 0.01)
        assertEquals(30.0, stats.maxMs!!, 0.01)
        assertEquals(8.16, stats.mdevMs!!, 0.05)

        val (rtt, ttl) = NetToolsParsers.parsePingLine("64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.4 ms")
        assertEquals(12.4, rtt!!, 0.01)
        assertEquals(57, ttl)

        val hop = NetToolsParsers.parseTracerouteHop(1, "From 192.168.1.1 icmp_seq=1 Time to live exceeded", "8.8.8.8", 3.2)
        assertEquals("192.168.1.1", hop.ip)
        assertFalse(hop.reachedTarget)
        assertFalse(hop.timedOut)
    }

    @Test
    fun portScannerDetectsOpenLoopbackServerSocket(): Unit = runBlocking {
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val openPort = server.localPort
            val scanner = PortScannerEngine(FixedDispatcherProvider(Dispatchers.IO))
            val settings = MapperSettings(lanTimeoutMs = 500, lanConcurrency = 4, lanTcpPorts = listOf(openPort))
            val result = scanner.scanOnce(
                host = "127.0.0.1",
                settings = settings,
                includeCommonPorts = false,
                grabBanner = false
            )
            assertTrue(result.isComplete)
            assertNull(result.error)
            assertEquals(1, result.scannedCount)
            assertTrue(result.openPorts.any { it.port == openPort })
        }
    }
}
