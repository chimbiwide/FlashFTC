package com.flashftc.gradle

import com.flashftc.protocol.MiniJson
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Exports `build/intermediates/flashftc/project-spec.json` containing all source roots, class
 * output directories, resolved compile classpath, Android SDK / D8 paths, compiler flags, and
 * `flashFtc` connection/package configuration so the warm `flashd` daemon can compile and deploy
 * without invoking Gradle on every edit.
 *
 * 100% Gradle 9.1 Configuration Cache compatible (zero `Project` references at execution time)
 * and supports both mixed Kotlin+Java and pure-Java FTC projects.
 */
abstract class FlashExportSpecTask : DefaultTask() {
    @get:Input
    abstract val projectDirPath: Property<String>

    @get:Input
    abstract val rootProjectDirPath: Property<String>

    @get:Input
    abstract val modulePath: Property<String>

    @get:Input
    abstract val variant: Property<String>

    @get:Input
    abstract val minApi: Property<Int>

    @get:Input
    abstract val kotlinSourceDirs: ListProperty<String>

    @get:Input
    abstract val javaSourceDirs: ListProperty<String>

    @get:Input
    abstract val kotlinClassesDir: Property<String>

    @get:Input
    abstract val javaClassesDir: Property<String>

    @get:Input
    abstract val dexCacheDir: Property<String>

    @get:Input
    abstract val payloadDir: Property<String>

    @get:Classpath
    abstract val compileClasspath: ConfigurableFileCollection

    @get:Input
    @get:Optional
    abstract val androidJarPath: Property<String>

    @get:Input
    @get:Optional
    abstract val androidSdkDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val d8JarPath: Property<String>

    @get:Input
    abstract val jvmTarget: Property<String>

    @get:Input
    abstract val kotlinVersion: Property<String>

    @get:Input
    abstract val kotlinModuleName: Property<String>

    @get:Input
    abstract val kotlinCompilerArgs: ListProperty<String>

    @get:Input
    abstract val javaSourceCompatibility: Property<String>

    @get:Input
    abstract val javaTargetCompatibility: Property<String>

    @get:Input
    abstract val hotReloadPackages: ListProperty<String>

    @get:Input
    abstract val pinnedClasses: ListProperty<String>

    @get:Input
    abstract val pinnedPackages: ListProperty<String>

    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    abstract val adbPath: Property<String>

    @get:Input
    abstract val compressPayload: Property<String>

    @get:Input
    abstract val forceStopActiveOpMode: Property<Boolean>

    @get:Input
    abstract val autoLaunchRobotController: Property<Boolean>

    @get:OutputFile
    abstract val specFile: RegularFileProperty

    @TaskAction
    fun exportSpec() {
        val ktClassesPath = kotlinClassesDir.get().trim()
        val javaClassesPath = javaClassesDir.get().trim()
        val androidJar = androidJarPath.orNull?.trim().orEmpty()
        val sdkDirStr = androidSdkDirPath.orNull?.trim().orEmpty()
        val sdkDir = sdkDirStr.takeIf { it.isNotEmpty() }?.let(::File)

        val resolvedD8Jar = d8JarPath.orNull?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }
            ?: DexCompiler.findD8Jar(sdkDir)?.absolutePath.orEmpty()

        val excludedClasspathCanonicals = buildSet {
            for (path in listOf(ktClassesPath, javaClassesPath, androidJar)) {
                if (path.isNotEmpty()) {
                    add(canonicalPathOf(File(path)))
                }
            }
        }

        val resolvedClasspath = ArrayList<String>()
        val seenClasspath = LinkedHashSet<String>()
        for (entry in compileClasspath.files) {
            if (!entry.exists()) continue
            val canonical = canonicalPathOf(entry)
            if (canonical in excludedClasspathCanonicals) continue
            if (seenClasspath.add(canonical)) {
                resolvedClasspath.add(entry.absolutePath)
            }
        }

        val existingKtDirs = filterExistingDirs(kotlinSourceDirs.get())
        val existingJavaDirs = filterExistingDirs(javaSourceDirs.get())

        val specMap = linkedMapOf<String, Any?>(
            "schemaVersion" to SCHEMA_VERSION,
            "projectDir" to projectDirPath.get(),
            "rootProjectDir" to rootProjectDirPath.get(),
            "modulePath" to modulePath.get(),
            "variant" to variant.get(),
            "minApi" to minApi.get(),
            "kotlinSourceDirs" to existingKtDirs,
            "javaSourceDirs" to existingJavaDirs,
            "kotlinClassesDir" to ktClassesPath,
            "javaClassesDir" to javaClassesPath,
            "dexCacheDir" to dexCacheDir.get(),
            "payloadDir" to payloadDir.get(),
            "compileClasspath" to resolvedClasspath,
            "androidJar" to androidJar,
            "androidSdkDir" to sdkDirStr,
            "d8Jar" to resolvedD8Jar,
            "jvmTarget" to jvmTarget.get(),
            "kotlinVersion" to kotlinVersion.get(),
            "kotlinModuleName" to kotlinModuleName.get(),
            "kotlinCompilerArgs" to kotlinCompilerArgs.get(),
            "javaSourceCompatibility" to javaSourceCompatibility.get(),
            "javaTargetCompatibility" to javaTargetCompatibility.get(),
            "hotReloadPackages" to hotReloadPackages.get(),
            "pinnedClasses" to pinnedClasses.get(),
            "pinnedPackages" to pinnedPackages.get(),
            "connectionMode" to connectionMode.get(),
            "serial" to serial.get(),
            "wifiHost" to wifiHost.get(),
            "wifiPort" to wifiPort.get(),
            "autoConnectWifi" to autoConnectWifi.get(),
            "preferUsb" to preferUsb.get(),
            "serverPort" to serverPort.get(),
            "adbPath" to adbPath.get(),
            "compressPayload" to compressPayload.get(),
            "forceStopActiveOpMode" to forceStopActiveOpMode.get(),
            "autoLaunchRobotController" to autoLaunchRobotController.get(),
            "exportedAtMs" to System.currentTimeMillis(),
        )

        val outFile = specFile.get().asFile
        val json = MiniJson.encodeObject(specMap)
        DeltaStateStore.writeAtomically(outFile, json.toByteArray(Charsets.UTF_8))

        logger.lifecycle(
            "FlashFTC project spec exported: {} (module={}, variant={}, ktSrc={}, javaSrc={}, classpath={} entries, d8={})",
            outFile.absolutePath,
            modulePath.get(),
            variant.get(),
            existingKtDirs.size,
            existingJavaDirs.size,
            resolvedClasspath.size,
            if (resolvedD8Jar.isNotEmpty()) File(resolvedD8Jar).name else "auto",
        )
    }

    private fun filterExistingDirs(candidates: List<String>): List<String> {
        val result = ArrayList<String>(candidates.size)
        val seen = LinkedHashSet<String>()
        for (raw in candidates) {
            if (raw.isBlank()) continue
            val dir = File(raw)
            if (!dir.isDirectory) continue
            val canonical = canonicalPathOf(dir)
            if (seen.add(canonical)) {
                result.add(dir.absolutePath)
            }
        }
        return result
    }

    private fun canonicalPathOf(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val SPEC_FILE_NAME: String = "project-spec.json"
    }
}
