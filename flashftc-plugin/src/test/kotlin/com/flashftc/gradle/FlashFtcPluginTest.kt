package com.flashftc.gradle

import com.flashftc.protocol.FlashManifest
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

class FlashFtcPluginTest {
    @Test
    fun `isFlashOnlyInvocation matches only pure FlashFTC task invocations`() {
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:flashDeploy")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf("flashDex")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:flashLoad")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf("flashStatus", "flashClear")))

        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(emptyList()))
        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:installDebug")))
        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:assembleDebug")))
        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:assembleDebug", ":TeamCode:flashDeploy")))
    }

    @Test
    fun `parseCompressOption handles auto, explicit booleans, and rejects invalid values`() {
        assertNull(parseCompressOption(null))
        assertNull(parseCompressOption(""))
        assertNull(parseCompressOption("AUTO"))
        assertNull(parseCompressOption(" auto "))

        assertEquals(true, parseCompressOption("true"))
        assertEquals(true, parseCompressOption("TRUE"))
        assertEquals(true, parseCompressOption("gzip"))
        assertEquals(true, parseCompressOption("on"))

        assertEquals(false, parseCompressOption("false"))
        assertEquals(false, parseCompressOption("FALSE"))
        assertEquals(false, parseCompressOption("raw"))
        assertEquals(false, parseCompressOption("none"))

        assertThrows(IllegalArgumentException::class.java) {
            parseCompressOption("lz4")
        }
    }

    @Test
    fun `MapProperty put after set overrides key cleanly for APP_BUILD_TIME stabilization`() {
        val project = ProjectBuilder.builder().build()
        val sourceProp = project.objects.mapProperty(String::class.java, String::class.java)
        sourceProp.put("APP_BUILD_TIME", "\"2026-12-15T03:00:00.000+0000\"")
        sourceProp.put("OTHER_FIELD", "\"keep-me\"")

        val targetProp = project.objects.mapProperty(String::class.java, String::class.java)
        targetProp.set(sourceProp)
        targetProp.put("APP_BUILD_TIME", FlashFtcPlugin.STABLE_APP_BUILD_TIME_LITERAL)

        val resolved = targetProp.get()
        assertEquals(FlashFtcPlugin.STABLE_APP_BUILD_TIME_LITERAL, resolved["APP_BUILD_TIME"])
        assertEquals("\"keep-me\"", resolved["OTHER_FIELD"])
    }

    @Test
    fun `all FlashFTC tasks are Gradle Configuration Cache compatible and emit pre-indexed manifest`(@TempDir projectDir: File) {
        assumeTrue(DexCompiler.findD8Binary(null) != null, "Android SDK d8 CLI not installed")

        val classesDir = File(projectDir, "TeamCode/prebuilt-classes").apply { mkdirs() }
        emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/DemoTeleOp",
            classAnnotations = listOf("Lcom/qualcomm/robotcore/eventloop/opmode/TeleOp;"),
            intConst = 1,
        )
        emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/DemoDisabledOp",
            classAnnotations = listOf(
                "Lcom/qualcomm/robotcore/eventloop/opmode/Autonomous;",
                "Lcom/qualcomm/robotcore/eventloop/opmode/Disabled;",
            ),
            intConst = 2,
        )
        emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/Helper",
            intConst = 3,
        )

        File(projectDir, "settings.gradle.kts").writeText(
            """
            rootProject.name = "flash-cc-test"
            include(":FtcRobotController", ":TeamCode")
            """.trimIndent()
        )
        File(projectDir, "FtcRobotController/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(
                """
                tasks.register("generateDebugBuildConfig") {
                    doLast { }
                }
                """.trimIndent()
            )
        }
        File(projectDir, "TeamCode/build.gradle.kts").writeText(
            """
            plugins {
                id("com.flashftc")
            }

            flashFtc {
                hotReloadPackages.set(listOf("org.firstinspires.ftc.teamcode"))
                compressPayload.set("AUTO")
                incrementalDex.set(true)
            }

            tasks.named<com.flashftc.gradle.FlashDexTask>("flashDex") {
                classDirectories.from(layout.projectDirectory.dir("prebuilt-classes"))
            }
            """.trimIndent()
        )

        // 1. First run stores Configuration Cache and runs flashDex
        val run1 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", "--configuration-cache", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, run1.task(":TeamCode:flashDex")?.outcome)
        assertTrue(
            run1.output.contains("Configuration cache entry stored"),
            "Expected CC entry stored, got:\n${run1.output}",
        )

        val manifestFile = File(projectDir, "TeamCode/build/intermediates/flashftc/manifest.json")
        val dexFile = File(projectDir, "TeamCode/build/intermediates/flashftc/payload.dex")
        val cacheIndex = File(projectDir, "TeamCode/build/intermediates/flashftc/dex-cache/index.tsv")
        assertTrue(manifestFile.isFile)
        assertTrue(dexFile.isFile)
        assertTrue(cacheIndex.isFile)

        val manifest1 = FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
        assertTrue(manifest1.preIndexed)
        assertEquals(3, manifest1.classCount)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.DemoTeleOp"), manifest1.opModeClasses)

        // 2. Second run reuses Configuration Cache and flashDex is UP-TO-DATE
        val run2 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", "--configuration-cache", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":TeamCode:flashDex")?.outcome)
        assertTrue(
            run2.output.contains("Reusing configuration cache"),
            "Expected CC reused, got:\n${run2.output}",
        )

        // 3. Edit 1 class -> reuses Configuration Cache and runs incremental 1/3 compile
        emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/DemoTeleOp",
            classAnnotations = listOf("Lcom/qualcomm/robotcore/eventloop/opmode/TeleOp;"),
            intConst = 42,
        )
        val run3 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", "--configuration-cache", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, run3.task(":TeamCode:flashDex")?.outcome)
        assertTrue(
            run3.output.contains("Reusing configuration cache"),
            "Expected CC reused after 1-class edit, got:\n${run3.output}",
        )
        assertTrue(
            run3.output.contains("compiled=1/3"),
            "Expected incremental compiled=1/3 in output, got:\n${run3.output}",
        )

        // 4. Dry-run all 5 tasks with --configuration-cache to prove every task serializes cleanly
        val dryRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(
                ":TeamCode:flashDeploy",
                ":TeamCode:flashStatus",
                ":TeamCode:flashConnectWifi",
                ":TeamCode:flashClear",
                "-m",
                "--configuration-cache",
                "--stacktrace",
            )
            .build()
        assertFalse(dryRun.output.contains("Configuration cache problems found"))
    }

    private fun emitClass(
        root: File,
        internalName: String,
        classAnnotations: List<String> = emptyList(),
        intConst: Int = 1,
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
}
