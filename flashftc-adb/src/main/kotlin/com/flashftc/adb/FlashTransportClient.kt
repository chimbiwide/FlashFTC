package com.flashftc.adb

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

/**
 * Thread-safe persistent HTTP/1.1 Keep-Alive session over a single ADB loopback TCP tunnel
 * (`host:transport:<serial>` + `tcp:<serverPort>`).
 *
 * Eliminates repeated ADB transport/TCP handshakes across consecutive `ping`, `status`,
 * `deploy`, `deployDeltaOrFull`, `clear`, and `inspectOpMode` calls inside both `flashd`
 * and the warm Gradle daemon.
 *
 * If the Control Hub closes an idle keep-alive socket (or restarts cleanly between calls),
 * the session transparently closes the stale tunnel, reconnects ONCE, and retries the request.
 * If the server is genuinely down (refused tunnel or immediate EOF on a fresh tunnel),
 * [FlashServerUnreachableException] is thrown cleanly.
 */
class PersistentFlashSession @JvmOverloads constructor(
    private val protocol: AdbProtocol,
    val serial: String,
    val serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
    private val defaultTimeoutMs: Int = 30_000,
    internal val keepAlive: Boolean = true,
) : Closeable {
    private val lock = Any()
    private val connectCounter = AtomicInteger(0)

    @Volatile
    private var tunnel: Tunnel? = null

    @Volatile
    private var closed: Boolean = false

    @Volatile
    var lastUsedAtMs: Long = System.currentTimeMillis()
        private set

    /** True if this session has been explicitly closed via [close]. */
    val isClosed: Boolean
        get() = closed

    /** True if an underlying ADB TCP tunnel socket is currently open. */
    val isConnected: Boolean
        get() = synchronized(lock) {
            val t = tunnel
            !closed && t != null && !t.socket.isClosed && t.socket.isConnected
        }

    /** Total number of ADB TCP tunnels opened over the lifetime of this session. */
    val connectCount: Int
        get() = connectCounter.get()

    /** Fast health check returning `true` if the FlashFTC runtime server responds HTTP 200. */
    @JvmOverloads
    fun ping(timeoutMs: Int = 2_000): Boolean {
        return try {
            val response = httpRequest(method = "GET", path = "/flash/ping", timeoutMs = timeoutMs)
            response.statusCode == 200
        } catch (_: Exception) {
            false
        }
    }

    /** Queries live runtime status from the Robot Controller over the persistent tunnel. */
    fun getStatus(): RuntimeStatus {
        val response = httpRequest(method = "GET", path = "/flash/status")
        if (response.statusCode !in 200..299) {
            throw AdbProtocolException(
                "GET /flash/status returned HTTP ${response.statusCode}: ${response.body}"
            )
        }
        return RuntimeStatus.fromJson(response.body)
    }

    /**
     * Streams [manifest] + [dexBytes] directly to the Robot Controller over this persistent tunnel
     * with zero intermediate combined buffer copy on the raw fast-path.
     *
     * @throws FlashServerUnreachableException if the Control Hub's FlashFTC server is not listening.
     */
    @JvmOverloads
    fun deploy(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean = false,
        toast: Boolean = true,
    ): DeployResult {
        val manifestBytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8)
        val path = buildDeployPath(forceStop, forceReload, toast)
        val response = streamDeployRequest(
            path = path,
            manifestBytes = manifestBytes,
            dexBytes = dexBytes,
            compress = compress,
        )
        return parseDeployResponse(response)
    }

    /**
     * Single-shot zero-copy deploy to [device] using automatic transport-aware gzip selection
     * (enabled on Wi-Fi > 4 KB, raw on USB) unless [compress] overrides it.
     */
    @JvmOverloads
    fun deployDirect(
        device: AdbDevice,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean? = null,
        toast: Boolean = true,
    ): DeployResult {
        val useGzip = compress ?: FlashTransportClient.shouldAutoCompress(device.transport, dexBytes.size)
        return deploy(
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = useGzip,
            toast = toast,
        )
    }

    /**
     * Attempts a fast delta deploy first over this persistent tunnel; if the Control Hub returns
     * [DeployStatus.DELTA_BASE_MISMATCH], invokes [onDeltaMismatch], obtains the full payload lazily
     * from [fullPayloadProvider], and immediately sends the full merged DEX on the same keep-alive
     * socket.
     */
    @JvmOverloads
    fun deployDeltaOrFull(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean = false,
        onDeltaMismatch: ((DeployResult) -> Unit)? = null,
        toast: Boolean = true,
    ): DeployResult {
        val deltaResult = deploy(
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            toast = toast,
        )
        if (deltaResult.status != DeployStatus.DELTA_BASE_MISMATCH) {
            return deltaResult
        }
        onDeltaMismatch?.invoke(deltaResult)
        val (fullManifest, fullDexBytes) = fullPayloadProvider()
        return deploy(
            manifest = fullManifest,
            dexBytes = fullDexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            toast = toast,
        )
    }

    /**
     * Device-aware [deployDeltaOrFull] overload that evaluates automatic Wi-Fi gzip compression
     * independently for the delta payload and any fallback full payload.
     */
    @JvmOverloads
    fun deployDeltaOrFull(
        device: AdbDevice,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean? = null,
        onDeltaMismatch: ((DeployResult) -> Unit)? = null,
        toast: Boolean = true,
    ): DeployResult {
        val deltaResult = deployDirect(
            device = device,
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            toast = toast,
        )
        if (deltaResult.status != DeployStatus.DELTA_BASE_MISMATCH) {
            return deltaResult
        }
        onDeltaMismatch?.invoke(deltaResult)
        val (fullManifest, fullDexBytes) = fullPayloadProvider()
        return deployDirect(
            device = device,
            manifest = fullManifest,
            dexBytes = fullDexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            toast = toast,
        )
    }

    /** Clears persisted hot-loaded code on the Control Hub and restores base-APK OpModes live. */
    @JvmOverloads
    fun clear(toast: Boolean = true): DeployResult {
        val path = if (toast) "/flash/clear" else "/flash/clear?toast=false"
        val response = httpRequest(method = "POST", path = path)
        return try {
            DeployResult.fromJson(response.body)
        } catch (_: Exception) {
            DeployResult(
                status = DeployStatus.ERROR,
                message = "Clear request failed (HTTP ${response.statusCode})",
                errorDetails = response.body,
            )
        }
    }

    /** Inspects live OpMode registration & ClassLoader identity on the Control Hub. */
    @JvmOverloads
    fun inspectOpMode(opModeName: String? = null): String {
        val path = if (opModeName.isNullOrBlank()) {
            "/flash/inspect"
        } else {
            "/flash/inspect?opMode=${URLEncoder.encode(opModeName, "UTF-8")}"
        }
        return httpRequest(method = "GET", path = path).body
    }

    /** Explicitly drops any open socket and opens a fresh ADB TCP tunnel to the server. */
    fun reconnect() {
        synchronized(lock) {
            check(!closed) { "PersistentFlashSession($serial:$serverPort) is closed" }
            closeTunnelLocked()
            openTunnelLocked(defaultTimeoutMs)
            lastUsedAtMs = System.currentTimeMillis()
        }
    }

    override fun close() {
        closed = true
        // Close socket outside lock first so any thread blocked in read() unblocks immediately.
        tunnel?.let { runCatching { it.socket.close() } }
        synchronized(lock) {
            closeTunnelLocked()
        }
    }

    private class Tunnel(
        val socket: Socket,
        val input: BufferedInputStream,
        val output: BufferedOutputStream,
    )

    private data class HttpResponse(
        val statusCode: Int,
        val body: String,
        val shouldClose: Boolean,
    )

    private fun streamDeployRequest(
        path: String,
        manifestBytes: ByteArray,
        dexBytes: ByteArray,
        compress: Boolean,
        timeoutMs: Int = defaultTimeoutMs,
    ): HttpResponse {
        val uncompressedLen = 4L + manifestBytes.size.toLong() + dexBytes.size.toLong()
        // Pre-compress once outside retry loop so a stale-socket reconnect does not re-gzip.
        val compressedBody: ByteArray? = if (compress) {
            gzipDeployBody(manifestBytes, dexBytes)
        } else {
            null
        }
        val contentLength = compressedBody?.size?.toLong() ?: uncompressedLen
        val connectionHeader = if (keepAlive) "keep-alive" else "close"
        val headersBytes = buildString(256) {
            append("POST ").append(path).append(" HTTP/1.1\r\n")
            append("Host: 127.0.0.1:").append(serverPort).append("\r\n")
            append("Connection: ").append(connectionHeader).append("\r\n")
            append("Content-Type: application/octet-stream\r\n")
            if (compressedBody != null) {
                append("Content-Encoding: gzip\r\n")
            }
            append("Content-Length: ").append(contentLength).append("\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)

        return executeWithKeepAlive(timeoutMs) { out ->
            out.write(headersBytes)
            if (compressedBody != null) {
                out.write(compressedBody)
            } else {
                // Zero-copy streaming: write 4-byte BE manifest length + manifest + DEX directly
                val len = manifestBytes.size
                out.write((len ushr 24) and 0xFF)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
                out.write(manifestBytes)
                out.write(dexBytes)
            }
        }
    }

    private fun httpRequest(
        method: String,
        path: String,
        contentType: String = "application/json",
        body: ByteArray = ByteArray(0),
        timeoutMs: Int = defaultTimeoutMs,
    ): HttpResponse {
        val connectionHeader = if (keepAlive) "keep-alive" else "close"
        val headersBytes = buildString(192) {
            append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            append("Host: 127.0.0.1:").append(serverPort).append("\r\n")
            append("Connection: ").append(connectionHeader).append("\r\n")
            if (body.isNotEmpty()) {
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
            } else if (method.equals("POST", ignoreCase = true) || method.equals("PUT", ignoreCase = true)) {
                append("Content-Length: 0\r\n")
            }
            append("\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)

        return executeWithKeepAlive(timeoutMs) { out ->
            out.write(headersBytes)
            if (body.isNotEmpty()) {
                out.write(body)
            }
        }
    }

    private fun executeWithKeepAlive(
        timeoutMs: Int,
        writeRequest: (BufferedOutputStream) -> Unit,
    ): HttpResponse = synchronized(lock) {
        check(!closed) { "PersistentFlashSession($serial:$serverPort) is closed" }

        for (attempt in 0..1) {
            val existing = tunnel
            val reused = existing != null &&
                !existing.socket.isClosed &&
                existing.socket.isConnected &&
                !existing.socket.isInputShutdown &&
                !existing.socket.isOutputShutdown

            val active = if (reused) {
                existing
            } else {
                closeTunnelLocked()
                openTunnelLocked(timeoutMs)
            }

            var responseStarted = false
            try {
                active.socket.soTimeout = timeoutMs
                writeRequest(active.output)
                active.output.flush()

                val response = readHttpResponse(active.input) { responseStarted = true }
                lastUsedAtMs = System.currentTimeMillis()
                if (!keepAlive || response.shouldClose) {
                    closeTunnelLocked()
                }
                return response
            } catch (e: SocketTimeoutException) {
                closeTunnelLocked()
                throw AdbConnectionException(
                    "Timed out waiting for FlashFTC server (127.0.0.1:$serverPort) on $serial after ${timeoutMs}ms",
                    e,
                )
            } catch (e: IOException) {
                closeTunnelLocked()
                if (reused && !responseStarted && attempt == 0 && !closed) {
                    // Server closed an idle keep-alive socket or restarted before replying — transparently reconnect once.
                    continue
                }
                throw FlashServerUnreachableException(
                    serial = serial,
                    serverPort = serverPort,
                    message = "FlashFTC runtime server (127.0.0.1:$serverPort) closed connection on $serial: ${e.message}",
                    cause = e,
                )
            } catch (e: AdbProtocolException) {
                closeTunnelLocked()
                throw e
            }
        }

        throw FlashServerUnreachableException(serial, serverPort)
    }

    private fun openTunnelLocked(timeoutMs: Int): Tunnel {
        val socket = try {
            protocol.openDeviceTcp(serial, serverPort, socketReadTimeoutMs = timeoutMs)
        } catch (e: AdbDeviceTcpException) {
            throw FlashServerUnreachableException(
                serial = serial,
                serverPort = serverPort,
                message = "FlashFTC runtime server (127.0.0.1:$serverPort) is not reachable on $serial: ${e.message}",
                cause = e,
            )
        }
        val created = Tunnel(
            socket = socket,
            input = BufferedInputStream(socket.getInputStream(), RESPONSE_BUFFER_BYTES),
            output = BufferedOutputStream(socket.getOutputStream(), FlashTransportClient.STREAM_BUFFER_BYTES),
        )
        tunnel = created
        connectCounter.incrementAndGet()
        return created
    }

    private fun closeTunnelLocked() {
        val current = tunnel
        tunnel = null
        if (current != null) {
            runCatching { current.socket.close() }
        }
    }

    private fun readHttpResponse(input: InputStream, onResponseStarted: () -> Unit): HttpResponse {
        val statusLine = readHeaderLine(input)
            ?: throw EOFException("Empty HTTP response from FlashFTC server (127.0.0.1:$serverPort) on $serial")
        onResponseStarted()

        val parts = statusLine.split(' ', limit = 3)
        val httpVersion = parts.getOrNull(0).orEmpty()
        val statusCode = parts.getOrNull(1)?.toIntOrNull()
            ?: throw AdbProtocolException("Malformed HTTP status line: '$statusLine'")

        var contentLength = -1
        var sawConnectionClose = false
        var sawConnectionKeepAlive = false

        while (true) {
            val line = readHeaderLine(input)
                ?: throw EOFException("Unexpected EOF while reading HTTP response headers from $serial")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                when (key) {
                    "content-length" -> {
                        contentLength = value.toIntOrNull()?.takeIf { it >= 0 } ?: -1
                    }
                    "connection" -> {
                        for (token in value.split(',')) {
                            val trimmed = token.trim()
                            if (trimmed.equals("close", ignoreCase = true)) {
                                sawConnectionClose = true
                            } else if (trimmed.equals("keep-alive", ignoreCase = true)) {
                                sawConnectionKeepAlive = true
                            }
                        }
                    }
                }
            }
        }

        val bodyBytes = if (contentLength >= 0) {
            readExactBytesStrict(input, contentLength)
        } else {
            input.readBytes()
        }

        val isHttp10 = httpVersion.equals("HTTP/1.0", ignoreCase = true)
        val shouldClose = sawConnectionClose || contentLength < 0 || (isHttp10 && !sawConnectionKeepAlive)
        return HttpResponse(
            statusCode = statusCode,
            body = String(bodyBytes, StandardCharsets.UTF_8),
            shouldClose = shouldClose,
        )
    }

    private fun parseDeployResponse(response: HttpResponse): DeployResult {
        return try {
            DeployResult.fromJson(response.body)
        } catch (e: Exception) {
            DeployResult(
                status = DeployStatus.ERROR,
                message = "Invalid JSON response from FlashFTC server (HTTP ${response.statusCode})",
                errorDetails = "${e.message}\nRaw body: ${response.body}",
            )
        }
    }

    private fun buildDeployPath(forceStop: Boolean, forceReload: Boolean, toast: Boolean = true): String {
        val query = buildList(3) {
            if (forceStop) add("forceStop=true")
            if (forceReload) add("force=true")
            if (!toast) add("toast=false")
        }.joinToString("&")
        return if (query.isEmpty()) "/flash/deploy" else "/flash/deploy?$query"
    }

    private fun gzipDeployBody(manifestBytes: ByteArray, dexBytes: ByteArray): ByteArray {
        val estimated = ((4 + manifestBytes.size + dexBytes.size) / 2).coerceAtLeast(256)
        val baos = ByteArrayOutputStream(estimated)
        FastGzipOutputStream(baos).use { gzip ->
            val len = manifestBytes.size
            val lenBytes = byteArrayOf(
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte(),
            )
            gzip.write(lenBytes)
            gzip.write(manifestBytes)
            gzip.write(dexBytes)
        }
        return baos.toByteArray()
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (sawAny) out.toString(StandardCharsets.US_ASCII) else null
            sawAny = true
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, StandardCharsets.US_ASCII)
            }
            out.write(b)
        }
    }

    private fun readExactBytesStrict(input: InputStream, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) {
                throw EOFException("Truncated HTTP response body: expected $length bytes, received $read")
            }
            read += n
        }
        return buf
    }

    private class FastGzipOutputStream(out: OutputStream) : GZIPOutputStream(out, 16 * 1024) {
        init {
            def.setLevel(Deflater.BEST_SPEED)
        }
    }

    companion object {
        private const val RESPONSE_BUFFER_BYTES: Int = 16 * 1024
    }
}

