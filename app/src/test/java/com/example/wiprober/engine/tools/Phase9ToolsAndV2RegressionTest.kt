package com.example.wiprober.engine.tools

import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.export.AuditPdfInput
import com.example.wiprober.engine.export.AuditPdfSummaryCalculator
import com.example.wiprober.engine.integrations.*
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.mapper.engine.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipFile
import kotlin.math.abs

/**
 * Phase 9 offline calculators, UniFi local client, PDF/ZIP export & v2.0 regression suite.
 */
class Phase9ToolsAndV2RegressionTest {

    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun vlsmIpv4_allocatesDescendingWithoutOverlapAndComputesFreeBlocks() {
        val reqs = listOf(
            Ipv4SubnetRequest("Small", 10),
            Ipv4SubnetRequest("Large", 100),
            Ipv4SubnetRequest("Medium", 40),
            Ipv4SubnetRequest("P2P", 2)
        )
        val res = VlsmCalculator.allocateIpv4("192.168.10.0/24", reqs, allowRfc3021P2p = true).getOrThrow()
        assertEquals(listOf("Large", "Medium", "Small", "P2P"), res.allocations.map { it.name })
        assertEquals(listOf(25, 26, 28, 31), res.allocations.map { it.prefix })
        assertEquals("192.168.10.0/25", res.allocations[0].cidr)
        assertEquals("192.168.10.128/26", res.allocations[1].cidr)
        assertEquals("192.168.10.192/28", res.allocations[2].cidr)
        assertEquals("192.168.10.208/31", res.allocations[3].cidr)
        assertTrue(res.freeBlocks.isNotEmpty())
        assertTrue(res.utilizationPct in 80.0..85.0)
    }

    @Test
    fun vlsmIpv4_rejectsOverflowRequests() {
        val reqs = listOf(Ipv4SubnetRequest("A", 120), Ipv4SubnetRequest("B", 120), Ipv4SubnetRequest("C", 1))
        assertTrue(VlsmCalculator.allocateIpv4("10.0.0.0/24", reqs).isFailure)
    }

    @Test
    fun vlsmIpv6_allocatesDescendingAndCompressesRfc5952() {
        val reqs = listOf(
            Ipv6SubnetRequest("IoT", 64),
            Ipv6SubnetRequest("Corp", 56),
            Ipv6SubnetRequest.forSubnetCount("Branch", 4)
        )
        val res = VlsmCalculator.allocateIpv6("2001:db8:abcd::/48", reqs).getOrThrow()
        assertEquals(listOf("Corp", "Branch", "IoT"), res.allocations.map { it.name })
        assertEquals("2001:db8:abcd::/56", res.allocations[0].cidr)
        assertEquals("2001:db8:abcd:100::/62", res.allocations[1].cidr)
        assertEquals("2001:db8:abcd:104::/64", res.allocations[2].cidr)
        assertTrue(res.freeBlocks.isNotEmpty())
    }

    @Test
    fun poeBudgetPlanner_wiresApCatalogAndPlacedApsWithHeadroom() {
        val catalog = ApCatalog()
        val placed = listOf(
            PlacedAp("ap1", ApCatalog.U7_PRO, 2f, 2f),
            PlacedAp("ap2", ApCatalog.U7_PRO, 8f, 2f),
            PlacedAp("ap3", ApCatalog.U7_LR, 5f, 8f, enabled = false),
            PlacedAp("ap4", ApCatalog.U7_OUTDOOR, 12f, 5f)
        )
        val plan = PoeBudgetPlanner.fromPlacedAps(placed, headroomPercent = 25f)
        assertEquals(3, plan.totalPorts)
        assertEquals(61.0f, plan.totalDrawWatts, 0.01f)
        assertEquals(15.25f, plan.headroomWatts, 0.01f)
        assertEquals(76.25f, plan.requiredBudgetWatts, 0.01f)
        assertNotNull(plan.recommendedSwitch)
        assertTrue(plan.recommendedSwitch!!.totalCapacityWatts >= plan.requiredBudgetWatts)

        val catPlan = PoeBudgetPlanner.fromCatalogQuantities(catalog, mapOf("u7-pro" to 4), headroomPercent = 20f)
        assertEquals(4, catPlan.totalPorts)
        assertEquals(84.0f, catPlan.totalDrawWatts, 0.01f)
    }

