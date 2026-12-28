package com.example.wiprober.engine.tools

import android.content.Context
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.system.SafeCoroutineScope
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Compatibility alias preserving `:app` references to `WifiFileTransferServer`. */
typealias WifiFileTransferServer = WifiFileTransferEngine

/**
 * Minimal coroutine LAN HTTP/1.1 file-transfer server bound STRICTLY to active Wi-Fi RFC1918 IPv4.
 * Rotating 6-digit PIN, canonical anti-`../` traversal, `100 MiB` cap, `SafeCoroutineScope`, `soTimeout = 5 s`.
 */
class WifiFileTransferEngine(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val maxUploadBytes: Long = 100L * 1024L * 1024L
) {
    private val _state = MutableStateFlow(TransferServerState())
    val state: StateFlow<TransferServerState> = _state.asStateFlow()

    private val authGuard = TransferPinAuthGuard()
    private val running = AtomicBoolean(false)
    private val activeClients = AtomicInteger(0)
    private val connSemaphore = Semaphore(MAX_CONCURRENT_CLIENTS)
    private val clientSockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var serverScope: SafeCoroutineScope? = null

    fun start(shareDir: File, bindAddress: Inet4Address, port: Int = 8080): Result<TransferServerState> {
        if (!WifiLanAddressResolver.isAllowedPrivateWifiIpv4(bindAddress)) {
            return Result.failure(IllegalArgumentException("Refusing to bind non-private Wi-Fi IPv4: ${bindAddress.hostAddress}"))
        }
        stop()
        return runCatching {
            if (!shareDir.exists()) shareDir.mkdirs()
            val canonicalRoot = shareDir.canonicalFile
            val pin = authGuard.rotatePin()
            val sock = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddress, port.coerceIn(0, 65535)), 16)
            }
            serverSocket = sock
            val boundPort = sock.localPort
            val ip = bindAddress.hostAddress ?: error("Missing IPv4 hostAddress")
            val url = "http://$ip:$boundPort/"
            val scope = SafeCoroutineScope("WifiFileTransferEngine", dispatchers.io)
            serverScope = scope
            running.set(true)
            val initial = TransferServerState(true, ip, boundPort, pin, url, "$url?pin=$pin")
            _state.value = initial
            scope.launchSafe {
                while (isActive && running.get()) {
                    val client = try { sock.accept() } catch (_: Throwable) { break }
                    clientSockets.add(client)
                    scope.launchSafe { handleClientGuarded(client, canonicalRoot) }
                }
            }
            initial
        }.onFailure { err ->
            stop()
            _state.update { it.copy(running = false, lastError = err.message?.take(120)) }
        }
    }

    fun startOnActiveWifi(context: Context, shareDir: File, port: Int = 8080): Result<TransferServerState> {
        val ip = WifiLanAddressResolver.resolveActiveWifiIpv4(context)
            ?: return Result.failure(IllegalStateException("Connect to a Wi-Fi network first (LAN IPv4 required)"))
        return start(shareDir, ip, port)
    }

    fun rotatePin(): String {
        val next = authGuard.rotatePin()
        _state.update { s -> if (s.running) s.copy(pin = next, qrPayload = "${s.url}?pin=$next") else s }
        return next
    }

    fun stop() {
        running.set(false)
        authGuard.clearAll()
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (c in clientSockets) runCatching { c.close() }
        clientSockets.clear()
        runCatching { serverScope?.close() }
        serverScope = null
        activeClients.set(0)
        _state.value = TransferServerState(running = false)
    }

    private suspend fun handleClientGuarded(client: Socket, root: File) {
        activeClients.incrementAndGet()
        _state.update { it.copy(activeClients = activeClients.get()) }
        try {
            connSemaphore.withPermit {
                client.use { sock ->
                    sock.soTimeout = SOCKET_TIMEOUT_MS
                    handleHttpRequest(sock, root)
                }
            }
        } catch (_: Throwable) {
        } finally {
            clientSockets.remove(client)
            activeClients.decrementAndGet()
            _state.update { it.copy(activeClients = activeClients.get().coerceAtLeast(0)) }
        }
    }

    private fun handleHttpRequest(sock: Socket, root: File) {
        val input = BufferedInputStream(sock.getInputStream(), 8192)
        val output = BufferedOutputStream(sock.getOutputStream(), 8192)
        val headerText = readHeaderBlock(input) ?: return
        val lines = headerText.split("\r\n")
        if (lines.isEmpty()) return
        val reqParts = lines[0].split(' ')
        if (reqParts.size < 2) { writeResponse(output, 400, "Bad Request", "text/plain", "Bad Request"); return }
        val method = reqParts[0].uppercase()
        val rawPath = reqParts[1].substringBefore('?')
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val sep = lines[i].indexOf(':')
            if (sep > 0) headers[lines[i].substring(0, sep).trim().lowercase()] = lines[i].substring(sep + 1).trim()
        }
        val clientIp = sock.inetAddress?.hostAddress.orEmpty()
        val cookieToken = parseCookie(headers["cookie"], COOKIE_NAME)

        when {
            method == "GET" && rawPath == "/" -> {
                if (authGuard.isValidSession(cookieToken)) writeResponse(output, 200, "OK", "text/html; charset=utf-8", renderFileListHtml(root))
                else writeResponse(output, 200, "OK", "text/html; charset=utf-8", renderLoginHtml())
            }
            method == "POST" && rawPath == "/auth" -> handleAuth(clientIp, headers, input, output)
            method == "GET" && rawPath.startsWith("/files/") -> {
                if (!authGuard.isValidSession(cookieToken)) { writeResponse(output, 401, "Unauthorized", "text/plain", "PIN required"); return }
                handleDownload(rawPath.removePrefix("/files/"), root, output)
            }
            method == "POST" && rawPath == "/upload" -> {
                if (!authGuard.isValidSession(cookieToken)) { writeResponse(output, 401, "Unauthorized", "text/plain", "PIN required"); return }
                handleRawUpload(headers, input, root, output)
            }
            else -> writeResponse(output, 404, "Not Found", "text/plain", "Not Found")
        }
    }

    private fun handleAuth(clientIp: String, headers: Map<String, String>, input: BufferedInputStream, output: BufferedOutputStream) {
        if (authGuard.isLockedOut(clientIp)) { writeResponse(output, 429, "Too Many Requests", "text/plain", "Locked out. Try again later."); return }
        val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1024) ?: 0
        val body = String(readExactBytes(input, len), StandardCharsets.UTF_8)
        val pin = body.split('&').firstOrNull { it.startsWith("pin=") }?.removePrefix("pin=")
            ?.let { runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrDefault("") }.orEmpty()
        val token = authGuard.verifyPinAndCreateSession(clientIp, pin)
            ?: return writeResponse(output, 403, "Forbidden", "text/plain", "Invalid PIN")
        val cookie = "$COOKIE_NAME=$token; HttpOnly; SameSite=Strict; Path=/"
        writeResponse(output, 303, "See Other", "text/plain", "Authenticated", listOf("Set-Cookie: $cookie", "Location: /"))
    }

    private fun handleDownload(rawName: String, root: File, output: BufferedOutputStream) {
        val file = WifiTransferPathGuard.resolveSafeChild(root, rawName)
        if (file == null || !file.isFile) { writeResponse(output, 404, "Not Found", "text/plain", "File not found"); return }
        val encodedName = URLEncoder.encode(file.name, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val hdr = buildString {
            append("HTTP/1.1 200 OK\r\n"); appendSecurityHeaders()
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Disposition: attachment; filename*=UTF-8''$encodedName\r\n")
            append("Content-Length: ${file.length()}\r\nConnection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = fis.read(buf); if (n < 0) break; output.write(buf, 0, n) }
        }
        output.flush()
        _state.update { it.copy(downloadedCount = it.downloadedCount + 1) }
    }

    private fun handleRawUpload(headers: Map<String, String>, input: BufferedInputStream, root: File, output: BufferedOutputStream) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength <= 0L || contentLength > maxUploadBytes) { writeResponse(output, 413, "Payload Too Large", "text/plain", "Upload size exceeds limit"); return }
        val rawName = headers["x-filename"] ?: return writeResponse(output, 400, "Bad Request", "text/plain", "Missing X-Filename header")
        val safeTarget = WifiTransferPathGuard.resolveSafeChild(root, rawName) ?: return writeResponse(output, 400, "Bad Request", "text/plain", "Invalid filename")
        val finalFile = uniqueDestination(root, safeTarget.name)
        val tmpFile = File(root, ".upload_${System.nanoTime()}.tmp")
        var remaining = contentLength
        val buf = ByteArray(64 * 1024)
        val ok = runCatching {
            FileOutputStream(tmpFile).use { fos ->
                while (remaining > 0L) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n <= 0) error("Truncated upload stream")
                    fos.write(buf, 0, n); remaining -= n
                }
            }
            if (!tmpFile.renameTo(finalFile)) error("Atomic rename failed")
        }.isSuccess
        if (!ok) { runCatching { tmpFile.delete() }; writeResponse(output, 500, "Internal Server Error", "text/plain", "Upload failed"); return }
        _state.update { it.copy(uploadedCount = it.uploadedCount + 1) }
        writeResponse(output, 201, "Created", "text/plain", "Uploaded ${finalFile.name}")
    }

    private fun uniqueDestination(root: File, name: String): File {
        val direct = File(root, name); if (!direct.exists()) return direct
        val dot = name.lastIndexOf('.'); val stem = if (dot > 0) name.substring(0, dot) else name; val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1..999) { val c = File(root, "${stem}_$i$ext"); if (!c.exists()) return c }
        return File(root, "${System.currentTimeMillis()}_$name")
    }

    private fun readHeaderBlock(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(1024); var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read(); if (b < 0) return null; out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1; state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3; state == 3 && b == '\n'.code -> return out.toString(StandardCharsets.US_ASCII.name())
                b == '\r'.code -> 1; else -> 0
            }
        }
        return null
    }

    private fun readExactBytes(input: BufferedInputStream, len: Int): ByteArray {
        val out = ByteArray(len); var off = 0
        while (off < len) { val n = input.read(out, off, len - off); if (n <= 0) break; off += n }
        return if (off == len) out else out.copyOf(off)
    }

    private fun parseCookie(header: String?, name: String): String? =
        header?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("$name=") }?.removePrefix("$name=")

    private fun writeResponse(output: BufferedOutputStream, code: Int, reason: String, contentType: String, body: String, extraHeaders: List<String> = emptyList()) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 $code $reason\r\n"); appendSecurityHeaders()
            for (h in extraHeaders) append("$h\r\n")
            append("Content-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII)); output.write(bytes); output.flush()
    }

    private fun StringBuilder.appendSecurityHeaders() {
        append("X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n")
        append("Cache-Control: no-store\r\nContent-Security-Policy: default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'\r\n")
    }

    private fun renderLoginHtml(): String = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>PingLynx LAN Transfer</title></head>
