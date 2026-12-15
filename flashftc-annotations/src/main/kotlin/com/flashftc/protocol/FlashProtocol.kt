package com.flashftc.protocol

import java.security.MessageDigest

object FlashConstants {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_SERVER_PORT = 18345
    const val DEFAULT_WIFI_HOST = "192.168.43.1"
    const val DEFAULT_WIFI_ADB_PORT = 5555
    const val ROBOT_CONTROLLER_PACKAGE = "com.qualcomm.ftcrobotcontroller"
    const val ROBOT_CONTROLLER_ACTIVITY =
        "org.firstinspires.ftc.robotcontroller.internal.FtcRobotControllerActivity"
    const val STAGED_SDCARD_DIR = "/sdcard/FIRST/flashftc/staged"
    const val DEFAULT_HOT_RELOAD_PACKAGE = "org.firstinspires.ftc.teamcode"

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}

data class FlashManifest(
    val protocolVersion: Int = FlashConstants.PROTOCOL_VERSION,
    val generationId: String,
    val sha256: String,
    val dexSizeBytes: Long,
    val classCount: Int,
    val buildTimestampMs: Long,
    val hotReloadPackages: List<String>,
    val pinnedClasses: List<String> = emptyList(),
    val pinnedPackages: List<String> = emptyList(),
    val sourceModule: String = ":TeamCode",
    val opModeClasses: List<String> = emptyList(),
    val registrarClasses: List<String> = emptyList(),
    val beforeReloadClasses: List<String> = emptyList(),
    val afterReloadClasses: List<String> = emptyList(),
    val hardwareClasses: List<String> = emptyList(),
    val preIndexed: Boolean = false,
    val deltaBaseGenerationId: String? = null,
    val deltaBaseSha256: String? = null,
    val deltaDepth: Int = 0,
    val deltaClassCount: Int = 0,
    val panelsConfigClasses: List<String> = emptyList(),
    val pedroTunerClasses: List<String> = emptyList(),
    val ftcDashboardConfigClasses: List<String> = emptyList(),
    val pedroTunerUnchanged: Boolean = false,
) {
    val isDelta: Boolean
        get() = !deltaBaseGenerationId.isNullOrBlank()

    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "protocolVersion" to protocolVersion,
            "generationId" to generationId,
            "sha256" to sha256,
            "dexSizeBytes" to dexSizeBytes,
            "classCount" to classCount,
            "buildTimestampMs" to buildTimestampMs,
            "hotReloadPackages" to hotReloadPackages,
            "pinnedClasses" to pinnedClasses,
            "pinnedPackages" to pinnedPackages,
            "sourceModule" to sourceModule,
            "opModeClasses" to opModeClasses,
            "registrarClasses" to registrarClasses,
            "beforeReloadClasses" to beforeReloadClasses,
            "afterReloadClasses" to afterReloadClasses,
            "hardwareClasses" to hardwareClasses,
            "preIndexed" to preIndexed,
            "deltaBaseGenerationId" to deltaBaseGenerationId,
            "deltaBaseSha256" to deltaBaseSha256,
            "deltaDepth" to deltaDepth,
            "deltaClassCount" to deltaClassCount,
            "panelsConfigClasses" to panelsConfigClasses,
            "pedroTunerClasses" to pedroTunerClasses,
            "ftcDashboardConfigClasses" to ftcDashboardConfigClasses,
            "pedroTunerUnchanged" to pedroTunerUnchanged,
        )
    )

    companion object {
        fun fromJson(json: String): FlashManifest {
            val map = MiniJson.parseObject(json)
            return FlashManifest(
                protocolVersion = map.intOrDefault("protocolVersion", FlashConstants.PROTOCOL_VERSION),
                generationId = map.stringOrEmpty("generationId"),
                sha256 = map.stringOrEmpty("sha256"),
                dexSizeBytes = map.longOrDefault("dexSizeBytes", 0L),
                classCount = map.intOrDefault("classCount", 0),
                buildTimestampMs = map.longOrDefault("buildTimestampMs", 0L),
                hotReloadPackages = map.stringList("hotReloadPackages"),
                pinnedClasses = map.stringList("pinnedClasses"),
                pinnedPackages = map.stringList("pinnedPackages"),
                sourceModule = map.stringOrDefault("sourceModule", ":TeamCode"),
                opModeClasses = map.stringList("opModeClasses"),
                registrarClasses = map.stringList("registrarClasses"),
                beforeReloadClasses = map.stringList("beforeReloadClasses"),
                afterReloadClasses = map.stringList("afterReloadClasses"),
                hardwareClasses = map.stringList("hardwareClasses"),
                preIndexed = map.booleanOrDefault("preIndexed", false),
                deltaBaseGenerationId = map.nonBlankStringOrNull("deltaBaseGenerationId"),
                deltaBaseSha256 = map.nonBlankStringOrNull("deltaBaseSha256"),
                deltaDepth = map.intOrDefault("deltaDepth", 0),
                deltaClassCount = map.intOrDefault("deltaClassCount", 0),
                panelsConfigClasses = map.stringList("panelsConfigClasses"),
                pedroTunerClasses = map.stringList("pedroTunerClasses"),
                ftcDashboardConfigClasses = map.stringList("ftcDashboardConfigClasses"),
                pedroTunerUnchanged = map.booleanOrDefault("pedroTunerUnchanged", false),
            )
        }
    }
}

