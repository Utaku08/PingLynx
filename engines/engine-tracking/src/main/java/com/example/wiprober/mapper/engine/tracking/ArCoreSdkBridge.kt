package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.Surface
import android.view.WindowManager
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.flags.FeatureFlags
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig as EglConfigKhronos
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlinx.coroutines.Job

/** Normalized pose sample read from an optional ARCore session. */
data class ArCoreSample(
    val xM: Double,
    val yM: Double,
    val yawRad: Double,
    val health: ProviderHealth,
    val reason: TrackingFallbackReason?,
    val timestampMs: Long
)

/** Testable boundary for optional `com.google.ar:core`. */
interface ArCoreBridge {
    fun checkAvailabilitySilently(): ArCoreAvailability
    fun openSession(textureId: Int?): Boolean
    fun pollSample(nowMs: Long): ArCoreSample
    /** Non-blocking teardown trigger — MUST return immediately without stalling MainThread. */
    fun closeSession()
    /** Suspends off MainThread until any in-flight native session teardown completes. */
    suspend fun closeSessionAndAwait() { closeSession() }
}

/**
 * Direct ARCore SDK bridge backed by a dedicated single-thread EGL14 pbuffer + OES texture context.
 *
 * Teardown is dispatched asynchronously onto a dedicated `SafeCoroutineScope(dispatchers.io)`
 * so `closeSession()` returns in `<1 ms` and never triggers the v3.0.1 3.0s MainThread ANR.
 */
