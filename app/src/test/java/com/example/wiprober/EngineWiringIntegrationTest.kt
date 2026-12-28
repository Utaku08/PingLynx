package com.example.wiprober

import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.data.db.LanHostRecord
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.data.db.SurveyIndexRecord
import com.example.wiprober.engine.ai.AiDegradedInfo
import com.example.wiprober.engine.ai.AiDnsMetrics
import com.example.wiprober.engine.ai.AiLiveProbes
import com.example.wiprober.engine.ai.AiOrchestratorEvent
import com.example.wiprober.engine.ai.AiPingMetrics
import com.example.wiprober.engine.ai.AiTelemetryDataSource
import com.example.wiprober.engine.ai.AnonymizationMode
import com.example.wiprober.engine.ai.DefaultAiEngine
import com.example.wiprober.engine.ai.EngineBusAiTelemetryDataSource
import com.example.wiprober.engine.ai.InMemoryAiApiKeyStore
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.engine.ai.LlmProviderConfig
import com.example.wiprober.engine.ai.toBusWifiSnapshot
import com.example.wiprober.engine.bus.BusGpsAnchor
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.BusPose2D
import com.example.wiprober.engine.bus.BusTrackingSource
import com.example.wiprober.engine.bus.BusTrackingStatus
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.mapper.ApOnStickMerger
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.DefaultSecurityEngine
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.security.fromBusWifiSnapshot
import com.example.wiprober.engine.spatial.DefaultSpatialRfEngine
import com.example.wiprober.mapper.engine.ApLocatorEngine
import com.example.wiprober.mapper.engine.CellObservation
import com.example.wiprober.mapper.engine.CellTech
import com.example.wiprober.mapper.engine.IdwHeatmapEngine
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.SessionSampleRecord
import com.example.wiprober.mapper.engine.StructuredReportExporter
import com.example.wiprober.mapper.engine.StructuredReportInput
import com.example.wiprober.mapper.engine.radio.ActiveWifiLink
import com.example.wiprober.mapper.engine.radio.GatewayProbeStats
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.WifiGeneration
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM end-to-end integration test verifying live `EngineBus` (`M0`) propagation across
 * `M1 (Radio) + M2 (Network) + M3 (Tracking) -> M4 (Spatial RF) -> M5 (Security) -> M6 (Export) -> M7 (AI)`
 * with zero Mockito, zero Robolectric, and zero uncaught exceptions.
 */
class EngineWiringIntegrationTest {

    private val testDispatchers = FixedDispatcherProvider(Dispatchers.Unconfined)

