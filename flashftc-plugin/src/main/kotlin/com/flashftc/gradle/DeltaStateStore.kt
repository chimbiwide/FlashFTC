package com.flashftc.gradle

import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.MiniJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Tracks the last generation deployed to the Control Hub so subsequent edits can emit
 * tiny hash-chained delta DEX overlays (`delta.dex` + `delta-manifest.json`).
 */
internal data class DeltaState(
    val baseGenId: String,
    val baseSha256: String,
    val deltaDepth: Int,
    val minApi: Int,
    val configHash: String,
    val baseClassSnapshots: Map<String, String>,
) {
    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "schemaVersion" to 1,
            "baseGenId" to baseGenId,
            "baseSha256" to baseSha256,
            "deltaDepth" to deltaDepth,
            "minApi" to minApi,
            "configHash" to configHash,
            "baseClassSnapshots" to LinkedHashMap(baseClassSnapshots.toSortedMap()),
        )
    )

    companion object {
        fun fromJson(json: String): DeltaState? {
            return runCatching {
                val map = MiniJson.parseObject(json)
                val baseGenId = (map["baseGenId"] as? String)?.takeIf { it.isNotBlank() } ?: return null
                val baseSha256 = (map["baseSha256"] as? String)?.takeIf { it.isNotBlank() } ?: return null
                val deltaDepth = (map["deltaDepth"] as? Number)?.toInt() ?: 0
                val minApi = (map["minApi"] as? Number)?.toInt() ?: return null
                val configHash = (map["configHash"] as? String).orEmpty()
                @Suppress("UNCHECKED_CAST")
                val rawSnapshots = (map["baseClassSnapshots"] as? Map<String, Any?>) ?: return null
                val snapshots = LinkedHashMap<String, String>(rawSnapshots.size)
                for ((k, v) in rawSnapshots) {
                    if (v is String) {
                        snapshots[k] = v
                    }
                }
                DeltaState(
                    baseGenId = baseGenId,
                    baseSha256 = baseSha256,
                    deltaDepth = deltaDepth,
                    minApi = minApi,
                    configHash = configHash,
                    baseClassSnapshots = snapshots,
                )
            }.getOrNull()
        }
    }
}

/**
 * Snapshot of the most recently built classes & pre-indexed FTC annotations produced by `flashDex`,
 * allowing `flashDeploy` to:
 * 1. Lazily materialize a full merged `payload.dex` from `dex-cache` on `DELTA_BASE_MISMATCH`.
 * 2. Update `delta-state.json` cleanly after either a delta or full deploy succeeds.
 */
