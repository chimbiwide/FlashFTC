package com.flashftc.runtime

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.OpModeInfo
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

class RuntimeOptimizationsTest {

    @Test
    fun `manifest and deploy result new fields round-trip and stay backward-compatible`() {
        val manifest = FlashManifest(
            generationId = "gen-fast-1",
            sha256 = "abcdef0123456789",
            dexSizeBytes = 344_000L,
            classCount = 154,
            buildTimestampMs = 1_765_000_000_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.PoseStorage"),
            opModeClasses = listOf(
                "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed",
                "org.firstinspires.ftc.teamcode.auto.QualAutoRed",
            ),
            registrarClasses = listOf("org.firstinspires.ftc.teamcode.CustomRegistrar"),
            beforeReloadClasses = listOf("org.firstinspires.ftc.teamcode.LifecycleHooks"),
            afterReloadClasses = listOf("org.firstinspires.ftc.teamcode.LifecycleHooks"),
            hardwareClasses = listOf("org.firstinspires.ftc.teamcode.CustomSensor"),
            preIndexed = true,
        )
        assertEquals(manifest, FlashManifest.fromJson(manifest.toJson()))

        // Backward compatibility: legacy manifest JSON without pre-indexed fields
        val legacyManifestJson = """{"protocolVersion":1,"generationId":"legacy-1","sha256":"1234","dexSizeBytes":100,"classCount":5,"buildTimestampMs":1,"hotReloadPackages":["org.firstinspires.ftc.teamcode"]}"""
        val parsedLegacy = FlashManifest.fromJson(legacyManifestJson)
        assertFalse(parsedLegacy.preIndexed)
        assertTrue(parsedLegacy.opModeClasses.isEmpty())
        assertTrue(parsedLegacy.registrarClasses.isEmpty())
        assertTrue(parsedLegacy.beforeReloadClasses.isEmpty())
        assertTrue(parsedLegacy.afterReloadClasses.isEmpty())
        assertTrue(parsedLegacy.hardwareClasses.isEmpty())

        val result = DeployResult(
            status = DeployStatus.APPLIED,
            message = "Applied fast",
            generationId = "gen-fast-1",
            sha256 = "abcdef0123456789",
            reloadTimeMs = 34L,
            opModes = listOf(OpModeInfo("Qual Tele", "BioBuzz", "TELEOP", "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed")),
            activeOpMode = "\$Stop\$Robot\$",
            dexWriteMs = 3L,
            classLoaderMs = 11L,
            scanMs = 14L,
            swapMs = 2L,
            notifyMs = 4L,
        )
        assertEquals(result, DeployResult.fromJson(result.toJson()))

        // Backward compatibility: legacy DeployResult JSON without breakdown fields
        val legacyResultJson = """{"status":"APPLIED","message":"ok","reloadTimeMs":50,"opModes":[]}"""
        val parsedLegacyResult = DeployResult.fromJson(legacyResultJson)
        assertEquals(50L, parsedLegacyResult.reloadTimeMs)
        assertEquals(0L, parsedLegacyResult.dexWriteMs)
        assertEquals(0L, parsedLegacyResult.classLoaderMs)
        assertEquals(0L, parsedLegacyResult.scanMs)
        assertEquals(0L, parsedLegacyResult.swapMs)
        assertEquals(0L, parsedLegacyResult.notifyMs)
    }

