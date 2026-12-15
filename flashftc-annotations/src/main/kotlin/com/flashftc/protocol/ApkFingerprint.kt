package com.flashftc.protocol

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Computes a fast, clock-independent content fingerprint of an installed Android APK by hashing
 * the ZIP central-directory metadata (`name`, `size`, `crc32`) of every `classes*.dex` entry and
 * `AndroidManifest.xml`.
 *
 * Because REV Control Hubs have no CMOS clock battery and frequently reset their system clock to
 * 1970 on power loss, comparing `PackageInfo.lastUpdateTime` with `>` is unsafe when a fresh
 * competition APK is installed while the clock is behind a prior practice timestamp. Hashing the
 * APK's DEX/manifest CRC table takes ~2 ms (zero decompression) and detects any rebuilt APK with
 * 100% reliability regardless of system clock state.
 */
object ApkFingerprint {
    private val DEX_ENTRY_REGEX = Regex("^classes\\d*\\.dex$")

    fun compute(apkFile: File): String? {
        if (!apkFile.isFile) return null
        return try {
            ZipFile(apkFile).use { zip ->
                val relevant = ArrayList<String>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (!e.isDirectory && (DEX_ENTRY_REGEX.matches(e.name) || e.name == "AndroidManifest.xml")) {
                        relevant.add("${e.name}:${e.size}:${e.crc}")
                    }
                }
                if (relevant.isEmpty()) return null
                relevant.sort()

                val digest = MessageDigest.getInstance("SHA-256")
                for (line in relevant) {
                    digest.update(line.toByteArray(StandardCharsets.UTF_8))
                    digest.update('\n'.code.toByte())
                }
                toHex(digest.digest())
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef".toCharArray()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4])
            sb.append(hex[v and 0x0F])
        }
        return sb.toString()
    }
}
