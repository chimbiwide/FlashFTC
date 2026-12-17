package com.flashftc.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.compile.JavaCompile
import java.io.File
import java.io.Serializable
import java.io.StringReader
import java.util.Properties

/**
 * Gradle plugin (`id("com.flashftc")`) applied to an FTC `:TeamCode` Android module.
 *
 * Fully Gradle 9.1 Configuration Cache compatible across all registered tasks:
 * - `flashExportSpec` — exports `build/intermediates/flashftc/project-spec.json` for `flashd`
 * - `flashDex` — incrementally compiles TeamCode Kotlin/Java classes, pre-indexes FTC annotations
 *   via ASM, runs incremental per-class D8, and emits compact `delta.dex` overlays when eligible
 * - `flashDeploy` (and alias `flashLoad`) — persistent Keep-Alive delta-or-full deploy over USB/Wi-Fi ADB
 * - `flashStatus` — inspects attached Control Hubs & live FlashFTC runtime state
 * - `flashConnectWifi` — connects Wi-Fi ADB (optionally bootstrapping `tcpip 5555` from USB)
 * - `flashClear` — clears persisted hot-loaded bundles and restores base-APK OpModes live
 * - `flashInitIde` -- generates one-click IntelliJ/Android Studio `.run/<name>.run.xml` Run Configurations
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
        val propDeltaDex = project.providers.gradleProperty("flash.deltaDex").map { it.toBoolean() }
        val propStabilizeBuildTime = project.providers.gradleProperty("flash.stabilizeBuildTime").map { it.toBoolean() }
        val propNotifyDriverStation = project.providers.gradleProperty("flash.notifyDriverStation")
            .orElse(project.providers.gradleProperty("flash.toast"))
            .map { it.toBoolean() }
        val propOverwriteIde = project.providers.gradleProperty("flash.overwriteIde").map { it.toBoolean() }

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
        val effectiveDeltaDex = propDeltaDex.orElse(ext.deltaDex)
        val effectiveStabilizeBuildTime = propStabilizeBuildTime.orElse(ext.stabilizeFtcBuildTime)
        val effectiveNotifyDriverStation = propNotifyDriverStation.orElse(ext.notifyDriverStation)
        val effectiveOverwriteIde = propOverwriteIde.orElse(false)

        val payloadDir = project.layout.buildDirectory.dir("intermediates/flashftc")
        val dexCacheDir = project.layout.buildDirectory.dir("intermediates/flashftc/dex-cache")
        val payloadDexFile = project.layout.buildDirectory.file("intermediates/flashftc/payload.dex")
        val manifestFile = project.layout.buildDirectory.file("intermediates/flashftc/manifest.json")
        val projectSpecFile = project.layout.buildDirectory.file("intermediates/flashftc/${FlashExportSpecTask.SPEC_FILE_NAME}")

        val requestedTasks = project.gradle.startParameter.taskNames
        val isDeployRequested = isDeployInvocation(requestedTasks)

        val exportSpecTask = project.tasks.register("flashExportSpec", FlashExportSpecTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Exports project-spec.json so the warm flashd daemon can compile and deploy without Gradle."
            task.projectDirPath.set(project.projectDir.absolutePath)
            task.rootProjectDirPath.set(project.rootProject.projectDir.absolutePath)
            task.modulePath.set(project.path)
            task.variant.set(ext.variant)
            task.minApi.set(ext.minApi)
            task.kotlinSourceDirs.set(emptyList())
            task.javaSourceDirs.set(emptyList())
            task.kotlinClassesDir.set("")
            task.javaClassesDir.set("")
            task.dexCacheDir.set(dexCacheDir.map { it.asFile.absolutePath })
            task.payloadDir.set(payloadDir.map { it.asFile.absolutePath })
            task.buildDirPath.set(project.layout.buildDirectory.map { it.asFile.absolutePath })
            task.jvmTarget.set("1.8")
            task.kotlinVersion.set("")
            task.kotlinModuleName.set("")
            task.kotlinCompilerArgs.set(emptyList())
            task.javaSourceCompatibility.set("1.8")
            task.javaTargetCompatibility.set("1.8")
            task.hotReloadPackages.set(ext.hotReloadPackages)
            task.pinnedClasses.set(ext.pinnedClasses)
            task.pinnedPackages.set(ext.pinnedPackages)
            task.connectionMode.set(effectiveMode)
            task.serial.set(effectiveSerial)
            task.wifiHost.set(effectiveHost)
            task.wifiPort.set(effectivePort)
            task.autoConnectWifi.set(ext.autoConnectWifi)
            task.preferUsb.set(ext.preferUsb)
            task.serverPort.set(effectiveServerPort)
            task.adbPath.set(ext.adbPath)
            task.compressPayload.set(effectiveCompress)
            task.forceStopActiveOpMode.set(effectiveForceStop)
            task.autoLaunchRobotController.set(ext.autoLaunchRobotController)
            task.notifyDriverStation.set(effectiveNotifyDriverStation)
            task.manifestFiles.set(emptyList())
            task.resourceDirs.set(emptyList())
            task.buildFiles.set(emptyList())
            task.specFile.set(projectSpecFile)
        }

        val dexTask = project.tasks.register("flashDex", FlashDexTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Incrementally compiles and dexes hot-reloadable TeamCode classes."
            task.hotReloadPackages.set(ext.hotReloadPackages)
            task.pinnedPackages.set(ext.pinnedPackages)
            task.pinnedClasses.set(ext.pinnedClasses)
            task.minApi.set(ext.minApi)
            task.sourceModulePath.set(project.path)
            task.projectDirPath.set(project.projectDir.absolutePath)
            task.buildDirPath.set(project.layout.buildDirectory.map { it.asFile.absolutePath })
            task.incrementalDex.set(effectiveIncrementalDex)
            task.deltaDex.set(effectiveDeltaDex)
            task.lazyFullMerge.set(isDeployRequested)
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
            task.dexCacheDirectory.set(dexCacheDir)
            task.minApi.set(ext.minApi)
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
            task.notifyDriverStation.set(effectiveNotifyDriverStation)
            task.projectDirPath.set(project.projectDir.absolutePath)
            task.rootProjectDirPath.set(project.rootProject.projectDir.absolutePath)
            task.modulePath.set(project.path)
            task.variant.set(ext.variant)
            task.manifestFiles.set(emptyList())
            task.resourceDirs.set(emptyList())
            task.buildFiles.set(emptyList())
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
            task.payloadDirectory.set(payloadDir)
            task.connectionMode.set(effectiveMode)
            task.serial.set(effectiveSerial)
            task.wifiHost.set(effectiveHost)
            task.wifiPort.set(effectivePort)
            task.autoConnectWifi.set(ext.autoConnectWifi)
            task.preferUsb.set(ext.preferUsb)
            task.serverPort.set(effectiveServerPort)
            task.adbPath.set(ext.adbPath)
            task.notifyDriverStation.set(effectiveNotifyDriverStation)
        }

        project.tasks.register("flashInitIde", FlashInitIdeTask::class.java) { task ->
            task.group = TASK_GROUP
            task.description = "Generates one-click Android Studio / IntelliJ .run/*.run.xml Run Configurations for FlashFTC."
            task.rootProjectDirPath.set(project.rootProject.projectDir.absolutePath)
            task.modulePath.set(project.path)
            task.overwriteExisting.set(effectiveOverwriteIde)
        }

        // For flash-only invocations (e.g. `./gradlew :TeamCode:flashDeploy` or `flashExportSpec`),
        // stabilize `:FtcRobotController`'s `APP_BUILD_TIME` BuildConfig field (which stock FTC sets to
        // `new Date()` on every build!) so `:FtcRobotController` stays UP-TO-DATE and stops
        // cascading unnecessary recompiles into `:TeamCode:compileDebugKotlin` and `flashDex`.
        val isFlashOnly = isFlashOnlyInvocation(requestedTasks)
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
            // Auto-inject debugImplementation(runtimeCoordinate) so new FTC teams only need one line
            // (`id 'com.flashftc'`), competition release APKs never bundle flashftc-runtime, and
            // existing repos with explicit implementation/debugImplementation/api never get duplicates.
            maybeAutoAddRuntime(project, ext)

            val variantName = ext.variant.get()
            val variantCap = variantName.replaceFirstChar { it.uppercaseChar() }
            val androidExt = project.extensions.findByName("android")
            val kotlinExt = project.extensions.findByName("kotlin")

            val javaCompileTaskName = "compile${variantCap}JavaWithJavac"
            val kotlinCompileTaskName = "compile${variantCap}Kotlin"

            val javaCompileTask = (project.tasks.findByName(javaCompileTaskName)
                ?: if (androidExt == null) project.tasks.findByName("compileJava") else null) as? JavaCompile
            val kotlinCompileTask = project.tasks.findByName(kotlinCompileTaskName)
                ?: if (androidExt == null) project.tasks.findByName("compileKotlin") else null
            val hasKotlin = kotlinCompileTask != null || kotlinExt != null

            val sdkDir = resolveAndroidSdkDir(project)
            val androidJarFile = resolveAndroidJar(project, sdkDir)
            val d8JarFile = DexCompiler.findD8Jar(sdkDir)

            val (ktSourceDirs, javaSourceDirs) = resolveSourceDirs(
                project = project,
                variant = variantName,
                hasKotlin = hasKotlin,
            )
            val manifestFilePaths = resolveManifestFiles(project, variantName)
            val resourceDirPaths = resolveResourceDirs(project, variantName)
            val buildFilePaths = BaseApkDriftDetector.resolveExistingBuildFiles(
                rootProjectDir = project.rootProject.projectDir,
                projectDir = project.projectDir,
            )

            val javaSrcCompat = resolveJavaCompatibility(javaCompileTask, androidExt, isSource = true)
            val javaTargetCompat = resolveJavaCompatibility(javaCompileTask, androidExt, isSource = false)

            val kotlinOptionsInfo = if (hasKotlin) {
                extractKotlinOptions(
                    project = project,
                    variant = variantName,
                    kotlinCompileTask = kotlinCompileTask,
                    kotlinExt = kotlinExt,
                    fallbackJvmTarget = javaTargetCompat,
                )
            } else {
                KotlinOptionsSnapshot(
                    jvmTarget = javaTargetCompat,
                    kotlinVersion = "",
                    moduleName = "",
                    compilerArgs = emptyList(),
                )
            }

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
                    val ktLibs = runCatching {
                        kotlinCompileTask.javaClass.getMethod("getLibraries").invoke(kotlinCompileTask)
                    }.getOrNull()
                    if (ktLibs != null) {
                        task.compileClasspath.from(ktLibs)
                    }
                }

                if (javaCompileTask != null) {
                    task.dependsOn(javaCompileTask)
                    task.classDirectories.from(javaCompileTask.destinationDirectory)
                    task.compileClasspath.from(javaCompileTask.classpath)
                }
            }

            deployTask.configure { task ->
                if (sdkDir != null) {
                    task.androidSdkPath.set(sdkDir.absolutePath)
                }
                task.manifestFiles.set(manifestFilePaths)
                task.resourceDirs.set(resourceDirPaths)
                task.buildFiles.set(buildFilePaths)
            }

            exportSpecTask.configure { task ->
                task.kotlinSourceDirs.set(ktSourceDirs)
                task.javaSourceDirs.set(javaSourceDirs)
                task.manifestFiles.set(manifestFilePaths)
                task.resourceDirs.set(resourceDirPaths)
                task.buildFiles.set(buildFilePaths)
                task.driftManifestInputs.from(manifestFilePaths)
                task.driftResourceInputs.from(resourceDirPaths)
                task.driftBuildFileInputs.from(buildFilePaths)
                task.javaSourceCompatibility.set(javaSrcCompat)
                task.javaTargetCompatibility.set(javaTargetCompat)
                task.jvmTarget.set(kotlinOptionsInfo.jvmTarget)
                task.kotlinVersion.set(kotlinOptionsInfo.kotlinVersion)
                task.kotlinModuleName.set(kotlinOptionsInfo.moduleName)
                task.kotlinCompilerArgs.set(kotlinOptionsInfo.compilerArgs)

                if (sdkDir != null) {
                    task.androidSdkDirPath.set(sdkDir.absolutePath)
                }
                if (androidJarFile != null && androidJarFile.isFile) {
                    task.androidJarPath.set(androidJarFile.absolutePath)
                }
                if (d8JarFile != null && d8JarFile.isFile) {
                    task.d8JarPath.set(d8JarFile.absolutePath)
                }

                if (kotlinCompileTask != null) {
                    val ktDestDir = runCatching {
                        kotlinCompileTask.javaClass.getMethod("getDestinationDirectory")
                            .invoke(kotlinCompileTask) as? DirectoryProperty
                    }.getOrNull()
                    if (ktDestDir != null) {
                        task.kotlinClassesDir.set(ktDestDir.map { it.asFile.absolutePath })
                    } else {
                        task.kotlinClassesDir.set(
                            project.layout.buildDirectory.dir("tmp/kotlin-classes/$variantName")
                                .map { it.asFile.absolutePath }
                        )
                    }
                    val ktLibs = runCatching {
                        kotlinCompileTask.javaClass.getMethod("getLibraries").invoke(kotlinCompileTask)
                    }.getOrNull()
                    if (ktLibs != null) {
                        task.compileClasspath.from(ktLibs)
                    }
                } else {
                    task.kotlinClassesDir.set("")
                }

                if (javaCompileTask != null) {
                    task.javaClassesDir.set(javaCompileTask.destinationDirectory.map { it.asFile.absolutePath })
                    task.compileClasspath.from(javaCompileTask.classpath)
                } else if (androidExt != null) {
                    task.javaClassesDir.set(
                        project.layout.buildDirectory
                            .dir("intermediates/javac/$variantName/compile${variantCap}JavaWithJavac/classes")
                            .map { it.asFile.absolutePath }
                    )
                } else {
                    task.javaClassesDir.set(
                        project.layout.buildDirectory.dir("classes/java/main").map { it.asFile.absolutePath }
                    )
                }
            }
        }
    }

    private fun maybeAutoAddRuntime(project: Project, ext: FlashFtcExtension) {
        if (!ext.autoAddRuntime.get()) return
        val debugImpl = project.configurations.findByName(DEBUG_IMPLEMENTATION_CONFIG) ?: return
        if (hasFlashRuntimeDependency(project)) return

        val coord = ext.runtimeCoordinate.get().trim()
        if (coord.isEmpty()) return

        project.dependencies.add(debugImpl.name, coord)
        project.logger.info(
            "FlashFTC: Auto-added {}('{}') to {} (excluded from release builds).",
            debugImpl.name,
            coord,
            project.path,
        )
    }

    private fun resolveManifestFiles(project: Project, variant: String): List<String> {
        val candidates = LinkedHashSet<File>()
        val androidExt = project.extensions.findByName("android")
        if (androidExt != null) {
            val sourceSets = runCatching {
                androidExt.javaClass.getMethod("getSourceSets").invoke(androidExt)
            }.getOrNull()
            if (sourceSets != null) {
                for (ssName in listOf("main", variant).distinct()) {
                    val ss = runCatching {
                        sourceSets.javaClass.getMethod("findByName", String::class.java).invoke(sourceSets, ssName)
                    }.getOrNull() ?: continue
                    val manifest = runCatching { ss.javaClass.getMethod("getManifest").invoke(ss) }.getOrNull()
                    val srcFile = runCatching {
                        manifest?.javaClass?.getMethod("getSrcFile")?.invoke(manifest) as? File
                    }.getOrNull()
                    if (srcFile != null) candidates.add(srcFile)
                }
            }
        }
        candidates.add(project.file("src/main/AndroidManifest.xml"))
        if (variant.isNotBlank() && variant != "main") {
            candidates.add(project.file("src/$variant/AndroidManifest.xml"))
        }

        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (file in candidates) {
            if (!file.isFile) continue
            val canonical = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            if (seen.add(canonical)) {
                out.add(file.absolutePath)
            }
        }
        return out
    }

    private fun resolveResourceDirs(project: Project, variant: String): List<String> {
        val candidates = LinkedHashSet<File>()
        val androidExt = project.extensions.findByName("android")
        if (androidExt != null) {
            val sourceSets = runCatching {
                androidExt.javaClass.getMethod("getSourceSets").invoke(androidExt)
            }.getOrNull()
            if (sourceSets != null) {
                for (ssName in listOf("main", variant).distinct()) {
                    val ss = runCatching {
                        sourceSets.javaClass.getMethod("findByName", String::class.java).invoke(sourceSets, ssName)
                    }.getOrNull() ?: continue
                    candidates.addAll(
                        extractSrcDirsFromDirectorySet(
                            runCatching { ss.javaClass.getMethod("getRes").invoke(ss) }.getOrNull()
                        )
                    )
                    candidates.addAll(
                        extractSrcDirsFromDirectorySet(
                            runCatching { ss.javaClass.getMethod("getAssets").invoke(ss) }.getOrNull()
                        )
                    )
                }
            }
        }
        candidates.add(project.file("src/main/res"))
        candidates.add(project.file("src/main/assets"))
        if (variant.isNotBlank() && variant != "main") {
            candidates.add(project.file("src/$variant/res"))
            candidates.add(project.file("src/$variant/assets"))
        }

        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (dir in candidates) {
            if (!dir.isDirectory) continue
            val canonical = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            if (seen.add(canonical)) {
                out.add(dir.absolutePath)
            }
        }
        return out
    }

    private data class KotlinOptionsSnapshot(
        val jvmTarget: String,
        val kotlinVersion: String,
        val moduleName: String,
        val compilerArgs: List<String>,
    )

    private fun resolveSourceDirs(
        project: Project,
        variant: String,
        hasKotlin: Boolean,
    ): Pair<List<String>, List<String>> {
        val javaDirs = LinkedHashSet<File>()
        val kotlinDirs = LinkedHashSet<File>()

        val androidExt = project.extensions.findByName("android")
        if (androidExt != null) {
            val sourceSets = runCatching {
                androidExt.javaClass.getMethod("getSourceSets").invoke(androidExt)
            }.getOrNull()
            if (sourceSets != null) {
                for (ssName in listOf("main", variant).distinct()) {
                    val ss = runCatching {
                        sourceSets.javaClass.getMethod("findByName", String::class.java).invoke(sourceSets, ssName)
                    }.getOrNull() ?: continue

                    val javaSrcDirs = extractSrcDirsFromDirectorySet(
                        runCatching { ss.javaClass.getMethod("getJava").invoke(ss) }.getOrNull()
                    )
                    javaDirs.addAll(javaSrcDirs)
                    if (hasKotlin) {
                        // On Android Kotlin projects, .kt files commonly live alongside .java in src/main/java
                        kotlinDirs.addAll(javaSrcDirs)
                        val ktSrcDirs = extractSrcDirsFromDirectorySet(
                            runCatching { ss.javaClass.getMethod("getKotlin").invoke(ss) }.getOrNull()
                        )
                        kotlinDirs.addAll(ktSrcDirs)
                    }
                }
            }
        }

        if (hasKotlin) {
            val kotlinExt = project.extensions.findByName("kotlin")
            if (kotlinExt != null) {
                val sourceSets = runCatching {
                    kotlinExt.javaClass.getMethod("getSourceSets").invoke(kotlinExt)
                }.getOrNull()
                if (sourceSets != null) {
                    for (ssName in listOf("main", variant).distinct()) {
                        val ss = runCatching {
                            sourceSets.javaClass.getMethod("findByName", String::class.java).invoke(sourceSets, ssName)
                        }.getOrNull() ?: continue
                        val ktSrcDirs = extractSrcDirsFromDirectorySet(
                            runCatching { ss.javaClass.getMethod("getKotlin").invoke(ss) }.getOrNull()
                        )
                        kotlinDirs.addAll(ktSrcDirs)
                    }
                }
            }
        }

        // Plain Gradle Java plugin sourceSets fallback
        if (javaDirs.isEmpty()) {
            val javaSourceSets = project.extensions.findByName("sourceSets")
            if (javaSourceSets != null) {
                val mainSs = runCatching {
                    javaSourceSets.javaClass.getMethod("findByName", String::class.java).invoke(javaSourceSets, "main")
                }.getOrNull()
                if (mainSs != null) {
                    val javaSrcDirs = extractSrcDirsFromDirectorySet(
                        runCatching { mainSs.javaClass.getMethod("getJava").invoke(mainSs) }.getOrNull()
                    )
                    javaDirs.addAll(javaSrcDirs)
                    if (hasKotlin) {
                        kotlinDirs.addAll(javaSrcDirs)
                    }
                }
            }
        }

        // Standard FTC/Android directory defaults if no extension sourceSets were found
        if (javaDirs.isEmpty()) {
            javaDirs.add(project.file("src/main/java"))
            javaDirs.add(project.file("src/$variant/java"))
        }
        if (hasKotlin) {
            kotlinDirs.add(project.file("src/main/kotlin"))
            kotlinDirs.add(project.file("src/$variant/kotlin"))
            kotlinDirs.addAll(javaDirs)
        }

        val ktPaths = if (hasKotlin) kotlinDirs.map { it.absolutePath }.distinct() else emptyList()
        val javaPaths = javaDirs.map { it.absolutePath }.distinct()
        return ktPaths to javaPaths
    }

    private fun extractSrcDirsFromDirectorySet(dirSet: Any?): List<File> {
        if (dirSet == null) return emptyList()
        val raw = runCatching {
            dirSet.javaClass.getMethod("getSrcDirs").invoke(dirSet) as? Collection<*>
        }.getOrNull() ?: runCatching {
            dirSet.javaClass.getMethod("getDirectories").invoke(dirSet) as? Collection<*>
        }.getOrNull() ?: return emptyList()

        val result = ArrayList<File>(raw.size)
        for (item in raw) {
            when (item) {
                is File -> result.add(item)
                is String -> result.add(File(item))
            }
        }
        return result
    }

    private fun resolveJavaCompatibility(
        javaCompileTask: JavaCompile?,
        androidExt: Any?,
        isSource: Boolean,
    ): String {
        val fromTask = if (isSource) {
            javaCompileTask?.sourceCompatibility
        } else {
            javaCompileTask?.targetCompatibility
        }?.takeIf { it.isNotBlank() }
        if (fromTask != null) return fromTask

        if (androidExt != null) {
            val fromAndroid = runCatching {
                val compileOpts = androidExt.javaClass.getMethod("getCompileOptions").invoke(androidExt)
                val getter = if (isSource) "getSourceCompatibility" else "getTargetCompatibility"
                compileOpts?.javaClass?.getMethod(getter)?.invoke(compileOpts)?.toString()
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (fromAndroid != null) return fromAndroid
        }
        return "1.8"
    }

    private fun extractKotlinOptions(
        project: Project,
        variant: String,
        kotlinCompileTask: Task?,
        kotlinExt: Any?,
        fallbackJvmTarget: String,
    ): KotlinOptionsSnapshot {
        var jvmTarget: String? = null
        var moduleName: String? = null
        val compilerArgs = LinkedHashSet<String>()

        if (kotlinCompileTask != null) {
            val compilerOptions = runCatching {
                kotlinCompileTask.javaClass.getMethod("getCompilerOptions").invoke(kotlinCompileTask)
            }.getOrNull()

            if (compilerOptions != null) {
                jvmTarget = runCatching {
                    val prop = compilerOptions.javaClass.getMethod("getJvmTarget").invoke(compilerOptions) as? Property<*>
                    val targetEnum = prop?.orNull ?: return@runCatching null
                    targetEnum.javaClass.getMethod("getTarget").invoke(targetEnum) as? String
                }.getOrNull()

                moduleName = runCatching {
                    val prop = compilerOptions.javaClass.getMethod("getModuleName").invoke(compilerOptions) as? Property<*>
                    prop?.orNull?.toString()
                }.getOrNull()

                runCatching {
                    @Suppress("UNCHECKED_CAST")
                    val prop = compilerOptions.javaClass.getMethod("getFreeCompilerArgs")
                        .invoke(compilerOptions) as? ListProperty<String>
                    prop?.orNull?.forEach { if (it.isNotBlank()) compilerArgs.add(it) }
                }

                runCatching {
                    @Suppress("UNCHECKED_CAST")
                    val prop = compilerOptions.javaClass.getMethod("getOptIn")
                        .invoke(compilerOptions) as? ListProperty<String>
                    prop?.orNull?.forEach { opt ->
                        if (opt.isNotBlank()) compilerArgs.add("-opt-in=$opt")
                    }
                }

                runCatching {
                    val prop = compilerOptions.javaClass.getMethod("getLanguageVersion").invoke(compilerOptions) as? Property<*>
                    val ver = prop?.orNull?.let { it.javaClass.getMethod("getVersion").invoke(it) as? String }
                    if (!ver.isNullOrBlank()) compilerArgs.add("-language-version=$ver")
                }

                runCatching {
                    val prop = compilerOptions.javaClass.getMethod("getApiVersion").invoke(compilerOptions) as? Property<*>
                    val ver = prop?.orNull?.let { it.javaClass.getMethod("getVersion").invoke(it) as? String }
                    if (!ver.isNullOrBlank()) compilerArgs.add("-api-version=$ver")
                }
            }

            // Legacy kotlinOptions fallback for older Kotlin Gradle Plugin versions
            if (jvmTarget.isNullOrBlank() || compilerArgs.isEmpty()) {
                val legacyOpts = runCatching {
                    kotlinCompileTask.javaClass.getMethod("getKotlinOptions").invoke(kotlinCompileTask)
                }.getOrNull()
                if (legacyOpts != null) {
                    if (jvmTarget.isNullOrBlank()) {
                        jvmTarget = runCatching {
                            legacyOpts.javaClass.getMethod("getJvmTarget").invoke(legacyOpts) as? String
                        }.getOrNull()
                    }
                    if (compilerArgs.isEmpty()) {
                        runCatching {
                            @Suppress("UNCHECKED_CAST")
                            val rawArgs = legacyOpts.javaClass.getMethod("getFreeCompilerArgs")
                                .invoke(legacyOpts) as? List<String>
                            rawArgs?.forEach { if (it.isNotBlank()) compilerArgs.add(it) }
                        }
                    }
                }
            }
        }

        val kotlinVersion = runCatching {
            val prop = kotlinExt?.javaClass?.getMethod("getCompilerVersion")?.invoke(kotlinExt) as? Property<*>
            prop?.orNull?.toString()
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching {
                kotlinExt?.javaClass?.getMethod("getCoreLibrariesVersion")?.invoke(kotlinExt) as? String
            }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: kotlinCompileTask?.javaClass?.`package`?.implementationVersion?.takeIf { it.isNotBlank() }
            ?: ""

        val defaultModuleName = "${project.rootProject.name}_${project.name}_$variant"
            .replace(Regex("[^A-Za-z0-9._-]"), "_")

        return KotlinOptionsSnapshot(
            jvmTarget = jvmTarget?.takeIf { it.isNotBlank() } ?: fallbackJvmTarget,
            kotlinVersion = kotlinVersion,
            moduleName = moduleName?.takeIf { it.isNotBlank() } ?: defaultModuleName,
            compilerArgs = compilerArgs.toList(),
        )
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
        internal const val DEFAULT_PLUGIN_GROUP = "com.flashftc"
        internal const val DEFAULT_PLUGIN_VERSION = "0.5.0"
        internal const val RUNTIME_ARTIFACT_NAME = "flashftc-runtime"
        internal const val DEBUG_IMPLEMENTATION_CONFIG = "debugImplementation"

        private val RUNTIME_CHECK_CONFIGS = listOf(
            "implementation",
            "debugImplementation",
            "api",
            "debugApi",
            "runtimeOnly",
            "debugRuntimeOnly",
        )

        private val FLASH_TASK_NAMES = setOf(
            "flashExportSpec",
            "flashDex",
            "flashDeploy",
            "flashLoad",
            "flashStatus",
            "flashConnectWifi",
            "flashClear",
            "flashInitIde",
        )

        private val DEPLOY_TASK_NAMES = setOf(
            "flashDeploy",
            "flashLoad",
        )

        internal fun resolvePluginGroup(): String {
            val fromResource = runCatching {
                FlashFtcPlugin::class.java.classLoader
                    ?.getResourceAsStream("META-INF/flashftc/plugin.properties")
                    ?.use { input ->
                        val props = Properties()
                        props.load(input)
                        props.getProperty("group")?.trim()
                    }
            }.getOrNull()?.takeIf { it.isNotEmpty() && !it.startsWith("\${") }
            if (fromResource != null) return fromResource

            return DEFAULT_PLUGIN_GROUP
        }

        internal fun resolvePluginVersion(): String {
            val fromResource = runCatching {
                FlashFtcPlugin::class.java.classLoader
                    ?.getResourceAsStream("META-INF/flashftc/plugin.properties")
                    ?.use { input ->
                        val props = Properties()
                        props.load(input)
                        props.getProperty("version")?.trim()
                    }
            }.getOrNull()?.takeIf { it.isNotEmpty() && !it.startsWith("\${") }
            if (fromResource != null) return fromResource

            val fromManifest = FlashFtcPlugin::class.java.`package`?.implementationVersion
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (fromManifest != null) return fromManifest

            return DEFAULT_PLUGIN_VERSION
        }

        internal fun hasFlashRuntimeDependency(project: Project): Boolean {
            val configs = LinkedHashSet<Configuration>()
            for (cfgName in RUNTIME_CHECK_CONFIGS) {
                val cfg = project.configurations.findByName(cfgName) ?: continue
                configs.add(cfg)
                configs.addAll(cfg.hierarchy)
            }
            return configs.any { cfg ->
                cfg.dependencies.any { dep -> dep.name == RUNTIME_ARTIFACT_NAME }
            }
        }

        internal fun isFlashOnlyInvocation(taskNames: List<String>): Boolean {
            if (taskNames.isEmpty()) return false
            return taskNames.all { raw ->
                val simpleName = raw.substringAfterLast(':')
                simpleName in FLASH_TASK_NAMES
            }
        }

        internal fun isDeployInvocation(taskNames: List<String>): Boolean {
            if (taskNames.isEmpty()) return false
            return taskNames.any { raw ->
                val simpleName = raw.substringAfterLast(':')
                simpleName in DEPLOY_TASK_NAMES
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
