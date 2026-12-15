package com.flashftc.daemon

import com.flashftc.protocol.MiniJson
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Snapshot of base-APK-only structural inputs computed in <2 ms during `flashd` deploys.
 *
 * Hash formats and JSON schema match `flashftc-plugin`'s `BaseApkDriftDetector` byte-for-byte
 * so Gradle `:TeamCode:flashDeploy` and warm `flashd` share `base-apk-baseline.json` seamlessly
 * with zero false positives.
 */
data class BaseApkDriftSnapshot(
    val dependenciesHash: String,
    val manifestHash: String,
    val resourcesHash: String,
    val pinnedClassesHash: String,
    val buildFilesHash: String,
    val pinnedClassHashes: Map<String, String> = emptyMap(),
    val manifestFileHashes: Map<String, String> = emptyMap(),
    val resourceFileTokens: Map<String, String> = emptyMap(),
) {
    fun matches(baseline: BaseApkDriftBaseline): Boolean =
        dependenciesHash == baseline.dependenciesHash &&
            manifestHash == baseline.manifestHash &&
            resourcesHash == baseline.resourcesHash &&
            pinnedClassesHash == baseline.pinnedClassesHash &&
            (baseline.buildFilesHash.isEmpty() || buildFilesHash.isEmpty() || buildFilesHash == baseline.buildFilesHash)
}

