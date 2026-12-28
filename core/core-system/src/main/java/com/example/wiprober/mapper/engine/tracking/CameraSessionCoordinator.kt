package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Single authoritative owner of the device camera HAL managed by [CameraSessionCoordinator]. */
enum class CameraSessionOwner {
    NONE,
    CAMERAX_PREVIEW_ONLY,
    CAMERAX_VIO,
    CAMERAX_IR,
    ARCORE
}

/** Configuration for binding CameraX [ImageAnalysis] inside the single atomic session. */
data class VioAnalysisRequest(
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val executor: Executor,
    val analyzer: ImageAnalysis.Analyzer
)

/**
 * Pure testable seam around `ProcessCameraProvider`.
 * Implementations must guarantee atomic single-session binding (`Preview? + ImageAnalysis?`)
 * and complete `unbindAll()` before returning so ARCore/VIO/IR never race on the camera HAL.
 */
interface CameraXGateway {
    suspend fun bindSingleSession(
        lifecycleToken: Any,
        previewSurface: Any?,
        vioRequest: VioAnalysisRequest?
    ): AppResult<Unit>

    suspend fun unbindAll(): AppResult<Unit>
}

/** Android CameraX implementation executing all provider mutations on `dispatchers.mainImmediate`. */
class AndroidCameraXGateway(
    context: Context,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : CameraXGateway {
    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    @Volatile private var cachedProvider: ProcessCameraProvider? = null

    override suspend fun bindSingleSession(
        lifecycleToken: Any,
        previewSurface: Any?,
        vioRequest: VioAnalysisRequest?
    ): AppResult<Unit> = withContext(dispatchers.mainImmediate) {
        val owner = lifecycleToken as? LifecycleOwner
            ?: return@withContext AppResult.Failure(ErrorCode.INVALID_INPUT, "Invalid LifecycleOwner token")
        val surfaceProvider = previewSurface as? Preview.SurfaceProvider
        val provider = when (val res = resolveProvider()) {
            is AppResult.Success -> res.value
            is AppResult.Failure -> return@withContext res
        }
        try {
            val useCases = ArrayList<UseCase>(2)
            if (surfaceProvider != null) {
                useCases.add(Preview.Builder().build().also { it.setSurfaceProvider(surfaceProvider) })
            }
            if (vioRequest != null) {
                val selector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(vioRequest.width, vioRequest.height),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .setResolutionSelector(selector)
                    .build()
                analysis.setAnalyzer(vioRequest.executor, vioRequest.analyzer)
                useCases.add(analysis)
            }
            provider.unbindAll()
            if (useCases.isNotEmpty()) {
                provider.bindToLifecycle(
                    owner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    *useCases.toTypedArray()
                )
            }
            AppResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            CrashAndLogManager.w(TAG, "CameraX session mutation failed", t)
            AppResult.Failure(ErrorCode.CAMERA_HAL_BUSY, t.message ?: "CameraX bind failed", t)
        }
    }

    override suspend fun unbindAll(): AppResult<Unit> = withContext(dispatchers.mainImmediate) {
        val provider = cachedProvider ?: return@withContext AppResult.Success(Unit)
        try {
            provider.unbindAll()
            AppResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            CrashAndLogManager.w(TAG, "CameraX unbindAll failed", t)
            AppResult.Failure(ErrorCode.CAMERA_HAL_BUSY, t.message ?: "CameraX unbind failed", t)
        }
    }

    private suspend fun resolveProvider(): AppResult<ProcessCameraProvider> {
        cachedProvider?.let { return AppResult.Success(it) }
        return suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(appContext)
            future.addListener({
                if (!cont.isActive) return@addListener
                try {
                    val provider = future.get()
                    cachedProvider = provider
                    cont.resume(AppResult.Success(provider))
                } catch (e: CancellationException) {
                    cont.cancel(e)
                } catch (t: Throwable) {
                    CrashAndLogManager.w(TAG, "ProcessCameraProvider unavailable", t)
                    cont.resume(AppResult.Failure(ErrorCode.CAMERA_HAL_BUSY, t.message ?: "CameraX unavailable", t))
                }
            }, mainExecutor)
        }
    }

    private companion object {
        const val TAG = "AndroidCameraXGateway"
    }
}

