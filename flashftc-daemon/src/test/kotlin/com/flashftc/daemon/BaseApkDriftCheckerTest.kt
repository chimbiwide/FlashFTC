package com.flashftc.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BaseApkDriftCheckerTest {
    @Test
    fun `ProjectSpec round-trips drift fields and stays backward-compatible with legacy JSON`() {
        val full = ProjectSpec(
            rootProjectDir = "/repo",
            projectDir = "/repo/TeamCode",
            kotlinClassesDir = "/repo/TeamCode/build/kt",
            javaClassesDir = "/repo/TeamCode/build/java",
            dexCacheDir = "/repo/TeamCode/build/dex",
            payloadDir = "/repo/TeamCode/build/payload",
            notifyDriverStation = false,
            manifestFiles = listOf("/repo/TeamCode/src/main/AndroidManifest.xml"),
            resourceDirs = listOf("/repo/TeamCode/src/main/res", "/repo/TeamCode/src/main/assets"),
            buildFiles = listOf("/repo/TeamCode/build.gradle", "/repo/build.dependencies.gradle"),
            dependenciesHash = "dep-hash",
            manifestHash = "man-hash",
            resourcesHash = "res-hash",
            pinnedClassesHash = "pin-hash",
            buildFilesHash = "bld-hash",
            baselineFile = "/repo/TeamCode/build/payload/base-apk-baseline.json",
        )
        val parsed = ProjectSpec.fromJson(full.toJson())
        assertEquals(false, parsed.notifyDriverStation)
        assertEquals(full.manifestFiles, parsed.manifestFiles)
        assertEquals(full.resourceDirs, parsed.resourceDirs)
        assertEquals(full.buildFiles, parsed.buildFiles)
        assertEquals("dep-hash", parsed.dependenciesHash)
        assertEquals("man-hash", parsed.manifestHash)
        assertEquals("res-hash", parsed.resourcesHash)
        assertEquals("pin-hash", parsed.pinnedClassesHash)
        assertEquals("bld-hash", parsed.buildFilesHash)
        assertEquals(full.baselineFile, parsed.baselineFile)

        // Legacy JSON missing all v0.5 drift fields parses cleanly with safe defaults
        val legacy = ProjectSpec.fromJson("""{"projectDir":"/repo/TeamCode","kotlinClassesDir":"","javaClassesDir":""}""")
        assertEquals(true, legacy.notifyDriverStation)
        assertTrue(legacy.manifestFiles.isEmpty())
        assertTrue(legacy.resourceDirs.isEmpty())
        assertTrue(legacy.buildFiles.isEmpty())
        assertEquals("", legacy.dependenciesHash)
        assertEquals("", legacy.baselineFile)
        assertTrue(
            BaseApkDriftChecker.resolveBaselineFile(legacy).path.endsWith("base-apk-baseline.json"),
        )
    }

    @Test
    fun `hashes external classpath jars, small and large resources, manifests, and pinned classes deterministically`(
        @TempDir tmp: File,
    ) {
        val teamCode = File(tmp, "TeamCode").apply { mkdirs() }
        val payloadDir = File(teamCode, "build/intermediates/flashftc").apply { mkdirs() }
        val jarA = File(tmp, "libs/robotcore.jar").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(128) { 1 })
        }
        val manifest = File(teamCode, "src/main/AndroidManifest.xml").apply {
            parentFile.mkdirs()
            writeText("<manifest/>")
        }
        val smallAsset = File(teamCode, "src/main/assets/config.txt").apply {
            parentFile.mkdirs()
            writeText("hello")
        }
        val largeAsset = File(teamCode, "src/main/assets/model.bin").apply {
            writeBytes(ByteArray(70_000) { 7 })
        }
        val buildFile = File(teamCode, "build.gradle").apply {
            writeText("plugins { id 'com.flashftc' }")
        }

        val spec = ProjectSpec(
            rootProjectDir = tmp.absolutePath,
            projectDir = teamCode.absolutePath,
            kotlinClassesDir = "",
            javaClassesDir = "",
            dexCacheDir = File(payloadDir, "dex-cache").absolutePath,
            payloadDir = payloadDir.absolutePath,
            compileClasspath = listOf(jarA.absolutePath),
            manifestFiles = listOf(manifest.absolutePath),
            resourceDirs = listOf(File(teamCode, "src/main/assets").absolutePath),
            buildFiles = listOf(buildFile.absolutePath),
        )

        val snap1 = BaseApkDriftChecker.computeSnapshot(spec, emptyList(), emptySet())
        assertTrue(snap1.dependenciesHash.length == 64)
        assertTrue(snap1.manifestHash.length == 64)
        assertTrue(snap1.resourcesHash.length == 64)
        assertTrue(snap1.buildFilesHash.length == 64)
        assertEquals("", snap1.pinnedClassesHash)
        assertTrue(snap1.resourceFileTokens["src/main/assets/config.txt"]!!.startsWith("sha256:"))
        assertTrue(snap1.resourceFileTokens["src/main/assets/model.bin"]!!.startsWith("meta:70000:"))

        val baselineFile = BaseApkDriftChecker.resolveBaselineFile(spec)
        assertEquals(
            emptyList<String>(),
            BaseApkDriftChecker.evaluateAndSyncBaseline(baselineFile, "fp-1", snap1),
        )
        val loaded = BaseApkDriftChecker.readBaseline(baselineFile)
        assertNotNull(loaded)
        assertEquals("fp-1", loaded!!.baseApkFingerprint)

        // Touching small asset mtime without changing content does NOT trigger drift!
        smallAsset.setLastModified(smallAsset.lastModified() + 5_000L)
        val snapSameContent = BaseApkDriftChecker.computeSnapshot(spec, emptyList(), emptySet())
        assertEquals(snap1.resourcesHash, snapSameContent.resourcesHash)
        assertEquals(
            emptyList<String>(),
            BaseApkDriftChecker.evaluateAndSyncBaseline(baselineFile, "fp-1", snapSameContent),
        )

        // Changing external jar size triggers Gradle dependencies drift warning!
        jarA.writeBytes(ByteArray(256) { 2 })
        val snapDepChanged = BaseApkDriftChecker.computeSnapshot(spec, emptyList(), emptySet())
        assertNotEquals(snap1.dependenciesHash, snapDepChanged.dependenciesHash)
        val depWarnings = BaseApkDriftChecker.evaluateAndSyncBaseline(baselineFile, "fp-1", snapDepChanged)
        assertTrue(depWarnings.any { it.contains("Gradle dependencies changed") }, "Got: $depWarnings")

        // Changing large asset size triggers resource drift warning!
        largeAsset.writeBytes(ByteArray(70_100) { 8 })
        val snapLarge = BaseApkDriftChecker.computeSnapshot(spec, emptyList(), emptySet())
        val largeWarnings = BaseApkDriftChecker.evaluateAndSyncBaseline(baselineFile, "fp-1", snapLarge)
        assertTrue(largeWarnings.any { it.contains("model.bin") }, "Got: $largeWarnings")
    }

    @Test
    fun `excludes module build outputs like regenerated R_jar from dependenciesHash`(@TempDir tmp: File) {
        val teamCode = File(tmp, "TeamCode").apply { mkdirs() }
        val payloadDir = File(teamCode, "build/intermediates/flashftc").apply { mkdirs() }
        val externalJar = File(tmp, "libs/robotcore.jar").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(64) { 3 })
        }
        val moduleRJar = File(
            teamCode,
            "build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar",
        ).apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(32) { 1 })
        }

        val spec = ProjectSpec(
            rootProjectDir = tmp.absolutePath,
            projectDir = teamCode.absolutePath,
            kotlinClassesDir = "",
            javaClassesDir = "",
            dexCacheDir = File(payloadDir, "dex-cache").absolutePath,
            payloadDir = payloadDir.absolutePath,
            compileClasspath = listOf(externalJar.absolutePath, moduleRJar.absolutePath),
        )
        val snapBefore = BaseApkDriftChecker.computeSnapshot(spec, emptyList(), emptySet())
        val baselineFile = BaseApkDriftChecker.resolveBaselineFile(spec)
        assertEquals(
            emptyList<String>(),
            BaseApkDriftChecker.evaluateAndSyncBaseline(baselineFile, "fp-rjar-1", snapBefore),
        )

        // Simulate AGP processDebugResources rewriting R.jar with new bytes & timestamp
        moduleRJar.writeBytes(ByteArray(96) { 9 })
        moduleRJar.setLastModified(moduleRJar.lastModified() + 10_000L)
        val snapAfter = BaseApkDriftChecker.computeSnapshot(spec, emptyList(), emptySet())
        assertEquals(snapBefore.dependenciesHash, snapAfter.dependenciesHash)
        assertEquals(
            emptyList<String>(),
            BaseApkDriftChecker.evaluateAndSyncBaseline(baselineFile, "fp-rjar-1", snapAfter),
        )
    }
}
