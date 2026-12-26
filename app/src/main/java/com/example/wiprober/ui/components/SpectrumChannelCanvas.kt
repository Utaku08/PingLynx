package com.example.wiprober.ui.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.ChannelOverlapCurve

/** Immutable ring-backed RSSI history series for one tracked BSSID. */
data class RssiSeriesEntry(
    val bssid: String,
    val label: String,
    val color: Int,
    val samplesDbm: FloatArray
)

/**
 * 60-FPS Android [View]/[Canvas] rendering parabolic Wi-Fi channel overlap curves for
 * 2.4 GHz (ch 1–14), 5 GHz (ch 36–165), and 6 GHz with zero per-frame allocations.
 */
class SpectrumChannelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 46, 62); strokeWidth = density; style = Paint.Style.STROKE
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(148, 163, 184); textSize = 10f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(226, 232, 240); textSize = 10f * density; textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(100, 116, 139); textSize = 12f * density; textAlign = Paint.Align.CENTER
    }
    private val curvePath = Path()
    private val palette = intArrayOf(
        Color.rgb(34, 211, 238), Color.rgb(52, 211, 153), Color.rgb(251, 191, 36),
        Color.rgb(244, 114, 182), Color.rgb(129, 140, 248), Color.rgb(251, 146, 60),
        Color.rgb(163, 230, 53), Color.rgb(248, 113, 113)
    )
    private val ticks24 = intArrayOf(1, 3, 6, 9, 11, 14)
    private val ticks5 = intArrayOf(36, 48, 64, 100, 116, 132, 149, 165)
    private val ticks6 = intArrayOf(5, 37, 69, 101, 133, 165, 197, 229)

    private var activeBand: RfBand = RfBand.GHZ_2_4
    private var curves: List<ChannelOverlapCurve> = emptyList()
    private var minFreqMhz = 2395f
    private var maxFreqMhz = 2500f
    private val minDbm = -100f
    private val maxDbm = -30f

    fun submit(band: RfBand, allCurves: List<ChannelOverlapCurve>) {
        activeBand = band
        when (band) {
            RfBand.GHZ_2_4 -> { minFreqMhz = 2395f; maxFreqMhz = 2498f }
            RfBand.GHZ_5 -> { minFreqMhz = 5160f; maxFreqMhz = 5845f }
            RfBand.GHZ_6 -> { minFreqMhz = 5935f; maxFreqMhz = 7115f }
            RfBand.UNKNOWN -> { minFreqMhz = 2395f; maxFreqMhz = 2498f }
        }
        curves = allCurves.filter { it.band == band }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padL = 34f * density; val padR = 12f * density
        val padT = 16f * density; val padB = 22f * density
        val plotW = (width - padL - padR).coerceAtLeast(1f)
        val plotH = (height - padT - padB).coerceAtLeast(1f)
        val baseY = padT + plotH
        val freqSpan = (maxFreqMhz - minFreqMhz).coerceAtLeast(1f)
        val dbmSpan = maxDbm - minDbm

        // Horizontal dBm grid
        axisPaint.textAlign = Paint.Align.RIGHT
        var dbm = -90
        while (dbm <= -30) {
            val y = baseY - ((dbm - minDbm) / dbmSpan) * plotH
            canvas.drawLine(padL, y, padL + plotW, y, gridPaint)
            canvas.drawText(dbm.toString(), padL - 5f * density, y + 3.5f * density, axisPaint)
            dbm += 20
        }
        canvas.drawLine(padL, baseY, padL + plotW, baseY, gridPaint)

        // Channel ticks on X axis
        axisPaint.textAlign = Paint.Align.CENTER
        val ticks = when (activeBand) {
            RfBand.GHZ_2_4 -> ticks24; RfBand.GHZ_5 -> ticks5; RfBand.GHZ_6 -> ticks6; RfBand.UNKNOWN -> ticks24
        }
        for (i in ticks.indices) {
            val ch = ticks[i]
            val f = channelFreqMhz(activeBand, ch)
            val x = padL + ((f - minFreqMhz) / freqSpan) * plotW
            if (x in padL..(padL + plotW)) {
                canvas.drawLine(x, padT, x, baseY, gridPaint)
                canvas.drawText(ch.toString(), x, height - 5f * density, axisPaint)
            }
        }

        if (curves.isEmpty()) {
            canvas.drawText("Aucun AP détecté sur cette bande", padL + plotW * 0.5f, padT + plotH * 0.5f, emptyPaint)
            return
        }

        // Parabolic channel overlap curves (zero per-frame Path/Paint allocations)
        for (i in curves.indices) {
            val c = curves[i]
            val xStart = (padL + ((c.startFreqMhz - minFreqMhz) / freqSpan) * plotW).coerceIn(padL, padL + plotW)
            val xEnd = (padL + ((c.endFreqMhz - minFreqMhz) / freqSpan) * plotW).coerceIn(padL, padL + plotW)
            if (xEnd <= xStart + 1f) continue
            val xMid = (xStart + xEnd) * 0.5f
            val peakY = baseY - ((c.rssiDbm.toFloat().coerceIn(minDbm, maxDbm) - minDbm) / dbmSpan) * plotH
            val controlY = peakY - (baseY - peakY) * 0.85f
            val baseColor = palette[i % palette.size]

            curvePath.reset()
            curvePath.moveTo(xStart, baseY)
            curvePath.quadTo(xMid, controlY.coerceAtLeast(padT - plotH * 0.25f), xEnd, baseY)
            fillPaint.color = Color.argb(46, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            canvas.drawPath(curvePath, fillPaint)

            strokePaint.color = baseColor
            canvas.drawPath(curvePath, strokePaint)

            val label = c.ssid.ifEmpty { c.bssid }
            val shortLabel = if (label.length > 10) label.substring(0, 10) else label
            if (i < 8) canvas.drawText(shortLabel, xMid, (peakY - 4f * density).coerceAtLeast(padT + 8f * density), labelPaint)
        }
    }

    private fun channelFreqMhz(band: RfBand, ch: Int): Float = when (band) {
        RfBand.GHZ_2_4 -> if (ch == 14) 2484f else (2407 + ch * 5).toFloat()
        RfBand.GHZ_5 -> (5000 + ch * 5).toFloat()
        RfBand.GHZ_6 -> if (ch == 2) 5935f else (5950 + ch * 5).toFloat()
        RfBand.UNKNOWN -> 2412f
    }
}

