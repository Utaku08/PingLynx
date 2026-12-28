package com.example.wiprober.engine.radio

import com.example.wiprober.WifiIeDecoded
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.roaming.GeoPositionSnapshot
import com.example.wiprober.engine.roaming.RoamingStressState
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.RoamingAdvisorState
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Unified immutable snapshot published by the M1 `:engines:engine-radio` orchestrator. */
data class RadioState(
    val wifi: WifiSpectrumSnapshot? = null,
    val cellular: CellularSnapshot? = null,
    val ble: BleScanSnapshot? = null,
    val roaming: RoamingStressState = RoamingStressState(),
    val roamingAdvice: RoamingAdvisorState = RoamingAdvisorState(),
    val channelRatings: Map<RfBand, BandChannelReport> = emptyMap(),
    val wifiState: EngineState = EngineState.Idle,
    val cellularState: EngineState = EngineState.Idle,
    val bleState: EngineState = EngineState.Idle,
    val roamingState: EngineState = EngineState.Idle,
    val timestampMs: Long = 0L
)

/** Authoritative M1 Radio Engine contract (`EngineContract<RadioState>`). */
interface RadioEngine : EngineContract<RadioState> {
    val wifi: StateFlow<WifiSpectrumSnapshot?>
    val cellular: StateFlow<CellularSnapshot?>
    val ble: StateFlow<BleScanSnapshot?>
    val roaming: StateFlow<RoamingStressState>
    val roamingAdvice: StateFlow<RoamingAdvisorState>
    val channelRatings: StateFlow<Map<RfBand, BandChannelReport>>

    suspend fun startWifi()
    suspend fun stopWifi()
    suspend fun startCellular()
    suspend fun stopCellular()
    suspend fun startBle()
    suspend fun stopBle()

    /** Strictly on-demand BLE flow with guaranteed `awaitClose` cleanup. */
    fun observeBleOnDemand(settingsFlow: StateFlow<MapperSettings>): Flow<BleScanSnapshot>

    fun toggleRoamingStress(
        gatewayIp: String,
        poseProvider: () -> GeoPositionSnapshot = { GeoPositionSnapshot() }
    ): AppResult<Unit>

    fun decodeIeBytes(raw: ByteArray): WifiIeDecoded
    fun lookupVendor(mac: String?, enabled: Boolean = true): String?
    suspend fun captureRfSample(): RfSample
}
