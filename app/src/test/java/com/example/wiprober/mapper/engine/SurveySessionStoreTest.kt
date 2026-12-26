package com.example.wiprober.mapper.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SurveySessionStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun streamsNdjsonSamplesAndAtomicallyPersistsSummary() = runBlocking {
        val store = SurveySessionStore(tempFolder.newFolder("sessions"), Dispatchers.Unconfined)
        val created = store.createSession("walk-157m", createdAtMs = 1_000L)
        assertEquals("walk-157m", created.sessionId)

        val perm = RadioPermissionStatus(true, true, true, emptySet())
        for (i in 0L until 25L) {
            val rf = RfSample(
                timestampMs = 1_000L + i * 100L,
                elapsedRealtimeMs = 500L + i * 100L,
                wifi = listOf(WifiObservation("AA:BB:CC:DD:EE:01", "WH-AP", -55 - (i % 10).toInt(), 5180, RfBand.GHZ_5, 80, 866)),
                cells = listOf(CellObservation(CellTech.NR_5G, -90, -10, 15, null, 1234L, 42, "Carrier", true, 1_000L + i * 100L)),
                permissionStatus = perm
            )
            store.appendSample("walk-157m", SessionSampleRecord(i, i * 6.3, 0.0, 0.0, rf))
        }

        val streamed = mutableListOf<SessionSampleRecord>()
        val count = store.forEachSample("walk-157m") { streamed += it }
        assertEquals(25L, count)
        assertEquals(25, streamed.size)
        assertEquals(0L, streamed.first().seq)
        assertEquals(24L, streamed.last().seq)

        val anchor = GeoAnchor(0.0, 0.0, 48.8566, 2.3522)
        val ap = EstimatedApLocation("AA:BB:CC:DD:EE:01", "WH-AP", RfBand.GHZ_5, 5180, 12.0, 4.0, GeoPoint(48.8567, 2.3523), -55, -59.0, 3.4, 25)
        val dz = ProjectedDeadzone(DeadzoneCluster(80.0, 2.0, 4, 4.0, -86.0, -82.0, DeadzoneSeverity.SEVERE), GeoPoint(48.8568, 2.3530))
        val updated = created.copy(
            updatedAtMs = 5_000L,
            sampleCount = count,
            totalSteps = 218,
            totalDistanceMeters = 157.0,
            anchors = listOf(anchor),
            estimatedAps = listOf(ap),
            deadzones = listOf(dz)
        )
        store.writeSummary(updated)

        val loaded = store.readSummary("walk-157m")
        assertNotNull(loaded)
        assertEquals(157.0, loaded!!.totalDistanceMeters, 1e-6)
        assertEquals(218, loaded.totalSteps)
        assertEquals(1, loaded.anchors.size)
        assertEquals(1, loaded.estimatedAps.size)
        assertEquals(1, loaded.deadzones.size)
        assertEquals(listOf("walk-157m"), store.listSessionIds())
        assertTrue(store.deleteSession("walk-157m"))
        assertFalse(store.listSessionIds().contains("walk-157m"))
    }

    @Test
    fun skipsTruncatedTrailingNdjsonLine() = runBlocking {
        val root = tempFolder.newFolder("sessions-corrupt")
        val store = SurveySessionStore(root, Dispatchers.Unconfined)
        store.createSession("s1", createdAtMs = 1L)
        val rf = RfSample(1L, 1L, emptyList(), emptyList(), RadioPermissionStatus(true, false, true, emptySet()))
        store.appendSample("s1", SessionSampleRecord(0L, 1.0, 2.0, 0.5, rf))
        File(File(root, "s1"), SurveySessionStore.SAMPLES_FILE).appendText("{\"seq\":1,\"truncated\n")

        val seen = mutableListOf<Long>()
        val count = store.forEachSample("s1") { seen += it.seq }
        assertEquals(1L, count)
        assertEquals(listOf(0L), seen)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPathTraversalSessionId(): Unit = runBlocking {
        val store = SurveySessionStore(tempFolder.newFolder("sessions-safe"), Dispatchers.Unconfined)
        store.createSession("../escape")
    }
}
