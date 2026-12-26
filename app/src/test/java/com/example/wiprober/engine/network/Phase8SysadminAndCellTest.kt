package com.example.wiprober.engine.network

import com.example.wiprober.engine.integrations.PcapCaptureConfig
import com.example.wiprober.engine.integrations.PcapDroidValidation
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.radio.CellularMapper
import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM unit tests for Phase 8: SNMP BER, DNS wire, 3-state port scan, banners, PCAPdroid, Cellular IDs & settings. */
class Phase8SysadminAndCellTest {

    @Test
    fun snmpV2cBerRequestAndResponseDecodeSysNameAndSysDescr() {
        val req = LanProtocolCodecs.buildSnmpV2cGetRequest("public", requestId = 42)
        assertTrue(req.size > 20)
        assertEquals(0x30.toByte(), req[0])

        val resp = buildSnmpV2cResponse(
            community = "public",
            requestId = 42,
            sysDescr = "Ubiquiti UniFi U7-LR 7.0.66",
            sysName = "ap-warehouse-01"
        )
        val parsed = LanProtocolCodecs.parseSnmpV2cGetResponse(resp, resp.size)
        assertNotNull(parsed)
        assertEquals("ap-warehouse-01", parsed?.sysName)
        assertEquals("Ubiquiti UniFi U7-LR 7.0.66", parsed?.sysDescr)

        // Truncated or malformed frames return null safely.
        assertNull(LanProtocolCodecs.parseSnmpV2cGetResponse(resp, 8))
        assertNull(LanProtocolCodecs.parseSnmpV2cGetResponse(byteArrayOf(0x00, 0x01, 0x02), 3))
    }

