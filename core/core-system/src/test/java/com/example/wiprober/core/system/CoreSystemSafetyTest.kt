package com.example.wiprober.core.system

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreSystemSafetyTest {

    @Test
    fun safeCoroutineScopeContainsUncaughtExceptionWithoutCancellingParentOrSiblings() = runBlocking {
        val parentJob = SupervisorJob()
        val capturedErrors = CopyOnWriteArrayList<Throwable>()
        val scope = SafeCoroutineScope(
            tag = "CoreSystemSafetyTest",
            dispatcher = Dispatchers.Unconfined,
            parentJob = parentJob,
            onError = { capturedErrors += it }
        )

        val failingJob = scope.launchSafe {
            throw IllegalStateException("radio driver boom")
        }
        failingJob.join()

        val siblingResult = scope.async {
            delay(5)
            "still-alive"
        }.await()

        assertEquals("still-alive", siblingResult)
        assertTrue("Parent job must stay active after child failure", parentJob.isActive)
        assertTrue("SafeCoroutineScope must stay active after child failure", scope.isActive)
        assertEquals(1, capturedErrors.size)
        assertEquals("radio driver boom", capturedErrors.first().message)

        scope.close()
        parentJob.cancel()
    }

    @Test
    fun safeCoroutineScopeRethrowsCancellationWithoutReportingError() = runBlocking {
        val capturedErrors = CopyOnWriteArrayList<Throwable>()
        val scope = safeCoroutineScope(
            tag = "CoreSystemCancelTest",
            dispatcher = Dispatchers.Unconfined,
            onError = { capturedErrors += it }
        )

        val job = scope.launchSafe {
            throw CancellationException("expected cancel")
        }
        job.join()

        assertTrue("CancellationException must not be reported as an error", capturedErrors.isEmpty())
        assertTrue(job.isCancelled)
        scope.close()
    }

    @Test
    fun runtimeAccessGuardReturnsDegradedOnMissingPermissionOrDisabledOsRadio() {
        val noPermGuard = RuntimeAccessGuard(
            FakeProbe(
                grantedPermissions = emptySet(),
                wifiEnabled = true,
                locationEnabled = true
            )
        )
        val permDenied = noPermGuard.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.PERMISSION_DENIED, permDenied.degraded.code)
        assertTrue(permDenied.degraded.recoverable)
        assertTrue(permDenied.degraded.remediation is RemediationAction.RequestPermissions)

        val wifiOffGuard = RuntimeAccessGuard(
            FakeProbe(
                grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                wifiEnabled = false,
                locationEnabled = true
            )
        )
        val wifiOff = wifiOffGuard.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.OS_TOGGLE_OFF, wifiOff.degraded.code)
        assertEquals(RemediationAction.OpenWifiSettings, wifiOff.degraded.remediation)

        val locationOffGuard = RuntimeAccessGuard(
            FakeProbe(
                grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                wifiEnabled = true,
                locationEnabled = false
            )
        )
        val locOff = locationOffGuard.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.OS_TOGGLE_OFF, locOff.degraded.code)
        assertEquals(RemediationAction.OpenLocationSettings, locOff.degraded.remediation)

        val bleNoScanGuard = RuntimeAccessGuard(
            FakeProbe(
                sdkInt = Build.VERSION_CODES.S,
                grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                bluetoothEnabled = true,
                locationEnabled = true
            )
        )
        val bleDenied = bleNoScanGuard.check(AccessCapability.BLE_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.PERMISSION_DENIED, bleDenied.degraded.code)
    }

    @Test
    fun runtimeAccessGuardReturnsHardwareUnavailableAndGuardsSecurityException() {
        val noWifiHw = RuntimeAccessGuard(
            FakeProbe(features = emptySet())
        )
        val hwDenied = noWifiHw.check(AccessCapability.WIFI_STATE) as AccessCheckResult.Denied
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, hwDenied.degraded.code)
        assertFalse(hwDenied.degraded.recoverable)

        val readyGuard = RuntimeAccessGuard(
            FakeProbe(
                grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                wifiEnabled = true,
                locationEnabled = true
            )
        )
        assertEquals(AccessCheckResult.Granted, readyGuard.check(AccessCapability.WIFI_SCAN))

        val secFailure: AppResult<String> = readyGuard.guard(AccessCapability.WIFI_SCAN) {
            throw SecurityException("revoked mid-call")
        }
        assertTrue(secFailure.isFailure)
        assertEquals(ErrorCode.SECURITY_EXCEPTION, secFailure.failureOrNull()?.code)
        assertNotNull(secFailure.failureOrNull()?.cause)
    }

    @Test
    fun runtimeAccessGuardDegradedMapsCleanlyToEngineState() {
        val guard = RuntimeAccessGuard(FakeProbe(bluetoothEnabled = false, locationEnabled = true))
        val degraded: EngineState.Degraded? = guard.check(AccessCapability.BLE_SCAN).toDegradedOrNull()
        assertNotNull(degraded)
        assertEquals(DegradeCode.OS_TOGGLE_OFF, degraded?.code)
        assertEquals(RemediationAction.OpenBluetoothSettings, degraded?.remediation)
    }

    private class FakeProbe(
        override val sdkInt: Int = Build.VERSION_CODES.R,
        private val features: Set<String> = setOf(
            PackageManager.FEATURE_WIFI,
            PackageManager.FEATURE_TELEPHONY,
            PackageManager.FEATURE_BLUETOOTH_LE,
            PackageManager.FEATURE_CAMERA_ANY
        ),
        private val grantedPermissions: Set<String> = setOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CAMERA,
            Manifest.permission.ACTIVITY_RECOGNITION
        ),
        private val wifiEnabled: Boolean = true,
        private val locationEnabled: Boolean = true,
        private val bluetoothEnabled: Boolean = true,
        private val usageAccess: Boolean = true,
        private val overlayAccess: Boolean = true
    ) : RuntimeAccessProbe {
        override fun hasSystemFeature(feature: String): Boolean = feature in features
        override fun isPermissionGranted(permission: String): Boolean = permission in grantedPermissions
        override fun isWifiEnabled(): Boolean = wifiEnabled
        override fun isLocationEnabled(): Boolean = locationEnabled
        override fun isBluetoothEnabled(): Boolean = bluetoothEnabled
        override fun hasUsageStatsAccess(): Boolean = usageAccess
        override fun canDrawOverlays(): Boolean = overlayAccess
    }
}
