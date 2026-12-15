package com.flashftc.gradle

import com.flashftc.protocol.MiniJson
import java.io.File
import java.security.MessageDigest

/**
 * Deterministic structural snapshot of base-APK-only inputs that cannot be hot-reloaded via DEX
 * swapping: external Gradle dependencies, `AndroidManifest.xml`, `res/` & `assets/`, `@Pinned`
 * / `pinnedClasses` `.class` files, and Gradle build files.
 */
internal data class BaseDriftSnapshot(
    val dependenciesHash: String,
    val manifestHash: String,
    val resourcesHash: String,
    val pinnedClassesHash: String,
    val buildFilesHash: String = "",
    val pinnedClassHashes: Map<String, String> = emptyMap(),
    val manifestFileHashes: Map<String, String> = emptyMap(),
    val resourceFileTokens: Map<String, String> = emptyMap(),
)

/**
 * Persisted baseline stored in `build/intermediates/flashftc/base-apk-baseline.json`, keyed by
 * the Control Hub's `RuntimeStatus.baseApkFingerprint`. Shared byte-for-byte with `flashd`.
 */
internal data class BaseApkBaseline(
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
            "pinnedClassHashes" to LinkedHashMap(pinnedClassHashes.toSortedMap()),
            "manifestFileHashes" to LinkedHashMap(manifestFileHashes.toSortedMap()),
            "resourceFileTokens" to LinkedHashMap(resourceFileTokens.toSortedMap()),
            "recordedAtMs" to recordedAtMs,
        )
    )

    companion object {
        const val SCHEMA_VERSION: Int = 1

        fun fromJson(json: String): BaseApkBaseline? {
            return runCatching {
                val map = MiniJson.parseObject(json)
                val fingerprint = (map["baseApkFingerprint"] as? String)?.takeIf { it.isNotBlank() }
                    ?: return null
                BaseApkBaseline(
                    schemaVersion = (map["schemaVersion"] as? Number)?.toInt() ?: SCHEMA_VERSION,
                    baseApkFingerprint = fingerprint,
                    dependenciesHash = (map["dependenciesHash"] as? String).orEmpty(),
                    manifestHash = (map["manifestHash"] as? String).orEmpty(),
                    resourcesHash = (map["resourcesHash"] as? String).orEmpty(),
                    pinnedClassesHash = (map["pinnedClassesHash"] as? String).orEmpty(),
                    buildFilesHash = (map["buildFilesHash"] as? String).orEmpty(),
                    pinnedClassHashes = stringMap(map, "pinnedClassHashes"),
                    manifestFileHashes = stringMap(map, "manifestFileHashes"),
                    resourceFileTokens = stringMap(map, "resourceFileTokens"),
                    recordedAtMs = (map["recordedAtMs"] as? Number)?.toLong() ?: 0L,
                )
            }.getOrNull()
        }

        private fun stringMap(map: Map<String, Any?>, key: String): Map<String, String> {
            @Suppress("UNCHECKED_CAST")
            val raw = (map[key] as? Map<String, Any?>) ?: return emptyMap()
            val out = LinkedHashMap<String, String>(raw.size)
            for ((k, v) in raw) {
                if (v is String) out[k] = v
            }
            return out
        }
    }
}

internal enum class DriftStatus {
    SKIPPED,
    BASELINE_RECORDED,
    BASELINE_UPDATED,
    CLEAN,
    DRIFT_DETECTED,
}

internal data class DriftEvaluation(
    val status: DriftStatus,
    val reasons: List<String> = emptyList(),
) {
    val hasDrift: Boolean get() = status == DriftStatus.DRIFT_DETECTED && reasons.isNotEmpty()
}

/**
 * Fast (<2 ms) detector for base-APK-only changes (`@Pinned` / `pinnedClasses`,
 * `AndroidManifest.xml`, `src/main/res/` & `src/main/assets/`, and external Gradle dependencies).
 *
 * Baseline snapshots are keyed by the Control Hub's `baseApkFingerprint` in
 * `build/intermediates/flashftc/base-apk-baseline.json`:
 * - On first deploy or after a fresh `installDebug` (new `baseApkFingerprint`), the baseline is
 *   recorded/updated automatically with zero warnings.
 * - While `baseApkFingerprint` is unchanged, any structural hash mismatch emits an actionable
 *   plain-ASCII warning naming the exact changed class/file/reason without overwriting the
 *   baseline (so reverting the edit clears the warning immediately).
 */
internal object BaseApkDriftDetector {
    const val BASELINE_FILE_NAME: String = "base-apk-baseline.json"

