package com.flashftc.protocol

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/**
 * Pure-Kotlin, zero-dependency parser that extracts all defined Java/Kotlin binary class names
 * from an Android `.dex` file or a multi-dex `.zip`/`.jar`/`.apk` container.
 *
 * Avoids Android's deprecated `dalvik.system.DexFile` API and works identically across
 * Android API 24–36 and standard JVM environments.
 */
object DexClassNameReader {
    private val MULTI_DEX_ENTRY = Regex("^classes\\d*\\.dex$")
    private const val ENDIAN_CONSTANT = 0x12345678
    private const val REVERSE_ENDIAN_CONSTANT = 0x78563412

    fun readClassNames(file: File): List<String> = readClassNames(file.readBytes())

    fun readClassNames(bytes: ByteArray): List<String> {
        if (bytes.size >= 4 &&
            bytes[0] == 'P'.code.toByte() &&
            bytes[1] == 'K'.code.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
        ) {
            return readFromZip(bytes)
        }
        return readFromSingleDex(bytes)
    }

    private fun readFromZip(zipBytes: ByteArray): List<String> {
        val result = LinkedHashSet<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && MULTI_DEX_ENTRY.matches(entry.name)) {
                    val dexBytes = zis.readBytes()
                    result.addAll(readFromSingleDex(dexBytes))
                }
                zis.closeEntry()
            }
        }
        return result.toList()
    }

    fun readFromSingleDex(dexBytes: ByteArray): List<String> {
        if (dexBytes.size < 112) {
            throw IllegalArgumentException("Invalid DEX file: too small (${dexBytes.size} bytes)")
        }
        if (dexBytes[0] != 'd'.code.toByte() ||
            dexBytes[1] != 'e'.code.toByte() ||
            dexBytes[2] != 'x'.code.toByte() ||
            dexBytes[3] != '\n'.code.toByte() ||
            dexBytes[7] != 0.toByte()
        ) {
            throw IllegalArgumentException("Invalid DEX magic header")
        }

        val leBuf = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN)
        val endianTag = leBuf.getInt(40)
        val buf = when (endianTag) {
            ENDIAN_CONSTANT -> leBuf
            REVERSE_ENDIAN_CONSTANT -> ByteBuffer.wrap(dexBytes).order(ByteOrder.BIG_ENDIAN)
            else -> throw IllegalArgumentException(
                "Invalid DEX endian tag: 0x${Integer.toHexString(endianTag)}"
            )
        }

        val stringIdsSize = buf.getInt(56)
        val stringIdsOff = buf.getInt(60)
        val typeIdsSize = buf.getInt(64)
        val typeIdsOff = buf.getInt(68)
        val classDefsSize = buf.getInt(96)
        val classDefsOff = buf.getInt(100)

        if (classDefsSize <= 0) return emptyList()

        val classNames = ArrayList<String>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val classDefPos = classDefsOff + i * 32
            val classIdx = buf.getInt(classDefPos)
            if (classIdx < 0 || classIdx >= typeIdsSize) continue

            val descriptorIdx = buf.getInt(typeIdsOff + classIdx * 4)
            if (descriptorIdx < 0 || descriptorIdx >= stringIdsSize) continue

            val stringDataOff = buf.getInt(stringIdsOff + descriptorIdx * 4)
            val descriptor = readMutf8String(dexBytes, stringDataOff)
            if (descriptor.length > 2 && descriptor.startsWith("L") && descriptor.endsWith(";")) {
                classNames.add(
                    descriptor.substring(1, descriptor.length - 1).replace('/', '.')
                )
            }
        }
        return classNames
    }

    private fun readMutf8String(bytes: ByteArray, startOffset: Int): String {
        var pos = startOffset
        // Skip ULEB128 utf16_size prefix
        while (pos < bytes.size) {
            val b = bytes[pos++].toInt() and 0xFF
            if ((b and 0x80) == 0) break
        }

        val chars = StringBuilder()
        while (pos < bytes.size) {
            val a = bytes[pos++].toInt() and 0xFF
            if (a == 0) break
            when {
                a < 0x80 -> chars.append(a.toChar())
                (a and 0xE0) == 0xC0 -> {
                    if (pos >= bytes.size) break
                    val b = bytes[pos++].toInt() and 0xFF
                    chars.append((((a and 0x1F) shl 6) or (b and 0x3F)).toChar())
                }
                (a and 0xF0) == 0xE0 -> {
                    if (pos + 1 >= bytes.size) break
                    val b = bytes[pos++].toInt() and 0xFF
                    val c = bytes[pos++].toInt() and 0xFF
                    chars.append(
                        (((a and 0x0F) shl 12) or ((b and 0x3F) shl 6) or (c and 0x3F)).toChar()
                    )
                }
                else -> {
                    // Fallback for 4-byte UTF-8 sequence if present
                    chars.append('?')
                }
            }
        }
        return chars.toString()
    }
}
