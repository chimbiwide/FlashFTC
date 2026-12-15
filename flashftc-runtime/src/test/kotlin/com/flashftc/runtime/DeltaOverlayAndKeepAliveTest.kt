package com.flashftc.runtime

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

class DeltaOverlayAndKeepAliveTest {

    @Test
    fun `DeltaOverlayValidator enforces exact base generation, sha256, file existence, and depth limit`(@TempDir tmp: File) {
        val baseFile = File(tmp, "gen0_base.dex").apply { writeBytes("base-dex".toByteArray()) }
        val delta1File = File(tmp, "gen1_delta.dex").apply { writeBytes("delta-1".toByteArray()) }

        val baseState = DeltaBaseState(
            generationId = "gen-1",
            sha256 = "AABBCCDD00112233",
            deltaDepth = 1,
            dexFiles = listOf(delta1File, baseFile),
        )

        val validManifest = FlashManifest(
            generationId = "gen-2",
            sha256 = "ffeeddcc",
            dexSizeBytes = 6_400L,
            classCount = 154,
            buildTimestampMs = 1L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            deltaBaseGenerationId = "gen-1",
            deltaBaseSha256 = "aabbccdd00112233", // case-insensitive match
            deltaDepth = 2,
            deltaClassCount = 2,
        )

        // 1. Valid delta match increments depth cleanly
        val ok = DeltaOverlayValidator.validate(validManifest, baseState)
        assertTrue(ok is DeltaValidationResult.Valid)
        assertEquals(2, (ok as DeltaValidationResult.Valid).nextDepth)

        // 2. Missing active base (e.g., fresh boot or after flashClear) -> DELTA_BASE_MISMATCH
        assertTrue(DeltaOverlayValidator.validate(validManifest, null) is DeltaValidationResult.Mismatch)

        // 3. Generation ID mismatch -> DELTA_BASE_MISMATCH
        val wrongGen = validManifest.copy(deltaBaseGenerationId = "gen-0")
        assertTrue(DeltaOverlayValidator.validate(wrongGen, baseState) is DeltaValidationResult.Mismatch)

        // 4. SHA-256 mismatch or missing deltaBaseSha256 -> DELTA_BASE_MISMATCH
        val wrongSha = validManifest.copy(deltaBaseSha256 = "deadbeef")
        assertTrue(DeltaOverlayValidator.validate(wrongSha, baseState) is DeltaValidationResult.Mismatch)
        val missingSha = validManifest.copy(deltaBaseSha256 = null)
        assertTrue(DeltaOverlayValidator.validate(missingSha, baseState) is DeltaValidationResult.Mismatch)

        // 5. Depth cap exceeded -> DELTA_BASE_MISMATCH
        val tooDeepBase = baseState.copy(deltaDepth = DeltaOverlayValidator.MAX_RUNTIME_DELTA_DEPTH)
        assertTrue(DeltaOverlayValidator.validate(validManifest, tooDeepBase) is DeltaValidationResult.Mismatch)

        // 6. Prior DEX file deleted from disk -> DELTA_BASE_MISMATCH
        assertTrue(baseFile.delete())
        val missingFileResult = DeltaOverlayValidator.validate(validManifest, baseState)
        assertTrue(missingFileResult is DeltaValidationResult.Mismatch)
        assertTrue((missingFileResult as DeltaValidationResult.Mismatch).reason.contains("gen0_base.dex"))

        // 7. In-memory stack without disk files is accepted when hasInMemoryStack=true
        val inMemBase = baseState.copy(dexFiles = emptyList(), hasInMemoryStack = true)
        assertTrue(DeltaOverlayValidator.validate(validManifest, inMemBase) is DeltaValidationResult.Valid)
        val emptyBase = baseState.copy(dexFiles = emptyList(), hasInMemoryStack = false)
        assertTrue(DeltaOverlayValidator.validate(validManifest, emptyBase) is DeltaValidationResult.Mismatch)
    }

