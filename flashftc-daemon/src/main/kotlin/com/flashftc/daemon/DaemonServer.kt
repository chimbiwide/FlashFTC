package com.flashftc.daemon

import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.ConnectionMode
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.MiniJson
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class DaemonConfig(
    val homeDir: File = defaultHomeDir(),
    val socketPath: Path = defaultSocketPath(homeDir),
    val stateFile: File = File(homeDir, "flashd.json"),
    val tcpPort: Int = 0,
    val enableUnixSocket: Boolean = true,
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 30L * 60L * 1_000L // 30 minutes
        const val DAEMON_VERSION: String = "0.1.0"
        const val IPC_PROTOCOL_VERSION: Int = 1

        fun defaultHomeDir(): File {
            val envHome = System.getenv("FLASHFTC_HOME")?.takeIf { it.isNotBlank() }
            if (envHome != null) return File(envHome)
            val userHome = System.getProperty("user.home", ".")
            return File(userHome, ".flashftc")
        }

        fun defaultSocketPath(homeDir: File = defaultHomeDir()): Path {
            val envSock = System.getenv("FLASHFTC_SOCKET")?.takeIf { it.isNotBlank() }
            return if (envSock != null) Path.of(envSock) else homeDir.toPath().resolve("flashd.sock")
        }
    }
}

class DaemonAlreadyRunningException(message: String) : RuntimeException(message)

/**
 * Local IPC server for `flashd` listening on a native JDK 16+/21 Unix Domain Socket
 * (`~/.flashftc/flashd.sock`) with optional loopback TCP fallback (`127.0.0.1:<port>`).
 *
 * Protocol: newline-delimited JSON (`NDJSON`) — one single-line UTF-8 JSON object + `\n` per
 * request, one single-line UTF-8 JSON object + `\n` per response. Supports multiple sequential
 * requests over a single connection as well as concurrent clients across projects.
 */