/**
 * Single mutex-guarded authority over the device camera HAL shared by M3 (ARCore/VIO) and M5 (IR).
 *
 * Guarantees:
 * 1. CameraX `Preview` + `ImageAnalysis` are always bound in ONE atomic `bindToLifecycle` call.
 * 2. `acquireForArCore()` cleanly unbinds CameraX and awaits completion BEFORE ARCore opens Camera2.
 * 3. `acquireForVio()` refuses to bind while ARCore or IR owns the camera (`ErrorCode.CAMERA_HAL_BUSY`).
 * 4. `acquireForIr()` refuses to bind while ARCore or VIO owns the camera (`ErrorCode.CAMERA_HAL_BUSY`).
 * 5. `releaseArCore()` reconciles back to any waiting VIO/IR/Preview session automatically.
 */
class CameraSessionCoordinator(
    private val accessGuard: RuntimeAccessGuard,
    private val gateway: CameraXGateway,
    dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : Closeable {

    constructor(
        context: Context,
        accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
        dispatchers: DispatcherProvider = DefaultDispatcherProvider
    ) : this(accessGuard, AndroidCameraXGateway(context, dispatchers), dispatchers)

    private val mutex = Mutex()
    private val scope = SafeCoroutineScope("CameraSessionCoordinator", dispatchers.default)

    private val _owner = MutableStateFlow(CameraSessionOwner.NONE)
    val owner: StateFlow<CameraSessionOwner> = _owner.asStateFlow()

    private var lifecycleRef: WeakReference<Any>? = null
    private var previewSurfaceRef: WeakReference<Any>? = null
    private var vioRequest: VioAnalysisRequest? = null
    private var irRequest: VioAnalysisRequest? = null
    private var arCoreRequested: Boolean = false

    suspend fun attachLifecycleOwner(owner: LifecycleOwner?) = mutex.withLock {
        lifecycleRef = owner?.let(::WeakReference)
        reconcileLocked()
    }

    fun attachLifecycleOwnerAsync(owner: LifecycleOwner?) {
        scope.launchSafe { attachLifecycleOwner(owner) }
    }

    suspend fun bindPreviewSurface(provider: Preview.SurfaceProvider?) = mutex.withLock {
        previewSurfaceRef = provider?.let(::WeakReference)
        reconcileLocked()
    }

    fun bindPreviewSurfaceAsync(provider: Preview.SurfaceProvider?) {
        scope.launchSafe { bindPreviewSurface(provider) }
    }

    /** Public test seam for pure-JVM unit tests in M3 and M5 without Android framework mocks. */
    suspend fun attachSessionTokensForTest(lifecycleToken: Any?, previewToken: Any?) = mutex.withLock {
        lifecycleRef = lifecycleToken?.let(::WeakReference)
        previewSurfaceRef = previewToken?.let(::WeakReference)
        reconcileLocked()
    }

    suspend fun acquireForVio(request: VioAnalysisRequest): AppResult<Unit> {
        val gate = accessGuard.check(AccessCapability.CAMERA)
        if (gate is AccessCheckResult.Denied) return gate.toFailure()
        return mutex.withLock {
            if (arCoreRequested || irRequest != null ||
                _owner.value == CameraSessionOwner.ARCORE || _owner.value == CameraSessionOwner.CAMERAX_IR
            ) {
                return@withLock AppResult.Failure(ErrorCode.CAMERA_HAL_BUSY, "Camera HAL busy (${_owner.value})")
            }
            vioRequest = request
            reconcileLocked()
        }
    }

    suspend fun releaseVio(): AppResult<Unit> = mutex.withLock {
        vioRequest = null
        reconcileLocked()
    }

    fun releaseVioAsync() {
        scope.launchSafe { releaseVio() }
    }

    /** Acquires CameraX ImageAnalysis for M5 IR hotspot detection under the shared HAL mutex. */
    suspend fun acquireForIr(request: VioAnalysisRequest): AppResult<Unit> {
        val gate = accessGuard.check(AccessCapability.CAMERA)
        if (gate is AccessCheckResult.Denied) return gate.toFailure()
        return mutex.withLock {
            if (arCoreRequested || vioRequest != null ||
                _owner.value == CameraSessionOwner.ARCORE || _owner.value == CameraSessionOwner.CAMERAX_VIO
            ) {
                return@withLock AppResult.Failure(ErrorCode.CAMERA_HAL_BUSY, "Camera HAL busy (${_owner.value})")
            }
            irRequest = request
            reconcileLocked()
        }
    }

    suspend fun releaseIr(): AppResult<Unit> = mutex.withLock {
        irRequest = null
        reconcileLocked()
    }

    fun releaseIrAsync() {
        scope.launchSafe { releaseIr() }
    }

    /** Unbinds CameraX completely FIRST, then grants exclusive HAL ownership to ARCore. */
    suspend fun acquireForArCore(): AppResult<Unit> {
        val gate = accessGuard.check(AccessCapability.CAMERA)
        if (gate is AccessCheckResult.Denied) return gate.toFailure()
        return mutex.withLock {
            val unbindResult = gateway.unbindAll()
            if (unbindResult is AppResult.Failure) return@withLock unbindResult
            arCoreRequested = true
            _owner.value = CameraSessionOwner.ARCORE
            AppResult.Success(Unit)
        }
    }

    /** Releases ARCore HAL ownership and restores any waiting CameraX VIO/IR/Preview session. */
    suspend fun releaseArCore(): AppResult<Unit> = mutex.withLock {
        arCoreRequested = false
        _owner.value = CameraSessionOwner.NONE
        reconcileLocked()
    }

    fun releaseArCoreAsync() {
        scope.launchSafe { releaseArCore() }
    }

    suspend fun releaseAll(): AppResult<Unit> = mutex.withLock {
        arCoreRequested = false
        vioRequest = null
        irRequest = null
        val res = gateway.unbindAll()
        _owner.value = CameraSessionOwner.NONE
        res
    }

    fun releaseAllAsync() {
        scope.launchSafe { releaseAll() }
    }

    override fun close() {
        releaseAllAsync()
        scope.close()
    }

    private suspend fun reconcileLocked(): AppResult<Unit> {
        if (arCoreRequested) {
            return AppResult.Success(Unit)
        }
        val lifecycleToken = lifecycleRef?.get()
        val previewToken = previewSurfaceRef?.get()
        val activeVio = vioRequest
        val activeIr = irRequest
        val activeAnalysis = activeVio ?: activeIr
        if (lifecycleToken == null || (previewToken == null && activeAnalysis == null)) {
            val res = gateway.unbindAll()
            _owner.value = CameraSessionOwner.NONE
            return res
        }
        val gate = accessGuard.check(AccessCapability.CAMERA)
        if (gate is AccessCheckResult.Denied) {
            gateway.unbindAll()
            _owner.value = CameraSessionOwner.NONE
            return gate.toFailure()
        }
        val bindRes = gateway.bindSingleSession(lifecycleToken, previewToken, activeAnalysis)
        if (bindRes is AppResult.Success) {
            _owner.value = when {
                activeVio != null -> CameraSessionOwner.CAMERAX_VIO
                activeIr != null -> CameraSessionOwner.CAMERAX_IR
                else -> CameraSessionOwner.CAMERAX_PREVIEW_ONLY
            }
        } else {
            _owner.value = CameraSessionOwner.NONE
        }
        return bindRes
    }

    private fun AccessCheckResult.Denied.toFailure(): AppResult.Failure {
        val code = when (degraded.code) {
            DegradeCode.HARDWARE_UNAVAILABLE -> ErrorCode.HARDWARE_UNAVAILABLE
            DegradeCode.PERMISSION_DENIED -> ErrorCode.PERMISSION_DENIED
            DegradeCode.OS_TOGGLE_OFF -> ErrorCode.OS_TOGGLE_OFF
            DegradeCode.CAMERA_HAL_BUSY -> ErrorCode.CAMERA_HAL_BUSY
            DegradeCode.SDK_UNSUPPORTED -> ErrorCode.UNSUPPORTED
            else -> ErrorCode.PERMISSION_DENIED
        }
        return AppResult.Failure(code, degraded.reason, recoverable = degraded.recoverable)
    }
}
