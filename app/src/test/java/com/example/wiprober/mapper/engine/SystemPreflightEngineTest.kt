package com.example.wiprober.mapper.engine

import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPreflightEngineTest {

    @Test
    fun alreadyDisabledReturnsImmediatelyWithoutCallingBridge(): Unit = runBlocking {
        val probe = MutableProbe(baseSnapshot(throttled = false))
        val bridge = FakeThrottleBridge()
        val engine = SystemPreflightEngine(probe, Dispatchers.Unconfined, bridge)

        val result = engine.disableWifiThrottlingOneClick()

        assertTrue(result is ThrottleDisableResult.Disabled)
        assertEquals(ThrottleDisablePath.ALREADY_DISABLED, (result as ThrottleDisableResult.Disabled).via)
        assertEquals(0, bridge.secureCalls)
        assertEquals(0, bridge.shizukuCalls)
        assertEquals(0, bridge.rootCalls)
    }

    @Test
    fun pathADirectWriteSecureSettingsDisablesAndReverifies(): Unit = runBlocking {
        val probe = MutableProbe(baseSnapshot(throttled = true, writeSecure = true))
        val bridge = FakeThrottleBridge(
            onSecure = {
                probe.snapshot = probe.snapshot.copy(wifiScanThrottleEnabled = false)
                true
            }
        )
        val engine = SystemPreflightEngine(probe, Dispatchers.Unconfined, bridge)

        val result = engine.disableWifiThrottlingOneClick()

        assertTrue(result is ThrottleDisableResult.Disabled)
        val disabled = result as ThrottleDisableResult.Disabled
        assertEquals(ThrottleDisablePath.WRITE_SECURE_SETTINGS, disabled.via)
        assertFalse(disabled.report.snapshot.wifiScanThrottleEnabled)
        assertTrue(disabled.report.readyForFastWalk)
        assertEquals(1, bridge.secureCalls)
        assertEquals(0, bridge.shizukuCalls)
        assertEquals(0, bridge.rootCalls)
    }

    @Test
    fun pathBShizukuFallbackRunsWhenSecureSettingsUnavailable(): Unit = runBlocking {
        val probe = MutableProbe(
            baseSnapshot(
                throttled = true,
                writeSecure = false,
                switchCap = SwitchCapability.SHIZUKU_AVAILABLE
            )
        )
        val bridge = FakeThrottleBridge(
            onShizuku = {
                probe.snapshot = probe.snapshot.copy(wifiScanThrottleEnabled = false)
                true
            }
        )
        val engine = SystemPreflightEngine(probe, Dispatchers.Unconfined, bridge)

        val result = engine.disableWifiThrottlingOneClick()

        assertTrue(result is ThrottleDisableResult.Disabled)
        assertEquals(ThrottleDisablePath.SHIZUKU, (result as ThrottleDisableResult.Disabled).via)
        assertEquals(0, bridge.secureCalls)
        assertEquals(1, bridge.shizukuCalls)
        assertEquals(0, bridge.rootCalls)
    }

    @Test
    fun pathBRootFallbackRunsWhenRootAvailable(): Unit = runBlocking {
        val probe = MutableProbe(
            baseSnapshot(
                throttled = true,
                writeSecure = false,
                switchCap = SwitchCapability.ROOT_AVAILABLE
            )
        )
        val bridge = FakeThrottleBridge(
            onRoot = {
                probe.snapshot = probe.snapshot.copy(wifiScanThrottleEnabled = false)
                true
            }
        )
        val engine = SystemPreflightEngine(probe, Dispatchers.Unconfined, bridge)

        val result = engine.disableWifiThrottlingOneClick()

        assertTrue(result is ThrottleDisableResult.Disabled)
        assertEquals(ThrottleDisablePath.ROOT, (result as ThrottleDisableResult.Disabled).via)
        assertEquals(1, bridge.rootCalls)
    }

    @Test
    fun pathCStockFallbackRoutesToDevOptionsWhenDevModeOn(): Unit = runBlocking {
        val probe = MutableProbe(
            baseSnapshot(throttled = true, devMode = true, writeSecure = false, pkg = "com.example.wiprober.debug")
        )
        val engine = SystemPreflightEngine(probe, Dispatchers.Unconfined, FakeThrottleBridge())

        val result = engine.disableWifiThrottlingOneClick()

        assertTrue(result is ThrottleDisableResult.ActionRequired.OpenDevOptions)
        val action = result as ThrottleDisableResult.ActionRequired.OpenDevOptions
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, action.intentAction)
        assertEquals(
            "adb shell pm grant com.example.wiprober.debug android.permission.WRITE_SECURE_SETTINGS",
            action.adbGrantCommand
        )
    }

    @Test
    fun pathCStockFallbackRoutesToDeviceInfoWhenDevModeOff(): Unit = runBlocking {
        val probe = MutableProbe(
            baseSnapshot(throttled = true, devMode = false, writeSecure = false, pkg = "com.example.wiprober")
        )
        val engine = SystemPreflightEngine(probe, Dispatchers.Unconfined, FakeThrottleBridge())

        val result = engine.disableWifiThrottlingOneClick()

        assertTrue(result is ThrottleDisableResult.ActionRequired.EnableDevMode)
        val action = result as ThrottleDisableResult.ActionRequired.EnableDevMode
        assertEquals(Settings.ACTION_DEVICE_INFO_SETTINGS, action.intentAction)
        assertEquals(
            "adb shell pm grant com.example.wiprober android.permission.WRITE_SECURE_SETTINGS",
            action.adbGrantCommand
        )
    }

    @Test
    fun evaluateReportsBlockingWarningAndNativeVioFallbackStates() {
        val engine = SystemPreflightEngine(MutableProbe(baseSnapshot()), Dispatchers.Unconfined)

        val optimal = engine.evaluate(baseSnapshot(throttled = false, devMode = true, writeSecure = true))
        assertTrue(optimal.readyForSurvey)
        assertTrue(optimal.readyForFastWalk)
        assertEquals(0, optimal.blockingCount)
        assertEquals(0, optimal.warningCount)
        assertTrue(optimal.item(PreflightCheckId.ROOT_OR_SHIZUKU)!!.detail.contains("WRITE_SECURE_SETTINGS"))

        val blocked = engine.evaluate(
            baseSnapshot(
                fineLocation = false,
                locationEnabled = false,
                readPhone = false,
                btScan = false,
                arFallback = ArSlamFallbackReason.ARCORE_NOT_INSTALLED,
                nativeVioReady = true
            )
        )
        assertFalse(blocked.readyForSurvey)
        assertEquals(2, blocked.blockingCount)
        assertEquals(PreflightSeverity.BLOCKING, blocked.item(PreflightCheckId.PERM_FINE_LOCATION)?.severity)
        assertEquals(PreflightSeverity.WARNING, blocked.item(PreflightCheckId.PERM_BLUETOOTH_SCAN)?.severity)
        assertTrue(blocked.item(PreflightCheckId.ARCORE_AVAILABILITY)!!.detail.contains("Native VIO ready"))
    }

    private fun baseSnapshot(
        throttled: Boolean = false,
        devMode: Boolean = true,
        writeSecure: Boolean = false,
        fineLocation: Boolean = true,
        locationEnabled: Boolean = true,
        readPhone: Boolean = true,
        btScan: Boolean = true,
        arFallback: ArSlamFallbackReason? = null,
        nativeVioReady: Boolean = true,
        switchCap: SwitchCapability = SwitchCapability.STOCK_DISABLED,
        pkg: String = "com.example.wiprober"
    ) = PreflightSnapshot(
        wifiScanThrottleEnabled = throttled,
        fineLocationGranted = fineLocation,
        readPhoneStateGranted = readPhone,
        activityRecognitionGranted = true,
        cameraGranted = true,
        postNotificationsGranted = true,
        locationEnabled = locationEnabled,
        arCoreFallbackReason = arFallback,
        hasStepDetector = true,
        hasGyroOrRotationSensor = true,
        ignoringBatteryOptimizations = true,
        switchCapability = switchCap,
        timestampMs = 1_000L,
        developerModeEnabled = devMode,
        writeSecureSettingsGranted = writeSecure,
        bluetoothScanGranted = btScan,
        nativeVioReady = nativeVioReady,
        packageName = pkg
    )

    private class MutableProbe(var snapshot: PreflightSnapshot) : PreflightProbe {
        override fun probe(): PreflightSnapshot = snapshot
    }

    private class FakeThrottleBridge(
        private val onSecure: () -> Boolean = { false },
        private val onShizuku: () -> Boolean = { false },
        private val onRoot: () -> Boolean = { false }
    ) : ThrottleControlBridge {
        var secureCalls = 0
        var shizukuCalls = 0
        var rootCalls = 0

        override fun tryDisableViaSecureSettings(): Boolean {
            secureCalls++
            return onSecure()
        }

        override fun tryDisableViaShizuku(): Boolean {
            shizukuCalls++
            return onShizuku()
        }

        override fun tryDisableViaRoot(): Boolean {
            rootCalls++
            return onRoot()
        }
    }
}
