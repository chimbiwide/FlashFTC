package com.flashftc.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.compile.JavaCompile
import java.io.File
import java.io.Serializable
import java.io.StringReader
import java.util.Properties

/**
 * Gradle plugin (`id("com.flashftc")`) applied to an FTC `:TeamCode` Android module.
 *
 * Fully Gradle Configuration Cache compatible across all registered tasks:
 * - `flashDex` — incrementally compiles TeamCode Kotlin/Java classes, pre-indexes FTC annotations
 *   via ASM, and runs incremental per-class D8 + fast merge
 * - `flashDeploy` (and alias `flashLoad`) — single-shot zero-copy deploy over wired USB or Wi-Fi ADB
 * - `flashStatus` — inspects attached Control Hubs & live FlashFTC runtime state
 * - `flashConnectWifi` — connects Wi-Fi ADB (optionally bootstrapping `tcpip 5555` from USB)
 * - `flashClear` — clears persisted hot-loaded bundles and restores base-APK OpModes live
 */
class FlashFtcPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val ext = project.extensions.create("flashFtc", FlashFtcExtension::class.java)

        // Allow convenient CLI overrides via -Pflash.mode=USB|WIFI|AUTO|SERIAL, -Pflash.compress=..., etc.
        val propMode = project.providers.gradleProperty("flash.mode")
        val propSerial = project.providers.gradleProperty("flash.serial")
        val propHost = project.providers.gradleProperty("flash.host")
        val propPort = project.providers.gradleProperty("flash.port").map { it.toInt() }
        val propServerPort = project.providers.gradleProperty("flash.serverPort").map { it.toInt() }
        val propForceStop = project.providers.gradleProperty("flash.forceStop").map { it.toBoolean() }
        val propForce = project.providers.gradleProperty("flash.force").map { it.toBoolean() }
        val propBootstrap = project.providers.gradleProperty("flash.bootstrap").map { it.toBoolean() }
        val propCompress = project.providers.gradleProperty("flash.compress")
        val propIncrementalDex = project.providers.gradleProperty("flash.incrementalDex").map { it.toBoolean() }
        val propStabilizeBuildTime = project.providers.gradleProperty("flash.stabilizeBuildTime").map { it.toBoolean() }

        val effectiveMode = propMode.orElse(ext.connectionMode)
        val effectiveSerial = propSerial.orElse(ext.serial)
        val effectiveHost = propHost.orElse(ext.wifiHost)
        val effectivePort = propPort.orElse(ext.wifiPort)
        val effectiveServerPort = propServerPort.orElse(ext.serverPort)
        val effectiveForceStop = propForceStop.orElse(ext.forceStopActiveOpMode)
        val effectiveForce = propForce.orElse(false)
        val effectiveBootstrap = propBootstrap.orElse(false)
        val effectiveCompress = propCompress.orElse(ext.compressPayload)
        val effectiveIncrementalDex = propIncrementalDex.orElse(ext.incrementalDex)
        val effectiveStabilizeBuildTime = propStabilizeBuildTime.orElse(ext.stabilizeFtcBuildTime)

        val payloadDir = project.layout.buildDirectory.dir("intermediates/flashftc")
        val dexCacheDir = project.layout.buildDirectory.dir("intermediates/flashftc/dex-cache")
        val payloadDexFile = project.layout.buildDirectory.file("intermediates/flashftc/payload.dex")
        val manifestFile = project.layout.buildDirectory.file("intermediates/flashftc/manifest.json")

        val dexTask = project.tasks.register("flashDex", FlashDexTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Incrementally compiles and dexes hot-reloadable TeamCode classes."
            task.hotReloadPackages.set(ext.hotReloadPackages)
            task.pinnedPackages.set(ext.pinnedPackages)
            task.pinnedClasses.set(ext.pinnedClasses)
            task.minApi.set(ext.minApi)
            task.sourceModulePath.set(project.path)
            task.incrementalDex.set(effectiveIncrementalDex)
            task.outputDirectory.set(payloadDir)
            task.dexCacheDirectory.set(dexCacheDir)
            task.payloadDexFile.set(payloadDexFile)
            task.manifestFile.set(manifestFile)
        }

        val deployTask = project.tasks.register("flashDeploy", FlashDeployTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Hot-loads compiled TeamCode onto the FTC Control Hub over wired USB or Wi-Fi ADB."
            task.dependsOn(dexTask)
            task.payloadDirectory.set(payloadDir)
            task.connectionMode.set(effectiveMode)
            task.serial.set(effectiveSerial)
            task.wifiHost.set(effectiveHost)
            task.wifiPort.set(effectivePort)
            task.autoConnectWifi.set(ext.autoConnectWifi)
            task.preferUsb.set(ext.preferUsb)
            task.serverPort.set(effectiveServerPort)
            task.forceStopActiveOpMode.set(effectiveForceStop)
            task.forceReload.set(effectiveForce)
            task.adbPath.set(ext.adbPath)
            task.autoLaunchRobotController.set(ext.autoLaunchRobotController)
            task.compressPayload.set(effectiveCompress)
        }

        project.tasks.register("flashLoad") { task ->
            task.group = TASK_GROUP
            task.description = "Alias for flashDeploy: hot-loads TeamCode onto the Control Hub via ADB."
            task.dependsOn(deployTask)
        }

        project.tasks.register("flashStatus", FlashStatusTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Shows connected USB/Wi-Fi ADB Control Hubs and live FlashFTC runtime status."
            task.connectionMode.set(effectiveMode)
            task.serial.set(effectiveSerial)
            task.wifiHost.set(effectiveHost)
            task.wifiPort.set(effectivePort)
            task.autoConnectWifi.set(ext.autoConnectWifi)
            task.preferUsb.set(ext.preferUsb)
            task.serverPort.set(effectiveServerPort)
            task.adbPath.set(ext.adbPath)
        }

        project.tasks.register("flashConnectWifi", FlashConnectWifiTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Connects ADB over Wi-Fi to the FTC Control Hub (use -Pflash.bootstrap=true from USB)."
            task.wifiHost.set(effectiveHost)
            task.wifiPort.set(effectivePort)
            task.bootstrapFromUsb.set(effectiveBootstrap)
            task.serial.set(effectiveSerial)
            task.adbPath.set(ext.adbPath)
        }

        project.tasks.register("flashClear", FlashClearTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Clears persisted hot-loaded code on the Control Hub and restores base-APK OpModes."
            task.connectionMode.set(effectiveMode)
            task.serial.set(effectiveSerial)
            task.wifiHost.set(effectiveHost)
            task.wifiPort.set(effectivePort)
            task.autoConnectWifi.set(ext.autoConnectWifi)
            task.preferUsb.set(ext.preferUsb)
            task.serverPort.set(effectiveServerPort)
            task.adbPath.set(ext.adbPath)
        }

        // For flash-only invocations (e.g. `./gradlew :TeamCode:flashDeploy`), stabilize
        // `:FtcRobotController`'s `APP_BUILD_TIME` BuildConfig field (which stock FTC sets to
        // `new Date()` on every build!) so `:FtcRobotController` stays UP-TO-DATE and stops
        // cascading unnecessary recompiles into `:TeamCode:compileDebugKotlin` and `flashDex`.
        val isFlashOnly = isFlashOnlyInvocation(project.gradle.startParameter.taskNames)
        if (isFlashOnly) {
            project.gradle.projectsEvaluated {
                if (!effectiveStabilizeBuildTime.get()) return@projectsEvaluated
                val variantCap = ext.variant.get().replaceFirstChar { it.uppercaseChar() }
                val rcProject = project.rootProject.findProject(FTC_RC_PROJECT_PATH) ?: return@projectsEvaluated
                val genTaskName = "generate${variantCap}BuildConfig"
                rcProject.tasks.matching { it.name == genTaskName }.configureEach { genTask ->
                    stabilizeAppBuildTimeField(genTask)
                }
            }
        }

        project.afterEvaluate {
            val variantCap = ext.variant.get().replaceFirstChar { it.uppercaseChar() }
            val javaCompileTaskName = "compile${variantCap}JavaWithJavac"
            val kotlinCompileTaskName = "compile${variantCap}Kotlin"

            val javaCompileTask = project.tasks.findByName(javaCompileTaskName) as? JavaCompile
            val kotlinCompileTask = project.tasks.findByName(kotlinCompileTaskName)

            val sdkDir = resolveAndroidSdkDir(project)
            val androidJarFile = resolveAndroidJar(project, sdkDir)

            dexTask.configure { task ->
                if (sdkDir != null) {
                    task.androidSdkPath.set(sdkDir.absolutePath)
                }
                if (androidJarFile != null && androidJarFile.isFile) {
                    task.androidJar.set(androidJarFile)
                }

                if (kotlinCompileTask != null) {
                    task.dependsOn(kotlinCompileTask)
                    val ktOutDir = runCatching {
                        kotlinCompileTask.javaClass.getMethod("getDestinationDirectory")
                            .invoke(kotlinCompileTask)
                    }.getOrNull()
                    if (ktOutDir != null) {
                        task.classDirectories.from(ktOutDir)
                    } else {
                        task.classDirectories.from(kotlinCompileTask.outputs.files)
                    }
                }

                if (javaCompileTask != null) {
                    task.dependsOn(javaCompileTask)
                    task.classDirectories.from(javaCompileTask.destinationDirectory)
                    task.compileClasspath.from(javaCompileTask.classpath)
                }
            }
        }
    }

    private fun resolveAndroidSdkDir(project: Project): File? {
        // Use Gradle ValueSource providers so configuration cache tracks inputs cleanly
        val localPropsText = runCatching {
            project.providers.fileContents(
                project.rootProject.layout.projectDirectory.file("local.properties")
            ).asText.orNull
        }.getOrNull()

        if (!localPropsText.isNullOrBlank()) {
            val props = Properties()
            runCatching { props.load(StringReader(localPropsText)) }
            props.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }?.let { dir ->
                val f = File(dir)
                if (f.isDirectory) return f
            }
        }

        for (envVar in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val dir = project.providers.environmentVariable(envVar).orNull
            if (!dir.isNullOrBlank()) {
                val f = File(dir)
                if (f.isDirectory) return f
            }
        }
        return null
    }

    private fun resolveAndroidJar(project: Project, sdkDir: File?): File? {
        val androidExt = project.extensions.findByName("android")
        if (androidExt != null) {
            // Try AGP BaseExtension.getBootClasspath()
            val bootCp = runCatching {
                @Suppress("UNCHECKED_CAST")
                androidExt.javaClass.getMethod("getBootClasspath").invoke(androidExt) as? List<File>
            }.getOrNull()
            bootCp?.firstOrNull { it.name == "android.jar" && it.isFile }?.let { return it }

            // Try compileSdkVersion from extension
            val compileSdk = runCatching {
                androidExt.javaClass.getMethod("getCompileSdk").invoke(androidExt) as? Int
            }.getOrNull() ?: runCatching {
                (androidExt.javaClass.getMethod("getCompileSdkVersion").invoke(androidExt) as? String)
                    ?.removePrefix("android-")
                    ?.toIntOrNull()
            }.getOrNull()

            if (sdkDir != null && compileSdk != null) {
                val jar = File(sdkDir, "platforms/android-$compileSdk/android.jar")
                if (jar.isFile) return jar
            }
        }

        if (sdkDir != null) {
            val platformsDir = File(sdkDir, "platforms")
            if (platformsDir.isDirectory) {
                return platformsDir.listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
                    ?.sortedByDescending { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
                    ?.map { File(it, "android.jar") }
                    ?.firstOrNull { it.isFile }
            }
        }
        return null
    }

    companion object {
        private const val TASK_GROUP = "flashftc"
        private const val FTC_RC_PROJECT_PATH = ":FtcRobotController"
        internal const val STABLE_APP_BUILD_TIME_LITERAL = "\"1970-01-01T00:00:00.000+0000\""

        private val FLASH_TASK_NAMES = setOf(
            "flashDex",
            "flashDeploy",
            "flashLoad",
            "flashStatus",
            "flashConnectWifi",
            "flashClear",
        )

        internal fun isFlashOnlyInvocation(taskNames: List<String>): Boolean {
            if (taskNames.isEmpty()) return false
            return taskNames.all { raw ->
                val simpleName = raw.substringAfterLast(':')
                simpleName in FLASH_TASK_NAMES
            }
        }

        internal fun stabilizeAppBuildTimeField(genTask: Task): Boolean {
            return runCatching {
                val itemsProp = genTask.javaClass.getMethod("getItems").invoke(genTask) as? MapProperty<*, *>
                    ?: return false
                val fieldClass = Class.forName(
                    "com.android.build.api.variant.BuildConfigField",
                    true,
                    genTask.javaClass.classLoader,
                )
                val ctor = fieldClass.getConstructor(
                    String::class.java,
                    Serializable::class.java,
                    String::class.java,
                )
                val stableField = ctor.newInstance(
                    "String",
                    STABLE_APP_BUILD_TIME_LITERAL,
                    "Field from default config.",
                )
                @Suppress("UNCHECKED_CAST")
                (itemsProp as MapProperty<String, Any>).put("APP_BUILD_TIME", stableField)
                genTask.logger.info("FlashFTC: Stabilized {}.APP_BUILD_TIME for fast hot-reload", genTask.path)
                true
            }.getOrDefault(false)
        }
    }
}
