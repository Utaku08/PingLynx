package com.example.wiprober.mapper.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class PositioningEngineTest {
    @Test
    fun gameRotationBaselineAndStepsAccumulateDistanceAndCoordinates() {
        val reducer = PdrFusionReducer(PdrConfig(stepLengthMeters = 0.8))
        var state = PositioningState(stepLengthMeters = 0.8)

        // Initial arbitrary azimuth becomes 0 rad baseline (north / +Y).
        state = reducer.reduce(state, PositioningEvent.GameRotationAzimuth(1.2, 100L))
        assertEquals(0.0, state.headingRad, 1e-6)
        assertEquals(HeadingSource.GAME_ROTATION_VECTOR, state.headingSource)

        state = reducer.reduce(state, PositioningEvent.StepDetected(200L))
        assertEquals(0.0, state.localX, 1e-6)
        assertEquals(0.8, state.localY, 1e-6)
        assertEquals(0.8, state.totalDistanceMeters, 1e-6)
        assertEquals(1, state.stepCount)

        // Turn +90 deg clockwise (+X direction).
        state = reducer.reduce(state, PositioningEvent.GameRotationAzimuth(1.2 + PI / 2.0, 300L))
        state = reducer.reduce(state, PositioningEvent.StepDetected(400L))
        assertEquals(0.8, state.localX, 1e-6)
        assertEquals(0.8, state.localY, 1e-6)
        assertEquals(1.6, state.totalDistanceMeters, 1e-6)
        assertEquals(2, state.stepCount)
    }

    @Test
    fun gyroFallbackIntegratesYawRejectsDtSpikesAndYieldsToGameRotation() {
        val reducer = PdrFusionReducer(PdrConfig(maxGyroDtSeconds = 0.5))
        var state = PositioningState()

        state = reducer.reduce(state, PositioningEvent.GyroSample(omegaZRadPerSec = -1.0, timestampNanos = 1_000_000_000L, timestampMs = 100L))
        assertEquals(HeadingSource.GYROSCOPE, state.headingSource)
        assertEquals(0.0, state.headingRad, 1e-6)

        // 0.25s at -1.0 rad/s -> +0.25 rad clockwise azimuth.
        state = reducer.reduce(state, PositioningEvent.GyroSample(omegaZRadPerSec = -1.0, timestampNanos = 1_250_000_000L, timestampMs = 350L))
        assertEquals(0.25, state.headingRad, 1e-6)

        // 2.0s spike exceeds maxGyroDtSeconds -> ignored.
        state = reducer.reduce(state, PositioningEvent.GyroSample(omegaZRadPerSec = -2.0, timestampNanos = 3_250_000_000L, timestampMs = 2350L))
        assertEquals(0.25, state.headingRad, 1e-6)

        // Once GameRotationVector arrives, GyroSample is ignored to avoid drift.
        state = reducer.reduce(state, PositioningEvent.GameRotationAzimuth(0.5, 2500L))
        val lockedHeading = state.headingRad
        state = reducer.reduce(state, PositioningEvent.GyroSample(omegaZRadPerSec = 5.0, timestampNanos = 3_350_000_000L, timestampMs = 2600L))
        assertEquals(HeadingSource.GAME_ROTATION_VECTOR, state.headingSource)
        assertEquals(lockedHeading, state.headingRad, 1e-6)
    }

    @Test
    fun calibrateStepLengthUpdatesSubsequentSteps() {
        val reducer = PdrFusionReducer()
        val calibrated = reducer.calibrateStepLength(knownDistanceMeters = 10.0, measuredSteps = 12)
        assertEquals(10.0 / 12.0, calibrated, 1e-6)

        val next = reducer.reduce(PositioningState(), PositioningEvent.StepDetected(100L))
        assertEquals(calibrated, next.localY, 1e-6)
        assertEquals(calibrated, next.stepLengthMeters, 1e-6)
    }

    @Test
    fun gpsAccuracyGatingAcceptsGoodFixesAndRejectsInaccurateIndoorFixes() {
        val reducer = PdrFusionReducer(PdrConfig(maxGpsAccuracyMeters = 8.0f))
        val poorFix = GpsFix(48.8566, 2.3522, accuracyMeters = 18.0f, timestampMs = 100L)
        val goodFix = GpsFix(48.8567, 2.3523, accuracyMeters = 4.5f, timestampMs = 200L)

        var state = reducer.reduce(PositioningState(), PositioningEvent.GpsUpdate(poorFix))
        assertFalse(state.isGpsAccepted)
        assertNull(state.lastAcceptedGps)
        assertEquals(PositionSource.PDR_ONLY, state.source)
        assertEquals(18.0f, state.lastRawGpsAccuracyMeters ?: 0f, 1e-5f)

        state = reducer.reduce(state, PositioningEvent.GpsUpdate(goodFix))
        assertTrue(state.isGpsAccepted)
        assertEquals(goodFix, state.lastAcceptedGps)
        assertEquals(PositionSource.GPS_LOCKED, state.source)

        state = reducer.reduce(state, PositioningEvent.StepDetected(300L))
        assertEquals(PositionSource.PDR_GPS_FUSED, state.source)

        // Subsequent poor indoor fix keeps lastAcceptedGps but drops acceptance flag.
        state = reducer.reduce(state, PositioningEvent.GpsUpdate(poorFix.copy(timestampMs = 400L)))
        assertFalse(state.isGpsAccepted)
        assertEquals(goodFix, state.lastAcceptedGps)
        assertEquals(PositionSource.PDR_ONLY, state.source)
    }
}
