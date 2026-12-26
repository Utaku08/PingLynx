package com.example.wiprober.mapper.engine

import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Single timestamped & positioned RF sample written as one NDJSON line. */
data class SessionSampleRecord(
    val seq: Long, val localX: Double, val localY: Double, val headingRad: Double, val sample: RfSample
)

/** Compact session metadata and derived results stored atomically in `summary.json`. */
data class SessionSummary(
    val sessionId: String, val createdAtMs: Long, val updatedAtMs: Long,
    val sampleCount: Long = 0L, val totalSteps: Int = 0, val totalDistanceMeters: Double = 0.0,
    val anchors: List<GeoAnchor> = emptyList(),
    val estimatedAps: List<EstimatedApLocation> = emptyList(),
    val deadzones: List<ProjectedDeadzone> = emptyList()
)

/** Lock-free in-memory snapshot exposed to UI/SLAM while NDJSON drains asynchronously. */
data class SessionReadSnapshot(
    val sessionId: String, val sampleCount: Long = 0L,
    val recentSamples: List<SessionSampleRecord> = emptyList(),
    val summary: SessionSummary? = null, val droppedCount: Long = 0L,
    val lastUpdatedMs: Long = 0L, val writeErrorCount: Long = 0L
)

/**
 * Offline-first NDJSON/JSON session store for long indoor/outdoor walks (157m+).
 * Uses a bounded coroutine [Channel] + buffered writer on [ioDispatcher] with per-command error
 * recovery, atomic `Files.move` summary commits, and an O(1) ring-backed read snapshot.
 */