enum class DeployStatus {
    APPLIED,
    QUEUED,
    UNCHANGED,
    CLEARED,
    DELTA_BASE_MISMATCH,
    ERROR,
}

data class OpModeInfo(
    val name: String,
    val group: String,
    val flavor: String,
    val className: String,
    val autoTransition: String? = null,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "group" to group,
        "flavor" to flavor,
        "className" to className,
        "autoTransition" to autoTransition,
    )

    companion object {
        fun fromMap(map: Map<String, Any?>): OpModeInfo = OpModeInfo(
            name = map.stringOrEmpty("name"),
            group = map.stringOrEmpty("group"),
            flavor = map.stringOrEmpty("flavor"),
            className = map.stringOrEmpty("className"),
            autoTransition = map["autoTransition"] as? String,
        )
    }
}

data class DeployResult(
    val status: DeployStatus,
    val message: String,
    val generationId: String? = null,
    val sha256: String? = null,
    val reloadTimeMs: Long = 0L,
    val opModes: List<OpModeInfo> = emptyList(),
    val activeOpMode: String? = null,
    val errorDetails: String? = null,
    val dexWriteMs: Long = 0L,
    val classLoaderMs: Long = 0L,
    val scanMs: Long = 0L,
    val swapMs: Long = 0L,
    val notifyMs: Long = 0L,
    val deltaDepth: Int = 0,
    val dashboardRefreshMs: Long = 0L,
    val refreshedDashboards: List<String> = emptyList(),
) {
    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "status" to status.name,
            "message" to message,
            "generationId" to generationId,
            "sha256" to sha256,
            "reloadTimeMs" to reloadTimeMs,
            "opModes" to opModes.map { it.toMap() },
            "activeOpMode" to activeOpMode,
            "errorDetails" to errorDetails,
            "dexWriteMs" to dexWriteMs,
            "classLoaderMs" to classLoaderMs,
            "scanMs" to scanMs,
            "swapMs" to swapMs,
            "notifyMs" to notifyMs,
            "deltaDepth" to deltaDepth,
            "dashboardRefreshMs" to dashboardRefreshMs,
            "refreshedDashboards" to refreshedDashboards,
        )
    )

    companion object {
        fun fromJson(json: String): DeployResult {
            val map = MiniJson.parseObject(json)
            val statusStr = map.stringOrDefault("status", DeployStatus.ERROR.name)
            val status = runCatching { DeployStatus.valueOf(statusStr) }.getOrDefault(DeployStatus.ERROR)
            @Suppress("UNCHECKED_CAST")
            val rawOpModes = (map["opModes"] as? List<Any?>).orEmpty()
                .mapNotNull { it as? Map<String, Any?> }
                .map { OpModeInfo.fromMap(it) }
            return DeployResult(
                status = status,
                message = map.stringOrEmpty("message"),
                generationId = map["generationId"] as? String,
                sha256 = map["sha256"] as? String,
                reloadTimeMs = map.longOrDefault("reloadTimeMs", 0L),
                opModes = rawOpModes,
                activeOpMode = map["activeOpMode"] as? String,
                errorDetails = map["errorDetails"] as? String,
                dexWriteMs = map.longOrDefault("dexWriteMs", 0L),
                classLoaderMs = map.longOrDefault("classLoaderMs", 0L),
                scanMs = map.longOrDefault("scanMs", 0L),
                swapMs = map.longOrDefault("swapMs", 0L),
                notifyMs = map.longOrDefault("notifyMs", 0L),
                deltaDepth = map.intOrDefault("deltaDepth", 0),
                dashboardRefreshMs = map.longOrDefault("dashboardRefreshMs", 0L),
                refreshedDashboards = map.stringList("refreshedDashboards"),
            )
        }
    }
}

