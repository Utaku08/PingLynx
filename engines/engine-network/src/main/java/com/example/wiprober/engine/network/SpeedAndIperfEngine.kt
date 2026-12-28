package com.example.wiprober.engine.network

import android.content.Context
import android.os.SystemClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.SpeedtestDao
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/** Compatibility alias preserving `:app` references to `SpeedtestEngine`. */
typealias SpeedtestEngine = SpeedAndIperfEngine

enum class SpeedtestPhase(val label: String) {
    IDLE("Prêt"), PING("Latence"), DOWNLOAD("Download"), UPLOAD("Upload"), DONE("Terminé"), FAILED("Erreur")
}

data class SpeedtestProgress(
    val mode: SpeedtestMode, val phase: SpeedtestPhase,
    val currentMbps: Double = 0.0, val pingMs: Double = 0.0, val jitterMs: Double = 0.0,
    val downloadMbps: Double = 0.0, val uploadMbps: Double = 0.0,
    val samplesMbps: List<Double> = emptyList(), val targetLabel: String = "",
    val savedRecord: SpeedtestRecord? = null, val error: String? = null
)

/** Pure JVM-testable URL validator, latency/jitter math, and `iperf3` output parser. */
object SpeedtestParsers {
    private val IPERF_INTERVAL_REGEX = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(K|M|G)?bits/sec")

    fun isValidHttpUrl(raw: String): Boolean {
        val u = raw.trim()
        if (u.isEmpty() || u.length > 512) return false
        return try {
            val url = URL(u)
            (url.protocol == "https" || url.protocol == "http") && url.host.isNotBlank()
        } catch (_: Exception) { false }
    }

    fun resolveEndpoints(customUrl: String): Triple<String, String, String> {
        val clean = customUrl.trim().trimEnd('/')
        return if (isValidHttpUrl(clean)) Triple("$clean/__down?bytes=0", "$clean/__down?bytes=10000000", "$clean/__up")
        else Triple(CF_PING_URL, CF_DOWN_URL, CF_UP_URL)
    }

    fun computePingAndJitter(samplesMs: List<Double>): Pair<Double, Double> {
        val valid = samplesMs.filter { it.isFinite() && it >= 0.0 }
        if (valid.isEmpty()) return 0.0 to 0.0
        val avg = valid.average()
        if (valid.size == 1) return avg to 0.0
        var diffSum = 0.0
        for (i in 1 until valid.size) diffSum += abs(valid[i] - valid[i - 1])
        return avg to (diffSum / (valid.size - 1))
    }

    fun parseIperfMbps(line: String): Double? {
        val m = IPERF_INTERVAL_REGEX.find(line) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        return when (m.groupValues.getOrNull(2)) { "G" -> v * 1_000.0; "K" -> v / 1_000.0; else -> v }
    }

    fun parseIperfSummaryMbps(output: String): Double {
        val lines = output.lineSequence().toList()
        lines.lastOrNull { "receiver" in it && "bits/sec" in it }?.let(::parseIperfMbps)?.let { return it }
        lines.lastOrNull { "sender" in it && "bits/sec" in it }?.let(::parseIperfMbps)?.let { return it }
        return lines.mapNotNull(::parseIperfMbps).lastOrNull() ?: 0.0
    }

    fun formatComparison(current: SpeedtestRecord, previous: SpeedtestRecord?): String {
        if (previous == null) return "Premier test"
        return String.format(Locale.US, "Δ Down %+.1f · Δ Up %+.1f Mbps", current.downloadMbps - previous.downloadMbps, current.uploadMbps - previous.uploadMbps)
    }

    fun formatShareText(record: SpeedtestRecord): String = String.format(
        Locale.US,
        "PingLynx %s Speedtest\nTarget: %s\nWi-Fi: %s (%s)\nDown: %.1f Mbps | Up: %.1f Mbps\nPing: %.1f ms | Jitter: %.1f ms",
        if (record.mode == SpeedtestMode.IPERF3_LAN) "LAN iperf3" else "WAN",
        record.targetHost.ifEmpty { "—" }, record.ssid.ifEmpty { "—" }, record.bssid.ifEmpty { "—" },
        record.downloadMbps, record.uploadMbps, record.pingMs, record.jitterMs
    )

    private const val CF_PING_URL = "https://speed.cloudflare.com/__down?bytes=0"
    private const val CF_DOWN_URL = "https://speed.cloudflare.com/__down?bytes=10000000"
    private const val CF_UP_URL = "https://speed.cloudflare.com/__up"
}

/**
 * Unified speedtest runner supporting multi-stream HTTPS WAN tests and local LAN `iperf3`
 * wrapping the preserved C native `libiperf3_exec.so`. Every completed run persists to [AppDatabase].
 */