    @Test
    fun `DexPayloadLoader joins ordered stack paths and preserves all active stack files during pruning`(@TempDir tmp: File) {
        val base = File(tmp, "gen0_base.dex").apply { writeBytes("0".toByteArray()) }
        val d1 = File(tmp, "gen1_delta.dex").apply { writeBytes("1".toByteArray()) }
        val d2 = File(tmp, "gen2_delta.dex").apply { writeBytes("2".toByteArray()) }
        val d3 = File(tmp, "gen3_delta.dex").apply { writeBytes("3".toByteArray()) }
        val old1 = File(tmp, "old_gen_a.dex").apply {
            writeBytes("a".toByteArray())
            setLastModified(1_000L)
        }
        val old2 = File(tmp, "old_gen_b.dex").apply {
            writeBytes("b".toByteArray())
            setLastModified(2_000L)
        }
        val old3 = File(tmp, "old_gen_c.dex").apply {
            writeBytes("c".toByteArray())
            setLastModified(3_000L)
        }

        val ordered = listOf(d3, d2, d1, base)
        assertEquals(
            "${d3.absolutePath}${File.pathSeparator}${d2.absolutePath}${File.pathSeparator}${d1.absolutePath}${File.pathSeparator}${base.absolutePath}",
            DexPayloadLoader.joinDexPaths(ordered),
        )

        val keepNames = ordered.map { it.name }.toSet()
        DexPayloadLoader.pruneDirectory(tmp, keepNames, extraKeepCount = 1)

        // All 4 active stack layers MUST survive pruning!
        assertTrue(base.isFile)
        assertTrue(d1.isFile)
        assertTrue(d2.isFile)
        assertTrue(d3.isFile)
        // Newest 1 extra non-active file kept, older ones pruned
        assertTrue(old3.isFile)
        assertFalse(old2.isFile)
        assertFalse(old1.isFile)
    }