    @Test
    fun fullPipeline_m1AndM3_to_m4_m5_m6_m7_propagatesCleanlyWithoutExceptions() = runBlocking {
        val bus = DefaultEngineBus(
            initialSettings = MapperSettings(
                authorizedSsidsAndOuis = "HQ-Corp=AA:BB:CC",
                deadzoneThresholdDbm = -75,
                leakageThresholdDbm = -72
            )
        )
        bus.start()
        assertEquals(EngineState.Running, bus.state.value)

        // M4 Spatial RF (pure JVM)
        val idw = IdwHeatmapEngine(Dispatchers.Unconfined)
        val locator = ApLocatorEngine(Dispatchers.Unconfined)
        val merger = ApOnStickMerger(idw, Dispatchers.Unconfined)
        val m4 = DefaultSpatialRfEngine(
            engineBus = bus,
            idwEngine = idw,
            apLocator = locator,
            apOnStickMerger = merger,
            computeDispatcher = Dispatchers.Unconfined
        )

        // M5 Security (pure JVM auditor + EngineBus subscriber)
        val m5 = DefaultSecurityEngine(
            engineBus = bus,
            dispatchers = testDispatchers,
            clockMs = { 100_000L }
        )

        // M7 AI grounded directly on EngineBus + fake M2/M5 live probes
        val fakeProbes = object : AiLiveProbes {
            override suspend fun refreshWifi(): BusWifiSnapshot? = bus.wifiSnapshot.value
            override suspend fun pingHost(host: String, count: Int): AiPingMetrics =
                if (host == "192.168.50.1") AiPingMetrics(4, 4, 0.0, 1.5, 2.6, 3.8, 0.6)
                else AiPingMetrics(4, 4, 0.0, 12.0, 16.4, 21.0, 1.8)
            override suspend fun measureDns(domain: String): AiDnsMetrics =
                AiDnsMetrics(domain, listOf("1.1.1.1"), emptyList(), 18L, null)
            override suspend fun refreshSecurityAudit(wifi: BusWifiSnapshot?): SecurityAuditReport? =
                wifi?.let { m5.auditWifi(AuditApObservation.fromBusWifiSnapshot(it), bus.activeSettings.value) }
        }
        val m7DataSource = EngineBusAiTelemetryDataSource(
            engineBus = bus,
            probes = fakeProbes,
            dispatchers = testDispatchers
        )
        val m7 = DefaultAiEngine(
            engineBus = bus,
            dataSource = m7DataSource,
            apiKeyStore = InMemoryAiApiKeyStore(),
            dispatchers = testDispatchers,
            clockMs = { 100_500L }
        )

        val securityAlertDeferred = async {
            bus.events.first { it is EngineEvent.SecurityAlertRaised } as EngineEvent.SecurityAlertRaised
        }

        m4.start()
        m5.start()
        m7.start()
        yield()

        // Step 1: Simulate M2 network summary + M3 GPS anchors & pose updates
        bus.publishNetwork(
            BusNetworkSummary(
                activeIp = "192.168.50.42",
                gatewayIp = "192.168.50.1",
                lanHostCount = 9,
                lastDownloadMbps = 310.0,
                lastUploadMbps = 140.0,
                lastPingMs = 2.6,
                timestampMs = 99_000L
            )
        )
        bus.publishGpsAnchor(BusGpsAnchor(50.8500, 4.3500, 3.0f, 0.0, 0.0, 1L))
        bus.publishGpsAnchor(BusGpsAnchor(50.8500, 4.3502, 3.0f, 14.0, 0.0, 2L))
        bus.publishGpsAnchor(BusGpsAnchor(50.8502, 4.3500, 3.0f, 0.0, 22.0, 3L))
        bus.publishPose(
            BusPose2D(xMeters = 3.0, yMeters = 4.0, yawRad = 0.0, stepCount = 5, totalDistanceMeters = 4.2, source = BusTrackingSource.NATIVE_VIO, timestampMs = 100_000L),
            BusTrackingStatus(BusTrackingSource.NATIVE_VIO, isTracking = true, degradedReason = null, timestampMs = 100_000L)
        )

        // Step 2: Simulate M1 Wi-Fi spectrum snapshot with weak RSSI + rogue/WEP AP to trigger M4 deadzone & M5 alert
        val m1Snap = WifiSpectrumSnapshot(
            timestampMs = 100_001L,
            wifiEnabled = true,
            hasPermission = true,
            fallbackReasons = emptySet(),
            activeLink = ActiveWifiLink(
                ssid = "HQ-Corp",
                bssid = "AA:BB:CC:11:22:33",
                vendor = "Ubiquiti",
                rssiDbm = -79,
                frequencyMhz = 2422,
                band = RfBand.GHZ_2_4,
                channel = 3,
                channelWidthMhz = 20,
                generation = WifiGeneration.WIFI_6,
                linkSpeedMbps = 72,
                txLinkSpeedMbps = 72,
                rxLinkSpeedMbps = 65,
                localIp = "192.168.50.42",
                subnetMask = "255.255.255.0",
                prefixLength = 24,
                gatewayIp = "192.168.50.1",
                dnsServers = listOf("1.1.1.1"),
                gatewayProbe = GatewayProbeStats(rttMs = 2.6, jitterMs = 0.6, packetLossPct = 0f, sampleCount = 4, reachable = true)
            ),
            accessPoints = listOf(
                ScannedAp("AA:BB:CC:11:22:33", "HQ-Corp", "Ubiquiti", -79, 2422, RfBand.GHZ_2_4, 3, 20, 2422, WifiGeneration.WIFI_6, "[WPA2-PSK-CCMP][ESS]", true, 1_000L),
                ScannedAp("DE:AD:BE:00:00:99", "HQ-Corp", "Unknown", -52, 2422, RfBand.GHZ_2_4, 3, 20, 2422, WifiGeneration.WIFI_4, "[WEP][WPS][ESS]", false, 1_000L)
            ),
            overlapCurves = emptyList(),
            channelCongestion = emptyMap(),
            recommendations = emptyMap(),
            stickyClientAlert = null
        )
        val busWifi = m1Snap.toBusWifiSnapshot()
        bus.publishWifi(busWifi)
        yield()

        // Verify M4 Spatial RF consumed M1+M3 and published BusSpatialSummary
        assertNotNull("M4 liveGrid must be computed", m4.liveGrid.value)
        assertNotNull("M4 geoTransform must be fitted", m4.geoTransform.value)
        assertTrue("M4 must estimate AP positions", m4.estimatedAps.value.isNotEmpty())
        val spatialSummary = bus.spatialSummary.value
        assertNotNull("M4 must publish BusSpatialSummary", spatialSummary)
        assertTrue((spatialSummary?.estimatedApCount ?: 0) >= 1)

        // Verify M5 Security consumed M1, raised critical alert, and published BusSecuritySummary
        val securityAlert = securityAlertDeferred.await()
        assertEquals("CRITICAL", securityAlert.severity)
        val securitySummary = bus.securitySummary.value
        assertNotNull("M5 must publish BusSecuritySummary", securitySummary)
        assertTrue((securitySummary?.riskScore ?: 0) >= 50)
        assertTrue((securitySummary?.criticalOrHighCount ?: 0) >= 1)

        // Step 3: Verify M6 Export codecs & structured report consume the same RF/pose observations
        val scanNet = WifiNetworkInfo("HQ-Corp", "AA:BB:CC:11:22:33", -79, 2422, "[WPA2-PSK-CCMP][ESS]", listOf("802.11ax"), "")
        val bin = BinaryDataSerializer.serialize(listOf(BinaryDataSerializer.MeasurementEntry(0, 0, scanNet)))
        assertEquals(0x02.toByte(), bin[0])
        assertEquals(0x01.toByte(), bin[1])
        assertEquals(1, BinaryTrackReader.readStrict(bin).size)
        assertFalse(FloorScalePolicy.isConfirmed(null))
        assertTrue(FloorScalePolicy.isConfirmed(0.025))

        val ekahauReport = EkahauReportBuilder().build(
            projectName = "IntegrationSite",
            floors = listOf(
                EkahauFloorInput(
                    name = "RDC",
                    mapInfo = MapInfo("floor.png", 1000, 800),
                    metersPerUnit = 0.025,
                    scanPoints = listOf(ScanPoint(timestamp = 100_001L, x = 120f, y = 160f, wifiNetworks = listOf(scanNet))),
                    continuousSessions = emptyList(),
                    notes = emptyList()
                )
            )
        )
        EsxReportValidator.validate(ekahauReport, EsxWifiAdapterInformation(name = "PingLynx Integration"))
        val structured = StructuredReportExporter().export(
            StructuredReportInput(
                sessionId = "int-sess-1",
                samples = listOf(
                    SessionSampleRecord(
                        seq = 1L,
                        localX = 3.0,
                        localY = 4.0,
                        headingRad = 0.0,
                        sample = RfSample(
                            timestampMs = 100_001L,
                            elapsedRealtimeMs = 100_001L,
                            wifi = busWifi.observations,
                            cells = listOf(CellObservation(CellTech.LTE_4G, -92, -10, 7, -86, 101L, 12, "Proximus", true, 100_001L)),
                            permissionStatus = RadioPermissionStatus(true, true, true, emptySet())
                        )
                    )
                )
            )
        )
        assertTrue(structured.json.contains("HQ-Corp"))
        assertTrue(structured.markdown.contains("# PingLynx RF Audit Report"))

        // Step 4: Verify M7 AI consumed M1+M2+M4+M5 snapshots via EngineBus and synthesized offline French diagnosis
        val diagRes = m7.runSmartDiagnose()
        assertTrue("M7 SmartDiagnose must succeed", diagRes is AppResult.Success)
        val diag = (diagRes as AppResult.Success).value
        assertTrue(diag.rootCauses.any { it.id == "wifi_rssi_crit" })
        assertTrue(diag.rootCauses.any { it.id == "wifi_non_ortho_24" })
        assertTrue(diag.rootCauses.any { it.id == "sec_risk" })
        assertTrue(diag.story.narrative.contains("-79 dBm"))

        val aiEvents = m7.ask(
            query = "Diagnostic complet du site et sécurité RF",
            config = LlmProviderConfig(backend = LlmBackend.LOCAL_EXPERT_ONLY),
            anonymize = AnonymizationMode.NONE
        ).toList()
        val finalAi = aiEvents.filterIsInstance<AiOrchestratorEvent.FinalAnswer>().single().response
        assertEquals(LlmBackend.LOCAL_EXPERT_ONLY, finalAi.backendUsed)
        assertTrue(finalAi.text.contains("Notes d'usage"))
        assertTrue(finalAi.text.contains("Actions recommandées"))

        // Clean shutdown across all engines
        m7.stop()
        m5.stop()
        m4.stop()
        bus.stop()
        assertEquals(EngineState.Stopped, m7.state.value)
        assertEquals(EngineState.Stopped, m5.state.value)
        assertEquals(EngineState.Stopped, m4.state.value)
        assertEquals(EngineState.Stopped, bus.state.value)
        assertEquals(EngineId.M7_AI.key, m7.id)
    }
}
