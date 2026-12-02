package app.omnitv.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Temporary local HTTP server for TV QR playlist pairing.
 * - Binds to a local IPv4 address on an ephemeral port.
 * - Single-use random token, 5-minute expiry, 4KB request limit.
 * - Stops immediately after valid submission, timeout, or explicit stop().
 */
class LocalPairingServer(
    private val scope: CoroutineScope,
    private val expiryMs: Long = 5 * 60 * 1000L,
    private val callbackDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main,
    private val onUrlReceived: (String) -> Unit,
    private val onExpired: () -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val MAX_BODY_BYTES = 4096
        private const val MAX_HEADERS = 32
        private const val MAX_HEADER_LINE_LEN = 2048
        private const val RATE_WINDOW_MS = 10_000L
        private const val MAX_REQUESTS_PER_WINDOW = 20

        fun findLocalIpv4Address(): String? {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            return addr.hostAddress
                        }
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        fun isValidPlaylistUrl(url: String): Boolean {
            val trimmed = url.trim()
            if (trimmed.isEmpty() || trimmed.length > 2048 || trimmed.any { it.isISOControl() }) return false
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase()
                (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
            } catch (_: Exception) {
                false
            }
        }
    }

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var timeoutJob: Job? = null
    private val activeSockets = java.util.Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val rateMap = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val consumed = AtomicBoolean(false)
    @Volatile
    private var isStopped = false
    @Volatile
    private var expiresAtMs = 0L

    val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    var pairingUrl: String? = null
        private set

    fun start(): String? {
        val ip = findLocalIpv4Address()
        if (ip == null) {
            onError("Wi-Fi or Ethernet not connected. Connect TV to local network first.")
            return null
        }

        return try {
            val socket = ServerSocket(0, 4, Inet4Address.getByName(ip))
            serverSocket = socket
            isStopped = false
            expiresAtMs = System.currentTimeMillis() + expiryMs
            val url = "http://$ip:${socket.localPort}/?t=$token"
            pairingUrl = url

            timeoutJob = scope.launch(Dispatchers.IO) {
                delay(expiryMs)
                if (!isStopped) {
                    stop()
                    scope.launch(callbackDispatcher) { onExpired() }
                }
            }

            acceptJob = scope.launch(Dispatchers.IO) {
                while (!isStopped && !socket.isClosed) {
                    try {
                        val client = socket.accept()
                        handleClient(client)
                    } catch (_: Exception) {
                        if (isStopped) break
                    }
                }
            }
            url
        } catch (e: Exception) {
            stop()
            onError("Could not start local pairing server.")
            null
        }
    }

    private fun isRateLimited(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val queue = rateMap.getOrPut(ip) { ArrayDeque() }
        synchronized(queue) {
            while (queue.isNotEmpty() && now - queue.first() > RATE_WINDOW_MS) {
                queue.removeFirst()
            }
            if (queue.size >= MAX_REQUESTS_PER_WINDOW) return true
            queue.addLast(now)
            return false
        }
    }

    private fun readBoundedLine(input: java.io.InputStream, maxLen: Int): String? {
        val buf = java.io.ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (buf.size() >= maxLen) {
                    throw java.io.IOException("Line exceeds $maxLen bytes")
                }
                buf.write(b)
            }
        }
        return buf.toString(Charsets.UTF_8.name())
    }

    private fun handleClient(client: Socket) {
        activeSockets.add(client)
        try {
            client.use { sock ->
                sock.soTimeout = 5000
                val clientIp = sock.inetAddress?.hostAddress ?: "unknown"
                if (isRateLimited(clientIp)) {
                    sendResponse(sock, 429, "text/plain", "Too many requests.")
                    return
                }
                val input = sock.getInputStream()
                val requestLine = try {
                    readBoundedLine(input, MAX_HEADER_LINE_LEN)
                } catch (_: java.io.IOException) {
                    sendResponse(sock, 413, "text/plain", "Request line too long.")
                    return
                } ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1]

                var contentLength = 0
                var headerCount = 0
                while (true) {
                    val header = try {
                        readBoundedLine(input, MAX_HEADER_LINE_LEN)
                    } catch (_: java.io.IOException) {
                        sendResponse(sock, 413, "text/plain", "Headers too large.")
                        return
                    } ?: break
                    if (header.isEmpty()) break
                    headerCount++
                    if (headerCount > MAX_HEADERS) {
                        sendResponse(sock, 413, "text/plain", "Too many headers.")
                        return
                    }
                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = header.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }

                if (System.currentTimeMillis() > expiresAtMs || consumed.get()) {
                    sendResponse(sock, 410, "text/plain", "Pairing session expired or already used.")
                    return
                }

                if (method == "GET" && path.startsWith("/")) {
                    val queryToken = path.substringAfter("t=", "")
                    if (queryToken != token) {
                        sendResponse(sock, 403, "text/plain", "Invalid pairing token.")
                        return
                    }
                    sendResponse(sock, 200, "text/html; charset=utf-8", buildHtmlPage(token))
                } else if (method == "POST" && path == "/submit") {
                    if (contentLength <= 0 || contentLength > MAX_BODY_BYTES) {
                        sendResponse(sock, 413, "text/plain", "Request too large or empty.")
                        return
                    }
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val r = input.read(buf, read, contentLength - read)
                        if (r == -1) break
                        read += r
                    }
                    val body = String(buf, 0, read, Charsets.UTF_8)
                    val params = parseFormBody(body)
                    if (params["token"] != token) {
                        sendResponse(sock, 403, "text/plain", "Invalid pairing token.")
                        return
                    }
                    val submittedUrl = params["url"]?.trim().orEmpty()
                    if (!isValidPlaylistUrl(submittedUrl)) {
                        sendResponse(sock, 400, "text/html; charset=utf-8",
                            buildHtmlPage(token, error = "Invalid URL. Must start with http:// or https://"))
                        return
                    }
                    if (!consumed.compareAndSet(false, true)) {
                        sendResponse(sock, 410, "text/plain", "Pairing session already used.")
                        return
                    }
                    sendResponse(sock, 200, "text/html; charset=utf-8",
                        "<!doctype html><html><body style='font-family:sans-serif;background:#111;color:#fff;text-align:center;padding:40px'><h2>Sent to OmniTV</h2><p>Confirm on your TV screen.</p></body></html>")
                    stop()
                    scope.launch(callbackDispatcher) {
                        if (!isStopped || consumed.get()) {
                            onUrlReceived(submittedUrl)
                        }
                    }
                } else {
                    sendResponse(sock, 404, "text/plain", "Not found")
                }
            }
        } finally {
            activeSockets.remove(client)
        }
    }

    private fun parseFormBody(body: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (pair in body.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun sendResponse(sock: Socket, code: Int, contentType: String, body: String) {
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            410 -> "Gone"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()
    }

    private fun buildHtmlPage(token: String, error: String? = null): String {
        val errHtml = if (error != null) "<p style='color:#ff6b6b'>$error</p>" else ""
        return """
            <!doctype html>
            <html>
            <head><meta name="viewport" content="width=device-width,initial-scale=1"><title>OmniTV Setup</title></head>
            <body style="font-family:sans-serif;background:#0e1117;color:#f0f6fc;max-width:460px;margin:40px auto;padding:20px">
              <h2>OmniTV Playlist Setup</h2>
              <p>Paste your M3U / M3U8 playlist URL below:</p>
              $errHtml
              <form method="POST" action="/submit">
                <input type="hidden" name="token" value="$token" />
                <input type="url" name="url" required placeholder="https://example.com/playlist.m3u8"
                  style="width:100%;padding:12px;font-size:16px;border-radius:8px;border:1px solid #30363d;background:#161b22;color:#fff;box-sizing:border-box;margin-bottom:16px" />
                <button type="submit"
                  style="width:100%;padding:12px;font-size:16px;font-weight:bold;border-radius:8px;border:none;background:#58a6ff;color:#0d1117;cursor:pointer">
                  Send to TV
                </button>
              </form>
            </body>
            </html>
        """.trimIndent()
    }

    fun stop() {
        isStopped = true
        timeoutJob?.cancel()
        timeoutJob = null
        acceptJob?.cancel()
        acceptJob = null
        activeSockets.forEach { try { it.close() } catch (_: Exception) {} }
        activeSockets.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }
}
