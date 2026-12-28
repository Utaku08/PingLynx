package com.example.wiprober.core.system

import com.example.wiprober.core.diagnostics.CrashAndLogManager
import java.io.Closeable
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Managed [CoroutineScope] with mandatory [SupervisorJob] + [CoroutineExceptionHandler]
 * that logs failures via [CrashAndLogManager] and never crashes the app process.
 */
class SafeCoroutineScope(
    val tag: String,
    dispatcher: CoroutineDispatcher,
    parentJob: Job? = null,
    private val onError: (Throwable) -> Unit = {}
) : CoroutineScope, Closeable {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashAndLogManager.e(tag, "Uncaught coroutine failure", throwable)
        runCatching { onError(throwable) }
    }

    override val coroutineContext: CoroutineContext =
        SupervisorJob(parentJob) + dispatcher + exceptionHandler

    /**
     * Launches [block] containing any non-cancellation [Throwable], logging to [CrashAndLogManager],
     * and notifying [onFailure] + scope-level [onError]. Never swallows [CancellationException].
     */
    fun launchSafe(
        dispatcher: CoroutineDispatcher? = null,
        onFailure: ((Throwable) -> Unit)? = null,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        val context: CoroutineContext = dispatcher ?: coroutineContext
        return launch(context) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                CrashAndLogManager.e(tag, "Coroutine failure", error)
                runCatching { onFailure?.invoke(error) }
                runCatching { onError(error) }
            }
        }
    }

    override fun close() {
        coroutineContext.cancel()
    }
}

/** Convenience factory matching v4.0 architecture contracts. */
fun safeCoroutineScope(
    tag: String,
    dispatcher: CoroutineDispatcher,
    parentJob: Job? = null,
    onError: (Throwable) -> Unit = {}
): SafeCoroutineScope = SafeCoroutineScope(tag, dispatcher, parentJob, onError)