/**
 * High-level transport client that communicates with FlashFTC's embedded `HotReloadServer`
 * running inside the FTC Robot Controller over BOTH wired USB and Wi-Fi ADB tunnels.
 *
 * Uses direct ADB `host:transport` + `tcp:<port>` tunneling (no port forwarding collisions,
 * no Wi-Fi network requirement when plugged in via USB), persistent HTTP/1.1 Keep-Alive sessions
 * via a thread-safe warm session pool (eliminating tunnel setup on repeat deploys inside the
 * warm Gradle daemon and `flashd`), single-shot zero-copy 64 KB buffered streaming, automatic
 * gzip compression for Wi-Fi deploys, seamless delta-to-full fallback on
 * [DeployStatus.DELTA_BASE_MISMATCH], and an ADB `sync:` staged fallback when the Robot Controller
 * process is offline.
 */
class FlashTransportClient @JvmOverloads constructor(
    private val protocol: AdbProtocol = AdbProtocol(),
    private val serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
    private val usePersistentPool: Boolean = true,
) {
    /**
     * Opens a dedicated caller-owned [PersistentFlashSession] for [serial].
     * Callers are responsible for calling [PersistentFlashSession.close] (e.g., via `.use { }`).
     */
    @JvmOverloads
    fun openSession(serial: String, defaultTimeoutMs: Int = 30_000): PersistentFlashSession =
        PersistentFlashSession(
            protocol = protocol,
            serial = serial,
            serverPort = serverPort,
            defaultTimeoutMs = defaultTimeoutMs,
        )

    /**
     * Returns a shared, thread-safe warm [PersistentFlashSession] from the JVM-wide pool
     * keyed by `(adbHost, adbPort, serial, serverPort)`.
     */
    fun warmSession(serial: String): PersistentFlashSession =
        getOrCreateWarmSession(protocol, serial, serverPort)

    /** Queries live runtime status from the Robot Controller. */
    fun getStatus(serial: String): RuntimeStatus = withSession(serial) { it.getStatus() }

    /** Fast health check returning true if FlashFTC runtime server is reachable on [serial]. */
    fun ping(serial: String): Boolean = withSession(serial) { it.ping(timeoutMs = 2_000) }

    /**
     * Single-shot zero-copy deploy directly to [device] without a preceding `ping()` round-trip.
     *
     * When [compress] is `null` (default), gzip compression is automatically enabled for
     * [TransportType.WIFI] when [dexBytes] exceeds [GZIP_AUTO_THRESHOLD_BYTES] (4 KB) and
     * disabled for [TransportType.USB] (where raw USB 2.0 transfer beats CPU gzip latency).
     *
     * @throws FlashServerUnreachableException if the Control Hub's FlashFTC server is not listening
     *         (callers can launch the Robot Controller or fall back to [pushStaged]).
     */
    @JvmOverloads
    fun deployDirect(
        device: AdbDevice,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean? = null,
        toast: Boolean = true,
    ): DeployResult = withSession(device.serial) { session ->
        session.deployDirect(
            device = device,
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            toast = toast,
        )
    }

    /**
     * Streams [manifest] + [dexBytes] directly into the running Robot Controller over a single
     * persistent ADB TCP tunnel with zero intermediate combined payload buffer copy on the raw
     * fast-path.
     *
     * Binary framed body layout (gzip-encoded in full when [compress] is `true`):
     *   [4-byte big-endian int: manifestJsonBytes.size]
     *   [manifestJsonBytes (UTF-8)]
     *   [dexBytes]
     *
     * @throws FlashServerUnreachableException if the Control Hub's FlashFTC server is not listening.
     */
    @JvmOverloads
    fun deploy(
        serial: String,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean = false,
        toast: Boolean = true,
    ): DeployResult = withSession(serial) { session ->
        session.deploy(
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            toast = toast,
        )
    }

    /**
     * Tries sending a compact delta DEX first; if the Control Hub replies
     * [DeployStatus.DELTA_BASE_MISMATCH], invokes [fullPayloadProvider] and automatically sends
     * the full merged DEX over the same persistent session.
     */
    @JvmOverloads
    fun deployDeltaOrFull(
        serial: String,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean = false,
        onDeltaMismatch: ((DeployResult) -> Unit)? = null,
        toast: Boolean = true,
    ): DeployResult = withSession(serial) { session ->
        session.deployDeltaOrFull(
            manifest = manifest,
            dexBytes = dexBytes,
            fullPayloadProvider = fullPayloadProvider,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            onDeltaMismatch = onDeltaMismatch,
            toast = toast,
        )
    }

    /**
     * Device-aware delta-or-full deploy helper with transport-aware auto gzip selection.
     */
    @JvmOverloads
    fun deployDeltaOrFull(
        device: AdbDevice,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean? = null,
        onDeltaMismatch: ((DeployResult) -> Unit)? = null,
        toast: Boolean = true,
    ): DeployResult = withSession(device.serial) { session ->
        session.deployDeltaOrFull(
            device = device,
            manifest = manifest,
            dexBytes = dexBytes,
            fullPayloadProvider = fullPayloadProvider,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = compress,
            onDeltaMismatch = onDeltaMismatch,
            toast = toast,
        )
    }

    /** Clears persisted hot-loaded code on the Control Hub and restores base-APK OpModes live. */
    @JvmOverloads
    fun clear(serial: String, toast: Boolean = true): DeployResult = withSession(serial) { it.clear(toast) }

    /** Inspects live OpMode registration & ClassLoader identity on the Control Hub. */
    @JvmOverloads
    fun inspectOpMode(serial: String, opModeName: String? = null): String =
        withSession(serial) { it.inspectOpMode(opModeName) }

    /**
     * Offline/staged fallback: pushes `manifest.json` and `payload.dex` to `/sdcard/FIRST/flashftc/staged/`
     * via ADB's binary `sync:` protocol so `FlashRuntime` picks it up automatically on next startup.
     */
    fun pushStaged(serial: String, manifest: FlashManifest, dexBytes: ByteArray) {
        protocol.shell(serial, "mkdir -p ${FlashConstants.STAGED_SDCARD_DIR}")
        protocol.pushBytes(
            serial = serial,
            remotePath = "${FlashConstants.STAGED_SDCARD_DIR}/payload.dex",
            bytes = dexBytes,
        )
        protocol.pushBytes(
            serial = serial,
            remotePath = "${FlashConstants.STAGED_SDCARD_DIR}/manifest.json",
            bytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8),
        )
    }

    /** Removes any staged files on `/sdcard/FIRST/flashftc/staged/`. */
    fun clearStaged(serial: String) {
        protocol.shell(serial, "rm -rf ${FlashConstants.STAGED_SDCARD_DIR}")
    }

    private inline fun <T> withSession(serial: String, block: (PersistentFlashSession) -> T): T {
        if (usePersistentPool) {
            return block(warmSession(serial))
        }
        return PersistentFlashSession(
            protocol = protocol,
            serial = serial,
            serverPort = serverPort,
            keepAlive = false,
        ).use(block)
    }

    private data class SessionKey(
        val adbHost: String,
        val adbPort: Int,
        val serial: String,
        val serverPort: Int,
    )

    companion object {
        const val STREAM_BUFFER_BYTES: Int = 64 * 1024
        const val GZIP_AUTO_THRESHOLD_BYTES: Int = 4 * 1024
        private const val MAX_WARM_SESSIONS: Int = 16

        private val warmSessions = ConcurrentHashMap<SessionKey, PersistentFlashSession>()
        private val shutdownHookRegistered = AtomicBoolean(false)

        /**
         * Returns `true` when automatic gzip compression should be enabled:
         * enabled for [TransportType.WIFI] payloads larger than [GZIP_AUTO_THRESHOLD_BYTES] (4 KB),
         * disabled for [TransportType.USB] where raw USB 2.0 throughput beats CPU compression time.
         */
        fun shouldAutoCompress(transport: TransportType, payloadSizeBytes: Int): Boolean =
            transport == TransportType.WIFI && payloadSizeBytes > GZIP_AUTO_THRESHOLD_BYTES

        /**
         * Returns a shared thread-safe warm [PersistentFlashSession] for `(protocol, serial, serverPort)`.
         */
        @JvmOverloads
        fun getOrCreateWarmSession(
            protocol: AdbProtocol,
            serial: String,
            serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
        ): PersistentFlashSession {
            ensureShutdownHook()
            val key = SessionKey(protocol.host, protocol.port, serial, serverPort)
            val session = warmSessions.compute(key) { _, existing ->
                if (existing != null && !existing.isClosed) {
                    existing
                } else {
                    PersistentFlashSession(protocol, serial, serverPort)
                }
            }!!
            evictIfOversized(keepKey = key)
            return session
        }

        /** Closes and removes a specific warm session from the pool. */
        @JvmOverloads
        fun closeWarmSession(
            serial: String,
            serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
            adbHost: String = "127.0.0.1",
            adbPort: Int = 5037,
        ) {
            val key = SessionKey(adbHost, adbPort, serial, serverPort)
            warmSessions.remove(key)?.let { runCatching { it.close() } }
        }

        /** Closes and clears all warm sessions held in the JVM-wide pool. */
        fun closeAllWarmSessions() {
            val entries = warmSessions.keys.toList()
            for (key in entries) {
                warmSessions.remove(key)?.let { runCatching { it.close() } }
            }
        }

        private fun evictIfOversized(keepKey: SessionKey) {
            if (warmSessions.size <= MAX_WARM_SESSIONS) return
            val oldest = warmSessions.entries
                .asSequence()
                .filter { it.key != keepKey }
                .minByOrNull { it.value.lastUsedAtMs }
                ?: return
            warmSessions.remove(oldest.key, oldest.value).also { removed ->
                if (removed) runCatching { oldest.value.close() }
            }
        }

        private fun ensureShutdownHook() {
            if (shutdownHookRegistered.compareAndSet(false, true)) {
                runCatching {
                    Runtime.getRuntime().addShutdownHook(
                        Thread({ closeAllWarmSessions() }, "flashftc-session-pool-shutdown")
                    )
                }
            }
        }
    }
}
