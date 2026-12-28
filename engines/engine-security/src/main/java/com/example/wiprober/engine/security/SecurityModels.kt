package com.example.wiprober.engine.security

import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.data.db.NetworkGuardEvent
import com.example.wiprober.engine.guard.GuardScanConfig
import com.example.wiprober.engine.privacy.CameraSweepProgress
import com.example.wiprober.engine.privacy.DetectedBleTracker
import com.example.wiprober.engine.privacy.DetectedCameraCandidate
import com.example.wiprober.engine.privacy.EmfReading
import com.example.wiprober.engine.privacy.IrFrameAnalysis
import com.example.wiprober.engine.tools.RouterDefaultEntry
import com.example.wiprober.engine.tools.VaultRedactedSummary
import com.example.wiprober.engine.tools.VaultWifiEntry
import com.example.wiprober.mapper.engine.MapperSettings
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Immutable state snapshot emitted by M5 `:engines:engine-security`. */
data class SecurityState(
    val rfAudit: SecurityAuditReport? = null,
    val bleTrackers: List<DetectedBleTracker> = emptyList(),
    val emfReading: EmfReading? = null,
    val irAnalysis: IrFrameAnalysis? = null,
    val cameraCandidates: List<DetectedCameraCandidate> = emptyList(),
    val guardEvents: List<NetworkGuardEvent> = emptyList(),
    val vaultUnlocked: Boolean = false,
    val emfDegraded: EngineState.Degraded? = null,
    val irDegraded: EngineState.Degraded? = null,
    val bleDegraded: EngineState.Degraded? = null,
    val activeNetworkIp: String? = null,
    val timestampMs: Long = 0L
)

/** Authoritative M5 `:engines:engine-security` contract (`EngineContract<SecurityState>`). */
interface SecurityEngine : EngineContract<SecurityState> {
    val rfAudit: StateFlow<SecurityAuditReport?>
    val bleTrackers: StateFlow<List<DetectedBleTracker>>
    val emfReading: StateFlow<EmfReading?>
    val irAnalysis: StateFlow<IrFrameAnalysis?>
    val guardEvents: StateFlow<List<NetworkGuardEvent>>

    fun auditWifi(aps: List<AuditApObservation>, settings: MapperSettings): SecurityAuditReport
    fun sweepCameras(cidr: String): Flow<CameraSweepProgress>

    fun startBleTrackerWatch()
    fun stopBleTrackerWatch()

    fun startEmf()
    fun stopEmf()
    fun zeroEmfBaseline()

    suspend fun startIrAnalysis(owner: LifecycleOwner): AppResult<Unit>
    suspend fun stopIrAnalysis()
    fun analyzeIrFrame(yBuffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int = 1): IrFrameAnalysis

    fun scheduleGuard(config: GuardScanConfig): AppResult<Unit>
    fun cancelGuard(): AppResult<Unit>
    fun runGuardNow(config: GuardScanConfig = GuardScanConfig()): AppResult<Unit>

    fun vaultIsPinConfigured(): Boolean
    fun vaultConfigurePin(pin: String): Boolean
    fun vaultUnlock(pin: String): Boolean
    fun vaultLock()
    fun vaultListEntries(): List<VaultWifiEntry>?
    fun vaultSaveEntry(entry: VaultWifiEntry): Boolean
    fun vaultDeleteEntry(id: String): Boolean
    fun vaultRedactedSummaries(): List<VaultRedactedSummary>

    fun queryRouterGuide(query: String, regionTag: String? = null): List<RouterDefaultEntry>
}
