package com.flashftc.gradle

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.AdbProtocol
import com.flashftc.adb.ConnectionManager
import com.flashftc.adb.FlashTransportClient
import com.flashftc.adb.TransportType
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.DexClassNameReader
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.OpModeInfo
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLClassLoader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class DeltaDexAndSpecTest {
    @BeforeEach
    fun resetCaches() {
        DexCompiler.clearMemoryCachesForTesting()
    }

    @AfterEach
    fun tearDownWarmPool() {
        FlashTransportClient.closeAllWarmSessions()
    }

    @Test
    fun `compileWithOptionalDelta skips merge for 1 changed class, merges 2 changed classes, handles undeployed edits and deletes, and materializes full on demand`(@TempDir tmp: File) {
        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val cacheDir = File(tmp, "dex-cache")
        val workDir = File(tmp, "work")

        val fA = emitClass(classesDir, "org/firstinspires/ftc/teamcode/Alpha", intConst = 1)
        val fB = emitClass(classesDir, "org/firstinspires/ftc/teamcode/Beta", intConst = 2)
        val fC = emitClass(classesDir, "org/firstinspires/ftc/teamcode/Gamma", intConst = 3)
        val fD = emitClass(classesDir, "org/firstinspires/ftc/teamcode/Delta", intConst = 4)
        val backend = FakeDeltaBackend()

        fun scan(files: List<File>) = ClassfileAnnotationScanner.scanAndFilter(
            files, listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
        ).includedClasses

        // 1. Cold full build (no delta base)
        val s1 = scan(listOf(fA, fB, fC, fD))
        val r1 = DexCompiler.compileWithOptionalDelta(
            classes = s1, minApi = 24, androidJar = null, classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
            deltaBaseSnapshots = null, lazyFullMerge = true, backendOverride = backend,
        )
        assertNotNull(r1.fullDexBytes)
        assertNull(r1.deltaOutput)
        assertEquals(1, backend.mergeCalls)
        val baseSnap1 = s1.associate { it.binaryName to it.contentSha256 }

        // 2. Edit 1 class (Beta) with lazyFullMerge=true -> 0 merge calls!
        emitClass(classesDir, "org/firstinspires/ftc/teamcode/Beta", intConst = 22)
        val s2 = scan(listOf(fA, fB, fC, fD))
        val r2 = DexCompiler.compileWithOptionalDelta(
            classes = s2, minApi = 24, androidJar = null, classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
            deltaBaseSnapshots = baseSnap1, lazyFullMerge = true, backendOverride = backend,
        )
        assertNull(r2.fullDexBytes, "Full merge should be deferred when lazyFullMerge=true and delta emitted")
        assertNotNull(r2.deltaOutput)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.Beta"), r2.deltaOutput!!.changedClassNames)
        assertEquals(1, r2.stats.compiledClasses)
        assertEquals(1, backend.mergeCalls, "1-class delta must perform ZERO merge calls!")

        // 3. Edit ANOTHER class (Gamma) BEFORE deploying Beta -> deltaBaseSnapshots is STILL baseSnap1!
        //    Only Gamma is compiled by D8 (Beta already in dex-cache), and delta merges BOTH Beta & Gamma!
        emitClass(classesDir, "org/firstinspires/ftc/teamcode/Gamma", intConst = 33)
        val s3 = scan(listOf(fA, fB, fC, fD))
        val r3 = DexCompiler.compileWithOptionalDelta(
            classes = s3, minApi = 24, androidJar = null, classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
            deltaBaseSnapshots = baseSnap1, lazyFullMerge = true, backendOverride = backend,
        )
        assertNull(r3.fullDexBytes)
        assertNotNull(r3.deltaOutput)
        assertEquals(1, r3.stats.compiledClasses, "Only Gamma should be compiled; Beta was already cached")
        assertEquals(
            listOf("org.firstinspires.ftc.teamcode.Beta", "org.firstinspires.ftc.teamcode.Gamma"),
            r3.deltaOutput!!.changedClassNames,
        )
        assertEquals(2, backend.mergeCalls)
        assertEquals(2, backend.lastMergeInputCount, "2-class delta must merge only the 2 changed classes, not all 4")

        // 4. Materialize full DEX from dex-cache on demand (e.g. on DELTA_BASE_MISMATCH)
        val snap3 = s3.associate { it.binaryName to it.contentSha256 }
        val materialized = DexCompiler.materializeFullDexFromCache(
            expectedClassSha256s = snap3, minApi = 24, cacheDir = cacheDir,
            workDir = workDir, androidSdkDir = null, backendOverride = backend,
        )
        assertEquals(3, backend.mergeCalls)
        assertEquals(4, backend.lastMergeInputCount)
        val text = String(materialized, Charsets.UTF_8)
        assertTrue(text.contains("org.firstinspires.ftc.teamcode.Alpha"))
        assertTrue(text.contains("org.firstinspires.ftc.teamcode.Beta"))
        assertTrue(text.contains("org.firstinspires.ftc.teamcode.Gamma"))
        assertTrue(text.contains("org.firstinspires.ftc.teamcode.Delta"))

        // 5. Delete Delta -> deltaOutput MUST be null and full merged DEX produced!
        fD.delete()
        val s4 = scan(listOf(fA, fB, fC))
        val r4 = DexCompiler.compileWithOptionalDelta(
            classes = s4, minApi = 24, androidJar = null, classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
            deltaBaseSnapshots = snap3, lazyFullMerge = true, backendOverride = backend,
        )
        assertNull(r4.deltaOutput, "Deleting a class must disable delta and force full DEX")
        assertNotNull(r4.fullDexBytes)
        assertEquals(1, r4.stats.removedClasses)
    }

    @Test
    fun `real in-process R8 emits valid standalone 1-class and 2-class delta DEXes parseable by DexClassNameReader`(@TempDir tmp: File) {
        val r8Jar = findCachedR8Jar()
        assumeTrue(r8Jar != null, "No cached com.android.tools:r8 jar found")

        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val cacheDir = File(tmp, "dex-cache")
        val workDir = File(tmp, "work")

        val f1 = emitClass(classesDir, "org/firstinspires/ftc/teamcode/OpOne", intConst = 1)
        val f2 = emitClass(classesDir, "org/firstinspires/ftc/teamcode/OpTwo", intConst = 2)
        val f3 = emitClass(classesDir, "org/firstinspires/ftc/teamcode/OpThree", intConst = 3)

        URLClassLoader(arrayOf(r8Jar!!.toURI().toURL()), this::class.java.classLoader).use { loader ->
            val backend = InProcessR8DexBackend.createIfAvailable(loader)!!
            fun scan() = ClassfileAnnotationScanner.scanAndFilter(
                listOf(f1, f2, f3), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
            ).includedClasses

            val base = scan()
            DexCompiler.compileWithOptionalDelta(
                classes = base, minApi = 24, androidJar = findAndroidJar(),
                classDirectories = listOf(classesDir), classpathFiles = emptyList(),
                cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
                deltaBaseSnapshots = null, lazyFullMerge = false, backendOverride = backend,
            )
            val baseSnap = base.associate { it.binaryName to it.contentSha256 }

            // 1-class edit -> single intermediate DEX directly (0 merge!)
            emitClass(classesDir, "org/firstinspires/ftc/teamcode/OpTwo", intConst = 200)
            val d1 = DexCompiler.compileWithOptionalDelta(
                classes = scan(), minApi = 24, androidJar = findAndroidJar(),
                classDirectories = listOf(classesDir), classpathFiles = emptyList(),
                cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
                deltaBaseSnapshots = baseSnap, lazyFullMerge = true, backendOverride = backend,
            )
            assertNotNull(d1.deltaOutput)
            assertNull(d1.fullDexBytes)
            assertEquals(
                listOf("org.firstinspires.ftc.teamcode.OpTwo"),
                DexClassNameReader.readClassNames(d1.deltaOutput!!.dexBytes),
            )

            // 2-class edit relative to baseSnap -> 2-class merged delta DEX
            emitClass(classesDir, "org/firstinspires/ftc/teamcode/OpThree", intConst = 300)
            val s2 = scan()
            val d2 = DexCompiler.compileWithOptionalDelta(
                classes = s2, minApi = 24, androidJar = findAndroidJar(),
                classDirectories = listOf(classesDir), classpathFiles = emptyList(),
                cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
                deltaBaseSnapshots = baseSnap, lazyFullMerge = true, backendOverride = backend,
            )
            assertNotNull(d2.deltaOutput)
            assertEquals(
                setOf("org.firstinspires.ftc.teamcode.OpTwo", "org.firstinspires.ftc.teamcode.OpThree"),
                DexClassNameReader.readClassNames(d2.deltaOutput!!.dexBytes).toSet(),
            )

            // Materialize full DEX from cache -> valid DEX containing all 3 classes
            val fullBytes = DexCompiler.materializeFullDexFromCache(
                expectedClassSha256s = s2.associate { it.binaryName to it.contentSha256 },
                minApi = 24, cacheDir = cacheDir, workDir = workDir,
                androidSdkDir = null, backendOverride = backend,
            )
            assertEquals(
                setOf(
                    "org.firstinspires.ftc.teamcode.OpOne",
                    "org.firstinspires.ftc.teamcode.OpTwo",
                    "org.firstinspires.ftc.teamcode.OpThree",
                ),
                DexClassNameReader.readClassNames(fullBytes).toSet(),
            )
        }
    }

    @Test
    fun `FlashDeployExecutor runs full then delta then unchanged then DELTA_BASE_MISMATCH lazy full fallback over one Keep-Alive tunnel`(@TempDir tmp: File) {
        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val payloadDir = File(tmp, "payload").apply { mkdirs() }
        val cacheDir = File(payloadDir, "dex-cache")
        val workDir = File(payloadDir, "work")

        val fA = emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/AlphaOp",
            intConst = 1,
            classAnnotations = listOf("Lcom/acmerobotics/dashboard/config/Config;"),
        )
        val fB = emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/Helper",
            intConst = 2,
            classAnnotations = listOf("Lcom/bylazar/configurables/annotations/Configurable;"),
        )
        val backend = FakeDeltaBackend()

        val acceptedTunnels = AtomicInteger(0)
        val hubGen = AtomicReference<String?>(null)
        val hubSha = AtomicReference<String?>(null)
        val hubDepth = AtomicInteger(0)
        val receivedManifests = CopyOnWriteArrayList<FlashManifest>()

        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val adbPort = server.localPort
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { client ->
                        val input = BufferedInputStream(client.getInputStream())
                        val output = BufferedOutputStream(client.getOutputStream())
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
                                cmd == "tcp:18345" -> {
                                    output.write("OKAY".toByteArray(StandardCharsets.US_ASCII))
                                    output.flush()
                                    acceptedTunnels.incrementAndGet()

                                    while (true) {
                                        val reqLine = readLine(input) ?: break
                                        val parts = reqLine.split(' ')
                                        val method = parts[0]
                                        val path = parts[1]
                                        var cl = 0
                                        while (true) {
                                            val h = readLine(input) ?: break
                                            if (h.isEmpty()) break
                                            if (h.lowercase().startsWith("content-length:")) {
                                                cl = h.substringAfter(':').trim().toInt()
                                            }
                                        }
                                        val body = ByteArray(cl)
                                        if (cl > 0 && readFull(input, body) < cl) break

                                        val replyJson = when {
                                            method == "GET" && path == "/flash/status" -> RuntimeStatus(
                                                hotLoaded = hubGen.get() != null,
                                                generationId = hubGen.get(),
                                                sha256 = hubSha.get(),
                                                deltaDepth = hubDepth.get(),
                                                loadedOpModes = listOf(
                                                    OpModeInfo("Alpha", "Test", "TELEOP", "org.firstinspires.ftc.teamcode.AlphaOp")
                                                ),
                                            ).toJson()
                                            method == "POST" && path.startsWith("/flash/deploy") -> {
                                                val mLen = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
                                                val manifest = FlashManifest.fromJson(
                                                    String(body, 4, mLen, StandardCharsets.UTF_8)
                                                )
                                                receivedManifests.add(manifest)
                                                if (manifest.isDelta) {
                                                    if (manifest.deltaBaseGenerationId == hubGen.get() &&
                                                        manifest.deltaBaseSha256 == hubSha.get()
                                                    ) {
                                                        hubGen.set(manifest.generationId)
                                                        hubSha.set(manifest.sha256)
                                                        hubDepth.set(manifest.deltaDepth)
                                                        DeployResult(
                                                            status = DeployStatus.APPLIED,
                                                            message = "Delta applied",
                                                            generationId = manifest.generationId,
                                                            sha256 = manifest.sha256,
                                                            deltaDepth = manifest.deltaDepth,
                                                        ).toJson()
                                                    } else {
                                                        DeployResult(
                                                            status = DeployStatus.DELTA_BASE_MISMATCH,
                                                            message = "Base mismatch",
                                                            generationId = hubGen.get(),
                                                            sha256 = hubSha.get(),
                                                            deltaDepth = hubDepth.get(),
                                                        ).toJson()
                                                    }
                                                } else {
                                                    hubGen.set(manifest.generationId)
                                                    hubSha.set(manifest.sha256)
                                                    hubDepth.set(0)
                                                    DeployResult(
                                                        status = DeployStatus.APPLIED,
                                                        message = "Full applied",
                                                        generationId = manifest.generationId,
                                                        sha256 = manifest.sha256,
                                                        deltaDepth = 0,
                                                    ).toJson()
                                                }
                                            }
                                            else -> """{"status":"ERROR","message":"unknown"}"""
                                        }

                                        val respBytes = replyJson.toByteArray(StandardCharsets.UTF_8)
                                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                            "Content-Length: ${respBytes.size}\r\nConnection: keep-alive\r\n\r\n"
                                        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                        output.write(respBytes)
                                        output.flush()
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

        val configHash = DeltaStateStore.computeConfigHash(
            24, ":TeamCode", listOf("org.firstinspires.ftc.teamcode"), emptyList(), emptyList()
        )

        fun runBuild(lazyFullMerge: Boolean) {
            val outcome = ClassfileAnnotationScanner.scanAndFilter(
                listOf(fA, fB), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
            )
            val deltaState = DeltaStateStore.loadDeltaState(payloadDir)
            val res = DexCompiler.compileWithOptionalDelta(
                classes = outcome.includedClasses,
                minApi = 24,
                androidJar = null,
                classpathFiles = emptyList(),
                cacheDir = cacheDir,
                workDir = workDir,
                androidSdkDir = null,
                deltaBaseSnapshots = deltaState?.baseClassSnapshots,
                lazyFullMerge = lazyFullMerge && File(payloadDir, "payload.dex").isFile,
                backendOverride = backend,
            )
            val now = System.currentTimeMillis()
            if (res.deltaOutput != null && deltaState != null) {
                val dBytes = res.deltaOutput.dexBytes
                val dSha = FlashConstants.sha256Hex(dBytes)
                val dm = FlashManifest(
                    generationId = "delta-$now-${dSha.take(6)}",
                    sha256 = dSha,
                    dexSizeBytes = dBytes.size.toLong(),
                    classCount = outcome.includedClasses.size,
                    buildTimestampMs = now,
                    hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                    preIndexed = true,
                    deltaBaseGenerationId = deltaState.baseGenId,
                    deltaBaseSha256 = deltaState.baseSha256,
                    deltaDepth = deltaState.deltaDepth + 1,
                    deltaClassCount = res.deltaOutput.changedClassNames.size,
                    panelsConfigClasses = outcome.panelsConfigClasses,
                    pedroTunerClasses = outcome.pedroTunerClasses,
                    ftcDashboardConfigClasses = outcome.ftcDashboardConfigClasses,
                )
                DeltaStateStore.writeAtomically(File(payloadDir, DeltaStateStore.DELTA_DEX_FILE_NAME), dBytes)
                DeltaStateStore.writeAtomically(
                    File(payloadDir, DeltaStateStore.DELTA_MANIFEST_FILE_NAME),
                    dm.toJson().toByteArray(Charsets.UTF_8),
                )
            } else {
                DeltaStateStore.deleteDeltaPayload(payloadDir)
            }
            if (res.fullDexBytes != null) {
                val fSha = FlashConstants.sha256Hex(res.fullDexBytes)
                val fm = FlashManifest(
                    generationId = "gen-$now-${fSha.take(6)}",
                    sha256 = fSha,
                    dexSizeBytes = res.fullDexBytes.size.toLong(),
                    classCount = outcome.includedClasses.size,
                    buildTimestampMs = now,
                    hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                    preIndexed = true,
                    panelsConfigClasses = outcome.panelsConfigClasses,
                    pedroTunerClasses = outcome.pedroTunerClasses,
                    ftcDashboardConfigClasses = outcome.ftcDashboardConfigClasses,
                )
                DeltaStateStore.writeAtomically(File(payloadDir, "payload.dex"), res.fullDexBytes)
                DeltaStateStore.writeAtomically(
                    File(payloadDir, "manifest.json"),
                    fm.toJson().toByteArray(Charsets.UTF_8),
                )
            }
            DeltaStateStore.saveBuildSnapshots(
                payloadDir,
                BuildClassSnapshots(
                    minApi = 24,
                    configHash = configHash,
                    mergedKey = res.mergedKey,
                    fullPayloadFresh = res.fullDexBytes != null,
                    sourceModule = ":TeamCode",
                    hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                    pinnedClasses = emptyList(),
                    pinnedPackages = emptyList(),
                    opModeClasses = outcome.opModeClasses,
                    registrarClasses = outcome.registrarClasses,
                    beforeReloadClasses = outcome.beforeReloadClasses,
                    afterReloadClasses = outcome.afterReloadClasses,
                    hardwareClasses = outcome.hardwareClasses,
                    panelsConfigClasses = outcome.panelsConfigClasses,
                    pedroTunerClasses = outcome.pedroTunerClasses,
                    ftcDashboardConfigClasses = outcome.ftcDashboardConfigClasses,
                    classes = outcome.includedClasses.associate { it.binaryName to it.contentSha256 },
                ),
            )
        }

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = adbPort)
            val manager = ConnectionManager(proto)
            val transport = FlashTransportClient(proto, serverPort = 18345)
            val device = AdbDevice("de55d91bca8a7af5", "device", TransportType.USB, model = "Control_Hub_v1_0")

            // Step 1: Initial full deploy
            runBuild(lazyFullMerge = true)
            val out1 = FlashDeployExecutor.execute(
                payloadDir, cacheDir, 24, null, device, transport, manager, 18345,
                forceStop = false, forceReload = false, compressOpt = null,
                autoLaunchRobotController = false, backendOverride = backend,
            )
            assertEquals(DeployStatus.APPLIED, out1.result.status)
            assertFalse(out1.usedDelta)
            val state1 = DeltaStateStore.loadDeltaState(payloadDir)!!
            assertEquals(0, state1.deltaDepth)
            assertEquals(out1.sentManifest.generationId, state1.baseGenId)

            // Step 2: 1-class edit -> lazy delta build + fast delta deploy
            emitClass(
                classesDir,
                "org/firstinspires/ftc/teamcode/AlphaOp",
                intConst = 42,
                classAnnotations = listOf("Lcom/acmerobotics/dashboard/config/Config;"),
            )
            runBuild(lazyFullMerge = true)
            assertFalse(DeltaStateStore.loadBuildSnapshots(payloadDir)!!.fullPayloadFresh)

            val out2 = FlashDeployExecutor.execute(
                payloadDir, cacheDir, 24, null, device, transport, manager, 18345,
                forceStop = false, forceReload = false, compressOpt = null,
                autoLaunchRobotController = false, backendOverride = backend,
            )
            assertEquals(DeployStatus.APPLIED, out2.result.status)
            assertTrue(out2.usedDelta)
            assertFalse(out2.fellBackFromDelta)
            val state2 = DeltaStateStore.loadDeltaState(payloadDir)!!
            assertEquals(1, state2.deltaDepth)
            assertEquals(out2.sentManifest.generationId, state2.baseGenId)

            // Step 3: 0-change redeploy -> instant UNCHANGED via Keep-Alive status (0 payload bytes sent!)
            val out3 = FlashDeployExecutor.execute(
                payloadDir, cacheDir, 24, null, device, transport, manager, 18345,
                forceStop = false, forceReload = false, compressOpt = null,
                autoLaunchRobotController = false, backendOverride = backend,
            )
            assertEquals(DeployStatus.UNCHANGED, out3.result.status)
            assertEquals(0, out3.sentBytesSize)
            assertEquals(2, receivedManifests.size, "0-change redeploy must not upload DEX bytes")

            // Step 4: Simulate hub cleared externally, edit 1 class -> delta hits DELTA_BASE_MISMATCH
            //         -> executor lazily materializes full DEX from dex-cache and deploys over SAME socket!
            hubGen.set(null)
            hubSha.set(null)
            hubDepth.set(0)
            emitClass(
                classesDir,
                "org/firstinspires/ftc/teamcode/AlphaOp",
                intConst = 99,
                classAnnotations = listOf("Lcom/acmerobotics/dashboard/config/Config;"),
            )
            runBuild(lazyFullMerge = true)
            assertFalse(DeltaStateStore.loadBuildSnapshots(payloadDir)!!.fullPayloadFresh)

            val out4 = FlashDeployExecutor.execute(
                payloadDir, cacheDir, 24, null, device, transport, manager, 18345,
                forceStop = false, forceReload = false, compressOpt = null,
                autoLaunchRobotController = false, backendOverride = backend,
            )
            assertEquals(DeployStatus.APPLIED, out4.result.status)
            assertFalse(out4.usedDelta)
            assertTrue(out4.fellBackFromDelta)
            assertTrue(DeltaStateStore.loadBuildSnapshots(payloadDir)!!.fullPayloadFresh)
            val state4 = DeltaStateStore.loadDeltaState(payloadDir)!!
            assertEquals(0, state4.deltaDepth)
            assertFalse(File(payloadDir, DeltaStateStore.DELTA_DEX_FILE_NAME).exists())

            // Received manifests: [full1, delta2, delta3(mismatch), full3(fallback)]
            assertEquals(4, receivedManifests.size)
            assertFalse(receivedManifests[0].isDelta)
            assertTrue(receivedManifests[1].isDelta)
            assertTrue(receivedManifests[2].isDelta)
            assertFalse(receivedManifests[3].isDelta)
            // Complete dashboard class lists preserved across full, delta, AND lazy-materialized full fallback!
            for (m in receivedManifests) {
                assertEquals(listOf("org.firstinspires.ftc.teamcode.Helper"), m.panelsConfigClasses)
                assertEquals(listOf("org.firstinspires.ftc.teamcode.AlphaOp"), m.ftcDashboardConfigClasses)
            }

            // ALL 5 round-trips (full1, delta2, status3, delta3-mismatch, full3) reused ONE tunnel!
            assertEquals(1, acceptedTunnels.get())
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    private class FakeDeltaBackend : DexBackend {
        override val name: String = "fake"
        override val supportsIncrementalPerClass: Boolean = true
        var mergeCalls = 0
        var lastMergeInputCount = 0

        override fun compilePerClass(
            classFiles: List<File>,
            minApi: Int,
            androidJar: File?,
            classpathFiles: List<File>,
            workDir: File,
        ): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            for (file in classFiles) {
                val info = ClassfileAnnotationScanner.scanAndFilter(
                    listOf(file), emptyList(), emptySet(), emptyList()
                ).includedClasses.single()
                out[DexCompiler.toDescriptor(info.binaryName)] =
                    "DEX:${info.binaryName}:${info.contentSha256}".toByteArray()
            }
            return out
        }

        override fun mergeDexes(dexInputs: List<CachedDexInput>, minApi: Int, workDir: File): ByteArray {
            mergeCalls++
            lastMergeInputCount = dexInputs.size
            return dexInputs.joinToString("\n") { String(it.bytesProvider(), Charsets.UTF_8) }.toByteArray()
        }

        override fun compileFull(
            classes: List<ScannedClassInfo>,
            minApi: Int,
            androidJar: File?,
            classpathFiles: List<File>,
            workDir: File,
        ): ByteArray = classes.joinToString("\n") { "FULL:${it.binaryName}:${it.contentSha256}" }.toByteArray()
    }

    private fun emitClass(
        root: File,
        internalName: String,
        intConst: Int,
        classAnnotations: List<String> = emptyList(),
    ): File {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        for (desc in classAnnotations) {
            cw.visitAnnotation(desc, true).visitEnd()
        }
        val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(1, 1)
        init.visitEnd()

        val m = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "id", "()I", null, null)
        m.visitCode()
        m.visitLdcInsn(intConst)
        m.visitInsn(Opcodes.IRETURN)
        m.visitMaxs(1, 0)
        m.visitEnd()
        cw.visitEnd()

        val outFile = File(root, "$internalName.class")
        outFile.parentFile.mkdirs()
        outFile.writeBytes(cw.toByteArray())
        return outFile
    }

    private fun findCachedR8Jar(): File? {
        val cacheRoot = File(System.getProperty("user.home", ""), ".gradle/caches/modules-2/files-2.1/com.android.tools/r8")
        if (!cacheRoot.isDirectory) return null
        return cacheRoot.walkTopDown()
            .filter { it.isFile && it.name.startsWith("r8-") && it.name.endsWith(".jar") }
            .sortedByDescending { it.name }
            .firstOrNull()
    }

    private fun findAndroidJar(): File? {
        val sdkDir = listOfNotNull(
            System.getenv("ANDROID_HOME")?.let(::File),
            System.getenv("ANDROID_SDK_ROOT")?.let(::File),
            File(System.getProperty("user.home", ""), "Android/Sdk"),
        ).firstOrNull { it.isDirectory } ?: return null
        val platforms = File(sdkDir, "platforms")
        if (!platforms.isDirectory) return null
        return platforms.listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
            ?.sortedByDescending { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
            ?.map { File(it, "android.jar") }
            ?.firstOrNull { it.isFile }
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
