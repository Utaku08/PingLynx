package com.example.wiprober.engine.bus

import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.mapper.engine.CellObservation
import com.example.wiprober.mapper.engine.WifiObservation

/** Canonical identifiers for all 8 PingLynx v4.0 brain engines (`M0..M7`). */
enum class EngineId(val key: String) {
    M0_BUS("m0-engine-bus"),
    M1_RADIO("m1-engine-radio"),
    M2_NETWORK("m2-engine-network"),
    M3_TRACKING("m3-engine-tracking"),
    M4_SPATIAL_RF("m4-engine-spatial-rf"),
    M5_SECURITY("m5-engine-security"),
    M6_EXPORT("m6-engine-export"),
    M7_AI("m7-engine-ai")
}

/** Active positioning source published over [EngineBus]. */
enum class BusTrackingSource { ARCORE, NATIVE_VIO, PDR, GPS, NONE }

data class BusWifiSnapshot(
    val connectedSsid: String = "",
    val connectedBssid: String = "",
    val connectedRssiDbm: Int? = null,
    val connectedFrequencyMhz: Int? = null,
    val observations: List<WifiObservation> = emptyList(),
    val timestampMs: Long = 0L,
    val wifiEnabled: Boolean = true,
    val hasPermission: Boolean = true,
    val connectedChannel: Int? = null,
    val connectedChannelWidthMhz: Int? = null,
    val connectedGeneration: String = "",
    val txLinkSpeedMbps: Int? = null,
    val rxLinkSpeedMbps: Int? = null,
    val localIp: String? = null,
    val gatewayIp: String? = null,
    val dnsServers: List<String> = emptyList(),
    val gatewayRttMs: Double? = null,
    val gatewayJitterMs: Double? = null,
    val gatewayLossPct: Double? = null,
    val stickyClientGainDbm: Int? = null,
    val degradedReason: String? = null
)

data class BusCellularSnapshot(
    val primaryCell: CellObservation? = null,
    val neighbors: List<CellObservation> = emptyList(),
    val timestampMs: Long = 0L
)

data class BusBleBeacon(
    val address: String,
    val name: String = "",
    val rssiDbm: Int,
    val manufacturerTag: String = "",
    val timestampMs: Long = 0L
)

data class BusBleSnapshot(
    val beacons: List<BusBleBeacon> = emptyList(),
    val timestampMs: Long = 0L
)

data class BusPose2D(
    val xMeters: Double = 0.0,
    val yMeters: Double = 0.0,
    val yawRad: Double = 0.0,
    val stepCount: Int = 0,
    val totalDistanceMeters: Double = 0.0,
    val source: BusTrackingSource = BusTrackingSource.NONE,
    val timestampMs: Long = 0L
)

data class BusGpsAnchor(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val localXMeters: Double,
    val localYMeters: Double,
    val timestampMs: Long = 0L
)

data class BusTrackingStatus(
    val activeSource: BusTrackingSource = BusTrackingSource.NONE,
    val isTracking: Boolean = false,
    val degradedReason: String? = null,
    val timestampMs: Long = 0L
)

data class BusPreflightSummary(
    val readyForSurvey: Boolean = false,
    val readyForFastWalk: Boolean = false,
    val blockingCount: Int = 0,
    val warningCount: Int = 0,
    val wifiScanThrottleEnabled: Boolean = true,
    val timestampMs: Long = 0L
)

data class BusNetworkSummary(
    val activeIp: String? = null,
    val gatewayIp: String? = null,
    val lanHostCount: Int = 0,
    val lastDownloadMbps: Double? = null,
    val lastUploadMbps: Double? = null,
    val lastPingMs: Double? = null,
    val timestampMs: Long = 0L,
    val lastJitterMs: Double? = null,
    val lastPacketLossPct: Double? = null,
    val wanRttMs: Double? = null,
    val wanJitterMs: Double? = null,
    val wanLossPct: Double? = null,
    val dnsLatencyMs: Long? = null,
    val dnsHealthy: Boolean? = null,
    val dnsError: String? = null
)

data class BusSpatialSummary(
    val liveSampleCount: Int = 0,
    val estimatedApCount: Int = 0,
    val deadzoneCount: Int = 0,
    val worstDeadzoneRssiDbm: Double? = null,
    val meanApSpacingMeters: Double? = null,
    val minApSpacingMeters: Double? = null,
    val coveragePctAboveThreshold: Double? = null,
    val timestampMs: Long = 0L
)

data class BusSecuritySummary(
    val alertCount: Int = 0,
    val unknownDeviceCount: Int = 0,
    val trackerSuspectCount: Int = 0,
    val highestSeverity: String = "OK",
    val timestampMs: Long = 0L,
    val riskScore: Int = 0,
    val riskGrade: String = "LOW",
    val auditedApCount: Int = 0,
    val criticalOrHighCount: Int = 0,
    val topFindings: List<String> = emptyList()
)

data class EngineBusStatus(
    val activeSubscribers: Int = 0,
    val totalEventsEmitted: Long = 0L,
    val poseUpdates: Long = 0L
)

/** Bounded cross-engine event stream published on [EngineBus.events] (`DROP_OLDEST`). */
sealed interface EngineEvent {
    val timestampMs: Long

    data class EngineStateChanged(
        val engineId: String,
        val state: EngineState,
        override val timestampMs: Long
    ) : EngineEvent

    data class RfSampleCaptured(
        val wifiCount: Int,
        val cellCount: Int,
        override val timestampMs: Long
    ) : EngineEvent

    data class RoamingEventDetected(
        val fromBssid: String,
        val toBssid: String,
        val latencyMs: Long,
        override val timestampMs: Long
    ) : EngineEvent

    data class SecurityAlertRaised(
        val severity: String,
        val title: String,
        val detail: String,
        override val timestampMs: Long
    ) : EngineEvent

    data class ExportCompleted(
        val format: String,
        val sizeBytes: Long,
        override val timestampMs: Long
    ) : EngineEvent

    data class PreflightUpdated(
        val summary: BusPreflightSummary,
        override val timestampMs: Long
    ) : EngineEvent

    data class ErrorOccurred(
        val engineId: String,
        val code: String,
        val message: String,
        override val timestampMs: Long
    ) : EngineEvent
}
