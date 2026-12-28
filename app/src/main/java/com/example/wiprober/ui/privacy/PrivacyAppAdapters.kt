package com.example.wiprober.ui.privacy

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.bleSightingHistoryDao
import com.example.wiprober.engine.privacy.*
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.example.wiprober.engine.security.toAuditObservation
import com.example.wiprober.mapper.engine.radio.ScannedAp
import io.pinglynx.feature.privacy.*
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

/**
 * Thin `:app` adapter bridging M5 `:engines:engine-security` engines to
 * `:features:feature-privacy-shield`. Zero engines are constructed inside `@Composable`.
 */
object PrivacyAppAdapters {

    private const val SIGHTING_WINDOW_MS = 86_400_000L

    fun createDependencies(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        apsProvider: () -> List<ScannedAp>
    ): PrivacyDependencies {
        val app = context.applicationContext
        val cameraSweeper = LocalCameraSweepEngine()
        val bleEngine = BleTrackerDetectorEngine(app)
        val bleDao = AppDatabase.getInstance(app).bleSightingHistoryDao()
        val emfController = EmfSensorController(app)
        val emfDetector = EmfFieldDetector()
        val irController = IrCameraController(app)
        val rfAuditor = WifiSecurityAuditor()

        val bleDegraded = MutableStateFlow(bleEngine.checkAccess())
        val emfDegraded = MutableStateFlow(emfController.checkAccess())
        val irDegraded = MutableStateFlow(irController.checkAccess())
        val irFrames = MutableSharedFlow<PrivacyIrFrame>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        val cameraSweepPort = object : CameraSweepPort {
            override fun sweep(cidr: String): Flow<PrivacyCameraSweepProgress> =
                cameraSweeper.sweepLocalSubnetFlow(cidr).map { p ->
                    PrivacyCameraSweepProgress(
                        scannedHosts = p.scannedHosts,
                        totalHosts = p.totalHosts,
                        candidates = p.candidates.map(::toPrivacyCamera),
                        isComplete = p.isComplete,
                        error = p.error
                    )
                }
        }

        val bleTrackerPort = object : BleTrackerPort {
            override val degraded: StateFlow<EngineState.Degraded?> = bleDegraded.asStateFlow()

            override fun observeTrackers(): Flow<List<PrivacyBleTracker>> {
                val sightings = bleDao.observeRecent(sinceMs = System.currentTimeMillis() - SIGHTING_WINDOW_MS)
                return combine(bleEngine.observeTrackers(), sightings) { trackers, rows ->
                    val byKey = rows.groupBy { it.trackerKey }
                    trackers.map { t ->
                        val assess = BleStalkingDetector.assessPersistence(
                            t.trackerKey, t.brand.name, byKey[t.trackerKey].orEmpty()
                        )
                        toPrivacyTracker(t, assess.riskLevel, assess.distinctLocations, assess.reason)
                    }
                }
            }

            override fun start(): AppResult<Unit> {
                val issue = bleEngine.checkAccess()
                bleDegraded.value = issue
                return if (issue == null) AppResult.Success(Unit)
                else AppResult.Failure(ErrorCode.PERMISSION_DENIED, issue.reason, recoverable = issue.recoverable)
            }

            override fun stop() = Unit
        }

        val emfSensorPort = object : EmfSensorPort {
            override val degraded: StateFlow<EngineState.Degraded?> = emfDegraded.asStateFlow()

            override fun observeReadings(): Flow<PrivacyEmfReading> {
                emfDegraded.value = emfController.checkAccess()
                return emfController.observe(emfDetector).map(::toPrivacyEmf)
            }

            override fun zeroBaseline() = emfDetector.zeroBaseline()
            override fun resetPeak() = emfDetector.resetPeak()
            override fun stop() = Unit
        }

        val irCameraPort = object : IrCameraPort {
            override val degraded: StateFlow<EngineState.Degraded?> = irDegraded.asStateFlow()
            override fun observeFrames(): Flow<PrivacyIrFrame> = irFrames

            override suspend fun start(): AppResult<Unit> {
                val issue = irController.checkAccess()
                irDegraded.value = issue
                if (issue != null) {
                    return AppResult.Failure(ErrorCode.PERMISSION_DENIED, issue.reason, recoverable = issue.recoverable)
                }
                return irController.startSession(lifecycleOwner) { res ->
                    irFrames.tryEmit(toPrivacyIrFrame(res))
                }
            }

            override suspend fun stop() = irController.stopSession()
        }

        val rfAuditPort = object : RfSecurityAuditPort {
            override suspend fun runAudit(band: PrivacyAuditBand): AppResult<PrivacyRfAuditReport> =
                withContext(Dispatchers.Default) {
                    runSafe(ErrorCode.INTERNAL) {
                        val allAps = apsProvider()
                        val bandByBssid = allAps.associate { it.bssid.uppercase() to bandForFreq(it.frequencyMhz) }
                        val filtered = if (band == PrivacyAuditBand.ALL) allAps else allAps.filter {
                            bandForFreq(it.frequencyMhz) == band
                        }
                        val report = rfAuditor.audit(filtered.map { it.toAuditObservation() })
                        val summaryByBand = HashMap<PrivacyAuditBand, Int>()
                        val mappedFindings = report.findings.map { f ->
                            val fBand = bandByBssid[f.bssid.uppercase()] ?: PrivacyAuditBand.ALL
                            summaryByBand[fBand] = (summaryByBand[fBand] ?: 0) + 1
                            PrivacyRfAuditFinding(
                                "${f.ruleId.name}:${f.bssid}", PrivacyAuditSeverity.valueOf(f.severity.name),
                                fBand, f.bssid, f.ssid, f.title, f.detail, f.remediation, f.scoreImpact
                            )
                        }
                        PrivacyRfAuditReport(
                            report.riskScore, report.riskGrade.name, report.auditedApCount,
                            mappedFindings, summaryByBand, System.currentTimeMillis()
                        )
                    }
                }
        }

        return PrivacyDependencies(
            cameraSweep = cameraSweepPort,
            bleTracker = bleTrackerPort,
            emfSensor = emfSensorPort,
            irCamera = irCameraPort,
            rfAudit = rfAuditPort,
            ioDispatcher = Dispatchers.IO
        )
    }

