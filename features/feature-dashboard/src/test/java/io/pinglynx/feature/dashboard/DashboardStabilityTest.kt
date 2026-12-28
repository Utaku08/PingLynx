package io.pinglynx.feature.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardStabilityTest {

    @Test
    fun emptyInputsReturnWaitingState() {
        val result = DashboardStabilityCalculator.compute(
            pingSamplesMs = emptyList(),
            rssiSamplesDbm = emptyList()
        )
        assertEquals(0, result.scorePct)
        assertEquals("En attente", result.label)
        assertNull(result.avgRttMs)
        assertNull(result.jitterMs)
        assertNull(result.rssiStdDevDb)
        assertEquals(0f, result.lossPct, 0.001f)
    }

    @Test
    fun lowRttZeroLossFlatRssiScoresExcellent() {
        val result = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(4.0, 4.2, 4.1, 4.0, 4.3),
            rssiSamplesDbm = listOf(-52, -52, -53, -52, -52)
        )
        assertTrue("Expected >= 88, got ${result.scorePct}", result.scorePct >= 88)
        assertEquals("Excellent", result.label)
        assertEquals(0f, result.lossPct, 0.001f)
        assertNotNull(result.avgRttMs)
        assertNotNull(result.jitterMs)
        assertNotNull(result.rssiStdDevDb)
    }

    @Test
    fun packetLossAndInvalidSamplesPenalizeScore() {
        val result = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(5.0, null, Double.NaN, -1.0, 6.0),
            rssiSamplesDbm = listOf(-60, -61, -60)
        )
        assertEquals(60f, result.lossPct, 0.01f)
        assertEquals("Instable", result.label)
        assertTrue("Expected low score under 60% loss, got ${result.scorePct}", result.scorePct < 50)
    }

    @Test
    fun reportedLossFloorOverridesLowerSampleLoss() {
        val result = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(10.0, 10.0, 10.0),
            rssiSamplesDbm = listOf(-55, -55),
            reportedLossPct = 25f
        )
        assertEquals(25f, result.lossPct, 0.001f)
        assertTrue("Expected score penalized by reported loss", result.scorePct < 75)
    }

    @Test
    fun highJitterAndRssiVarianceLowerLabelToVariableOrInstable() {
        val result = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(12.0, 45.0, 8.0, 50.0, 10.0),
            rssiSamplesDbm = listOf(-45, -72, -48, -75, -50)
        )
        assertTrue("Expected jitter > 20ms", (result.jitterMs ?: 0.0) > 20.0)
        assertTrue("Expected stdDev > 10dB", (result.rssiStdDevDb ?: 0.0) > 10.0)
        assertTrue(result.label == "Variable" || result.label == "Instable")
        assertTrue(result.scorePct < 72)
    }

    @Test
    fun singleRssiSampleHasNullStdDevAndNoCrash() {
        val result = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(20.0),
            rssiSamplesDbm = listOf(-65)
        )
        assertNull(result.rssiStdDevDb)
        assertNull(result.jitterMs)
        assertEquals(20.0, result.avgRttMs ?: 0.0, 0.001)
    }

    @Test
    fun reportedLossIsClampedToValidRange() {
        val high = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(5.0),
            rssiSamplesDbm = listOf(-50),
            reportedLossPct = 150f
        )
        assertEquals(100f, high.lossPct, 0.001f)
        assertTrue(high.scorePct in 0..100)

        val low = DashboardStabilityCalculator.compute(
            pingSamplesMs = listOf(5.0),
            rssiSamplesDbm = listOf(-50),
            reportedLossPct = -20f
        )
        assertEquals(0f, low.lossPct, 0.001f)
    }
}
