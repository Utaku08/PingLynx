package com.example.wiprober.engine.bus

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineBusAndRegistryTest {

    @Test
    fun concurrentPublishersMaintainLatestStateSnapshotFreshness() = runBlocking {
        val bus = DefaultEngineBus()
        bus.start()
        assertEquals(EngineState.Running, bus.state.value)

        val workerCount = 4
        val perWorker = 500
        coroutineScope {
            (0 until workerCount).map { worker ->
                async {
                    for (i in 1..perWorker) {
                        val ts = worker * 10_000L + i
                        bus.publishPose(
                            BusPose2D(
                                xMeters = i.toDouble(),
                                yMeters = worker.toDouble(),
                                stepCount = i,
                                source = BusTrackingSource.NATIVE_VIO,
                                timestampMs = ts
                            ),
                            BusTrackingStatus(
                                activeSource = BusTrackingSource.NATIVE_VIO,
                                isTracking = true,
                                timestampMs = ts
                            )
                        )
                    }
                }
            }.awaitAll()
        }

        // Latest pose & status must stay non-null, consistent, and within published bounds.
        val pose = bus.trackingPose.value
        assertEquals(BusTrackingSource.NATIVE_VIO, pose.source)
        assertTrue(pose.stepCount in 1..perWorker)
        assertTrue(bus.trackingStatus.value.isTracking)

        bus.stop()
        assertEquals(EngineState.Stopped, bus.state.value)
        assertEquals((workerCount * perWorker).toLong(), bus.data.value.poseUpdates)
    }

    @Test
    fun sharedEventStreamDeliversConcurrentlyAndDropsOldestWithoutBlocking() = runBlocking {
        val bus = DefaultEngineBus()
        val collector = async {
            withTimeout(2_000) {
                bus.events.take(3).toList()
            }
        }
        // Yield briefly so collector subscribes to replay=0 SharedFlow.
        kotlinx.coroutines.yield()

        assertTrue(bus.tryEmitEvent(EngineEvent.RfSampleCaptured(5, 1, 100L)))
        assertTrue(bus.tryEmitEvent(EngineEvent.SecurityAlertRaised("WARN", "Rogue AP", "test", 200L)))
        assertTrue(bus.tryEmitEvent(EngineEvent.ExportCompleted("esx", 4096L, 300L)))

        val received = collector.await()
        assertEquals(3, received.size)
        assertTrue(received[0] is EngineEvent.RfSampleCaptured)
        assertTrue(received[1] is EngineEvent.SecurityAlertRaised)
        assertTrue(received[2] is EngineEvent.ExportCompleted)

        // Bursting beyond EVENT_BUFFER_CAPACITY with no collector must not block or throw.
        repeat(DefaultEngineBus.EVENT_BUFFER_CAPACITY * 3) { idx ->
            assertTrue(bus.tryEmitEvent(EngineEvent.RfSampleCaptured(idx, 0, idx.toLong())))
        }
    }

    @Test
    fun engineRegistryAggregatesHealthIsolatesFailuresAndStopsInReverseOrder() = runBlocking {
        val bus = DefaultEngineBus()
        val lifecycleOrder = mutableListOf<String>()
        val scope = this

        val m1 = FakeEngine(
            id = EngineId.M1_RADIO.key,
            onStart = { lifecycleOrder += "start:${EngineId.M1_RADIO.key}" }
        )
        val m2 = FakeEngine(
            id = EngineId.M2_NETWORK.key,
            onStart = {
                lifecycleOrder += "start:${EngineId.M2_NETWORK.key}"
                throw IllegalStateException("socket bind denied")
            },
            onStop = { lifecycleOrder += "stop:${EngineId.M2_NETWORK.key}" }
        )
        val m3 = FakeEngine(
            id = EngineId.M3_TRACKING.key,
            onStart = { lifecycleOrder += "start:${EngineId.M3_TRACKING.key}" },
            onStop = { lifecycleOrder += "stop:${EngineId.M3_TRACKING.key}" }
        )

        val errors = mutableListOf<EngineEvent.ErrorOccurred>()
        val errJob = launch {
            bus.events.collect { ev -> if (ev is EngineEvent.ErrorOccurred) errors += ev }
        }
        kotlinx.coroutines.yield()

        val registry = EngineRegistry(bus = bus, scope = scope)
        registry.register(m1)
        registry.register(m2)
        registry.register(m3)
        assertEquals(SystemHealth.STOPPED, registry.healthSnapshot.value.overall)

        val startResults = registry.startAll()
        assertTrue(startResults[EngineId.M1_RADIO.key] is AppResult.Success)
        assertTrue(startResults[EngineId.M2_NETWORK.key] is AppResult.Failure)
        assertTrue(startResults[EngineId.M3_TRACKING.key] is AppResult.Success)

        kotlinx.coroutines.yield()
        assertEquals(SystemHealth.HEALTHY, registry.healthSnapshot.value.overall)
        assertEquals(2, registry.healthSnapshot.value.runningCount)
        assertEquals(1, errors.size)
        assertEquals(EngineId.M2_NETWORK.key, errors.first().engineId)

        m3.setDegraded(DegradeCode.CAMERA_HAL_BUSY, "Camera HAL in use")
        kotlinx.coroutines.yield()
        assertEquals(SystemHealth.DEGRADED, registry.healthSnapshot.value.overall)
        assertEquals(1, registry.healthSnapshot.value.degradedCount)

        lifecycleOrder.clear()
        registry.stopAll()
        assertEquals(listOf("stop:${EngineId.M3_TRACKING.key}", "stop:${EngineId.M2_NETWORK.key}"), lifecycleOrder)

        registry.shutdown()
        assertEquals(SystemHealth.STOPPED, registry.healthSnapshot.value.overall)
        errJob.cancel()
    }

    private class FakeEngine(
        override val id: String,
        private val onStart: suspend () -> Unit = {},
        private val onStop: suspend () -> Unit = {}
    ) : EngineContract<Int> {
        private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
        override val state: StateFlow<EngineState> = _state.asStateFlow()

        private val _data = MutableStateFlow(0)
        override val data: StateFlow<Int> = _data.asStateFlow()

        override suspend fun start() {
            _state.value = EngineState.Starting
            onStart()
            _state.value = EngineState.Running
            _data.value++
        }

        override suspend fun stop() {
            onStop()
            _state.value = EngineState.Stopped
        }

        fun setDegraded(code: DegradeCode, reason: String) {
            _state.value = EngineState.Degraded(code = code, reason = reason, recoverable = true)
        }
    }
}
