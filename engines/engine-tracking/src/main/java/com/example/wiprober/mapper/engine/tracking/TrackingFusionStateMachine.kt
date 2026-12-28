package com.example.wiprober.mapper.engine.tracking

import com.example.wiprober.mapper.engine.TrackingMode
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure deterministic, JVM-testable C0-continuous fusion state machine.
 * Demotions (`ARCORE -> NATIVE_VIO -> PDR`) happen immediately; promotions require [recoveryStableTicks] ticks.
 * Every tier switch re-anchors position & yaw offset so output `(xM, yM, yawRad)` never jumps.
 */
class TrackingFusionStateMachine(
    private val recoveryStableTicks: Int = 5,
    private val maxStepJumpM: Double = 3.5
) {
    private var activeSource: TrackingSource = TrackingSource.PDR
    private var worldX = 0.0
    private var worldY = 0.0
    private var worldYaw = 0.0
    private var worldDist = 0.0
    private var lastStepCount = 0
    private val lastRawPose = HashMap<TrackingSource, Pose2D>(4)
    private val yawOffsetRad = HashMap<TrackingSource, Double>(4)
    private var pendingPromoteSource: TrackingSource? = null
    private var promotionStableCount = 0

    fun currentSource(): TrackingSource = activeSource

    fun reset(xM: Double = 0.0, yM: Double = 0.0, yawRad: Double = 0.0): Pose2D {
        worldX = if (xM.isFinite()) xM else 0.0
        worldY = if (yM.isFinite()) yM else 0.0
        worldYaw = normalizeAngleRad(yawRad)
        worldDist = 0.0
        lastStepCount = 0
        activeSource = TrackingSource.PDR
        lastRawPose.clear()
        yawOffsetRad.clear()
        pendingPromoteSource = null
        promotionStableCount = 0
        return Pose2D(worldX, worldY, worldYaw, 0.5f, activeSource)
    }

    fun step(
        mode: TrackingMode,
        arPose: Pose2D,
        arStatus: ProviderStatus,
        vioPose: Pose2D,
        vioStatus: ProviderStatus,
        pdrPose: Pose2D,
        pdrStatus: ProviderStatus,
        gpsFix: GpsLocalFix?,
        gpsMaxAccuracyM: Float,
        nowMs: Long
    ): Pose2D {
        val nextSource = applyHysteresis(
            selectDesiredSource(mode.canonical(), arStatus, vioStatus, gpsFix, gpsMaxAccuracyM, nowMs)
        )
        val raw = when (nextSource) {
            TrackingSource.ARCORE -> arPose
            TrackingSource.NATIVE_VIO -> vioPose
            TrackingSource.PDR -> pdrPose
            TrackingSource.GPS -> Pose2D(
                xM = gpsFix?.xM ?: worldX,
                yM = gpsFix?.yM ?: worldY,
                yawRad = pdrPose.yawRad,
                confidence = gpsFix?.let { (1f - it.accuracyM / 25f).coerceIn(0.4f, 0.9f) } ?: 0.3f,
                source = TrackingSource.GPS,
                stepCount = pdrPose.stepCount,
                timestampMs = gpsFix?.timestampMs ?: nowMs
            )
        }
        if (pdrPose.stepCount > lastStepCount) lastStepCount = pdrPose.stepCount
        if (nextSource != activeSource || nextSource !in lastRawPose) {
            activeSource = nextSource
            lastRawPose[nextSource] = raw
            yawOffsetRad[nextSource] = shortestAngleDeltaRad(raw.yawRad, worldYaw)
            return Pose2D(worldX, worldY, worldYaw, raw.confidence, activeSource, lastStepCount, worldDist, nowMs)
        }
        val prev = lastRawPose[nextSource] ?: raw
        val offset = yawOffsetRad[nextSource] ?: 0.0
        val dxRaw = raw.xM - prev.xM
        val dyRaw = raw.yM - prev.yM
        // CW-from-North heading rotation: x = sin(yaw), y = cos(yaw).
        val cosO = cos(offset)
        val sinO = sin(offset)
        val dxW = dxRaw * cosO + dyRaw * sinO
        val dyW = -dxRaw * sinO + dyRaw * cosO
        val stepDist = hypot(dxW, dyW)
        if (stepDist.isFinite() && stepDist <= maxStepJumpM) {
            worldX += dxW
            worldY += dyW
            worldDist += stepDist
        }
        if (raw.yawRad.isFinite()) worldYaw = normalizeAngleRad(raw.yawRad + offset)
        lastRawPose[nextSource] = raw
        val conf = if (nextSource == TrackingSource.PDR && pdrStatus.health != ProviderHealth.TRACKING) 0.3f else raw.confidence
        return Pose2D(worldX, worldY, worldYaw, conf, activeSource, lastStepCount, worldDist, nowMs)
    }

    private fun selectDesiredSource(
        mode: TrackingMode,
        arStatus: ProviderStatus,
        vioStatus: ProviderStatus,
        gpsFix: GpsLocalFix?,
        gpsMaxAccuracyM: Float,
        nowMs: Long
    ): TrackingSource = when (mode) {
        TrackingMode.AUTO_AR_VIO_PDR -> when {
            arStatus.health == ProviderHealth.TRACKING -> TrackingSource.ARCORE
            vioStatus.health == ProviderHealth.TRACKING -> TrackingSource.NATIVE_VIO
            else -> TrackingSource.PDR
        }
        TrackingMode.NATIVE_VIO -> if (vioStatus.health == ProviderHealth.TRACKING) TrackingSource.NATIVE_VIO else TrackingSource.PDR
        TrackingMode.PDR_ONLY -> TrackingSource.PDR
        TrackingMode.GPS -> if (gpsFix != null && nowMs - gpsFix.timestampMs <= GPS_STALE_MS && gpsFix.accuracyM <= gpsMaxAccuracyM) TrackingSource.GPS else TrackingSource.PDR
        else -> TrackingSource.PDR
    }

    private fun applyHysteresis(desired: TrackingSource): TrackingSource {
        if (desired == activeSource) {
            pendingPromoteSource = null
            promotionStableCount = 0
            return activeSource
        }
        if (tierRank(desired) < tierRank(activeSource)) {
            pendingPromoteSource = null
            promotionStableCount = 0
            return desired
        }
        if (pendingPromoteSource == desired) {
            promotionStableCount++
        } else {
            pendingPromoteSource = desired
            promotionStableCount = 1
        }
        return if (promotionStableCount >= recoveryStableTicks) {
            pendingPromoteSource = null
            promotionStableCount = 0
            desired
        } else {
            activeSource
        }
    }

    private fun tierRank(source: TrackingSource): Int = when (source) {
        TrackingSource.ARCORE -> 3
        TrackingSource.NATIVE_VIO -> 2
        TrackingSource.GPS -> 2
        TrackingSource.PDR -> 1
    }

    private companion object {
        const val GPS_STALE_MS = 10_000L
    }
}
