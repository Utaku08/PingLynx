package com.example.wiprober.engine.bus

import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Overall health roll-up across all registered PingLynx engines (`M0..M7`). */
enum class SystemHealth { HEALTHY, DEGRADED, STOPPED }

data class EngineHealthEntry(
    val id: String,
    val state: EngineState,
    val lastUpdatedMs: Long
)

data class EngineHealthSnapshot(
    val overall: SystemHealth = SystemHealth.STOPPED,
    val entries: Map<String, EngineHealthEntry> = emptyMap(),
    val runningCount: Int = 0,
    val degradedCount: Int = 0,
    val updatedAtMs: Long = 0L
)

/**
 * Thread-safe, lifecycle-aware registry orchestrating all 8 PingLynx engines (`M0..M7`).
 * Failures are isolated per engine via [runSafe] and broadcast on [EngineBus.events].
 */
class EngineRegistry(
    private val bus: EngineBus,
    private val scope: CoroutineScope,
    private val clock: MillisClock = SystemMillisClock
) {
    private val engines = ConcurrentHashMap<String, EngineContract<*>>()
    private val watchers = ConcurrentHashMap<String, Job>()
    private val healthEntries = ConcurrentHashMap<String, EngineHealthEntry>()

    private val _healthSnapshot = MutableStateFlow(EngineHealthSnapshot())
    val healthSnapshot: StateFlow<EngineHealthSnapshot> = _healthSnapshot.asStateFlow()

    val registeredIds: Set<String> get() = engines.keys.toSet()

    fun register(engine: EngineContract<*>) {
        val id = engine.id
        engines[id] = engine
        watchers.remove(id)?.cancel()
        recordState(id, engine.state.value)
        watchers[id] = scope.launch {
            engine.state.collect { newState ->
                recordState(id, newState)
                bus.tryEmitEvent(EngineEvent.EngineStateChanged(id, newState, clock.now()))
            }
        }
    }

    fun unregister(engineId: String) {
        watchers.remove(engineId)?.cancel()
        engines.remove(engineId)
        healthEntries.remove(engineId)
        recomputeHealth()
    }

    fun get(engineId: String): EngineContract<*>? = engines[engineId]

    suspend fun start(engineId: String): AppResult<Unit> = runLifecycleOp(engineId, "start") { it.start() }

    suspend fun stop(engineId: String): AppResult<Unit> = runLifecycleOp(engineId, "stop") { it.stop() }

    suspend fun restart(engineId: String): AppResult<Unit> = runLifecycleOp(engineId, "restart") { it.restart() }

    suspend fun startAll(): Map<String, AppResult<Unit>> {
        val results = LinkedHashMap<String, AppResult<Unit>>()
        for (id in orderedIds()) {
            results[id] = start(id)
        }
        return results
    }

    suspend fun stopAll(): Map<String, AppResult<Unit>> {
        val results = LinkedHashMap<String, AppResult<Unit>>()
        for (id in orderedIds().asReversed()) {
            results[id] = stop(id)
        }
        return results
    }

    fun shutdown() {
        watchers.values.forEach { it.cancel() }
        watchers.clear()
        engines.clear()
        healthEntries.clear()
        _healthSnapshot.value = EngineHealthSnapshot(updatedAtMs = clock.now())
    }

    private suspend fun runLifecycleOp(
        engineId: String,
        action: String,
        op: suspend (EngineContract<*>) -> Unit
    ): AppResult<Unit> {
        val engine = engines[engineId]
            ?: return AppResult.Failure(ErrorCode.INVALID_INPUT, "Engine '$engineId' is not registered")
        val result = runSafe(ErrorCode.INTERNAL) { op(engine) }
        if (result is AppResult.Failure) {
            bus.tryEmitEvent(
                EngineEvent.ErrorOccurred(
                    engineId = engineId,
                    code = result.code.name,
                    message = "$action failed: ${result.message}",
                    timestampMs = clock.now()
                )
            )
        }
        return result
    }

    private fun orderedIds(): List<String> {
        val preferred = EngineId.entries.map { it.key }
        val known = engines.keys.toList()
        return preferred.filter { it in known } + known.filterNot { it in preferred }.sorted()
    }

    private fun recordState(engineId: String, state: EngineState) {
        healthEntries[engineId] = EngineHealthEntry(engineId, state, clock.now())
        recomputeHealth()
    }

    private fun recomputeHealth() {
        val snapshotMap = LinkedHashMap<String, EngineHealthEntry>(healthEntries)
        val running = snapshotMap.values.count { it.state is EngineState.Running }
        val degraded = snapshotMap.values.count { it.state is EngineState.Degraded }
        val overall = when {
            degraded > 0 -> SystemHealth.DEGRADED
            running > 0 -> SystemHealth.HEALTHY
            else -> SystemHealth.STOPPED
        }
        _healthSnapshot.value = EngineHealthSnapshot(
            overall = overall,
            entries = snapshotMap,
            runningCount = running,
            degradedCount = degraded,
            updatedAtMs = clock.now()
        )
    }
}
