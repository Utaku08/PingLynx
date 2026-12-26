package com.example.wiprober.core.diagnostics

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.StrictMode
import android.util.Log
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.flags.FeatureFlags
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Rotating local file logger (`filesDir/logs/app.log`, max 2 MB), crash-file handler
 * (`crash_<ts>.txt`), and debug-only [StrictMode] helper with zero MainThread I/O.
 */
object CrashAndLogManager {
    const val LOG_DIR_NAME = "logs"
    const val LOG_FILE_NAME = "app.log"
    const val BACKUP_LOG_FILE_NAME = "app.log.1"
    const val MAX_LOG_BYTES = 2L * 1024L * 1024L
    const val MAX_CRASH_FILES = 10
    const val CRASH_PREFIX = "crash_"
    const val CRASH_SUFFIX = ".txt"
    private const val CHANNEL_CAPACITY = 512
    private const val INTERNAL_TAG = "CrashAndLogManager"

    private val installed = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)
    @Volatile private var previousHandler: Thread.UncaughtExceptionHandler? = null
    @Volatile private var logsDirProvider: (() -> File)? = null
    @Volatile private var writerScope: CoroutineScope? = null
    @Volatile private var logChannel: Channel<String>? = null
    private val fileLock = Any()

    fun install(
        context: Context,
        isDebug: Boolean = isDebugBuild(context),
        dispatchers: DispatcherProvider = DefaultDispatcherProvider
    ) {
        val appContext = context.applicationContext
        // Defer filesDir resolution until IO or crash time to avoid MainThread disk reads.
        installInternal(
            dirProvider = { File(appContext.filesDir, LOG_DIR_NAME) },
            dispatchers = dispatchers
        )
        enableStrictMode(isDebug)
    }

    /** Test-friendly entrypoint accepting a caller-supplied log directory provider. */
    fun installForDirectory(
        logsDirProvider: () -> File,
        dispatchers: DispatcherProvider = DefaultDispatcherProvider
    ) {
        installInternal(dirProvider = logsDirProvider, dispatchers = dispatchers)
    }

    private fun installInternal(
        dirProvider: () -> File,
        dispatchers: DispatcherProvider
    ) {
        logsDirProvider = dirProvider
        if (installed.compareAndSet(false, true)) {
            val channel = Channel<String>(
                capacity = CHANNEL_CAPACITY,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
            val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
            logChannel = channel
            writerScope = scope
            scope.launch {
                for (entry in channel) {
                    appendLineSafe(entry)
                }
            }
        }
        installUncaughtExceptionHandler()
    }

    fun isDebugBuild(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun enableStrictMode(context: Context) {
        enableStrictMode(isDebugBuild(context))
    }

    /** Enables StrictMode only for debug builds when `FeatureFlags.Flag.STRICT_MODE_DEBUG` is on. */
    fun enableStrictMode(isDebug: Boolean) {
        if (!isDebug || !FeatureFlags.isEnabled(FeatureFlags.Flag.STRICT_MODE_DEBUG)) return
        val threadPolicy = StrictMode.ThreadPolicy.Builder()
            .detectAll()
            .penaltyLog()
            .build()
        val vmBuilder = StrictMode.VmPolicy.Builder()
            .detectLeakedSqlLiteObjects()
            .detectLeakedClosableObjects()
            .detectActivityLeaks()
            .detectLeakedRegistrationObjects()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            vmBuilder.detectUnsafeIntentLaunch()
        }
        StrictMode.setThreadPolicy(threadPolicy)
        StrictMode.setVmPolicy(vmBuilder.penaltyLog().build())
    }

    fun d(tag: String, message: String) = log("D", tag, message, null)
    fun i(tag: String, message: String) = log("I", tag, message, null)
    fun w(tag: String, message: String, throwable: Throwable? = null) = log("W", tag, message, throwable)
    fun e(tag: String, message: String, throwable: Throwable? = null) = log("E", tag, message, throwable)

    private fun log(level: String, tag: String, message: String, throwable: Throwable?) {
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.DIAGNOSTICS_FILE_LOGGING)) return
        val line = buildString {
            append(formatUtc(System.currentTimeMillis()))
            append(' ').append(level).append('/').append(tag).append(": ").append(message)
            if (throwable != null) {
                append('\n').append(stackTraceOf(throwable))
            }
        }
        emitToLogcat(level, tag, message, throwable)
        logChannel?.trySend(line)
    }

    /** Writes a crash report file immediately and prunes older `crash_*.txt` entries. */
    fun writeCrashReport(thread: Thread, throwable: Throwable): File? {
        val dir = resolveLogsDir() ?: return null
        val nowMs = System.currentTimeMillis()
        val crashFile = File(dir, "$CRASH_PREFIX${nowMs}$CRASH_SUFFIX")
        val content = buildString {
            appendLine("timestamp_utc: ${formatUtc(nowMs)}")
            @Suppress("DEPRECATION")
            val threadId = thread.id
            appendLine("thread: ${thread.name} (id=$threadId)")
            appendLine("android_sdk: ${Build.VERSION.SDK_INT}")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine()
            appendLine(stackTraceOf(throwable))
        }
        return try {
            synchronized(fileLock) {
                crashFile.writeText(content, StandardCharsets.UTF_8)
                pruneOldCrashFiles(dir)
            }
            crashFile
        } catch (ioError: Throwable) {
            reportInternalFailure("Failed to write crash report ${crashFile.name}", ioError)
            null
        }
    }

    fun shutdown() {
        logChannel?.close()
        logChannel = null
        writerScope?.cancel()
        writerScope = null
        installed.set(false)
    }

    private fun installUncaughtExceptionHandler() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashReport(thread, throwable)
            } catch (handlerError: Throwable) {
                reportInternalFailure("UncaughtExceptionHandler failed", handlerError)
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun appendLineSafe(entry: String) {
        val dir = resolveLogsDir() ?: return
        val logFile = File(dir, LOG_FILE_NAME)
        val bytes = "$entry\n".toByteArray(StandardCharsets.UTF_8)
        try {
            synchronized(fileLock) {
                if (logFile.exists() && logFile.length() + bytes.size > MAX_LOG_BYTES) {
                    rotateLogLocked(dir, logFile)
                }
                FileOutputStream(logFile, true).use { it.write(bytes) }
            }
        } catch (ioError: Throwable) {
            reportInternalFailure("Failed to append to $LOG_FILE_NAME", ioError)
        }
    }

    private fun rotateLogLocked(dir: File, current: File) {
        val backup = File(dir, BACKUP_LOG_FILE_NAME)
        try {
            Files.move(current.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (moveError: Throwable) {
            reportInternalFailure("Files.move rotation failed; falling back to renameTo", moveError)
            if (backup.exists() && !backup.delete()) {
                reportInternalFailure("Unable to delete previous backup log ${backup.name}", null)
                return
            }
            if (!current.renameTo(backup)) {
                reportInternalFailure("Unable to rotate log file ${current.name}", null)
            }
        }
    }

    private fun pruneOldCrashFiles(dir: File) {
        val files = dir.listFiles { f ->
            f.isFile && f.name.startsWith(CRASH_PREFIX) && f.name.endsWith(CRASH_SUFFIX)
        }?.sortedBy { it.name } ?: return
        val excess = files.size - MAX_CRASH_FILES
        if (excess <= 0) return
        files.take(excess).forEach { old ->
            if (!old.delete()) {
                reportInternalFailure("Unable to prune old crash file ${old.name}", null)
            }
        }
    }

    private fun resolveLogsDir(): File? {
        val provider = logsDirProvider ?: return null
        return try {
            val dir = provider()
            if (!dir.exists() && !dir.mkdirs()) {
                reportInternalFailure("Unable to create logs directory: ${dir.name}", null)
                null
            } else {
                dir
            }
        } catch (error: Throwable) {
            reportInternalFailure("Unable to resolve logs directory", error)
            null
        }
    }

    private fun emitToLogcat(level: String, tag: String, message: String, throwable: Throwable?) {
        try {
            when (level) {
                "D" -> Log.d(tag, message, throwable)
                "I" -> Log.i(tag, message, throwable)
                "W" -> Log.w(tag, message, throwable)
                else -> Log.e(tag, message, throwable)
            }
        } catch (androidStubError: RuntimeException) {
            // Expected in plain JVM unit tests where android.util.Log is unmocked.
            System.err.println("[$level/$tag] $message")
        }
    }

    private fun reportInternalFailure(message: String, error: Throwable?) {
        try {
            Log.e(INTERNAL_TAG, message, error)
        } catch (androidStubError: RuntimeException) {
            System.err.println("[$INTERNAL_TAG] $message${error?.let { ": ${it.message}" }.orEmpty()}")
        }
    }

    private fun stackTraceOf(throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString().trimEnd()
    }

    private fun formatUtc(epochMs: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(epochMs))
}
