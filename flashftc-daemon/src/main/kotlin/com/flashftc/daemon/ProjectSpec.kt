package com.flashftc.daemon

import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.MiniJson
import java.io.File

/**
 * Snapshot of an FTC module's Gradle compilation and FlashFTC configuration exported by
 * `:TeamCode:flashExportSpec` into `build/intermediates/flashftc/project-spec.json`.
 *
 * `flashd` loads this once and auto-reloads whenever the file's mtime/size changes, eliminating
 * Gradle CLI & configuration overhead from the hot edit-deploy loop.
 */
data class ProjectSpec(
    val schemaVersion: Int = 1,
    val rootProjectDir: String,
    val projectDir: String,
    val modulePath: String = ":TeamCode",
    val variant: String = "debug",
    val minApi: Int = 24,
    val kotlinSourceDirs: List<String> = emptyList(),
    val javaSourceDirs: List<String> = emptyList(),
    val kotlinClassesDir: String,
    val javaClassesDir: String,
    val dexCacheDir: String,
    val payloadDir: String,
    val compileClasspath: List<String> = emptyList(),
    val androidJar: String = "",
    val androidSdkDir: String = "",
    val d8Jar: String = "",
    val jvmTarget: String = "1.8",
    val kotlinVersion: String = "2.4.10",
    val kotlinModuleName: String = "",
    val kotlinCompilerJar: String = "",
    val kotlinCompilerArgs: List<String> = emptyList(),
    val javaSourceCompatibility: String = "1.8",
    val javaTargetCompatibility: String = "1.8",
    val hotReloadPackages: List<String> = listOf(FlashConstants.DEFAULT_HOT_RELOAD_PACKAGE),
    val pinnedClasses: List<String> = emptyList(),
    val pinnedPackages: List<String> = emptyList(),
    val connectionMode: String = "AUTO",
    val serial: String = "",
    val wifiHost: String = FlashConstants.DEFAULT_WIFI_HOST,
    val wifiPort: Int = FlashConstants.DEFAULT_WIFI_ADB_PORT,
    val autoConnectWifi: Boolean = true,
    val preferUsb: Boolean = true,
    val serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
    val adbPath: String = "",
    val compressPayload: String = "AUTO",
    val forceStopActiveOpMode: Boolean = false,
    val autoLaunchRobotController: Boolean = true,
    val notifyDriverStation: Boolean = true,
    val manifestFiles: List<String> = emptyList(),
    val resourceDirs: List<String> = emptyList(),
    val buildFiles: List<String> = emptyList(),
    val dependenciesHash: String = "",
    val manifestHash: String = "",
    val resourcesHash: String = "",
    val pinnedClassesHash: String = "",
    val buildFilesHash: String = "",
    val baselineFile: String = "",
    val exportedAtMs: Long = 0L,
) {
    /** Deduplicated list of all existing source root directories (`.kt` files often live in `src/main/java`). */
    fun allSourceDirs(): List<File> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<File>()
        for (raw in kotlinSourceDirs + javaSourceDirs) {
            if (raw.isBlank()) continue
            val f = File(raw)
            val key = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            if (seen.add(key) && f.isDirectory) {
                result.add(f)
            }
        }
        return result
    }

    /** Deduplicated list of existing `.java` source root directories. */
    fun existingJavaSourceDirs(): List<File> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<File>()
        for (raw in javaSourceDirs) {
            if (raw.isBlank()) continue
            val f = File(raw)
            val key = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            if (seen.add(key) && f.isDirectory) {
                result.add(f)
            }
        }
        return result
    }

    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "schemaVersion" to schemaVersion,
            "rootProjectDir" to rootProjectDir,
            "projectDir" to projectDir,
            "modulePath" to modulePath,
            "variant" to variant,
            "minApi" to minApi,
            "kotlinSourceDirs" to kotlinSourceDirs,
            "javaSourceDirs" to javaSourceDirs,
            "kotlinClassesDir" to kotlinClassesDir,
            "javaClassesDir" to javaClassesDir,
            "dexCacheDir" to dexCacheDir,
            "payloadDir" to payloadDir,
            "compileClasspath" to compileClasspath,
            "androidJar" to androidJar,
            "androidSdkDir" to androidSdkDir,
            "d8Jar" to d8Jar,
            "jvmTarget" to jvmTarget,
            "kotlinVersion" to kotlinVersion,
            "kotlinModuleName" to kotlinModuleName,
            "kotlinCompilerJar" to kotlinCompilerJar,
            "kotlinCompilerArgs" to kotlinCompilerArgs,
            "javaSourceCompatibility" to javaSourceCompatibility,
            "javaTargetCompatibility" to javaTargetCompatibility,
            "hotReloadPackages" to hotReloadPackages,
            "pinnedClasses" to pinnedClasses,
            "pinnedPackages" to pinnedPackages,
            "connectionMode" to connectionMode,
            "serial" to serial,
            "wifiHost" to wifiHost,
            "wifiPort" to wifiPort,
            "autoConnectWifi" to autoConnectWifi,
            "preferUsb" to preferUsb,
            "serverPort" to serverPort,
            "adbPath" to adbPath,
            "compressPayload" to compressPayload,
            "forceStopActiveOpMode" to forceStopActiveOpMode,
            "autoLaunchRobotController" to autoLaunchRobotController,
            "notifyDriverStation" to notifyDriverStation,
            "manifestFiles" to manifestFiles,
            "resourceDirs" to resourceDirs,
            "buildFiles" to buildFiles,
            "dependenciesHash" to dependenciesHash,
            "manifestHash" to manifestHash,
            "resourcesHash" to resourcesHash,
            "pinnedClassesHash" to pinnedClassesHash,
            "buildFilesHash" to buildFilesHash,
            "baselineFile" to baselineFile,
            "exportedAtMs" to exportedAtMs,
        )
    )

    companion object {
        const val DEFAULT_SPEC_REL_PATH = "build/intermediates/flashftc/project-spec.json"
        const val TEAMCODE_SPEC_REL_PATH = "TeamCode/build/intermediates/flashftc/project-spec.json"

        fun fromFile(file: File): ProjectSpec = fromJson(file.readText(Charsets.UTF_8))

        fun fromJson(json: String): ProjectSpec {
            val map = MiniJson.parseObject(json)
            val projectDir = map.str("projectDir")
            val rootProjectDir = map.str("rootProjectDir").ifBlank {
                File(projectDir).parentFile?.absolutePath ?: projectDir
            }
            val payloadDir = map.str("payloadDir").ifBlank {
                File(projectDir, "build/intermediates/flashftc").absolutePath
            }
            val dexCacheDir = map.str("dexCacheDir").ifBlank {
                File(payloadDir, "dex-cache").absolutePath
            }
            val androidJar = map.str("androidJar")
            val androidSdkDir = map.str("androidSdkDir").ifBlank {
                inferSdkDirFromAndroidJar(androidJar)
            }
            val hotPackages = map.strList("hotReloadPackages").ifEmpty {
                listOf(FlashConstants.DEFAULT_HOT_RELOAD_PACKAGE)
            }
            return ProjectSpec(
                schemaVersion = map.intOr("schemaVersion", 1),
                rootProjectDir = rootProjectDir,
                projectDir = projectDir,
                modulePath = map.strOr("modulePath", ":TeamCode"),
                variant = map.strOr("variant", "debug"),
                minApi = map.intOr("minApi", 24),
                kotlinSourceDirs = map.strList("kotlinSourceDirs"),
                javaSourceDirs = map.strList("javaSourceDirs"),
                kotlinClassesDir = map.str("kotlinClassesDir"),
                javaClassesDir = map.str("javaClassesDir"),
                dexCacheDir = dexCacheDir,
                payloadDir = payloadDir,
                compileClasspath = map.strList("compileClasspath"),
                androidJar = androidJar,
                androidSdkDir = androidSdkDir,
                d8Jar = map.str("d8Jar"),
                jvmTarget = map.strOr("jvmTarget", "1.8"),
                kotlinVersion = map.strOr("kotlinVersion", "2.4.10"),
                kotlinModuleName = map.str("kotlinModuleName"),
                kotlinCompilerJar = map.str("kotlinCompilerJar"),
                kotlinCompilerArgs = map.strList("kotlinCompilerArgs"),
                javaSourceCompatibility = map.strOr("javaSourceCompatibility", "1.8"),
                javaTargetCompatibility = map.strOr("javaTargetCompatibility", "1.8"),
                hotReloadPackages = hotPackages,
                pinnedClasses = map.strList("pinnedClasses"),
                pinnedPackages = map.strList("pinnedPackages"),
                connectionMode = map.strOr("connectionMode", "AUTO"),
                serial = map.str("serial"),
                wifiHost = map.strOr("wifiHost", FlashConstants.DEFAULT_WIFI_HOST),
                wifiPort = map.intOr("wifiPort", FlashConstants.DEFAULT_WIFI_ADB_PORT),
                autoConnectWifi = map.boolOr("autoConnectWifi", true),
                preferUsb = map.boolOr("preferUsb", true),
                serverPort = map.intOr("serverPort", FlashConstants.DEFAULT_SERVER_PORT),
                adbPath = map.str("adbPath"),
                compressPayload = map.strOr("compressPayload", "AUTO"),
                forceStopActiveOpMode = map.boolOr("forceStopActiveOpMode", false),
                autoLaunchRobotController = map.boolOr("autoLaunchRobotController", true),
                notifyDriverStation = map.boolOr("notifyDriverStation", true),
                manifestFiles = map.strList("manifestFiles"),
                resourceDirs = map.strList("resourceDirs"),
                buildFiles = map.strList("buildFiles"),
                dependenciesHash = map.str("dependenciesHash"),
                manifestHash = map.str("manifestHash"),
                resourcesHash = map.str("resourcesHash"),
                pinnedClassesHash = map.str("pinnedClassesHash"),
                buildFilesHash = map.str("buildFilesHash"),
                baselineFile = map.str("baselineFile"),
                exportedAtMs = map.longOr("exportedAtMs", 0L),
            )
        }

        /**
         * Resolves `project-spec.json` from an explicit [specPath] or by probing [projectDir]
         * (either the module directory, the FTC repo root containing `TeamCode/`, or a subdirectory
         * walking up parent directories).
         */
        fun resolveSpecFile(projectDir: String?, specPath: String?): File? {
            if (!specPath.isNullOrBlank()) {
                val explicit = File(specPath)
                if (explicit.isFile) return explicit
            }
            if (projectDir.isNullOrBlank()) return null

            val start = File(projectDir)
            if (start.isFile && start.name.endsWith(".json")) return start

            var cursor: File? = if (start.isDirectory) start else start.parentFile
            var hops = 0
            while (cursor != null && hops < 8) {
                val direct = File(cursor, DEFAULT_SPEC_REL_PATH)
                if (direct.isFile) return direct
                val teamCode = File(cursor, TEAMCODE_SPEC_REL_PATH)
                if (teamCode.isFile) return teamCode
                cursor = cursor.parentFile
                hops++
            }
            return null
        }

        private fun inferSdkDirFromAndroidJar(androidJar: String): String {
            if (androidJar.isBlank()) return ""
            // <sdk>/platforms/android-36/android.jar -> <sdk>
            val jarFile = File(androidJar)
            val platformDir = jarFile.parentFile ?: return ""
            val platformsDir = platformDir.parentFile ?: return ""
            if (platformsDir.name == "platforms") {
                return platformsDir.parentFile?.absolutePath.orEmpty()
            }
            return ""
        }

        private fun Map<String, Any?>.str(key: String): String = (this[key] as? String)?.trim().orEmpty()
        private fun Map<String, Any?>.strOr(key: String, default: String): String =
            (this[key] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: default

        private fun Map<String, Any?>.intOr(key: String, default: Int): Int =
            (this[key] as? Number)?.toInt() ?: default

        private fun Map<String, Any?>.longOr(key: String, default: Long): Long =
            (this[key] as? Number)?.toLong() ?: default

        private fun Map<String, Any?>.boolOr(key: String, default: Boolean): Boolean =
            this[key] as? Boolean ?: default

        private fun Map<String, Any?>.strList(key: String): List<String> =
            (this[key] as? List<*>)?.mapNotNull { (it as? String)?.takeIf { s -> s.isNotEmpty() } } ?: emptyList()
    }
}
