package com.flashftc.gradle

import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Incrementally packages compiled TeamCode `.class` files (minus `@Pinned` / `@HotReloadExclude` /
 * `R` / `BuildConfig`) into a compact `payload.dex` + pre-indexed `manifest.json` ready for
 * sub-second hot-loading.
 *
 * Uses `@OutputFile` for `payload.dex` and `manifest.json` while storing the persistent per-class
 * intermediate DEX cache in `@Internal dexCacheDirectory` (`build/intermediates/flashftc/dex-cache/`)
 * so Gradle does not waste time snapshotting or wiping cached per-class `.dex` files.
 */
abstract class FlashDexTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classDirectories: ConfigurableFileCollection

    @get:Classpath
    abstract val compileClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val androidJar: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val androidSdkPath: Property<String>

    @get:Input
    abstract val hotReloadPackages: ListProperty<String>

    @get:Input
    abstract val pinnedPackages: ListProperty<String>

    @get:Input
    abstract val pinnedClasses: ListProperty<String>

    @get:Input
    abstract val minApi: Property<Int>

    @get:Input
    abstract val sourceModulePath: Property<String>

    @get:Input
    abstract val incrementalDex: Property<Boolean>

    @get:Internal
    abstract val outputDirectory: DirectoryProperty

    @get:Internal
    abstract val dexCacheDirectory: DirectoryProperty

    @get:OutputFile
    abstract val payloadDexFile: RegularFileProperty

    @get:OutputFile
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun buildDexPayload() {
        val t0 = System.nanoTime()

        val classDirFiles = classDirectories.files
        val allClassFiles = ArrayList<File>()
        for (dir in classDirFiles) {
            if (!dir.exists()) continue
            if (dir.isFile && dir.name.endsWith(".class")) {
                allClassFiles.add(dir)
            } else if (dir.isDirectory) {
                dir.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".class") }
                    .forEach { allClassFiles.add(it) }
            }
        }

        val hotPkgs = hotReloadPackages.get()
        val scanStart = System.nanoTime()
        val outcome = ClassfileAnnotationScanner.scanAndFilter(
            classFiles = allClassFiles,
            hotReloadPackages = hotPkgs,
            configuredPinnedClasses = pinnedClasses.get().toSet(),
            configuredPinnedPackages = pinnedPackages.get(),
        )
        val scanMs = (System.nanoTime() - scanStart) / 1_000_000L

        if (outcome.includedClasses.isEmpty()) {
            throw IllegalStateException(
                "FlashFTC found 0 hot-reloadable classes in $hotPkgs (scanned ${allClassFiles.size} .class files). " +
                    "Verify flashFtc.hotReloadPackages matches your TeamCode package."
            )
        }

        val outDexFile = payloadDexFile.get().asFile
        val outManifestFile = manifestFile.get().asFile
        val outDir = outDexFile.parentFile.apply { mkdirs() }
        val cacheDir = dexCacheDirectory.orNull?.asFile ?: File(outDir, "dex-cache")
        val workDir = File(outDir, "work")
        val sdkDir = androidSdkPath.orNull?.takeIf { it.isNotBlank() }?.let(::File)

        val compileResult = DexCompiler.compile(
            classes = outcome.includedClasses,
            minApi = minApi.get(),
            androidJar = androidJar.orNull?.asFile,
            classDirectories = classDirFiles,
            classpathFiles = compileClasspath.files,
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = sdkDir,
            incremental = incrementalDex.get(),
        )
        val dexBytes = compileResult.dexBytes
        val stats = compileResult.stats

        val sha256 = FlashConstants.sha256Hex(dexBytes)
        val pinnedSorted = outcome.pinnedClassNames.sorted()
        val pinnedPkgsSorted = pinnedPackages.get().sorted()
        val sourceModule = sourceModulePath.get()

        // Reuse existing output files when cache-hit matches all manifest metadata (avoids churning generationId)
        val existingManifest = if (stats.strategy == "cache-hit" && outDexFile.isFile && outManifestFile.isFile) {
            runCatching { FlashManifest.fromJson(outManifestFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else {
            null
        }
        val manifestUnchanged = existingManifest != null &&
            outDexFile.length() == dexBytes.size.toLong() &&
            existingManifest.sha256 == sha256 &&
            existingManifest.preIndexed &&
            existingManifest.classCount == outcome.includedClasses.size &&
            existingManifest.hotReloadPackages == hotPkgs &&
            existingManifest.pinnedClasses == pinnedSorted &&
            existingManifest.pinnedPackages == pinnedPkgsSorted &&
            existingManifest.sourceModule == sourceModule &&
            existingManifest.opModeClasses == outcome.opModeClasses &&
            existingManifest.registrarClasses == outcome.registrarClasses &&
            existingManifest.beforeReloadClasses == outcome.beforeReloadClasses &&
            existingManifest.afterReloadClasses == outcome.afterReloadClasses &&
            existingManifest.hardwareClasses == outcome.hardwareClasses

        if (!manifestUnchanged) {
            val nowMs = System.currentTimeMillis()
            val generationId = "gen-${nowMs}-${sha256.take(8)}"
            val manifest = FlashManifest(
                generationId = generationId,
                sha256 = sha256,
                dexSizeBytes = dexBytes.size.toLong(),
                classCount = outcome.includedClasses.size,
                buildTimestampMs = nowMs,
                hotReloadPackages = hotPkgs,
                pinnedClasses = pinnedSorted,
                pinnedPackages = pinnedPkgsSorted,
                sourceModule = sourceModule,
                opModeClasses = outcome.opModeClasses,
                registrarClasses = outcome.registrarClasses,
                beforeReloadClasses = outcome.beforeReloadClasses,
                afterReloadClasses = outcome.afterReloadClasses,
                hardwareClasses = outcome.hardwareClasses,
                preIndexed = true,
            )
            outDexFile.writeBytes(dexBytes)
            outManifestFile.writeText(manifest.toJson(), Charsets.UTF_8)
        }

        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        logger.lifecycle(
            "FlashFTC DEX built: {} classes ({} KB, {} OpModes, {} pinned) in {}ms [mode={}, compiled={}/{}, merge={}ms, scan={}ms, sha256={}]",
            outcome.includedClasses.size,
            "%.1f".format(dexBytes.size / 1024.0),
            outcome.opModeClasses.size,
            outcome.pinnedClassNames.size,
            elapsedMs,
            stats.strategy,
            stats.compiledClasses,
            stats.totalClasses,
            stats.mergeMs,
            scanMs,
            sha256.take(12),
        )
    }
}
