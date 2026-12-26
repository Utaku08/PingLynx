package com.example.wiprober

import com.example.wiprober.engine.tools.*
import com.example.wiprober.mapper.engine.AppLanguage
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.SettingsSection
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 13 JVM unit test suite covering SNMP, Vault, File Transfer, Router Guide, Sites, Automation & v3 Settings. */
class Phase13ToolsAndV3SuiteTest {

    @Test
    fun snmp_oidValidationDictionaryAndV1V2cV3Packets() {
        assertTrue(SnmpMibDictionary.isValidOid("1.3.6.1.2.1.1.1.0"))
        assertTrue(SnmpMibDictionary.isValidOid("1.2.840.10036.4.5.1.1"))
        assertFalse(SnmpMibDictionary.isValidOid("9.9.9"))
        assertFalse(SnmpMibDictionary.isValidOid("1.3.6..1"))
        assertFalse(SnmpMibDictionary.isValidOid("1"))

        assertEquals("sysDescr.0", SnmpMibDictionary.resolveName("1.3.6.1.2.1.1.1.0"))
        assertEquals("dot11CurrentChannel", SnmpMibDictionary.resolveName("1.2.840.10036.4.5.1.1"))
        assertTrue(SnmpMibDictionary.compareOid("1.3.6.1.2.1.1.1", "1.3.6.1.2.1.1.2") < 0)
        assertTrue(SnmpMibDictionary.search("ssid", MibCategory.DOT11).isNotEmpty())

        val v1Pkt = SnmpBerCodec.buildV1V2cPacket(SnmpVersion.V1, "public", SnmpBerCodec.PDU_GET, 42, listOf("1.3.6.1.2.1.1.5.0"))
        val v2Pkt = SnmpBerCodec.buildV1V2cPacket(SnmpVersion.V2C, "public", SnmpBerCodec.PDU_GET_NEXT, 43, listOf("1.3.6.1.2.1.1"))
        val discPkt = SnmpBerCodec.buildV3DiscoveryPacket(1, 2)
        assertTrue(v1Pkt.isNotEmpty() && v1Pkt[0] == 0x30.toByte())
        assertTrue(v2Pkt.isNotEmpty() && v2Pkt[0] == 0x30.toByte())
        assertTrue(discPkt.isNotEmpty() && discPkt[0] == 0x30.toByte())

        val target = SnmpTarget(
            host = "192.168.1.1",
            version = SnmpVersion.V3,
            v3Username = "netops",
            v3SecurityLevel = SnmpSecurityLevel.AUTH_PRIV,
            v3AuthPassword = "SuperSecretAuthPassword!",
            v3PrivProtocol = SnmpPrivProtocol.AES128,
            v3PrivPassword = "SuperSecretPrivPassword!"
        )
        val redacted = target.toString()
        assertFalse(redacted.contains("SuperSecretAuthPassword"))
        assertFalse(redacted.contains("SuperSecretPrivPassword"))
    }

    @Test
    fun vault_pinLockBruteForceRedactionAndPasswordGenerator() {
        var nowMs = 1_000L
        val backend = InMemoryVaultBackend()
        val vault = WifiPasswordVault(backend = backend, autoLockMs = 60_000L, clockMs = { nowMs })

        assertFalse(vault.isPinConfigured())
        assertFalse(vault.configurePin("12"))
        assertTrue(vault.configurePin("246810"))
        assertTrue(vault.isPinConfigured())
        assertFalse(vault.isUnlocked())

        // Wrong PINs trigger lockout after 5 failures
        repeat(5) { assertFalse(vault.unlock("000000")) }
        assertTrue(vault.remainingLockoutMs() > 0L)
        assertFalse(vault.unlock("246810")) // locked out even with right PIN

        // Advance past 60s lockout
        nowMs += 61_000L
        assertTrue(vault.unlock("246810"))
        assertTrue(vault.upsertEntry(VaultWifiEntry(ssid = "CorpWiFi", password = "UltraSecretPass#99", locationNote = "HQ")))
        assertEquals(1, vault.listEntries()?.size)

        val summary = vault.exportRedactedSummaries()
        assertEquals(1, summary.size)
        assertFalse(summary.toString().contains("UltraSecretPass"))

        // Auto-lock after inactivity
        nowMs += 65_000L
        assertFalse(vault.isUnlocked())
        assertNull(vault.listEntries())

        val gen = WifiPasswordGenerator.generatePassword(length = 24, includeSymbols = true)
        assertEquals(24, gen.length)
        assertTrue(WifiPasswordGenerator.estimateEntropyBits(gen) >= 120.0)
    }