internal data class BuildClassSnapshots(
    val minApi: Int,
    val configHash: String,
    val mergedKey: String,
    val fullPayloadFresh: Boolean,
    val sourceModule: String,
    val hotReloadPackages: List<String>,
    val pinnedClasses: List<String>,
    val pinnedPackages: List<String>,
    val opModeClasses: List<String>,
    val registrarClasses: List<String>,
    val beforeReloadClasses: List<String>,
    val afterReloadClasses: List<String>,
    val hardwareClasses: List<String>,
    val panelsConfigClasses: List<String> = emptyList(),
    val pedroTunerClasses: List<String> = emptyList(),
    val ftcDashboardConfigClasses: List<String> = emptyList(),
    val pinnedClassHashes: Map<String, String> = emptyMap(),
    val dependenciesHash: String = "",
    val classes: Map<String, String>,
) {
    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "schemaVersion" to 1,
            "minApi" to minApi,
            "configHash" to configHash,
            "mergedKey" to mergedKey,
            "fullPayloadFresh" to fullPayloadFresh,
            "sourceModule" to sourceModule,
            "hotReloadPackages" to hotReloadPackages,
            "pinnedClasses" to pinnedClasses,
            "pinnedPackages" to pinnedPackages,
            "opModeClasses" to opModeClasses,
            "registrarClasses" to registrarClasses,
            "beforeReloadClasses" to beforeReloadClasses,
            "afterReloadClasses" to afterReloadClasses,
            "hardwareClasses" to hardwareClasses,
            "panelsConfigClasses" to panelsConfigClasses,
            "pedroTunerClasses" to pedroTunerClasses,
            "ftcDashboardConfigClasses" to ftcDashboardConfigClasses,
            "pinnedClassHashes" to LinkedHashMap(pinnedClassHashes.toSortedMap()),
            "dependenciesHash" to dependenciesHash,
            "classes" to LinkedHashMap(classes.toSortedMap()),
        )
    )

    companion object {
        fun fromJson(json: String): BuildClassSnapshots? {
            return runCatching {
                val map = MiniJson.parseObject(json)
                val minApi = (map["minApi"] as? Number)?.toInt() ?: return null
                @Suppress("UNCHECKED_CAST")
                val rawClasses = (map["classes"] as? Map<String, Any?>) ?: return null
                val classes = LinkedHashMap<String, String>(rawClasses.size)
                for ((k, v) in rawClasses) {
                    if (v is String) classes[k] = v
                }
                @Suppress("UNCHECKED_CAST")
                val rawPinnedHashes = (map["pinnedClassHashes"] as? Map<String, Any?>).orEmpty()
                val pinnedClassHashes = LinkedHashMap<String, String>(rawPinnedHashes.size)
                for ((k, v) in rawPinnedHashes) {
                    if (v is String) pinnedClassHashes[k] = v
                }
                BuildClassSnapshots(
                    minApi = minApi,
                    configHash = (map["configHash"] as? String).orEmpty(),
                    mergedKey = (map["mergedKey"] as? String).orEmpty(),
                    fullPayloadFresh = (map["fullPayloadFresh"] as? Boolean) ?: true,
                    sourceModule = (map["sourceModule"] as? String) ?: ":TeamCode",
                    hotReloadPackages = stringList(map, "hotReloadPackages"),
                    pinnedClasses = stringList(map, "pinnedClasses"),
                    pinnedPackages = stringList(map, "pinnedPackages"),
                    opModeClasses = stringList(map, "opModeClasses"),
                    registrarClasses = stringList(map, "registrarClasses"),
                    beforeReloadClasses = stringList(map, "beforeReloadClasses"),
                    afterReloadClasses = stringList(map, "afterReloadClasses"),
                    hardwareClasses = stringList(map, "hardwareClasses"),
                    panelsConfigClasses = stringList(map, "panelsConfigClasses"),
                    pedroTunerClasses = stringList(map, "pedroTunerClasses"),
                    ftcDashboardConfigClasses = stringList(map, "ftcDashboardConfigClasses"),
                    pinnedClassHashes = pinnedClassHashes,
                    dependenciesHash = (map["dependenciesHash"] as? String).orEmpty(),
                    classes = classes,
                )
            }.getOrNull()
        }

        private fun stringList(map: Map<String, Any?>, key: String): List<String> =
            (map[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
    }
}

internal object DeltaStateStore {
    const val MAX_DELTA_DEPTH: Int = 8
    const val MAX_DELTA_CLASSES: Int = 16
    const val DELTA_DEX_FILE_NAME: String = "delta.dex"
    const val DELTA_MANIFEST_FILE_NAME: String = "delta-manifest.json"
    const val DELTA_STATE_FILE_NAME: String = "delta-state.json"
    const val CLASS_SNAPSHOTS_FILE_NAME: String = "class-snapshots.json"

    fun computeConfigHash(
        minApi: Int,
        sourceModule: String,
        hotReloadPackages: List<String>,
        pinnedClasses: List<String>,
        pinnedPackages: List<String>,
    ): String {
        val canonical = buildString {
            append("minApi=").append(minApi).append('\n')
            append("module=").append(sourceModule).append('\n')
            append("hot=").append(hotReloadPackages.joinToString(",")).append('\n')
            append("pinnedCls=").append(pinnedClasses.sorted().joinToString(",")).append('\n')
            append("pinnedPkg=").append(pinnedPackages.sorted().joinToString(",")).append('\n')
        }
        return FlashConstants.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    fun loadDeltaState(payloadDir: File): DeltaState? {
        val file = File(payloadDir, DELTA_STATE_FILE_NAME)
        if (!file.isFile) return null
        return runCatching { DeltaState.fromJson(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveDeltaState(payloadDir: File, state: DeltaState) {
        writeAtomically(File(payloadDir, DELTA_STATE_FILE_NAME), state.toJson().toByteArray(Charsets.UTF_8))
    }

    fun loadBuildSnapshots(payloadDir: File): BuildClassSnapshots? {
        val file = File(payloadDir, CLASS_SNAPSHOTS_FILE_NAME)
        if (!file.isFile) return null
        return runCatching { BuildClassSnapshots.fromJson(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveBuildSnapshots(payloadDir: File, snapshots: BuildClassSnapshots) {
        writeAtomically(File(payloadDir, CLASS_SNAPSHOTS_FILE_NAME), snapshots.toJson().toByteArray(Charsets.UTF_8))
    }

    fun deleteDeltaPayload(payloadDir: File) {
        File(payloadDir, DELTA_DEX_FILE_NAME).delete()
        File(payloadDir, DELTA_MANIFEST_FILE_NAME).delete()
    }

    fun clearAllDeltaState(payloadDir: File) {
        File(payloadDir, DELTA_STATE_FILE_NAME).delete()
        deleteDeltaPayload(payloadDir)
    }

    fun writeAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }
    }
}
