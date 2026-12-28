package com.example.wiprober.mapper.engine

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredReportRoamingAndGsmTest {

    @Test
    fun exporterRecordsRoamingExcludesUnregisteredWeakGsmAndResolvesOuiVendor() {
        val perms = RadioPermissionStatus(wifiGranted = true, cellularGranted = true, wifiEnabled = true, fallbackReasons = emptySet())
        val s1 = SessionSampleRecord(
            seq = 1L, localX = 0.0, localY = 0.0, headingRad = 0.0,
            sample = RfSample(
                timestampMs = 1_000L, elapsedRealtimeMs = 1_000L,
                wifi = listOf(WifiObservation("00:15:6D:11:22:33", "Corp", -55, 5180, RfBand.GHZ_5, 80, 400, isConnected = true, seenAtMicros = 100L)),
                cells = listOf(
                    CellObservation(CellTech.LTE_4G, rsrpDbm = -92, rsrqDbm = -10, rssnrDb = 12, rssiDbm = null, cellId = 101L, pci = 1, operator = "Digi BE", isRegistered = true),
                    CellObservation(CellTech.LTE_4G, rsrpDbm = -139, rsrqDbm = null, rssnrDb = null, rssiDbm = null, cellId = 102L, pci = 2, operator = "Digi BE", isRegistered = false)
                ),
                permissionStatus = perms
            )
        )
        val s2 = SessionSampleRecord(
            seq = 2L, localX = 5.0, localY = 2.0, headingRad = 0.0,
            sample = RfSample(
                timestampMs = 3_000L, elapsedRealtimeMs = 3_000L,
                wifi = listOf(WifiObservation("04:18:D6:44:55:66", "Corp", -48, 5580, RfBand.GHZ_5, 80, 866, isConnected = true, seenAtMicros = 200L)),
                cells = listOf(
                    CellObservation(CellTech.LTE_4G, rsrpDbm = -96, rsrqDbm = -11, rssnrDb = 10, rssiDbm = null, cellId = 101L, pci = 1, operator = "Digi BE", isRegistered = true)
                ),
                permissionStatus = perms
            )
        )

        val out = StructuredReportExporter().export(
            StructuredReportInput(
                sessionId = "test_lot_b",
                samples = listOf(s1, s2),
                vendorLookup = { mac -> if (mac.startsWith("00:15:6D") || mac.startsWith("04:18:D6")) "Ubiquiti" else null }
            )
        )

        val root = JsonParser.parseString(out.json).asJsonObject
        val roaming = root.getAsJsonArray("roamingEvents")
        assertEquals(1, roaming.size())
        val ev = roaming[0].asJsonObject
        assertEquals("00:15:6D:11:22:33", ev["fromBssid"].asString)
        assertEquals("04:18:D6:44:55:66", ev["toBssid"].asString)
        assertEquals(36, ev["fromCh"].asInt)
        assertEquals(116, ev["toCh"].asInt)
        assertEquals(7, ev["rssiDelta"].asInt)
        assertEquals(5.0, ev.getAsJsonObject("localXY")["x"].asDouble, 0.01)

        val gsm = root.getAsJsonArray("gsmSummary")
        assertEquals(1, gsm.size())
        val g = gsm[0].asJsonObject
        assertEquals(-94.0, g["avgRsrp"].asDouble, 0.01)
        assertEquals(-96, g["minRsrp"].asInt)
        assertEquals(2, g["sampleCount"].asInt)

        assertTrue(out.markdown.contains("Ubiquiti"))
        assertFalse(out.markdown.contains("| `00:15:6D:11:22:33` | Corp | -- |"))
    }
}
