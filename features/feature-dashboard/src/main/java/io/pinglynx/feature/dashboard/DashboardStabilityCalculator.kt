package io.pinglynx.feature.dashboard

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure JVM calculator deriving Router Stability % from rolling gateway RTT samples,
 * jitter, packet loss, and RSSI variance. Zero heap churn inside the sample loop.
 */
object DashboardStabilityCalculator {
    fun compute(
        pingSamplesMs: List<Double?>,
        rssiSamplesDbm: List<Int>,
        reportedLossPct: Float = 0f
    ): DashboardStabilityState {
        if (pingSamplesMs.isEmpty() && rssiSamplesDbm.isEmpty()) {
            return DashboardStabilityState()
        }

        // Ping RTT mean, jitter (mean abs diff), and observed loss
        var rttSum = 0.0
        var rttCount = 0
        var lostCount = 0
        var prevRtt = Double.NaN
        var jitterSum = 0.0
        var jitterCount = 0
        for (i in pingSamplesMs.indices) {
            val v = pingSamplesMs[i]
            if (v == null || !v.isFinite() || v < 0.0) {
                lostCount++
                prevRtt = Double.NaN
            } else {
                rttSum += v
                rttCount++
                if (prevRtt.isFinite()) {
                    jitterSum += abs(v - prevRtt)
                    jitterCount++
                }
                prevRtt = v
            }
        }
        val avgRtt = if (rttCount > 0) rttSum / rttCount else null
        val jitter = if (jitterCount > 0) jitterSum / jitterCount else null
        val sampleLossPct = if (pingSamplesMs.isNotEmpty()) (lostCount * 100f) / pingSamplesMs.size else 0f
        val lossPct = maxOf(sampleLossPct, reportedLossPct.coerceIn(0f, 100f))

        // RSSI standard deviation
        var rssiStdDev: Double? = null
        if (rssiSamplesDbm.size >= 2) {
            var rSum = 0.0
            for (i in rssiSamplesDbm.indices) rSum += rssiSamplesDbm[i]
            val mean = rSum / rssiSamplesDbm.size
            var varSum = 0.0
            for (i in rssiSamplesDbm.indices) {
                val d = rssiSamplesDbm[i] - mean
                varSum += d * d
            }
            rssiStdDev = sqrt(varSum / rssiSamplesDbm.size)
        }

        // Weighted penalty model anchored at 100%
        var score = 100.0
        score -= (lossPct * 1.4).coerceAtMost(55.0)
        if (avgRtt != null) {
            score -= ((avgRtt - 8.0).coerceAtLeast(0.0) * 0.35).coerceAtMost(20.0)
        }
        if (jitter != null) {
            score -= (jitter * 1.2).coerceAtMost(25.0)
        }
        if (rssiStdDev != null) {
            score -= ((rssiStdDev - 1.5).coerceAtLeast(0.0) * 3.0).coerceAtMost(20.0)
        }

        val pct = score.roundToInt().coerceIn(0, 100)
        val label = when {
            pct >= 88 -> "Excellent"
            pct >= 72 -> "Stable"
            pct >= 50 -> "Variable"
            else -> "Instable"
        }
        return DashboardStabilityState(
            scorePct = pct,
            label = label,
            avgRttMs = avgRtt,
            jitterMs = jitter,
            rssiStdDevDb = rssiStdDev,
            lossPct = lossPct
        )
    }
}