    @Test
    fun `fallback scanner filter skips synthetics and anonymous classes while preserving static inners`() {
        // Must skip
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.TeleOp\$\$ExternalSyntheticLambda0"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.TeleOp\$\$Lambda\$1"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.MyIface\$-CC"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.Shooter\$Companion"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.State\$WhenMappings"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.Iface\$DefaultImpls"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.Util\$sort\$\$inlined\$sortedBy\$1"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.QualTeleRed\$1"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.QualTeleRed\$run\$2"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.QualTeleRed\$sam\$Runnable\$0"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.R"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.R\$raw"))
        assertTrue(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.BuildConfig"))

        // Must preserve
        assertFalse(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.teleOp.QualTeleRed"))
        assertFalse(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.MyHooks"))
        assertFalse(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.Container\$InnerTeleOp"))
        assertFalse(ClassScanner.shouldSkipInFallbackScan("org.firstinspires.ftc.teamcode.Container\$InnerHooks"))
    }

    @Test
    fun `pre-indexed candidate collection deduplicates overlapping categories in deterministic order`() {
        val manifest = FlashManifest(
            generationId = "gen-1",
            sha256 = "abc",
            dexSizeBytes = 10,
            classCount = 154,
            buildTimestampMs = 1L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            opModeClasses = listOf("pkg.OpA", "pkg.OpB", "pkg.OpA"),
            registrarClasses = listOf("pkg.RegA"),
            beforeReloadClasses = listOf("pkg.OpA", "pkg.HookA"),
            afterReloadClasses = listOf("pkg.HookA", "pkg.HookB"),
            hardwareClasses = listOf("pkg.HwA"),
            preIndexed = true,
        )

        val candidates = ClassScanner.collectPreIndexedCandidates(manifest)
        assertEquals(
            listOf("pkg.OpA", "pkg.OpB", "pkg.RegA", "pkg.HookA", "pkg.HookB", "pkg.HwA"),
            candidates,
        )
    }

    @Test
    fun `delegation policy still protects FTC SDK even with overly broad hotReloadPackages`() {
        val policy = ClassDelegationPolicy(
            hotReloadPackages = listOf("org.firstinspires.ftc"),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.PinnedState"),
        )
        assertTrue(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.QualTeleRed"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.robotcore.internal.opmode.RegisteredOpModes"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.ftccommon.external.OnCreate"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.PinnedState"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.PinnedState\$Companion"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.R\$id"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.BuildConfig"))
    }

    @Test
    fun `ChildFirstFilterClassLoader intercepts only child-defined hot-reloadable classes`() {
        val filter = ChildFirstFilterClassLoader(
            parent = javaClass.classLoader!!,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.PinnedState"),
            childDefinedClasses = setOf(
                "org.firstinspires.ftc.teamcode.HotOpMode",
                "org.firstinspires.ftc.teamcode.PinnedState",
            ),
        )

        // Defined in DEX + hot-reloadable -> intercepted so InMemoryDexClassLoader loads from RAM
        assertTrue(filter.shouldInterceptForChild("org.firstinspires.ftc.teamcode.HotOpMode"))
        assertThrows(ClassNotFoundException::class.java) {
            filter.loadClass("org.firstinspires.ftc.teamcode.HotOpMode")
        }

        // Pinned even if present in set -> NOT intercepted, delegates to parent
        assertFalse(filter.shouldInterceptForChild("org.firstinspires.ftc.teamcode.PinnedState"))

        // Excluded TeamCode class not in DEX -> NOT intercepted, delegates to parent
        assertFalse(filter.shouldInterceptForChild("org.firstinspires.ftc.teamcode.ExcludedBaseClass"))

        // JDK class -> delegates cleanly to parent
        assertFalse(filter.shouldInterceptForChild("java.lang.String"))
        assertEquals(String::class.java, filter.loadClass("java.lang.String"))
    }

    @Test
    fun `DexPayloadLoader sanitizeGenerationId cleans unsafe path characters`() {
        assertEquals("gen_1_2.3-ok", DexPayloadLoader.sanitizeGenerationId("gen/1:2.3-ok"))
        assertTrue(DexPayloadLoader.sanitizeGenerationId("   ").startsWith("gen_"))
    }

    @Test
    fun `HotReloadServer handles raw and gzip deploys over loopback TCP with exact bytes and timing fields`() {
        var lastManifest: FlashManifest? = null
        var lastDex: ByteArray? = null
        var lastForceStop = false
        var lastForceReload = false

        val fakeHandler = object : HotReloadRequestHandler {
            override fun getStatus(): RuntimeStatus = RuntimeStatus(hotLoaded = false)

            override fun handleIncomingDeploy(
                manifest: FlashManifest,
                dexBytes: ByteArray,
                forceStop: Boolean,
                forceReload: Boolean,
            ): DeployResult {
                lastManifest = manifest
                lastDex = dexBytes
                lastForceStop = forceStop
                lastForceReload = forceReload
                return DeployResult(
                    status = DeployStatus.APPLIED,
                    message = "ok",
                    generationId = manifest.generationId,
                    sha256 = FlashConstants.sha256Hex(dexBytes),
                    reloadTimeMs = 28L,
                    dexWriteMs = 2L,
                    classLoaderMs = 11L,
                    scanMs = 10L,
                    swapMs = 2L,
                    notifyMs = 3L,
                )
            }

            override fun clearHotLoad(): DeployResult = DeployResult(DeployStatus.CLEARED, "cleared")
            override fun inspectRegisteredOpModeJson(opModeName: String?): String = """{"found":false}"""
        }

        val server = HotReloadServer(
            port = 0,
            handler = fakeHandler,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = { _, _ -> },
        )
        server.start()
        try {
            val port = server.boundPort
            assertTrue(port > 0)

            // Realistic ~350 KB compressible payload
            val dexPayload = ByteArray(350_000) { i -> ((i * 31 + (i / 257)) and 0xFF).toByte() }
            val sha = FlashConstants.sha256Hex(dexPayload)
            val manifest = FlashManifest(
                generationId = "gen-tcp-1",
                sha256 = sha,
                dexSizeBytes = dexPayload.size.toLong(),
                classCount = 154,
                buildTimestampMs = 1_765_000_000_000L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                opModeClasses = listOf("org.firstinspires.ftc.teamcode.TeleOpA"),
                preIndexed = true,
            )

            // 1. Raw uncompressed deploy (zero-copy stream path)
            val rawResp = sendDeploy(
                port = port,
                path = "/flash/deploy?forceStop=true&force=true",
                manifestBytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8),
                dexBytes = dexPayload,
                gzip = false,
            )
            assertEquals(200, rawResp.first)
            val rawResult = DeployResult.fromJson(rawResp.second)
            assertEquals(DeployStatus.APPLIED, rawResult.status)
            assertEquals(sha, rawResult.sha256)
            assertEquals(2L, rawResult.dexWriteMs)
            assertEquals(11L, rawResult.classLoaderMs)
            assertEquals(10L, rawResult.scanMs)
            assertEquals(2L, rawResult.swapMs)
            assertEquals(3L, rawResult.notifyMs)
            assertEquals(manifest, lastManifest)
            assertArrayEquals(dexPayload, lastDex)
            assertTrue(lastForceStop)
            assertTrue(lastForceReload)

            // 2. Gzip-compressed deploy with exact manifest.dexSizeBytes (fast zero-copy gunzip path)
            lastManifest = null
            lastDex = null
            val gzipResp = sendDeploy(
                port = port,
                path = "/flash/deploy",
                manifestBytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8),
                dexBytes = dexPayload,
                gzip = true,
            )
            assertEquals(200, gzipResp.first)
            val gzipResult = DeployResult.fromJson(gzipResp.second)
            assertEquals(DeployStatus.APPLIED, gzipResult.status)
            assertEquals(sha, gzipResult.sha256)
            assertEquals(manifest, lastManifest)
            assertArrayEquals(dexPayload, lastDex)
            assertFalse(lastForceStop)
            assertFalse(lastForceReload)

            // 3. Gzip-compressed deploy with dexSizeBytes = 0 (dynamic buffer fallback path)
            lastDex = null
            val unknownSizeManifest = manifest.copy(generationId = "gen-tcp-2", dexSizeBytes = 0L)
            val gzipUnknownResp = sendDeploy(
                port = port,
                path = "/flash/deploy",
                manifestBytes = unknownSizeManifest.toJson().toByteArray(StandardCharsets.UTF_8),
                dexBytes = dexPayload,
                gzip = true,
            )
            assertEquals(200, gzipUnknownResp.first)
            assertArrayEquals(dexPayload, lastDex)

            // 4. Unsupported Content-Encoding returns clean error JSON and keeps server alive
            val badEncResp = sendRawHttp(
                port = port,
                request = "POST /flash/deploy HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Encoding: br\r\nContent-Length: 4\r\nConnection: close\r\n\r\n1234",
            )
            assertEquals(500, badEncResp.first)
            val badEncResult = DeployResult.fromJson(badEncResp.second)
            assertEquals(DeployStatus.ERROR, badEncResult.status)
            assertTrue(badEncResult.message.contains("Unsupported Content-Encoding"))

            // 5. Corrupt gzip stream returns clean error JSON without breaking the socket or server
            val badGzipResp = sendRawHttp(
                port = port,
                request = "POST /flash/deploy HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Encoding: gzip\r\nContent-Length: 10\r\nConnection: close\r\n\r\nnot-a-gzip",
            )
            assertEquals(500, badGzipResp.first)
            assertEquals(DeployStatus.ERROR, DeployResult.fromJson(badGzipResp.second).status)

            // 6. Server remains healthy after error responses
            val pingResp = sendRawHttp(
                port = port,
                request = "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n",
            )
            assertEquals(200, pingResp.first)
            assertTrue(pingResp.second.contains("\"ok\":true"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `PersistenceStore atomic overwrite replaces existing bundle cleanly without leaving tmp files`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val identity = BaseApkIdentity("fp-1", 1000L, "/data/app/base.apk")
        val store = PersistenceStore(storageRoot, stagedDir, identityProvider = { identity })

        val dex1 = "dex-v1".toByteArray()
        val dex2 = "dex-v2-updated".toByteArray()
        val m1 = FlashManifest(
            generationId = "gen-1",
            sha256 = FlashConstants.sha256Hex(dex1),
            dexSizeBytes = dex1.size.toLong(),
            classCount = 1,
            buildTimestampMs = 1L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            preIndexed = true,
            opModeClasses = listOf("org.firstinspires.ftc.teamcode.Op1"),
        )
        val m2 = m1.copy(
            generationId = "gen-2",
            sha256 = FlashConstants.sha256Hex(dex2),
            dexSizeBytes = dex2.size.toLong(),
            opModeClasses = listOf("org.firstinspires.ftc.teamcode.Op1", "org.firstinspires.ftc.teamcode.Op2"),
        )

        store.save(m1, dex1)
        store.save(m2, dex2)

        val restored = store.loadIfValid()
        assertNotNull(restored)
        assertEquals(m2, restored!!.manifest)
        assertArrayEquals(dex2, restored.dexBytes)

        val activeFiles = File(storageRoot, "active").listFiles()?.map { it.name }.orEmpty()
        assertFalse(activeFiles.any { it.endsWith(".tmp") })
    }

    @Test
    fun `ActiveContextTracker ignores stale redirected Activity onDestroy while shutting down latest owner`() {
        val tracker = ActiveContextTracker()
        val activityA = Any()
        val activityB = Any()
        val appContext = Any()

        // Scenario 1: PermissionValidatorWrapper redirect (@B created before @A destroyed)
        tracker.onCreate(activityA)
        tracker.onCreate(activityB)
        tracker.onCreateEventLoop(appContext) // Must NOT clobber active owner @B

        assertFalse(tracker.shouldShutdownOnDestroy(activityA), "Stale @A destroy must be ignored")
        assertFalse(tracker.shouldShutdownOnDestroy(appContext), "App context destroy must not match @B")
        assertTrue(tracker.shouldShutdownOnDestroy(activityB), "Latest owner @B destroy must shut down")
        assertFalse(tracker.shouldShutdownOnDestroy(activityB), "Second destroy for @B must be a no-op")

        // Scenario 2: @A destroyed before @B created (same-process restart)
        tracker.onCreate(activityA)
        assertTrue(tracker.shouldShutdownOnDestroy(activityA))
        tracker.onCreate(activityB)
        assertTrue(tracker.shouldShutdownOnDestroy(activityB))

        // Scenario 3: onCreateEventLoop called when no Activity onCreate ran
        tracker.onCreateEventLoop(appContext)
        assertTrue(tracker.shouldShutdownOnDestroy(appContext))
    }

    @Test
    fun `HotReloadServer cleanly restarts on the same port after stop`() {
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

        val errors = mutableListOf<String>()
        // Bind an ephemeral port directly (no probe.close() TOCTOU race), then restart on that exact port
        val server1 = HotReloadServer(
            port = 0,
            handler = fakeHandler,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = { msg, err -> errors.add("$msg: ${err?.message}") },
        )
        var server2: HotReloadServer? = null
        try {
            server1.start()
            val fixedPort = server1.boundPort
            assertTrue(fixedPort > 0, "Expected bound ephemeral port, errors=$errors")
            val ping1 = sendRawHttp(fixedPort, "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            assertEquals(200, ping1.first)

            server1.stop()

            server2 = HotReloadServer(
                port = fixedPort,
                handler = fakeHandler,
                logInfo = {},
                logWarn = { _, _ -> },
                logError = { msg, err -> errors.add("$msg: ${err?.message}") },
            )
            server2.start()
            assertTrue(errors.isEmpty(), "Restart on port $fixedPort failed: $errors")
            val ping2 = sendRawHttp(fixedPort, "GET /flash/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            assertEquals(200, ping2.first)
        } finally {
            server1.stop()
            server2?.stop()
        }
    }

    private fun sendDeploy(
        port: Int,
        path: String,
        manifestBytes: ByteArray,
        dexBytes: ByteArray,
        gzip: Boolean,
    ): Pair<Int, String> {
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

        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = BufferedOutputStream(socket.getOutputStream())
            val header = buildString {
                append("POST $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Content-Type: application/octet-stream\r\n")
                if (gzip) append("Content-Encoding: gzip\r\n")
                append("Content-Length: ${wireBody.size}\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(wireBody)
            out.flush()
            return readHttpResponse(BufferedInputStream(socket.getInputStream()))
        }
    }

    private fun sendRawHttp(port: Int, request: String): Pair<Int, String> {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = BufferedOutputStream(socket.getOutputStream())
            out.write(request.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            return readHttpResponse(BufferedInputStream(socket.getInputStream()))
        }
    }

    private fun readHttpResponse(input: BufferedInputStream): Pair<Int, String> {
        val raw = input.readBytes().toString(StandardCharsets.UTF_8)
        val split = raw.indexOf("\r\n\r\n")
        val head = if (split >= 0) raw.substring(0, split) else raw
        val body = if (split >= 0) raw.substring(split + 4) else ""
        val statusCode = head.lineSequence().first().split(' ')[1].toInt()
        return statusCode to body
    }
}
