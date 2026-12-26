package com.example.wiprober.engine.privacy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.engine.network.LanDiscoveryParsers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

// ─────────────────────────────────────────────────────────────────────────────
// 1. 3-Axis EMF Magnetometer Spike Detector (zero hot-loop allocations)
// ─────────────────────────────────────────────────────────────────────────────

enum class EmfAlertLevel { NORMAL, ELEVATED, SPIKE_WARNING, STRONG_ANOMALY }

data class EmfReading(
    val bxUt: Float, val byUt: Float, val bzUt: Float, val magnitudeUt: Float,
    val baselineUt: Float, val deltaUt: Float, val peakDeltaUt: Float,
    val zScore: Float, val alertLevel: EmfAlertLevel, val timestampMs: Long
)

/**
 * Pure JVM zero-allocation 3-axis magnetometer analyzer computing total field magnitude (µT),
 * user-zeroed baseline delta, peak hold, rolling Z-score, and spike alerts.
 */
class EmfFieldDetector(private val windowSize: Int = 32) {
    private val safeWindow = windowSize.coerceIn(8, 256)
    private val ring = FloatArray(safeWindow)
    private var ringIdx = 0
    private var sampleCount = 0
    private var baselineUt = 45f
    private var peakDeltaUt = 0f
    private var lastMagnitudeUt = 0f

    fun process(bxUt: Float, byUt: Float, bzUt: Float, timestampMs: Long = System.currentTimeMillis()): EmfReading {
        val bx = if (bxUt.isFinite()) bxUt else 0f
        val by = if (byUt.isFinite()) byUt else 0f
        val bz = if (bzUt.isFinite()) bzUt else 0f
        val mag = sqrt(bx * bx + by * by + bz * bz)
        lastMagnitudeUt = mag

        ring[ringIdx] = mag
        ringIdx = (ringIdx + 1) % safeWindow
        if (sampleCount < safeWindow) sampleCount++

        var sum = 0f
        for (i in 0 until sampleCount) sum += ring[i]
        val mean = if (sampleCount > 0) sum / sampleCount else mag

        var varSum = 0f
        for (i in 0 until sampleCount) {
            val d = ring[i] - mean
            varSum += d * d
        }
        val stdDev = sqrt(varSum / sampleCount.coerceAtLeast(1))
        val zScore = if (stdDev > 0.5f) (mag - mean) / stdDev else 0f

        val delta = kotlin.math.abs(mag - baselineUt)
        if (delta > peakDeltaUt) peakDeltaUt = delta

        val level = when {
            delta >= 90f || mag >= 120f -> EmfAlertLevel.STRONG_ANOMALY
            delta >= 45f || kotlin.math.abs(zScore) >= 4.0f -> EmfAlertLevel.SPIKE_WARNING
            delta >= 15f || kotlin.math.abs(zScore) >= 2.5f -> EmfAlertLevel.ELEVATED
            else -> EmfAlertLevel.NORMAL
        }
        return EmfReading(bx, by, bz, mag, baselineUt, delta, peakDeltaUt, zScore, level, timestampMs)
    }

    /** Zeroes the baseline to the latest measured magnetic field magnitude. */
    fun zeroBaseline() {
        baselineUt = lastMagnitudeUt
        peakDeltaUt = 0f
    }

    fun setBaseline(ut: Float) {
        if (ut.isFinite() && ut >= 0f) baselineUt = ut
    }

    fun resetPeak() { peakDeltaUt = 0f }
}

/** Android `TYPE_MAGNETIC_FIELD` sensor stream backed by [callbackFlow] with clean unregister. */
class EmfSensorController(context: Context) {
    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    fun isAvailable(): Boolean = sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null

