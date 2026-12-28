package io.pinglynx.feature.analyzer

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.ChannelOverlapCurve

/** Pure JVM projection helpers for Wi-Fi spectrum and RSSI time-series rendering. */
object SpectrumProjection {
    const val MIN_DBM: Float = -100f
    const val MAX_DBM: Float = -30f

    private val TICKS_24 = intArrayOf(1, 3, 6, 9, 11, 14)
    private val TICKS_5 = intArrayOf(36, 48, 64, 100, 116, 132, 149, 165)
    private val TICKS_6 = intArrayOf(5, 37, 69, 101, 133, 165, 197, 229)

    fun freqBoundsMhz(band: RfBand): Pair<Float, Float> = when (band) {
        RfBand.GHZ_2_4, RfBand.UNKNOWN -> 2395f to 2498f
        RfBand.GHZ_5 -> 5160f to 5845f
        RfBand.GHZ_6 -> 5935f to 7115f
    }

    fun channelTicks(band: RfBand): IntArray = when (band) {
        RfBand.GHZ_2_4, RfBand.UNKNOWN -> TICKS_24
        RfBand.GHZ_5 -> TICKS_5
        RfBand.GHZ_6 -> TICKS_6
    }

    fun channelFreqMhz(band: RfBand, channel: Int): Float = when (band) {
        RfBand.GHZ_2_4 -> if (channel == 14) 2484f else (2407 + channel * 5).toFloat()
        RfBand.GHZ_5 -> (5000 + channel * 5).toFloat()
        RfBand.GHZ_6 -> if (channel == 2) 5935f else (5950 + channel * 5).toFloat()
        RfBand.UNKNOWN -> 2412f
    }

    fun projectFreqToX(freqMhz: Float, minFreqMhz: Float, maxFreqMhz: Float, padL: Float, plotW: Float): Float {
        val span = (maxFreqMhz - minFreqMhz).coerceAtLeast(1f)
        return (padL + ((freqMhz - minFreqMhz) / span) * plotW).coerceIn(padL, padL + plotW)
    }

    fun projectDbmToY(dbm: Float, minDbm: Float, maxDbm: Float, padT: Float, plotH: Float): Float {
        val span = (maxDbm - minDbm).coerceAtLeast(1f)
        val clamped = dbm.coerceIn(minDbm, maxDbm)
        return (padT + plotH) - ((clamped - minDbm) / span) * plotH
    }

    fun projectSampleIndexToX(index: Int, count: Int, padL: Float, plotW: Float): Float {
        val denom = (count - 1).coerceAtLeast(1).toFloat()
        return padL + (index / denom) * plotW
    }
}

private val GridColor = Color(0xFF222E3E)
private val PaletteColors: List<Color> = AnalyzerPalette.SERIES_COLORS.map { Color(it) }
private val CurveFillColors: List<Color> = PaletteColors.map { it.copy(alpha = 0.18f) }

/**
 * Pure Compose [Canvas] rendering parabolic Wi-Fi channel overlap curves for 2.4 / 5 / 6 GHz.
 * Reuses memorized [Path] and [Paint] instances with zero per-frame allocations.
 */
