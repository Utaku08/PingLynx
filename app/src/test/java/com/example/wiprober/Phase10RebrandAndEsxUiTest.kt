package com.example.wiprober

import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.mapper.engine.DashboardMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.PreflightSnapshot
import com.example.wiprober.mapper.engine.QuickActionId
import com.example.wiprober.mapper.engine.SettingsJsonCodec
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import com.example.wiprober.ui.features.dashboard.RouterStabilityCalculator
import com.example.wiprober.ui.features.projects.EsxProjectCardModel
import com.example.wiprober.ui.features.projects.EsxProjectsUiState
import com.example.wiprober.ui.features.projects.PendingEsxExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 10 unit verification:
 * - PingLynx rebrand constants & dynamic ADB helper
 * - Dual Dashboard Simple/Pro & pinned quick actions persistence codec
 * - Router Stability % calculator math
 * - EsxProjectsViewModel state contract & FloorScalePolicy preflight
 * - Zero regression on Ekahau `.esx` metadata & binary track writer/reader
 */
class Phase10RebrandAndEsxUiTest {

    @Test
    fun pingLynxIdentityConstants_andStealthFlagAreConsistent() {
        assertEquals("io.pinglynx.app", PreflightSnapshot.DEFAULT_PACKAGE_NAME)
        assertEquals("pinglynx_{session}_{date}", MapperSettings.DEFAULT_FILENAME_TEMPLATE)
        assertEquals(
            "adb shell pm grant io.pinglynx.app.debug android.permission.WRITE_SECURE_SETTINGS",
            SystemPreflightEngine.adbGrantWriteSecureSettingsCommand("io.pinglynx.app.debug")
        )
        assertFalse(FeatureFlags.STEALTH_SCAN_ENABLED)
    }

    @Test
    fun mapperSettings_persistsDashboardModeAndQuickActionsWithSanitization() {
        val custom = MapperSettings(
            dashboardMode = DashboardMode.PRO,
            pinnedQuickActions = listOf(
                QuickActionId.SPEEDTEST,
                QuickActionId.ESX_PROJECTS,
                QuickActionId.SPEEDTEST
            )
        ).sanitized()
        assertEquals(DashboardMode.PRO, custom.dashboardMode)
        assertEquals(listOf(QuickActionId.SPEEDTEST, QuickActionId.ESX_PROJECTS), custom.pinnedQuickActions)

        val codec = SettingsJsonCodec()
        val decoded = codec.decode(codec.encodeBackup(custom, 1_700_000_000_000L))
        assertNotNull(decoded)
        assertEquals(DashboardMode.PRO, decoded!!.dashboardMode)
        assertEquals(listOf(QuickActionId.SPEEDTEST, QuickActionId.ESX_PROJECTS), decoded.pinnedQuickActions)

        val emptyActions = MapperSettings(pinnedQuickActions = emptyList()).sanitized()
        assertEquals(MapperSettings.DEFAULT_PINNED_QUICK_ACTIONS, emptyActions.pinnedQuickActions)

        val reset = custom.resetSection(SettingsSection.UI_LOGS)
        assertEquals(DashboardMode.SIMPLE, reset.dashboardMode)
        assertEquals(MapperSettings.DEFAULT_PINNED_QUICK_ACTIONS, reset.pinnedQuickActions)
    }

    @Test
    fun routerStabilityCalculator_scoresSolidVsUnstableLinks() {
        val empty = RouterStabilityCalculator.compute(emptyList(), emptyList())
        assertEquals(0, empty.scorePct)

        val solid = RouterStabilityCalculator.compute(
            pingSamplesMs = List(12) { 4.2 + (it % 2) * 0.3 },
            rssiSamplesDbm = List(12) { -54 - (it % 2) },
            reportedLossPct = 0f
        )
        assertTrue("Expected solid score >= 90, got ${solid.scorePct}", solid.scorePct >= 90)
        assertEquals("Excellent", solid.label)

        val unstable = RouterStabilityCalculator.compute(
            pingSamplesMs = listOf(12.0, null, 85.0, 14.0, null, 110.0, 9.0, 95.0),
            rssiSamplesDbm = listOf(-48, -72, -52, -78, -50, -76, -49, -74),
            reportedLossPct = 25f
        )
        assertTrue("Expected unstable score < 50, got ${unstable.scorePct}", unstable.scorePct < 50)
        assertEquals("Instable", unstable.label)
    }

    @Test
    fun esxProjectsUiState_andExportPreflightContract() {
        val card = EsxProjectCardModel(
            id = "proj-1",
            title = "Depot Nord",
            activeFloorName = "RDC",
            floorCount = 2,
            apCount = 14,
            measurementCount = 120,
            coveragePct = 86,
            sourceType = ProjectSourceType.IMPORTED_ESX,
            isCalibrated = false,
            lastOpenedAt = 1_700_000_000_000L
        )
        val state = EsxProjectsUiState(
            projects = listOf(card),
            isLoading = false,
            pendingExportPreflight = PendingEsxExport(card.id, card.title, listOf("RDC", "Etage 1"))
        )
        assertEquals(1, state.projects.size)
        assertEquals(86, state.projects.first().coveragePct)
        assertEquals(2, state.pendingExportPreflight?.uncalibratedFloorNames?.size)
        assertFalse(FloorScalePolicy.isConfirmed(null))
        assertTrue(FloorScalePolicy.isConfirmed(FloorScalePolicy.ASSUMED_METERS_PER_PIXEL))
    }

    @Test
    fun ekahauMetadataAndBinaryTrack_remainCompatibleAfterRebrand() {
        val history = EsxHistory()
        assertEquals("PingLynx", history.createdBy)
        assertEquals("PingLynx", history.modifiedBy)
        val surveyHistory = EsxSurveyHistory(createdAt = "2026-12-26T00:00:00Z")
        assertEquals("PingLynx", surveyHistory.createdBy)

        val net = WifiNetworkInfo(
            ssid = "PingLynx-Test",
            bssid = "aa:bb:cc:dd:ee:01",
            level = -58,
            frequency = 5180,
            security = "WPA3",
            technologies = listOf("11ax"),
            informationElements = ""
        )
        val raw = BinaryDataSerializer.serialize(
            listOf(
                BinaryDataSerializer.MeasurementEntry(
                    relTimestamp = 0,
                    apIndex = 0,
                    network = net
                )
            )
        )
        assertEquals(0x02.toByte(), raw[0])
        assertEquals(0x01.toByte(), raw[1])
        val parsed = BinaryTrackReader.readStrict(raw)
        assertEquals(1, parsed.size)
        assertEquals(0, parsed.first().apIndex)
        assertEquals(-58, parsed.first().level)
        assertEquals(5180, parsed.first().frequency)
    }
}