    @Test
    fun rfLinkBudget_validatesDbmMwFsplAndFresnel() {
        assertEquals(100.0, RfLinkBudgetCalculator.dbmToMw(20.0), 0.01)
        assertEquals(20.0, RfLinkBudgetCalculator.mwToDbm(100.0), 0.01)
        val fspl = RfLinkBudgetCalculator.fsplDb(100.0, 5180.0)
        assertTrue(fspl in 86.0..87.5)
        val f1 = RfLinkBudgetCalculator.fresnelZone1MidpointMeters(100.0, 5180.0)
        assertTrue(f1 in 1.15..1.25)

        val res = RfLinkBudgetCalculator.computeLinkBudget(
            RfLinkBudgetInput(txPowerDbm = 20.0, txAntennaGainDbi = 3.0, rxAntennaGainDbi = 3.0, distanceMeters = 50.0, frequencyMhz = 5180.0, rxSensitivityDbm = -75.0)
        )
        assertEquals(23.0, res.eirpDbm, 0.01)
        assertTrue(res.linkViable)
        assertEquals(res.fresnel1MidpointMeters * 0.6, res.fresnel60PctClearanceMeters, 0.0001)
    }

    @Test
    fun wifiQrCodec_roundTripsEscapedFieldsAndRedactsToString() {
        val cfg = WifiQrConfig("Corp;Wi:Fi\\Lab", WifiQrAuthType.SAE, "s3cr3t;key:1\"2", hidden = true)
        val encoded = WifiQrCodec.encode(cfg)
        assertTrue(encoded.startsWith("WIFI:T:SAE;"))
        assertFalse(cfg.toString().contains("s3cr3t"))
        assertEquals(cfg, WifiQrCodec.parse(encoded))

        val open = WifiQrConfig("GuestOpen", WifiQrAuthType.NOPASS)
        val openEnc = WifiQrCodec.encode(open)
        assertFalse(openEnc.contains("P:"))
        assertEquals(open, WifiQrCodec.parse(openEnc))
        assertNull(WifiQrCodec.parse("NOTWIFI:T:WPA;S:Foo;P:Bar;;"))
    }

    @Test
    fun unifiClient_parsesStatDeviceJsonRedactsSecretsAndGuardsSsrf() {
        val json = """
            { "data": [
              { "type": "usw", "mac": "aa:bb:cc:00:00:01", "name": "SW-Core",
                "port_table": [{ "port_idx": 5, "poe_power": 11.4 }] },
              { "type": "uap", "mac": "aa:bb:cc:11:22:33", "name": "AP-Entrepot-1", "model": "U7PRO", "ip": "192.168.1.20", "num_sta": 14,
                "uplink": { "uplink_mac": "aa:bb:cc:00:00:01", "uplink_remote_port": 5 },
                "vap_table": [{ "bssid": "aa:bb:cc:11:22:34", "essid": "PingLynx-Corp", "num_sta": 9 }] }
            ]}
        """.trimIndent()
        val parsed = UnifiPayloadParser.parseStatDeviceJson(json)
        val item = parsed["AA:BB:CC:11:22:34"]!!
        assertEquals("AP-Entrepot-1", item.apName)
        assertEquals("SW-Core", item.switchName)
        assertEquals(5, item.uplinkPort)
        assertEquals(11.4, item.poeWatts!!, 0.01)
        assertEquals(9, item.vapClientCount)

        val creds = UnifiCredentials(apiKey = "SUPER_SECRET_KEY", username = "admin", password = "pw")
        assertEquals("UnifiCredentials(redacted)", creds.toString())
        assertFalse(creds.toString().contains("SUPER_SECRET_KEY"))

        // SSRF guard: LAN RFC1918 allowed; loopback, metadata, public rejected
        assertNotNull(LanHostGuard.validateLanHost("192.168.1.1"))
        assertNotNull(LanHostGuard.validateLanHost("10.0.0.5"))
        assertNull(LanHostGuard.validateLanHost("127.0.0.1"))
        assertNull(LanHostGuard.validateLanHost("169.254.169.254"))
        assertNull(LanHostGuard.validateLanHost("8.8.8.8"))
        assertNull(LanHostGuard.validateLanHost("https://192.168.1.1"))

        val fp = UnifiTlsSupport.normalizeSha256("ab".repeat(32))
        assertNotNull(fp)
        assertTrue(fp!!.startsWith("AB:AB:"))
        assertNull(UnifiTlsSupport.normalizeSha256("not-a-fingerprint"))
    }

