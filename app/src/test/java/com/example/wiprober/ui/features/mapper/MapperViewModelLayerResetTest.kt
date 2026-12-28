package com.example.wiprober.ui.features.mapper

import org.junit.Assert.assertEquals
import org.junit.Test

class MapperViewModelLayerResetTest {

    @Test
    fun closeComparisonAlwaysResetsToRssi() {
        assertEquals(MapperOverlayLayer.RSSI, MapperLayerResetPolicy.onCloseComparison())
    }

    @Test
    fun selectDiffWithoutComparisonStaysOnRssi() {
        assertEquals(
            MapperOverlayLayer.RSSI,
            MapperLayerResetPolicy.onSelectLayer(MapperOverlayLayer.DIFF_DB, hasComparison = false)
        )
        assertEquals(
            MapperOverlayLayer.DIFF_DB,
            MapperLayerResetPolicy.onSelectLayer(MapperOverlayLayer.DIFF_DB, hasComparison = true)
        )
    }

    @Test
    fun startSurveyFromDiffResetsToRssi() {
        assertEquals(
            MapperOverlayLayer.RSSI,
            MapperLayerResetPolicy.onStartSurvey(MapperOverlayLayer.DIFF_DB, hasComparison = true, fromIdle = true)
        )
        assertEquals(
            MapperOverlayLayer.RSSI,
            MapperLayerResetPolicy.onStartSurvey(MapperOverlayLayer.DIFF_DB, hasComparison = false, fromIdle = false)
        )
        assertEquals(
            MapperOverlayLayer.ROAM_DROPS,
            MapperLayerResetPolicy.onStartSurvey(MapperOverlayLayer.ROAM_DROPS, hasComparison = false, fromIdle = false)
        )
    }
}
