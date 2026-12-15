package com.flashftc.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkFingerprintTest {
    @Test
    fun `detects any change to classes dex or AndroidManifest regardless of timestamps`(@TempDir tmp: File) {
        val apkV1 = buildFakeApk(
            File(tmp, "v1.apk"),
            mapOf(
                "AndroidManifest.xml" to "manifest-v1".toByteArray(),
                "classes.dex" to "dex-1-v1".toByteArray(),
                "classes2.dex" to "dex-2-v1".toByteArray(),
                "res/raw/readme.txt" to "hello".toByteArray(),
            ),
        )
        val apkV1Copy = buildFakeApk(
            File(tmp, "v1-copy.apk"),
            mapOf(
                "classes2.dex" to "dex-2-v1".toByteArray(),
                "AndroidManifest.xml" to "manifest-v1".toByteArray(),
                "classes.dex" to "dex-1-v1".toByteArray(),
                "res/raw/readme.txt" to "changed-non-code".toByteArray(),
            ),
        )
        val apkV2 = buildFakeApk(
            File(tmp, "v2.apk"),
            mapOf(
                "AndroidManifest.xml" to "manifest-v1".toByteArray(),
                "classes.dex" to "dex-1-v1".toByteArray(),
                "classes2.dex" to "dex-2-v2".toByteArray(),
            ),
        )

        val fp1 = ApkFingerprint.compute(apkV1)
        val fp1Copy = ApkFingerprint.compute(apkV1Copy)
        val fp2 = ApkFingerprint.compute(apkV2)

        assertNotNull(fp1)
        assertEquals(64, fp1!!.length)
        assertEquals(fp1, fp1Copy, "Entry order and non-dex assets must not break fingerprint stability")
        assertNotEquals(fp1, fp2, "Any change to classes*.dex must produce a distinct fingerprint")
    }

    @Test
    fun `returns null for missing or non-zip files`(@TempDir tmp: File) {
        assertNull(ApkFingerprint.compute(File(tmp, "missing.apk")))
        val garbage = File(tmp, "bad.apk").apply { writeText("not a zip") }
        assertNull(ApkFingerprint.compute(garbage))
    }

    private fun buildFakeApk(target: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return target
    }
}