/**
 * Real-time multi-BSSID RSSI time-series [View]/[Canvas] with zero per-frame allocations.
 */
class RssiTimeSeriesView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 46, 62); strokeWidth = density; style = Paint.Style.STROKE
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(148, 163, 184); textSize = 10f * density; textAlign = Paint.Align.RIGHT
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * density; strokeJoin = Paint.Join.ROUND
    }
    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(203, 213, 225); textSize = 9.5f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val minDbm = -100f
    private val maxDbm = -30f
    private var series: List<RssiSeriesEntry> = emptyList()

    fun submit(entries: List<RssiSeriesEntry>) {
        series = entries
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padL = 34f * density; val padR = 10f * density
        val padT = 12f * density; val padB = 22f * density
        val plotW = (width - padL - padR).coerceAtLeast(1f)
        val plotH = (height - padT - padB).coerceAtLeast(1f)
        val baseY = padT + plotH
        val span = maxDbm - minDbm

        var dbm = -90
        while (dbm <= -30) {
            val y = baseY - ((dbm - minDbm) / span) * plotH
            canvas.drawLine(padL, y, padL + plotW, y, gridPaint)
            canvas.drawText(dbm.toString(), padL - 5f * density, y + 3.5f * density, axisPaint)
            dbm += 20
        }

        var legendX = padL
        for (i in series.indices) {
            val entry = series[i]
            val pts = entry.samplesDbm
            if (pts.isEmpty()) continue
            linePaint.color = entry.color
            dotPaint.color = entry.color
            path.reset()
            var started = false
            val denom = (pts.size - 1).coerceAtLeast(1).toFloat()
            for (j in pts.indices) {
                val v = pts[j]
                if (!v.isFinite()) { started = false; continue }
                val x = padL + (j / denom) * plotW
                val y = baseY - ((v.coerceIn(minDbm, maxDbm) - minDbm) / span) * plotH
                if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
            }
            canvas.drawPath(path, linePaint)

            if (i < 4 && legendX < width - 70f * density) {
                val ly = height - 6f * density
                canvas.drawCircle(legendX + 4f * density, ly - 3f * density, 3f * density, dotPaint)
                val shortName = if (entry.label.length > 10) entry.label.substring(0, 10) else entry.label
                canvas.drawText(shortName, legendX + 10f * density, ly, legendPaint)
                legendX += 78f * density
            }
        }
    }
}
