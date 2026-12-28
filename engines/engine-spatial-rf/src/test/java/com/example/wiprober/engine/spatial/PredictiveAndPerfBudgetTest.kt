package com.example.wiprober.engine.spatial

import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.EtsiBelgiumLimits
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PoeBomPlanner
import com.example.wiprober.engine.predictive.PredictiveConfig
import com.example.wiprober.engine.predictive.WallAttenuationEngine
import com.example.wiprober.engine.predictive.WallMaterial
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import com.example.wiprober.mapper.engine.IdwHeatmapEngine
import com.example.wiprober.mapper.engine.RfBand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for ETSI Belgium catalog, COST-231 multi-wall loss, PoE BOM, and perf budgets. */
class PredictiveAndPerfBudgetTest {

    @Test
    fun etsiBelgiumCatalogAndCustomProfileLimits() {
        val catalog = ApCatalog()
        assertEquals(5, catalog.profiles.value.size)
        assertEquals(23.0f, ApCatalog.U7_OUTDOOR.effectiveEirpDbm(RfBand.GHZ_5, true) ?: 0f, 1e-3f)
        assertEquals(20.0f, ApCatalog.U7_LR.effectiveEirpDbm(RfBand.GHZ_2_4, true) ?: 0f, 1e-3f)
        assertEquals(23.0f, ApCatalog.U7_PRO.effectiveEirpDbm(RfBand.GHZ_6, true) ?: 0f, 1e-3f)
        assertEquals(30.0f, EtsiBelgiumLimits.maxEirpDbm(RfBand.GHZ_5, channel = 100), 1e-3f)

        val custom = catalog.createCustom(id = "custom-wh", name = "Warehouse AP", maxPoeWatts = 24f)
        assertTrue(custom.isCustom)
        assertNotNull(catalog.findById("custom-wh"))
    }

    @Test
    fun u7OutdoorDirectionalBeamRollOffEnforces20dBRejection() = runBlocking {
        val wallEngine = WallAttenuationEngine(Dispatchers.Unconfined)
        val ap = PlacedAp("dir-1", ApCatalog.U7_OUTDOOR, x = 10f, y = 10f, heightM = 1.2f, azimuthDeg = 0f, band = RfBand.GHZ_5)
        val bounds = HeatmapBounds(4.0, 9.5, 16.0, 10.5)
        val cfg = PredictiveConfig(cellSizeM = 1.0, receiverHeightM = 1.2f, enforceEtsiBelgium = true)
        val res = wallEngine.solve(bounds, listOf(ap), emptyList(), cfg)
        val frontDbm = res.grid.rssiAt(11, 0)
        val backDbm = res.grid.rssiAt(0, 0)
        assertEquals(20.0, frontDbm - backDbm, 0.5)
    }

    @Test
    fun cost231AllWallMaterialsAndPoeBomKpi() = runBlocking {
        val wallEngine = WallAttenuationEngine(Dispatchers.Unconfined)
        val ap = PlacedAp("ap1", ApCatalog.U7_LR, x = 0.5f, y = 0.5f, heightM = 1.2f, band = RfBand.GHZ_5)
        val bounds = HeatmapBounds(0.0, 0.0, 10.0, 1.0)
        val cfg = PredictiveConfig(cellSizeM = 1.0, receiverHeightM = 1.2f, coverageThresholdDbm = -65f)

        val free = wallEngine.solve(bounds, listOf(ap), emptyList(), cfg)
        val losses = WallMaterial.entries.map { mat ->
            val res = wallEngine.solve(bounds, listOf(ap), listOf(WallSegment(5.0f, -2.0f, 5.0f, 3.0f, mat)), cfg)
            free.grid.rssiAt(8, 0) - res.grid.rssiAt(8, 0)
        }
        // Losses must increase monotonically with material preset (3 -> 8 -> 12 -> 15 -> 20 dB).
        for (i in 0 until losses.size - 1) {
            assertTrue("Expected monotonic attenuation at index $i: $losses", losses[i] < losses[i + 1])
        }
        assertEquals(12.0, losses[WallMaterial.BETON.ordinal], 0.5)
        assertEquals(20.0, losses[WallMaterial.BAC_ACIER.ordinal], 0.5)

        val bom = PoeBomPlanner.compute(
            listOf(
                PlacedAp("a", ApCatalog.U7_PRO, 1f, 1f),
                PlacedAp("b", ApCatalog.U7_PRO, 5f, 1f),
                PlacedAp("c", ApCatalog.U7_LR, 9f, 1f, enabled = false),
                PlacedAp("d", ApCatalog.U7_OUTDOOR, 12f, 5f)
            ),
            headroomPercent = 20f
        )
        assertEquals(3, bom.totalActiveAps)
        assertEquals(61.0f, bom.totalPoeWatts, 1e-3f)
        assertEquals(73.2f, bom.recommendedSwitchBudgetWatts, 1e-3f)
    }

    @Test
    fun twelveApCost231AndLiveIdwStayWithinTargetBudgets() = runBlocking {
        val wallEngine = WallAttenuationEngine(Dispatchers.Unconfined)
        val aps = List(12) { i ->
            PlacedAp("ap-$i", ApCatalog.U7_PRO, x = (i % 4) * 10f + 5f, y = (i / 4) * 10f + 5f)
        }
        val walls = listOf(
            WallSegment(0f, 15f, 40f, 15f, WallMaterial.BETON),
            WallSegment(20f, 0f, 20f, 30f, WallMaterial.METAL_RACK)
        )
        val bounds = HeatmapBounds(0.0, 0.0, 40.0, 30.0)
        val cfg = PredictiveConfig(cellSizeM = 1.0, maxGridCells = 2_048)

        // Warm JIT & flat buffers.
        wallEngine.solve(bounds, aps, walls, cfg)
        val result = wallEngine.solve(bounds, aps, walls, cfg)
        assertTrue(result.totalValidCells > 0)
        assertTrue("12-AP COST-231 computeTimeMs=${result.computeTimeMs}ms", result.computeTimeMs <= 120f)

        val idw = IdwHeatmapEngine(Dispatchers.Unconfined)
        val idwCfg = IdwConfig(cellSize = 1.0, minEmitIntervalMs = 0L, maxInterpolationRadiusM = 10.0)
        idw.pushLiveSample(HeatmapSample(10.0, 10.0, -60.0), idwCfg, 100L)
        val live = idw.pushLiveSample(HeatmapSample(12.0, 10.0, -64.0), idwCfg, 200L)
        assertNotNull(live)
        assertTrue("Live IDW computeTimeMs=${live?.computeTimeMs}ms", (live?.computeTimeMs ?: 0f) <= 50f)
    }
}