class SpeedAndIperfEngine(
    context: Context,
    private val speedtestDao: SpeedtestDao = AppDatabase.getInstance(context).speedtestDao(),
    private val engineBus: EngineBus? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext

    fun run(
        mode: SpeedtestMode, settings: MapperSettings,
        ssid: String = "", bssid: String = "", lanHostOverride: String? = null
    ): Flow<SpeedtestProgress> = channelFlow {
        val s = settings.sanitized()
        val samples = ArrayList<Double>(40)
        try {
            val result = if (mode == SpeedtestMode.WAN) runWan(s, samples) { send(it) }
            else runIperf3(s, (lanHostOverride ?: s.iperf3Host).trim(), samples) { send(it) }
            val record = result.copy(ssid = ssid, bssid = bssid, timestampMs = System.currentTimeMillis())
            val id = speedtestDao.insert(record)
            val saved = if (id >= 0L) record.copy(id = id) else record
            publishSummary(saved)
            send(
                SpeedtestProgress(
                    mode, SpeedtestPhase.DONE, 0.0, saved.pingMs, saved.jitterMs,
                    saved.downloadMbps, saved.uploadMbps, samples.toList(), saved.targetHost, saved
                )
            )
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            send(SpeedtestProgress(mode, SpeedtestPhase.FAILED, samplesMbps = samples.toList(), error = e.message ?: "Speedtest failed"))
        }
    }.flowOn(dispatchers.io)

    private fun publishSummary(record: SpeedtestRecord) {
        val bus = engineBus ?: return
        val cur = bus.networkSummary.value ?: BusNetworkSummary()
        bus.publishNetwork(
            cur.copy(
                lastDownloadMbps = record.downloadMbps,
                lastUploadMbps = record.uploadMbps,
                lastPingMs = record.pingMs.takeIf { it > 0.0 } ?: cur.lastPingMs,
                timestampMs = record.timestampMs
            )
        )
    }

    private suspend fun runWan(
        settings: MapperSettings, samples: MutableList<Double>, emit: suspend (SpeedtestProgress) -> Unit
    ): SpeedtestRecord {
        val (pingUrl, downUrl, upUrl) = SpeedtestParsers.resolveEndpoints(settings.speedtestUrl)
        val targetLabel = runCatching { URL(downUrl).host }.getOrDefault("speed.cloudflare.com")
        val pingSamples = ArrayList<Double>(5)
        repeat(5) {
            httpPingMs(pingUrl)?.let(pingSamples::add)
            val (avg, jit) = SpeedtestParsers.computePingAndJitter(pingSamples)
            emit(SpeedtestProgress(SpeedtestMode.WAN, SpeedtestPhase.PING, 0.0, avg, jit, 0.0, 0.0, samples.toList(), targetLabel))
        }
        val (pingMs, jitterMs) = SpeedtestParsers.computePingAndJitter(pingSamples)
        val downMbps = runMultiStreamTransfer(false, downUrl, 4, WAN_PHASE_MS) { live ->
            appendSample(samples, live)
            emit(SpeedtestProgress(SpeedtestMode.WAN, SpeedtestPhase.DOWNLOAD, live, pingMs, jitterMs, live, 0.0, samples.toList(), targetLabel))
        }
        val upMbps = runMultiStreamTransfer(true, upUrl, 2, WAN_PHASE_MS) { live ->
            appendSample(samples, live)
            emit(SpeedtestProgress(SpeedtestMode.WAN, SpeedtestPhase.UPLOAD, live, pingMs, jitterMs, downMbps, live, samples.toList(), targetLabel))
        }
        return SpeedtestRecord(mode = SpeedtestMode.WAN, downloadMbps = downMbps, uploadMbps = upMbps, pingMs = pingMs, jitterMs = jitterMs, targetHost = targetLabel)
    }

    private suspend fun runMultiStreamTransfer(
        isUpload: Boolean, url: String, streams: Int, maxDurationMs: Long, onTick: suspend (Double) -> Unit
    ): Double = coroutineScope {
        val totalBytes = AtomicLong(0L)
        val t0 = SystemClock.elapsedRealtime()
        val deadline = t0 + maxDurationMs
        val workers = List(streams) {
            launch(dispatchers.io) {
                if (isUpload) uploadLoop(url, deadline, totalBytes) else downloadLoop(url, deadline, totalBytes)
            }
        }
        while (workers.any { it.isActive } && SystemClock.elapsedRealtime() < deadline) {
            delay(250L)
            val elapsedSec = ((SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)) / 1000.0
            onTick((totalBytes.get() * 8.0) / (elapsedSec * 1_000_000.0))
        }
        workers.forEach { it.cancel() }
        val totalSec = ((SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)) / 1000.0
        ((totalBytes.get() * 8.0) / (totalSec * 1_000_000.0)).coerceAtLeast(0.0)
    }

    private fun downloadLoop(url: String, deadlineMs: Long, totalBytes: AtomicLong) {
        val buf = ByteArray(16 * 1024)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000; readTimeout = 4_000; requestMethod = "GET"; useCaches = false
                setRequestProperty("Cache-Control", "no-store")
            }
            conn.inputStream.use { input ->
                while (SystemClock.elapsedRealtime() < deadlineMs) {
                    val n = input.read(buf)
                    if (n < 0) break
                    totalBytes.addAndGet(n.toLong())
                }
            }
        } catch (_: IOException) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun uploadLoop(url: String, deadlineMs: Long, totalBytes: AtomicLong) {
        val payload = ByteArray(32 * 1024)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000; readTimeout = 4_000; requestMethod = "POST"; doOutput = true
                setChunkedStreamingMode(payload.size)
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            conn.outputStream.use { out ->
                while (SystemClock.elapsedRealtime() < deadlineMs) {
                    out.write(payload)
                    totalBytes.addAndGet(payload.size.toLong())
                }
            }
            runCatching { conn.responseCode }
        } catch (_: IOException) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpPingMs(url: String): Double? {
        var conn: HttpURLConnection? = null
        val t0 = SystemClock.elapsedRealtime()
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_500; readTimeout = 2_500; requestMethod = "GET"; useCaches = false
            }
            conn.inputStream.use { it.read() }
            (SystemClock.elapsedRealtime() - t0).toDouble()
        } catch (_: IOException) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun runIperf3(
        settings: MapperSettings, host: String, samples: MutableList<Double>, emit: suspend (SpeedtestProgress) -> Unit
    ): SpeedtestRecord {
        require(NetToolsParsers.isValidHost(host)) { "Hôte iperf3 invalide" }
        val binary = File(appContext.applicationInfo.nativeLibraryDir, "libiperf3_exec.so")
        require(binary.exists()) { "Binaire iperf3 introuvable" }
        val workDir = File(appContext.cacheDir, "iperf3").apply { mkdirs() }
        val dur = settings.iperf3DurationSec.coerceIn(2, 60)
        val streams = settings.iperf3Streams.coerceIn(1, 16)
        val port = settings.iperf3Port.coerceIn(1, 65535)
        val downMbps = runIperfPass(binary, workDir, listOf(binary.absolutePath, "-c", host, "-p", "$port", "-t", "$dur", "-P", "$streams", "-R", "--forceflush")) { live ->
            appendSample(samples, live)
            emit(SpeedtestProgress(SpeedtestMode.IPERF3_LAN, SpeedtestPhase.DOWNLOAD, live, 0.0, 0.0, live, 0.0, samples.toList(), "$host:$port"))
        }
        val upMbps = runIperfPass(binary, workDir, listOf(binary.absolutePath, "-c", host, "-p", "$port", "-t", "$dur", "-P", "$streams", "--forceflush")) { live ->
            appendSample(samples, live)
            emit(SpeedtestProgress(SpeedtestMode.IPERF3_LAN, SpeedtestPhase.UPLOAD, live, 0.0, 0.0, downMbps, live, samples.toList(), "$host:$port"))
        }
        return SpeedtestRecord(mode = SpeedtestMode.IPERF3_LAN, downloadMbps = downMbps, uploadMbps = upMbps, pingMs = 0.0, jitterMs = 0.0, targetHost = "$host:$port")
    }

    private suspend fun runIperfPass(binary: File, workDir: File, cmd: List<String>, onMbps: suspend (Double) -> Unit): Double {
        val process = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true).apply {
            environment()["WIPROBER_IPERF_CLIENT"] = "1"
            environment()["TMPDIR"] = appContext.cacheDir.absolutePath
        }.start()
        val fullOut = StringBuilder()
        try {
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (fullOut.length < 24_000) fullOut.appendLine(line)
                    SpeedtestParsers.parseIperfMbps(line)?.let { onMbps(it) }
                }
            }
            process.waitFor()
            return SpeedtestParsers.parseIperfSummaryMbps(fullOut.toString())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun appendSample(samples: MutableList<Double>, mbps: Double) {
        if (samples.size >= MAX_CHART_SAMPLES) samples.removeAt(0)
        samples.add(mbps.coerceAtLeast(0.0))
    }

    companion object {
        private const val WAN_PHASE_MS = 6_000L
        private const val MAX_CHART_SAMPLES = 48
    }
}
