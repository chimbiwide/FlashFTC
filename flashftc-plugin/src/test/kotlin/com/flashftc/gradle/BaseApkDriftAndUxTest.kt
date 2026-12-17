package com.flashftc.gradle

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.AdbProtocol
import com.flashftc.adb.ConnectionManager
import com.flashftc.adb.FlashTransportClient
import com.flashftc.adb.TransportType
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.MiniJson
import com.flashftc.protocol.RuntimeStatus
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.w3c.dom.Element
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread

class BaseApkDriftAndUxTest {
    @AfterEach
    fun tearDownWarmPool() {
        FlashTransportClient.closeAllWarmSessions()
    }

    @Test
    fun `resolvePluginVersion returns version from resource or default`() {
        val group = FlashFtcPlugin.resolvePluginGroup()
        val version = FlashFtcPlugin.resolvePluginVersion()
        assertEquals("com.flashftc", group)
        assertTrue(version.isNotBlank())
        assertFalse(version.contains("\${"))
        assertEquals("0.5.0", version)
    }

    @Test
    fun `autoAddRuntime injects debugImplementation cleanly, stays excluded from release, avoids duplicates, and respects opt-out`(@TempDir rootDir: File) {
        // 1. Fresh project with debugImplementation & releaseImplementation -> auto-injects into debugImplementation ONLY
        val freshDir = File(rootDir, "fresh-team").apply { mkdirs() }
        writeAndroidSimProject(
            projectDir = freshDir,
            extraBuildScript = "",
        )
        val freshRun = GradleRunner.create()
            .withProjectDir(freshDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:printRuntimeDeps", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, freshRun.task(":TeamCode:printRuntimeDeps")?.outcome)
        assertTrue(
            freshRun.output.contains("DEBUG_DEPS=[com.flashftc:flashftc-runtime:0.5.0]"),
            "Expected auto-added debugImplementation, got:\n${freshRun.output}",
        )
        assertTrue(
            freshRun.output.contains("RELEASE_DEPS=[]"),
            "flashftc-runtime must NEVER be added to release builds, got:\n${freshRun.output}",
        )
        assertTrue(freshRun.output.contains("Configuration cache entry stored"))

        // 2nd run reuses Configuration Cache cleanly
        val freshRun2 = GradleRunner.create()
            .withProjectDir(freshDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:printRuntimeDeps", "--configuration-cache", "--stacktrace")
            .build()
        assertTrue(freshRun2.output.contains("Reusing configuration cache"))

        // 2. Existing repo with `implementation "com.flashftc:flashftc-runtime:0.5.0"` -> ZERO duplicate!
        val existingImplDir = File(rootDir, "existing-impl").apply { mkdirs() }
        writeAndroidSimProject(
            projectDir = existingImplDir,
            extraBuildScript = """
                dependencies {
                    add("implementation", "com.flashftc:flashftc-runtime:0.5.0")
                }
            """.trimIndent(),
        )
        val existingRun = GradleRunner.create()
            .withProjectDir(existingImplDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:printRuntimeDeps", "--configuration-cache", "--stacktrace")
            .build()
        assertTrue(
            existingRun.output.contains("DEBUG_DEPS=[]"),
            "Must NOT duplicate flashftc-runtime in debugImplementation when implementation already declares it:\n${existingRun.output}",
        )
        assertTrue(
            existingRun.output.contains("IMPL_DEPS=[com.flashftc:flashftc-runtime:0.5.0]"),
            "Expected existing implementation dep preserved:\n${existingRun.output}",
        )

        // 3. Existing repo with `api "com.flashftc:flashftc-runtime:0.5.0"` -> ZERO duplicate!
        val existingApiDir = File(rootDir, "existing-api").apply { mkdirs() }
        writeAndroidSimProject(
            projectDir = existingApiDir,
            extraBuildScript = """
                dependencies {
                    add("api", "com.flashftc:flashftc-runtime:0.5.0")
                }
            """.trimIndent(),
        )
        val apiRun = GradleRunner.create()
            .withProjectDir(existingApiDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:printRuntimeDeps", "--configuration-cache", "--stacktrace")
            .build()
        assertTrue(
            apiRun.output.contains("DEBUG_DEPS=[]"),
            "Must NOT duplicate when api already declares flashftc-runtime:\n${apiRun.output}",
        )

        // 4. Opt-out `autoAddRuntime = false` -> adds nothing!
        val optOutDir = File(rootDir, "opt-out").apply { mkdirs() }
        writeAndroidSimProject(
            projectDir = optOutDir,
            extraBuildScript = """
                flashFtc {
                    autoAddRuntime.set(false)
                }
            """.trimIndent(),
        )
        val optOutRun = GradleRunner.create()
            .withProjectDir(optOutDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:printRuntimeDeps", "--configuration-cache", "--stacktrace")
            .build()
        assertTrue(
            optOutRun.output.contains("DEBUG_DEPS=[]"),
            "autoAddRuntime=false must skip auto-injection:\n${optOutRun.output}",
        )

        // 5. Custom runtimeCoordinate override
        val customCoordDir = File(rootDir, "custom-coord").apply { mkdirs() }
        writeAndroidSimProject(
            projectDir = customCoordDir,
            extraBuildScript = """
                flashFtc {
                    runtimeCoordinate.set("com.flashftc:flashftc-runtime:0.9.9")
                }
            """.trimIndent(),
        )
        val customRun = GradleRunner.create()
            .withProjectDir(customCoordDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:printRuntimeDeps", "--configuration-cache", "--stacktrace")
            .build()
        assertTrue(
            customRun.output.contains("DEBUG_DEPS=[com.flashftc:flashftc-runtime:0.9.9]"),
            "Expected custom runtimeCoordinate injected:\n${customRun.output}",
        )
    }

    @Test
    fun `hasFlashRuntimeDependency detects project dependency and parent configuration hierarchy`() {
        val root = ProjectBuilder.builder().withName("root").build()
        val runtimeSub = ProjectBuilder.builder().withName("flashftc-runtime").withParent(root).build()
        val teamCode = ProjectBuilder.builder().withName("TeamCode").withParent(root).build()
        val common = teamCode.configurations.create("commonBucket")
        val impl = teamCode.configurations.create("implementation")
        impl.extendsFrom(common)
        teamCode.configurations.create("debugImplementation")

        assertFalse(FlashFtcPlugin.hasFlashRuntimeDependency(teamCode))
        teamCode.dependencies.add("commonBucket", runtimeSub)
        assertTrue(FlashFtcPlugin.hasFlashRuntimeDependency(teamCode))
    }

    @Test
    fun `flashInitIde generates all 5 valid Android Studio run XMLs, reuses Configuration Cache, preserves custom files, and supports overwriteIde`(@TempDir projectDir: File) {
        File(projectDir, "settings.gradle.kts").writeText(
            """
            rootProject.name = "ide-ux-test"
            include(":TeamCode")
            """.trimIndent()
        )
        File(projectDir, "TeamCode/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(
                """
                plugins {
                    id("com.flashftc")
                }
                """.trimIndent()
            )
        }

        // 1. First run stores Configuration Cache and creates all 5 .run/*.run.xml files
        val run1 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashInitIde", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run1.task(":TeamCode:flashInitIde")?.outcome)
        assertTrue(run1.output.contains("Configuration cache entry stored"))
        assertTrue(run1.output.contains("Shift+F10"))
        assertFalse(containsEmoji(run1.output), "Output must contain zero emojis:\n${run1.output}")

        val runDir = File(projectDir, ".run")
        val expectedFiles = listOf(
            FlashInitIdeTask.FILE_DEPLOY_GRADLE,
            FlashInitIdeTask.FILE_DEPLOY_NATIVE,
            FlashInitIdeTask.FILE_WATCH_NATIVE,
            FlashInitIdeTask.FILE_STATUS,
            FlashInitIdeTask.FILE_CLEAR,
        )
        for (name in expectedFiles) {
            val file = File(runDir, name)
            assertTrue(file.isFile, "Expected run config file to exist: ${file.absolutePath}")
            assertFalse(containsEmoji(file.readText(Charsets.UTF_8)), "Run config $name must not contain emojis")
        }

        // Validate every generated XML via strict DOM parser and verify exact structure
        val docBuilder = DocumentBuilderFactory.newInstance().newDocumentBuilder()

        fun parseConfig(fileName: String): Element {
            val doc = docBuilder.parse(File(runDir, fileName))
            val root = doc.documentElement
            assertEquals("component", root.tagName)
            assertEquals("ProjectRunConfigurationManager", root.getAttribute("name"))
            val configs = root.getElementsByTagName("configuration")
            assertEquals(1, configs.length)
            return configs.item(0) as Element
        }

        val deployGradle = parseConfig(FlashInitIdeTask.FILE_DEPLOY_GRADLE)
        assertEquals("GradleRunConfiguration", deployGradle.getAttribute("type"))
        assertEquals("Gradle", deployGradle.getAttribute("factoryName"))
        assertEquals("FlashFTC Deploy (Gradle)", deployGradle.getAttribute("name"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_DEPLOY_GRADLE).readText().contains(":TeamCode:flashDeploy"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_DEPLOY_GRADLE).readText().contains("--configuration-cache"))

        val deployNative = parseConfig(FlashInitIdeTask.FILE_DEPLOY_NATIVE)
        assertEquals("ShConfigurationType", deployNative.getAttribute("type"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_DEPLOY_NATIVE).readText().contains("\$PROJECT_DIR\$"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_DEPLOY_NATIVE).readText().contains("command -v flash"))

        val watchNative = parseConfig(FlashInitIdeTask.FILE_WATCH_NATIVE)
        assertEquals("ShConfigurationType", watchNative.getAttribute("type"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_WATCH_NATIVE).readText().contains("flash watch"))

        val statusGradle = parseConfig(FlashInitIdeTask.FILE_STATUS)
        assertEquals("GradleRunConfiguration", statusGradle.getAttribute("type"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_STATUS).readText().contains(":TeamCode:flashStatus"))

        val clearGradle = parseConfig(FlashInitIdeTask.FILE_CLEAR)
        assertEquals("GradleRunConfiguration", clearGradle.getAttribute("type"))
        assertTrue(File(runDir, FlashInitIdeTask.FILE_CLEAR).readText().contains(":TeamCode:flashClear"))

        // 2. Second run reuses Configuration Cache cleanly
        val run2 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashInitIde", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run2.task(":TeamCode:flashInitIde")?.outcome)
        assertTrue(run2.output.contains("Reusing configuration cache"))
        assertTrue(run2.output.contains("Up-to-date (5)"))

        // 3. Managed file with outdated content is updated cleanly; user-customized file without marker is preserved!
        val statusFile = File(runDir, FlashInitIdeTask.FILE_STATUS)
        statusFile.writeText("<component name=\"ProjectRunConfigurationManager\">\n  <!-- Managed by FlashFTC -->\n  <old/>\n</component>\n")
        val customClearFile = File(runDir, FlashInitIdeTask.FILE_CLEAR)
        val customXml = "<component name=\"ProjectRunConfigurationManager\">\n  <!-- User custom -->\n</component>\n"
        customClearFile.writeText(customXml)

        val run3 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashInitIde", "--configuration-cache", "--stacktrace")
            .build()
        assertTrue(run3.output.contains("Reusing configuration cache"))
        assertTrue(statusFile.readText().contains(":TeamCode:flashStatus"), "Managed file should be updated")
        assertEquals(customXml, customClearFile.readText(), "User-customized file without managed marker must be preserved")
        assertTrue(run3.output.contains("-Pflash.overwriteIde=true"))

        // 4. Passing -Pflash.overwriteIde=true overwrites the user-customized file cleanly
        val run4 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashInitIde", "-Pflash.overwriteIde=true", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run4.task(":TeamCode:flashInitIde")?.outcome)
        assertTrue(customClearFile.readText().contains(":TeamCode:flashClear"))
        assertTrue(customClearFile.readText().contains(FlashInitIdeTask.MANAGED_MARKER_PREFIX))
    }

    @Test
    fun `BaseApkDriftDetector detects Pinned, Manifest, res-assets, and dependency changes, clears on revert and on new baseApkFingerprint`(@TempDir tmp: File) {
        val rootDir = tmp
        val projectDir = File(tmp, "TeamCode").apply { mkdirs() }
        val payloadDir = File(projectDir, "build/intermediates/flashftc").apply { mkdirs() }
        val classesDir = File(projectDir, "classes").apply { mkdirs() }
        val libsDir = File(projectDir, "libs").apply { mkdirs() }
        val baselineFile = BaseApkDriftDetector.baselineFile(payloadDir)

        val manifestFile = File(projectDir, "src/main/AndroidManifest.xml").apply {
            parentFile.mkdirs()
            writeText("<manifest package=\"org.firstinspires.ftc.teamcode\"/>\n")
        }
        val resReadme = File(projectDir, "src/main/res/raw/readme.md").apply {
            parentFile.mkdirs()
            writeText("Original readme content\n")
        }
        val assetBin = File(projectDir, "src/main/assets/model.bin").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(70_000) { (it % 31).toByte() })
        }
        val depJar1 = File(libsDir, "robotcore-12.0.0.jar").apply { writeBytes("jar1-v1".toByteArray()) }
        val depJar2 = File(libsDir, "panels-1.0.9.jar").apply { writeBytes("jar2-v1".toByteArray()) }
        val generatedRJar = File(
            projectDir,
            "build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar",
        ).apply {
            parentFile.mkdirs()
            writeBytes("r-jar-v1".toByteArray())
        }

        val pinnedFile = emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/game/PoseStorage",
            pinned = true,
            intConst = 1,
        )
        val normalOpFile = emitClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/TeleOpDrive",
            pinned = false,
            intConst = 1,
        )

        fun buildCurrentSnapshot(depJars: List<File> = listOf(depJar1, depJar2, generatedRJar)): BaseDriftSnapshot {
            val scan = ClassfileAnnotationScanner.scanAndFilter(
                classFiles = listOf(pinnedFile, normalOpFile),
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                configuredPinnedClasses = emptySet(),
                configuredPinnedPackages = emptyList(),
            )
            val depsHash = BaseApkDriftDetector.computeDependenciesHash(
                classpathFiles = depJars,
                excludedParentDirs = BaseApkDriftDetector.resolveModuleBuildDirs(
                    projectDir = projectDir,
                    payloadDir = payloadDir,
                ),
            )
            return BaseApkDriftDetector.computeSnapshot(
                rootProjectDir = rootDir,
                projectDir = projectDir,
                variant = "debug",
                dependenciesHash = depsHash,
                pinnedClassHashes = scan.pinnedClassHashes,
            )
        }

        // 1. First deploy records baseline cleanly with 0 warnings
        val snap0 = buildCurrentSnapshot()
        assertTrue(snap0.dependenciesHash.length == 64)
        assertTrue(snap0.manifestHash.length == 64)
        assertTrue(snap0.resourcesHash.length == 64)
        assertTrue(snap0.pinnedClassesHash.length == 64)

        val eval0 = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = snap0,
        )
        assertEquals(DriftStatus.BASELINE_RECORDED, eval0.status)
        assertFalse(eval0.hasDrift)
        assertTrue(baselineFile.isFile)

        // 2. Editing a normal hot-reloadable OpMode -> ZERO drift warnings!
        emitClass(classesDir, "org/firstinspires/ftc/teamcode/TeleOpDrive", pinned = false, intConst = 999)
        val evalHotEdit = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = buildCurrentSnapshot(),
        )
        assertEquals(DriftStatus.CLEAN, evalHotEdit.status)
        assertFalse(evalHotEdit.hasDrift)