    @Test
    fun `ClassScanner parallel pre-indexed loader uses multiple threads and preserves deterministic order`() {
        val candidates = listOf(
            "java.lang.String",
            "java.lang.Integer",
            "com.flashftc.missing.DoesNotExistOne",
            "java.lang.Long",
            "java.lang.Double",
            "java.lang.Boolean",
            "com.flashftc.missing.DoesNotExistTwo",
            "java.lang.StringBuilder",
            "java.util.ArrayList",
            "java.util.HashMap",
            "java.util.HashSet",
            "java.util.LinkedHashMap",
        )

        val seenThreads = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val activeConcurrency = AtomicInteger(0)
        val maxConcurrency = AtomicInteger(0)

        val trackingLoader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                seenThreads.add(Thread.currentThread().name)
                val now = activeConcurrency.incrementAndGet()
                maxConcurrency.accumulateAndGet(now, ::maxOf)
                try {
                    // Brief pause so all 4 workers overlap deterministically
                    Thread.sleep(15)
                    return super.loadClass(name, resolve)
                } finally {
                    activeConcurrency.decrementAndGet()
                }
            }
        }

        val loaded = ClassScanner.loadClassesForPreIndexed(candidates, trackingLoader)
        assertEquals(candidates.size, loaded.size)
        for (i in candidates.indices) {
            assertEquals(candidates[i], loaded[i].className)
            if (candidates[i].startsWith("com.flashftc.missing.")) {
                assertNull(loaded[i].loadedClass)
                assertNotNull(loaded[i].loadWarning)
            } else {
                assertEquals(candidates[i], loaded[i].loadedClass?.name)
                assertNull(loaded[i].loadWarning)
            }
        }
        assertTrue(
            seenThreads.size >= 2 && seenThreads.any { it.startsWith("FlashFTC-Loader-") },
            "Expected parallel FlashFTC-Loader worker threads, saw: $seenThreads",
        )
        assertTrue(
            maxConcurrency.get() >= 2,
            "Expected concurrent overlapping class loads, maxConcurrency=${maxConcurrency.get()}",
        )

        // Small candidate list (< 4) stays sequential on the calling thread
        val smallThreads = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val smallLoader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                smallThreads.add(Thread.currentThread().name)
                return super.loadClass(name, resolve)
            }
        }
        val smallLoaded = ClassScanner.loadClassesForPreIndexed(
            listOf("java.lang.String", "java.lang.Integer"),
            smallLoader,
        )
        assertEquals(2, smallLoaded.size)
        assertEquals(setOf(Thread.currentThread().name), smallThreads)
    }

    @Test
    fun `HotReloadServer supports HTTP 1_1 Keep-Alive multi-request sessions including raw, delta mismatch, gzip, and clean close`() {
        val deployCount = AtomicInteger(0)
        var lastDex: ByteArray? = null
        var lastManifest: FlashManifest? = null

        val fakeHandler = object : HotReloadRequestHandler {
            override fun getStatus(): RuntimeStatus = RuntimeStatus(
                hotLoaded = deployCount.get() > 0,
                generationId = lastManifest?.generationId,
                sha256 = lastManifest?.sha256,
                deltaDepth = lastManifest?.deltaDepth ?: 0,
            )

            override fun handleIncomingDeploy(
                manifest: FlashManifest,
                dexBytes: ByteArray,
                forceStop: Boolean,
                forceReload: Boolean,
            ): DeployResult {
                deployCount.incrementAndGet()
                if (manifest.isDelta && manifest.deltaBaseGenerationId == "stale-base") {
                    return DeployResult(
                        status = DeployStatus.DELTA_BASE_MISMATCH,
                        message = "Active base mismatch",
                        generationId = lastManifest?.generationId,
                        sha256 = lastManifest?.sha256,
                        deltaDepth = 0,
                    )
                }
                lastManifest = manifest
                lastDex = dexBytes
                return DeployResult(
                    status = DeployStatus.APPLIED,
                    message = "Applied ${manifest.generationId}",
                    generationId = manifest.generationId,
                    sha256 = FlashConstants.sha256Hex(dexBytes),
                    reloadTimeMs = 17L,
                    deltaDepth = manifest.deltaDepth,
                )
            }

            override fun clearHotLoad(): DeployResult {
                lastManifest = null
                lastDex = null
                return DeployResult(DeployStatus.CLEARED, "cleared", deltaDepth = 0)
            }

            override fun inspectRegisteredOpModeJson(opModeName: String?): String = """{"found":false}"""
        }

        val server = HotReloadServer(
            port = 0,
            handler = fakeHandler,
            idleTimeoutMs = 5_000,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = { _, _ -> },
        )
        server.start()
        try {
            val port = server.boundPort
            val fullDex = ByteArray(120_000) { i -> ((i * 17 + 3) and 0xFF).toByte() }
            val deltaDex = ByteArray(6_200) { i -> ((i * 29 + 7) and 0xFF).toByte() }
            val fullManifest = FlashManifest(
                generationId = "gen-full-1",
                sha256 = FlashConstants.sha256Hex(fullDex),
                dexSizeBytes = fullDex.size.toLong(),
                classCount = 154,
                buildTimestampMs = 1L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                preIndexed = true,
            )
            val badDeltaManifest = fullManifest.copy(
                generationId = "gen-delta-bad",
                sha256 = FlashConstants.sha256Hex(deltaDex),
                dexSizeBytes = deltaDex.size.toLong(),
                deltaBaseGenerationId = "stale-base",
                deltaBaseSha256 = "0000",
                deltaDepth = 1,
                deltaClassCount = 1,
            )
            val goodDeltaManifest = badDeltaManifest.copy(
                generationId = "gen-delta-1",
                deltaBaseGenerationId = "gen-full-1",
                deltaBaseSha256 = fullManifest.sha256,
            )

            // ONE single persistent TCP socket running 7 sequential requests!
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val out = BufferedOutputStream(socket.getOutputStream())
                val inp = BufferedInputStream(socket.getInputStream())

                // 1. GET /flash/ping (HTTP/1.1 default keep-alive, no Connection header)
                writeAscii(out, "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
                val r1 = readFramedHttpResponse(inp)
                assertEquals(200, r1.statusCode)
                assertEquals("keep-alive", r1.headers["connection"]?.lowercase())
                assertTrue(r1.body.contains("\"ok\":true"))

                // 2. POST /flash/deploy (raw full DEX over SAME socket)
                sendFramedDeploy(out, port, fullManifest, fullDex, gzip = false, connectionHeader = "keep-alive")
                val r2 = readFramedHttpResponse(inp)
                assertEquals(200, r2.statusCode)
                assertEquals("keep-alive", r2.headers["connection"]?.lowercase())
                val d2 = DeployResult.fromJson(r2.body)
                assertEquals(DeployStatus.APPLIED, d2.status)
                assertEquals(0, d2.deltaDepth)
                assertArrayEquals(fullDex, lastDex)

                // 3. POST /flash/deploy returning DELTA_BASE_MISMATCH (HTTP 200) keeps socket alive!
                sendFramedDeploy(out, port, badDeltaManifest, deltaDex, gzip = false, connectionHeader = "keep-alive")
                val r3 = readFramedHttpResponse(inp)
                assertEquals(200, r3.statusCode)
                assertEquals("keep-alive", r3.headers["connection"]?.lowercase())
                val d3 = DeployResult.fromJson(r3.body)
                assertEquals(DeployStatus.DELTA_BASE_MISMATCH, d3.status)
                assertEquals("gen-full-1", d3.generationId)

                // 4. POST /flash/deploy (gzip-compressed delta over SAME persistent socket!)
                sendFramedDeploy(out, port, goodDeltaManifest, deltaDex, gzip = true, connectionHeader = "keep-alive")
                val r4 = readFramedHttpResponse(inp)
                assertEquals(200, r4.statusCode)
                assertEquals("keep-alive", r4.headers["connection"]?.lowercase())
                val d4 = DeployResult.fromJson(r4.body)
                assertEquals(DeployStatus.APPLIED, d4.status)
                assertEquals(1, d4.deltaDepth)
                assertArrayEquals(deltaDex, lastDex)

                // 5. GET /flash/status over SAME socket verifies deltaDepth=1
                writeAscii(out, "GET /flash/status HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: keep-alive\r\n\r\n")
                val r5 = readFramedHttpResponse(inp)
                assertEquals(200, r5.statusCode)
                assertEquals("keep-alive", r5.headers["connection"]?.lowercase())
                val status = RuntimeStatus.fromJson(r5.body)
                assertTrue(status.hotLoaded)
                assertEquals(1, status.deltaDepth)

                // 6. POST /flash/clear over SAME socket
                writeAscii(out, "POST /flash/clear HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: 0\r\n\r\n")
                val r6 = readFramedHttpResponse(inp)
                assertEquals(200, r6.statusCode)
                assertEquals("keep-alive", r6.headers["connection"]?.lowercase())
                assertEquals(DeployStatus.CLEARED, DeployResult.fromJson(r6.body).status)

                // 7. Final request with Connection: close closes the socket cleanly
                writeAscii(out, "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n")
                val r7 = readFramedHttpResponse(inp)
                assertEquals(200, r7.statusCode)
                assertEquals("close", r7.headers["connection"]?.lowercase())
                assertEquals(-1, inp.read(), "Server must close socket after Connection: close")
            }

            // HTTP/1.0 without Connection header defaults to close
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val out = BufferedOutputStream(socket.getOutputStream())
                val inp = BufferedInputStream(socket.getInputStream())
                writeAscii(out, "GET /flash/ping HTTP/1.0\r\n\r\n")
                val r = readFramedHttpResponse(inp)
                assertEquals(200, r.statusCode)
                assertEquals("close", r.headers["connection"]?.lowercase())
                assertEquals(-1, inp.read(), "HTTP/1.0 without keep-alive must close socket")
            }

            // Framing error (corrupt gzip) forces Connection: close to prevent stream desync
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val out = BufferedOutputStream(socket.getOutputStream())
                val inp = BufferedInputStream(socket.getInputStream())
                writeAscii(
                    out,
                    "POST /flash/deploy HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Encoding: gzip\r\nContent-Length: 10\r\nConnection: keep-alive\r\n\r\nnot-a-gzip",
                )
                val r = readFramedHttpResponse(inp)
                assertEquals(500, r.statusCode)
                assertEquals("close", r.headers["connection"]?.lowercase())
                assertEquals(-1, inp.read(), "Corrupt gzip stream must close connection to prevent desync")
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `HotReloadServer closes idle Keep-Alive sockets on idleTimeoutMs and tears down parked sockets on stop`() {
        val warnCount = AtomicInteger(0)
        val fakeHandler = object : HotReloadRequestHandler {
            override fun getStatus(): RuntimeStatus = RuntimeStatus(hotLoaded = false)
            override fun handleIncomingDeploy(
                manifest: FlashManifest,
                dexBytes: ByteArray,
                forceStop: Boolean,
                forceReload: Boolean,
            ): DeployResult = DeployResult(DeployStatus.APPLIED, "ok")

            override fun clearHotLoad(): DeployResult = DeployResult(DeployStatus.CLEARED, "cleared")
            override fun inspectRegisteredOpModeJson(opModeName: String?): String = """{"found":false}"""
        }

        // 1. Short idle timeout closes parked keep-alive socket cleanly with zero warnings
        val shortIdleServer = HotReloadServer(
            port = 0,
            handler = fakeHandler,
            idleTimeoutMs = 150,
            logInfo = {},
            logWarn = { _, _ -> warnCount.incrementAndGet() },
            logError = { _, _ -> warnCount.incrementAndGet() },
        )
        shortIdleServer.start()
        try {
            Socket("127.0.0.1", shortIdleServer.boundPort).use { socket ->
                socket.soTimeout = 2_000
                val out = BufferedOutputStream(socket.getOutputStream())
                val inp = BufferedInputStream(socket.getInputStream())
                writeAscii(out, "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n")
                val r = readFramedHttpResponse(inp)
                assertEquals(200, r.statusCode)
                assertEquals("keep-alive", r.headers["connection"]?.lowercase())
                // Wait for server idle timeout -> EOF
                assertEquals(-1, inp.read(), "Idle keep-alive socket must be closed by server after idleTimeoutMs")
            }
            assertEquals(0, warnCount.get(), "Clean idle timeout must not log warnings")
        } finally {
            shortIdleServer.stop()
        }

        // 2. server.stop() immediately closes long-idle Keep-Alive sockets without waiting 60s
        val longIdleServer = HotReloadServer(
            port = 0,
            handler = fakeHandler,
            idleTimeoutMs = 60_000,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = { _, _ -> },
        )
        longIdleServer.start()
        val closedLatch = CountDownLatch(1)
        Socket("127.0.0.1", longIdleServer.boundPort).use { socket ->
            socket.soTimeout = 3_000
            val out = BufferedOutputStream(socket.getOutputStream())
            val inp = BufferedInputStream(socket.getInputStream())
            writeAscii(out, "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            assertEquals(200, readFramedHttpResponse(inp).statusCode)

            val reader = Thread {
                val b = runCatching { inp.read() }.getOrDefault(-1)
                if (b == -1) closedLatch.countDown()
            }.apply { isDaemon = true; start() }

            longIdleServer.stop()
            assertTrue(
                closedLatch.await(1, TimeUnit.SECONDS),
                "server.stop() must close parked Keep-Alive client sockets immediately",
            )
            reader.join(500)
        }
    }

    private data class FramedHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun writeAscii(out: BufferedOutputStream, text: String) {
        out.write(text.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun sendFramedDeploy(
        out: BufferedOutputStream,
        port: Int,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        gzip: Boolean,
        connectionHeader: String,
    ) {
        val manifestBytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8)
        val len = manifestBytes.size
        val lenBytes = byteArrayOf(
            ((len ushr 24) and 0xFF).toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        )
        val wireBody = if (gzip) {
            val baos = ByteArrayOutputStream()
            object : GZIPOutputStream(baos) {
                init {
                    def.setLevel(Deflater.BEST_SPEED)
                }
            }.use { gz ->
                gz.write(lenBytes)
                gz.write(manifestBytes)
                gz.write(dexBytes)
            }
            baos.toByteArray()
        } else {
            ByteArrayOutputStream(4 + manifestBytes.size + dexBytes.size).apply {
                write(lenBytes)
                write(manifestBytes)
                write(dexBytes)
            }.toByteArray()
        }
        val header = buildString {
            append("POST /flash/deploy HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Content-Type: application/octet-stream\r\n")
            if (gzip) append("Content-Encoding: gzip\r\n")
            append("Content-Length: ${wireBody.size}\r\n")
            append("Connection: $connectionHeader\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(wireBody)
        out.flush()
    }

    private fun readFramedHttpResponse(input: BufferedInputStream): FramedHttpResponse {
        val statusLine = readCrlfLine(input) ?: throw IllegalStateException("Unexpected EOF reading HTTP status line")
        val statusCode = statusLine.split(' ')[1].toInt()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readCrlfLine(input) ?: throw IllegalStateException("Unexpected EOF reading HTTP headers")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toInt()
            ?: throw IllegalStateException("Missing Content-Length header in response: $headers")
        val bodyBytes = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(bodyBytes, read, contentLength - read)
            if (n < 0) throw IllegalStateException("Truncated response body: expected $contentLength, got $read")
            read += n
        }
        return FramedHttpResponse(
            statusCode = statusCode,
            headers = headers,
            body = String(bodyBytes, StandardCharsets.UTF_8),
        )
    }

    private fun readCrlfLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var any = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (any) baos.toString("US-ASCII") else null
            any = true
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
        }
    }
}
