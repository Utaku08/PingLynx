package com.example.wiprober.core.result

import kotlinx.coroutines.CancellationException

/**
 * Stable error categories shared across core, engines, mapper, and legacy survey boundaries.
 */
enum class ErrorCode {
    PERMISSION_DENIED,
    OS_TOGGLE_OFF,
    HARDWARE_UNAVAILABLE,
    THROTTLED,
    CAMERA_HAL_BUSY,
    SECURITY_EXCEPTION,
    ACTIVITY_NOT_FOUND,
    IO_FAILURE,
    INVALID_INPUT,
    STATE_CONFLICT,
    TIMEOUT,
    UNSUPPORTED,
    INTERNAL
}

/**
 * Typed outcome wrapper that replaces silent `catch` blocks and preserves structured error context.
 */
sealed class AppResult<out T> {
    data class Success<out T>(val value: T) : AppResult<T>()
    data class Failure(
        val code: ErrorCode,
        val message: String,
        val cause: Throwable? = null,
        val recoverable: Boolean = true
    ) : AppResult<Nothing>()

    val isSuccess: Boolean get() = this is Success
    val isFailure: Boolean get() = this is Failure

    fun getOrNull(): T? = when (this) {
        is Success -> value
        is Failure -> null
    }

    fun failureOrNull(): Failure? = when (this) {
        is Success -> null
        is Failure -> this
    }

    inline fun <R> map(transform: (T) -> R): AppResult<R> = when (this) {
        is Success -> Success(transform(value))
        is Failure -> this
    }

    inline fun <R> flatMap(transform: (T) -> AppResult<R>): AppResult<R> = when (this) {
        is Success -> transform(value)
        is Failure -> this
    }

    inline fun onSuccess(action: (T) -> Unit): AppResult<T> {
        if (this is Success) action(value)
        return this
    }

    inline fun onFailure(action: (Failure) -> Unit): AppResult<T> {
        if (this is Failure) action(this)
        return this
    }

    companion object {
        inline fun <T> catching(
            defaultCode: ErrorCode = ErrorCode.INTERNAL,
            recoverable: Boolean = true,
            messageOf: (Throwable) -> String = { it.message ?: it::class.java.simpleName ?: defaultCode.name },
            block: () -> T
        ): AppResult<T> = runSafe(defaultCode, recoverable, messageOf, block)
    }
}

/** Executes [block] returning [AppResult], never swallowing coroutine [CancellationException]. */
inline fun <T> runSafe(
    code: ErrorCode = ErrorCode.INTERNAL,
    recoverable: Boolean = true,
    messageOf: (Throwable) -> String = { it.message ?: it::class.java.simpleName ?: code.name },
    block: () -> T
): AppResult<T> = try {
    AppResult.Success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    AppResult.Failure(code, messageOf(error), error, recoverable)
}
