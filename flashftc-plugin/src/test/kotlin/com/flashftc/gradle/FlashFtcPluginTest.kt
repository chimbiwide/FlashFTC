package com.flashftc.gradle

import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.MiniJson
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
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:flashExportSpec")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf("flashDex")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:flashLoad")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf("flashStatus", "flashClear")))
        assertTrue(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:flashInitIde")))

        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(emptyList()))
        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:installDebug")))
        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:assembleDebug")))
        assertFalse(FlashFtcPlugin.isFlashOnlyInvocation(listOf(":TeamCode:assembleDebug", ":TeamCode:flashDeploy")))

        assertTrue(FlashFtcPlugin.isDeployInvocation(listOf(":TeamCode:flashDeploy")))
        assertTrue(FlashFtcPlugin.isDeployInvocation(listOf("flashLoad")))
        assertFalse(FlashFtcPlugin.isDeployInvocation(listOf(":TeamCode:flashDex")))
        assertFalse(FlashFtcPlugin.isDeployInvocation(listOf(":TeamCode:flashExportSpec")))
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

        // 4. Seed delta-state.json (simulating deployed baseline) and edit 1 class -> emits delta.dex + delta-manifest.json!
        val payloadDir = File(projectDir, "TeamCode/build/intermediates/flashftc")
        val snap3 = DeltaStateStore.loadBuildSnapshots(payloadDir)!!
        val manifest3 = FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
        DeltaStateStore.saveDeltaState(
            payloadDir,
            DeltaState(
                baseGenId = manifest3.generationId,
                baseSha256 = manifest3.sha256,
                deltaDepth = 0,
                minApi = 24,
                configHash = snap3.configHash,
                baseClassSnapshots = snap3.classes,
            ),
        )
        emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/DemoTeleOp",
            classAnnotations = listOf("Lcom/qualcomm/robotcore/eventloop/opmode/TeleOp;"),
            intConst = 99,
        )
        val run4 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run4.task(":TeamCode:flashDex")?.outcome)
        assertTrue(run4.output.contains("Reusing configuration cache"))

        val deltaDexFile = File(payloadDir, DeltaStateStore.DELTA_DEX_FILE_NAME)
        val deltaManifestFile = File(payloadDir, DeltaStateStore.DELTA_MANIFEST_FILE_NAME)
        assertTrue(deltaDexFile.isFile, "Expected delta.dex to be emitted")
        assertTrue(deltaManifestFile.isFile, "Expected delta-manifest.json to be emitted")
        val deltaManifest = FlashManifest.fromJson(deltaManifestFile.readText(Charsets.UTF_8))
        assertTrue(deltaManifest.isDelta)
        assertEquals(manifest3.generationId, deltaManifest.deltaBaseGenerationId)
        assertEquals(manifest3.sha256, deltaManifest.deltaBaseSha256)
        assertEquals(1, deltaManifest.deltaDepth)
        assertEquals(1, deltaManifest.deltaClassCount)
        assertEquals(3, deltaManifest.classCount)
        assertEquals(listOf("org.firstinspires.ftc.teamcode.DemoTeleOp"), deltaManifest.opModeClasses)

        // 5. Delete Helper class -> delta.dex must be deleted and full payload emitted
        File(classesDir, "org/firstinspires/ftc/teamcode/Helper.class").delete()
        val run5 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run5.task(":TeamCode:flashDex")?.outcome)
        assertFalse(deltaDexFile.exists(), "delta.dex must be removed when a class is deleted")
        assertFalse(deltaManifestFile.exists())

        // 6. Dry-run all 7 tasks with --configuration-cache to prove every task serializes cleanly
        val dryRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(
                ":TeamCode:flashExportSpec",
                ":TeamCode:flashDeploy",
                ":TeamCode:flashStatus",
                ":TeamCode:flashConnectWifi",
                ":TeamCode:flashClear",
                ":TeamCode:flashLoad",
                ":TeamCode:flashInitIde",
                "-m",
                "--configuration-cache",
                "--stacktrace",
            )
            .build()
        assertFalse(dryRun.output.contains("Configuration cache problems found"))
    }

    @Test
    fun `flashExportSpec and flashDex work seamlessly on pure-Java projects with Gradle Configuration Cache`(@TempDir projectDir: File) {
        assumeTrue(DexCompiler.findD8Binary(null) != null, "Android SDK d8 CLI not installed")

        val javaSrcDir = File(projectDir, "TeamCode/src/main/java/org/firstinspires/ftc/teamcode").apply { mkdirs() }
        File(javaSrcDir, "PureJavaOp.java").writeText(
            """
            package org.firstinspires.ftc.teamcode;

            public class PureJavaOp {
                public static int value() {
                    return 123;
                }
            }
            """.trimIndent()
        )
        val existingDepJar = File(projectDir, "TeamCode/libs/dummy-dep.jar").apply {
            parentFile.mkdirs()
            java.util.zip.ZipOutputStream(outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
                zos.write("Manifest-Version: 1.0\n".toByteArray())
                zos.closeEntry()
            }
        }
        val missingDepJar = File(projectDir, "TeamCode/libs/non-existent.jar")

        File(projectDir, "settings.gradle.kts").writeText(
            """
            rootProject.name = "pure-java-ftc"
            include(":TeamCode")
            """.trimIndent()
        )
        File(projectDir, "TeamCode/build.gradle.kts").writeText(
            """
            plugins {
                java
                id("com.flashftc")
            }

            java {
                sourceCompatibility = JavaVersion.VERSION_1_8
                targetCompatibility = JavaVersion.VERSION_1_8
            }

            dependencies {
                implementation(files("libs/dummy-dep.jar", "libs/non-existent.jar"))
            }

            flashFtc {
                hotReloadPackages.set(listOf("org.firstinspires.ftc.teamcode"))
                pinnedClasses.set(listOf("org.firstinspires.ftc.teamcode.PinnedHolder"))
                pinnedPackages.set(listOf("org.firstinspires.ftc.teamcode.hardware"))
                connectionMode.set("USB")
                wifiHost.set("192.168.43.1")
                wifiPort.set(5555)
                serverPort.set(18345)
            }
            """.trimIndent()
        )

        // 1. Export spec on pure-Java project (no Kotlin plugin!) with Configuration Cache
        val run1 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashExportSpec", "--configuration-cache", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, run1.task(":TeamCode:flashExportSpec")?.outcome)
        assertTrue(run1.output.contains("Configuration cache entry stored"))

        val specFile = File(projectDir, "TeamCode/build/intermediates/flashftc/project-spec.json")
        assertTrue(specFile.isFile, "Expected project-spec.json to be written")

        val spec = MiniJson.parseObject(specFile.readText(Charsets.UTF_8))
        assertEquals(1L, spec["schemaVersion"])
        assertEquals(File(projectDir, "TeamCode").canonicalPath, File(spec["projectDir"] as String).canonicalPath)
        assertEquals(projectDir.canonicalPath, File(spec["rootProjectDir"] as String).canonicalPath)
        assertEquals(":TeamCode", spec["modulePath"])
        assertEquals("debug", spec["variant"])
        assertEquals(24L, spec["minApi"])

        // Pure-Java assertions: Kotlin source dirs and classes dir MUST be empty!
        @Suppress("UNCHECKED_CAST")
        val ktSrcDirs = spec["kotlinSourceDirs"] as List<String>
        @Suppress("UNCHECKED_CAST")
        val javaSrcDirs = spec["javaSourceDirs"] as List<String>
        assertTrue(ktSrcDirs.isEmpty(), "Pure-Java project must have empty kotlinSourceDirs, got: $ktSrcDirs")
        assertEquals(1, javaSrcDirs.size)
        assertEquals(File(projectDir, "TeamCode/src/main/java").canonicalPath, File(javaSrcDirs[0]).canonicalPath)
        assertEquals("", spec["kotlinClassesDir"])
        assertEquals("", spec["kotlinVersion"])
        assertTrue((spec["javaClassesDir"] as String).isNotBlank())
        assertTrue((spec["dexCacheDir"] as String).endsWith("intermediates/flashftc/dex-cache"))
        assertTrue((spec["payloadDir"] as String).endsWith("intermediates/flashftc"))
        assertEquals("1.8", spec["javaSourceCompatibility"])
        assertEquals("1.8", spec["javaTargetCompatibility"])
        assertEquals("1.8", spec["jvmTarget"])

        @Suppress("UNCHECKED_CAST")
        val cp = spec["compileClasspath"] as List<String>
        assertTrue(cp.any { File(it).canonicalPath == existingDepJar.canonicalPath }, "Expected dummy-dep.jar in classpath: $cp")
        assertFalse(cp.any { it.endsWith(missingDepJar.name) }, "Non-existent classpath entries must be excluded: $cp")

        val d8Jar = spec["d8Jar"] as String
        assertTrue(d8Jar.isNotBlank() && File(d8Jar).isFile, "Expected valid d8Jar path, got: '$d8Jar'")

        assertEquals(listOf("org.firstinspires.ftc.teamcode"), spec["hotReloadPackages"])
        assertEquals(listOf("org.firstinspires.ftc.teamcode.PinnedHolder"), spec["pinnedClasses"])
        assertEquals(listOf("org.firstinspires.ftc.teamcode.hardware"), spec["pinnedPackages"])
        assertEquals("USB", spec["connectionMode"])
        assertEquals("", spec["serial"])
        assertEquals("192.168.43.1", spec["wifiHost"])
        assertEquals(5555L, spec["wifiPort"])
        assertEquals(true, spec["autoConnectWifi"])
        assertEquals(true, spec["preferUsb"])
        assertEquals(18345L, spec["serverPort"])
        assertEquals("", spec["adbPath"])
        assertEquals("AUTO", spec["compressPayload"])
        assertEquals(false, spec["forceStopActiveOpMode"])
        assertEquals(true, spec["autoLaunchRobotController"])

        // 2. Second run reuses Configuration Cache and is UP-TO-DATE!
        val run2 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashExportSpec", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":TeamCode:flashExportSpec")?.outcome)
        assertTrue(run2.output.contains("Reusing configuration cache"))

        // 3. flashDex compiles pure-Java classes cleanly via javac -> D8 with Configuration Cache!
        val runDex = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, runDex.task(":TeamCode:flashDex")?.outcome)
        val manifest = FlashManifest.fromJson(
            File(projectDir, "TeamCode/build/intermediates/flashftc/manifest.json").readText(Charsets.UTF_8)
        )
        assertTrue(manifest.preIndexed)
        assertEquals(1, manifest.classCount)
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