class ArCoreSdkBridge(
    context: Context,
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : ArCoreBridge {

    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val teardownScope = SafeCoroutineScope("ArCoreSdkBridgeTeardown", dispatchers.io)

    @Volatile private var arExecutor: ExecutorService? = null
    @Volatile private var session: Session? = null
    @Volatile private var egl: HeadlessEglContext? = null
    @Volatile private var pendingTeardownJob: Job? = null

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
                    when (accessGuard.check(AccessCapability.CAMERA)) {
                        AccessCheckResult.Granted -> ArCoreAvailability.AVAILABLE
                        is AccessCheckResult.Denied -> ArCoreAvailability.CAMERA_PERMISSION_DENIED
                    }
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
        val priorTeardown = synchronized(stateLock) { pendingTeardownJob }
        if (priorTeardown != null && priorTeardown.isActive) {
            CrashAndLogManager.w(TAG, "Previous ARCore teardown still running; deferring openSession")
            return false
        }
        val liveHost = ArCoreLiveSurfaceBridge.currentHost()
        if (liveHost != null) {
            val tex = textureId ?: liveHost.oesTextureId.get().takeIf { it > 0 }
            if (tex != null) {
                return openLiveSession(liveHost, tex)
            }
        }
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pinglynx-arcore").apply { isDaemon = true } }
        synchronized(stateLock) { arExecutor = exec }
        val opened = runOnExecutor(exec) {
            try {
                val activeTexId = textureId ?: HeadlessEglContext.create().also { egl = it }.oesTextureId
                val s = Session(appContext)
                val cfg = Config(s).apply {
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    planeFindingMode = runCatching { Config.PlaneFindingMode.VERTICAL }.getOrDefault(Config.PlaneFindingMode.DISABLED)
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
        } ?: false
        if (!opened) closeSession()
        return opened
    }

    private fun openLiveSession(liveHost: ArCoreLiveSurfaceBridge.Host, textureId: Int): Boolean {
        return try {
            val s = Session(appContext)
            val cfg = Config(s).apply {
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                lightEstimationMode = Config.LightEstimationMode.DISABLED
                focusMode = Config.FocusMode.AUTO
            }
            s.configure(cfg)
            s.setCameraTextureName(textureId)
            s.resume()
            session = s
            ArCoreLiveSurfaceBridge.attachSession(s)
            true
        } catch (t: Throwable) {
            CrashAndLogManager.w(TAG, "Failed to open live ARCore session; falling back", t)
            ArCoreLiveSurfaceBridge.attachSession(null)
            closeSession()
            false
        }
    }

    override fun pollSample(nowMs: Long): ArCoreSample {
        if (ArCoreLiveSurfaceBridge.hasActiveSession()) {
            val live = ArCoreLiveSurfaceBridge.latestLiveSample.get()
            if (live != null) return live.copy(timestampMs = nowMs)
        }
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
                        val health = if (camera.trackingFailureReason == TrackingFailureReason.INSUFFICIENT_LIGHT) {
                            ProviderHealth.LOW_LIGHT
                        } else {
                            ProviderHealth.TRACKING_LOST
                        }
                        ArCoreSample(0.0, 0.0, 0.0, health, TrackingFallbackReason.ARCORE_TRACKING_LOST, nowMs)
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

    /** Schedules GL & native ARCore session teardown asynchronously on [Dispatchers.IO]. */
    override fun closeSession() {
        scheduleTeardown()
    }

    override suspend fun closeSessionAndAwait() {
        scheduleTeardown()?.join()
    }

    private fun scheduleTeardown(): Job? = synchronized(stateLock) {
        val exec = arExecutor
        val activeSession = session
        val activeEgl = egl
        ArCoreLiveSurfaceBridge.attachSession(null)
        if (exec == null && activeSession == null && activeEgl == null) {
            return@synchronized pendingTeardownJob
        }
        arExecutor = null
        session = null
        egl = null
        val job = teardownScope.launchSafe {
            if (exec != null) {
                runOnExecutor(exec) {
                    if (activeSession != null) {
                        runCatching { activeSession.pause() }
                        runCatching { activeSession.close() }
                    }
                    activeEgl?.release()
                }
                exec.shutdown()
                runCatching { exec.awaitTermination(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            } else {
                if (activeSession != null) {
                    runCatching { activeSession.pause() }
                    runCatching { activeSession.close() }
                }
                activeEgl?.release()
            }
        }
        pendingTeardownJob = job
        job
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
        const val SHUTDOWN_TIMEOUT_MS = 500L
    }
}

/** Backwards-compatible alias for callers referencing the previous bridge class name. */
typealias ReflectiveArCoreBridge = ArCoreSdkBridge

/** Vertical plane segment extracted passively from ARCore `Plane.Type.VERTICAL`. */
data class ArVerticalWall(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

/**
 * Shared zero-allocation bridge letting a fullscreen [GLSurfaceView] render the live ARCore
 * camera stream behind the transparent Compose Wi-Fi overlay while publishing poses off-MainThread.
 */
object ArCoreLiveSurfaceBridge {
    private const val TAG = "ArCoreLiveSurface"

    class Host(val queueEvent: ((() -> Unit) -> Unit)? = null) {
        val oesTextureId = AtomicInteger(-1)
    }

    private val activeHost = AtomicReference<Host?>(null)
    private val activeSession = AtomicReference<Session?>(null)
    val latestLiveSample = AtomicReference<ArCoreSample?>(null)
    val latestVerticalWalls = AtomicReference<List<ArVerticalWall>>(emptyList())

    fun attachHost(host: Host?) {
        activeHost.set(host)
        if (host == null) {
            latestLiveSample.set(null)
            latestVerticalWalls.set(emptyList())
        }
    }

    fun currentHost(): Host? = activeHost.get()
    fun attachSession(session: Session?) {
        activeSession.set(session)
        if (session == null) latestVerticalWalls.set(emptyList())
    }
    fun hasActiveSession(): Boolean = activeSession.get() != null

    /** Creates a GLES 2.0 fullscreen camera quad renderer with pre-allocated buffers (0 frame allocs). */
    fun createCameraRenderer(context: Context, host: Host): GLSurfaceView.Renderer =
        ArCoreCameraRenderer(context.applicationContext, host)

    private class ArCoreCameraRenderer(
        private val appContext: Context,
        private val host: Host
    ) : GLSurfaceView.Renderer {
        private val quadCoords: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTS.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(QUAD_VERTS); position(0) }
        private val texCoords: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTS.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        private var program = 0
        private var posHandle = 0
        private var uvHandle = 0
        private var viewW = 1
        private var viewH = 1
        private var texId = -1
        private var frameCounter = 0

        override fun onSurfaceCreated(gl: GL10?, config: EglConfigKhronos?) {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            texId = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            host.oesTextureId.set(texId)
            program = buildShaderProgram()
            posHandle = GLES20.glGetAttribLocation(program, "a_Position")
            uvHandle = GLES20.glGetAttribLocation(program, "a_TexCoord")
            activeSession.get()?.let { s -> runCatching { s.setCameraTextureName(texId) } }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width.coerceAtLeast(1)
            viewH = height.coerceAtLeast(1)
            GLES20.glViewport(0, 0, viewW, viewH)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val s = activeSession.get() ?: return
            try {
                val rot = currentDisplayRotation()
                s.setDisplayGeometry(rot, viewW, viewH)
                val frame = s.update()
                val cam = frame.camera
                val nowMs = System.currentTimeMillis()
                val sample = when (cam.trackingState) {
                    TrackingState.TRACKING -> {
                        val p = cam.pose
                        val qx = p.qx().toDouble(); val qy = p.qy().toDouble()
                        val qz = p.qz().toDouble(); val qw = p.qw().toDouble()
                        val yaw = normalizeAngleRad(atan2(2.0 * (qw * qy + qx * qz), 1.0 - 2.0 * (qy * qy + qz * qz)))
                        ArCoreSample(p.tx().toDouble(), -p.tz().toDouble(), yaw, ProviderHealth.TRACKING, null, nowMs)
                    }
                    TrackingState.PAUSED -> ArCoreSample(
                        0.0, 0.0, 0.0,
                        if (cam.trackingFailureReason == TrackingFailureReason.INSUFFICIENT_LIGHT) ProviderHealth.LOW_LIGHT else ProviderHealth.TRACKING_LOST,
                        TrackingFallbackReason.ARCORE_TRACKING_LOST, nowMs
                    )
                    else -> ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.ARCORE_TRACKING_LOST, nowMs)
                }
                latestLiveSample.set(sample)
                if (cam.trackingState == TrackingState.TRACKING && (++frameCounter % 15 == 0)) {
                    val walls = ArrayList<ArVerticalWall>(16)
                    for (plane in s.getAllTrackables(Plane::class.java)) {
                        if (walls.size >= 32) break
                        if (plane.type != Plane.Type.VERTICAL || plane.trackingState != TrackingState.TRACKING) continue
                        val half = plane.extentX * 0.5f
                        if (half < 0.3f) continue
                        val p = plane.centerPose
                        val dir = p.xAxis
                        val cx = p.tx()
                        val cz = p.tz()
                        val dx = dir[0] * half
                        val dz = dir[2] * half
                        walls += ArVerticalWall(cx - dx, -(cz - dz), cx + dx, -(cz + dz))
                    }
                    if (walls.isNotEmpty()) latestVerticalWalls.set(walls)
                }
                quadCoords.position(0)
                texCoords.position(0)
                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quadCoords,
                    Coordinates2d.TEXTURE_NORMALIZED, texCoords
                )
                drawQuad()
            } catch (t: Throwable) {
                CrashAndLogManager.w(TAG, "ARCore live frame render failed", t)
            }
        }

        private fun drawQuad() {
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            quadCoords.position(0)
            texCoords.position(0)
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
            GLES20.glVertexAttribPointer(uvHandle, 2, GLES20.GL_FLOAT, false, 0, texCoords)
            GLES20.glEnableVertexAttribArray(posHandle)
            GLES20.glEnableVertexAttribArray(uvHandle)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(posHandle)
            GLES20.glDisableVertexAttribArray(uvHandle)
        }

        @Suppress("DEPRECATION")
        private fun currentDisplayRotation(): Int =
            runCatching { appContext.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation ?: Surface.ROTATION_0 }
                .getOrDefault(Surface.ROTATION_0)

        private fun buildShaderProgram(): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERT_SHADER)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAG_SHADER)
            return GLES20.glCreateProgram().also { prog ->
                GLES20.glAttachShader(prog, vs)
                GLES20.glAttachShader(prog, fs)
                GLES20.glLinkProgram(prog)
            }
        }

        private fun compileShader(type: Int, src: String): Int = GLES20.glCreateShader(type).also { s ->
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
        }
    }

    private val QUAD_VERTS = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private const val VERT_SHADER =
        "attribute vec4 a_Position; attribute vec2 a_TexCoord; varying vec2 v_TexCoord; " +
            "void main(){ gl_Position = a_Position; v_TexCoord = a_TexCoord; }"
    private const val FRAG_SHADER =
        "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; varying vec2 v_TexCoord; uniform samplerExternalOES sTexture; " +
            "void main(){ gl_FragColor = texture2D(sTexture, v_TexCoord); }"
}