    /** Routes degraded-state remediation safely without bare `startActivity`. */
    fun handleRemediation(
        context: Context,
        action: RemediationAction,
        onRequestPermissions: ((Array<String>) -> Unit)? = null
    ) {
        if (action is RemediationAction.RequestPermissions && onRequestPermissions != null) {
            onRequestPermissions(action.permissions.toTypedArray())
        } else {
            SafeIntentLauncher.launchRemediation(context, action)
        }
    }

    /** Emits a short non-blocking proximity beep via [ToneGenerator]. */
    fun playProximityBeep() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
            tg.release()
        }
    }

    private fun bandForFreq(freqMhz: Int): PrivacyAuditBand = when {
        freqMhz in 2400..2500 -> PrivacyAuditBand.BAND_2_4_GHZ
        freqMhz in 4900..5899 -> PrivacyAuditBand.BAND_5_GHZ
        freqMhz >= 5900 -> PrivacyAuditBand.BAND_6_GHZ
        else -> PrivacyAuditBand.ALL
    }

    private fun toPrivacyCamera(c: DetectedCameraCandidate) = PrivacyCameraCandidate(
        ip = c.ip,
        protocols = c.protocols.map { PrivacyCameraProtocol.valueOf(it.name) }.toSet(),
        openCameraPorts = c.openCameraPorts,
        serverBanner = c.serverBanner,
        onvifXAddr = c.onvifXAddr,
        confidencePercent = c.confidencePercent,
        evidenceTags = c.evidenceTags
    )

    private fun toPrivacyTracker(
        t: DetectedBleTracker,
        risk: StalkingRiskLevel,
        distinctLocations: Int,
        reason: String
    ) = PrivacyBleTracker(
        trackerKey = t.trackerKey,
        brand = PrivacyTrackerBrand.valueOf(t.brand.name),
        vendorName = t.vendorName,
        macAddress = t.macAddress,
        rssiDbm = t.rssiDbm,
        smoothedRssiDbm = t.smoothedRssiDbm,
        proximityScore = t.proximityScore,
        proximityZone = PrivacyProximityZone.valueOf(t.proximityZone.name),
        trend = PrivacyProximityTrend.valueOf(t.trend.name),
        estimatedDistanceMeters = t.estimatedDistanceMeters,
        isSeparatedFromOwner = t.isSeparatedFromOwner,
        payloadHint = t.payloadHint,
        lastSeenMs = t.lastSeenMs,
        seenCount = t.seenCount,
        stalkingRisk = PrivacyStalkingRisk.valueOf(risk.name),
        distinctLocations = distinctLocations,
        stalkingReason = reason
    )

    private fun toPrivacyEmf(r: EmfReading) = PrivacyEmfReading(
        bxUt = r.bxUt, byUt = r.byUt, bzUt = r.bzUt,
        magnitudeUt = r.magnitudeUt, baselineUt = r.baselineUt,
        deltaUt = r.deltaUt, peakDeltaUt = r.peakDeltaUt, zScore = r.zScore,
        alertLevel = PrivacyEmfAlertLevel.valueOf(r.alertLevel.name),
        timestampMs = r.timestampMs
    )

    private fun toPrivacyIrFrame(res: IrFrameAnalysis) = PrivacyIrFrame(
        width = res.gridWidth,
        height = res.gridHeight,
        argbPixels = res.falseColorArgb,
        hotspotCount = res.hotspots.size,
        peakLuma = res.maxLuma,
        hotspots = res.hotspots.map { h ->
            PrivacyIrHotspot(
                xRatio = h.normX,
                yRatio = h.normY,
                peakLuma = (h.intensity01 * 255f).toInt().coerceIn(0, 255),
                radiusRatio = sqrt(h.areaRatio.coerceAtLeast(0f)).coerceIn(0.01f, 0.5f),
                severity = when {
                    h.confidencePercent >= 80 -> PrivacyIrHotspotSeverity.HIGH
                    h.confidencePercent >= 55 -> PrivacyIrHotspotSeverity.MEDIUM
                    else -> PrivacyIrHotspotSeverity.LOW
                }
            )
        },
        timestampMs = res.timestampMs
    )
}
