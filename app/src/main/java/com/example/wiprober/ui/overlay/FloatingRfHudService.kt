package com.example.wiprober.ui.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.wiprober.MainActivity
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.radio.CellularAvailability
import com.example.wiprober.mapper.engine.radio.CellularEngine
import com.example.wiprober.mapper.engine.radio.CellularRadioMode
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Live snapshot rendered by [FloatingRfHudService]. */
data class FloatingHudSnapshot(
    val ssid: String = "—",
    val bssid: String = "—",
    val rssiDbm: Int? = null,
    val channel: Int? = null,
    val freqMhz: Int? = null,
    val pingMs: Int? = null,
    val cellLabel: String = "—",
    val cellRsrpDbm: Int? = null,
    val cellIdSummary: String = "—",
    val cellSinrCqi: String = "—"
) {
    fun toPillText(): String {
        val ssidOrBssid = ssid.ifBlank { bssid }.ifBlank { "Wi-Fi —" }.take(14)
        val rssi = rssiDbm?.let { "$it dBm" } ?: "—"
        val ch = channel?.let { "Ch $it" } ?: "Ch —"
        val ping = pingMs?.let { "${it} ms" } ?: "— ms"
        val cell = if (cellRsrpDbm != null) "$cellLabel $cellRsrpDbm" else cellLabel
        return "$ssidOrBssid | $rssi | $ch | $ping | $cell"
    }
}

/**
 * Opt-in draggable pill overlay (`SYSTEM_ALERT_WINDOW`, OFF by default).
 * Shows live `SSID/BSSID | dBm | Ch | Ping ms | 4G+/5G RSRP`, tap-to-expand, 1-tap `X` close,
 * and guaranteed teardown on stop or overlay permission revocation.
 */
