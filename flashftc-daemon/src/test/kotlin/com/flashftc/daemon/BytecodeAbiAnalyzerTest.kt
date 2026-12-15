package com.flashftc.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BytecodeAbiAnalyzerTest {
    private val kotlinCompiler = WarmKotlinCompiler()
    private val javaCompiler = WarmJavaCompiler()

    private fun testSpec(root: File): ProjectSpec = ProjectSpec(
        rootProjectDir = root.absolutePath,
        projectDir = root.absolutePath,
        kotlinClassesDir = File(root, "kt-classes").absolutePath,
        javaClassesDir = File(root, "java-classes").absolutePath,
        dexCacheDir = File(root, "dex-cache").absolutePath,
        payloadDir = File(root, "payload").absolutePath,
        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
        jvmTarget = "1.8",
    )

    @Test
    fun `kotlin body-only edit preserves ABI hash while const val and inline fun trigger soundness guards`(
        @TempDir tmp: File,
    ) {
        val spec = testSpec(tmp)
        val srcV1 = File(tmp, "v1/Sample.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode

                object Constants {
                    const val SPEED: Int = 10
                }

                class OpSample {
                    fun compute(x: Int): Int {
                        val offset = 1
                        return x + offset
                    }

                    private inline fun localHelper(x: Int): Int = x * 2
                }

                object InlineTools {
                    inline fun scale(x: Int): Int = x * 3
                }
                """.trimIndent()
            )
        }
        val outV1 = File(tmp, "out1")
        val res1 = kotlinCompiler.compile(listOf(srcV1), outV1, emptyList(), spec = spec)
        assertTrue(res1.success, res1.formattedErrors())

        val opV1 = BytecodeAbiAnalyzer.analyzeClassFile(File(outV1, "org/firstinspires/ftc/teamcode/OpSample.class"))
        val constV1 = BytecodeAbiAnalyzer.analyzeClassFile(File(outV1, "org/firstinspires/ftc/teamcode/Constants.class"))
        val inlineV1 = BytecodeAbiAnalyzer.analyzeClassFile(File(outV1, "org/firstinspires/ftc/teamcode/InlineTools.class"))
        assertNotNull(opV1)
        assertNotNull(constV1)
        assertNotNull(inlineV1)
        assertEquals("Sample.kt", opV1!!.sourceFile)
        assertFalse(opV1.hasNonPrivateInline, "Private inline fun should not flag external inline")
        assertTrue(inlineV1!!.hasNonPrivateInline, "Public inline fun must be detected via @kotlin.Metadata")

        // Edit 1: Body-only change in OpSample.compute()
        val srcV2 = File(tmp, "v2/Sample.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode

                object Constants {
                    const val SPEED: Int = 10
                }

                class OpSample {
                    fun compute(x: Int): Int {
                        val offset = 42
                        return x + offset
                    }

                    private inline fun localHelper(x: Int): Int = x * 5
                }

                object InlineTools {
                    inline fun scale(x: Int): Int = x * 3
                }
                """.trimIndent()
            )
        }
        val outV2 = File(tmp, "out2")
        val res2 = kotlinCompiler.compile(listOf(srcV2), outV2, emptyList(), spec = spec)
        assertTrue(res2.success, res2.formattedErrors())

        val opV2 = BytecodeAbiAnalyzer.analyzeClassFile(File(outV2, "org/firstinspires/ftc/teamcode/OpSample.class"))!!
        assertNotEquals(opV1.contentSha256, opV2.contentSha256, "Bytecode content must differ after body edit")
        assertEquals(opV1.abiHash, opV2.abiHash, "Body-only edit must preserve ABI hash")

        // Edit 2: Change const val SPEED -> 99 and change nullability Int -> Int?
        val srcV3 = File(tmp, "v3/Sample.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode

                object Constants {
                    const val SPEED: Int = 99
                }

                class OpSample {
                    fun compute(x: Int?): Int {
                        return (x ?: 0) + 42
                    }
                }
                """.trimIndent()
            )
        }
        val outV3 = File(tmp, "out3")
        val res3 = kotlinCompiler.compile(listOf(srcV3), outV3, emptyList(), spec = spec)
        assertTrue(res3.success, res3.formattedErrors())

        val constV3 = BytecodeAbiAnalyzer.analyzeClassFile(File(outV3, "org/firstinspires/ftc/teamcode/Constants.class"))!!
        val opV3 = BytecodeAbiAnalyzer.analyzeClassFile(File(outV3, "org/firstinspires/ftc/teamcode/OpSample.class"))!!
        assertNotEquals(constV1!!.abiHash, constV3.abiHash, "const val change must change ABI hash")
        assertNotEquals(opV1.abiHash, opV3.abiHash, "Nullability/signature change must change ABI hash")
    }

    @Test
    fun `java static final constant change alters ABI hash while body edit preserves it`(
        @TempDir tmp: File,
    ) {
        val spec = testSpec(tmp)
        val javaV1 = File(tmp, "j1/org/firstinspires/ftc/teamcode/Tuning.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                public class Tuning {
                    public static final int GAIN = 10;
                    public int calc(int x) { return x + 1; }
                }
                """.trimIndent()
            )
        }
        val out1 = File(tmp, "jout1")
        assertTrue(javaCompiler.compile(listOf(javaV1), out1, emptyList(), spec).success)
        val cls1 = BytecodeAbiAnalyzer.analyzeClassFile(File(out1, "org/firstinspires/ftc/teamcode/Tuning.class"))!!

        val javaV2 = File(tmp, "j2/org/firstinspires/ftc/teamcode/Tuning.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                public class Tuning {
                    public static final int GAIN = 10;
                    public int calc(int x) { return x + 55; }
                }
                """.trimIndent()
            )
        }
        val out2 = File(tmp, "jout2")
        assertTrue(javaCompiler.compile(listOf(javaV2), out2, emptyList(), spec).success)
        val cls2 = BytecodeAbiAnalyzer.analyzeClassFile(File(out2, "org/firstinspires/ftc/teamcode/Tuning.class"))!!
        assertNotEquals(cls1.contentSha256, cls2.contentSha256)
        assertEquals(cls1.abiHash, cls2.abiHash, "Java method body edit must preserve ABI hash")

        val javaV3 = File(tmp, "j3/org/firstinspires/ftc/teamcode/Tuning.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                public class Tuning {
                    public static final int GAIN = 999;
                    public int calc(int x) { return x + 55; }
                }
                """.trimIndent()
            )
        }
        val out3 = File(tmp, "jout3")
        assertTrue(javaCompiler.compile(listOf(javaV3), out3, emptyList(), spec).success)
        val cls3 = BytecodeAbiAnalyzer.analyzeClassFile(File(out3, "org/firstinspires/ftc/teamcode/Tuning.class"))!!
        assertNotEquals(cls1.abiHash, cls3.abiHash, "Java public static final constant change must alter ABI hash")
    }

    @Test
    fun `filterAndIndex pre-indexes TeleOp and propagates Pinned subclasses`(@TempDir tmp: File) {
        val spec = testSpec(tmp)
        val stubsDir = File(tmp, "stubs")
        val teleOpStub = File(stubsDir, "com/qualcomm/robotcore/eventloop/opmode/TeleOp.java").apply {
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
        val disabledStub = File(stubsDir, "com/qualcomm/robotcore/eventloop/opmode/Disabled.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.qualcomm.robotcore.eventloop.opmode;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface Disabled {}
                """.trimIndent()
            )
        }
        val stubClasses = File(tmp, "stub-classes")
        assertTrue(javaCompiler.compile(listOf(teleOpStub, disabledStub), stubClasses, emptyList(), spec).success)

        // Include flashftc-annotations on classpath so @Pinned and @HotReloadExclude resolve
        val annotationsJar = File(com.flashftc.annotations.Pinned::class.java.protectionDomain.codeSource.location.toURI())
        val cp = listOf(stubClasses, annotationsJar)

        val src = File(tmp, "team/Ops.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode

                import com.flashftc.annotations.HotReloadExclude
                import com.flashftc.annotations.Pinned
                import com.qualcomm.robotcore.eventloop.opmode.Disabled
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp

                @TeleOp(name = "Active Drive")
                class ActiveDrive

                @TeleOp(name = "Disabled Drive")
                @Disabled
                class DisabledDrive

                @Pinned(includeSubclasses = true)
                open class PinnedBase

                class PinnedChild : PinnedBase()

                @HotReloadExclude
                class ExcludedHelper

                class BuildConfig
                """.trimIndent()
            )
        }
        val out = File(tmp, "team-out")
        val res = kotlinCompiler.compile(listOf(src), out, cp, spec = spec)
        assertTrue(res.success, res.formattedErrors())

        val analyzed = out.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".class") }
            .mapNotNull { BytecodeAbiAnalyzer.analyzeClassFile(it) }
            .toList()

        val filtered = BytecodeAbiAnalyzer.filterAndIndex(
            allClasses = analyzed,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            configuredPinnedClasses = emptySet(),
            configuredPinnedPackages = emptyList(),
        )

        val includedNames = filtered.includedClasses.map { it.binaryName }.toSet()
        assertTrue("org.firstinspires.ftc.teamcode.ActiveDrive" in includedNames)
        assertTrue("org.firstinspires.ftc.teamcode.DisabledDrive" in includedNames)
        assertFalse("org.firstinspires.ftc.teamcode.PinnedBase" in includedNames)
        assertFalse("org.firstinspires.ftc.teamcode.PinnedChild" in includedNames)
        assertFalse("org.firstinspires.ftc.teamcode.ExcludedHelper" in includedNames)
        assertFalse("org.firstinspires.ftc.teamcode.BuildConfig" in includedNames)

        assertEquals(listOf("org.firstinspires.ftc.teamcode.ActiveDrive"), filtered.opModeClasses)
        assertTrue("org.firstinspires.ftc.teamcode.PinnedBase" in filtered.pinnedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.PinnedChild" in filtered.pinnedClassNames)
    }

    @Test
    fun `pre-indexes Panels, Pedro, and FTC Dashboard annotations and preserves ABI on non-final static field edits`(
        @TempDir tmp: File,
    ) {
        val spec = testSpec(tmp)
        val stubsDir = File(tmp, "dash-stubs")
        val stubSources = listOf(
            File(stubsDir, "com/bylazar/configurables/annotations/Configurable.java") to """
                package com.bylazar.configurables.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Configurable {}
            """.trimIndent(),
            File(stubsDir, "com/bylazar/configurables/annotations/IgnoreConfigurable.java") to """
                package com.bylazar.configurables.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target({ElementType.TYPE, ElementType.FIELD})
                public @interface IgnoreConfigurable {}
            """.trimIndent(),
            File(stubsDir, "com/pedropathing/tuning/autotune/Tuner.java") to """
                package com.pedropathing.tuning.autotune;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.METHOD)
                public @interface Tuner { String name() default ""; }
            """.trimIndent(),
            File(stubsDir, "com/acmerobotics/dashboard/config/Config.java") to """
                package com.acmerobotics.dashboard.config;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Config { String value() default ""; }
            """.trimIndent(),
            File(stubsDir, "com/qualcomm/robotcore/eventloop/opmode/Disabled.java") to """
                package com.qualcomm.robotcore.eventloop.opmode;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface Disabled {}
            """.trimIndent(),
            File(stubsDir, "com/qualcomm/robotcore/eventloop/opmode/TeleOp.java") to """
                package com.qualcomm.robotcore.eventloop.opmode;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface TeleOp { String name() default ""; }
            """.trimIndent(),
        ).map { (file, text) ->
            file.parentFile.mkdirs()
            file.writeText(text)
            file
        }

        val stubClasses = File(tmp, "dash-stub-classes")
        assertTrue(javaCompiler.compile(stubSources, stubClasses, emptyList(), spec).success)
        val annotationsJar = File(com.flashftc.annotations.Pinned::class.java.protectionDomain.codeSource.location.toURI())
        val cp = listOf(stubClasses, annotationsJar)

        // 1. Java classes: @Config (non-final static field), @Config+@Disabled, @Tuner
        val javaV1 = listOf(
            File(tmp, "j1/org/firstinspires/ftc/teamcode/PidConfig.java") to """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                @Config
                public class PidConfig {
                    public static double kP = 1.0;
                    public static final double MAX_POWER = 0.8;
                }
            """.trimIndent(),
            File(tmp, "j1/org/firstinspires/ftc/teamcode/DisabledConfig.java") to """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                import com.qualcomm.robotcore.eventloop.opmode.Disabled;
                @Config
                @Disabled
                public class DisabledConfig {
                    public static double x = 1.0;
                }
            """.trimIndent(),
            File(tmp, "j1/org/firstinspires/ftc/teamcode/PedroTuning.java") to """
                package org.firstinspires.ftc.teamcode;
                import com.pedropathing.tuning.autotune.Tuner;
                public class PedroTuning {
                    @Tuner(name = "Drive")
                    public static Object drive() { return null; }
                }
            """.trimIndent(),
        ).map { (f, t) -> f.parentFile.mkdirs(); f.writeText(t); f }

        val javaOut1 = File(tmp, "jout1")
        assertTrue(javaCompiler.compile(javaV1, javaOut1, cp, spec).success)

        // 2. Kotlin classes: @Configurable object, @Configurable+@IgnoreConfigurable, @Configurable+@Pinned,
        //    @TeleOp+@Config combo, and top-level @Tuner function (*Kt facade)
        val ktSrc1 = File(tmp, "k1/DashClasses.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode

                import com.acmerobotics.dashboard.config.Config
                import com.bylazar.configurables.annotations.Configurable
                import com.bylazar.configurables.annotations.IgnoreConfigurable
                import com.flashftc.annotations.Pinned
                import com.pedropathing.tuning.autotune.Tuner
                import com.qualcomm.robotcore.eventloop.opmode.TeleOp

                @Configurable
                object PanelsTuning {
                    @JvmField var speed: Double = 1.0
                }

                @Configurable
                @IgnoreConfigurable
                object IgnoredPanelsTuning {
                    @JvmField var speed: Double = 2.0
                }

                @Configurable
                @Pinned
                object PinnedPanelsTuning {
                    @JvmField var speed: Double = 3.0
                }

                @TeleOp(name = "Combo")
                @Config("ComboDash")
                class ComboOpMode {
                    companion object {
                        @JvmField var gain: Double = 0.5
                    }
                }

                @Tuner(name = "KtTopLevel")
                fun topLevelTuner(): Any? = null
                """.trimIndent()
            )
        }
        val ktOut1 = File(tmp, "kout1")
        val ktRes1 = kotlinCompiler.compile(listOf(ktSrc1), ktOut1, cp, spec = spec)
        assertTrue(ktRes1.success, ktRes1.formattedErrors())

        val analyzed1 = (javaOut1.walkTopDown() + ktOut1.walkTopDown())
            .filter { it.isFile && it.name.endsWith(".class") }
            .mapNotNull { BytecodeAbiAnalyzer.analyzeClassFile(it) }
            .toList()

        val filtered = BytecodeAbiAnalyzer.filterAndIndex(
            allClasses = analyzed1,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            configuredPinnedClasses = emptySet(),
            configuredPinnedPackages = emptyList(),
        )

        assertEquals(listOf("org.firstinspires.ftc.teamcode.PanelsTuning"), filtered.panelsConfigClasses)
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.DashClassesKt",
                "org.firstinspires.ftc.teamcode.PedroTuning",
            ),
            filtered.pedroTunerClasses,
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.ComboOpMode",
                "org.firstinspires.ftc.teamcode.PidConfig",
            ),
            filtered.ftcDashboardConfigClasses,
        )
        assertEquals(listOf("org.firstinspires.ftc.teamcode.ComboOpMode"), filtered.opModeClasses)

        // 3. Edit non-final Java static double kP (1.0 -> 2.5): contentSha256 changes, abiHash MUST stay identical!
        val pidV1 = BytecodeAbiAnalyzer.analyzeClassFile(File(javaOut1, "org/firstinspires/ftc/teamcode/PidConfig.class"))!!
        val pidSrc2 = File(tmp, "j2/org/firstinspires/ftc/teamcode/PidConfig.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                @Config
                public class PidConfig {
                    public static double kP = 2.5;
                    public static final double MAX_POWER = 0.8;
                }
                """.trimIndent()
            )
        }
        val javaOut2 = File(tmp, "jout2")
        assertTrue(javaCompiler.compile(listOf(pidSrc2), javaOut2, cp, spec).success)
        val pidV2 = BytecodeAbiAnalyzer.analyzeClassFile(File(javaOut2, "org/firstinspires/ftc/teamcode/PidConfig.class"))!!
        assertNotEquals(pidV1.contentSha256, pidV2.contentSha256)
        assertEquals(pidV1.abiHash, pidV2.abiHash, "Non-final @Config static double edit must preserve ABI hash")

        // 4. Edit static final constant MAX_POWER (0.8 -> 0.9): abiHash MUST change so callers widen!
        val pidSrc3 = File(tmp, "j3/org/firstinspires/ftc/teamcode/PidConfig.java").apply {
            parentFile.mkdirs()
            writeText(
                """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                @Config
                public class PidConfig {
                    public static double kP = 2.5;
                    public static final double MAX_POWER = 0.9;
                }
                """.trimIndent()
            )
        }
        val javaOut3 = File(tmp, "jout3")
        assertTrue(javaCompiler.compile(listOf(pidSrc3), javaOut3, cp, spec).success)
        val pidV3 = BytecodeAbiAnalyzer.analyzeClassFile(File(javaOut3, "org/firstinspires/ftc/teamcode/PidConfig.class"))!!
        assertNotEquals(pidV2.abiHash, pidV3.abiHash, "static final constant edit must alter ABI hash")

        // 5. Edit non-const Kotlin @Configurable @JvmField var speed (1.0 -> 3.5): contentSha256 changes, abiHash preserved!
        val panelsV1 = BytecodeAbiAnalyzer.analyzeClassFile(File(ktOut1, "org/firstinspires/ftc/teamcode/PanelsTuning.class"))!!
        val ktSrc2 = File(tmp, "k2/DashClasses.kt").apply {
            parentFile.mkdirs()
            writeText(ktSrc1.readText().replace("var speed: Double = 1.0", "var speed: Double = 3.5"))
        }
        val ktOut2 = File(tmp, "kout2")
        assertTrue(kotlinCompiler.compile(listOf(ktSrc2), ktOut2, cp, spec = spec).success)
        val panelsV2 = BytecodeAbiAnalyzer.analyzeClassFile(File(ktOut2, "org/firstinspires/ftc/teamcode/PanelsTuning.class"))!!
        assertNotEquals(panelsV1.contentSha256, panelsV2.contentSha256)
        assertEquals(panelsV1.abiHash, panelsV2.abiHash, "Non-const @Configurable var edit must preserve ABI hash")
    }
}