data class RuntimeStatus(
    val protocolVersion: Int = FlashConstants.PROTOCOL_VERSION,
    val runtimeVersion: String = "0.1.0",
    val hotLoaded: Boolean,
    val generationId: String? = null,
    val sha256: String? = null,
    val pendingGenerationId: String? = null,
    val activeOpMode: String? = null,
    val opModeRunning: Boolean = false,
    val eventLoopBound: Boolean = false,
    val uptimeMs: Long = 0L,
    val baseApkUpdateTimeMs: Long = 0L,
    val baseApkFingerprint: String? = null,
    val loadedOpModes: List<OpModeInfo> = emptyList(),
    val lastError: String? = null,
    val deltaDepth: Int = 0,
    val detectedDashboards: List<String> = emptyList(),
    val activeWarning: String? = null,
) {
    fun toJson(): String = MiniJson.encodeObject(
        linkedMapOf(
            "protocolVersion" to protocolVersion,
            "runtimeVersion" to runtimeVersion,
            "hotLoaded" to hotLoaded,
            "generationId" to generationId,
            "sha256" to sha256,
            "pendingGenerationId" to pendingGenerationId,
            "activeOpMode" to activeOpMode,
            "opModeRunning" to opModeRunning,
            "eventLoopBound" to eventLoopBound,
            "uptimeMs" to uptimeMs,
            "baseApkUpdateTimeMs" to baseApkUpdateTimeMs,
            "baseApkFingerprint" to baseApkFingerprint,
            "loadedOpModes" to loadedOpModes.map { it.toMap() },
            "lastError" to lastError,
            "deltaDepth" to deltaDepth,
            "detectedDashboards" to detectedDashboards,
            "activeWarning" to activeWarning,
        )
    )

    companion object {
        fun fromJson(json: String): RuntimeStatus {
            val map = MiniJson.parseObject(json)
            @Suppress("UNCHECKED_CAST")
            val rawOpModes = (map["loadedOpModes"] as? List<Any?>).orEmpty()
                .mapNotNull { it as? Map<String, Any?> }
                .map { OpModeInfo.fromMap(it) }
            return RuntimeStatus(
                protocolVersion = map.intOrDefault("protocolVersion", FlashConstants.PROTOCOL_VERSION),
                runtimeVersion = map.stringOrDefault("runtimeVersion", "0.1.0"),
                hotLoaded = map.booleanOrDefault("hotLoaded", false),
                generationId = map["generationId"] as? String,
                sha256 = map["sha256"] as? String,
                pendingGenerationId = map["pendingGenerationId"] as? String,
                activeOpMode = map["activeOpMode"] as? String,
                opModeRunning = map.booleanOrDefault("opModeRunning", false),
                eventLoopBound = map.booleanOrDefault("eventLoopBound", false),
                uptimeMs = map.longOrDefault("uptimeMs", 0L),
                baseApkUpdateTimeMs = map.longOrDefault("baseApkUpdateTimeMs", 0L),
                baseApkFingerprint = map["baseApkFingerprint"] as? String,
                loadedOpModes = rawOpModes,
                lastError = map["lastError"] as? String,
                deltaDepth = map.intOrDefault("deltaDepth", 0),
                detectedDashboards = map.stringList("detectedDashboards"),
                activeWarning = map.nonBlankStringOrNull("activeWarning"),
            )
        }
    }
}

private fun Map<String, Any?>.stringOrEmpty(key: String): String = this[key] as? String ?: ""
private fun Map<String, Any?>.nonBlankStringOrNull(key: String): String? =
    (this[key] as? String)?.takeIf { it.isNotBlank() }
private fun Map<String, Any?>.stringOrDefault(key: String, default: String): String =
    this[key] as? String ?: default

private fun Map<String, Any?>.intOrDefault(key: String, default: Int): Int =
    (this[key] as? Number)?.toInt() ?: default

private fun Map<String, Any?>.longOrDefault(key: String, default: Long): Long =
    (this[key] as? Number)?.toLong() ?: default

private fun Map<String, Any?>.booleanOrDefault(key: String, default: Boolean): Boolean =
    this[key] as? Boolean ?: default

private fun Map<String, Any?>.stringList(key: String): List<String> =
    (this[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()

/**
 * Tiny, zero-dependency RFC 8259 JSON encoder/parser shared across Android API 24+,
 * Gradle plugins, and JVM CLI tools without conflicting with FTC SDK's Gson version.
 */
object MiniJson {
    fun encodeObject(map: Map<String, Any?>): String {
        val sb = StringBuilder()
        writeValue(sb, map)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> sb.append(value.toString())
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(json: String): Map<String, Any?> {
        val parser = Parser(json)
        val result = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.isEof()) {
            throw IllegalArgumentException("Unexpected trailing JSON content at index ${parser.pos}")
        }
        return result as? Map<String, Any?>
            ?: throw IllegalArgumentException("Expected JSON object at root")
    }

    private class Parser(private val src: String) {
        var pos: Int = 0

        fun isEof(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (isEof()) throw IllegalArgumentException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${src[pos]}' at index $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!isEof() && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (isEof() || src[pos] != '"') {
                    throw IllegalArgumentException("Expected string key at index $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (isEof() || src[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' after key '$key' at index $pos")
                }
                pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (isEof()) throw IllegalArgumentException("Unterminated JSON object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!isEof() && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (isEof()) throw IllegalArgumentException("Unterminated JSON array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Invalid \\u escape")
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun <T> expectLiteral(literal: String, value: T): T {
            if (!src.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at index $pos")
            }
            pos += literal.length
            return value
        }
    }
}
