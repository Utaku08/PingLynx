package com.example.wiprober.engine.network

import com.example.wiprober.data.db.DbCodecs
import com.example.wiprober.data.db.LanHostRecord
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.data.db.SurveyIndexRecord
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedtestAndDbTest {

    @Test
    fun pingJitterAndEndpointValidation() {
        val (avg, jitter) = SpeedtestParsers.computePingAndJitter(listOf(10.0, 14.0, 12.0, 16.0))
        assertEquals(13.0, avg, 0.01)
        assertEquals((4.0 + 2.0 + 4.0) / 3.0, jitter, 0.01)

        val (zeroAvg, zeroJit) = SpeedtestParsers.computePingAndJitter(emptyList())
        assertEquals(0.0, zeroAvg, 0.001)
        assertEquals(0.0, zeroJit, 0.001)

        assertTrue(SpeedtestParsers.isValidHttpUrl("https://speed.example.local"))
        assertTrue(SpeedtestParsers.isValidHttpUrl("http://192.168.1.5:8080/speed"))
        assertFalse(SpeedtestParsers.isValidHttpUrl("ftp://example.com"))
        assertFalse(SpeedtestParsers.isValidHttpUrl("not a url"))

        val (pUrl, dUrl, uUrl) = SpeedtestParsers.resolveEndpoints("https://speed.corp.local/")
        assertEquals("https://speed.corp.local/__down?bytes=0", pUrl)
        assertEquals("https://speed.corp.local/__down?bytes=10000000", dUrl)
        assertEquals("https://speed.corp.local/__up", uUrl)
    }

    @Test
    fun parseIperf3OutputAndFormatComparisonShareText() {
        val sample = """
            [  5]   0.00-1.00   sec  62.5 MBytes   524 Mbits/sec
            [  5]   1.00-2.00   sec  60.0 MBytes   503 Mbits/sec
            [  5]   0.00-2.00   sec   122 MBytes   514 Mbits/sec                  sender
            [  5]   0.00-2.00   sec   121 MBytes   509 Mbits/sec                  receiver
        """.trimIndent()
        assertEquals(509.0, SpeedtestParsers.parseIperfSummaryMbps(sample), 0.1)
        assertEquals(1_250.0, SpeedtestParsers.parseIperfMbps("1.25 Gbits/sec")!!, 0.1)
        assertEquals(0.5, SpeedtestParsers.parseIperfMbps("500 Kbits/sec")!!, 0.01)

        val prev = SpeedtestRecord(1, SpeedtestMode.WAN, 100.0, 40.0, 12.0, 2.0, "Office-5G", "AA:BB:CC:11:22:33", "speed.cf", 1_000L)
        val curr = SpeedtestRecord(2, SpeedtestMode.WAN, 145.5, 35.0, 10.5, 1.2, "Office-5G", "AA:BB:CC:11:22:33", "speed.cf", 2_000L)
        assertEquals("Δ Down +45.5 · Δ Up -5.0 Mbps", SpeedtestParsers.formatComparison(curr, prev))
        assertEquals("Premier test", SpeedtestParsers.formatComparison(curr, null))

        val share = SpeedtestParsers.formatShareText(curr)
        assertTrue(share.contains("WAN Speedtest"))
        assertTrue(share.contains("145.5 Mbps"))
        assertTrue(share.contains("Office-5G"))
    }

    @Test
    fun dbCodecsRoundTripAndSanitizeTagsAndPorts() {
        val rawTags = listOf("SSH", "HTTP|Alt", "SSH", "line\nbreak", "", "UBNT")
        val encodedTags = DbCodecs.encodeTags(rawTags)
        val decodedTags = DbCodecs.decodeTags(encodedTags)
        assertEquals(listOf("SSH", "HTTP Alt", "line break", "UBNT"), decodedTags)

        val rawPorts = listOf(443, 22, -5, 70000, 80, 22, 8443)
        val encodedPorts = DbCodecs.encodePorts(rawPorts)
        assertEquals("22,80,443,8443", encodedPorts)
        assertEquals(listOf(22, 80, 443, 8443), DbCodecs.decodePorts(encodedPorts))

        assertEquals(SpeedtestMode.IPERF3_LAN, DbCodecs.parseSpeedtestMode("IPERF3_LAN"))
        assertEquals(SpeedtestMode.WAN, DbCodecs.parseSpeedtestMode("UNKNOWN"))
        assertEquals(0.0, DbCodecs.finiteOrZero(Double.NaN), 0.0)
        assertEquals(0.0, DbCodecs.finiteOrZero(Double.POSITIVE_INFINITY), 0.0)
    }

    @Test
    fun entitiesAndLanInventoryExportSerializeCleanlyToCsvAndJson() {
        val host = LanHostRecord(
            ip = "192.168.1.20",
            mac = "24:5A:4C:11:22:33",
            hostname = "ap-lobby",
            vendor = "Ubiquiti",
            serviceTags = listOf("UBNT", "SSH", "HTTP"),
            openPorts = listOf(22, 80, 443),
            lastSeenMs = 1_700_000_000_000L
        )
        val survey = SurveyIndexRecord(
            id = 7L, siteName = "Warehouse A", startTs = 1_700_000_000_000L,
            distanceM = 142.5, apCount = 12, deadzoneCount = 2, exportDir = "exports/wh_a"
        )
        val gson = Gson()
        val hostJson = gson.toJson(listOf(host))
        assertTrue(hostJson.contains("ap-lobby"))
        assertTrue(hostJson.contains("24:5A:4C:11:22:33"))
        assertTrue(gson.toJson(survey).contains("Warehouse A"))

        val csvRow = listOf(
            host.ip, host.mac.orEmpty(), host.hostname, host.vendor,
            host.serviceTags.joinToString("|"), host.openPorts.sorted().joinToString("|")
        ).joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" }
        assertEquals("\"192.168.1.20\",\"24:5A:4C:11:22:33\",\"ap-lobby\",\"Ubiquiti\",\"UBNT|SSH|HTTP\",\"22|80|443\"", csvRow)
    }

    @Test
    fun portServiceCatalogBannerAndRangeSanitization() {
        val ports = PortServiceCatalog.buildPortList(listOf(8080, 99999), 20..23, includeCommon = true)
        assertTrue(20 in ports && 21 in ports && 22 in ports && 5201 in ports && 9100 in ports)
        assertFalse(99999 in ports)
        assertEquals("SSH (OpenSSH)", PortServiceCatalog.guessServiceFromBanner(22, "SSH-2.0-OpenSSH_9.6p1\r\n"))
        assertEquals("iperf3", PortServiceCatalog.serviceNameFor(5201))
        assertEquals("HTTP/1.1 200 OK", PortServiceCatalog.sanitizeBanner("HTTP/1.1\u0007  200 OK\r\n"))
    }
}
