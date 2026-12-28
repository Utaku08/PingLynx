package com.example.wiprober.engine.roaming

import android.content.Context
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.engine.radio.GuardedConnectionSnapshotSource
import com.example.wiprober.engine.radio.RoamingMonitorEngine

/** Compatibility wrapper preserving `AndroidConnectionSnapshotSource` for `:app` callers. */
class AndroidConnectionSnapshotSource(context: Context) : ConnectionSnapshotSource {
    private val delegate = GuardedConnectionSnapshotSource(context)
    override fun readCurrent(): ActiveWifiLink? = delegate.readCurrent()

    companion object {
        fun resolveDefaultGatewayIp(context: Context): String? =
            GuardedConnectionSnapshotSource.resolveDefaultGatewayIp(context)
    }
}

/** Compatibility wrapper delegating directly to [RoamingMonitorEngine]. */
class RoamingStressEngine(
    probe: GatewayProbe = DefaultGatewayProbe(),
    linkSource: ConnectionSnapshotSource,
    clock: MillisClock = SystemMillisClock,
    windowSize: Int = RoamingMonitorEngine.DEFAULT_WINDOW_SIZE,
    maxEvents: Int = 100
) : RoamingMonitorEngine(
    probe = probe,
    linkSource = linkSource,
    clock = clock,
    windowSize = windowSize,
    maxEvents = maxEvents
)