    @Test
    fun dnsWireCodecEncodesAndParsesA_AAAA_MX_TXT_SPF_AndSRV() {
        val qA = DnsWireCodec.buildQuery("example.com", DnsRecordType.A, 0x1234)
        assertEquals(0x12.toByte(), qA[0])
        assertEquals(0x34.toByte(), qA[1])

        assertEquals("1.1.168.192.in-addr.arpa", DnsWireCodec.toReverseArpa("192.168.1.1"))
        assertTrue(DnsWireCodec.toReverseArpa("fe80::1")!!.endsWith(".ip6.arpa"))

        // A record
        val respA = buildDnsResponse(0x1234, "example.com", 1, byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val parsedA = DnsWireCodec.parseResponse(respA, respA.size, 0x1234, DnsRecordType.A)
        assertEquals(1, parsedA?.answers?.size)
        assertEquals("93.184.216.34", parsedA?.answers?.first()?.value)

        // AAAA record
        val v6Bytes = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946").address
        val respAAAA = buildDnsResponse(0x1235, "example.com", 28, v6Bytes)
        val parsedAAAA = DnsWireCodec.parseResponse(respAAAA, respAAAA.size, 0x1235, DnsRecordType.AAAA)
        assertEquals("2606:2800:220:1:248:1893:25c8:1946", parsedAAAA?.answers?.first()?.value)

        // MX record (pref 10 + mail.example.com)
        val mxData = ByteArrayOutputStream().apply {
            write(0x00); write(0x0A)
            writeDnsName("mail.example.com")
        }.toByteArray()
        val respMX = buildDnsResponse(0x1236, "example.com", 15, mxData)
        val parsedMX = DnsWireCodec.parseResponse(respMX, respMX.size, 0x1236, DnsRecordType.MX)
        assertEquals("10 mail.example.com", parsedMX?.answers?.first()?.value)

        // TXT / SPF filter
        val txtBytes = "v=spf1 include:_spf.example.com ~all".toByteArray(StandardCharsets.US_ASCII)
        val txtData = byteArrayOf(txtBytes.size.toByte()) + txtBytes
        val respTxt = buildDnsResponse(0x1237, "example.com", 16, txtData)
        val parsedTxt = DnsWireCodec.parseResponse(respTxt, respTxt.size, 0x1237, DnsRecordType.TXT)
        assertEquals("v=spf1 include:_spf.example.com ~all", parsedTxt?.answers?.first()?.value)
        val parsedSpf = DnsWireCodec.parseResponse(respTxt, respTxt.size, 0x1237, DnsRecordType.SPF)
        assertEquals(DnsRecordType.SPF, parsedSpf?.answers?.first()?.type)

        // SRV record (prio 10, weight 20, port 5060, sip.example.com)
        val srvData = ByteArrayOutputStream().apply {
            write(0x00); write(10); write(0x00); write(20); write(0x13); write(0xC4)
            writeDnsName("sip.example.com")
        }.toByteArray()
        val respSrv = buildDnsResponse(0x1238, "_sip._tcp.example.com", 33, srvData)
        val parsedSrv = DnsWireCodec.parseResponse(respSrv, respSrv.size, 0x1238, DnsRecordType.SRV)
        assertEquals("10 20 5060 sip.example.com", parsedSrv?.answers?.first()?.value)

        // SSRF guard: reject private, loopback, CGNAT, link-local, ULA
        assertFalse(DnsWireCodec.isPublicRoutableAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(DnsWireCodec.isPublicRoutableAddress(InetAddress.getByName("10.0.0.1")))
        assertFalse(DnsWireCodec.isPublicRoutableAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(DnsWireCodec.isPublicRoutableAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(DnsWireCodec.isPublicRoutableAddress(InetAddress.getByName("fc00::1")))
        assertTrue(DnsWireCodec.isPublicRoutableAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test
    fun threeStatePortClassifierAndBannerParsersWorkDeterministically() {
        assertEquals(PortStatus.CLOSED, PortServiceCatalog.classifySocketException(ConnectException("Connection refused (ECONNREFUSED)")))
        assertEquals(PortStatus.FILTERED, PortServiceCatalog.classifySocketException(SocketTimeoutException("connect timed out")))
        assertEquals(PortStatus.FILTERED, PortServiceCatalog.classifySocketException(NoRouteToHostException("No route to host")))

        assertEquals("SSH-2.0-OpenSSH_9.6p1", LanProtocolCodecs.parseSshBanner("SSH-2.0-OpenSSH_9.6p1\r\n"))
        val http = "HTTP/1.1 200 OK\r\nServer: nginx/1.26\r\n\r\n<html><head><title>UniFi &amp; Admin</title></head></html>"
        val (srv, title) = LanProtocolCodecs.parseHttpHeadersAndTitle(http)
        assertEquals("nginx/1.26", srv)
        assertEquals("UniFi & Admin", title)
        assertEquals("ap.local.lan", LanProtocolCodecs.parseX500CommonName("CN=ap.local.lan,O=PingLynx,C=BE"))
        assertEquals("00:1A:2B:3C:4D:5E", LanProtocolCodecs.deriveMacFromEui64("fe80::21a:2bff:fe3c:4d5e%wlan0"))
        assertNull(LanProtocolCodecs.deriveMacFromEui64("fe80::1"))
    }

    @Test
    fun pcapDroidValidationMagicBytesAndApiKeyRedaction() {
        assertEquals("pinglynx_test.pcap", PcapDroidValidation.sanitizePcapFileName("pinglynx_test"))
        assertEquals("cap.pcapng", PcapDroidValidation.sanitizePcapFileName("cap.pcapng"))
        assertNull(PcapDroidValidation.sanitizePcapFileName("../evil.pcap"))
        assertNull(PcapDroidValidation.sanitizePcapFileName("dir/file.pcap"))

        assertTrue(PcapDroidValidation.isValidPackageFilter("io.pinglynx.app"))
        assertFalse(PcapDroidValidation.isValidPackageFilter("bad;cmd"))

        assertEquals("PCAP", PcapDroidValidation.detectPcapMagicFormat(byteArrayOf(0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte()), 4))
        assertEquals("PCAP-NS", PcapDroidValidation.detectPcapMagicFormat(byteArrayOf(0x4D, 0x3C, 0xB2.toByte(), 0xA1.toByte()), 4))
        assertEquals("PCAPNG", PcapDroidValidation.detectPcapMagicFormat(byteArrayOf(0x0A, 0x0D, 0x0D, 0x0A), 4))
        assertNull(PcapDroidValidation.detectPcapMagicFormat(byteArrayOf(0x00, 0x01, 0x02, 0x03), 4))

        val cfg = PcapCaptureConfig(pcapFileName = "a.pcap", apiKey = "super-secret-key-123")
        assertFalse(cfg.toString().contains("super-secret-key-123"))
        assertTrue(cfg.toString().contains("REDACTED"))
    }

    @Test
    fun cellularIdsAndPhase8SettingsSanitizeAndRoundTripJson() {
        // LTE ECI = (eNB << 8) | sector
        val eci = (123456 shl 8) or 12
        assertEquals(123456, CellularMapper.extractEnbId(eci))
        assertEquals(12, CellularMapper.extractLteSectorId(eci))

        // NR NCI = (gNB << 14) | sector (22-bit gNB default)
        val nci = (2048L shl 14) or 7L
        assertEquals(2048L, CellularMapper.extractGnbId(nci))
        assertEquals(7, CellularMapper.extractNrSectorId(nci))

        val defaults = MapperSettings()
        assertFalse(defaults.enableFloatingHud)
        assertFalse(defaults.enablePcapDroidBridge)
        assertTrue(defaults.snmpEnabled)
        assertEquals("public", defaults.snmpCommunity)

        val custom = defaults.copy(
            enableFloatingHud = true,
            floatingHudOpacity = 2.5f, // clamps to 1.0f
            snmpCommunity = "  private  ",
            enableIpv6Discovery = false,
            enableBannerGrab = false,
            customDnsServer = "1.1.1.1",
            enablePcapDroidBridge = true
        ).sanitized()
        assertEquals(1.0f, custom.floatingHudOpacity, 1e-4f)
        assertEquals("private", custom.snmpCommunity)

        val gson = Gson()
        val restored = gson.fromJson(gson.toJson(custom), MapperSettings::class.java).sanitized()
        assertEquals(custom.enableFloatingHud, restored.enableFloatingHud)
        assertEquals(custom.floatingHudOpacity, restored.floatingHudOpacity, 1e-4f)
        assertEquals(custom.snmpCommunity, restored.snmpCommunity)
        assertEquals(custom.customDnsServer, restored.customDnsServer)
        assertEquals(custom.enablePcapDroidBridge, restored.enablePcapDroidBridge)

        val resetLan = custom.resetSection(SettingsSection.LAN_SPEEDTEST)
        assertEquals("public", resetLan.snmpCommunity)
        assertTrue(resetLan.enableIpv6Discovery)
        assertTrue(resetLan.enableFloatingHud) // untouched section
    }

    private fun buildSnmpV2cResponse(community: String, requestId: Int, sysDescr: String, sysName: String): ByteArray {
        fun ByteArrayOutputStream.tlv(tag: Int, body: ByteArray) { write(tag); write(body.size); write(body) }
        val oidDescr = byteArrayOf(0x2B, 0x06, 0x01, 0x02, 0x01, 0x01, 0x01, 0x00)
        val oidName = byteArrayOf(0x2B, 0x06, 0x01, 0x02, 0x01, 0x01, 0x05, 0x00)
        val vbList = ByteArrayOutputStream().apply {
            tlv(0x30, ByteArrayOutputStream().apply { tlv(0x06, oidDescr); tlv(0x04, sysDescr.toByteArray()) }.toByteArray())
            tlv(0x30, ByteArrayOutputStream().apply { tlv(0x06, oidName); tlv(0x04, sysName.toByteArray()) }.toByteArray())
        }.toByteArray()
        val pdu = ByteArrayOutputStream().apply {
            tlv(0x02, byteArrayOf(requestId.toByte()))
            tlv(0x02, byteArrayOf(0x00))
            tlv(0x02, byteArrayOf(0x00))
            tlv(0x30, vbList)
        }.toByteArray()
        val msg = ByteArrayOutputStream().apply {
            tlv(0x02, byteArrayOf(0x01)) // v2c
            tlv(0x04, community.toByteArray())
            tlv(0xA2, pdu) // GetResponse-PDU
        }.toByteArray()
        return ByteArrayOutputStream().apply { tlv(0x30, msg) }.toByteArray()
    }

    private fun buildDnsResponse(txId: Int, name: String, rrType: Int, rdata: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write((txId ushr 8) and 0xFF); write(txId and 0xFF)
            write(byteArrayOf(0x81.toByte(), 0x80.toByte())) // QR=1, RD=1, RA=1, NOERROR
            write(byteArrayOf(0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00)) // QD=1, AN=1
            writeDnsName(name); write((rrType ushr 8) and 0xFF); write(rrType and 0xFF); write(byteArrayOf(0x00, 0x01))
            writeDnsName(name); write((rrType ushr 8) and 0xFF); write(rrType and 0xFF); write(byteArrayOf(0x00, 0x01))
            write(byteArrayOf(0x00, 0x00, 0x01, 0x2C)) // TTL 300s
            write((rdata.size ushr 8) and 0xFF); write(rdata.size and 0xFF)
            write(rdata)
        }.toByteArray()

    private fun ByteArrayOutputStream.writeDnsName(name: String) {
        name.trimEnd('.').split('.').forEach { lbl ->
            val b = lbl.toByteArray(StandardCharsets.US_ASCII)
            write(b.size); write(b)
        }
        write(0x00)
    }
}