    /** Files up to 64 KB are content-hashed so reverting edits (changing mtime) never triggers false positives. */
    const val SMALL_RESOURCE_CONTENT_HASH_MAX_BYTES: Long = 65_536L

    private const val MAX_NAMED_ITEMS_IN_WARNING: Int = 5
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun baselineFile(payloadDir: File): File = File(payloadDir, BASELINE_FILE_NAME)

    fun loadBaseline(baselineFile: File): BaseApkBaseline? {
        if (!baselineFile.isFile) return null
        return runCatching { BaseApkBaseline.fromJson(baselineFile.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveBaseline(baselineFile: File, baseline: BaseApkBaseline) {
        DeltaStateStore.writeAtomically(baselineFile, baseline.toJson().toByteArray(Charsets.UTF_8))
    }

    /**
     * Computes `dependenciesHash`: sorted `(filename, size, lastModified)` of deduplicated
     * external compileClasspath files, excluding TeamCode's own class directories, `android.jar`,
     * and any module-own generated jars under [excludedParentDirs] (such as `:TeamCode`'s own
     * `build/intermediates/.../R.jar`, which AGP rewrites whenever `res/` is touched & reverted).
     */
    fun computeDependenciesHash(
        classpathFiles: Collection<File>,
        excludedEntries: Collection<File> = emptyList(),
        excludedParentDirs: Collection<File> = emptyList(),
    ): String {
        val excludedCanonicals = HashSet<String>(excludedEntries.size * 2)
        for (ex in excludedEntries) {
            excludedCanonicals.add(canonicalPathOf(ex))
        }
        val excludedDirCanonicals = ArrayList<String>(excludedParentDirs.size)
        val seenExcludedDirs = HashSet<String>(excludedParentDirs.size * 2)
        for (dir in excludedParentDirs) {
            val canonical = canonicalPathOf(dir)
            if (seenExcludedDirs.add(canonical)) {
                excludedDirCanonicals.add(canonical)
            }
        }

        val seenCanonicals = HashSet<String>(classpathFiles.size * 2)
        val entries = ArrayList<String>(classpathFiles.size)
        for (file in classpathFiles) {
            if (!file.isFile) continue
            val canonical = canonicalPathOf(file)
            if (canonical in excludedCanonicals) continue
            if (excludedDirCanonicals.any { isUnderDirectory(canonical, it) }) continue
            if (seenCanonicals.add(canonical)) {
                entries.add("${file.name}\t${file.length()}\t${file.lastModified()}")
            }
        }
        if (entries.isEmpty()) return ""
        entries.sort()
        return sha256Lines(entries)
    }

    /**
     * Resolves `:TeamCode`'s own build directory paths (`<projectDir>/build`, custom `buildDir`,
     * and `<payloadDir>`'s `build` ancestor when `<payloadDir>` is `<buildDir>/intermediates/flashftc`)
     * so module-own generated artifacts like `R.jar` are excluded from `dependenciesHash`.
     */
    fun resolveModuleBuildDirs(
        projectDir: File? = null,
        buildDir: File? = null,
        payloadDir: File? = null,
    ): List<File> {
        val out = ArrayList<File>(3)
        val seen = HashSet<String>()
        fun addIfUnique(dir: File?) {
            if (dir == null) return
            val canonical = canonicalPathOf(dir)
            if (seen.add(canonical)) {
                out.add(dir)
            }
        }
        if (projectDir != null) {
            addIfUnique(File(projectDir, "build"))
        }
        addIfUnique(buildDir)
        if (payloadDir != null) {
            val intermediates = payloadDir.parentFile
            if (intermediates != null && intermediates.name == "intermediates") {
                addIfUnique(intermediates.parentFile)
            }
        }
        return out
    }

    internal fun isUnderDirectory(fileCanonical: String, dirCanonical: String): Boolean {
        val normalizedDir = dirCanonical.trimEnd(File.separatorChar)
        if (normalizedDir.isEmpty()) return false
        return fileCanonical == normalizedDir || fileCanonical.startsWith("$normalizedDir${File.separatorChar}")
    }

    /**
     * Computes `manifestHash` and per-file SHA-256 map across `AndroidManifest.xml` file(s).
     */
    fun computeManifestSnapshot(
        projectDir: File,
        variant: String = "debug",
        configuredManifestFiles: Collection<String> = emptyList(),
    ): Pair<String, Map<String, String>> {
        val candidates = ArrayList<File>(configuredManifestFiles.size + 2)
        for (raw in configuredManifestFiles) {
            if (raw.isNotBlank()) candidates.add(File(raw))
        }
        candidates.add(File(projectDir, "src/main/AndroidManifest.xml"))
        if (variant.isNotBlank() && variant != "main") {
            candidates.add(File(projectDir, "src/$variant/AndroidManifest.xml"))
        }

        val seen = HashSet<String>()
        val perFile = LinkedHashMap<String, String>()
        val digest = MessageDigest.getInstance("SHA-256")
        for (file in candidates) {
            if (!file.isFile) continue
            val canonical = canonicalPathOf(file)
            if (!seen.add(canonical)) continue
            val relPath = relativePath(projectDir, file)
            perFile[relPath] = sha256File(file, digest)
        }
        if (perFile.isEmpty()) return "" to emptyMap()
        val sorted = LinkedHashMap(perFile.toSortedMap())
        val lines = sorted.entries.map { "${it.key}\t${it.value}" }
        return sha256Lines(lines, digest) to sorted
    }

    /**
     * Computes `resourcesHash` and per-file token map across `res/` and `assets/` directories.
     * Small files (<= 64 KB) use content SHA-256 to eliminate revert/checkout mtime false positives;
     * large files (> 64 KB) use `(size, lastModified)` for sub-millisecond hot-path speed.
     */
    fun computeResourcesSnapshot(
        projectDir: File,
        variant: String = "debug",
        configuredResourceDirs: Collection<String> = emptyList(),
    ): Pair<String, Map<String, String>> {
        val candidateDirs = ArrayList<File>(configuredResourceDirs.size + 4)
        for (raw in configuredResourceDirs) {
            if (raw.isNotBlank()) candidateDirs.add(File(raw))
        }
        candidateDirs.add(File(projectDir, "src/main/res"))
        candidateDirs.add(File(projectDir, "src/main/assets"))
        if (variant.isNotBlank() && variant != "main") {
            candidateDirs.add(File(projectDir, "src/$variant/res"))
            candidateDirs.add(File(projectDir, "src/$variant/assets"))
        }

        val seenDirs = HashSet<String>()
        val seenFiles = HashSet<String>()
        val perFile = LinkedHashMap<String, String>()
        val digest = MessageDigest.getInstance("SHA-256")

        for (dir in candidateDirs) {
            if (!dir.isDirectory) continue
            val dirCanonical = canonicalPathOf(dir)
            if (!seenDirs.add(dirCanonical)) continue
            dir.walkTopDown()
                .filter { it.isFile }
                .forEach { file ->
                    val fileCanonical = canonicalPathOf(file)
                    if (!seenFiles.add(fileCanonical)) return@forEach
                    val relPath = relativePath(projectDir, file)
                    val size = file.length()
                    val token = if (size <= SMALL_RESOURCE_CONTENT_HASH_MAX_BYTES) {
                        "sha256:${sha256File(file, digest)}"
                    } else {
                        "meta:$size:${file.lastModified()}"
                    }
                    perFile[relPath] = token
                }
        }
        if (perFile.isEmpty()) return "" to emptyMap()
        val sorted = LinkedHashMap(perFile.toSortedMap())
        val lines = sorted.entries.map { "${it.key}\t${it.value}" }
        return sha256Lines(lines, digest) to sorted
    }

    /**
     * Computes `pinnedClassesHash`: sorted `(binaryName, sha256)` of all `@Pinned` / `pinnedClasses`
     * `.class` files.
     */
    fun computePinnedClassesHash(pinnedClassHashes: Map<String, String>): String {
        if (pinnedClassHashes.isEmpty()) return ""
        val lines = pinnedClassHashes.toSortedMap().entries.map { "${it.key}\t${it.value}" }
        return sha256Lines(lines)
    }

    /**
     * Computes `buildFilesHash` across Gradle build scripts (`build.gradle`, `build.dependencies.gradle`, etc.).
     */
    fun computeBuildFilesHash(
        rootProjectDir: File,
        configuredBuildFiles: Collection<String>,
    ): String {
        val seen = HashSet<String>()
        val perFile = LinkedHashMap<String, String>()
        val digest = MessageDigest.getInstance("SHA-256")
        for (raw in configuredBuildFiles) {
            if (raw.isBlank()) continue
            val file = File(raw)
            if (!file.isFile) continue
            val canonical = canonicalPathOf(file)
            if (!seen.add(canonical)) continue
            val relPath = relativePath(rootProjectDir, file)
            perFile[relPath] = sha256File(file, digest)
        }
        if (perFile.isEmpty()) return ""
        val lines = perFile.toSortedMap().entries.map { "${it.key}\t${it.value}" }
        return sha256Lines(lines, digest)
    }

    /**
     * Resolves existing Gradle build scripts in module & root directories for export into `project-spec.json`.
     */
    fun resolveExistingBuildFiles(rootProjectDir: File, projectDir: File): List<String> {
        val candidates = listOf(
            File(projectDir, "build.gradle"),
            File(projectDir, "build.gradle.kts"),
            File(rootProjectDir, "build.dependencies.gradle"),
            File(rootProjectDir, "build.common.gradle"),
            File(rootProjectDir, "build.gradle"),
            File(rootProjectDir, "build.gradle.kts"),
            File(rootProjectDir, "settings.gradle"),
            File(rootProjectDir, "settings.gradle.kts"),
        )
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (file in candidates) {
            if (!file.isFile) continue
            val canonical = canonicalPathOf(file)
            if (seen.add(canonical)) {
                out.add(file.absolutePath)
            }
        }
        return out
    }

    /**
     * Builds a complete [BaseDriftSnapshot] from precomputed `dependenciesHash` & `pinnedClassHashes`
     * (from `class-snapshots.json` or live scan) plus live `AndroidManifest.xml`, `res/`/`assets/`,
     * and Gradle build files.
     */
    fun computeSnapshot(
        rootProjectDir: File,
        projectDir: File,
        variant: String,
        dependenciesHash: String,
        pinnedClassHashes: Map<String, String>,
        configuredManifestFiles: Collection<String> = emptyList(),
        configuredResourceDirs: Collection<String> = emptyList(),
        configuredBuildFiles: Collection<String> = emptyList(),
    ): BaseDriftSnapshot {
        val (manifestHash, manifestMap) = computeManifestSnapshot(projectDir, variant, configuredManifestFiles)
        val (resourcesHash, resourceMap) = computeResourcesSnapshot(projectDir, variant, configuredResourceDirs)
        val pinnedHash = computePinnedClassesHash(pinnedClassHashes)
        val buildFiles = if (configuredBuildFiles.isNotEmpty()) {
            configuredBuildFiles
        } else {
            resolveExistingBuildFiles(rootProjectDir, projectDir)
        }
        val buildFilesHash = computeBuildFilesHash(rootProjectDir, buildFiles)
        return BaseDriftSnapshot(
            dependenciesHash = dependenciesHash,
            manifestHash = manifestHash,
            resourcesHash = resourcesHash,
            pinnedClassesHash = pinnedHash,
            buildFilesHash = buildFilesHash,
            pinnedClassHashes = LinkedHashMap(pinnedClassHashes.toSortedMap()),
            manifestFileHashes = manifestMap,
            resourceFileTokens = resourceMap,
        )
    }

    /**
     * Evaluates [current] against the persisted baseline for [baseApkFingerprint].
     *
     * - If [baseApkFingerprint] is null/blank: skips cleanly without touching disk.
     * - If no baseline exists yet or [baseApkFingerprint] changed (after a new `installDebug`):
     *   writes the new baseline and returns no warnings.
     * - If [baseApkFingerprint] matches and any tracked hash changed: returns specific reasons
     *   without overwriting the baseline.
     */
    fun evaluateAndUpdateBaseline(
        baselineFile: File,
        baseApkFingerprint: String?,
        current: BaseDriftSnapshot,
        checkBuildFiles: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): DriftEvaluation {
        val fingerprint = baseApkFingerprint?.trim().orEmpty()
        if (fingerprint.isEmpty()) {
            return DriftEvaluation(DriftStatus.SKIPPED)
        }

        val existing = loadBaseline(baselineFile)
        if (existing == null || existing.baseApkFingerprint != fingerprint) {
            saveBaseline(
                baselineFile,
                BaseApkBaseline(
                    baseApkFingerprint = fingerprint,
                    dependenciesHash = current.dependenciesHash,
                    manifestHash = current.manifestHash,
                    resourcesHash = current.resourcesHash,
                    pinnedClassesHash = current.pinnedClassesHash,
                    buildFilesHash = current.buildFilesHash,
                    pinnedClassHashes = current.pinnedClassHashes,
                    manifestFileHashes = current.manifestFileHashes,
                    resourceFileTokens = current.resourceFileTokens,
                    recordedAtMs = nowMs,
                ),
            )
            return DriftEvaluation(
                status = if (existing == null) DriftStatus.BASELINE_RECORDED else DriftStatus.BASELINE_UPDATED,
            )
        }

        val reasons = ArrayList<String>()

        if (current.pinnedClassesHash != existing.pinnedClassesHash) {
            val changedPinned = diffMapKeys(existing.pinnedClassHashes, current.pinnedClassHashes)
            if (changedPinned.isNotEmpty()) {
                reasons.add("@Pinned class changed: ${formatNameList(changedPinned)}")
            } else {
                reasons.add("@Pinned classes changed")
            }
        }

        if (current.manifestHash != existing.manifestHash) {
            val changedManifests = diffMapKeys(existing.manifestFileHashes, current.manifestFileHashes)
            if (changedManifests.isNotEmpty()) {
                reasons.add("AndroidManifest.xml changed (${formatNameList(changedManifests)})")
            } else {
                reasons.add("AndroidManifest.xml changed")
            }
        }

        if (current.resourcesHash != existing.resourcesHash) {
            val changedResources = diffMapKeys(existing.resourceFileTokens, current.resourceFileTokens)
            if (changedResources.isNotEmpty()) {
                reasons.add("res/ or assets/ changed (${formatNameList(changedResources)})")
            } else {
                reasons.add("res/ or assets/ changed")
            }
        }

        if (current.dependenciesHash != existing.dependenciesHash) {
            reasons.add("Gradle dependencies changed")
        }

        if (checkBuildFiles && current.buildFilesHash != existing.buildFilesHash) {
            reasons.add("Gradle build files changed")
        }

        return if (reasons.isEmpty()) {
            DriftEvaluation(DriftStatus.CLEAN)
        } else {
            DriftEvaluation(DriftStatus.DRIFT_DETECTED, reasons)
        }
    }

    /**
     * Formats a crisp, plain-ASCII, actionable warning banner for `flashDeploy` output.
     */
    fun formatWarningLines(reasons: List<String>, modulePath: String = ":TeamCode"): List<String> {
        if (reasons.isEmpty()) return emptyList()
        val installTask = if (modulePath == ":" || modulePath.isBlank()) {
            ":installDebug"
        } else {
            "${modulePath.removeSuffix(":")}:installDebug"
        }
        val lines = ArrayList<String>(reasons.size + 2)
        lines.add("WARNING: Full APK reinstall required -- base-APK-only inputs changed since last installDebug:")
        for (reason in reasons) {
            lines.add("  - $reason")
        }
        lines.add("  Run `./gradlew $installTask` (or Android Studio Run) once to update the base APK.")
        return lines
    }

    internal fun diffMapKeys(baseline: Map<String, String>, current: Map<String, String>): List<String> {
        val changed = LinkedHashSet<String>()
        for ((key, value) in current) {
            if (baseline[key] != value) changed.add(key)
        }
        for (key in baseline.keys) {
            if (key !in current) changed.add(key)
        }
        return changed.sorted()
    }

    private fun formatNameList(names: List<String>): String {
        if (names.size <= MAX_NAMED_ITEMS_IN_WARNING) {
            return names.joinToString(", ")
        }
        val head = names.take(MAX_NAMED_ITEMS_IN_WARNING).joinToString(", ")
        return "$head (+${names.size - MAX_NAMED_ITEMS_IN_WARNING} more)"
    }

    private fun sha256File(file: File, digest: MessageDigest): String {
        digest.reset()
        file.inputStream().use { input ->
            val buf = ByteArray(8 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return toHex(digest.digest())
    }

    internal fun sha256Lines(
        lines: List<String>,
        digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    ): String {
        if (lines.isEmpty()) return ""
        digest.reset()
        for (line in lines) {
            digest.update(line.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
        }
        return toHex(digest.digest())
    }

    private fun toHex(hash: ByteArray): String {
        val chars = CharArray(hash.size * 2)
        var i = 0
        for (b in hash) {
            val v = b.toInt() and 0xFF
            chars[i++] = HEX_CHARS[v ushr 4]
            chars[i++] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    internal fun relativePath(baseDir: File, file: File): String {
        val baseCanonical = runCatching { baseDir.canonicalFile }.getOrElse { baseDir.absoluteFile }
        val fileCanonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
        val rel = runCatching { fileCanonical.toRelativeString(baseCanonical) }.getOrNull()
        val chosen = if (rel != null && !rel.startsWith("..") && !File(rel).isAbsolute) {
            rel
        } else {
            fileCanonical.path
        }
        return chosen.replace('\\', '/')
    }

    private fun canonicalPathOf(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
}
