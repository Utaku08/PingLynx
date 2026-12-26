package com.example.wiprober

import android.app.Application
import com.example.wiprober.core.diagnostics.CrashAndLogManager

/**
 * Installs crash/file diagnostics and debug-only StrictMode without performing MainThread I/O.
 */
class WiProberApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashAndLogManager.install(this)
    }
}