class DaemonServer(
    val config: DaemonConfig = DaemonConfig(),
    private val kotlinCompiler: WarmKotlinCompiler = WarmKotlinCompiler(),
    private val javaCompiler: WarmJavaCompiler = WarmJavaCompiler(),
    private val dexEngine: WarmDexEngine = WarmDexEngine(),
    private val transport: DeployTransport = AdbDeployTransport(),
) : Closeable {
    private val pid: Long = ProcessHandle.current().pid()
    private val startedAtMs: Long = System.currentTimeMillis()
    private val lastActivityMs = AtomicLong(startedAtMs)
    private val inFlightRequests = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private val stoppedLatch = CountDownLatch(1)
    private val workerSeq = AtomicInteger(1)

    private val sessions = ConcurrentHashMap<String, WarmProjectSession>()

    @Volatile
    private var unixServer: ServerSocketChannel? = null

    @Volatile
    private var tcpServer: ServerSocketChannel? = null

    @Volatile
    private var boundUnixSocket: Boolean = false

    @Volatile
    var actualTcpPort: Int = 0
        private set

    private val clientExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "flashd-worker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
    }

    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "flashd-watchdog").apply { isDaemon = true }
    }

    private var shutdownHook: Thread? = null

    val isRunning: Boolean get() = running.get()

    /**
     * Binds the Unix domain socket (and/or loopback TCP socket), writes `flashd.json` atomically,
     * registers a clean shutdown hook, and starts accepting client connections.
     */
    fun start() {
        check(running.compareAndSet(false, true)) { "DaemonServer is already running" }

        try {
            config.homeDir.mkdirs()

            if (config.enableUnixSocket) {
                config.socketPath.parent?.let { Files.createDirectories(it) }
                if (Files.exists(config.socketPath)) {
                    if (isLiveUnixDaemon(config.socketPath)) {
                        running.set(false)
                        throw DaemonAlreadyRunningException(
                            "Another flashd instance is already listening at ${config.socketPath}"
                        )
                    }
                    Files.deleteIfExists(config.socketPath)
                }

                val ch = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                ch.bind(UnixDomainSocketAddress.of(config.socketPath))
                unixServer = ch
                boundUnixSocket = true
                spawnAcceptLoop("flashd-accept-unix", ch)
            }

            if (config.tcpPort > 0 || !config.enableUnixSocket) {
                val ch = ServerSocketChannel.open()
                ch.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), config.tcpPort.coerceAtLeast(0)))
                actualTcpPort = (ch.localAddress as InetSocketAddress).port
                tcpServer = ch
                spawnAcceptLoop("flashd-accept-tcp", ch)
            }

            writeStateFileAtomically()
            startIdleWatchdog()
            registerShutdownHook()
        } catch (t: Throwable) {
            cleanupResources()
            running.set(false)
            stoppedLatch.countDown()
            throw t
        }
    }

    /** Blocks until [stop] (or idle auto-shutdown) terminates the server. */
    fun awaitTermination() {
        stoppedLatch.await()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        cleanupResources()
        stoppedLatch.countDown()
    }

    override fun close() = stop()

    private fun spawnAcceptLoop(threadName: String, server: ServerSocketChannel) {
        val t = Thread({
            while (running.get() && server.isOpen) {
                val client = try {
                    server.accept()
                } catch (_: ClosedChannelException) {
                    break
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                if (client != null) {
                    clientExecutor.execute { handleClient(client) }
                }
            }
        }, threadName)
        t.isDaemon = false
        t.start()
    }

    private fun handleClient(channel: SocketChannel) {
        channel.use { ch ->
            // Note: Do NOT call ch.socket() — UnixDomainSocketChannel throws UnsupportedOperationException!
            val reader = BufferedReader(
                InputStreamReader(Channels.newInputStream(ch), StandardCharsets.UTF_8),
                8 * 1024,
            )
            val out = BufferedOutputStream(Channels.newOutputStream(ch), 16 * 1024)

            while (true) {
                val line = try {
                    reader.readLine()
                } catch (_: Throwable) {
                    null
                } ?: break

                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue

                lastActivityMs.set(System.currentTimeMillis())
                inFlightRequests.incrementAndGet()
                var shouldStopDaemon = false
                val responseJson = try {
                    val (respMap, triggerStop) = processLine(trimmed)
                    shouldStopDaemon = triggerStop
                    MiniJson.encodeObject(respMap)
                } catch (t: Throwable) {
                    MiniJson.encodeObject(
                        linkedMapOf(
                            "ok" to false,
                            "status" to DeployStatus.ERROR.name,
                            "error" to (t.message ?: t.javaClass.simpleName),
                            "errorCode" to "INTERNAL_ERROR",
                        )
                    )
                } finally {
                    inFlightRequests.decrementAndGet()
                    lastActivityMs.set(System.currentTimeMillis())
                }

                try {
                    out.write(responseJson.toByteArray(StandardCharsets.UTF_8))
                    out.write('\n'.code)
                    out.flush()
                } catch (_: Throwable) {
                    break
                }

                if (shouldStopDaemon) {
                    // Stop after flushing the ack so client receives the full response cleanly
                    Thread({ stop() }, "flashd-stopper").apply { isDaemon = true }.start()
                    break
                }
            }
        }
    }

    /**
     * Parses and executes a single NDJSON request line. Exposed internally for direct unit testing.
     */
    internal fun processLine(line: String): Pair<Map<String, Any?>, Boolean> {
        val req = try {
            MiniJson.parseObject(line)
        } catch (e: Exception) {
            return linkedMapOf(
                "ok" to false,
                "status" to DeployStatus.ERROR.name,
                "error" to "Malformed JSON request: ${e.message}",
                "errorCode" to "BAD_REQUEST",
            ) to false
        }

        val cmd = (req["cmd"] as? String)?.trim()?.lowercase().orEmpty()
        return when (cmd) {
            "ping" -> handlePing() to false
            "status" -> handleStatus(req) to false
            "deploy" -> handleDeploy(req) to false
            "clear" -> handleClear(req) to false
            "invalidate" -> handleInvalidate(req) to false
            "stop" -> linkedMapOf(
                "ok" to true,
                "cmd" to "stop",
                "message" to "Shutting down flashd",
            ) to true
            else -> linkedMapOf(
                "ok" to false,
                "cmd" to cmd,
                "status" to DeployStatus.ERROR.name,
                "error" to "Unknown command '$cmd'. Expected: ping, deploy, status, clear, invalidate, stop.",
                "errorCode" to "BAD_REQUEST",
            ) to false
        }
    }

    private fun handlePing(): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "cmd" to "ping",
        "pid" to pid,
        "version" to DaemonConfig.DAEMON_VERSION,
        "uptimeMs" to (System.currentTimeMillis() - startedAtMs),
        "activeProjects" to sessions.size,
        "idleTimeoutMs" to config.idleTimeoutMs,
    )

    private fun handleStatus(req: Map<String, Any?>): Map<String, Any?> {
        val now = System.currentTimeMillis()
        val filterProject = req.str("projectDir")
        val snapshots = sessions.values
            .map { it.statusSnapshot() }
            .filter { snap ->
                filterProject.isEmpty() ||
                    snap.projectDir == filterProject ||
                    snap.specPath.startsWith(filterProject)
            }
            .map { it.toMap() }
        return linkedMapOf(
            "ok" to true,
            "cmd" to "status",
            "pid" to pid,
            "version" to DaemonConfig.DAEMON_VERSION,
            "socketPath" to if (boundUnixSocket) config.socketPath.toString() else "",
            "tcpPort" to actualTcpPort,
            "uptimeMs" to (now - startedAtMs),
            "idleMs" to (now - lastActivityMs.get()).coerceAtLeast(0L),
            "idleTimeoutMs" to config.idleTimeoutMs,
            "sessions" to snapshots,
        )
    }

    private fun handleDeploy(req: Map<String, Any?>): Map<String, Any?> {
        val projectDir = req.str("projectDir")
        val specPath = req.str("specPath")
        val specFile = ProjectSpec.resolveSpecFile(projectDir, specPath)
            ?: return linkedMapOf(
                "ok" to false,
                "cmd" to "deploy",
                "status" to DeployStatus.ERROR.name,
                "error" to "project-spec.json not found for projectDir='$projectDir', specPath='$specPath'. Run './gradlew :TeamCode:flashExportSpec' once.",
                "errorCode" to "SPEC_MISSING",
            )

        val options = parseDeployOptions(req)
        val session = getOrCreateSession(specFile)
        val report = session.deploy(options)
        return report.toResponseMap()
    }

    private fun handleClear(req: Map<String, Any?>): Map<String, Any?> {
        val projectDir = req.str("projectDir")
        val specPath = req.str("specPath")
        val options = parseDeployOptions(req)
        val specFile = ProjectSpec.resolveSpecFile(projectDir, specPath)

        return try {
            if (specFile != null) {
                val session = getOrCreateSession(specFile)
                session.clearHub(options)
            } else {
                sessions.values.forEach { it.invalidateHubState(options.serial.takeIf { s -> s.isNotBlank() }) }
                val connConfig = ConnectionConfig(
                    mode = ConnectionMode.parse(options.mode.ifBlank { "AUTO" }),
                    serial = options.serial.takeIf { it.isNotBlank() },
                    wifiHost = options.wifiHost.ifBlank { FlashConstants.DEFAULT_WIFI_HOST },
                    wifiPort = if (options.wifiPort > 0) options.wifiPort else FlashConstants.DEFAULT_WIFI_ADB_PORT,
                    serverPort = if (options.serverPort > 0) options.serverPort else FlashConstants.DEFAULT_SERVER_PORT,
                )
                val device = transport.resolveDevice(connConfig)
                val result = transport.clear(device, connConfig, toast = options.toast ?: true)
                linkedMapOf(
                    "ok" to (result.status != DeployStatus.ERROR),
                    "cmd" to "clear",
                    "status" to result.status.name,
                    "message" to result.message,
                    "device" to device.displayName,
                    "serial" to device.serial,
                    "deployResult" to SessionDeployReport.deployResultToMap(result),
                )
            }
        } catch (e: Exception) {
            linkedMapOf(
                "ok" to false,
                "cmd" to "clear",
                "status" to DeployStatus.ERROR.name,
                "error" to (e.message ?: "Clear failed"),
                "errorCode" to "ADB_ERROR",
            )
        }
    }

    private fun handleInvalidate(req: Map<String, Any?>): Map<String, Any?> {
        val projectDir = req.str("projectDir")
        val specPath = req.str("specPath")
        val serial = req.str("serial").takeIf { it.isNotBlank() }

        val specFile = ProjectSpec.resolveSpecFile(projectDir, specPath)
        if (specFile != null) {
            val key = canonicalKey(specFile)
            sessions[key]?.invalidateHubState(serial)
        } else {
            sessions.values.forEach { it.invalidateHubState(serial) }
        }
        return linkedMapOf(
            "ok" to true,
            "cmd" to "invalidate",
        )
    }

    private fun getOrCreateSession(specFile: File): WarmProjectSession {
        val key = canonicalKey(specFile)
        return sessions.computeIfAbsent(key) {
            WarmProjectSession(
                specFile = specFile,
                kotlinCompiler = kotlinCompiler,
                javaCompiler = javaCompiler,
                dexEngine = dexEngine,
                transport = transport,
            )
        }
    }

    private fun parseDeployOptions(req: Map<String, Any?>): DeployRequestOptions {
        // Native CLI always sends `"forceStop": false` when `--force-stop` is omitted;
        // treat only explicit `true` as an override so `project-spec.json`'s
        // `forceStopActiveOpMode = true` is preserved by default.
        val forceStopVal = if (req["forceStop"] == true) true else null
        val toastVal = req["toast"] as? Boolean
        return DeployRequestOptions(
            mode = req.str("mode"),
            serial = req.str("serial"),
            wifiHost = req.str("wifiHost"),
            wifiPort = req.intOr("wifiPort", 0),
            serverPort = req.intOr("serverPort", 0),
            forceFull = req.boolOr("forceFull", false),
            forceStop = forceStopVal,
            forceReload = req.boolOr("forceReload", false),
            compress = req.str("compress"),
            toast = toastVal,
        )
    }

    private fun writeStateFileAtomically() {
        val json = MiniJson.encodeObject(
            linkedMapOf(
                "pid" to pid,
                "socketPath" to if (boundUnixSocket) config.socketPath.toAbsolutePath().toString() else "",
                "tcpPort" to actualTcpPort,
                "version" to DaemonConfig.DAEMON_VERSION,
                "protocolVersion" to DaemonConfig.IPC_PROTOCOL_VERSION,
                "startedAtMs" to startedAtMs,
            )
        )
        config.stateFile.parentFile?.mkdirs()
        val tmp = File(config.stateFile.parentFile, "${config.stateFile.name}.$pid.tmp")
        tmp.writeText(json + "\n", StandardCharsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(),
                config.stateFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), config.stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun startIdleWatchdog() {
        val timeout = config.idleTimeoutMs
        if (timeout <= 0L) return
        val intervalMs = (timeout / 4L).coerceIn(100L, 30_000L)
        watchdog.scheduleAtFixedRate({
            if (!running.get()) return@scheduleAtFixedRate
            if (inFlightRequests.get() > 0) return@scheduleAtFixedRate
            val idle = System.currentTimeMillis() - lastActivityMs.get()
            if (idle >= timeout) {
                stop()
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
    }

    private fun registerShutdownHook() {
        val hook = Thread({
            if (running.compareAndSet(true, false)) {
                cleanupResources()
                stoppedLatch.countDown()
            }
        }, "flashd-shutdown-hook")
        shutdownHook = hook
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
    }

    private fun cleanupResources() {
        runCatching { unixServer?.close() }
        unixServer = null
        runCatching { tcpServer?.close() }
        tcpServer = null
        runCatching { watchdog.shutdownNow() }
        runCatching { clientExecutor.shutdownNow() }
        runCatching { transport.closeAll() }

        // Only remove state/socket files if they still belong to this daemon's PID
        val stateOwnedByUs = isStateFileOwnedByCurrentPid()
        if (boundUnixSocket && stateOwnedByUs) {
            runCatching { Files.deleteIfExists(config.socketPath) }
        }
        if (stateOwnedByUs) {
            runCatching { config.stateFile.delete() }
        }
        shutdownHook?.let { hook ->
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
            shutdownHook = null
        }
    }

    private fun isStateFileOwnedByCurrentPid(): Boolean {
        if (!config.stateFile.isFile) return true
        return try {
            val map = MiniJson.parseObject(config.stateFile.readText(StandardCharsets.UTF_8))
            val filePid = (map["pid"] as? Number)?.toLong()
            filePid == null || filePid == pid
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private fun canonicalKey(file: File): String =
            runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

        /**
         * Probes an existing Unix domain socket with a non-blocking `{"cmd":"ping"}\n` using
         * [Selector] (never calling `.socket()` on a Unix channel) to distinguish a live daemon
         * from a stale socket file left behind after a crash.
         */
        internal fun isLiveUnixDaemon(socketPath: Path, timeoutMs: Long = 500L): Boolean {
            return try {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                    ch.configureBlocking(false)
                    if (!ch.connect(UnixDomainSocketAddress.of(socketPath))) {
                        Selector.open().use { sel ->
                            ch.register(sel, SelectionKey.OP_CONNECT)
                            if (sel.select(timeoutMs) == 0) return false
                            if (!ch.finishConnect()) return false
                        }
                    }
                    val reqBuf = ByteBuffer.wrap("{\"cmd\":\"ping\"}\n".toByteArray(StandardCharsets.UTF_8))
                    while (reqBuf.hasRemaining()) {
                        ch.write(reqBuf)
                    }
                    Selector.open().use { sel ->
                        ch.register(sel, SelectionKey.OP_READ)
                        if (sel.select(timeoutMs) == 0) return false
                        val respBuf = ByteBuffer.allocate(512)
                        val n = ch.read(respBuf)
                        if (n <= 0) return false
                        val resp = String(respBuf.array(), 0, n, StandardCharsets.UTF_8)
                        resp.contains("\"ok\":true")
                    }
                }
            } catch (_: Throwable) {
                false
            }
        }

        private fun Map<String, Any?>.str(key: String): String = (this[key] as? String)?.trim().orEmpty()
        private fun Map<String, Any?>.intOr(key: String, default: Int): Int =
            (this[key] as? Number)?.toInt() ?: default

        private fun Map<String, Any?>.boolOr(key: String, default: Boolean): Boolean =
            this[key] as? Boolean ?: default
    }
}
