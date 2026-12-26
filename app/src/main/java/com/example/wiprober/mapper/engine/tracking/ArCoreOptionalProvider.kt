package com.example.wiprober.mapper.engine.tracking

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.TrackingMode
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Silent ARCore availability outcome (never triggers Play Store prompts). */
enum class ArCoreAvailability {
    AVAILABLE,
    CHECKING,
    NOT_IN_CLASSPATH,
    UNSUPPORTED_DEVICE,
    NOT_INSTALLED,
    CAMERA_PERMISSION_DENIED,
    FEATURE_DISABLED,
    ERROR
}

/** Normalized pose sample read from an optional ARCore session. */
data class ArCoreSample(
    val xM: Double,
    val yM: Double,
    val yawRad: Double,
    val health: ProviderHealth,
    val reason: TrackingFallbackReason?,
    val timestampMs: Long
)

/** User-facing 3-tier localization status and exact ARCore unavailability diagnostics. */
data class TrackingStatus(
    val activeSource: TrackingSource = TrackingSource.PDR,
    val requestedMode: TrackingMode = TrackingMode.AUTO_AR_VIO_PDR,
    val label: String = "PDR Inertiel",
    val activeFps: Float = 0f,
    val arCoreAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING,
    val arCoreReason: String? = null,
    val canInstallArServices: Boolean = false,
    val cameraPermissionMissing: Boolean = false
) {
    companion object {
        fun fromDiagnostics(
            diag: TrackingDiagnostics,
            probedAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING
        ): TrackingStatus {
            val label = when (diag.activeSource) {
                TrackingSource.ARCORE -> "ARCore Actif"
                TrackingSource.NATIVE_VIO -> "VIO Caméra Natif (sans ARCore)"
                TrackingSource.GPS -> "GPS Extérieur"
                TrackingSource.PDR -> "PDR Inertiel"
            }
            val fps = when (diag.activeSource) {
                TrackingSource.ARCORE -> diag.arStatus.fps
                TrackingSource.NATIVE_VIO -> diag.vioStatus.fps
                else -> 0f
            }
            val arReasonEnum = diag.arStatus.reason
            val camDenied = arReasonEnum == TrackingFallbackReason.CAMERA_PERMISSION_DENIED ||
                diag.vioStatus.reason == TrackingFallbackReason.CAMERA_PERMISSION_DENIED ||
                probedAvailability == ArCoreAvailability.CAMERA_PERMISSION_DENIED
            val notInstalled = arReasonEnum == TrackingFallbackReason.ARCORE_NOT_INSTALLED ||
                probedAvailability == ArCoreAvailability.NOT_INSTALLED
            val unsupported = arReasonEnum == TrackingFallbackReason.ARCORE_UNSUPPORTED_DEVICE ||
                probedAvailability == ArCoreAvailability.UNSUPPORTED_DEVICE
            val reasonText = when {
                diag.activeSource == TrackingSource.ARCORE -> null
                camDenied -> "Permission caméra requise"
                unsupported -> "Appareil non compatible ARCore"
                notInstalled -> "AR Services non installé"
                arReasonEnum == TrackingFallbackReason.ARCORE_NOT_IN_CLASSPATH -> "SDK ARCore absent"
                arReasonEnum == TrackingFallbackReason.ARCORE_TRACKING_LOST -> "Suivi ARCore perdu (relocalisation)"
                arReasonEnum == TrackingFallbackReason.ARCORE_SESSION_ERROR -> "Session ARCore indisponible (fallback VIO/PDR)"
                diag.vioStatus.reason == TrackingFallbackReason.VIO_LOW_LIGHT -> "Lumière faible (fallback PDR)"
                diag.vioStatus.reason == TrackingFallbackReason.VIO_LOW_TEXTURE -> "Surface sans texture (fallback PDR)"
                else -> null
            }
            return TrackingStatus(
                activeSource = diag.activeSource,
                requestedMode = diag.requestedMode.canonical(),
                label = label,
                activeFps = fps,
                arCoreAvailability = probedAvailability,
                arCoreReason = reasonText,
                canInstallArServices = notInstalled && diag.activeSource != TrackingSource.ARCORE,
                cameraPermissionMissing = camDenied
            )
        }
    }
}

/** Testable boundary for optional `com.google.ar:core`. */
interface ArCoreBridge {
    fun checkAvailabilitySilently(): ArCoreAvailability
    fun openSession(textureId: Int?): Boolean
    fun pollSample(nowMs: Long): ArCoreSample
    fun closeSession()
}

/**
 * Direct ARCore SDK bridge backed by a dedicated single-thread EGL14 pbuffer + OES texture context
 * so `Session(context)`, `configure()`, `resume()`, `update()`, `pause()`, and `close()` execute
 * safely on one GL thread without `MissingGlContextException` or forced Play Store prompts.
 */
