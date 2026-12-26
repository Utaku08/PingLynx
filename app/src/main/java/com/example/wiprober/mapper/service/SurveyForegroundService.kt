package com.example.wiprober.mapper.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.wiprober.MainActivity
import com.example.wiprober.R
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.mapper.engine.ArSlamTracker
import com.example.wiprober.mapper.engine.CellTech
import com.example.wiprober.mapper.engine.PositioningEngine
import com.example.wiprober.mapper.engine.RadioSnapshotEngine
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.SessionSampleRecord
import com.example.wiprober.mapper.engine.SlamPose
import com.example.wiprober.mapper.engine.SlamTrackingMode
import com.example.wiprober.mapper.engine.SurveySessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Immutable telemetry snapshot exposed by [SurveyForegroundService]. */
data class SurveyServiceState(
    val isRunning: Boolean = false,
    val sessionId: String? = null,
    val sampleCount: Long = 0L,
    val stepCount: Int = 0,
    val distanceMeters: Double = 0.0,
    val trackingMode: SlamTrackingMode = SlamTrackingMode.PDR_FALLBACK,
    val currentBssid: String? = null,
    val currentSsid: String? = null,
    val currentWifiDbm: Int? = null,
    val currentCellLabel: String? = null,
    val currentCellDbm: Int? = null,
    val stealthDimLockEnabled: Boolean = false,
    val latestPose: SlamPose? = null,
    val latestSample: RfSample? = null
)

/**
 * Android 11+ foreground service (`location|camera`) keeping RF scan + SLAM/PDR alive
 * with non-blocking NDJSON streaming, WakeLock safety, and interruptible Stealth controls.
 */
class SurveyForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): SurveyForegroundService = this@SurveyForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var notificationManager: NotificationManager
    private lateinit var radioEngine: RadioSnapshotEngine
    private lateinit var positioningEngine: PositioningEngine
    private lateinit var arSlamTracker: ArSlamTracker
    @Volatile private var sessionStore: SurveySessionStore? = null

    private var trackingJob: Job? = null
    private val stopping = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeSessionId: String? = null
    private var trackingStarted = false
    private var lastNotificationMs = 0L

    val state: StateFlow<SurveyServiceState> get() = liveState

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.mapper_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.mapper_notif_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(ch)
        radioEngine = RadioSnapshotEngine(this)
        positioningEngine = PositioningEngine(this)
        arSlamTracker = ArSlamTracker(this, positioningEngine)
    }

    private fun getOrCreateSessionStore(): SurveySessionStore =
        sessionStore ?: synchronized(this) {
            sessionStore ?: SurveySessionStore(File(filesDir, "mapper_sessions")).also { sessionStore = it }
        }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = when (intent?.action) {
        ACTION_STOP_SURVEY -> {
            stopSurveyAndSelf()
            START_NOT_STICKY
        }
        ACTION_EXIT_STEALTH, ACTION_TOGGLE_STEALTH, ACTION_SET_STEALTH -> {
            if (!FeatureFlags.STEALTH_SCAN_ENABLED) {
                _liveState.value = _liveState.value.copy(stealthDimLockEnabled = false)
                if (trackingStarted) START_STICKY else START_NOT_STICKY
            } else {
                val target = when (intent.action) {
                    ACTION_EXIT_STEALTH -> false
                    ACTION_TOGGLE_STEALTH -> !_liveState.value.stealthDimLockEnabled
                    else -> intent.getBooleanExtra(EXTRA_STEALTH_ENABLED, false)
                }
                setStealthEnabled(target)
                START_STICKY
            }
        }
        else -> {
            val useCamera = intent?.getBooleanExtra(EXTRA_USE_CAMERA_FGS, true) ?: true
            val fgsType = resolveForegroundServiceType(useCamera)
            val started = if (fgsType == 0) {
                false
            } else {
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(_liveState.value), fgsType)
                    true
                } catch (error: Throwable) {
                    CrashAndLogManager.e(TAG, "Failed to enter foreground", error)
                    false
                }
            }
            if (!started) {
                stopSelf()
                START_NOT_STICKY
            } else {
                if (!trackingStarted) {
                    activeSessionId = intent?.getStringExtra(EXTRA_SESSION_ID)
                    val intervalMs = intent?.getLongExtra(EXTRA_SAMPLE_INTERVAL_MS, 1_000L)
                        ?.coerceAtLeast(250L) ?: 1_000L
                    startTrackingLoops(intervalMs)
                }
                START_STICKY
            }
        }
    }

    private fun resolveForegroundServiceType(useCamera: Boolean): Int {
        var mask = 0
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (useCamera && cam) mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        return mask
    }

    private fun acquireWakeLockSafely() {
        if (!FeatureFlags.STEALTH_SCAN_ENABLED) return
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (wakeLock?.isHeld == true) return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(MAX_WAKELOCK_MS)
            }
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "Failed to acquire WakeLock", error)
        }
    }

    private fun releaseWakeLockSafely() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "Failed to release WakeLock", error)
        } finally {
            wakeLock = null
        }
    }

    private fun startTrackingLoops(intervalMs: Long) {
        stopping.set(false)
        trackingStarted = true
        trackingJob?.cancel()
        acquireWakeLockSafely()
        _liveState.value = _liveState.value.copy(
            isRunning = true,
            sessionId = activeSessionId,
            sampleCount = 0L,
            stealthDimLockEnabled = false
        )
        arSlamTracker.start(serviceScope, startPdrEngine = true)
        trackingJob = serviceScope.launch {
            launch {
                arSlamTracker.pose.collect { pose ->
                    val next = _liveState.value.copy(
                        stepCount = pose.stepCount,
                        distanceMeters = pose.totalDistanceMeters,
                        trackingMode = pose.mode,
                        latestPose = pose
                    )
                    _liveState.value = next
                    maybeNotify(next, force = false)
                }
            }
            launch {
                radioEngine.observe(intervalMs).collect { sample ->
                    val wifi = sample.wifi.firstOrNull { it.isConnected } ?: sample.wifi.firstOrNull()
                    val cell = sample.cells.firstOrNull { it.isRegistered } ?: sample.cells.firstOrNull()
                    val seq = _liveState.value.sampleCount + 1L
                    val cellLabel = when (cell?.tech) {
                        CellTech.NR_5G -> "5G"
                        CellTech.LTE_4G -> "LTE"
                        CellTech.GSM -> "GSM"
                        null -> null
                    }
                    val pose = _liveState.value.latestPose
                    val next = _liveState.value.copy(
                        sampleCount = seq,
                        currentBssid = wifi?.bssid,
                        currentSsid = wifi?.ssid?.ifBlank { null },
                        currentWifiDbm = wifi?.rssiDbm,
                        currentCellLabel = cellLabel,
                        currentCellDbm = cell?.primarySignalDbm,
                        latestSample = sample
                    )
                    _liveState.value = next
                    activeSessionId?.let { id ->
                        val record = SessionSampleRecord(
                            seq = seq,
                            localX = pose?.xMeters ?: 0.0,
                            localY = pose?.yMeters ?: 0.0,
                            headingRad = pose?.yawRad ?: 0.0,
                            sample = sample
                        )
                        try {
                            withContext(Dispatchers.IO) { getOrCreateSessionStore().enqueueSample(id, record) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            CrashAndLogManager.w(TAG, "Failed to enqueue RF sample", error)
                        }
                    }
                    maybeNotify(next, force = false)
                }
            }
        }
    }

    private fun setStealthEnabled(enabled: Boolean) {
        val next = _liveState.value.copy(stealthDimLockEnabled = enabled && FeatureFlags.STEALTH_SCAN_ENABLED)
        _liveState.value = next
        maybeNotify(next, force = true)
    }

    private fun stopSurveyAndSelf() {
        if (!stopping.compareAndSet(false, true)) return
        trackingJob?.cancel()
        trackingJob = null
        trackingStarted = false
        arSlamTracker.stop(stopPdrEngine = true)
        _liveState.value = _liveState.value.copy(isRunning = false, stealthDimLockEnabled = false)
        releaseWakeLockSafely()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        val store = sessionStore
        sessionStore = null
        serviceScope.launch(Dispatchers.IO) {
            try {
                store?.closeAndFlush()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to flush/close session store", error)
            } finally {
                stopSelf()
            }
        }
    }

    private fun maybeNotify(snapshot: SurveyServiceState, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationMs < 900L) return
        lastNotificationMs = now
        notificationManager.notify(NOTIFICATION_ID, buildNotification(snapshot))
    }

    private fun buildNotification(s: SurveyServiceState): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        val stealthPi = if (s.stealthDimLockEnabled) {
            PendingIntent.getService(this, 13, exitStealthIntent(this), flags)
        } else {
            PendingIntent.getService(this, 11, toggleStealthIntent(this), flags)
        }
        val stopPi = PendingIntent.getService(this, 12, stopIntent(this), flags)

        val mode = getString(
            if (s.trackingMode == SlamTrackingMode.ARCORE_VIO) R.string.mapper_mode_arcore
            else R.string.mapper_mode_pdr
        )
        val title = if (s.stealthDimLockEnabled) getString(R.string.mapper_notif_title_stealth)
        else getString(R.string.mapper_notif_title, mode)
        val summary = getString(R.string.mapper_notif_summary, s.sampleCount, s.stepCount, s.distanceMeters)
        val none = getString(R.string.mapper_signal_none)
        val wifiText = s.currentWifiDbm?.let { "${s.currentSsid ?: s.currentBssid?.takeLast(8) ?: "AP"} $it dBm" } ?: none
        val cellText = s.currentCellDbm?.let { "${s.currentCellLabel ?: "GSM"} $it dBm" } ?: none
        val radioLine = getString(R.string.mapper_notif_radio, wifiText, cellText)
        val stealthLabel = getString(
            if (s.stealthDimLockEnabled) R.string.mapper_action_stealth_off
            else R.string.mapper_action_stealth_on
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$radioLine"))
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (FeatureFlags.STEALTH_SCAN_ENABLED) {
            builder.addAction(0, stealthLabel, stealthPi)
        }
        return builder
            .addAction(0, getString(R.string.mapper_action_stop), stopPi)
            .build()
    }

    override fun onDestroy() {
        try {
            trackingJob?.cancel()
            trackingJob = null
            arSlamTracker.stop(stopPdrEngine = true)
            _liveState.value = _liveState.value.copy(isRunning = false, stealthDimLockEnabled = false)
            if (!stopping.get()) {
                val store = sessionStore
                sessionStore = null
                if (store != null) {
                    try {
                        store.close()
                    } catch (error: Throwable) {
                        CrashAndLogManager.w(TAG, "Failed to close session store on destroy", error)
                    }
                }
            }
        } finally {
            releaseWakeLockSafely()
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SurveyForegroundService"
        const val CHANNEL_ID = "wiprober_mapper_survey"
        const val NOTIFICATION_ID = 4207
        const val ACTION_START_SURVEY = "com.example.wiprober.mapper.START_SURVEY"
        const val ACTION_STOP_SURVEY = "com.example.wiprober.mapper.STOP_SURVEY"
        const val ACTION_TOGGLE_STEALTH = "com.example.wiprober.mapper.TOGGLE_STEALTH"
        const val ACTION_EXIT_STEALTH = "com.example.wiprober.mapper.EXIT_STEALTH"
        const val ACTION_SET_STEALTH = "com.example.wiprober.mapper.SET_STEALTH"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_SAMPLE_INTERVAL_MS = "sample_interval_ms"
        const val EXTRA_USE_CAMERA_FGS = "use_camera_fgs"
        const val EXTRA_STEALTH_ENABLED = "stealth_enabled"
        private const val WAKELOCK_TAG = "PingLynx:MapperSurvey"
        private const val MAX_WAKELOCK_MS = 2 * 60 * 60 * 1_000L

        private val _liveState = MutableStateFlow(SurveyServiceState())
        val liveState: StateFlow<SurveyServiceState> = _liveState.asStateFlow()

        fun startIntent(
            context: Context,
            sessionId: String? = null,
            sampleIntervalMs: Long = 1_000L,
            useCamera: Boolean = true
        ): Intent = Intent(context, SurveyForegroundService::class.java).apply {
            action = ACTION_START_SURVEY
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_SAMPLE_INTERVAL_MS, sampleIntervalMs)
            putExtra(EXTRA_USE_CAMERA_FGS, useCamera)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, SurveyForegroundService::class.java).setAction(ACTION_STOP_SURVEY)

        fun toggleStealthIntent(context: Context): Intent =
            Intent(context, SurveyForegroundService::class.java).setAction(ACTION_TOGGLE_STEALTH)

        fun exitStealthIntent(context: Context): Intent =
            Intent(context, SurveyForegroundService::class.java).setAction(ACTION_EXIT_STEALTH)
    }
}
