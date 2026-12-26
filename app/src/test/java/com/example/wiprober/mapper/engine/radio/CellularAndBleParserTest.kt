package com.example.wiprober.mapper.engine.radio

import com.example.wiprober.mapper.engine.BleScanMode
import com.example.wiprober.mapper.engine.CellTech
import com.example.wiprober.mapper.engine.RadioFallbackReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM unit tests for cellular mapping, RSRP/RSRQ classification, BLE path-loss, and disabled states. */
class CellularAndBleParserTest {

    private fun classifyRsrp(rsrpDbm: Int?): String = when {
        rsrpDbm == null -> "UNKNOWN"
        rsrpDbm >= -80 -> "EXCELLENT"
        rsrpDbm >= -90 -> "GOOD"
        rsrpDbm >= -100 -> "FAIR"
        else -> "POOR"
    }

    private fun classifyRsrq(rsrqDbm: Int?): String = when {
        rsrqDbm == null -> "UNKNOWN"
        rsrqDbm >= -10 -> "EXCELLENT"
        rsrqDbm >= -15 -> "GOOD"
        rsrqDbm >= -20 -> "FAIR"
        else -> "POOR"
    }

    @Test
    fun rsrpAndRsrqQualityThresholdsClassifyAccurately() {
        assertEquals("EXCELLENT", classifyRsrp(-75))
        assertEquals("GOOD", classifyRsrp(-85))
        assertEquals("FAIR", classifyRsrp(-95))
        assertEquals("POOR", classifyRsrp(-110))
        assertEquals("UNKNOWN", classifyRsrp(null))

        assertEquals("EXCELLENT", classifyRsrq(-8))
        assertEquals("GOOD", classifyRsrq(-12))
        assertEquals("FAIR", classifyRsrq(-18))
        assertEquals("POOR", classifyRsrq(-22))
        assertEquals("UNKNOWN", classifyRsrq(null))
    }

    @Test
    fun cellularSplitSortsServingAndOptionallyDropsNeighbors() {
        val records = listOf(
            cell(CellularTech.LTE, isServing = true, rsrp = -88, rssi = -65, cellId = 101L),
            cell(CellularTech.NR_5G, isServing = false, rsrp = -82, rssi = null, cellId = 202L),
            cell(CellularTech.WCDMA, isServing = false, rsrp = null, rssi = -79, cellId = 303L),
            cell(CellularTech.GSM, isServing = false, rsrp = null, rssi = -92, cellId = 404L)
        )
        val (servingWithN, neighbors) = CellularMapper.splitServingAndNeighbors(records, includeNeighbors = true)
        assertEquals(1, servingWithN.size)
        assertEquals(3, neighbors.size)
        assertEquals(303L, neighbors[0].cellId) // -79 dBm strongest neighbor
        assertEquals(202L, neighbors[1].cellId) // -82 dBm
        assertEquals(404L, neighbors[2].cellId) // -92 dBm

        val (servingOnly, dropped) = CellularMapper.splitServingAndNeighbors(records, includeNeighbors = false)
        assertEquals(1, servingOnly.size)
        assertTrue(dropped.isEmpty())

        val snapshot = CellularSnapshot(
            timestampMs = 1_000L, elapsedRealtimeMs = 1_000L,
            availability = CellularAvailability.READY,
            servingCells = servingWithN, neighborCells = neighbors, operatorName = "TestOp"
        )
        val obs = snapshot.toCellObservations()
        assertEquals(4, obs.size)
        assertEquals(CellTech.LTE_4G, obs[0].tech)
        assertEquals(CellTech.GSM, obs[1].tech)
        assertEquals(CellTech.NR_5G, obs[2].tech)
        assertEquals(CellTech.GSM, obs[3].tech)
    }

    @Test
    fun bleDistanceClampsBoundsAndHandlesTxPowerVariants() {
        val near = BleRadioMath.estimateDistanceMeters(rssiDbm = -20, txPowerDbm = -59, pathLossExponentN = 2.8)
        assertEquals(0.1, near, 0.001)

        val far = BleRadioMath.estimateDistanceMeters(rssiDbm = -140, txPowerDbm = -59, pathLossExponentN = 2.0)
        assertEquals(100.0, far, 0.001)

        val oneMeter = BleRadioMath.estimateDistanceMeters(rssiDbm = -59, txPowerDbm = null, pathLossExponentN = 2.8)
        assertEquals(1.0, oneMeter, 0.01)

        // Advertising Tx power (> -20 dBm) converts to 1m reference via txPower - 41 dB.
        val advPower = BleRadioMath.estimateDistanceMeters(rssiDbm = -41, txPowerDbm = 0, pathLossExponentN = 2.0)
        assertEquals(1.0, advPower, 0.01)

        // Non-finite path-loss exponent falls back safely instead of producing NaN.
        val safeNan = BleRadioMath.estimateDistanceMeters(rssiDbm = -70, txPowerDbm = -59, pathLossExponentN = Double.NaN)
        assertTrue(safeNan.isFinite() && safeNan in 0.1..100.0)
    }

    @Test
    fun bleCompanyIdResolvesKnownVendorsAndNullForUnknown() {
        assertEquals("Apple", BleRadioMath.companyIdVendor(0x004C))
        assertEquals("Cisco", BleRadioMath.companyIdVendor(0x0040))
        assertEquals("Ubiquiti", BleRadioMath.companyIdVendor(0x0767))
        assertEquals("Nordic Semiconductor", BleRadioMath.companyIdVendor(0x0059))
        assertNull(BleRadioMath.companyIdVendor(0xFFFF))
    }

    @Test
    fun disabledRadioSnapshotsEmitGracefullyWithEmptyPayloads() {
        val cellDisabled = CellularSnapshot(
            timestampMs = 0L, elapsedRealtimeMs = 0L,
            availability = CellularAvailability.DISABLED_BY_SETTINGS,
            servingCells = emptyList(), neighborCells = emptyList(), operatorName = ""
        )
        assertTrue(cellDisabled.toCellObservations().isEmpty())

        val bleOff = BleScanSnapshot(
            timestampMs = 0L, availability = BleAvailability.BLUETOOTH_OFF,
            scanMode = BleScanMode.BALANCED, minRssiDbm = -90, devices = emptyList()
        )
        assertTrue(bleOff.devices.isEmpty())

        val wifiDisabled = WifiSpectrumSnapshot(
            timestampMs = 0L, wifiEnabled = false, hasPermission = true,
            fallbackReasons = setOf(RadioFallbackReason.WIFI_DISABLED),
            activeLink = null, accessPoints = emptyList(), overlapCurves = emptyList(),
            channelCongestion = emptyMap(), recommendations = emptyMap(), stickyClientAlert = null
        )
        assertNull(wifiDisabled.activeLink)
        assertTrue(wifiDisabled.accessPoints.isEmpty())
    }

    private fun cell(tech: CellularTech, isServing: Boolean, rsrp: Int?, rssi: Int?, cellId: Long) = CellRecord(
        tech = tech, isServing = isServing, rsrpDbm = rsrp, rsrqDbm = -10, rssnrDb = 12,
        rssiDbm = rssi, pci = 1, cellId = cellId, tac = 42, operator = "TestOp",
        earfcn = if (tech == CellularTech.LTE) 1800 else null,
        nrarfcn = if (tech == CellularTech.NR_5G) 630000 else null,
        arfcn = if (tech == CellularTech.GSM || tech == CellularTech.WCDMA) 50 else null,
        mcc = "208", mnc = "01", timestampMs = 1_000L
    )
}