    @Test
    fun fileTransfer_pinAuthLockoutPathTraversalAndPrivateIpGuard() {
        // Strict private RFC1918 Wi-Fi IP check
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("192.168.1.42")))
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("10.0.0.5")))
        assertTrue(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("172.16.10.2")))
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("0.0.0.0")))
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("127.0.0.1")))
        assertFalse(WifiLanAddressResolver.isAllowedPrivateWifiIpv4(InetAddress.getByName("8.8.8.8")))

        // Anti-path-traversal checks
        val root: File = Files.createTempDirectory("pinglynx_xfer_test").toFile()
        try {
            assertNull(WifiTransferPathGuard.resolveSafeChild(root, "../secret.txt"))
            assertNull(WifiTransferPathGuard.resolveSafeChild(root, "..%2Fsecret.txt"))
            assertNull(WifiTransferPathGuard.resolveSafeChild(root, "%252e%252e/evil"))
            assertNull(WifiTransferPathGuard.resolveSafeChild(root, "sub/file.bin"))
            assertNull(WifiTransferPathGuard.resolveSafeChild(root, "a\\b.txt"))
            assertNull(WifiTransferPathGuard.resolveSafeChild(root, "bad\u0000name.txt"))
            val valid = WifiTransferPathGuard.resolveSafeChild(root, "report.pdf")
            assertNotNull(valid)
            assertEquals(root.canonicalFile, valid?.parentFile)
        } finally {
            root.deleteRecursively()
        }

        // PIN auth & brute-force lockout
        var nowMs = 10_000L
        val auth = TransferPinAuthGuard(maxFailures = 5, lockoutMs = 300_000L, clockMs = { nowMs })
        val pin = auth.currentPin()
        assertEquals(6, pin.length)
        repeat(5) { assertNull(auth.verifyPinAndCreateSession("192.168.1.99", "999999")) }
        assertTrue(auth.isLockedOut("192.168.1.99"))
        assertNull(auth.verifyPinAndCreateSession("192.168.1.99", pin))
        val otherClientToken = auth.verifyPinAndCreateSession("192.168.1.50", pin)
        assertNotNull(otherClientToken)
        assertTrue(auth.isValidSession(otherClientToken))
        auth.rotatePin()
        assertFalse(auth.isValidSession(otherClientToken))
    }

    @Test
    fun routerGuide_has50PlusEntriesAndCoversBelgiumAndEnterprise() {
        assertTrue("Expected >= 50 router entries", RouterDefaultGuideRepository.ENTRIES.size >= 50)
        assertTrue(RouterDefaultGuideRepository.search("proximus", "BE").isNotEmpty())
        assertTrue(RouterDefaultGuideRepository.search("voo", "BE").isNotEmpty())
        assertTrue(RouterDefaultGuideRepository.search("orange", "BE").isNotEmpty())
        assertTrue(RouterDefaultGuideRepository.search("ubiquiti").isNotEmpty())
        assertTrue(RouterDefaultGuideRepository.search("mikrotik").isNotEmpty())
        assertTrue(RouterDefaultGuideRepository.search("cisco").isNotEmpty())
    }

    @Test
    fun sitesMonitorAndAutomationContracts_workOfflineAndEnforceValidation() = runBlocking {
        assertTrue(SiteUptimeProber.isValidTarget(MonitoredSite(label = "Web", target = "https://example.com", protocol = SiteProbeProtocol.HTTPS)))
        assertFalse(SiteUptimeProber.isValidTarget(MonitoredSite(label = "Bad", target = "ftp://example.com", protocol = SiteProbeProtocol.HTTP)))
        assertEquals(
            75.0,
            SiteUptimeProber.computeUptimePercent(
                listOf(
                    SiteCheckSample(siteId = 1, up = true, latencyMs = 20),
                    SiteCheckSample(siteId = 1, up = true, latencyMs = 25),
                    SiteCheckSample(siteId = 1, up = true, latencyMs = 30),
                    SiteCheckSample(siteId = 1, up = false, latencyMs = 5000, error = "Timeout")
                )
            ),
            0.01
        )

        val siteStore = InMemorySiteMonitorStore()
        val id = siteStore.upsertSite(MonitoredSite(label = "Router", target = "192.168.1.1", protocol = SiteProbeProtocol.TCP, port = 22))
        val updated = siteStore.recordSample(SiteCheckSample(siteId = id, up = false, latencyMs = 1500, error = "Refused"))
        assertEquals(1, updated?.consecutiveFailures)

        val autoStore = InMemoryAutomationTaskStore()
        val task = AutomationTaskConfig(id = "t1", label = "Nightly Scan", kind = AutomationTaskKind.DEEP_SCAN, intervalMinutes = 60L)
        autoStore.upsertTask(task)
        autoStore.recordRun(AutomationRunLog(taskId = "t1", kind = AutomationTaskKind.DEEP_SCAN, success = true, summary = "Found 12 hosts"))
        assertEquals("OK", autoStore.listTasks().first().lastStatus)
        assertEquals(1, autoStore.getRunLogs("t1").size)
    }

    @Test
    fun ipGeoAndMapperSettingsPhase13Parity() = runBlocking {
        val geo = IpGeolocationClient()
        assertNotNull(geo.lookup("8.8.8.8", userOptIn = false).error)
        assertFalse(IpGeolocationClient.isPublicRoutableIp("192.168.1.1"))
        assertFalse(IpGeolocationClient.isPublicRoutableIp("127.0.0.1"))
        assertTrue(IpGeolocationClient.isPublicRoutableIp("1.1.1.1"))

        val dirty = MapperSettings(
            fileTransferPort = 80,
            vaultLockTimeoutSec = 5,
            sitesCheckIntervalMin = 2,
            snmpDefaultVersion = 9,
            sshDefaultPort = 99999,
            lanAgentUrl = "  http://192.168.1.5:9000  ",
            appLanguage = AppLanguage.FR
        ).sanitized()
        assertEquals(1024, dirty.fileTransferPort)
        assertEquals(30, dirty.vaultLockTimeoutSec)
        assertEquals(15, dirty.sitesCheckIntervalMin)
        assertEquals(3, dirty.snmpDefaultVersion)
        assertEquals(65535, dirty.sshDefaultPort)
        assertEquals("http://192.168.1.5:9000", dirty.lanAgentUrl)
        assertEquals(AppLanguage.FR, dirty.appLanguage)

        val reset = dirty.resetSection(SettingsSection.UI_LOGS)
        assertEquals(8080, reset.fileTransferPort)
        assertEquals(AppLanguage.AUTO, reset.appLanguage)
    }
}