class FloatingRfHudService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var pillText: TextView? = null
    private var expandedBox: LinearLayout? = null
    private var expandedMeta: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isExpanded = false
    private val tornDown = AtomicBoolean(false)

    private lateinit var cellularEngine: CellularEngine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunningFlag.set(true)
        cellularEngine = CellularEngine(applicationContext)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            teardownAndStop()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            teardownAndStop()
            return START_NOT_STICKY
        }
        startForegroundSafely()
        if (rootView == null) {
            attachOverlay()
        }
        startPolling()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        teardownOverlay()
        scope.cancel()
        isRunningFlag.set(false)
        super.onDestroy()
    }

    private fun startForegroundSafely() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            teardownAndStop()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: run {
            teardownAndStop(); return
        }
        windowManager = wm

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(96)
        }
        layoutParams = params

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 11, 15, 20))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(0, 229, 255))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        pillText = TextView(this).apply {
            text = "Wi-Fi — | — | Ch — | — ms | —"
            setTextColor(Color.rgb(226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            setPadding(0, 0, dp(8), 0)
        }
        headerRow.addView(pillText)

        val closeBtn = TextView(this).apply {
            text = "✕"
            contentDescription = "Fermer le HUD flottant"
            setTextColor(Color.rgb(248, 113, 113))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            setPadding(dp(6), dp(2), dp(4), dp(2))
            setOnClickListener { teardownAndStop() }
        }
        headerRow.addView(closeBtn)
        container.addView(headerRow)

        expandedBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(2))
        }
        expandedMeta = TextView(this).apply {
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        expandedBox?.addView(expandedMeta)

        val openAppBtn = TextView(this).apply {
            text = "Ouvrir PingLynx"
            setTextColor(Color.rgb(0, 229, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            paint.isFakeBoldText = true
            setPadding(0, dp(6), 0, dp(2))
            setOnClickListener {
                val launch = Intent(this@FloatingRfHudService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { startActivity(launch) }
            }
        }
        expandedBox?.addView(openAppBtn)
        container.addView(expandedBox)

        // Drag + tap-to-expand listener
        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var dragging = false
        val slop = dp(8)
        container.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x; startY = lp.y
                    touchX = event.rawX; touchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        lp.x = (startX + dx).coerceAtLeast(0)
                        lp.y = (startY + dy).coerceAtLeast(0)
                        runCatching { windowManager?.updateViewLayout(container, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) toggleExpanded()
                    true
                }
                else -> false
            }
        }

        rootView = container
        try {
            wm.addView(container, params)
        } catch (_: Exception) {
            teardownAndStop()
        }
    }

    private fun toggleExpanded() {
        isExpanded = !isExpanded
        expandedBox?.visibility = if (isExpanded) View.VISIBLE else View.GONE
        val v = rootView ?: return
        val lp = layoutParams ?: return
        runCatching { windowManager?.updateViewLayout(v, lp) }
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                if (!Settings.canDrawOverlays(this@FloatingRfHudService)) {
                    teardownAndStop()
                    break
                }
                val snap = withContext(Dispatchers.IO) { sampleTelemetry() }
                pillText?.text = snap.toPillText()
                expandedMeta?.text = "BSSID: ${snap.bssid} · Freq: ${snap.freqMhz ?: "—"} MHz\n" +
                    "Cell: ${snap.cellIdSummary}\n" +
                    "SINR/CQI: ${snap.cellSinrCqi}"
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun sampleTelemetry(): FloatingHudSnapshot {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val info = runCatching { wm?.connectionInfo }.getOrNull()
        val ssid = info?.ssid?.trim('"')?.takeUnless { it.equals("<unknown ssid>", true) }.orEmpty()
        val bssid = info?.bssid?.takeUnless { it == "02:00:00:00:00:00" }.orEmpty()
        val rssi = info?.rssi?.takeIf { it in -126..-1 }
        val freq = info?.frequency?.takeIf { it > 0 }
        val channel = freq?.let(::freqToChannel)

        val pingMs = measureQuickRttMs()
        val cellSnap = runCatching { cellularEngine.captureOnce(MapperSettings(enableGsm = true)) }.getOrNull()
        val (cellLabel, rsrp, idSummary, sinrCqi) = summarizeCellular(cellSnap)

        return FloatingHudSnapshot(
            ssid = ssid, bssid = bssid.ifEmpty { "—" }, rssiDbm = rssi, channel = channel, freqMhz = freq,
            pingMs = pingMs, cellLabel = cellLabel, cellRsrpDbm = rsrp,
            cellIdSummary = idSummary, cellSinrCqi = sinrCqi
        )
    }

    private fun measureQuickRttMs(): Int? {
        val target = resolveGatewayIp() ?: "1.1.1.1"
        val port = if (target == "1.1.1.1") 53 else 80
        val t0 = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(target, port), 800) }
            ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveGatewayIp(): String? = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val lp = cm?.getLinkProperties(cm.activeNetwork ?: return null)
        lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress
    } catch (_: Exception) { null }

    private fun summarizeCellular(snap: CellularSnapshot?): ListTuple {
        if (snap == null || snap.availability != CellularAvailability.READY) return ListTuple("—", null, "—", "—")
        val primary = snap.servingCells.firstOrNull() ?: return ListTuple("—", null, "—", "—")
        val label = when (snap.radioMode) {
            CellularRadioMode.NR_5G_SA -> "5G SA"
            CellularRadioMode.NR_5G_NSA -> "5G NSA"
            CellularRadioMode.LTE_CA_4G_PLUS -> "4G+"
            CellularRadioMode.LTE_4G -> "4G"
            CellularRadioMode.WCDMA_3G -> "3G"
            CellularRadioMode.GSM_2G -> "2G"
            CellularRadioMode.UNKNOWN -> primary.tech.name
        }
        val idSummary = when {
            primary.gnbId != null -> "gNB ${primary.gnbId} / PCI ${primary.pci ?: "—"}"
            primary.enbId != null -> "eNB ${primary.enbId} / PCI ${primary.pci ?: "—"}"
            else -> "CID ${primary.cellId ?: "—"} / PCI ${primary.pci ?: "—"}"
        }
        val sinrCqi = "SINR ${primary.sinrDb ?: "—"} dB · CQI ${primary.cqi ?: "—"} · TA ${primary.timingAdvance ?: "—"}"
        return ListTuple(label, primary.rsrpDbm ?: primary.rssiDbm, idSummary, sinrCqi)
    }

    private data class ListTuple(val label: String, val rsrp: Int?, val idSummary: String, val sinrCqi: String)

    private fun teardownAndStop() {
        if (tornDown.compareAndSet(false, true)) {
            teardownOverlay()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    private fun teardownOverlay() {
        pollJob?.cancel(); pollJob = null
        val v = rootView
        rootView = null
        if (v != null) runCatching { windowManager?.removeViewImmediate(v) }
    }

    private fun buildNotification(): Notification {
        val openPending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPending = PendingIntent.getService(
            this, 1, Intent(this, FloatingRfHudService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("PingLynx HUD flottant actif")
            .setContentText("Appuyez pour ouvrir ou Fermer pour arrêter l'overlay.")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Fermer", stopPending)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val ch = NotificationChannel(CHANNEL_ID, "HUD RF Flottant", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun freqToChannel(freqMhz: Int): Int? = when {
        freqMhz == 2484 -> 14
        freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
        freqMhz in 5170..5835 -> (freqMhz - 5000) / 5
        freqMhz in 5955..7115 -> (freqMhz - 5950) / 5
        else -> null
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_START = "io.pinglynx.action.START_FLOATING_HUD"
        const val ACTION_STOP = "io.pinglynx.action.STOP_FLOATING_HUD"
        private const val CHANNEL_ID = "pinglynx_floating_hud"
        private const val NOTIFICATION_ID = 8021
        private const val POLL_INTERVAL_MS = 2_500L

        private val isRunningFlag = AtomicBoolean(false)
        val isRunning: Boolean get() = isRunningFlag.get()

        fun start(context: Context): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            val intent = Intent(context, FloatingRfHudService::class.java).setAction(ACTION_START)
            return runCatching { ContextCompat.startForegroundService(context, intent); true }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingRfHudService::class.java).setAction(ACTION_STOP)
            runCatching { context.stopService(intent) }
        }
    }
}
