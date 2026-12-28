package com.example.wiprober.engine.tools

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Immutable snapshot of the LAN HTTP transfer server; [toString] redacts the ephemeral PIN. */
data class TransferServerState(
    val running: Boolean = false,
    val boundIp: String? = null,
    val port: Int = 0,
    val pin: String = "",
    val url: String = "",
    val qrPayload: String = "",
    val activeClients: Int = 0,
    val uploadedCount: Int = 0,
    val downloadedCount: Int = 0,
    val lastError: String? = null
) {
    override fun toString(): String =
        "TransferServerState(running=$running, boundIp=$boundIp, port=$port, pin=******, clients=$activeClients)"
}

/** Resolves ONLY active Wi-Fi RFC1918 IPv4 addresses (never `0.0.0.0`, loopback, or WAN). */
object WifiLanAddressResolver {
    fun isAllowedPrivateWifiIpv4(address: InetAddress): Boolean {
        if (address !is Inet4Address) return false
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isMulticastAddress) return false
        val b = address.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
    }

    fun resolveActiveWifiIpv4(context: Context): Inet4Address? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val props = cm.getLinkProperties(network) ?: return null
        return props.linkAddresses.mapNotNull { it.address as? Inet4Address }.firstOrNull { isAllowedPrivateWifiIpv4(it) }
    }
}

/** Strict canonical-path anti-traversal guard rejecting `../`, encoded slashes, null bytes, and symlinks. */
object WifiTransferPathGuard {
    private const val MAX_NAME_LEN = 128

    fun sanitizeUploadFilename(rawName: String?): String? {
        if (rawName.isNullOrBlank()) return null
        if ("%25" in rawName || rawName.indexOf('\u0000') >= 0) return null
        val decoded = runCatching { URLDecoder.decode(rawName, StandardCharsets.UTF_8.name()) }.getOrNull() ?: return null
        if (decoded.indexOf('\u0000') >= 0 || '/' in decoded || '\\' in decoded) return null
        val clean = decoded.trim().filter { it.code in 0x20..0x7E || it.code >= 0xA0 }
        if (clean.isEmpty() || clean == "." || clean == ".." || ".." in clean || clean.length > MAX_NAME_LEN) return null
        return clean
    }

    fun resolveSafeChild(rootDir: File, rawName: String?): File? {
        val safeName = sanitizeUploadFilename(rawName) ?: return null
        val canonicalRoot = runCatching { rootDir.canonicalFile }.getOrNull() ?: return null
        val candidate = File(canonicalRoot, safeName)
        if (runCatching { Files.isSymbolicLink(candidate.toPath()) }.getOrDefault(true)) return null
        val canonicalTarget = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (canonicalTarget.parentFile != canonicalRoot) return null
        if (!canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)) return null
        return canonicalTarget
    }

    fun htmlEscape(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) when (ch) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
            '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(ch)
        }
    }
}

/** Ephemeral 6-digit PIN + per-IP brute-force lockout + constant-time token verification. */
class TransferPinAuthGuard(
    private val maxFailures: Int = 5,
    private val lockoutMs: Long = 5 * 60_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val rng = SecureRandom()
    @Volatile private var activePin: String = generatePin()
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val failures = ConcurrentHashMap<String, Pair<Int, Long>>()

    fun currentPin(): String = activePin

    fun rotatePin(): String {
        val next = generatePin()
        activePin = next
        sessions.clear()
        failures.clear()
        return next
    }

    fun clearAll() { activePin = ""; sessions.clear(); failures.clear() }

    fun isLockedOut(clientIp: String): Boolean {
        val entry = failures[clientIp] ?: return false
        return if (clockMs() < entry.second) true else {
            if (entry.second > 0L) failures.remove(clientIp)
            false
        }
    }

    fun verifyPinAndCreateSession(clientIp: String, submittedPin: String): String? {
        if (isLockedOut(clientIp) || activePin.isEmpty()) return null
        val a = activePin.toByteArray(StandardCharsets.UTF_8)
        val b = submittedPin.trim().toByteArray(StandardCharsets.UTF_8)
        return if (a.size == b.size && MessageDigest.isEqual(a, b)) {
            failures.remove(clientIp)
            val tokenBytes = ByteArray(32).also { rng.nextBytes(it) }
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
            sessions.add(token)
            token
        } else {
            val count = (failures[clientIp]?.first ?: 0) + 1
            val lockUntil = if (count >= maxFailures) clockMs() + lockoutMs else 0L
            failures[clientIp] = count to lockUntil
            null
        }
    }

    fun isValidSession(token: String?): Boolean = !token.isNullOrBlank() && sessions.contains(token)
    private fun generatePin(): String = "%06d".format(rng.nextInt(1_000_000))
}
