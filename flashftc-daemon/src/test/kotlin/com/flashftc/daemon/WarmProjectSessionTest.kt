package com.flashftc.daemon

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.TransportType
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.DexClassNameReader
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.OpModeInfo
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

class WarmProjectSessionTest {
    private val kotlinCompiler = WarmKotlinCompiler()
    private val javaCompiler = WarmJavaCompiler()
    private val dexEngine = WarmDexEngine()

    private class FakeHubTransport(
        val device: AdbDevice = AdbDevice(
            serial = "hub-test-usb",
            state = "device",
            transport = TransportType.USB,
            model = "REV_Control_Hub",
        ),
    ) : DeployTransport {
        data class ReceivedDeploy(
            val manifest: FlashManifest,
            val dexBytes: ByteArray,
            val forceFull: Boolean,
        )

        val received = ArrayList<ReceivedDeploy>()
        var activeGenId: String? = null
        var activeSha256: String? = null
        var activeDeltaDepth: Int = 0
        var activeOpModes: List<OpModeInfo> = emptyList()
        var baseApkFingerprint: String? = null
        var activeWarning: String? = null
        var statusCallCount: Int = 0
        var lastToast: Boolean = true
        var failNextTransfer: Boolean = false
        var returnErrorNextDeploy: Boolean = false
        var simulateClearBeforeNext: Boolean = false
        var nextDashboardRefreshMs: Long = 0L
        var nextRefreshedDashboards: List<String> = emptyList()

        override fun resolveDevice(config: ConnectionConfig): AdbDevice = device

        override fun getStatus(device: AdbDevice, config: ConnectionConfig): RuntimeStatus {
            statusCallCount++
            return RuntimeStatus(
                hotLoaded = activeGenId != null,
                generationId = activeGenId,
                sha256 = activeSha256,
                baseApkFingerprint = baseApkFingerprint,
                loadedOpModes = activeOpModes,
                deltaDepth = activeDeltaDepth,
                activeWarning = activeWarning,
            )
        }

        override fun deploy(
            device: AdbDevice,
            config: ConnectionConfig,
            manifest: FlashManifest,
            dexBytes: ByteArray,
            fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
            forceStop: Boolean,
            forceReload: Boolean,
            compress: Boolean?,
            autoLaunchRobotController: Boolean,
            toast: Boolean,
        ): TransportDeployOutcome {
            lastToast = toast
            if (failNextTransfer) {
                failNextTransfer = false
                throw RuntimeException("Simulated USB disconnect")
            }
            if (returnErrorNextDeploy) {
                returnErrorNextDeploy = false
                activeWarning = "FlashFTC hot-load error: Simulated hub error"
                return TransportDeployOutcome(
                    result = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Simulated hub error",
                    ),
                    appliedManifest = manifest,
                    wireDexBytes = dexBytes.size,
                    usedDelta = manifest.isDelta,
                    deltaFallback = false,
                    usedGzip = compress == true,
                )
            }
            if (simulateClearBeforeNext) {
                simulateClearBeforeNext = false
                activeGenId = null
                activeSha256 = null
                activeDeltaDepth = 0
                activeOpModes = emptyList()
            }

            received.add(ReceivedDeploy(manifest, dexBytes, forceFull = !manifest.isDelta))

            var appliedManifest = manifest
            var appliedDex = dexBytes
            var usedDelta = manifest.isDelta
            var deltaFallback = false

            if (manifest.isDelta) {
                val baseMatches = activeGenId != null &&
                    manifest.deltaBaseGenerationId == activeGenId &&
                    manifest.deltaBaseSha256 == activeSha256
                if (!baseMatches) {
                    // Simulate Control Hub DELTA_BASE_MISMATCH + seamless full fallback!
                    val (fullManifest, fullDex) = fullPayloadProvider()
                    received.add(ReceivedDeploy(fullManifest, fullDex, forceFull = true))
                    appliedManifest = fullManifest
                    appliedDex = fullDex
                    usedDelta = false
                    deltaFallback = true
                }
            }

            activeGenId = appliedManifest.generationId
            activeSha256 = appliedManifest.sha256
            activeDeltaDepth = appliedManifest.deltaDepth
            activeWarning = null
            activeOpModes = appliedManifest.opModeClasses.map { cls ->
                OpModeInfo(
                    name = cls.substringAfterLast('.'),
                    group = "Test",
                    flavor = "TELEOP",
                    className = cls,
                )
            }

            val result = DeployResult(
                status = DeployStatus.APPLIED,
                message = if (usedDelta) "Delta applied (depth ${appliedManifest.deltaDepth})" else "Full applied",
                generationId = appliedManifest.generationId,
                sha256 = appliedManifest.sha256,
                reloadTimeMs = 12L,
                opModes = activeOpModes,
                deltaDepth = appliedManifest.deltaDepth,
                dashboardRefreshMs = nextDashboardRefreshMs,
                refreshedDashboards = nextRefreshedDashboards,
            )
            return TransportDeployOutcome(
                result = result,
                appliedManifest = appliedManifest,
                wireDexBytes = appliedDex.size,
                usedDelta = usedDelta,
                deltaFallback = deltaFallback,
                usedGzip = compress == true,
            )
        }