class SurveySessionStore(
    private val rootDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create(),
    private val maxInMemorySamples: Int = DEFAULT_MAX_MEMORY_SAMPLES
) {
    private sealed interface WriteCommand {
        data class Append(val sessionId: String, val record: SessionSampleRecord) : WriteCommand
        data class Flush(val sessionId: String?, val ack: CompletableDeferred<Unit>) : WriteCommand
        data class CloseSession(val sessionId: String, val ack: CompletableDeferred<Unit>) : WriteCommand
    }

    private val writerScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val channel = Channel<WriteCommand>(capacity = CHANNEL_CAPACITY)
    private val writerStarted = AtomicBoolean(false)
    @Volatile private var writerJob: Job? = null
    private val openWriters = HashMap<String, BufferedWriter>()

    private val recentRings = ConcurrentHashMap<String, ArrayDeque<SessionSampleRecord>>()
    private val snapshots = ConcurrentHashMap<String, SessionReadSnapshot>()
    private val _liveSnapshot = MutableStateFlow<SessionReadSnapshot?>(null)
    val liveSnapshot: StateFlow<SessionReadSnapshot?> = _liveSnapshot.asStateFlow()

    fun readSnapshot(sessionId: String): SessionReadSnapshot =
        snapshots[requireSafeSessionId(sessionId)] ?: SessionReadSnapshot(sessionId)

    suspend fun createSession(
        sessionId: String = UUID.randomUUID().toString(),
        createdAtMs: Long = System.currentTimeMillis()
    ): SessionSummary = withContext(ioDispatcher) {
        val safeId = requireSafeSessionId(sessionId)
        val dir = sessionDir(safeId)
        if (!dir.exists() && !dir.mkdirs()) error("Unable to create session directory: ${dir.name}")
        val summary = SessionSummary(safeId, createdAtMs, createdAtMs)
        writeSummaryInternal(summary)
        updateSnapshot(safeId) { it.copy(summary = summary, lastUpdatedMs = createdAtMs) }
        summary
    }

    /** Non-blocking fast path: updates O(1) ring snapshot immediately and enqueues NDJSON write. */
    fun enqueueSample(sessionId: String, record: SessionSampleRecord): Boolean {
        val safeId = requireSafeSessionId(sessionId)
        ensureWriterStarted()
        val sent = channel.trySend(WriteCommand.Append(safeId, record)).isSuccess
        val recent = appendToRing(safeId, record)
        updateSnapshot(safeId) { cur ->
            cur.copy(
                sampleCount = if (sent) cur.sampleCount + 1L else cur.sampleCount,
                recentSamples = recent,
                droppedCount = if (sent) cur.droppedCount else cur.droppedCount + 1L,
                lastUpdatedMs = record.sample.timestampMs
            )
        }
        return sent
    }

    /** Suspends only if the write channel is full; otherwise drains asynchronously on [ioDispatcher]. */
    suspend fun appendSample(sessionId: String, record: SessionSampleRecord) {
        val safeId = requireSafeSessionId(sessionId)
        ensureWriterStarted()
        channel.send(WriteCommand.Append(safeId, record))
        val recent = appendToRing(safeId, record)
        updateSnapshot(safeId) { cur ->
            cur.copy(sampleCount = cur.sampleCount + 1L, recentSamples = recent, lastUpdatedMs = record.sample.timestampMs)
        }
    }

    /** Barrier waiting until all previously queued writes (for [sessionId] or all) are flushed to disk. */
    suspend fun flush(sessionId: String? = null) {
        val safeId = sessionId?.let(::requireSafeSessionId)
        if (!writerStarted.get()) return
        val ack = CompletableDeferred<Unit>()
        channel.send(WriteCommand.Flush(safeId, ack))
        ack.await()
    }

    /** Flushes pending writes and streams `samples.ndjson` line-by-line (O(1) heap). */
    suspend fun forEachSample(sessionId: String, onRecord: (SessionSampleRecord) -> Unit): Long =
        withContext(ioDispatcher) {
            val safeId = requireSafeSessionId(sessionId)
            flush(safeId)
            val samplesFile = File(sessionDir(safeId), SAMPLES_FILE)
            if (!samplesFile.exists()) return@withContext 0L
            var count = 0L
            BufferedReader(InputStreamReader(FileInputStream(samplesFile), StandardCharsets.UTF_8), IO_BUFFER_BYTES).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val parsed = runCatching { gson.fromJson(line, SessionSampleRecord::class.java) }.getOrNull() ?: continue
                    onRecord(parsed); count++
                }
            }
            count
        }

    /** Atomically writes [SessionSummary] via fsync'd temp file + `Files.move`. */
    suspend fun writeSummary(summary: SessionSummary) = withContext(ioDispatcher) {
        val safeId = requireSafeSessionId(summary.sessionId)
        val normalized = summary.copy(sessionId = safeId)
        writeSummaryInternal(normalized)
        updateSnapshot(safeId) { it.copy(summary = normalized, lastUpdatedMs = normalized.updatedAtMs) }
    }

    suspend fun readSummary(sessionId: String): SessionSummary? = withContext(ioDispatcher) {
        val safeId = requireSafeSessionId(sessionId)
        val file = File(sessionDir(safeId), SUMMARY_FILE)
        if (!file.exists()) return@withContext null
        BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8), IO_BUFFER_BYTES).use { reader ->
            runCatching { gson.fromJson(reader, SessionSummary::class.java) }.getOrNull()
        }?.also { loaded ->
            updateSnapshot(safeId) { it.copy(summary = loaded, lastUpdatedMs = loaded.updatedAtMs) }
        }
    }

    suspend fun listSessionIds(): List<String> = withContext(ioDispatcher) {
        if (!rootDir.exists()) return@withContext emptyList()
        rootDir.listFiles()
            ?.filter { it.isDirectory && SAFE_ID_REGEX.matches(it.name) && File(it, SUMMARY_FILE).exists() }
            ?.map { it.name }?.sorted().orEmpty()
    }

    suspend fun deleteSession(sessionId: String): Boolean = withContext(ioDispatcher) {
        val safeId = requireSafeSessionId(sessionId)
        if (writerStarted.get()) {
            val ack = CompletableDeferred<Unit>()
            channel.send(WriteCommand.CloseSession(safeId, ack))
            ack.await()
        }
        recentRings.remove(safeId)
        snapshots.remove(safeId)
        if (_liveSnapshot.value?.sessionId == safeId) _liveSnapshot.value = null
        val dir = sessionDir(safeId)
        if (!dir.exists()) return@withContext false
        dir.deleteRecursively()
    }

    suspend fun closeAndFlush() { flush(null); close() }

    fun close() {
        channel.close()
        writerScope.cancel()
        openWriters.values.forEach { runCatching { it.close() } }
        openWriters.clear()
    }

    private fun ensureWriterStarted() {
        if (!writerStarted.compareAndSet(false, true)) return
        writerJob = writerScope.launch {
            var pendingSinceFlush = 0
            try {
                for (first in channel) {
                    pendingSinceFlush = executeSafe(first, pendingSinceFlush)
                    while (true) {
                        val next = channel.tryReceive().getOrNull() ?: break
                        pendingSinceFlush = executeSafe(next, pendingSinceFlush)
                        if (pendingSinceFlush >= FLUSH_BATCH_SIZE) {
                            flushWriters(null); pendingSinceFlush = 0
                        }
                    }
                    if (pendingSinceFlush > 0) { flushWriters(null); pendingSinceFlush = 0 }
                }
            } finally {
                val closedErr = CancellationException("SurveySessionStore closed")
                while (true) {
                    when (val leftover = channel.tryReceive().getOrNull() ?: break) {
                        is WriteCommand.Flush -> leftover.ack.completeExceptionally(closedErr)
                        is WriteCommand.CloseSession -> leftover.ack.completeExceptionally(closedErr)
                        is WriteCommand.Append -> Unit
                    }
                }
                openWriters.values.forEach { runCatching { it.flush(); it.close() } }
                openWriters.clear()
            }
        }
    }

    private fun executeSafe(cmd: WriteCommand, pending: Int): Int = try {
        when (cmd) {
            is WriteCommand.Append -> {
                val writer = getOrOpenWriter(cmd.sessionId)
                writer.write(gson.toJson(cmd.record))
                writer.newLine()
                pending + 1
            }
            is WriteCommand.Flush -> { flushWriters(cmd.sessionId); cmd.ack.complete(Unit); 0 }
            is WriteCommand.CloseSession -> {
                openWriters.remove(cmd.sessionId)?.let { runCatching { it.flush(); it.close() } }
                cmd.ack.complete(Unit); pending
            }
        }
    } catch (t: Throwable) {
        CrashAndLogManager.e(TAG, "Session store write command failed", t)
        when (cmd) {
            is WriteCommand.Append -> {
                openWriters.remove(cmd.sessionId)?.let { runCatching { it.close() } }
                updateSnapshot(cmd.sessionId) { it.copy(writeErrorCount = it.writeErrorCount + 1L) }
            }
            is WriteCommand.Flush -> cmd.ack.completeExceptionally(t)
            is WriteCommand.CloseSession -> cmd.ack.completeExceptionally(t)
        }
        pending
    }

    private fun getOrOpenWriter(safeId: String): BufferedWriter = openWriters.getOrPut(safeId) {
        val dir = sessionDir(safeId)
        if (!dir.exists() && !dir.mkdirs()) error("Unable to create session directory: ${dir.name}")
        BufferedWriter(OutputStreamWriter(FileOutputStream(File(dir, SAMPLES_FILE), true), StandardCharsets.UTF_8), IO_BUFFER_BYTES)
    }

    private fun flushWriters(sessionId: String?) {
        if (sessionId != null) openWriters[sessionId]?.let { runCatching { it.flush() } }
        else openWriters.values.forEach { runCatching { it.flush() } }
    }

    private fun appendToRing(safeId: String, record: SessionSampleRecord): List<SessionSampleRecord> {
        val ring = recentRings.computeIfAbsent(safeId) { ArrayDeque(maxInMemorySamples.coerceAtMost(256)) }
        return synchronized(ring) {
            if (ring.size >= maxInMemorySamples) ring.removeFirst()
            ring.addLast(record)
            ArrayList(ring)
        }
    }

    private fun updateSnapshot(safeId: String, transform: (SessionReadSnapshot) -> SessionReadSnapshot) {
        var updated: SessionReadSnapshot? = null
        snapshots.compute(safeId) { id, prev -> transform(prev ?: SessionReadSnapshot(id)).also { updated = it } }
        updated?.let { _liveSnapshot.value = it }
    }

    private fun writeSummaryInternal(summary: SessionSummary) {
        val dir = sessionDir(summary.sessionId)
        if (!dir.exists() && !dir.mkdirs()) error("Unable to create session directory: ${dir.name}")
        val target = File(dir, SUMMARY_FILE)
        val tmp = File(dir, "$SUMMARY_FILE.tmp")
        try {
            FileOutputStream(tmp, false).use { fos ->
                BufferedWriter(OutputStreamWriter(fos, StandardCharsets.UTF_8), IO_BUFFER_BYTES).use { writer ->
                    gson.toJson(summary, writer)
                    writer.flush()
                    fos.fd.sync()
                }
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun sessionDir(safeId: String): File = File(rootDir, safeId)

    private fun requireSafeSessionId(raw: String): String {
        require(SAFE_ID_REGEX.matches(raw)) { "Invalid sessionId '$raw': expected 1..64 chars in [A-Za-z0-9._-]" }
        return raw
    }

    companion object {
        private const val TAG = "SurveySessionStore"
        const val SAMPLES_FILE = "samples.ndjson"
        const val SUMMARY_FILE = "summary.json"
        const val DEFAULT_MAX_MEMORY_SAMPLES = 4_096
        private const val CHANNEL_CAPACITY = 1_024
        private const val FLUSH_BATCH_SIZE = 16
        private const val IO_BUFFER_BYTES = 32 * 1024
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    }
}