    @Test
    fun auditPdfSummaryAndMultiFloorZipExport_excludeCredentials() = runBlocking {
        val base = HeatmapGrid(2, 1, 1.0, 0.0, 0.0, floatArrayOf(-75f, -68f), floatArrayOf(0.2f, 0.4f), emptyList())
        val after = HeatmapGrid(2, 1, 1.0, 0.0, 0.0, floatArrayOf(-60f, -64f), floatArrayOf(0.7f, 0.6f), emptyList())
        val delta = IdwHeatmapEngine().computeDeltaGrid(base, after)
        val pdfInput = AuditPdfInput(projectName = "SiteA", sessionId = "s1", heatmapGrid = after, baselineGrid = base, deltaGrid = delta)
        val kpis = AuditPdfSummaryCalculator.compute(pdfInput, after, delta)
        assertEquals(100.0, kpis.coveragePctAtThreshold, 0.01)
        assertEquals(0.0, kpis.baselineCoveragePct!!, 0.01)
        assertTrue(abs(kpis.deltaMeanDb!! - 9.5) < 0.01)
        assertEquals(100.0, kpis.deltaImprovedPct!!, 0.01)

        val proj = SiteProject(id = 7L, client = "ACME", siteName = "HQ")
        val floor = FloorSurvey(id = 1L, projectId = 7L, floorName = "RDC", levelIndex = 0)
        val out = StorageExportManager().exportMultiFloorProjectZipToLocalDir(
            tmpDir.root,
            MultiFloorProjectZipInput(proj, listOf(FloorExportSlice(floor = floor)), generatedAtMs = 1_700_000_000_000L)
        )
        assertTrue(out.localFile!!.isFile)
        ZipFile(out.localFile!!).use { zf ->
            val manifest = zf.getInputStream(zf.getEntry("project-manifest.json")).bufferedReader().readText()
            assertTrue(manifest.contains("PingLynx"))
            assertFalse(manifest.contains("password"))
            assertFalse(manifest.contains("apiKey"))
        }
    }

    @Test
    fun settingsAndFeatureFlags_preserveV2Invariants() {
        assertFalse(FeatureFlags.STEALTH_SCAN_ENABLED)
        val raw = MapperSettings(unifiSiteName = "site/evil!", poeHeadroomPercent = 180f, pdfCompanyHeader = "  ACME  ")
        val clean = raw.sanitized()
        assertEquals("siteevil", clean.unifiSiteName)
        assertEquals(100.0f, clean.poeHeadroomPercent, 0.01f)
        assertEquals("ACME", clean.pdfCompanyHeader)
        assertEquals(20.0f, clean.resetSection(SettingsSection.STORAGE_EXPORT).poeHeadroomPercent, 0.01f)
        assertEquals("default", clean.resetSection(SettingsSection.LAN_SPEEDTEST).unifiSiteName)
        val fieldNames = MapperSettings::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(fieldNames.none { it.contains("password") || it.contains("apikey") || it.contains("secret") })
    }
}