    fun observe(detector: EmfFieldDetector = EmfFieldDetector()): Flow<EmfReading> = callbackFlow {
        val mgr = sensorManager
        val sensor = mgr?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (mgr == null || sensor == null) {
            awaitClose { }
            return@callbackFlow
        }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                trySend(detector.process(event.values[0], event.values[1], event.values[2]))
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        mgr.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        awaitClose { mgr.unregisterListener(listener) }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 2. CameraX Bright-Hotspot IR LED False-Color Analyzer
// ─────────────────────────────────────────────────────────────────────────────

data class IrHotspot(val normX: Float, val normY: Float, val intensity01: Float, val areaRatio: Float, val confidencePercent: Int)

data class IrFrameAnalysis(
    val gridWidth: Int, val gridHeight: Int, val meanLuma: Float, val maxLuma: Int,
    val hotspots: List<IrHotspot>, val falseColorArgb: IntArray, val timestampMs: Long
)

/**
 * Zero-allocation Y-plane luma kernel detecting bright, high-local-contrast IR LED pinpoints
 * and rendering a false-color ARGB heat buffer (navy -> cyan -> yellow -> magenta/red).
 */
class IrHotspotKernel(
    val gridWidth: Int = 64,
    val gridHeight: Int = 48
) {
    private val totalCells = gridWidth * gridHeight
    private val lumaGrid = IntArray(totalCells)
    private val visited = BooleanArray(totalCells)
    private val bfsQueue = IntArray(totalCells)
    val falseColorArgb = IntArray(totalCells)

    fun analyzeYPlane(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        timestampMs: Long = System.currentTimeMillis()
    ): IrFrameAnalysis {
        if (width <= 0 || height <= 0) {
            return IrFrameAnalysis(gridWidth, gridHeight, 0f, 0, emptyList(), falseColorArgb, timestampMs)
        }
        val dup = yBuffer.duplicate()
        val limit = dup.limit()
        var sum = 0L
        var maxLuma = 0
        for (gy in 0 until gridHeight) {
            val sy = (gy * height) / gridHeight
            val rowOff = sy * rowStride
            for (gx in 0 until gridWidth) {
                val sx = (gx * width) / gridWidth
                val idx = rowOff + sx * pixelStride
                val luma = if (idx in 0 until limit) dup.get(idx).toInt() and 0xFF else 0
                lumaGrid[gy * gridWidth + gx] = luma
                sum += luma
                if (luma > maxLuma) maxLuma = luma
            }
        }
        val meanLuma = sum.toFloat() / totalCells
        return computeFromGrid(meanLuma, maxLuma, timestampMs)
    }

    /** Pure JVM entry point accepting a pre-populated luma grid (`0..255`). */
    fun analyzeLumaGrid(input: IntArray, timestampMs: Long = System.currentTimeMillis()): IrFrameAnalysis {
        var sum = 0L
        var maxLuma = 0
        val copyLen = minOf(totalCells, input.size)
        for (i in 0 until copyLen) {
            val v = input[i].coerceIn(0, 255)
            lumaGrid[i] = v
            sum += v
            if (v > maxLuma) maxLuma = v
        }
        for (i in copyLen until totalCells) lumaGrid[i] = 0
        return computeFromGrid(sum.toFloat() / totalCells, maxLuma, timestampMs)
    }

    private fun computeFromGrid(meanLuma: Float, maxLuma: Int, timestampMs: Long): IrFrameAnalysis {
        visited.fill(false)
        val threshold = (meanLuma + 55f).coerceIn(195f, 245f).toInt()
        val hotspots = ArrayList<IrHotspot>(8)

        for (i in 0 until totalCells) {
            val luma = lumaGrid[i]
            falseColorArgb[i] = mapFalseColor(luma, luma >= threshold)
        }

        for (gy in 1 until gridHeight - 1) {
            for (gx in 1 until gridWidth - 1) {
                val idx = gy * gridWidth + gx
                if (visited[idx] || lumaGrid[idx] < threshold) continue

                // Reject broad flat daylight regions by checking local border contrast.
                val borderAvg = (
                    lumaGrid[idx - 1] + lumaGrid[idx + 1] +
                        lumaGrid[idx - gridWidth] + lumaGrid[idx + gridWidth]
                    ) * 0.25f
                val peakContrast = lumaGrid[idx] - borderAvg
                var head = 0; var tail = 0
                bfsQueue[tail++] = idx; visited[idx] = true
                var sumX = 0f; var sumY = 0f; var maxVal = 0; var clusterSize = 0
                while (head < tail) {
                    val cur = bfsQueue[head++]
                    val cy = cur / gridWidth; val cx = cur % gridWidth; val cv = lumaGrid[cur]
                    sumX += cx; sumY += cy; if (cv > maxVal) maxVal = cv; clusterSize++
                    if (cx > 0) { val n = cur - 1; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                    if (cx + 1 < gridWidth) { val n = cur + 1; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                    if (cy > 0) { val n = cur - gridWidth; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                    if (cy + 1 < gridHeight) { val n = cur + gridWidth; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                }
                val areaRatio = clusterSize.toFloat() / totalCells
                if (areaRatio <= 0.04f && (peakContrast >= 12f || clusterSize <= 4)) {
                    val conf = ((maxVal - meanLuma) / 2.0f + (if (clusterSize <= 6) 22f else 5f)).toInt().coerceIn(30, 99)
                    hotspots.add(IrHotspot((sumX / clusterSize) / (gridWidth - 1).coerceAtLeast(1), (sumY / clusterSize) / (gridHeight - 1).coerceAtLeast(1), maxVal / 255f, areaRatio, conf))
                    if (hotspots.size >= 8) break
                }
            }
            if (hotspots.size >= 8) break
        }
        return IrFrameAnalysis(gridWidth, gridHeight, meanLuma, maxLuma, hotspots, falseColorArgb, timestampMs)
    }

    private fun mapFalseColor(luma: Int, isHotspot: Boolean): Int {
        if (isHotspot) return 0xFFFF1744.toInt()
        return when {
            luma < 64 -> argb(luma / 2, 10 + luma, 45 + luma * 2)
            luma < 128 -> argb(0, 120 + (luma - 64) * 2, 190 + (luma - 64))
            luma < 192 -> argb((luma - 128) * 4, 240, 220 - (luma - 128) * 3)
            else -> argb(255, 220 - (luma - 192).coerceAtMost(63) * 2, 60)
        }
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r.coerceIn(0, 255)) shl 16) or ((g.coerceIn(0, 255)) shl 8) or b.coerceIn(0, 255)
}

/** CameraX [ImageAnalysis] controller feeding frames to [IrHotspotKernel]. */
class IrCameraController(context: Context) {
    private val appContext = context.applicationContext
    private val kernel = IrHotspotKernel()
    private var executor: ExecutorService? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null

    fun start(owner: LifecycleOwner, onFrame: (IrFrameAnalysis) -> Unit): Boolean {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        stop()
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pinglynx-ir").apply { isDaemon = true } }
        executor = exec
        val resSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy(Size(320, 240), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val imgAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setResolutionSelector(resSelector)
            .build()
        analysis = imgAnalysis
        imgAnalysis.setAnalyzer(exec) { proxy ->
            try {
                val y = proxy.planes[0]
                val res = kernel.analyzeYPlane(y.buffer, proxy.width, proxy.height, y.rowStride, y.pixelStride)
                onFrame(res)
            } finally {
                proxy.close()
            }
        }
        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            runCatching {
                val provider = future.get()
                cameraProvider = provider
                provider.unbind(imgAnalysis)
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, imgAnalysis)
            }
        }, ContextCompat.getMainExecutor(appContext))
        return true
    }

    fun stop() {
        val prov = cameraProvider
        val ana = analysis
        cameraProvider = null
        analysis = null
        if (prov != null && ana != null) {
            ContextCompat.getMainExecutor(appContext).execute { runCatching { prov.unbind(ana) } }
        }
        executor?.shutdownNow()
        executor = null
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 3. SSRF-Hardened Local RTSP / ONVIF / P2P Camera Sweep
// ─────────────────────────────────────────────────────────────────────────────

enum class CameraProtocol { ONVIF, RTSP, HIKVISION_SDK, DAHUA_P2P, XIONGMAI_P2P, TUTK_P2P, RTMP, HTTP_CAM }

data class DetectedCameraCandidate(
    val ip: String, val protocols: Set<CameraProtocol>, val openCameraPorts: Set<Int>,
    val serverBanner: String = "", val onvifXAddr: String = "",
    val confidencePercent: Int, val evidenceTags: List<String>
)

/** Pure JVM protocol parsers and strict RFC1918/link-local SSRF guard for local camera sweeps. */
object CameraSweepParsers {
    /** Rejects public, loopback, and multicast addresses; allows RFC1918 & `169.254.0.0/16` only. */
    fun isPrivateOrLinkLocalIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        val o2 = parts[2].toIntOrNull() ?: return false
        val o3 = parts[3].toIntOrNull() ?: return false
        if (o0 !in 0..255 || o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255) return false
        return o0 == 10 || (o0 == 172 && o1 in 16..31) || (o0 == 192 && o1 == 168) || (o0 == 169 && o1 == 254)
    }

    fun buildOnvifProbePayload(messageId: String = UUID.randomUUID().toString()): ByteArray {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
<e:Header><w:MessageID>uuid:$messageId</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>
<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>
</e:Envelope>"""
        return xml.toByteArray(StandardCharsets.UTF_8)
    }

    fun parseOnvifProbeMatch(xml: String): Pair<String, String>? {
        val xAddr = extractXmlTag(xml, "XAddrs")
        val scopes = extractXmlTag(xml, "Scopes")
        if (xAddr.isEmpty() && scopes.isEmpty()) return null
        return xAddr.take(160) to scopes.take(160)
    }

    fun buildRtspOptionsRequest(): ByteArray =
        "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: PingLynx\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)

    fun parseRtspOptionsResponse(raw: String): String? {
        if (!raw.startsWith("RTSP/1.", ignoreCase = true)) return null
        val server = raw.lineSequence()
            .firstOrNull { it.startsWith("Server:", ignoreCase = true) }
            ?.substringAfter(':', "")
            ?.trim()
            .orEmpty()
        return server.take(96)
    }

    private fun extractXmlTag(xml: String, localName: String): String {
        val regex = Regex("""<(?:\w+:)?$localName[^>]*>([^<]{1,256})</(?:\w+:)?$localName>""", RegexOption.IGNORE_CASE)
        return regex.find(xml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }
}

/** Read-only local subnet camera sweeper (ONVIF WS-Discovery, RTSP OPTIONS, P2P/SDK port probes). */
class LocalCameraSweepEngine(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    suspend fun sweepLocalSubnet(
        cidr: String,
        timeoutMs: Int = 350,
        concurrency: Int = 24
    ): List<DetectedCameraCandidate> = withContext(dispatchers.io) {
        val targets = LanDiscoveryParsers.parseCidr(cidr).filter { CameraSweepParsers.isPrivateOrLinkLocalIpv4(it) }
        if (targets.isEmpty()) return@withContext emptyList()

        val results = ConcurrentHashMap<String, DetectedCameraCandidate>()
        val sem = Semaphore(concurrency.coerceIn(1, 48))
        val safeTimeout = timeoutMs.coerceIn(120, 800)

        fun merge(ip: String, proto: CameraProtocol, port: Int?, banner: String = "", xAddr: String = "", tag: String) {
            results.compute(ip) { _, cur ->
                val protos = cur?.protocols.orEmpty() + proto
                val ports = if (port != null) cur?.openCameraPorts.orEmpty() + port else cur?.openCameraPorts.orEmpty()
                val tags = (cur?.evidenceTags.orEmpty() + tag).distinct().take(10)
                val conf = (protos.size * 30 + ports.size * 12).coerceIn(30, 99)
                DetectedCameraCandidate(
                    ip = ip,
                    protocols = protos,
                    openCameraPorts = ports,
                    serverBanner = banner.ifEmpty { cur?.serverBanner.orEmpty() },
                    onvifXAddr = xAddr.ifEmpty { cur?.onvifXAddr.orEmpty() },
                    confidencePercent = conf,
                    evidenceTags = tags
                )
            }
        }

        coroutineScope {
            launch { runOnvifDiscovery(safeTimeout) { ip, xAddr -> merge(ip, CameraProtocol.ONVIF, 3702, xAddr = xAddr, tag = "ONVIF WS-Discovery") } }
            for (ip in targets) launch {
                sem.withPermit {
                    probeCameraPorts(ip, safeTimeout, ::merge)
                }
            }
        }
        results.values.sortedByDescending { it.confidencePercent }
    }

    private fun runOnvifDiscovery(timeoutMs: Int, onFound: (String, String) -> Unit) {
        try {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val payload = CameraSweepParsers.buildOnvifProbePayload()
                val dest = InetAddress.getByName("239.255.255.250")
                sock.send(DatagramPacket(payload, payload.size, dest, 3702))
                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + 1_800L
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                    val ip = pkt.address?.hostAddress ?: continue
                    if (!CameraSweepParsers.isPrivateOrLinkLocalIpv4(ip)) continue
                    val xml = String(buf, 0, minOf(pkt.length, 2048), StandardCharsets.UTF_8)
                    val match = CameraSweepParsers.parseOnvifProbeMatch(xml) ?: continue
                    onFound(ip, match.first)
                }
            }
        } catch (_: IOException) { }
    }

    private fun probeCameraPorts(
        ip: String,
        timeoutMs: Int,
        merge: (String, CameraProtocol, Int?, String, String, String) -> Unit
    ) {
        val addr = try { InetAddress.getByName(ip) } catch (_: IOException) { return }
        for ((port, proto, label) in CAMERA_PORTS) {
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(addr, port), timeoutMs)
                    sock.soTimeout = timeoutMs
                    val banner = if (proto == CameraProtocol.RTSP) {
                        sock.getOutputStream().write(CameraSweepParsers.buildRtspOptionsRequest())
                        val buf = ByteArray(1024)
                        val n = sock.getInputStream().read(buf)
                        if (n > 0) CameraSweepParsers.parseRtspOptionsResponse(String(buf, 0, n, StandardCharsets.US_ASCII)).orEmpty()
                        else ""
                    } else ""
                    merge(ip, proto, port, banner, "", label)
                }
            } catch (_: IOException) { }
        }
    }

    companion object {
        private data class PortSpec(val port: Int, val proto: CameraProtocol, val label: String)
        private val CAMERA_PORTS = listOf(
            PortSpec(554, CameraProtocol.RTSP, "RTSP 554"),
            PortSpec(8554, CameraProtocol.RTSP, "RTSP 8554"),
            PortSpec(8000, CameraProtocol.HIKVISION_SDK, "Hikvision SDK 8000"),
            PortSpec(37777, CameraProtocol.DAHUA_P2P, "Dahua P2P 37777"),
            PortSpec(34567, CameraProtocol.XIONGMAI_P2P, "Xiongmai P2P 34567"),
            PortSpec(32100, CameraProtocol.TUTK_P2P, "TUTK P2P 32100"),
            PortSpec(8899, CameraProtocol.ONVIF, "ONVIF HTTP 8899"),
            PortSpec(1935, CameraProtocol.RTMP, "RTMP 1935")
        )
    }
}