class ArCoreSdkBridge(context: Context) : ArCoreBridge {
    private val appContext = context.applicationContext
    @Volatile private var arExecutor: ExecutorService? = null
    @Volatile private var session: Session? = null
    private var egl: HeadlessEglContext? = null

    override fun checkAvailabilitySilently(): ArCoreAvailability {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.ARCORE_SLAM)) {
            return ArCoreAvailability.FEATURE_DISABLED
        }
        return try {
            when (ArCoreApk.getInstance().checkAvailability(appContext)) {
                ArCoreApk.Availability.UNKNOWN_CHECKING -> ArCoreAvailability.CHECKING
                ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED,
                ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> ArCoreAvailability.NOT_INSTALLED
                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> ArCoreAvailability.UNSUPPORTED_DEVICE
                ArCoreApk.Availability.SUPPORTED_INSTALLED -> {
                    val camGranted = ContextCompat.checkSelfPermission(
                        appContext, Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    if (camGranted) ArCoreAvailability.AVAILABLE else ArCoreAvailability.CAMERA_PERMISSION_DENIED
                }
                else -> ArCoreAvailability.ERROR
            }
        } catch (_: ClassNotFoundException) {
            ArCoreAvailability.NOT_IN_CLASSPATH
        } catch (_: LinkageError) {
            ArCoreAvailability.NOT_IN_CLASSPATH
        } catch (t: Throwable) {
            CrashAndLogManager.w(TAG, "Silent ARCore availability check failed", t)
            ArCoreAvailability.ERROR
        }
    }

    override fun openSession(textureId: Int?): Boolean {
        closeSession()
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pinglynx-arcore").apply { isDaemon = true } }
        arExecutor = exec
        return runOnExecutor(exec) {
            try {
                val activeTexId = textureId ?: HeadlessEglContext.create().also { egl = it }.oesTextureId
                val s = Session(appContext)
                val cfg = Config(s).apply {
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    planeFindingMode = Config.PlaneFindingMode.DISABLED
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    focusMode = Config.FocusMode.AUTO
                }
                s.configure(cfg)
                s.setCameraTextureName(activeTexId)
                s.resume()
                session = s
                true
            } catch (e: UnavailableArcoreNotInstalledException) {
                CrashAndLogManager.w(TAG, "ARCore Services not installed", e); false
            } catch (e: UnavailableApkTooOldException) {
                CrashAndLogManager.w(TAG, "ARCore Services APK too old", e); false
            } catch (e: UnavailableDeviceNotCompatibleException) {
                CrashAndLogManager.w(TAG, "Device not compatible with ARCore", e); false
            } catch (e: UnavailableSdkTooOldException) {
                CrashAndLogManager.w(TAG, "ARCore SDK too old", e); false
            } catch (e: CameraNotAvailableException) {
                CrashAndLogManager.w(TAG, "Camera unavailable for ARCore", e); false
            } catch (e: SecurityException) {
                CrashAndLogManager.w(TAG, "Camera permission denied for ARCore", e); false
            } catch (e: LinkageError) {
                CrashAndLogManager.w(TAG, "ARCore native/class linkage unavailable", e); false
            } catch (t: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to open optional ARCore session", t); false
            }
        } ?: false.also { closeSession() }
    }

    override fun pollSample(nowMs: Long): ArCoreSample {
        val exec = arExecutor
        if (exec == null || session == null) {
            return ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.ARCORE_NOT_IN_CLASSPATH, nowMs)
        }
        return runOnExecutor(exec) {
            val active = session ?: return@runOnExecutor ArCoreSample(
                0.0, 0.0, 0.0, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.ARCORE_NOT_IN_CLASSPATH, nowMs
            )
            try {
                val frame = active.update()
                val camera = frame.camera
                when (camera.trackingState) {
                    TrackingState.TRACKING -> {
                        val pose = camera.pose
                        val tx = pose.tx().toDouble(); val tz = pose.tz().toDouble()
                        val qx = pose.qx().toDouble(); val qy = pose.qy().toDouble()
                        val qz = pose.qz().toDouble(); val qw = pose.qw().toDouble()
                        val yaw = normalizeAngleRad(atan2(2.0 * (qw * qy + qx * qz), 1.0 - 2.0 * (qy * qy + qz * qz)))
                        ArCoreSample(tx, -tz, yaw, ProviderHealth.TRACKING, null, nowMs)
                    }
                    TrackingState.PAUSED -> {
                        if (camera.trackingFailureReason == TrackingFailureReason.INSUFFICIENT_LIGHT) {
                            ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.LOW_LIGHT, TrackingFallbackReason.ARCORE_TRACKING_LOST, nowMs)
                        } else {
                            ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.ARCORE_TRACKING_LOST, nowMs)
                        }
                    }
                    else -> ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.ARCORE_TRACKING_LOST, nowMs)
                }
            } catch (e: CameraNotAvailableException) {
                CrashAndLogManager.w(TAG, "ARCore camera lost", e)
                ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.ERROR, TrackingFallbackReason.ARCORE_SESSION_ERROR, nowMs)
            } catch (t: Throwable) {
                CrashAndLogManager.w(TAG, "ARCore frame poll failed", t)
                ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.ERROR, TrackingFallbackReason.ARCORE_SESSION_ERROR, nowMs)
            }
        } ?: ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.ERROR, TrackingFallbackReason.ARCORE_SESSION_ERROR, nowMs)
    }

    override fun closeSession() {
        val exec = arExecutor ?: return
        arExecutor = null
        runOnExecutor(exec) {
            val active = session; session = null
            if (active != null) {
                runCatching { active.pause() }
                runCatching { active.close() }
            }
            egl?.release(); egl = null
        }
        exec.shutdown()
        runCatching { exec.awaitTermination(500L, TimeUnit.MILLISECONDS) }
    }

    private fun <T> runOnExecutor(exec: ExecutorService, block: () -> T): T? {
        if (exec.isShutdown) return null
        return try {
            val future: Future<T> = exec.submit(block)
            future.get(EXECUTOR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            CrashAndLogManager.w(TAG, "ARCore GL executor call failed", t)
            null
        }
    }

    /** Minimal headless 1x1 EGL14 pbuffer + external OES texture for ARCore camera frame binding. */
    private class HeadlessEglContext(
        private val display: EGLDisplay,
        private val context: EGLContext,
        private val surface: EGLSurface,
        val oesTextureId: Int
    ) {
        fun release() {
            runCatching {
                val tex = intArrayOf(oesTextureId)
                GLES20.glDeleteTextures(1, tex, 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }

        companion object {
            fun create(): HeadlessEglContext {
                val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(display != EGL14.EGL_NO_DISPLAY) { "No EGL display" }
                val version = IntArray(2)
                check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL init failed" }
                val cfgAttrs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numCfg = IntArray(1)
                check(EGL14.eglChooseConfig(display, cfgAttrs, 0, configs, 0, 1, numCfg, 0) && numCfg[0] > 0) { "EGL config failed" }
                val cfg = configs[0] ?: error("Null EGL config")
                val ctx = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                val surf = EGL14.eglCreatePbufferSurface(display, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                check(EGL14.eglMakeCurrent(display, surf, surf, ctx)) { "eglMakeCurrent failed" }
                val tex = IntArray(1)
                GLES20.glGenTextures(1, tex, 0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                return HeadlessEglContext(display, ctx, surf, tex[0])
            }
        }
    }

    private companion object {
        const val TAG = "ArCoreSdkBridge"
        const val EXECUTOR_TIMEOUT_MS = 2_500L
    }
}

/** Backwards-compatible alias for callers referencing the previous bridge class name. */
typealias ReflectiveArCoreBridge = ArCoreSdkBridge

/**
 * Tier-1 optional ARCore provider. Never prompts for Play Services install; emits [ProviderHealth.UNAVAILABLE]
 * cleanly when ARCore is absent, unsupported, or denied so Orchestrator falls back to Native VIO / PDR.
 */
class ArCoreOptionalProvider(
    private val bridge: ArCoreBridge,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clock: MillisClock = MillisClock { System.currentTimeMillis() }
) : TrackingProvider {

    constructor(context: Context, dispatchers: DispatcherProvider = DefaultDispatcherProvider) :
        this(ArCoreSdkBridge(context), dispatchers)

    override val source: TrackingSource = TrackingSource.ARCORE
    private val _pose = MutableStateFlow(Pose2D(source = TrackingSource.ARCORE))
    override val pose: StateFlow<Pose2D> = _pose.asStateFlow()
    private val _status = MutableStateFlow(ProviderStatus(TrackingSource.ARCORE, ProviderHealth.UNAVAILABLE))
    override val status: StateFlow<ProviderStatus> = _status.asStateFlow()

    @Volatile private var pendingTextureId: Int? = null
    private var pollJob: Job? = null
    private var lastRawX = Double.NaN
    private var lastRawY = Double.NaN
    private var totalDistanceM = 0.0

    fun checkAvailabilitySilently(): ArCoreAvailability {
        val avail = bridge.checkAvailabilitySilently()
        if (avail != ArCoreAvailability.AVAILABLE && avail != ArCoreAvailability.CHECKING &&
            _status.value.health != ProviderHealth.TRACKING
        ) {
            _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, mapFallback(avail))
        }
        return avail
    }

    fun bindCameraTextureName(textureId: Int) { pendingTextureId = textureId }

    override fun start(scope: CoroutineScope) {
        stop()
        pollJob = scope.launch(dispatchers.default) {
            _status.value = ProviderStatus(source, ProviderHealth.INITIALIZING)
            var availability = bridge.checkAvailabilitySilently()
            var retries = 0
            while (availability == ArCoreAvailability.CHECKING && retries < MAX_CHECKING_RETRIES && isActive) {
                delay(CHECK_RETRY_DELAY_MS)
                availability = bridge.checkAvailabilitySilently()
                retries++
            }
            if (availability != ArCoreAvailability.AVAILABLE) {
                _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, mapFallback(availability))
                return@launch
            }
            if (!bridge.openSession(pendingTextureId)) {
                _status.value = ProviderStatus(source, ProviderHealth.ERROR, TrackingFallbackReason.ARCORE_SESSION_ERROR)
                return@launch
            }
            while (isActive) {
                val sample = bridge.pollSample(clock.now())
                if (sample.health == ProviderHealth.TRACKING && sample.xM.isFinite() && sample.yM.isFinite() && sample.yawRad.isFinite()) {
                    if (!lastRawX.isNaN()) {
                        val step = hypot(sample.xM - lastRawX, sample.yM - lastRawY)
                        if (step.isFinite() && step <= MAX_STEP_JUMP_M) totalDistanceM += step
                    }
                    lastRawX = sample.xM; lastRawY = sample.yM
                    _pose.value = Pose2D(sample.xM, sample.yM, sample.yawRad, 0.95f, source, distanceM = totalDistanceM, timestampMs = sample.timestampMs)
                    _status.value = ProviderStatus(source, ProviderHealth.TRACKING, null, TARGET_FPS)
                } else {
                    _status.value = ProviderStatus(source, sample.health, sample.reason, 0f)
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    override fun stop() {
        pollJob?.cancel(); pollJob = null
        bridge.closeSession()
        lastRawX = Double.NaN; lastRawY = Double.NaN
    }

    override fun reset(xM: Double, yM: Double, yawRad: Double) {
        lastRawX = Double.NaN; lastRawY = Double.NaN; totalDistanceM = 0.0
        _pose.value = Pose2D(xM = xM, yM = yM, yawRad = normalizeAngleRad(yawRad), confidence = 0f, source = source)
    }

    override fun updateSettings(settings: MapperSettings) = Unit

    private fun mapFallback(availability: ArCoreAvailability): TrackingFallbackReason = when (availability) {
        ArCoreAvailability.NOT_IN_CLASSPATH -> TrackingFallbackReason.ARCORE_NOT_IN_CLASSPATH
        ArCoreAvailability.UNSUPPORTED_DEVICE -> TrackingFallbackReason.ARCORE_UNSUPPORTED_DEVICE
        ArCoreAvailability.NOT_INSTALLED -> TrackingFallbackReason.ARCORE_NOT_INSTALLED
        ArCoreAvailability.CAMERA_PERMISSION_DENIED -> TrackingFallbackReason.CAMERA_PERMISSION_DENIED
        ArCoreAvailability.FEATURE_DISABLED, ArCoreAvailability.CHECKING, ArCoreAvailability.ERROR -> TrackingFallbackReason.ARCORE_SESSION_ERROR
        ArCoreAvailability.AVAILABLE -> TrackingFallbackReason.ARCORE_TRACKING_LOST
    }

    companion object {
        const val ARCORE_SERVICES_PACKAGE = "com.google.ar.core"
        const val ARCORE_PLAY_WEB_URL = "https://play.google.com/store/apps/details?id=com.google.ar.core"
        private const val MAX_CHECKING_RETRIES = 5
        private const val CHECK_RETRY_DELAY_MS = 200L
        private const val POLL_INTERVAL_MS = 66L
        private const val TARGET_FPS = 15f
        private const val MAX_STEP_JUMP_M = 3.0

        suspend fun probeAvailability(
            context: Context,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): ArCoreAvailability = withContext(dispatchers.io) {
            val bridge = ArCoreSdkBridge(context)
            var avail = bridge.checkAvailabilitySilently()
            var retries = 0
            while (avail == ArCoreAvailability.CHECKING && retries < MAX_CHECKING_RETRIES) {
                delay(CHECK_RETRY_DELAY_MS)
                avail = bridge.checkAvailabilitySilently()
                retries++
            }
            avail
        }

        fun buildOptionalInstallIntent(): Intent =
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$ARCORE_SERVICES_PACKAGE"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
