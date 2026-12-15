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
}
