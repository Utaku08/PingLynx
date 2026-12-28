package com.example.wiprober

import android.app.Application
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.di.PingLynxEngineContainer

/**
 * Installs crash/file diagnostics and debug-only StrictMode without performing MainThread I/O.
 * Hosts the single process-scoped [PingLynxEngineContainer] (`M0..M7`).
 */
class WiProberApplication : Application() {
    val engineContainer: PingLynxEngineContainer by lazy {
        PingLynxEngineContainer.getInstance(this)
    }

    override fun onCreate() {
        super.onCreate()
        CrashAndLogManager.install(this)
    }

    override fun onTerminate() {
        engineContainer.shutdown()
        super.onTerminate()
    }
}