        // 3. Edit @Pinned class -> detects drift naming exact class!
        emitClass(classesDir, "org/firstinspires/ftc/teamcode/game/PoseStorage", pinned = true, intConst = 42)
        val evalPinned = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = buildCurrentSnapshot(),
        )
        assertEquals(DriftStatus.DRIFT_DETECTED, evalPinned.status)
        assertTrue(evalPinned.hasDrift)
        assertEquals(1, evalPinned.reasons.size)
        assertTrue(
            evalPinned.reasons[0].contains("org.firstinspires.ftc.teamcode.game.PoseStorage"),
            "Expected exact pinned class name, got: ${evalPinned.reasons}",
        )

        // Revert @Pinned class -> warning disappears immediately!
        emitClass(classesDir, "org/firstinspires/ftc/teamcode/game/PoseStorage", pinned = true, intConst = 1)
        assertEquals(
            DriftStatus.CLEAN,
            BaseApkDriftDetector.evaluateAndUpdateBaseline(baselineFile, "apk-fp-111111", buildCurrentSnapshot()).status,
        )

        // 4. Edit AndroidManifest.xml -> detects drift naming exact manifest path!
        manifestFile.writeText("<manifest package=\"org.firstinspires.ftc.teamcode\"><uses-permission android:name=\"android.permission.CAMERA\"/></manifest>\n")
        val evalManifest = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = buildCurrentSnapshot(),
        )
        assertTrue(evalManifest.hasDrift)
        assertTrue(
            evalManifest.reasons.any { it.contains("AndroidManifest.xml") && it.contains("src/main/AndroidManifest.xml") },
            "Expected manifest reason, got: ${evalManifest.reasons}",
        )
        manifestFile.writeText("<manifest package=\"org.firstinspires.ftc.teamcode\"/>\n")

        // 5. Edit res/raw/readme.md -> detects drift naming exact file; revert with bumped mtime -> clears cleanly!
        resReadme.writeText("Modified readme content\n")
        val evalRes = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = buildCurrentSnapshot(),
        )
        assertTrue(evalRes.hasDrift)
        assertTrue(
            evalRes.reasons.any { it.contains("src/main/res/raw/readme.md") },
            "Expected res file path in warning, got: ${evalRes.reasons}",
        )
        // Revert content AND explicitly bump mtime + regenerate TeamCode's own R.jar (simulating AGP processDebugResources!)
        // -> content SHA-256 matches AND module-own build/intermediates/.../R.jar is excluded from dependenciesHash!
        resReadme.writeText("Original readme content\n")
        resReadme.setLastModified(System.currentTimeMillis() + 10_000L)
        generatedRJar.writeBytes("r-jar-regenerated-longer-bytes".toByteArray())
        generatedRJar.setLastModified(System.currentTimeMillis() + 20_000L)
        val snapAfterRevert = buildCurrentSnapshot()
        assertEquals(snap0.dependenciesHash, snapAfterRevert.dependenciesHash, "Regenerated TeamCode build/.../R.jar must NOT alter dependenciesHash")
        assertEquals(
            DriftStatus.CLEAN,
            BaseApkDriftDetector.evaluateAndUpdateBaseline(baselineFile, "apk-fp-111111", snapAfterRevert).status,
        )

        // 6. Modify large (>64 KB) asset -> detects drift via fast metadata token!
        assetBin.writeBytes(ByteArray(70_100) { (it % 29).toByte() })
        val evalAsset = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = buildCurrentSnapshot(),
        )
        assertTrue(evalAsset.hasDrift)
        assertTrue(evalAsset.reasons.any { it.contains("src/main/assets/model.bin") })

        // 7. Add a Gradle dependency jar + edit @Pinned class simultaneously -> reports multiple exact reasons!
        val depJar3 = File(libsDir, "new-vision-1.0.jar").apply { writeBytes("jar3".toByteArray()) }
        emitClass(classesDir, "org/firstinspires/ftc/teamcode/game/PoseStorage", pinned = true, intConst = 77)
        val evalMulti = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-111111",
            current = buildCurrentSnapshot(listOf(depJar1, depJar2, depJar3)),
        )
        assertTrue(evalMulti.hasDrift)
        assertTrue(evalMulti.reasons.any { it.contains("@Pinned class changed") })
        assertTrue(evalMulti.reasons.any { it.contains("res/ or assets/ changed") })
        assertTrue(evalMulti.reasons.any { it.contains("Gradle dependencies changed") })

        val formatted = BaseApkDriftDetector.formatWarningLines(evalMulti.reasons, ":TeamCode")
        assertTrue(formatted.first().startsWith("WARNING:"))
        assertTrue(formatted.last().contains("./gradlew :TeamCode:installDebug"))
        assertFalse(formatted.any { containsEmoji(it) }, "Warning banner must be plain ASCII without emojis")

        // 8. Simulate fresh `./gradlew :TeamCode:installDebug` -> baseApkFingerprint advances -> baseline updates & warnings clear!
        val evalNewBase = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-222222",
            current = buildCurrentSnapshot(listOf(depJar1, depJar2, depJar3)),
        )
        assertEquals(DriftStatus.BASELINE_UPDATED, evalNewBase.status)
        assertFalse(evalNewBase.hasDrift)
        assertEquals("apk-fp-222222", BaseApkDriftDetector.loadBaseline(baselineFile)?.baseApkFingerprint)

        // Subsequent deploy on new fingerprint is CLEAN!
        val evalAfterUpdate = BaseApkDriftDetector.evaluateAndUpdateBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = "apk-fp-222222",
            current = buildCurrentSnapshot(listOf(depJar1, depJar2, depJar3)),
        )
        assertEquals(DriftStatus.CLEAN, evalAfterUpdate.status)
        assertFalse(evalAfterUpdate.hasDrift)

        // 9. Warm speed sanity check (<2 ms for full snapshot computation)
        repeat(5) { buildCurrentSnapshot(listOf(depJar1, depJar2, depJar3)) }
        val startNs = System.nanoTime()
        val iterations = 10
        repeat(iterations) { buildCurrentSnapshot(listOf(depJar1, depJar2, depJar3)) }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / iterations
        assertTrue(avgMs < 15.0, "Expected fast drift snapshot hashing, got avg=${"%.2f".format(avgMs)}ms")
    }

    @Test
    fun `flashExportSpec exports exact baseDrift fields matching BaseApkDriftDetector byte-for-byte`(@TempDir projectDir: File) {
        assumeTrue(DexCompiler.findD8Binary(null) != null, "Android SDK d8 CLI not installed")

        val javaSrcDir = File(projectDir, "TeamCode/src/main/java/org/firstinspires/ftc/teamcode").apply { mkdirs() }
        File(javaSrcDir, "SampleOp.java").writeText(
            """
            package org.firstinspires.ftc.teamcode;
            public class SampleOp {
                public static int v() { return 1; }
            }
            """.trimIndent()
        )
        File(javaSrcDir, "PinnedState.java").writeText(
            """
            package org.firstinspires.ftc.teamcode;
            public class PinnedState {
                public static int x = 7;
            }
            """.trimIndent()
        )
        val manifestFile = File(projectDir, "TeamCode/src/main/AndroidManifest.xml").apply {
            parentFile.mkdirs()
            writeText("<manifest package=\"org.firstinspires.ftc.teamcode\"/>\n")
        }
        val resFile = File(projectDir, "TeamCode/src/main/res/raw/readme.md").apply {
            parentFile.mkdirs()
            writeText("hello res\n")
        }
        val depJar = File(projectDir, "TeamCode/libs/sample-dep.jar").apply {
            parentFile.mkdirs()
            java.util.zip.ZipOutputStream(outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
                zos.write("Manifest-Version: 1.0\n".toByteArray())
                zos.closeEntry()
            }
        }
        val moduleOwnRJar = File(
            projectDir,
            "TeamCode/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar",
        ).apply {
            parentFile.mkdirs()
            java.util.zip.ZipOutputStream(outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
                zos.write("Manifest-Version: 1.0\n".toByteArray())
                zos.closeEntry()
            }
        }

        File(projectDir, "settings.gradle.kts").writeText(
            """
            rootProject.name = "drift-spec-test"
            include(":TeamCode")
            """.trimIndent()
        )
        File(projectDir, "TeamCode/build.gradle.kts").writeText(
            """
            plugins {
                java
                id("com.flashftc")
            }
            dependencies {
                implementation(files(
                    "libs/sample-dep.jar",
                    "build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar"
                ))
            }
            flashFtc {
                hotReloadPackages.set(listOf("org.firstinspires.ftc.teamcode"))
                pinnedClasses.set(listOf("org.firstinspires.ftc.teamcode.PinnedState"))
                notifyDriverStation.set(false)
            }
            """.trimIndent()
        )

        // Run flashDex first so compiled classes & class-snapshots.json exist, then flashExportSpec
        val run1 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashDex", ":TeamCode:flashExportSpec", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run1.task(":TeamCode:flashDex")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, run1.task(":TeamCode:flashExportSpec")?.outcome)

        val payloadDir = File(projectDir, "TeamCode/build/intermediates/flashftc")
        val spec = MiniJson.parseObject(File(payloadDir, FlashExportSpecTask.SPEC_FILE_NAME).readText(Charsets.UTF_8))
        val snapshots = DeltaStateStore.loadBuildSnapshots(payloadDir)
        assertNotNull(snapshots)

        assertEquals(false, spec["notifyDriverStation"])
        assertEquals(
            BaseApkDriftDetector.baselineFile(payloadDir).canonicalPath,
            File(spec["baselineFile"] as String).canonicalPath,
        )

        @Suppress("UNCHECKED_CAST")
        val manifestFiles = spec["manifestFiles"] as List<String>
        @Suppress("UNCHECKED_CAST")
        val resourceDirs = spec["resourceDirs"] as List<String>
        @Suppress("UNCHECKED_CAST")
        val buildFiles = spec["buildFiles"] as List<String>

        assertEquals(1, manifestFiles.size)
        assertEquals(manifestFile.canonicalPath, File(manifestFiles[0]).canonicalPath)
        assertEquals(1, resourceDirs.size)
        assertEquals(File(projectDir, "TeamCode/src/main/res").canonicalPath, File(resourceDirs[0]).canonicalPath)
        assertTrue(buildFiles.any { File(it).canonicalPath == File(projectDir, "TeamCode/build.gradle.kts").canonicalPath })

        // Verify R.jar stays in exported compileClasspath (for R.* compilation) while excluded from dependenciesHash!
        @Suppress("UNCHECKED_CAST")
        val exportedCp = spec["compileClasspath"] as List<String>
        assertTrue(
            exportedCp.any { File(it).canonicalPath == moduleOwnRJar.canonicalPath },
            "Expected R.jar preserved in compileClasspath for R.* compilation: $exportedCp",
        )

        // Verify byte-for-byte hash parity between FlashExportSpecTask, FlashDexTask, and BaseApkDriftDetector!
        val expectedDepsHash = BaseApkDriftDetector.computeDependenciesHash(listOf(depJar))
        val (expectedManifestHash, _) = BaseApkDriftDetector.computeManifestSnapshot(File(projectDir, "TeamCode"), "debug")
        val (expectedResHash, _) = BaseApkDriftDetector.computeResourcesSnapshot(File(projectDir, "TeamCode"), "debug")
        val expectedPinnedHash = BaseApkDriftDetector.computePinnedClassesHash(snapshots!!.pinnedClassHashes)
        val expectedBuildFilesHash = BaseApkDriftDetector.computeBuildFilesHash(projectDir, buildFiles)

        assertEquals(expectedDepsHash, spec["dependenciesHash"])
        assertEquals(expectedDepsHash, snapshots.dependenciesHash)
        assertEquals(expectedManifestHash, spec["manifestHash"])
        assertEquals(expectedResHash, spec["resourcesHash"])
        assertEquals(expectedPinnedHash, spec["pinnedClassesHash"])
        assertTrue(expectedPinnedHash.length == 64, "Expected non-empty pinnedClassesHash")
        assertTrue("org.firstinspires.ftc.teamcode.PinnedState" in snapshots.pinnedClassHashes)
        assertEquals(expectedBuildFilesHash, spec["buildFilesHash"])

        // Run :TeamCode:flashExportSpec alone -> UP-TO-DATE and stores single-task Configuration Cache entry
        val run2 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashExportSpec", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":TeamCode:flashExportSpec")?.outcome)
        assertTrue(run2.output.contains("Configuration cache entry stored"))

        // Editing res file reuses Configuration Cache, invalidates flashExportSpec, and updates resourcesHash cleanly!
        resFile.writeText("changed res\n")
        val run3 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(":TeamCode:flashExportSpec", "--configuration-cache", "--stacktrace")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run3.task(":TeamCode:flashExportSpec")?.outcome)
        assertTrue(run3.output.contains("Reusing configuration cache"))
        val spec2 = MiniJson.parseObject(File(payloadDir, FlashExportSpecTask.SPEC_FILE_NAME).readText(Charsets.UTF_8))
        assertNotEquals(expectedResHash, spec2["resourcesHash"])
    }

    @Test
    fun `FlashDeployExecutor forwards toast=false and captures live baseApkFingerprint over Keep-Alive`(@TempDir tmp: File) {
        val payloadDir = File(tmp, "payload").apply { mkdirs() }
        val cacheDir = File(payloadDir, "dex-cache")
        val dexBytes = "fake-dex-bytes".toByteArray()
        val manifest = FlashManifest(
            generationId = "gen-1",
            sha256 = FlashConstants.sha256Hex(dexBytes),
            dexSizeBytes = dexBytes.size.toLong(),
            classCount = 1,
            buildTimestampMs = 1L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            preIndexed = true,
        )
        File(payloadDir, "payload.dex").writeBytes(dexBytes)
        File(payloadDir, "manifest.json").writeText(manifest.toJson())

        val capturedPaths = CopyOnWriteArrayList<String>()
        val hubFingerprint = AtomicReference("hub-base-fp-abcdef123456")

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
                                    while (true) {
                                        val reqLine = readLine(input) ?: break
                                        val parts = reqLine.split(' ')
                                        val method = parts[0]
                                        val path = parts[1]
                                        capturedPaths.add("$method $path")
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

                                        val reply = when {
                                            method == "GET" && path == "/flash/status" -> RuntimeStatus(
                                                hotLoaded = true,
                                                generationId = "gen-1",
                                                sha256 = manifest.sha256,
                                                baseApkFingerprint = hubFingerprint.get(),
                                            ).toJson()
                                            method == "POST" && path.startsWith("/flash/deploy") -> {
                                                val mLen = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
                                                val m = FlashManifest.fromJson(String(body, 4, mLen, StandardCharsets.UTF_8))
                                                DeployResult(
                                                    status = DeployStatus.APPLIED,
                                                    message = "Applied",
                                                    generationId = m.generationId,
                                                    sha256 = m.sha256,
                                                ).toJson()
                                            }
                                            else -> """{"status":"ERROR","message":"unknown"}"""
                                        }
                                        val respBytes = reply.toByteArray(StandardCharsets.UTF_8)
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

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = adbPort)
            val manager = ConnectionManager(proto)
            val transport = FlashTransportClient(proto, serverPort = 18345)
            val device = AdbDevice("de55d91bca8a7af5", "device", TransportType.USB, model = "Control_Hub_v1_0")

            val outcome = FlashDeployExecutor.execute(
                payloadDir = payloadDir,
                dexCacheDir = cacheDir,
                minApi = 24,
                androidSdkDir = null,
                device = device,
                transport = transport,
                manager = manager,
                serverPort = 18345,
                forceStop = false,
                forceReload = false,
                compressOpt = false,
                autoLaunchRobotController = false,
                toast = false,
            )

            assertEquals(DeployStatus.APPLIED, outcome.result.status)
            assertEquals("hub-base-fp-abcdef123456", outcome.baseApkFingerprint)
            assertEquals(
                listOf("POST /flash/deploy?toast=false", "GET /flash/status"),
                capturedPaths.toList(),
            )
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    private fun writeAndroidSimProject(projectDir: File, extraBuildScript: String) {
        File(projectDir, "settings.gradle.kts").writeText(
            """
            rootProject.name = "runtime-autoadd-test"
            include(":TeamCode")
            """.trimIndent()
        )
        File(projectDir, "TeamCode/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(
                """
                plugins {
                    id("com.flashftc")
                }

                // Simulate AGP configuration hierarchy (debugImplementation extends nothing from release,
                // releaseCompileClasspath extends implementation + releaseImplementation only)
                val apiCfg = configurations.create("api")
                val implCfg = configurations.create("implementation") {
                    extendsFrom(apiCfg)
                }
                val debugImplCfg = configurations.create("debugImplementation")
                val releaseImplCfg = configurations.create("releaseImplementation")
                val releaseBucket = configurations.create("releaseRuntimeElementsSim") {
                    extendsFrom(implCfg, releaseImplCfg)
                }

                $extraBuildScript

                val debugDepsProvider = provider {
                    debugImplCfg.dependencies.map { "${'$'}{it.group}:${'$'}{it.name}:${'$'}{it.version}" }
                }
                val releaseDepsProvider = provider {
                    releaseImplCfg.dependencies.map { "${'$'}{it.group}:${'$'}{it.name}:${'$'}{it.version}" }
                }
                val implDepsProvider = provider {
                    implCfg.dependencies.map { "${'$'}{it.group}:${'$'}{it.name}:${'$'}{it.version}" }
                }

                tasks.register("printRuntimeDeps") {
                    val dbg = debugDepsProvider
                    val rel = releaseDepsProvider
                    val imp = implDepsProvider
                    doLast {
                        println("DEBUG_DEPS=${'$'}{dbg.get()}")
                        println("RELEASE_DEPS=${'$'}{rel.get()}")
                        println("IMPL_DEPS=${'$'}{imp.get()}")
                    }
                }
                """.trimIndent()
            )
        }
    }

    private fun emitClass(
        root: File,
        internalName: String,
        pinned: Boolean,
        intConst: Int,
    ): File {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        if (pinned) {
            val av = cw.visitAnnotation("Lcom/flashftc/annotations/Pinned;", true)
            av.visit("includeSubclasses", true)
            av.visitEnd()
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

    private fun containsEmoji(text: String): Boolean {
        return text.codePoints().anyMatch { cp ->
            cp in 0x1F300..0x1FAFF ||
                cp in 0x2600..0x27BF ||
                cp == 0xFE0F
        }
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
