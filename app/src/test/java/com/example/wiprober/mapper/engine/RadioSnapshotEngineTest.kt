package com.example.wiprober.mapper.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioSnapshotEngineTest {
    private class FakeRadioSource(
        private val wifiProvider: () -> RadioSourceRead<WifiObservation>,
        private val cellProvider: () -> RadioSourceRead<CellObservation>
    ) : RadioSampleSource {
        override fun readWifi(): RadioSourceRead<WifiObservation> = wifiProvider()
        override fun readCells(): RadioSourceRead<CellObservation> = cellProvider()
    }

    @Test
    fun captureSynchronizesTimestampsNormalizesBssidsAndSortsObservations() = runBlocking {
        val wifiItems = listOf(
            WifiObservation("aa:bb:cc:dd:ee:02", "Guest", -72, 2412, RfBand.GHZ_2_4, 20, null),
            WifiObservation("not-a-mac", "Bad", -30, 5180, RfBand.GHZ_5, 80, null),
            WifiObservation("aa:bb:cc:dd:ee:01", "Office", -54, 5955, RfBand.GHZ_6, 160, 1200, isConnected = true)
        )
        val cellItems = listOf(
            CellObservation(CellTech.GSM, null, null, null, -89, 1001L, 12, "CarrierA", isRegistered = false),
            CellObservation(CellTech.LTE_4G, -95, -11, 14, -67, 2002L, 101, "CarrierA", isRegistered = false),
            CellObservation(CellTech.NR_5G, -88, -10, 18, null, 3003L, 202, "CarrierA", isRegistered = true)
        )
        val engine = RadioSnapshotEngine(
            source = FakeRadioSource(
                wifiProvider = { RadioSourceRead(wifiItems, granted = true, enabled = true) },
                cellProvider = { RadioSourceRead(cellItems, granted = true, enabled = true) }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { 1_700_000_000_123L },
            elapsedClock = { 42_000L }
        )

        val sample = engine.capture()

        assertEquals(1_700_000_000_123L, sample.timestampMs)
        assertEquals(42_000L, sample.elapsedRealtimeMs)
        assertEquals(2, sample.wifi.size)
        assertEquals("AA:BB:CC:DD:EE:01", sample.wifi[0].bssid)
        assertEquals(RfBand.GHZ_6, sample.wifi[0].band)
        assertEquals(160, sample.wifi[0].channelWidthMhz)
        assertEquals(1200, sample.wifi[0].linkSpeedMbps)
        assertEquals("AA:BB:CC:DD:EE:02", sample.wifi[1].bssid)
        assertEquals(3, sample.cells.size)
        assertEquals(CellTech.NR_5G, sample.cells[0].tech)
        assertEquals(-88, sample.cells[0].rsrpDbm)
        assertEquals(CellTech.GSM, sample.cells[1].tech)
        assertEquals(-89, sample.cells[1].primarySignalDbm)
        assertEquals(CellTech.LTE_4G, sample.cells[2].tech)
        assertTrue(sample.permissionStatus.wifiGranted)
        assertTrue(sample.permissionStatus.cellularGranted)
        assertTrue(sample.permissionStatus.wifiEnabled)
        assertTrue(sample.permissionStatus.fallbackReasons.isEmpty())
    }

    @Test
    fun captureDegradesGracefullyWhenPermissionsDisabledOrSecurityExceptionThrown() = runBlocking {
        val engine = RadioSnapshotEngine(
            source = FakeRadioSource(
                wifiProvider = {
                    RadioSourceRead(
                        items = emptyList(),
                        granted = false,
                        enabled = false,
                        fallbackReasons = setOf(
                            RadioFallbackReason.MISSING_LOCATION_PERMISSION,
                            RadioFallbackReason.WIFI_DISABLED
                        )
                    )
                },
                cellProvider = { throw SecurityException("denied") }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { 100L },
            elapsedClock = { 200L }
        )

        val sample = engine.capture()

        assertTrue(sample.wifi.isEmpty())
        assertTrue(sample.cells.isEmpty())
        assertFalse(sample.permissionStatus.wifiGranted)
        assertFalse(sample.permissionStatus.cellularGranted)
        assertFalse(sample.permissionStatus.wifiEnabled)
        assertEquals(
            setOf(
                RadioFallbackReason.MISSING_LOCATION_PERMISSION,
                RadioFallbackReason.WIFI_DISABLED,
                RadioFallbackReason.SECURITY_EXCEPTION
            ),
            sample.permissionStatus.fallbackReasons
        )
    }

    @Test
    fun observeEmitsPeriodicSamplesAndStopsOnTake() = runBlocking {
        var tick = 0L
        val engine = RadioSnapshotEngine(
            source = FakeRadioSource(
                wifiProvider = { RadioSourceRead(emptyList(), granted = true, enabled = true) },
                cellProvider = {
                    RadioSourceRead(
                        emptyList(),
                        granted = false,
                        enabled = false,
                        fallbackReasons = setOf(RadioFallbackReason.TELEPHONY_UNAVAILABLE)
                    )
                }
            ),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { ++tick * 1000L },
            elapsedClock = { tick * 1000L }
        )

        val samples = engine.observe(intervalMs = 100L).take(2).toList()

        assertEquals(2, samples.size)
        assertEquals(1000L, samples[0].timestampMs)
        assertEquals(2000L, samples[1].timestampMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun observeRejectsIntervalsBelow100Millis() {
        val engine = RadioSnapshotEngine(
            source = FakeRadioSource(
                wifiProvider = { RadioSourceRead(emptyList(), granted = true) },
                cellProvider = { RadioSourceRead(emptyList(), granted = true) }
            ),
            ioDispatcher = Dispatchers.Unconfined
        )
        engine.observe(intervalMs = 50L)
    }
}
