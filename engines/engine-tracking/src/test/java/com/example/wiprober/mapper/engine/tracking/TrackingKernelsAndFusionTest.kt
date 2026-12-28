package com.example.wiprober.mapper.engine.tracking

import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.TrackingMode
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for [TrackingFusionStateMachine], [OpticalFlowKernel], and [PdrReducer]. */
class TrackingKernelsAndFusionTest {

    @Test
    fun fallbackArCoreToVioToPdrPreservesContinuousCoordinatesWithZeroJump() {
        val sm = TrackingFusionStateMachine(recoveryStableTicks = 5, maxStepJumpM = 3.5)
        sm.reset(xM = 1.0, yM = 2.0, yawRad = 0.0)

        val arOk = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.TRACKING)
        val vioOk = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.TRACKING)
        val pdrOk = ProviderStatus(TrackingSource.PDR, ProviderHealth.TRACKING)
        val lost = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.ARCORE_TRACKING_LOST)
        val vioLowLight = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.LOW_LIGHT, TrackingFallbackReason.VIO_LOW_LIGHT)

        val pdr0 = Pose2D(xM = 10.0, yM = 20.0, yawRad = 0.3, source = TrackingSource.PDR, stepCount = 0)
        val ar0 = Pose2D(xM = 0.0, yM = 0.0, yawRad = 0.0, confidence = 0.95f, source = TrackingSource.ARCORE)
        val vio0 = Pose2D(xM = 50.0, yM = -30.0, yawRad = 1.2, confidence = 0.8f, source = TrackingSource.NATIVE_VIO)

        var fused = pdr0
        for (t in 1..5) {
            fused = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar0, arOk, vio0, vioOk, pdr0, pdrOk, null, 8f, t * 66L)
        }
        assertEquals(TrackingSource.ARCORE, fused.source)
        assertEquals(1.0, fused.xM, 1e-6)
        assertEquals(2.0, fused.yM, 1e-6)

        val ar1 = ar0.copy(xM = 0.0, yM = 1.5)
        fused = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar1, arOk, vio0, vioOk, pdr0, pdrOk, null, 8f, 400L)
        assertEquals(1.0, fused.xM, 1e-6)
        assertEquals(3.5, fused.yM, 1e-6)

        val beforeDropX = fused.xM; val beforeDropY = fused.yM; val beforeDropYaw = fused.yawRad
        fused = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar1, lost, vio0, vioOk, pdr0, pdrOk, null, 8f, 466L)
        assertEquals(TrackingSource.NATIVE_VIO, fused.source)
        assertEquals(beforeDropX, fused.xM, 1e-6)
        assertEquals(beforeDropY, fused.yM, 1e-6)
        assertEquals(beforeDropYaw, fused.yawRad, 1e-6)

        val vio1 = vio0.copy(yM = vio0.yM + 1.0)
        fused = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar1, lost, vio1, vioOk, pdr0, pdrOk, null, 8f, 532L)
        assertEquals(1.0, hypot(fused.xM - beforeDropX, fused.yM - beforeDropY), 1e-3)

        val prePdrX = fused.xM; val prePdrY = fused.yM; val prePdrYaw = fused.yawRad
        fused = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar1, lost, vio1, vioLowLight, pdr0, pdrOk, null, 8f, 598L)
        assertEquals(TrackingSource.PDR, fused.source)
        assertEquals(prePdrX, fused.xM, 1e-6)
        assertEquals(prePdrY, fused.yM, 1e-6)
        assertEquals(prePdrYaw, fused.yawRad, 1e-6)
    }

    @Test
    fun promotionRequiresStableHysteresisTicks() {
        val sm = TrackingFusionStateMachine(recoveryStableTicks = 5)
        sm.reset()
        val arOk = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.TRACKING)
        val vioOff = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.UNAVAILABLE)
        val pdrOk = ProviderStatus(TrackingSource.PDR, ProviderHealth.TRACKING)
        val zero = Pose2D()

        for (t in 1..4) {
            val res = sm.step(TrackingMode.AUTO_AR_VIO_PDR, zero, arOk, zero, vioOff, zero, pdrOk, null, 8f, t * 66L)
            assertEquals("Tick $t should remain on PDR", TrackingSource.PDR, res.source)
        }
        val promoted = sm.step(TrackingMode.AUTO_AR_VIO_PDR, zero, arOk, zero, vioOff, zero, pdrOk, null, 8f, 5 * 66L)
        assertEquals(TrackingSource.ARCORE, promoted.source)
    }

    @Test
    fun nativeVioKernelEstimatesSyntheticLumaTranslationAndLowLight() {
        val kernel = OpticalFlowKernel()
        val w = OpticalFlowKernel.FRAME_W
        val h = OpticalFlowKernel.FRAME_H

        kernel.downsampleYPlane(makeTexturedLumaBuffer(w, h, 0f, 0f), w, h, w, 1)
        assertEquals(ProviderHealth.INITIALIZING, kernel.processCurrentFrame(0.0).health)

        kernel.downsampleYPlane(makeTexturedLumaBuffer(w, h, 0f, 3f), w, h, w, 1)
        val flowRes = kernel.processCurrentFrame(0.0)
        assertEquals(ProviderHealth.TRACKING, flowRes.health)
        assertTrue(flowRes.forwardM > 0.01)
        assertTrue(abs(flowRes.lateralM) < 0.015)
        assertTrue(flowRes.inlierRatio >= 0.6f)

        val darkFrame = ByteBuffer.allocate(w * h)
        darkFrame.rewind()
        kernel.downsampleYPlane(darkFrame, w, h, w, 1)
        val darkRes = kernel.processCurrentFrame(0.0)
        assertEquals(ProviderHealth.LOW_LIGHT, darkRes.health)
        assertEquals(TrackingFallbackReason.VIO_LOW_LIGHT, darkRes.reason)
    }

    @Test
    fun pdrTenMeterStepCalibrationAntiMetalHeadingAndGpsAccuracyGate() {
        val reducer = PdrReducer(MapperSettings(stepLengthCm = 72, antiMetalGyroOnly = true))
        reducer.reset(0.0, 0.0, 0.0)

        reducer.onRotationAzimuth(azimuthRad = 0.5, isAntiMetalSensor = true, nowMs = 10L)
        val afterGeomag = reducer.onRotationAzimuth(azimuthRad = 1.8, isAntiMetalSensor = false, nowMs = 20L)
        assertEquals(0.0, afterGeomag.yawRad, 1e-6)

        val calibrated = reducer.calibrateStepLength(knownDistanceM = 10.0, measuredSteps = 14)
        assertEquals(10.0 / 14.0, calibrated, 1e-6)

        var pose = afterGeomag
        for (i in 1..14) pose = reducer.onStepDetected(100L + i * 500L)
        assertEquals(14, pose.stepCount)
        assertEquals(10.0, pose.distanceM, 1e-6)
        assertEquals(0.0, pose.xM, 1e-6)
        assertEquals(10.0, pose.yM, 1e-6)

        reducer.onRotationAzimuth(azimuthRad = 0.5 + PI / 2.0, isAntiMetalSensor = true, nowMs = 8_000L)
        pose = reducer.onStepDetected(8_500L)
        assertEquals(calibrated, pose.xM, 1e-6)
        assertEquals(10.0, pose.yM, 1e-6)

        // GPS accuracy gate rejects inaccurate indoor fix, accepts accurate fix, and preserves origin.
        val poor = reducer.evaluateGpsFix(50.8503, 4.3517, accuracyM = 18.0f, timestampMs = 100L, maxAccuracyM = 8.0f)
        assertFalse(poor.accepted)
        assertNull(poor.lastAcceptedAnchor)
        assertEquals(18.0f, poor.lastRawAccuracyM ?: 0f, 1e-5f)

        val good = reducer.evaluateGpsFix(50.8503, 4.3517, accuracyM = 4.5f, timestampMs = 200L, maxAccuracyM = 8.0f)
        assertTrue(good.accepted)
        assertNotNull(good.lastAcceptedAnchor)
        assertEquals(0.0, good.lastAcceptedAnchor?.localX ?: 1.0, 1e-6)
        assertEquals(0.0, good.lastAcceptedAnchor?.localY ?: 1.0, 1e-6)

        val north = reducer.evaluateGpsFix(50.8504, 4.3517, accuracyM = 5.0f, timestampMs = 300L, maxAccuracyM = 8.0f)
        assertTrue(north.accepted)
        assertTrue((north.lastAcceptedAnchor?.localY ?: 0.0) > 10.0)

        val poorAfter = reducer.evaluateGpsFix(50.8510, 4.3520, accuracyM = 22.0f, timestampMs = 400L, maxAccuracyM = 8.0f)
        assertFalse(poorAfter.accepted)
        assertEquals(north.lastAcceptedAnchor, poorAfter.lastAcceptedAnchor)
    }

    private fun makeTexturedLumaBuffer(w: Int, h: Int, shiftX: Float, shiftY: Float): ByteBuffer {
        val buf = ByteBuffer.allocate(w * h)
        for (y in 0 until h) {
            val sy = y - shiftY
            for (x in 0 until w) {
                val sx = x - shiftX
                val v = 128.0 +
                    50.0 * sin(sx * 0.28) * cos(sy * 0.28) +
                    35.0 * sin((sx + sy) * 0.19) +
                    20.0 * cos((sx - sy) * 0.41)
                buf.put(v.toInt().coerceIn(0, 255).toByte())
            }
        }
        buf.rewind()
        return buf
    }
}