<body style="background:#0B0F14;color:#E6EDF3;font-family:sans-serif;padding:24px;max-width:420px;margin:auto">
<h2>PingLynx Transfer</h2><form method="post" action="/auth"><label>6-digit PIN</label><br>
<input name="pin" inputmode="numeric" maxlength="6" required style="font-size:20px;padding:8px;margin:8px 0;width:100%"><br>
<button type="submit" style="background:#00E5FF;color:#0B0F14;padding:10px 18px;border:0;font-weight:bold">Unlock</button></form></body></html>"""

    private fun renderFileListHtml(root: File): String {
        val items = root.listFiles()?.filter { it.isFile && !it.name.startsWith(".upload_") }?.sortedBy { it.name.lowercase() }.orEmpty()
        val rows = items.joinToString("") { f ->
            val enc = URLEncoder.encode(f.name, StandardCharsets.UTF_8.name()).replace("+", "%20")
            "<li><a style=\"color:#00E5FF\" href=\"/files/$enc\">${WifiTransferPathGuard.htmlEscape(f.name)}</a> (${f.length()} B)</li>"
        }
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>PingLynx Files</title></head>
<body style="background:#0B0F14;color:#E6EDF3;font-family:sans-serif;padding:24px;max-width:640px;margin:auto">
<h2>PingLynx LAN Files</h2><ul>$rows</ul>
<h3>Upload</h3><input id="f" type="file"><button id="u" style="background:#00E676;color:#0B0F14;padding:8px 14px;border:0;font-weight:bold">Upload</button><p id="s"></p>
<script>document.getElementById('u').onclick=async()=>{const f=document.getElementById('f').files[0];if(!f)return;const r=await fetch('/upload',{method:'POST',headers:{'X-Filename':encodeURIComponent(f.name)},body:f});document.getElementById('s').textContent=await r.text();if(r.ok)location.reload();};</script>
</body></html>"""
    }

    private companion object {
        const val COOKIE_NAME = "pinglynx_xfer_sid"
        const val SOCKET_TIMEOUT_MS = 5_000
        const val MAX_HEADER_BYTES = 16_384
        const val MAX_CONCURRENT_CLIENTS = 8
    }
}
