package com.flashftc.adb

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.OpModeInfo
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

class PersistentFlashSessionTest {
    @AfterEach
    fun tearDownPool() {
        FlashTransportClient.closeAllWarmSessions()
    }

    @Test
    fun `PersistentFlashSession reuses a single ADB TCP tunnel across ping, status, raw and gzip deploys, inspect, and clear`() {
        val acceptedTunnels = AtomicInteger(0)
        val receivedRequests = CopyOnWriteArrayList<String>()
        val capturedDeploys = CopyOnWriteArrayList<Triple<String?, FlashManifest, ByteArray>>()

        val server = startMockKeepAliveAdbServer(
            onTunnelOpened = { acceptedTunnels.incrementAndGet() },
            handler = { req ->
                receivedRequests.add("${req.method} ${req.path}")
                when {
                    req.method == "GET" && req.path == "/flash/ping" ->
                        MockHttpReply(200, """{"ok":true,"protocolVersion":1}""")
                    req.method == "GET" && req.path == "/flash/status" ->
                        MockHttpReply(
                            200,
                            RuntimeStatus(hotLoaded = true, generationId = "gen-0", sha256 = "sha0", deltaDepth = 1).toJson(),
                        )
                    req.method == "POST" && req.path.startsWith("/flash/deploy") -> {
                        val (manifest, dex) = decodeDeployBody(req.body, req.contentEncoding)
                        capturedDeploys.add(Triple(req.contentEncoding, manifest, dex))
                        MockHttpReply(
                            200,
                            DeployResult(
                                status = DeployStatus.APPLIED,
                                message = "Applied ${manifest.generationId}",
                                generationId = manifest.generationId,
                                sha256 = manifest.sha256,
                                deltaDepth = manifest.deltaDepth,
                            ).toJson(),
                        )
                    }
                    req.method == "GET" && req.path.startsWith("/flash/inspect") ->
                        MockHttpReply(200, """{"opMode":"Test","hotLoaded":true}""")
                    req.method == "POST" && req.path == "/flash/clear" ->
                        MockHttpReply(200, DeployResult(DeployStatus.CLEARED, "Cleared").toJson())
                    else -> MockHttpReply(404, """{"error":"not found"}""")
                }
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            val client = FlashTransportClient(proto, serverPort = 18345)

            client.openSession("de55d91bca8a7af5").use { session ->
                assertFalse(session.isConnected)
                assertEquals(0, session.connectCount)

                assertTrue(session.ping())
                assertTrue(session.isConnected)
                assertEquals(1, session.connectCount)

                val status = session.getStatus()
                assertEquals("gen-0", status.generationId)
                assertEquals(1, status.deltaDepth)

                val rawDex = ByteArray(16 * 1024) { (it % 97).toByte() }
                val rawManifest = sampleManifest("gen-raw", rawDex)
                val r1 = session.deploy(rawManifest, rawDex, compress = false)
                assertEquals(DeployStatus.APPLIED, r1.status)

                val gzDex = ByteArray(32 * 1024) { ((it / 8) and 0x7F).toByte() }
                val gzManifest = sampleManifest("gen-gz", gzDex)
                val r2 = session.deploy(gzManifest, gzDex, compress = true)
                assertEquals(DeployStatus.APPLIED, r2.status)

                val inspect = session.inspectOpMode("Test")
                assertTrue(inspect.contains("hotLoaded"))

                val cleared = session.clear()
                assertEquals(DeployStatus.CLEARED, cleared.status)

                assertTrue(session.ping())

                // All 7 requests reused ONE single ADB TCP tunnel!
                assertEquals(1, session.connectCount)
                assertEquals(1, acceptedTunnels.get())
                assertEquals(7, receivedRequests.size)
                assertTrue(session.isConnected)

                assertNull(capturedDeploys[0].first)
                assertArrayEquals(rawDex, capturedDeploys[0].third)
                assertEquals("gzip", capturedDeploys[1].first)
                assertArrayEquals(gzDex, capturedDeploys[1].third)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `PersistentFlashSession transparently reconnects once when server drops an idle keep-alive socket`() {
        val acceptedTunnels = AtomicInteger(0)
        val requestCounter = AtomicInteger(0)

        val server = startMockKeepAliveAdbServer(
            onTunnelOpened = { acceptedTunnels.incrementAndGet() },
            handler = { req ->
                val n = requestCounter.incrementAndGet()
                // After answering request #1 (ping) without sending Connection: close, abruptly drop socket
                // to simulate Control Hub 60s idle timeout or app restart between requests!
                val dropAfterReply = (n == 1)
                when {
                    req.path == "/flash/ping" ->
                        MockHttpReply(200, """{"ok":true}""", dropSocketSilentlyAfterReply = dropAfterReply)
                    req.path == "/flash/status" ->
                        MockHttpReply(200, RuntimeStatus(hotLoaded = true, generationId = "gen-after-reconnect").toJson())
                    req.path.startsWith("/flash/deploy") -> {
                        val (manifest, _) = decodeDeployBody(req.body, req.contentEncoding)
                        MockHttpReply(
                            200,
                            DeployResult(DeployStatus.APPLIED, "Applied", manifest.generationId, manifest.sha256).toJson(),
                        )
                    }
                    else -> MockHttpReply(404, "{}")
                }
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            PersistentFlashSession(proto, serial = "hub-1", serverPort = 18345).use { session ->
                assertTrue(session.ping())
                assertEquals(1, session.connectCount)

                // Wait briefly so server's close() reaches client TCP stack
                Thread.sleep(40)

                // Request #2 hits EOF/reset on stale reused socket -> transparently reconnects ONCE and succeeds!
                val dex = "reconnected-dex".toByteArray()
                val res = session.deploy(sampleManifest("gen-2", dex), dex)
                assertEquals(DeployStatus.APPLIED, res.status)
                assertEquals("gen-2", res.generationId)
                assertEquals(2, session.connectCount)
                assertEquals(2, acceptedTunnels.get())

                // Request #3 reuses the newly opened tunnel #2 cleanly
                val status = session.getStatus()
                assertEquals("gen-after-reconnect", status.generationId)
                assertEquals(2, session.connectCount)
                assertEquals(2, acceptedTunnels.get())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `PersistentFlashSession throws FlashServerUnreachableException if reconnect fails after server stops`() {
        val serverOnline = AtomicBoolean(true)

        val server = startMockKeepAliveAdbServer(
            allowTcpOpen = { serverOnline.get() },
            handler = {
                // Drop socket after first reply while server goes offline
                serverOnline.set(false)
                MockHttpReply(200, """{"ok":true}""", dropSocketSilentlyAfterReply = true)
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            PersistentFlashSession(proto, serial = "hub-stop", serverPort = 18345).use { session ->
                assertTrue(session.ping())
                Thread.sleep(40)

                assertThrows(FlashServerUnreachableException::class.java) {
                    session.getStatus()
                }
                assertFalse(session.isConnected)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `PersistentFlashSession does not retry POST when response body is truncated mid-stream`() {
        val deployCalls = AtomicInteger(0)

        val server = startMockKeepAliveAdbServer(
            handler = { req ->
                if (req.path == "/flash/ping") {
                    MockHttpReply(200, """{"ok":true}""")
                } else {
                    deployCalls.incrementAndGet()
                    MockHttpReply(200, """{"status":"APPLIED","message":"truncated""", truncateBodyAndDrop = true)
                }
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            PersistentFlashSession(proto, serial = "hub-trunc", serverPort = 18345).use { session ->
                assertTrue(session.ping())
                val dex = "dex".toByteArray()
                assertThrows(FlashServerUnreachableException::class.java) {
                    session.deploy(sampleManifest("gen-trunc", dex), dex)
                }
                assertEquals(1, deployCalls.get(), "Must NOT re-POST when server already started responding")
                assertFalse(session.isConnected)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `deployDeltaOrFull succeeds on delta match and falls back seamlessly over same keep-alive socket on DELTA_BASE_MISMATCH`() {
        val acceptedTunnels = AtomicInteger(0)
        val activeHubGen = java.util.concurrent.atomic.AtomicReference("gen-base-0")
        val activeHubSha = java.util.concurrent.atomic.AtomicReference("sha-base-0")
        val capturedEncodings = CopyOnWriteArrayList<String?>()

        val server = startMockKeepAliveAdbServer(
            onTunnelOpened = { acceptedTunnels.incrementAndGet() },
            handler = { req ->
                val (manifest, _) = decodeDeployBody(req.body, req.contentEncoding)
                capturedEncodings.add(req.contentEncoding)
                if (manifest.isDelta) {
                    if (manifest.deltaBaseGenerationId == activeHubGen.get() &&
                        manifest.deltaBaseSha256 == activeHubSha.get()
                    ) {
                        activeHubGen.set(manifest.generationId)
                        activeHubSha.set(manifest.sha256)
                        MockHttpReply(
                            200,
                            DeployResult(
                                status = DeployStatus.APPLIED,
                                message = "Delta applied",
                                generationId = manifest.generationId,
                                sha256 = manifest.sha256,
                                deltaDepth = manifest.deltaDepth,
                                opModes = listOf(OpModeInfo("Tele", "Test", "TELEOP", "org.firstinspires.ftc.teamcode.Tele")),
                            ).toJson(),
                        )
                    } else {
                        MockHttpReply(
                            200,
                            DeployResult(
                                status = DeployStatus.DELTA_BASE_MISMATCH,
                                message = "Hub has ${activeHubGen.get()}, delta expected ${manifest.deltaBaseGenerationId}",
                                generationId = activeHubGen.get(),
                                sha256 = activeHubSha.get(),
                            ).toJson(),
                        )
                    }
                } else {
                    activeHubGen.set(manifest.generationId)
                    activeHubSha.set(manifest.sha256)
                    MockHttpReply(
                        200,
                        DeployResult(
                            status = DeployStatus.APPLIED,
                            message = "Full applied",
                            generationId = manifest.generationId,
                            sha256 = manifest.sha256,
                            deltaDepth = 0,
                        ).toJson(),
                    )
                }
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            val client = FlashTransportClient(proto, serverPort = 18345)
            val wifiDevice = AdbDevice("192.168.43.1:5555", "device", TransportType.WIFI, model = "Control_Hub_v1_0")

            // 1. Matching delta -> applied directly, fullPayloadProvider NOT called!
            val tinyDelta1 = ByteArray(1024) { it.toByte() }
            val deltaManifest1 = sampleManifest("delta-1", tinyDelta1).copy(
                deltaBaseGenerationId = "gen-base-0",
                deltaBaseSha256 = "sha-base-0",
                deltaDepth = 1,
                deltaClassCount = 1,
            )
            var fullProviderCalls = 0
            var mismatchCalls = 0

            val r1 = client.deployDeltaOrFull(
                device = wifiDevice,
                manifest = deltaManifest1,
                dexBytes = tinyDelta1,
                fullPayloadProvider = {
                    fullProviderCalls++
                    error("Should not invoke fullPayloadProvider when delta matches")
                },
                onDeltaMismatch = { mismatchCalls++ },
            )
            assertEquals(DeployStatus.APPLIED, r1.status)
            assertEquals("delta-1", r1.generationId)
            assertEquals(1, r1.deltaDepth)
            assertEquals(0, fullProviderCalls)
            assertEquals(0, mismatchCalls)
            assertEquals(1, acceptedTunnels.get())

            // 2. Simulate hub clear/mismatch -> DELTA_BASE_MISMATCH triggers lazy full fallback on SAME tunnel!
            activeHubGen.set(null)
            activeHubSha.set(null)

            val tinyDelta2 = ByteArray(1024) { (it + 7).toByte() } // <= 4KB -> raw on Wi-Fi
            val deltaManifest2 = sampleManifest("delta-2", tinyDelta2).copy(
                deltaBaseGenerationId = "delta-1",
                deltaBaseSha256 = deltaManifest1.sha256,
                deltaDepth = 2,
                deltaClassCount = 1,
            )
            val largeFull = ByteArray(16 * 1024) { ((it / 5) and 0x7F).toByte() } // > 4KB -> auto-gzipped on Wi-Fi!
            val fullManifest = sampleManifest("full-2", largeFull)

            val r2 = client.deployDeltaOrFull(
                device = wifiDevice,
                manifest = deltaManifest2,
                dexBytes = tinyDelta2,
                fullPayloadProvider = {
                    fullProviderCalls++
                    fullManifest to largeFull
                },
                onDeltaMismatch = { mismatchCalls++ },
            )
            assertEquals(DeployStatus.APPLIED, r2.status)
            assertEquals("full-2", r2.generationId)
            assertEquals(0, r2.deltaDepth)
            assertEquals(1, fullProviderCalls)
            assertEquals(1, mismatchCalls)
            // STILL only ONE ADB TCP tunnel opened across all 3 requests (delta1, delta2-mismatch, full2)!
            assertEquals(1, acceptedTunnels.get())
            // Wi-Fi auto-compression evaluated independently: tiny delta raw, large full fallback gzipped!
            assertNull(capturedEncodings[1])
            assertEquals("gzip", capturedEncodings[2])
        } finally {
            server.close()
        }
    }

    @Test
    fun `FlashTransportClient warm session pool shares one tunnel safely across instances and concurrent threads`() {
        val acceptedTunnels = AtomicInteger(0)
        val totalRequests = AtomicInteger(0)

        val server = startMockKeepAliveAdbServer(
            onTunnelOpened = { acceptedTunnels.incrementAndGet() },
            handler = {
                totalRequests.incrementAndGet()
                MockHttpReply(200, """{"ok":true}""")
            },
        )

        try {
            val proto1 = AdbProtocol(host = "127.0.0.1", port = server.port)
            val proto2 = AdbProtocol(host = "127.0.0.1", port = server.port)
            val client1 = FlashTransportClient(proto1, serverPort = 18345)
            val client2 = FlashTransportClient(proto2, serverPort = 18345)

            val pool = Executors.newFixedThreadPool(4)
            try {
                val tasks = (0 until 20).map { i ->
                    Callable {
                        val c = if (i % 2 == 0) client1 else client2
                        assertTrue(c.ping("de55d91bca8a7af5"))
                    }
                }
                pool.invokeAll(tasks).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }

            assertEquals(20, totalRequests.get())
            assertEquals(1, acceptedTunnels.get(), "Expected all 20 calls across 2 clients & 4 threads to share 1 warm tunnel")

            // Closing warm session forces fresh tunnel on next request
            FlashTransportClient.closeWarmSession("de55d91bca8a7af5", serverPort = 18345, adbPort = server.port)
            assertTrue(client1.ping("de55d91bca8a7af5"))
            assertEquals(2, acceptedTunnels.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun `toast query parameter is omitted by default and appended as toast=false only when disabled on deploy and clear`() {
        val capturedPaths = CopyOnWriteArrayList<String>()
        val server = startMockKeepAliveAdbServer(
            handler = { req ->
                capturedPaths.add("${req.method} ${req.path}")
                when {
                    req.path.startsWith("/flash/deploy") -> {
                        val (manifest, _) = decodeDeployBody(req.body, req.contentEncoding)
                        MockHttpReply(
                            200,
                            DeployResult(DeployStatus.APPLIED, "Applied", manifest.generationId, manifest.sha256).toJson(),
                        )
                    }
                    req.path.startsWith("/flash/clear") ->
                        MockHttpReply(200, DeployResult(DeployStatus.CLEARED, "Cleared").toJson())
                    else -> MockHttpReply(404, "{}")
                }
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            val client = FlashTransportClient(proto, serverPort = 18345)
            val device = AdbDevice("de55d91bca8a7af5", "device", TransportType.USB, model = "Control_Hub_v1_0")
            val dex = "toast-test-dex".toByteArray()
            val manifest = sampleManifest("gen-toast", dex)

            client.deployDirect(device, manifest, dex)
            client.deployDirect(device, manifest, dex, toast = false)
            client.deployDirect(device, manifest, dex, forceStop = true, forceReload = true, toast = false)
            client.clear(device.serial)
            client.clear(device.serial, toast = false)

            assertEquals(
                listOf(
                    "POST /flash/deploy",
                    "POST /flash/deploy?toast=false",
                    "POST /flash/deploy?forceStop=true&force=true&toast=false",
                    "POST /flash/clear",
                    "POST /flash/clear?toast=false",
                ),
                capturedPaths.toList(),
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `getStatus parses activeWarning when set, null when clear, and null on legacy hub responses`() {
        val step = AtomicInteger(0)
        val server = startMockKeepAliveAdbServer(
            handler = { req ->
                if (req.method == "GET" && req.path == "/flash/status") {
                    when (step.getAndIncrement()) {
                        0 -> MockHttpReply(
                            200,
                            RuntimeStatus(
                                hotLoaded = true,
                                generationId = "gen-1",
                                sha256 = "sha1",
                                activeWarning = "FlashFTC hot-load error: Unsupported Content-Encoding: br",
                            ).toJson(),
                        )
                        1 -> MockHttpReply(
                            200,
                            RuntimeStatus(
                                hotLoaded = true,
                                generationId = "gen-1",
                                sha256 = "sha1",
                                activeWarning = null,
                            ).toJson(),
                        )
                        else -> MockHttpReply(
                            200,
                            """{"protocolVersion":1,"runtimeVersion":"0.1.0","hotLoaded":false}""",
                        )
                    }
                } else {
                    MockHttpReply(404, "{}")
                }
            },
        )

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = server.port)
            val client = FlashTransportClient(proto, serverPort = 18345)
            client.openSession("de55d91bca8a7af5").use { session ->
                val s1 = session.getStatus()
                assertEquals("FlashFTC hot-load error: Unsupported Content-Encoding: br", s1.activeWarning)

                val s2 = session.getStatus()
                assertNull(s2.activeWarning)

                val s3 = session.getStatus()
                assertNull(s3.activeWarning)
                assertEquals(1, session.connectCount)
            }
        } finally {
            server.close()
        }
    }

    private fun sampleManifest(genId: String, dex: ByteArray) = FlashManifest(
        generationId = genId,
        sha256 = FlashConstants.sha256Hex(dex),
        dexSizeBytes = dex.size.toLong(),
        classCount = 5,
        buildTimestampMs = 1_000L,
        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
        preIndexed = true,
    )

    private data class MockHttpRequest(
        val method: String,
        val path: String,
        val contentEncoding: String?,
        val connectionHeader: String?,
        val body: ByteArray,
    )

    private data class MockHttpReply(
        val statusCode: Int,
        val body: String,
        val connectionClose: Boolean = false,
        val dropSocketSilentlyAfterReply: Boolean = false,
        val truncateBodyAndDrop: Boolean = false,
    )

    private class MockAdbServerHandle(
        val port: Int,
        private val serverSocket: ServerSocket,
        private val thread: Thread,
    ) : AutoCloseable {
        override fun close() {
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }

    private fun startMockKeepAliveAdbServer(
        allowTcpOpen: () -> Boolean = { true },
        onTunnelOpened: () -> Unit = {},
        handler: (MockHttpRequest) -> MockHttpReply,
    ): MockAdbServerHandle {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val t = thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val output = BufferedOutputStream(sock.getOutputStream())
                        while (true) {
                            val lenBuf = ByteArray(4)
                            if (readFull(input, lenBuf) < 4) break
                            val len = String(lenBuf, StandardCharsets.US_ASCII).toInt(16)
                            val cmdBytes = ByteArray(len)
                            if (readFull(input, cmdBytes) < len) break
                            val cmd = String(cmdBytes, StandardCharsets.UTF_8)

                            when {
                                cmd.startsWith("host:transport:") -> {
                                    output.write("OKAY".toByteArray(StandardCharsets.US_ASCII))
                                    output.flush()
                                }
                                cmd.startsWith("tcp:") -> {
                                    if (!allowTcpOpen()) {
                                        output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                        val msg = "closed".toByteArray(StandardCharsets.UTF_8)
                                        output.write(String.format("%04x", msg.size).toByteArray(StandardCharsets.US_ASCII))
                                        output.write(msg)
                                        output.flush()
                                        break
                                    }
                                    output.write("OKAY".toByteArray(StandardCharsets.US_ASCII))
                                    output.flush()
                                    onTunnelOpened()

                                    // HTTP/1.1 Keep-Alive loop
                                    while (true) {
                                        val reqLine = readLine(input) ?: break
                                        val parts = reqLine.split(' ')
                                        if (parts.size < 2) break
                                        val method = parts[0]
                                        val path = parts[1]
                                        var contentLength = 0
                                        var contentEncoding: String? = null
                                        var connHdr: String? = null
                                        while (true) {
                                            val h = readLine(input) ?: break
                                            if (h.isEmpty()) break
                                            val colon = h.indexOf(':')
                                            if (colon > 0) {
                                                val k = h.substring(0, colon).trim().lowercase()
                                                val v = h.substring(colon + 1).trim()
                                                when (k) {
                                                    "content-length" -> contentLength = v.toIntOrNull() ?: 0
                                                    "content-encoding" -> contentEncoding = v
                                                    "connection" -> connHdr = v
                                                }
                                            }
                                        }
                                        val body = ByteArray(contentLength)
                                        if (contentLength > 0 && readFull(input, body) < contentLength) break

                                        val reply = handler(
                                            MockHttpRequest(method, path, contentEncoding, connHdr, body)
                                        )
                                        val bodyBytes = reply.body.toByteArray(StandardCharsets.UTF_8)
                                        if (reply.truncateBodyAndDrop) {
                                            val hdr = "HTTP/1.1 ${reply.statusCode} OK\r\n" +
                                                "Content-Type: application/json\r\n" +
                                                "Content-Length: ${bodyBytes.size + 256}\r\n" +
                                                "Connection: keep-alive\r\n\r\n"
                                            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                            output.write(bodyBytes)
                                            output.flush()
                                            break
                                        }
                                        val closeAfter = reply.connectionClose ||
                                            connHdr.equals("close", ignoreCase = true)
                                        val connReply = if (closeAfter) "close" else "keep-alive"
                                        val hdr = "HTTP/1.1 ${reply.statusCode} OK\r\n" +
                                            "Content-Type: application/json\r\n" +
                                            "Content-Length: ${bodyBytes.size}\r\n" +
                                            "Connection: $connReply\r\n\r\n"
                                        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                        output.write(bodyBytes)
                                        output.flush()
                                        if (closeAfter || reply.dropSocketSilentlyAfterReply) {
                                            break
                                        }
                                    }
                                    break
                                }
                                else -> break
                            }
                        }
                    }
                }
            }
        }
        return MockAdbServerHandle(server.localPort, server, t)
    }

    private fun decodeDeployBody(wireBody: ByteArray, contentEncoding: String?): Pair<FlashManifest, ByteArray> {
        val raw = if (contentEncoding.equals("gzip", ignoreCase = true)) {
            GZIPInputStream(ByteArrayInputStream(wireBody)).use { it.readBytes() }
        } else {
            wireBody
        }
        val mLen = ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val manifest = FlashManifest.fromJson(String(raw, 4, mLen, StandardCharsets.UTF_8))
        val dex = raw.copyOfRange(4 + mLen, raw.size)
        return manifest to dex
    }

    private fun readFull(input: BufferedInputStream, target: ByteArray): Int {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun readLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var any = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (any) baos.toString(StandardCharsets.US_ASCII) else null
            any = true
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
        }
    }
}
