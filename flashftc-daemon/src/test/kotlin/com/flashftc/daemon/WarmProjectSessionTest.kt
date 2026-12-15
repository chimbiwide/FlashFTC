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
        var failNextTransfer: Boolean = false
        var simulateClearBeforeNext: Boolean = false
        var nextDashboardRefreshMs: Long = 0L
        var nextRefreshedDashboards: List<String> = emptyList()

        override fun resolveDevice(config: ConnectionConfig): AdbDevice = device

        override fun getStatus(device: AdbDevice, config: ConnectionConfig): RuntimeStatus {
            return RuntimeStatus(
                hotLoaded = activeGenId != null,
                generationId = activeGenId,
                sha256 = activeSha256,
                loadedOpModes = activeOpModes,
                deltaDepth = activeDeltaDepth,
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
        ): TransportDeployOutcome {
            if (failNextTransfer) {
                failNextTransfer = false
                throw RuntimeException("Simulated USB disconnect")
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

        override fun clear(device: AdbDevice, config: ConnectionConfig): DeployResult {
            activeGenId = null
            activeSha256 = null
            activeDeltaDepth = 0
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
        val transport = FakeHubTransport()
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
        val transport = FakeHubTransport()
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
        val transport = FakeHubTransport()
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
}
