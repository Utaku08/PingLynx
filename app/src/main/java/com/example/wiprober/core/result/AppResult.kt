package com.example.wiprober.core.result

import kotlinx.coroutines.CancellationException

/**
 * Stable error categories shared across core, mapper, and legacy survey boundaries.
 */
enum class ErrorCode {
    PERMISSION_DENIED,
    HARDWARE_UNAVAILABLE,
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
        val cause: Throwable? = null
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
            messageOf: (Throwable) -> String = { it.message ?: it::class.java.simpleName },
            block: () -> T
        ): AppResult<T> = try {
            Success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Failure(defaultCode, messageOf(error), error)
        }
    }
}