        override fun clear(device: AdbDevice, config: ConnectionConfig, toast: Boolean): DeployResult {
            lastToast = toast
            activeGenId = null
            activeSha256 = null
            activeDeltaDepth = 0
            activeWarning = null
            activeOpModes = emptyList()
            return DeployResult(status = DeployStatus.CLEARED, message = "Cleared")
        }
    }

    private fun createFtcStubsJar(root: File): File {
        val stubsSrc = File(root, "ftc-stubs/src")
        val teleOp = File(stubsSrc, "com/qualcomm/robotcore/eventloop/opmode/TeleOp.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.qualcomm.robotcore.eventloop.opmode;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface TeleOp { String name() default ""; }
                """.trimIndent()
            )
        }
        val stubsOut = File(root, "ftc-stubs/classes")
        val tmpSpec = ProjectSpec(
            rootProjectDir = root.absolutePath,
            projectDir = root.absolutePath,
            kotlinClassesDir = "",
            javaClassesDir = "",
            dexCacheDir = "",
            payloadDir = "",
        )
        assertTrue(javaCompiler.compile(listOf(teleOp), stubsOut, emptyList(), tmpSpec).success)
        return stubsOut
    }

    private fun writeSpec(
        projectDir: File,
        stubsDir: File,
        ktSrcDirs: List<File>,
        javaSrcDirs: List<File>,
        gradleKtClassesDir: File = File(projectDir, "build/tmp/kotlin-classes/debug"),
        gradleJavaClassesDir: File = File(projectDir, "build/intermediates/javac/debug/classes"),
        pinnedClasses: List<String> = emptyList(),
    ): File {
        val payloadDir = File(projectDir, "build/intermediates/flashftc").apply { mkdirs() }
        val spec = ProjectSpec(
            rootProjectDir = projectDir.parentFile.absolutePath,
            projectDir = projectDir.absolutePath,
            modulePath = ":TeamCode",
            variant = "debug",
            minApi = 24,
            kotlinSourceDirs = ktSrcDirs.map { it.absolutePath },
            javaSourceDirs = javaSrcDirs.map { it.absolutePath },
            kotlinClassesDir = gradleKtClassesDir.absolutePath,
            javaClassesDir = gradleJavaClassesDir.absolutePath,
            dexCacheDir = File(payloadDir, "dex-cache").absolutePath,
            payloadDir = payloadDir.absolutePath,
            compileClasspath = listOf(stubsDir.absolutePath),
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            pinnedClasses = pinnedClasses,
            jvmTarget = "1.8",
            javaSourceCompatibility = "1.8",
            javaTargetCompatibility = "1.8",
        )
        val specFile = File(payloadDir, "project-spec.json")
        specFile.writeText(spec.toJson(), Charsets.UTF_8)
        return specFile
    }

    @Test
    fun `warm incremental Kotlin and Java edits emit chained delta DEXes and recover on DELTA_BASE_MISMATCH`(
        @TempDir tmp: File,
    ) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcDir = File(teamCode, "src/main/java/org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val internalHelper = File(srcDir, "InternalHelper.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode

                internal fun internalBoost(x: Int): Int = x + 100
                internal class InternalBox(val tag: String)
                """.trimIndent()
            )
        }
        val opModeA = File(srcDir, "OpModeA.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp

                @TeleOp(name = "OpMode A")
                class OpModeA {
                    fun runValue(): Int = internalBoost(1) + JavaHelper().value()
                    fun boxTag(): String = InternalBox("v1").tag
                }
                """.trimIndent()
            )
        }
        val javaHelper = File(srcDir, "JavaHelper.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                public class JavaHelper {
                    public int value() { return 7; }
                }
                """.trimIndent()
            )
        }

        val srcRoot = File(teamCode, "src/main/java")
        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport().apply {
            baseApkFingerprint = "base-apk-fp-v1"
        }
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        // 1. Initial full deploy
        val r1 = session.deploy(DeployRequestOptions())
        assertTrue(r1.ok, "Initial deploy failed: ${r1.error}\n${r1.errorDetails}")
        assertEquals("APPLIED", r1.status)
        assertFalse(r1.isDelta, "First deploy must be full DEX")
        assertEquals(0, r1.deltaDepth)
        assertEquals("full-initial", r1.compileStrategy)
        val gen0 = r1.generationId!!
        val sha0 = r1.sha256!!
        val fullDexSize = r1.dexBytes
        val fullDexClasses = DexClassNameReader.readClassNames(transport.received.last().dexBytes)
        assertTrue("org.firstinspires.ftc.teamcode.OpModeA" in fullDexClasses)
        assertTrue("org.firstinspires.ftc.teamcode.JavaHelper" in fullDexClasses)
        assertTrue("org.firstinspires.ftc.teamcode.InternalBox" in fullDexClasses)

        // 2. 1-line Kotlin body edit calling internal function & internal class -> incremental-kt + DELTA depth 1!
        opModeA.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp

            @TeleOp(name = "OpMode A")
            class OpModeA {
                fun runValue(): Int = internalBoost(2) + JavaHelper().value()
                fun boxTag(): String = InternalBox("v2").tag
            }
            """.trimIndent()
        )
        val r2 = session.deploy(DeployRequestOptions())
        assertTrue(r2.ok, "Delta 1 failed: ${r2.error}\n${r2.errorDetails}")
        assertEquals("incremental-kt", r2.compileStrategy, "Body-only Kotlin edit must use incremental-kt")
        assertEquals(listOf("OpModeA.kt"), r2.compiledFiles)
        assertTrue(r2.isDelta, "Second deploy should be delta DEX")
        assertEquals(1, r2.deltaDepth)
        assertEquals(1, r2.changedClasses)
        assertTrue(r2.dexBytes < fullDexSize, "Delta DEX (${r2.dexBytes}B) should be smaller than full (${fullDexSize}B)")

        val delta1Req = transport.received.last()
        assertEquals(gen0, delta1Req.manifest.deltaBaseGenerationId)
        assertEquals(sha0, delta1Req.manifest.deltaBaseSha256)
        assertEquals(1, delta1Req.manifest.deltaDepth)
        assertEquals(1, delta1Req.manifest.deltaClassCount)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.OpModeA"), delta1Req.manifest.opModeClasses)
        assertEquals(setOf("org.firstinspires.ftc.teamcode.OpModeA"), DexClassNameReader.readClassNames(delta1Req.dexBytes).toSet())

        val gen1 = r2.generationId!!
        val sha1 = r2.sha256!!

        // 3. 1-line Java body edit -> incremental-java + DELTA depth 2 chained on gen1/sha1!
        javaHelper.writeText(
            """
            package org.firstinspires.ftc.teamcode;
            public class JavaHelper {
                public int value() { return 42; }
            }
            """.trimIndent()
        )
        val r3 = session.deploy(DeployRequestOptions())
        assertTrue(r3.ok, "Delta 2 (Java) failed: ${r3.error}\n${r3.errorDetails}")
        assertEquals("incremental-java", r3.compileStrategy)
        assertEquals(listOf("JavaHelper.java"), r3.compiledFiles)
        assertTrue(r3.isDelta)
        assertEquals(2, r3.deltaDepth)
        val delta2Req = transport.received.last()
        assertEquals(gen1, delta2Req.manifest.deltaBaseGenerationId)
        assertEquals(sha1, delta2Req.manifest.deltaBaseSha256)
        assertEquals(setOf("org.firstinspires.ftc.teamcode.JavaHelper"), DexClassNameReader.readClassNames(delta2Req.dexBytes).toSet())
        // Complete OpMode list preserved on delta manifest!
        assertEquals(listOf("org.firstinspires.ftc.teamcode.OpModeA"), delta2Req.manifest.opModeClasses)

        // 4. 0-change repeat deploy -> verified UNCHANGED shortcut (0 dex bytes!)
        val r4 = session.deploy(DeployRequestOptions())
        assertTrue(r4.ok)
        assertEquals("UNCHANGED", r4.status)
        assertEquals("up-to-date", r4.compileStrategy)
        assertEquals(0, r4.dexBytes)

        // 5. Simulate Control Hub clear/reboot -> next edit hits DELTA_BASE_MISMATCH and auto-falls back to Full DEX!
        transport.simulateClearBeforeNext = true
        opModeA.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp

            @TeleOp(name = "OpMode A")
            class OpModeA {
                fun runValue(): Int = internalBoost(3) + JavaHelper().value()
                fun boxTag(): String = InternalBox("v3").tag
            }
            """.trimIndent()
        )
        val r5 = session.deploy(DeployRequestOptions())
        assertTrue(r5.ok, "DELTA_BASE_MISMATCH fallback failed: ${r5.error}")
        assertEquals("APPLIED", r5.status)
        assertFalse(r5.isDelta, "Fallback deploy must land as full DEX")
        assertTrue(r5.deltaFallback, "deltaFallback flag must report mismatch recovery")
        assertEquals(0, r5.deltaDepth)
        assertTrue(DexClassNameReader.readClassNames(transport.received.last().dexBytes).size >= 3)

        // 6. Next edit after recovery resumes delta depth 1 cleanly!
        opModeA.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp

            @TeleOp(name = "OpMode A")
            class OpModeA {
                fun runValue(): Int = internalBoost(4) + JavaHelper().value()
                fun boxTag(): String = InternalBox("v4").tag
            }
            """.trimIndent()
        )
        val r6 = session.deploy(DeployRequestOptions())
        assertTrue(r6.ok)
        assertTrue(r6.isDelta)
        assertEquals(1, r6.deltaDepth)
        assertFalse(r6.deltaFallback)

        // 7. Simulated transfer failure preserves pending diff for next retry!
        transport.failNextTransfer = true
        javaHelper.writeText(
            """
            package org.firstinspires.ftc.teamcode;
            public class JavaHelper {
                public int value() { return 777; }
            }
            """.trimIndent()
        )
        val rFail = session.deploy(DeployRequestOptions())
        assertFalse(rFail.ok)
        assertEquals("DEPLOY_ERROR", rFail.errorCode)

        // Retry without editing any file -> JavaHelper MUST still be sent in delta depth 2!
        val rRetry = session.deploy(DeployRequestOptions())
        assertTrue(rRetry.ok, "Retry after USB drop failed: ${rRetry.error}")
        assertTrue(rRetry.isDelta)
        assertEquals(2, rRetry.deltaDepth)
        assertEquals(setOf("org.firstinspires.ftc.teamcode.JavaHelper"), DexClassNameReader.readClassNames(transport.received.last().dexBytes).toSet())

        // 8. Deleting a source file forces full recompile + Full DEX!
        assertTrue(internalHelper.delete())
        opModeA.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp

            @TeleOp(name = "OpMode A")
            class OpModeA {
                fun runValue(): Int = JavaHelper().value()
            }
            """.trimIndent()
        )
        val rDel = session.deploy(DeployRequestOptions())
        assertTrue(rDel.ok, "Delete source deploy failed: ${rDel.error}\n${rDel.errorDetails}")
        assertEquals("full-deleted", rDel.compileStrategy)
        assertFalse(rDel.isDelta, "Class deletion MUST emit Full DEX")
        val afterDelClasses = DexClassNameReader.readClassNames(transport.received.last().dexBytes)
        assertFalse("org.firstinspires.ftc.teamcode.InternalBox" in afterDelClasses)
    }

    @Test
    fun `ABI soundness guard widens on const val, inline fun body, and java static final edits so callers never see stale bytecode`(
        @TempDir tmp: File,
    ) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcDir = File(teamCode, "src/main/java/org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val ktConsts = File(srcDir, "KtConsts.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                object KtConsts {
                    const val POWER: Int = 10
                }
                """.trimIndent()
            )
        }
        val inlineLib = File(srcDir, "InlineLib.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                object InlineLib {
                    inline fun transform(x: Int): Int = x * 2
                }
                """.trimIndent()
            )
        }
        val javaConsts = File(srcDir, "JavaConsts.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                public class JavaConsts {
                    public static final int LIMIT = 5;
                }
                """.trimIndent()
            )
        }
        File(srcDir, "Consumer.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                class Consumer {
                    fun power(): Int = KtConsts.POWER
                    fun transformed(x: Int): Int = InlineLib.transform(x)
                    fun limit(): Int = JavaConsts.LIMIT
                }
                """.trimIndent()
            )
        }

        val srcRoot = File(teamCode, "src/main/java")
        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport().apply {
            baseApkFingerprint = "base-apk-fp-v1"
        }
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        val daemonKtClasses = File(teamCode, "build/intermediates/flashftc/daemon-work/kotlin-classes")
        val daemonJavaClasses = File(teamCode, "build/intermediates/flashftc/daemon-work/java-classes")

        fun evalConsumer(): Triple<Int, Int, Int> {
            URLClassLoader(
                arrayOf(daemonKtClasses.toURI().toURL(), daemonJavaClasses.toURI().toURL()),
                this.javaClass.classLoader,
            ).use { cl ->
                val c = cl.loadClass("org.firstinspires.ftc.teamcode.Consumer")
                val inst = c.getDeclaredConstructor().newInstance()
                val p = c.getMethod("power").invoke(inst) as Int
                val t = c.getMethod("transformed", Int::class.javaPrimitiveType).invoke(inst, 5) as Int
                val l = c.getMethod("limit").invoke(inst) as Int
                return Triple(p, t, l)
            }
        }

        assertTrue(session.deploy(DeployRequestOptions()).ok)
        assertEquals(Triple(10, 10, 5), evalConsumer())

        // 1. Edit Kotlin const val POWER 10 -> 88 -> MUST widen and recompile Consumer.kt!
        ktConsts.writeText(
            """
            package org.firstinspires.ftc.teamcode
            object KtConsts {
                const val POWER: Int = 88
            }
            """.trimIndent()
        )
        val rConst = session.deploy(DeployRequestOptions())
        assertTrue(rConst.ok, rConst.errorDetails)
        assertEquals("full-widened-kt-abi", rConst.compileStrategy)
        assertEquals(Triple(88, 10, 5), evalConsumer(), "Consumer must observe updated Kotlin const val!")

        // 2. Edit body ONLY of Kotlin inline fun transform (x * 2 -> x * 10) -> MUST widen!
        inlineLib.writeText(
            """
            package org.firstinspires.ftc.teamcode
            object InlineLib {
                inline fun transform(x: Int): Int = x * 10
            }
            """.trimIndent()
        )
        val rInline = session.deploy(DeployRequestOptions())
        assertTrue(rInline.ok, rInline.errorDetails)
        assertEquals("full-widened-kt-inline", rInline.compileStrategy)
        assertEquals(Triple(88, 50, 5), evalConsumer(), "Consumer must observe updated inline fun body!")

        // 3. Edit Java public static final LIMIT 5 -> 99 -> MUST widen and recompile Consumer.kt!
        javaConsts.writeText(
            """
            package org.firstinspires.ftc.teamcode;
            public class JavaConsts {
                public static final int LIMIT = 99;
            }
            """.trimIndent()
        )
        val rJavaConst = session.deploy(DeployRequestOptions())
        assertTrue(rJavaConst.ok, rJavaConst.errorDetails)
        assertEquals("full-widened-java-abi", rJavaConst.compileStrategy)
        assertEquals(Triple(88, 50, 99), evalConsumer(), "Consumer must observe updated Java static final constant!")
    }

    @Test
    fun `pure-Java FTC project works with zero Kotlin sources and compacts delta chain at depth 8`(
        @TempDir tmp: File,
    ) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcDir = File(teamCode, "src/main/java/org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val constantsJava = File(srcDir, "RobotConst.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                public class RobotConst {
                    public static final int GEAR_RATIO = 4;
                }
                """.trimIndent()
            )
        }
        val opModeJava = File(srcDir, "PureJavaTeleOp.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
                @TeleOp(name = "Pure Java Drive")
                public class PureJavaTeleOp {
                    public int speed() { return RobotConst.GEAR_RATIO + 0; }
                }
                """.trimIndent()
            )
        }

        val srcRoot = File(teamCode, "src/main/java")
        // Pure-Java spec: kotlinSourceDirs empty, kotlinClassesDir empty!
        val specFile = writeSpec(
            projectDir = teamCode,
            stubsDir = stubs,
            ktSrcDirs = emptyList(),
            javaSrcDirs = listOf(srcRoot),
            gradleKtClassesDir = File(""),
        )
        val transport = FakeHubTransport()
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        val initRes = session.deploy(DeployRequestOptions())
        assertTrue(initRes.ok, initRes.errorDetails)
        assertFalse(initRes.isDelta)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PureJavaTeleOp"), transport.received.last().manifest.opModeClasses)

        // Drive 8 consecutive Java body edits -> deltas 1..8, then 9th edit auto-compacts to Full DEX (depth 0)!
        for (i in 1..9) {
            opModeJava.writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
                @TeleOp(name = "Pure Java Drive")
                public class PureJavaTeleOp {
                    public int speed() { return RobotConst.GEAR_RATIO + $i; }
                }
                """.trimIndent()
            )
            val res = session.deploy(DeployRequestOptions())
            assertTrue(res.ok, "Iteration $i failed: ${res.error}")
            assertEquals("incremental-java", res.compileStrategy)
            if (i <= WarmDexEngine.MAX_DELTA_DEPTH) {
                assertTrue(res.isDelta, "Iteration $i should be delta")
                assertEquals(i, res.deltaDepth)
            } else {
                assertFalse(res.isDelta, "Iteration $i (past depth 8) must compact to Full DEX")
                assertEquals(0, res.deltaDepth)
            }
        }

        // Java constant edit widens cleanly in pure-Java project too
        constantsJava.writeText(
            """
            package org.firstinspires.ftc.teamcode;
            public class RobotConst {
                public static final int GEAR_RATIO = 12;
            }
            """.trimIndent()
        )
        val widened = session.deploy(DeployRequestOptions())
        assertTrue(widened.ok)
        assertEquals("full-widened-java-abi", widened.compileStrategy)
    }

    @Test
    fun `syntax error preserves good daemon classes and spec reload updates pinned classes`(@TempDir tmp: File) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcDir = File(teamCode, "src/main/java/org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val opFile = File(srcDir, "DriveOp.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp
                @TeleOp(name = "Drive")
                class DriveOp {
                    fun v(): Int = 1
                }
                """.trimIndent()
            )
        }
        File(srcDir, "StateHolder.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                object StateHolder { var pose: Int = 0 }
                """.trimIndent()
            )
        }

        val srcRoot = File(teamCode, "src/main/java")
        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport().apply {
            baseApkFingerprint = "base-apk-fp-v1"
        }
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        assertTrue(session.deploy(DeployRequestOptions()).ok)

        // Introduce syntax error -> must fail cleanly without corrupting session state
        opFile.writeText("package org.firstinspires.ftc.teamcode\nclass DriveOp { fun broken( }")
        val errRes = session.deploy(DeployRequestOptions())
        assertFalse(errRes.ok)
        assertEquals("COMPILE_ERROR", errRes.errorCode)
        assertNotNull(errRes.errorDetails)

        // Fix error -> deploys cleanly
        opFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            @TeleOp(name = "Drive")
            class DriveOp {
                fun v(): Int = 2
            }
            """.trimIndent()
        )
        val fixedRes = session.deploy(DeployRequestOptions())
        assertTrue(fixedRes.ok, fixedRes.errorDetails)

        // Update project-spec.json to pin StateHolder -> session must auto-reload and exclude StateHolder!
        Thread.sleep(20)
        writeSpec(
            projectDir = teamCode,
            stubsDir = stubs,
            ktSrcDirs = listOf(srcRoot),
            javaSrcDirs = listOf(srcRoot),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.StateHolder"),
        )
        val reloaded = session.deploy(DeployRequestOptions())
        assertTrue(reloaded.ok, reloaded.errorDetails)
        assertFalse(reloaded.isDelta, "Pinning config change must emit Full DEX")
        val dexClasses = DexClassNameReader.readClassNames(transport.received.last().dexBytes)
        assertFalse("org.firstinspires.ftc.teamcode.StateHolder" in dexClasses)
        assertNull(reloaded.error)
    }

    @Test
    fun `seeding from prebuilt Gradle classes catches source edits made before daemon start`(@TempDir tmp: File) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcRoot = File(teamCode, "src/main/java")
        val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }
        val gradleKtDir = File(teamCode, "build/tmp/kotlin-classes/debug")
        val gradleJavaDir = File(teamCode, "build/intermediates/javac/debug/classes")

        val fileA = File(pkgDir, "SeededA.kt").apply {
            writeText("package org.firstinspires.ftc.teamcode\nclass SeededA { fun v(): Int = 1 }")
        }
        val fileB = File(pkgDir, "SeededB.kt").apply {
            writeText("package org.firstinspires.ftc.teamcode\nclass SeededB { fun v(): Int = 2 }")
        }

        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot), gradleKtDir, gradleJavaDir)
        val spec = ProjectSpec.fromFile(specFile)

        // Simulate Gradle having pre-compiled both files into gradleKtDir 5 seconds ago
        assertTrue(kotlinCompiler.compile(listOf(fileA, fileB), gradleKtDir, listOf(stubs), spec = spec).success)
        val olderTime = System.currentTimeMillis() - 5_000L
        fileA.setLastModified(olderTime)
        fileB.setLastModified(olderTime)
        gradleKtDir.walkTopDown().filter { it.isFile }.forEach { it.setLastModified(olderTime) }

        // User edits SeededA.kt AFTER Gradle ran, BEFORE flashd starts!
        fileA.writeText("package org.firstinspires.ftc.teamcode\nclass SeededA { fun v(): Int = 999 }")
        fileA.setLastModified(olderTime + 4_000L)

        val transport = FakeHubTransport()
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)
        val res = session.deploy(DeployRequestOptions())
        assertTrue(res.ok, res.errorDetails)
        assertEquals("incremental-kt", res.compileStrategy, "Should compile ONLY the post-Gradle edited file")
        assertEquals(listOf("SeededA.kt"), res.compiledFiles)

        // Verify SeededA.class inside daemon-work actually returns 999 (not stale Gradle 1!)
        val daemonKtDir = File(teamCode, "build/intermediates/flashftc/daemon-work/kotlin-classes")
        URLClassLoader(arrayOf(daemonKtDir.toURI().toURL()), this.javaClass.classLoader).use { cl ->
            val cls = cl.loadClass("org.firstinspires.ftc.teamcode.SeededA")
            val inst = cls.getDeclaredConstructor().newInstance()
            assertEquals(999, cls.getMethod("v").invoke(inst))
        }
    }

    @Test
    fun `file-annotated Kotlin source preserves package hint, avoids false orphan cleanup, and widens when a class is removed`(
        @TempDir tmp: File,
    ) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcRoot = File(teamCode, "src/main/java")
        val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }
        val gradleKtDir = File(teamCode, "build/tmp/kotlin-classes/debug")
        val gradleJavaDir = File(teamCode, "build/intermediates/javac/debug/classes")

        val annotatedFile = File(pkgDir, "AnnotatedOps.kt").apply {
            writeText(
                """
                /*
                 * Header comment mentioning package fake.ignored
                 */
                @file:Suppress(
                    "unused",
                    "DEPRECATION"
                )
                package org.firstinspires.ftc.teamcode

                import com.qualcomm.robotcore.eventloop.opmode.TeleOp

                @TeleOp(name = "Primary Op")
                class PrimaryOp {
                    fun runVal(): Int = 1
                }

                class SecondaryHelper {
                    fun tag(): String = "sec"
                }
                """.trimIndent()
            )
        }
        assertEquals(
            "org.firstinspires.ftc.teamcode",
            WarmProjectSession.extractPackageHint(annotatedFile.readBytes()),
        )

        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot), gradleKtDir, gradleJavaDir)
        val spec = ProjectSpec.fromFile(specFile)

        // Pre-compile into Gradle output dir (older timestamp so seeding sees up-to-date classes)
        assertTrue(kotlinCompiler.compile(listOf(annotatedFile), gradleKtDir, listOf(stubs), spec = spec).success)
        val olderTime = System.currentTimeMillis() - 5_000L
        annotatedFile.setLastModified(olderTime)
        gradleKtDir.walkTopDown().filter { it.isFile }.forEach { it.setLastModified(olderTime) }

        val transport = FakeHubTransport()
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        // 1. Seeded deploy must NOT trigger false full-orphan-cleanup!
        val r1 = session.deploy(DeployRequestOptions())
        assertTrue(r1.ok, r1.errorDetails)
        assertEquals("up-to-date", r1.compileStrategy, "@file: annotation must not cause false orphan cleanup")
        val initialDexClasses = DexClassNameReader.readClassNames(transport.received.last().dexBytes).toSet()
        assertTrue("org.firstinspires.ftc.teamcode.PrimaryOp" in initialDexClasses)
        assertTrue("org.firstinspires.ftc.teamcode.SecondaryHelper" in initialDexClasses)

        // 2. Remove SecondaryHelper from AnnotatedOps.kt -> MUST widen via full-widened-kt-removed-class & emit Full DEX!
        annotatedFile.writeText(
            """
            @file:Suppress(
                "unused",
                "DEPRECATION"
            )
            package org.firstinspires.ftc.teamcode

            import com.qualcomm.robotcore.eventloop.opmode.TeleOp

            @TeleOp(name = "Primary Op")
            class PrimaryOp {
                fun runVal(): Int = 2
            }
            """.trimIndent()
        )
        val r2 = session.deploy(DeployRequestOptions())
        assertTrue(r2.ok, r2.errorDetails)
        assertEquals("full-widened-kt-removed-class", r2.compileStrategy)
        assertFalse(r2.isDelta, "Removing a class inside a @file:-annotated file must emit Full DEX")
        val updatedDexClasses = DexClassNameReader.readClassNames(transport.received.last().dexBytes).toSet()
        assertTrue("org.firstinspires.ftc.teamcode.PrimaryOp" in updatedDexClasses)
        assertFalse(
            "org.firstinspires.ftc.teamcode.SecondaryHelper" in updatedDexClasses,
            "Removed class must not ghost in deployed DEX",
        )
    }

    @Test
    fun `flat root-level pure-Java source traversal prunes build and hidden directories`(@TempDir tmp: File) {
        val stubs = createFtcStubsJar(tmp)
        val flatRepo = File(tmp, "FlatJavaRepo").apply { mkdirs() }
        // Flat root source layout (like Shogun-Decode): .java files alongside build/ and .git/
        File(flatRepo, "org/firstinspires/ftc/teamcode/FlatOp.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
                @TeleOp(name = "Flat Op")
                public class FlatOp {
                    public int v() { return 1; }
                }
                """.trimIndent()
            )
        }
        // Broken Java files inside build/ and .git/ MUST be pruned and never compiled!
        File(flatRepo, "build/generated/BrokenGen.java").apply {
            parentFile.mkdirs()
            writeText("this is intentionally invalid java syntax {{{")
        }
        File(flatRepo, ".git/hooks/BrokenHidden.java").apply {
            parentFile.mkdirs()
            writeText("this is also intentionally invalid java syntax {{{")
        }

        val specFile = writeSpec(
            projectDir = flatRepo,
            stubsDir = stubs,
            ktSrcDirs = emptyList(),
            javaSrcDirs = listOf(flatRepo),
            gradleKtClassesDir = File(""),
        )
        val transport = FakeHubTransport()
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        val res = session.deploy(DeployRequestOptions())
        assertTrue(res.ok, "build/ and .git/ files must be pruned: ${res.error}\n${res.errorDetails}")
        assertEquals(listOf("FlatOp.java"), res.compiledFiles)
        assertEquals(
            setOf("org.firstinspires.ftc.teamcode.FlatOp"),
            DexClassNameReader.readClassNames(transport.received.last().dexBytes).toSet(),
        )
    }

    @Test
    fun `emits complete dashboard class lists on full and delta deploys, handles non-final Config edits via delta, compacts on delete, and surfaces dashboard telemetry`(
        @TempDir tmp: File,
    ) {
        val stubsSrc = File(tmp, "eco-stubs/src")
        val stubFiles = listOf(
            File(stubsSrc, "com/qualcomm/robotcore/eventloop/opmode/TeleOp.java") to """
                package com.qualcomm.robotcore.eventloop.opmode;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface TeleOp { String name() default ""; }
            """.trimIndent(),
            File(stubsSrc, "com/bylazar/configurables/annotations/Configurable.java") to """
                package com.bylazar.configurables.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Configurable {}
            """.trimIndent(),
            File(stubsSrc, "com/pedropathing/tuning/autotune/Tuner.java") to """
                package com.pedropathing.tuning.autotune;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.METHOD)
                public @interface Tuner { String name() default ""; }
            """.trimIndent(),
            File(stubsSrc, "com/acmerobotics/dashboard/config/Config.java") to """
                package com.acmerobotics.dashboard.config;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Config { String value() default ""; }
            """.trimIndent(),
        ).map { (f, text) -> f.parentFile.mkdirs(); f.writeText(text); f }

        val stubsOut = File(tmp, "eco-stubs/classes")
        val tmpSpec = ProjectSpec(
            rootProjectDir = tmp.absolutePath,
            projectDir = tmp.absolutePath,
            kotlinClassesDir = "",
            javaClassesDir = "",
            dexCacheDir = "",
            payloadDir = "",
        )
        assertTrue(javaCompiler.compile(stubFiles, stubsOut, emptyList(), tmpSpec).success)

        val teamCode = File(tmp, "TeamCode")
        val srcRoot = File(teamCode, "src/main/java")
        val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val opFile = File(pkgDir, "MainDrive.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp
                @TeleOp(name = "Main Drive")
                class MainDrive { fun speed(): Double = DriveConfig.kP }
                """.trimIndent()
            )
        }
        File(pkgDir, "PanelsSettings.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.bylazar.configurables.annotations.Configurable
                @Configurable
                object PanelsSettings { @JvmField var power: Double = 0.7 }
                """.trimIndent()
            )
        }
        val driveConfig = File(pkgDir, "DriveConfig.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                @Config
                public class DriveConfig {
                    public static double kP = 1.0;
                }
                """.trimIndent()
            )
        }
        File(pkgDir, "PedroTuning.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.pedropathing.tuning.autotune.Tuner;
                public class PedroTuning {
                    @Tuner(name = "Mecanum")
                    public static Object mecanum() { return null; }
                }
                """.trimIndent()
            )
        }

        val specFile = writeSpec(teamCode, stubsOut, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport().apply {
            nextDashboardRefreshMs = 4L
            nextRefreshedDashboards = listOf("Panels(1)", "Pedro(1)", "FtcDashboard(1)")
        }
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        // 1. Initial full deploy emits all 3 dashboard class lists and surfaces refresh telemetry
        val r1 = session.deploy(DeployRequestOptions())
        assertTrue(r1.ok, r1.errorDetails)
        assertFalse(r1.isDelta)
        assertEquals(4L, r1.dashboardRefreshMs)
        assertEquals(listOf("Panels(1)", "Pedro(1)", "FtcDashboard(1)"), r1.refreshedDashboards)
        val respMap1 = r1.toResponseMap()
        assertEquals(4L, respMap1["dashboardRefreshMs"])
        assertEquals(listOf("Panels(1)", "Pedro(1)", "FtcDashboard(1)"), respMap1["refreshedDashboards"])
        val m1 = transport.received.last().manifest
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PanelsSettings"), m1.panelsConfigClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PedroTuning"), m1.pedroTunerClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.DriveConfig"), m1.ftcDashboardConfigClasses)

        // 2. Edit non-final public static double kP in @Config -> fast incremental-java + 1-class DELTA DEX,
        //    with COMPLETE dashboard sets preserved!
        driveConfig.writeText(
            """
            package org.firstinspires.ftc.teamcode;
            import com.acmerobotics.dashboard.config.Config;
            @Config
            public class DriveConfig {
                public static double kP = 2.25;
            }
            """.trimIndent()
        )
        val r2 = session.deploy(DeployRequestOptions())
        assertTrue(r2.ok, r2.errorDetails)
        assertEquals("incremental-java", r2.compileStrategy)
        assertTrue(r2.isDelta)
        assertEquals(1, r2.deltaDepth)
        assertEquals(1, r2.changedClasses)
        val m2 = transport.received.last().manifest
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PanelsSettings"), m2.panelsConfigClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PedroTuning"), m2.pedroTunerClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.DriveConfig"), m2.ftcDashboardConfigClasses)

        // 3. Edit unrelated OpMode -> DELTA DEX still carries COMPLETE dashboard sets!
        opFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            @TeleOp(name = "Main Drive")
            class MainDrive { fun speed(): Double = DriveConfig.kP * 2.0 }
            """.trimIndent()
        )
        val r3 = session.deploy(DeployRequestOptions())
        assertTrue(r3.ok, r3.errorDetails)
        assertTrue(r3.isDelta)
        assertEquals(2, r3.deltaDepth)
        val m3 = transport.received.last().manifest
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PanelsSettings"), m3.panelsConfigClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PedroTuning"), m3.pedroTunerClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.DriveConfig"), m3.ftcDashboardConfigClasses)

        // 4. Add brand-new @Config class -> fast incremental-java + DELTA DEX with updated active set!
        val probeConfig = File(pkgDir, "FlashDashProbe.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                @Config
                public class FlashDashProbe {
                    public static double kD = 0.05;
                }
                """.trimIndent()
            )
        }
        val r4 = session.deploy(DeployRequestOptions())
        assertTrue(r4.ok, r4.errorDetails)
        assertEquals("incremental-java", r4.compileStrategy)
        assertTrue(r4.isDelta)
        assertEquals(3, r4.deltaDepth)
        val m4 = transport.received.last().manifest
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.DriveConfig",
                "org.firstinspires.ftc.teamcode.FlashDashProbe",
            ),
            m4.ftcDashboardConfigClasses,
        )

        // 5. Delete FlashDashProbe.java -> compacts to FULL DEX and removes it from manifest!
        assertTrue(probeConfig.delete())
        val r5 = session.deploy(DeployRequestOptions())
        assertTrue(r5.ok, r5.errorDetails)
        assertEquals("full-deleted", r5.compileStrategy)
        assertFalse(r5.isDelta, "Deleting a dashboard class must compact to a Full DEX")
        assertEquals(0, r5.deltaDepth)
        val m5 = transport.received.last().manifest
        assertEquals(listOf("org.firstinspires.ftc.teamcode.DriveConfig"), m5.ftcDashboardConfigClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PanelsSettings"), m5.panelsConfigClasses)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PedroTuning"), m5.pedroTunerClasses)
    }

    @Test
    fun `detects base-APK drift on Pinned class, AndroidManifest, res, and build file edits and clears automatically on new baseApkFingerprint`(
        @TempDir tmp: File,
    ) {
        val stubs = createFtcStubsJar(tmp)
        val pinnedAnnotationSrc = File(tmp, "pinned-stub/src/com/flashftc/annotations/Pinned.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.flashftc.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.CLASS)
                @Target(ElementType.TYPE)
                public @interface Pinned { boolean includeSubclasses() default true; }
                """.trimIndent()
            )
        }
        val tmpSpec = ProjectSpec(
            rootProjectDir = tmp.absolutePath,
            projectDir = tmp.absolutePath,
            kotlinClassesDir = "",
            javaClassesDir = "",
            dexCacheDir = "",
            payloadDir = "",
        )
        assertTrue(javaCompiler.compile(listOf(pinnedAnnotationSrc), stubs, emptyList(), tmpSpec).success)

        val teamCode = File(tmp, "TeamCode")
        val srcRoot = File(teamCode, "src/main/java")
        val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val opFile = File(pkgDir, "MainTeleOp.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp
                @TeleOp(name = "Main")
                class MainTeleOp { fun speed(): Double = 0.5 }
                """.trimIndent()
            )
        }
        File(pkgDir, "DriveHelper.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                class DriveHelper { fun scale(): Double = 1.0 }
                """.trimIndent()
            )
        }
        val pinnedFile = File(pkgDir, "PoseStorage.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.flashftc.annotations.Pinned
                @Pinned
                object PoseStorage { var heading: Double = 0.0 }
                """.trimIndent()
            )
        }
        val manifestFile = File(teamCode, "src/main/AndroidManifest.xml").apply {
            parentFile.mkdirs()
            writeText("""<manifest package="org.firstinspires.ftc.teamcode"/>""")
        }
        val resFile = File(teamCode, "src/main/res/raw/readme.md").apply {
            parentFile.mkdirs()
            writeText("v1")
        }
        val buildGradle = File(teamCode, "build.gradle").apply {
            writeText("dependencies { implementation 'a:b:1.0' }")
        }

        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport().apply {
            baseApkFingerprint = "base-apk-fp-v1"
        }
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        // 1. Initial deploy records baseline for base-apk-fp-v1 with zero warnings
        val r1 = session.deploy(DeployRequestOptions())
        assertTrue(r1.ok, r1.errorDetails)
        assertTrue(r1.warnings.isEmpty(), "Baseline deploy should emit no warnings: ${r1.warnings}")
        val baselineFile = File(teamCode, "build/intermediates/flashftc/base-apk-baseline.json")
        assertTrue(baselineFile.isFile, "Baseline JSON should be persisted")
        val statusCallsAfterInit = transport.statusCallCount

        // 2. Normal hot-reloadable edit emits 0 warnings AND makes 0 extra getStatus() RPCs!
        opFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            @TeleOp(name = "Main")
            class MainTeleOp { fun speed(): Double = 0.75 }
            """.trimIndent()
        )
        val rNormal = session.deploy(DeployRequestOptions())
        assertTrue(rNormal.ok, rNormal.errorDetails)
        assertTrue(rNormal.isDelta)
        assertTrue(rNormal.warnings.isEmpty(), "Clean delta edit should emit no drift warnings")
        assertEquals(statusCallsAfterInit, transport.statusCallCount, "Clean delta deploy must add 0 status RPCs")

        // 3. Edit @Pinned class PoseStorage.kt -> fires warning naming PoseStorage (even via UNCHANGED shortcut!)
        pinnedFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.flashftc.annotations.Pinned
            @Pinned
            object PoseStorage { var heading: Double = 90.0 }
            """.trimIndent()
        )
        val rPinned = session.deploy(DeployRequestOptions())
        assertTrue(rPinned.ok, rPinned.errorDetails)
        assertTrue(
            rPinned.warnings.any { it.contains("PoseStorage") },
            "Expected @Pinned drift warning naming PoseStorage, got: ${rPinned.warnings}",
        )

        // 4. Touch res/raw/readme.md, AndroidManifest.xml, and build.gradle -> all 4 drift reasons surface!
        resFile.writeText("v2-changed")
        manifestFile.writeText("""<manifest package="org.firstinspires.ftc.teamcode"><uses-permission android:name="android.permission.CAMERA"/></manifest>""")
        buildGradle.writeText("dependencies { implementation 'a:b:2.0' }")
        val rAllDrift = session.deploy(DeployRequestOptions())
        assertTrue(rAllDrift.ok, rAllDrift.errorDetails)
        assertTrue(rAllDrift.warnings.any { it.contains("PoseStorage") }, "Missing pinned warning: ${rAllDrift.warnings}")
        assertTrue(rAllDrift.warnings.any { it.contains("AndroidManifest.xml") }, "Missing manifest warning: ${rAllDrift.warnings}")
        assertTrue(rAllDrift.warnings.any { it.contains("readme.md") }, "Missing res warning: ${rAllDrift.warnings}")
        assertTrue(rAllDrift.warnings.any { it.contains("build.gradle") }, "Missing build script warning: ${rAllDrift.warnings}")

        // 5. Revert res/manifest/build.gradle and PoseStorage -> warnings disappear automatically!
        resFile.writeText("v1")
        manifestFile.writeText("""<manifest package="org.firstinspires.ftc.teamcode"/>""")
        buildGradle.writeText("dependencies { implementation 'a:b:1.0' }")
        pinnedFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.flashftc.annotations.Pinned
            @Pinned
            object PoseStorage { var heading: Double = 0.0 }
            """.trimIndent()
        )
        val rReverted = session.deploy(DeployRequestOptions())
        assertTrue(rReverted.ok, rReverted.errorDetails)
        assertTrue(rReverted.warnings.isEmpty(), "Reverting edits should clear all warnings: ${rReverted.warnings}")

        // 6. Edit res/raw/readme.md again -> warning fires; then hub baseApkFingerprint advances -> warning clears!
        resFile.writeText("v3-installed-in-new-apk")
        val rBeforeInstall = session.deploy(DeployRequestOptions())
        assertTrue(rBeforeInstall.warnings.any { it.contains("readme.md") })

        transport.baseApkFingerprint = "base-apk-fp-v2"
        val rAfterInstall = session.deploy(DeployRequestOptions())
        assertTrue(rAfterInstall.ok, rAfterInstall.errorDetails)
        assertTrue(
            rAfterInstall.warnings.isEmpty(),
            "New baseApkFingerprint must update baseline and clear warnings: ${rAfterInstall.warnings}",
        )
        val updatedBaseline = BaseApkDriftChecker.readBaseline(baselineFile)
        assertEquals("base-apk-fp-v2", updatedBaseline?.baseApkFingerprint)

        // 7. Verify toast flag propagation (default true, explicit false override)
        opFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            @TeleOp(name = "Main")
            class MainTeleOp { fun speed(): Double = 0.9 }
            """.trimIndent()
        )
        val rSilent = session.deploy(DeployRequestOptions(toast = false))
        assertTrue(rSilent.ok)
        assertFalse(transport.lastToast, "Explicit toast=false must propagate to transport")

        // 8. Regression: fp_v2 -> installDebug (fp_v3, no source drift) -> full deploy (--full) ->
        //    subsequent @Pinned edit MUST emit drift warning (not get swallowed by stale cachedFp!)
        transport.baseApkFingerprint = "base-apk-fp-v3"
        val rFullAfterInstall = session.deploy(DeployRequestOptions(forceFull = true))
        assertTrue(rFullAfterInstall.ok, rFullAfterInstall.errorDetails)
        assertFalse(rFullAfterInstall.isDelta)
        assertTrue(rFullAfterInstall.warnings.isEmpty(), "Full deploy on new APK must sync baseline cleanly")
        assertEquals("base-apk-fp-v3", BaseApkDriftChecker.readBaseline(baselineFile)?.baseApkFingerprint)

        pinnedFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.flashftc.annotations.Pinned
            @Pinned
            object PoseStorage { var heading: Double = 270.0 }
            """.trimIndent()
        )
        val rPinnedAfterFull = session.deploy(DeployRequestOptions())
        assertTrue(rPinnedAfterFull.ok, rPinnedAfterFull.errorDetails)
        assertTrue(
            rPinnedAfterFull.warnings.any { it.contains("PoseStorage") },
            "Expected @Pinned drift warning after --full synced fp_v3, got: ${rPinnedAfterFull.warnings}",
        )
    }

    @Test
    fun `UNCHANGED shortcut bypasses silent skip when hub has activeWarning or after failed hub deploy`(
        @TempDir tmp: File,
    ) {
        val stubs = createFtcStubsJar(tmp)
        val teamCode = File(tmp, "TeamCode")
        val srcRoot = File(teamCode, "src/main/java")
        val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }

        val opV1 = """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            @TeleOp(name = "Banner Test")
            class BannerOp { fun v(): Int = 1 }
        """.trimIndent()
        val opV2 = """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            @TeleOp(name = "Banner Test")
            class BannerOp { fun v(): Int = 2 }
        """.trimIndent()
        val opFile = File(pkgDir, "BannerOp.kt").apply { writeText(opV1) }

        val specFile = writeSpec(teamCode, stubs, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport().apply {
            baseApkFingerprint = "base-apk-fp-v1"
        }
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        // 1. Initial deploy succeeds
        val rInit = session.deploy(DeployRequestOptions())
        assertTrue(rInit.ok, rInit.errorDetails)
        assertEquals(1, transport.received.size)

        // 2. Healthy no-op deploy takes the fast UNCHANGED path (0 deploys sent, 1 status check)
        val statusCallsBefore = transport.statusCallCount
        val rFastUnchanged = session.deploy(DeployRequestOptions())
        assertTrue(rFastUnchanged.ok)
        assertEquals("UNCHANGED", rFastUnchanged.status)
        assertEquals(0, rFastUnchanged.dexBytes)
        assertEquals(1, transport.received.size)
        assertEquals(statusCallsBefore + 1, transport.statusCallCount)

        // 3. External malformed deploy sets activeWarning on the hub without changing active generation
        transport.activeWarning = "FlashFTC hot-load error: Unsupported Content-Encoding: br"
        val rRecoverExternalWarning = session.deploy(DeployRequestOptions())
        assertTrue(rRecoverExternalWarning.ok, rRecoverExternalWarning.errorDetails)
        assertEquals(2, transport.received.size, "Must contact hub to clear stuck external activeWarning")
        assertNull(transport.activeWarning, "Hub warning banner must be cleared after recovery deploy")

        // 4. Subsequent no-op deploy returns immediately to the 0-overhead UNCHANGED fast path
        val rUnchangedAgain = session.deploy(DeployRequestOptions())
        assertTrue(rUnchangedAgain.ok)
        assertEquals("UNCHANGED", rUnchangedAgain.status)
        assertEquals(0, rUnchangedAgain.dexBytes)
        assertEquals(2, transport.received.size)

        // 5. Previous deploy fails during transfer (e.g., transport exception), then user reverts edit back to v1!
        //    Even with activeWarning=null (e.g., older hub), lastHubDeployFailed MUST prevent silent UNCHANGED!
        transport.failNextTransfer = true
        opFile.writeText(opV2)
        val rFailTransfer = session.deploy(DeployRequestOptions())
        assertFalse(rFailTransfer.ok)
        assertEquals("DEPLOY_ERROR", rFailTransfer.errorCode)
        assertEquals(2, transport.received.size)

        // Revert file to v1 so currentClassHashes matches existingTip.classHashes exactly
        opFile.writeText(opV1)
        val rAfterRevert = session.deploy(DeployRequestOptions())
        assertTrue(rAfterRevert.ok, rAfterRevert.errorDetails)
        assertEquals(3, transport.received.size, "Must not silently short-circuit UNCHANGED after failed hub deploy")

        // 6. After recovery succeeds, no-op deploy returns cleanly to fast UNCHANGED
        val rHealthyAgain = session.deploy(DeployRequestOptions())
        assertTrue(rHealthyAgain.ok)
        assertEquals("UNCHANGED", rHealthyAgain.status)
        assertEquals(0, rHealthyAgain.dexBytes)
        assertEquals(3, transport.received.size)

        // 7. Hub returns DeployStatus.ERROR -> next deploy must recover cleanly without silent UNCHANGED
        transport.returnErrorNextDeploy = true
        opFile.writeText(opV2)
        val rHubErr = session.deploy(DeployRequestOptions())
        assertFalse(rHubErr.ok)
        assertNotNull(transport.activeWarning)

        val rHubRecovered = session.deploy(DeployRequestOptions())
        assertTrue(rHubRecovered.ok, rHubRecovered.errorDetails)
        assertNull(transport.activeWarning)
        assertEquals(4, transport.received.size)
    }

    @Test
    fun `PedroReachabilityAnalyzer marks pedroTunerUnchanged soundly across edits, helpers, subtypes, reflection, configs, and shared mutable statics`(
        @TempDir tmp: File,
    ) {
        val stubsSrc = File(tmp, "pedro-reach-stubs/src")
        val stubFiles = listOf(
            File(stubsSrc, "com/qualcomm/robotcore/eventloop/opmode/TeleOp.java") to """
                package com.qualcomm.robotcore.eventloop.opmode;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface TeleOp { String name() default ""; }
            """.trimIndent(),
            File(stubsSrc, "com/pedropathing/tuning/autotune/Tuner.java") to """
                package com.pedropathing.tuning.autotune;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.METHOD)
                public @interface Tuner { String name() default ""; }
            """.trimIndent(),
            File(stubsSrc, "com/pedropathing/tuning/autotune/Procedure.java") to """
                package com.pedropathing.tuning.autotune;
                public abstract class Procedure {
                    public final String name;
                    public final String description;
                    public Procedure(String name, String description) { this.name = name; this.description = description; }
                    public abstract void run();
                }
            """.trimIndent(),
            File(stubsSrc, "com/bylazar/configurables/annotations/Configurable.java") to """
                package com.bylazar.configurables.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Configurable {}
            """.trimIndent(),
            File(stubsSrc, "com/acmerobotics/dashboard/config/Config.java") to """
                package com.acmerobotics.dashboard.config;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Config { String value() default ""; }
            """.trimIndent(),
        ).map { (f, text) -> f.parentFile.mkdirs(); f.writeText(text); f }

        val stubsOut = File(tmp, "pedro-reach-stubs/classes")
        val tmpSpec = ProjectSpec(
            rootProjectDir = tmp.absolutePath,
            projectDir = tmp.absolutePath,
            kotlinClassesDir = "",
            javaClassesDir = "",
            dexCacheDir = "",
            payloadDir = "",
        )
        assertTrue(javaCompiler.compile(stubFiles, stubsOut, emptyList(), tmpSpec).success)

        val teamCode = File(tmp, "TeamCode")
        val srcRoot = File(teamCode, "src/main/java")
        val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }
        val pedroDir = File(pkgDir, "pedro").apply { mkdirs() }

        val constantsFile = File(pedroDir, "Constants.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode.pedro;
                public class Constants {
                    public static double GAIN = 1.0;
                    public static double getGain() { return GAIN; }
                }
                """.trimIndent()
            )
        }
        File(pedroDir, "DriveSpec.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode.pedro;
                public interface DriveSpec {
                    double scale();
                }
                """.trimIndent()
            )
        }
        val driveSpecImplFile = File(pedroDir, "MecanumDriveSpec.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode.pedro;
                public class MecanumDriveSpec implements DriveSpec {
                    @Override public double scale() { return 1.0; }
                }
                """.trimIndent()
            )
        }
        val tunerHelperFile = File(pedroDir, "TunerHelper.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode.pedro;
                public class TunerHelper {
                    private static double lastRunVal = 0.0;
                    public static double compute(DriveSpec spec) {
                        lastRunVal = spec.scale() * Constants.GAIN;
                        return lastRunVal;
                    }
                }
                """.trimIndent()
            )
        }
        val mecanumProcFile = File(pedroDir, "MecanumTuner.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode.pedro;
                import com.pedropathing.tuning.autotune.Procedure;
                public class MecanumTuner extends Procedure {
                    public MecanumTuner() { super("Mecanum", "v1"); }
                    @Override public void run() { TunerHelper.compute(new MecanumDriveSpec()); }
                }
                """.trimIndent()
            )
        }
        val tuningFile = File(pedroDir, "Tuning.java").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode.pedro;
                import com.pedropathing.tuning.autotune.Procedure;
                import com.pedropathing.tuning.autotune.Tuner;
                public class Tuning {
                    @Tuner
                    public static Procedure mecanum() { return new MecanumTuner(); }
                }
                """.trimIndent()
            )
        }
        val teleOpFile = File(pkgDir, "TestTele.kt").apply {
            writeText(
                """
                package org.firstinspires.ftc.teamcode
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp
                import org.firstinspires.ftc.teamcode.pedro.Constants
                @TeleOp(name = "Test Tele")
                class TestTele {
                    fun label(): String = "v1-" + Constants.getGain()
                }
                """.trimIndent()
            )
        }

        val specFile = writeSpec(teamCode, stubsOut, listOf(srcRoot), listOf(srcRoot))
        val transport = FakeHubTransport()
        val session = WarmProjectSession(specFile, kotlinCompiler, javaCompiler, dexEngine, transport)

        // 1. Initial full deploy -> pedroTunerUnchanged must be false
        val r1 = session.deploy(DeployRequestOptions())
        assertTrue(r1.ok, r1.errorDetails)
        assertFalse(r1.isDelta)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged)

        // 2. Edit unrelated TestTele.kt -> delta deploy MUST set pedroTunerUnchanged=true
        //    (even though TestTele reads Constants.getGain() and TunerHelper has private Pedro-only PUTSTATIC!)
        teleOpFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            import org.firstinspires.ftc.teamcode.pedro.Constants
            @TeleOp(name = "Test Tele")
            class TestTele {
                fun label(): String = "v2-" + Constants.getGain()
            }
            """.trimIndent()
        )
        val rTele = session.deploy(DeployRequestOptions())
        assertTrue(rTele.ok, rTele.errorDetails)
        assertTrue(rTele.isDelta)
        assertTrue(
            transport.received.last().manifest.pedroTunerUnchanged,
            "Pure TeleOp edit with zero Pedro-reachable changes must set pedroTunerUnchanged=true",
        )

        // 3. Edit TestTele.kt with --force -> MUST set pedroTunerUnchanged=false
        teleOpFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            import org.firstinspires.ftc.teamcode.pedro.Constants
            @TeleOp(name = "Test Tele")
            class TestTele {
                fun label(): String = "v3-" + Constants.getGain()
            }
            """.trimIndent()
        )
        val rForce = session.deploy(DeployRequestOptions(forceReload = true))
        assertTrue(rForce.ok, rForce.errorDetails)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged, "--force must not skip Pedro")

        // 4. Edit Constants.java (referenced transitively by Tuning -> MecanumTuner -> TunerHelper -> Constants) -> MUST refresh!
        constantsFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            public class Constants {
                public static double GAIN = 2.5;
                public static double getGain() { return GAIN; }
            }
            """.trimIndent()
        )
        val rConst = session.deploy(DeployRequestOptions())
        assertTrue(rConst.ok, rConst.errorDetails)
        assertTrue(rConst.isDelta)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged, "Constants edit must refresh Pedro")

        // 5. Edit MecanumTuner.java -> MUST refresh!
        mecanumProcFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            import com.pedropathing.tuning.autotune.Procedure;
            public class MecanumTuner extends Procedure {
                public MecanumTuner() { super("Mecanum", "v2"); }
                @Override public void run() { TunerHelper.compute(new MecanumDriveSpec()); }
            }
            """.trimIndent()
        )
        val rProc = session.deploy(DeployRequestOptions())
        assertTrue(rProc.ok, rProc.errorDetails)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged, "Procedure edit must refresh Pedro")

        // 6. Edit transitive helper TunerHelper.java -> MUST refresh!
        tunerHelperFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            public class TunerHelper {
                private static double lastRunVal = 0.0;
                public static double compute(DriveSpec spec) {
                    lastRunVal = spec.scale() * Constants.GAIN * 2.0;
                    return lastRunVal;
                }
            }
            """.trimIndent()
        )
        val rHelper = session.deploy(DeployRequestOptions())
        assertTrue(rHelper.ok, rHelper.errorDetails)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged, "Transitive helper edit must refresh Pedro")

        // 7. Edit MecanumDriveSpec.java (subtype of DriveSpec interface used by TunerHelper) -> MUST refresh!
        driveSpecImplFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            public class MecanumDriveSpec implements DriveSpec {
                @Override public double scale() { return 3.0; }
            }
            """.trimIndent()
        )
        val rSub = session.deploy(DeployRequestOptions())
        assertTrue(rSub.ok, rSub.errorDetails)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged, "Subtype edit must refresh Pedro")

        // 8. Edit Tuning.java itself -> MUST refresh!
        tuningFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            import com.pedropathing.tuning.autotune.Procedure;
            import com.pedropathing.tuning.autotune.Tuner;
            public class Tuning {
                @Tuner(name = "Mecanum Renamed")
                public static Procedure mecanum() { return new MecanumTuner(); }
            }
            """.trimIndent()
        )
        val rTuning = session.deploy(DeployRequestOptions())
        assertTrue(rTuning.ok, rTuning.errorDetails)
        assertFalse(transport.received.last().manifest.pedroTunerUnchanged, "@Tuner class edit must refresh Pedro")

        // 9. Add dynamic Class.forName in TunerHelper -> even pure TeleOp edit MUST refresh (fail-safe)!
        tunerHelperFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            public class TunerHelper {
                public static double compute(DriveSpec spec) {
                    try { Class.forName("org.firstinspires.ftc.teamcode.TestTele"); } catch (Exception ignored) {}
                    return spec.scale() * Constants.GAIN;
                }
            }
            """.trimIndent()
        )
        assertTrue(session.deploy(DeployRequestOptions()).ok)
        teleOpFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            import org.firstinspires.ftc.teamcode.pedro.Constants
            @TeleOp(name = "Test Tele")
            class TestTele {
                fun label(): String = "v4-" + Constants.getGain()
            }
            """.trimIndent()
        )
        val rAfterDyn = session.deploy(DeployRequestOptions())
        assertTrue(rAfterDyn.ok, rAfterDyn.errorDetails)
        assertFalse(
            transport.received.last().manifest.pedroTunerUnchanged,
            "Dynamic Class.forName inside Pedro closure must conservatively force Pedro refresh",
        )

        // Restore clean TunerHelper and add @Configurable to Constants -> pure TeleOp edit MUST refresh!
        tunerHelperFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            public class TunerHelper {
                public static double compute(DriveSpec spec) { return spec.scale() * Constants.GAIN; }
            }
            """.trimIndent()
        )
        constantsFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            import com.bylazar.configurables.annotations.Configurable;
            @Configurable
            public class Constants {
                public static double GAIN = 2.5;
                public static double getGain() { return GAIN; }
            }
            """.trimIndent()
        )
        assertTrue(session.deploy(DeployRequestOptions()).ok)
        teleOpFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            import org.firstinspires.ftc.teamcode.pedro.Constants
            @TeleOp(name = "Test Tele")
            class TestTele {
                fun label(): String = "v5-" + Constants.getGain()
            }
            """.trimIndent()
        )
        val rAfterPanels = session.deploy(DeployRequestOptions())
        assertTrue(rAfterPanels.ok, rAfterPanels.errorDetails)
        assertFalse(
            transport.received.last().manifest.pedroTunerUnchanged,
            "@Configurable on Pedro-reachable Constants must force Pedro refresh so live dashboard edits stay synchronized",
        )

        // Remove @Configurable, instead have TestTele mutate Constants.GAIN via PUTSTATIC -> MUST refresh!
        constantsFile.writeText(
            """
            package org.firstinspires.ftc.teamcode.pedro;
            public class Constants {
                public static double GAIN = 2.5;
                public static double getGain() { return GAIN; }
            }
            """.trimIndent()
        )
        teleOpFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            import org.firstinspires.ftc.teamcode.pedro.Constants
            @TeleOp(name = "Test Tele")
            class TestTele {
                fun label(): String { Constants.GAIN = 9.0; return "v6" }
            }
            """.trimIndent()
        )
        assertTrue(session.deploy(DeployRequestOptions()).ok)
        teleOpFile.writeText(
            """
            package org.firstinspires.ftc.teamcode
            import com.qualcomm.robotcore.eventloop.opmode.TeleOp
            import org.firstinspires.ftc.teamcode.pedro.Constants
            @TeleOp(name = "Test Tele")
            class TestTele {
                fun label(): String { Constants.GAIN = 10.0; return "v7" }
            }
            """.trimIndent()
        )
        val rAfterSharedStaticWrite = session.deploy(DeployRequestOptions())
        assertTrue(rAfterSharedStaticWrite.ok, rAfterSharedStaticWrite.errorDetails)
        assertFalse(
            transport.received.last().manifest.pedroTunerUnchanged,
            "Non-Pedro class mutating a Pedro-reachable static field must force Pedro refresh",
        )
    }
}