data class BaseApkDriftBaseline(
    val schemaVersion: Int = SCHEMA_VERSION,
    val baseApkFingerprint: String,
    val dependenciesHash: String,
    val manifestHash: String,
    val resourcesHash: String,
    val pinnedClassesHash: String,
    val buildFilesHash: String = "",
    val pinnedClassHashes: Map<String, String> = emptyMap(),
    val manifestFileHashes: Map<String, String> = emptyMap(),
    val resourceFileTokens: Map<String, String> = emptyMap(),
    val recordedAtMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "schemaVersion" to schemaVersion,
            "baseApkFingerprint" to baseApkFingerprint,
            "dependenciesHash" to dependenciesHash,
            "manifestHash" to manifestHash,
            "resourcesHash" to resourcesHash,
            "pinnedClassesHash" to pinnedClassesHash,
            "buildFilesHash" to buildFilesHash,
            "pinnedClassHashes" to pinnedClassHashes,
            "manifestFileHashes" to manifestFileHashes,
            "resourceFileTokens" to resourceFileTokens,
            "recordedAtMs" to recordedAtMs,
        )
    )

    companion object {
        const val SCHEMA_VERSION: Int = 1

        fun fromJson(json: String): BaseApkDriftBaseline? {
            return try {
                val map = MiniJson.parseObject(json)
                val fp = (map["baseApkFingerprint"] as? String)?.trim().orEmpty()
                if (fp.isEmpty()) return null
                BaseApkDriftBaseline(
                    schemaVersion = (map["schemaVersion"] as? Number)?.toInt() ?: SCHEMA_VERSION,
                    baseApkFingerprint = fp,
                    dependenciesHash = (map["dependenciesHash"] as? String).orEmpty(),
                    manifestHash = (map["manifestHash"] as? String).orEmpty(),
                    resourcesHash = (map["resourcesHash"] as? String).orEmpty(),
                    pinnedClassesHash = (map["pinnedClassesHash"] as? String).orEmpty(),
                    buildFilesHash = (map["buildFilesHash"] as? String).orEmpty(),
                    pinnedClassHashes = map.stringMap("pinnedClassHashes"),
                    manifestFileHashes = map.stringMap("manifestFileHashes"),
                    resourceFileTokens = map.stringMap("resourceFileTokens"),
                    recordedAtMs = (map["recordedAtMs"] as? Number)?.toLong() ?: 0L,
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun Map<String, Any?>.stringMap(key: String): Map<String, String> {
            val raw = this[key] as? Map<*, *> ?: return emptyMap()
            val out = LinkedHashMap<String, String>(raw.size)
            for ((k, v) in raw) {
                if (k is String && v is String) {
                    out[k] = v
                }
            }
            return out
        }
    }
}

object BaseApkDriftChecker {
    private const val SMALL_RESOURCE_HASH_LIMIT_BYTES: Long = 65_536L
    private const val DEFAULT_BASELINE_FILE_NAME: String = "base-apk-baseline.json"

    private val MODULE_BUILD_FILE_NAMES = listOf(
        "build.gradle",
        "build.gradle.kts",
    )

    private val ROOT_BUILD_FILE_NAMES = listOf(
        "build.dependencies.gradle",
        "build.common.gradle",
        "build.gradle",
        "build.gradle.kts",
        "settings.gradle",
        "settings.gradle.kts",
    )

    fun resolveBaselineFile(spec: ProjectSpec): File {
        val configured = spec.baselineFile.trim()
        return if (configured.isNotEmpty()) {
            File(configured)
        } else {
            File(spec.payloadDir, DEFAULT_BASELINE_FILE_NAME)
        }
    }

    fun readBaseline(file: File): BaseApkDriftBaseline? {
        if (!file.isFile) return null
        return runCatching {
            BaseApkDriftBaseline.fromJson(file.readText(StandardCharsets.UTF_8))
        }.getOrNull()
    }

    fun writeBaseline(file: File, baseline: BaseApkDriftBaseline) {
        val bytes = (baseline.toJson() + "\n").toByteArray(StandardCharsets.UTF_8)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(bytes)
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    /**
     * Computes all 5 structural base-APK hashes in <2 ms:
     * 1. `dependenciesHash` (external compileClasspath jar metadata)
     * 2. `manifestHash` (`AndroidManifest.xml` content SHA-256)
     * 3. `resourcesHash` (`res/` & `assets/` file content SHA-256 <=64 KB or size+mtime >64 KB)
     * 4. `pinnedClassesHash` (in-memory `@Pinned` / `pinnedClasses` `.class` SHA-256)
     * 5. `buildFilesHash` (`build.gradle*` / `build.dependencies.gradle` / `settings.gradle*` content SHA-256)
     */
    fun computeSnapshot(
        spec: ProjectSpec,
        allAnalyzedClasses: Collection<AnalyzedClass>,
        pinnedClassNames: Set<String>,
        digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    ): BaseApkDriftSnapshot {
        val projectDir = File(spec.projectDir)
        val rootDir = File(spec.rootProjectDir.ifBlank { projectDir.parentFile?.absolutePath ?: spec.projectDir })

        val dependenciesHash = computeDependenciesHash(spec, digest)
        val (manifestHash, manifestFileHashes) = computeManifestHash(spec, projectDir, digest)
        val (resourcesHash, resourceFileTokens) = computeResourcesHash(spec, projectDir, digest)
        val (pinnedClassesHash, pinnedClassHashes) = computePinnedClassesHash(
            allAnalyzedClasses = allAnalyzedClasses,
            pinnedClassNames = pinnedClassNames,
            fallbackHash = spec.pinnedClassesHash,
            digest = digest,
        )
        val buildFilesHash = computeBuildFilesHash(spec, projectDir, rootDir, digest)

        return BaseApkDriftSnapshot(
            dependenciesHash = dependenciesHash,
            manifestHash = manifestHash,
            resourcesHash = resourcesHash,
            pinnedClassesHash = pinnedClassesHash,
            buildFilesHash = buildFilesHash,
            pinnedClassHashes = pinnedClassHashes,
            manifestFileHashes = manifestFileHashes,
            resourceFileTokens = resourceFileTokens,
        )
    }

    /**
     * Evaluates [snapshot] against [baselineFile] for the Control Hub's live [baseApkFingerprint].
     *
     * - If [baseApkFingerprint] is null/blank: returns empty warnings without writing a baseline.
     * - If no baseline exists OR `baseline.baseApkFingerprint != baseApkFingerprint`: records a
     *   fresh baseline keyed to [baseApkFingerprint] and returns empty warnings.
     * - If `baseline.baseApkFingerprint == baseApkFingerprint`: compares all hashes and returns
     *   actionable plain-ASCII drift warnings without overwriting the baseline (so reverting
     *   the edit clears the warning automatically!).
     */
    fun evaluateAndSyncBaseline(
        baselineFile: File,
        baseApkFingerprint: String?,
        snapshot: BaseApkDriftSnapshot,
        existingBaseline: BaseApkDriftBaseline? = readBaseline(baselineFile),
    ): List<String> {
        val liveFp = baseApkFingerprint?.trim().orEmpty()
        if (liveFp.isEmpty()) return emptyList()

        if (existingBaseline == null || existingBaseline.baseApkFingerprint != liveFp) {
            writeBaseline(
                baselineFile,
                BaseApkDriftBaseline(
                    baseApkFingerprint = liveFp,
                    dependenciesHash = snapshot.dependenciesHash,
                    manifestHash = snapshot.manifestHash,
                    resourcesHash = snapshot.resourcesHash,
                    pinnedClassesHash = snapshot.pinnedClassesHash,
                    buildFilesHash = snapshot.buildFilesHash,
                    pinnedClassHashes = snapshot.pinnedClassHashes,
                    manifestFileHashes = snapshot.manifestFileHashes,
                    resourceFileTokens = snapshot.resourceFileTokens,
                ),
            )
            return emptyList()
        }

        return diffBaseline(existingBaseline, snapshot)
    }

    fun diffBaseline(baseline: BaseApkDriftBaseline, current: BaseApkDriftSnapshot): List<String> {
        val warnings = ArrayList<String>(4)

        if (current.pinnedClassesHash != baseline.pinnedClassesHash) {
            val changed = diffMapKeys(baseline.pinnedClassHashes, current.pinnedClassHashes)
            if (changed.isNotEmpty()) {
                val label = if (changed.size == 1) "@Pinned class changed" else "@Pinned classes changed"
                warnings.add("$label: ${formatSampleList(changed)}")
            } else {
                warnings.add("@Pinned class bytecode changed")
            }
        }

        if (current.manifestHash != baseline.manifestHash) {
            val changed = diffMapKeys(baseline.manifestFileHashes, current.manifestFileHashes)
            if (changed.isNotEmpty()) {
                warnings.add("AndroidManifest.xml changed: ${formatSampleList(changed)}")
            } else {
                warnings.add("AndroidManifest.xml changed")
            }
        }

        if (current.resourcesHash != baseline.resourcesHash) {
            val changed = diffMapKeys(baseline.resourceFileTokens, current.resourceFileTokens)
            if (changed.isNotEmpty()) {
                warnings.add("res/ or assets/ changed: ${formatSampleList(changed)}")
            } else {
                warnings.add("res/ or assets/ changed")
            }
        }

        val depsChanged = current.dependenciesHash != baseline.dependenciesHash
        if (depsChanged) {
            warnings.add("Gradle dependencies changed (compileClasspath differs from base APK)")
        }

        if (!depsChanged &&
            baseline.buildFilesHash.isNotEmpty() &&
            current.buildFilesHash.isNotEmpty() &&
            current.buildFilesHash != baseline.buildFilesHash
        ) {
            warnings.add("Gradle build script changed (build.gradle / build.dependencies.gradle)")
        }

        return warnings
    }

    private fun computeDependenciesHash(spec: ProjectSpec, digest: MessageDigest): String {
        val excluded = buildSet {
            for (raw in listOf(spec.kotlinClassesDir, spec.javaClassesDir, spec.androidJar)) {
                val trimmed = raw.trim()
                if (trimmed.isNotEmpty()) add(canonicalPath(File(trimmed)))
            }
        }
        val excludedBuildDirs = buildList {
            if (spec.projectDir.isNotBlank()) {
                add(canonicalNioPath(File(spec.projectDir, "build")))
            }
            if (spec.payloadDir.isNotBlank()) {
                val payload = File(spec.payloadDir)
                if (payload.name == "flashftc" && payload.parentFile?.name == "intermediates") {
                    payload.parentFile?.parentFile?.let { add(canonicalNioPath(it)) }
                }
            }
        }
        val seen = LinkedHashSet<String>()
        val lines = ArrayList<String>(spec.compileClasspath.size)
        for (raw in spec.compileClasspath) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val f = File(trimmed)
            if (!f.isFile) continue
            val canon = canonicalPath(f)
            if (canon in excluded) continue
            val nioCanon = canonicalNioPath(f)
            if (excludedBuildDirs.any { nioCanon.startsWith(it) }) continue
            if (!seen.add(canon)) continue
            lines.add("${f.name}\t${f.length()}\t${f.lastModified()}")
        }
        return if (lines.isNotEmpty()) {
            hashCanonicalLines(lines, digest)
        } else {
            spec.dependenciesHash
        }
    }

    private fun computeManifestHash(
        spec: ProjectSpec,
        projectDir: File,
        digest: MessageDigest,
    ): Pair<String, Map<String, String>> {
        val candidates = LinkedHashSet<File>()
        for (raw in spec.manifestFiles) {
            if (raw.isNotBlank()) candidates.add(File(raw))
        }
        candidates.add(File(projectDir, "src/main/AndroidManifest.xml"))
        if (spec.variant.isNotBlank()) {
            candidates.add(File(projectDir, "src/${spec.variant}/AndroidManifest.xml"))
        }

        val seen = LinkedHashSet<String>()
        val fileHashes = LinkedHashMap<String, String>()
        val lines = ArrayList<String>()
        for (file in candidates) {
            if (!file.isFile) continue
            val canon = canonicalPath(file)
            if (!seen.add(canon)) continue
            val rel = relativeSlashPath(projectDir, file)
            val sha = BytecodeAbiAnalyzer.sha256Hex(digest, file.readBytes())
            fileHashes[rel] = sha
            lines.add("$rel\t$sha")
        }
        if (lines.isEmpty()) return "" to emptyMap()
        val sortedMap = LinkedHashMap<String, String>(fileHashes.size)
        for (k in fileHashes.keys.sorted()) sortedMap[k] = fileHashes.getValue(k)
        return hashCanonicalLines(lines, digest) to sortedMap
    }

    private fun computeResourcesHash(
        spec: ProjectSpec,
        projectDir: File,
        digest: MessageDigest,
    ): Pair<String, Map<String, String>> {
        val dirCandidates = LinkedHashSet<File>()
        for (raw in spec.resourceDirs) {
            if (raw.isNotBlank()) dirCandidates.add(File(raw))
        }
        dirCandidates.add(File(projectDir, "src/main/res"))
        dirCandidates.add(File(projectDir, "src/main/assets"))
        if (spec.variant.isNotBlank()) {
            dirCandidates.add(File(projectDir, "src/${spec.variant}/res"))
            dirCandidates.add(File(projectDir, "src/${spec.variant}/assets"))
        }

        val seenDirs = LinkedHashSet<String>()
        val seenFiles = LinkedHashSet<String>()
        val tokens = LinkedHashMap<String, String>()
        val lines = ArrayList<String>()

        for (dir in dirCandidates) {
            if (!dir.isDirectory) continue
            val dirCanon = canonicalPath(dir)
            if (!seenDirs.add(dirCanon)) continue
            dir.walkTopDown()
                .filter { it.isFile }
                .forEach { file ->
                    val fileCanon = canonicalPath(file)
                    if (!seenFiles.add(fileCanon)) return@forEach
                    val rel = relativeSlashPath(projectDir, file)
                    val len = file.length()
                    val token = if (len <= SMALL_RESOURCE_HASH_LIMIT_BYTES) {
                        "sha256:${BytecodeAbiAnalyzer.sha256Hex(digest, file.readBytes())}"
                    } else {
                        "meta:$len:${file.lastModified()}"
                    }
                    tokens[rel] = token
                    lines.add("$rel\t$token")
                }
        }
        if (lines.isEmpty()) return "" to emptyMap()
        val sortedMap = LinkedHashMap<String, String>(tokens.size)
        for (k in tokens.keys.sorted()) sortedMap[k] = tokens.getValue(k)
        return hashCanonicalLines(lines, digest) to sortedMap
    }

    private fun computePinnedClassesHash(
        allAnalyzedClasses: Collection<AnalyzedClass>,
        pinnedClassNames: Set<String>,
        fallbackHash: String,
        digest: MessageDigest,
    ): Pair<String, Map<String, String>> {
        val hashes = LinkedHashMap<String, String>()
        for (cls in allAnalyzedClasses) {
            if (cls.binaryName in pinnedClassNames) {
                hashes.putIfAbsent(cls.binaryName, cls.contentSha256)
            }
        }
        if (hashes.isEmpty()) {
            return (if (pinnedClassNames.isEmpty()) "" else fallbackHash) to emptyMap()
        }
        val sortedKeys = hashes.keys.sorted()
        val sortedMap = LinkedHashMap<String, String>(sortedKeys.size)
        val lines = ArrayList<String>(sortedKeys.size)
        for (name in sortedKeys) {
            val sha = hashes.getValue(name)
            sortedMap[name] = sha
            lines.add("$name\t$sha")
        }
        return hashCanonicalLines(lines, digest) to sortedMap
    }

    private fun computeBuildFilesHash(
        spec: ProjectSpec,
        projectDir: File,
        rootDir: File,
        digest: MessageDigest,
    ): String {
        val candidates = if (spec.buildFiles.isNotEmpty()) {
            spec.buildFiles.filter { it.isNotBlank() }.map(::File)
        } else {
            buildList {
                for (name in MODULE_BUILD_FILE_NAMES) add(File(projectDir, name))
                for (name in ROOT_BUILD_FILE_NAMES) add(File(rootDir, name))
            }
        }

        val seen = LinkedHashSet<String>()
        val perFile = LinkedHashMap<String, String>()
        for (file in candidates) {
            if (!file.isFile) continue
            val canon = canonicalPath(file)
            if (!seen.add(canon)) continue
            val rel = relativeSlashPath(rootDir, file)
            perFile[rel] = BytecodeAbiAnalyzer.sha256Hex(digest, file.readBytes())
        }
        if (perFile.isEmpty()) return spec.buildFilesHash
        val lines = perFile.toSortedMap().entries.map { "${it.key}\t${it.value}" }
        return hashCanonicalLines(lines, digest)
    }

    internal fun hashCanonicalLines(
        lines: List<String>,
        digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    ): String {
        if (lines.isEmpty()) return ""
        val sorted = lines.sorted()
        val sb = StringBuilder(sorted.sumOf { it.length + 1 })
        for (line in sorted) {
            sb.append(line).append('\n')
        }
        return BytecodeAbiAnalyzer.sha256Hex(digest, sb.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun diffMapKeys(oldMap: Map<String, String>, newMap: Map<String, String>): List<String> {
        val changed = LinkedHashSet<String>()
        for ((k, newVal) in newMap) {
            if (oldMap[k] != newVal) changed.add(k)
        }
        for (k in oldMap.keys) {
            if (k !in newMap) changed.add("$k (removed)")
        }
        return changed.sorted()
    }

    private fun formatSampleList(items: List<String>): String {
        return if (items.size <= 3) {
            items.joinToString(", ")
        } else {
            "${items[0]}, ${items[1]}, ${items[2]} (+${items.size - 3} more)"
        }
    }

    private fun relativeSlashPath(baseDir: File, file: File): String {
        return try {
            val baseCanon = baseDir.canonicalFile.toPath()
            val fileCanon = file.canonicalFile.toPath()
            if (fileCanon.startsWith(baseCanon)) {
                baseCanon.relativize(fileCanon).toString().replace('\\', '/')
            } else {
                fileCanon.toString().replace('\\', '/')
            }
        } catch (_: Exception) {
            file.absolutePath.replace('\\', '/')
        }
    }

    private fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    private fun canonicalNioPath(file: File): java.nio.file.Path =
        runCatching { file.canonicalFile.toPath() }.getOrElse { file.absoluteFile.toPath().normalize() }
}