@Composable
fun SpectrumChannelCanvas(
    band: RfBand,
    curves: List<ChannelOverlapCurve>,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current.density
    val filteredCurves = remember(band, curves) { curves.filter { it.band == band } }
    val (minFreqMhz, maxFreqMhz) = remember(band) { SpectrumProjection.freqBoundsMhz(band) }
    val ticks = remember(band) { SpectrumProjection.channelTicks(band) }
    val curvePath = remember { Path() }
    val strokeStyle = remember(density) { Stroke(width = 2f * density) }
    val axisPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF94A3B8.toInt()
            textSize = 10f * density
        }
    }
    val labelPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE2E8F0.toInt()
            textSize = 10f * density
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
    }
    val emptyPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF64748B.toInt()
            textSize = 12f * density
            textAlign = Paint.Align.CENTER
        }
    }
    val padL = with(LocalDensity.current) { 34.dp.toPx() }
    val padR = with(LocalDensity.current) { 12.dp.toPx() }
    val padT = with(LocalDensity.current) { 16.dp.toPx() }
    val padB = with(LocalDensity.current) { 22.dp.toPx() }

    Canvas(modifier = modifier) {
        val plotW = (size.width - padL - padR).coerceAtLeast(1f)
        val plotH = (size.height - padT - padB).coerceAtLeast(1f)
        val baseY = padT + plotH

        // Horizontal dBm grid
        axisPaint.textAlign = Paint.Align.RIGHT
        var dbm = -90
        while (dbm <= -30) {
            val y = SpectrumProjection.projectDbmToY(dbm.toFloat(), SpectrumProjection.MIN_DBM, SpectrumProjection.MAX_DBM, padT, plotH)
            drawLine(color = GridColor, start = Offset(padL, y), end = Offset(padL + plotW, y), strokeWidth = density)
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(dbm.toString(), padL - 5f * density, y + 3.5f * density, axisPaint)
            }
            dbm += 20
        }
        drawLine(color = GridColor, start = Offset(padL, baseY), end = Offset(padL + plotW, baseY), strokeWidth = density)

        // Channel ticks on X axis
        axisPaint.textAlign = Paint.Align.CENTER
        for (i in ticks.indices) {
            val ch = ticks[i]
            val f = SpectrumProjection.channelFreqMhz(band, ch)
            val x = SpectrumProjection.projectFreqToX(f, minFreqMhz, maxFreqMhz, padL, plotW)
            drawLine(color = GridColor, start = Offset(x, padT), end = Offset(x, baseY), strokeWidth = density)
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(ch.toString(), x, size.height - 5f * density, axisPaint)
            }
        }

        if (filteredCurves.isEmpty()) {
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(
                    "Aucun AP détecté sur cette bande",
                    padL + plotW * 0.5f,
                    padT + plotH * 0.5f,
                    emptyPaint
                )
            }
            return@Canvas
        }

        for (i in filteredCurves.indices) {
            val curve = filteredCurves[i]
            val xStart = SpectrumProjection.projectFreqToX(curve.startFreqMhz, minFreqMhz, maxFreqMhz, padL, plotW)
            val xEnd = SpectrumProjection.projectFreqToX(curve.endFreqMhz, minFreqMhz, maxFreqMhz, padL, plotW)
            if (xEnd <= xStart + 1f) continue
            val xMid = (xStart + xEnd) * 0.5f
            val peakY = SpectrumProjection.projectDbmToY(
                curve.rssiDbm.toFloat(),
                SpectrumProjection.MIN_DBM,
                SpectrumProjection.MAX_DBM,
                padT,
                plotH
            )
            val controlY = (peakY - (baseY - peakY) * 0.85f).coerceAtLeast(padT - plotH * 0.25f)
            val colorIdx = i % PaletteColors.size

            curvePath.reset()
            curvePath.moveTo(xStart, baseY)
            curvePath.quadraticTo(xMid, controlY, xEnd, baseY)

            drawPath(path = curvePath, color = CurveFillColors[colorIdx], style = Fill)
            drawPath(path = curvePath, color = PaletteColors[colorIdx], style = strokeStyle)

            if (i < 8) {
                val rawLabel = curve.ssid.ifEmpty { curve.bssid }
                val shortLabel = if (rawLabel.length > 10) rawLabel.substring(0, 10) else rawLabel
                val labelY = (peakY - 4f * density).coerceAtLeast(padT + 8f * density)
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(shortLabel, xMid, labelY, labelPaint)
                }
            }
        }
    }
}

/**
 * Pure Compose [Canvas] rendering multi-BSSID RSSI time-series history.
 * Consumes [RssiSeriesEntry.samplesDbm] (`List<Float>`) and [RssiSeriesEntry.colorArgb].
 */
@Composable
fun RssiTimeSeriesCanvas(
    series: List<RssiSeriesEntry>,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current.density
    val seriesPath = remember { Path() }
    val lineStyle = remember(density) { Stroke(width = 2f * density, join = StrokeJoin.Round) }
    val axisPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF94A3B8.toInt()
            textSize = 10f * density
            textAlign = Paint.Align.RIGHT
        }
    }
    val legendPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFCBD5E1.toInt()
            textSize = 9.5f * density
        }
    }
    val padL = with(LocalDensity.current) { 34.dp.toPx() }
    val padR = with(LocalDensity.current) { 10.dp.toPx() }
    val padT = with(LocalDensity.current) { 12.dp.toPx() }
    val padB = with(LocalDensity.current) { 22.dp.toPx() }

    Canvas(modifier = modifier) {
        val plotW = (size.width - padL - padR).coerceAtLeast(1f)
        val plotH = (size.height - padT - padB).coerceAtLeast(1f)

        var dbm = -90
        while (dbm <= -30) {
            val y = SpectrumProjection.projectDbmToY(dbm.toFloat(), SpectrumProjection.MIN_DBM, SpectrumProjection.MAX_DBM, padT, plotH)
            drawLine(color = GridColor, start = Offset(padL, y), end = Offset(padL + plotW, y), strokeWidth = density)
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(dbm.toString(), padL - 5f * density, y + 3.5f * density, axisPaint)
            }
            dbm += 20
        }

        var legendX = padL
        for (i in series.indices) {
            val entry = series[i]
            val pts = entry.samplesDbm
            if (pts.isEmpty()) continue
            val lineColor = Color(entry.colorArgb)

            seriesPath.reset()
            var started = false
            for (j in pts.indices) {
                val sample = pts[j]
                if (!sample.isFinite()) {
                    started = false
                    continue
                }
                val x = SpectrumProjection.projectSampleIndexToX(j, pts.size, padL, plotW)
                val y = SpectrumProjection.projectDbmToY(sample, SpectrumProjection.MIN_DBM, SpectrumProjection.MAX_DBM, padT, plotH)
                if (!started) {
                    seriesPath.moveTo(x, y)
                    started = true
                } else {
                    seriesPath.lineTo(x, y)
                }
            }
            drawPath(path = seriesPath, color = lineColor, style = lineStyle)

            if (i < 4 && legendX < size.width - 70f * density) {
                val ly = size.height - 6f * density
                drawCircle(color = lineColor, radius = 3f * density, center = Offset(legendX + 4f * density, ly - 3f * density))
                val shortName = if (entry.label.length > 10) entry.label.substring(0, 10) else entry.label
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(shortName, legendX + 10f * density, ly, legendPaint)
                }
                legendX += 78f * density
            }
        }
    }
}
