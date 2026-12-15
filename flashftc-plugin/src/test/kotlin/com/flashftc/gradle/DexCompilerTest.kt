package com.flashftc.gradle

import com.flashftc.protocol.DexClassNameReader
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLClassLoader
import java.util.zip.ZipInputStream

class DexCompilerTest {
    @BeforeEach
    fun resetMemCache() {
        DexCompiler.clearMemoryCachesForTesting()
    }

    @Test
    fun `incremental cache hits on unchanged, recompiles only edited class, removes deleted, and invalidates on minApi change`(@TempDir tmp: File) {
        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val cacheDir = File(tmp, "dex-cache")
        val workDir = File(tmp, "work")

        val fA = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Alpha", intConst = 1)
        val fB = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Beta", intConst = 2)
        val fC = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Gamma", intConst = 3)

        val backend = CountingFakeDexBackend()

        fun scan(files: List<File>): List<ScannedClassInfo> =
            ClassfileAnnotationScanner.scanAndFilter(
                files, listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
            ).includedClasses

        // 1. Cold build: compiles all 3 classes + merges all 3
        val r1 = DexCompiler.compile(
            classes = scan(listOf(fA, fB, fC)),
            minApi = 24,
            androidJar = null,
            classDirectories = listOf(classesDir),
            classpathFiles = emptyList(),
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals("incremental-fake", r1.stats.strategy)
        assertEquals(3, r1.stats.compiledClasses)
        assertEquals(0, r1.stats.cachedClasses)
        assertEquals(1, backend.compilePerClassCalls)
        assertEquals(3, backend.lastCompiledFiles.size)
        assertEquals(1, backend.mergeCalls)
        assertTrue(File(cacheDir, "index.tsv").isFile)
        assertEquals(3, cacheDir.listFiles { f -> f.name.endsWith(".dex") && f.name != "merged.dex" }!!.size)

        // 2. Unchanged rebuild: 0-change instant cache-hit (0 compile calls, 0 merge calls!)
        val r2 = DexCompiler.compile(
            classes = scan(listOf(fA, fB, fC)),
            minApi = 24,
            androidJar = null,
            classDirectories = listOf(classesDir),
            classpathFiles = emptyList(),
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals("cache-hit", r2.stats.strategy)
        assertEquals(0, r2.stats.compiledClasses)
        assertEquals(3, r2.stats.cachedClasses)
        assertEquals(1, backend.compilePerClassCalls)
        assertEquals(1, backend.mergeCalls)
        assertArrayEquals(r1.dexBytes, r2.dexBytes)

        // 3. Edit ONLY Beta -> recompiles ONLY Beta (1/3), merges all 3
        emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Beta", intConst = 200)
        val r3 = DexCompiler.compile(
            classes = scan(listOf(fA, fB, fC)),
            minApi = 24,
            androidJar = null,
            classDirectories = listOf(classesDir),
            classpathFiles = emptyList(),
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals("incremental-fake", r3.stats.strategy)
        assertEquals(1, r3.stats.compiledClasses)
        assertEquals(2, r3.stats.cachedClasses)
        assertEquals(2, backend.compilePerClassCalls)
        assertEquals(listOf(fB.name), backend.lastCompiledFiles.map { it.name })
        assertEquals(2, backend.mergeCalls)
        assertFalse(r1.dexBytes.contentEquals(r3.dexBytes))

        // 4. Delete Gamma -> deletes stale cached .dex, 0 classes recompiled, merges remaining 2
        fC.delete()
        val r4 = DexCompiler.compile(
            classes = scan(listOf(fA, fB)),
            minApi = 24,
            androidJar = null,
            classDirectories = listOf(classesDir),
            classpathFiles = emptyList(),
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals("incremental-fake", r4.stats.strategy)
        assertEquals(0, r4.stats.compiledClasses)
        assertEquals(2, r4.stats.cachedClasses)
        assertEquals(1, r4.stats.removedClasses)
        assertEquals(2, backend.compilePerClassCalls)
        assertEquals(3, backend.mergeCalls)
        assertEquals(2, cacheDir.listFiles { f -> f.name.endsWith(".dex") && f.name != "merged.dex" }!!.size)

        // 5. Simulate Gradle daemon restart (clear in-memory cache) -> loads cleanly from disk cache
        DexCompiler.clearMemoryCachesForTesting()
        emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Alpha", intConst = 999)
        val r5 = DexCompiler.compile(
            classes = scan(listOf(fA, fB)),
            minApi = 24,
            androidJar = null,
            classDirectories = listOf(classesDir),
            classpathFiles = emptyList(),
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals(1, r5.stats.compiledClasses)
        assertEquals(1, r5.stats.cachedClasses)
        assertEquals(listOf(fA.name), backend.lastCompiledFiles.map { it.name })

        // 6. Change minApi (24 -> 26) -> invalidates entire cache and recompiles both classes
        val r6 = DexCompiler.compile(
            classes = scan(listOf(fA, fB)),
            minApi = 26,
            androidJar = null,
            classDirectories = listOf(classesDir),
            classpathFiles = emptyList(),
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals(2, r6.stats.compiledClasses)
        assertEquals(0, r6.stats.cachedClasses)
    }

    @Test
    fun `falls back cleanly to full compile if per-class output descriptors do not match`(@TempDir tmp: File) {
        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val fA = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/OnlyOne", intConst = 7)
        val scanned = ClassfileAnnotationScanner.scanAndFilter(
            listOf(fA), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
        ).includedClasses

        val backend = CountingFakeDexBackend(emitUnexpectedExtraDescriptor = true)
        val result = DexCompiler.compile(
            classes = scanned,
            minApi = 24,
            androidJar = null,
            classpathFiles = emptyList(),
            cacheDir = File(tmp, "dex-cache"),
            workDir = File(tmp, "work"),
            androidSdkDir = null,
            backendOverride = backend,
        )

        assertEquals("fallback-full-fake", result.stats.strategy)
        assertEquals(1, backend.fullCompileCalls)
        assertEquals(0, backend.mergeCalls)
    }

    @Test
    fun `minApi below 24 invalidates cache when an interface changes`(@TempDir tmp: File) {
        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val cacheDir = File(tmp, "dex-cache")
        val workDir = File(tmp, "work")

        val fIface = emitValidClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/MyIface",
            access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
            intConst = 1,
        )
        val fImpl = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/MyImpl", intConst = 2)

        val backend = CountingFakeDexBackend()
        fun scan() = ClassfileAnnotationScanner.scanAndFilter(
            listOf(fIface, fImpl), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
        ).includedClasses

        // Initial compile at minApi = 21
        DexCompiler.compile(
            classes = scan(), minApi = 21, androidJar = null, classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null, backendOverride = backend,
        )
        assertEquals(2, backend.lastCompiledFiles.size)

        // Edit interface at minApi = 21 -> both interface and impl invalidated for desugaring safety
        emitValidClass(
            classesDir,
            "org/firstinspires/ftc/teamcode/MyIface",
            access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
            intConst = 99,
        )
        val r2 = DexCompiler.compile(
            classes = scan(), minApi = 21, androidJar = null, classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null, backendOverride = backend,
        )
        assertEquals(2, r2.stats.compiledClasses)
    }

    @Test
    fun `packDexOutputs returns raw bytes for single dex and valid zip for multi-dex`() {
        val single = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(single, DexCompiler.packDexOutputs(mapOf(0 to single)))

        val multi = DexCompiler.packDexOutputs(
            mapOf(0 to "dex0".toByteArray(), 1 to "dex1".toByteArray())
        )
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(multi)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        assertEquals(mapOf("classes.dex" to "dex0", "classes2.dex" to "dex1"), entries)
    }

    @Test
    fun `real in-process R8 backend compiles incrementally and produces valid merged DEX`(@TempDir tmp: File) {
        val r8Jar = findCachedR8Jar()
        assumeTrue(r8Jar != null, "No cached com.android.tools:r8 jar found in ~/.gradle/caches")

        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val cacheDir = File(tmp, "dex-cache")
        val workDir = File(tmp, "work")

        val f1 = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/One", intConst = 10)
        val f2 = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Two", intConst = 20)
        val f3 = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Three", intConst = 30)

        URLClassLoader(arrayOf(r8Jar!!.toURI().toURL()), this::class.java.classLoader).use { loader ->
            val backend = InProcessR8DexBackend.createIfAvailable(loader)
                ?: throw AssertionError("InProcessR8DexBackend failed to initialize from ${r8Jar.absolutePath}")

            fun scan(files: List<File>) = ClassfileAnnotationScanner.scanAndFilter(
                files, listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
            ).includedClasses

            val cold = DexCompiler.compile(
                classes = scan(listOf(f1, f2, f3)),
                minApi = 24,
                androidJar = findAndroidJar(),
                classDirectories = listOf(classesDir),
                classpathFiles = emptyList(),
                cacheDir = cacheDir,
                workDir = workDir,
                androidSdkDir = null,
                backendOverride = backend,
            )
            assertEquals("incremental-in-process", cold.stats.strategy)
            assertEquals(3, cold.stats.compiledClasses)
            assertEquals(
                setOf(
                    "org.firstinspires.ftc.teamcode.One",
                    "org.firstinspires.ftc.teamcode.Two",
                    "org.firstinspires.ftc.teamcode.Three",
                ),
                DexClassNameReader.readClassNames(cold.dexBytes).toSet(),
            )

            // Edit only Two -> incremental compile of 1/3 classes + merge
            emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/Two", intConst = 42)
            val inc = DexCompiler.compile(
                classes = scan(listOf(f1, f2, f3)),
                minApi = 24,
                androidJar = findAndroidJar(),
                classDirectories = listOf(classesDir),
                classpathFiles = emptyList(),
                cacheDir = cacheDir,
                workDir = workDir,
                androidSdkDir = null,
                backendOverride = backend,
            )
            assertEquals("incremental-in-process", inc.stats.strategy)
            assertEquals(1, inc.stats.compiledClasses)
            assertEquals(2, inc.stats.cachedClasses)
            assertEquals(
                setOf(
                    "org.firstinspires.ftc.teamcode.One",
                    "org.firstinspires.ftc.teamcode.Two",
                    "org.firstinspires.ftc.teamcode.Three",
                ),
                DexClassNameReader.readClassNames(inc.dexBytes).toSet(),
            )
            assertFalse(cold.dexBytes.contentEquals(inc.dexBytes))

            // Delete Three -> 0 compiled, merged DEX contains only One and Two
            f3.delete()
            val afterDelete = DexCompiler.compile(
                classes = scan(listOf(f1, f2)),
                minApi = 24,
                androidJar = findAndroidJar(),
                classDirectories = listOf(classesDir),
                classpathFiles = emptyList(),
                cacheDir = cacheDir,
                workDir = workDir,
                androidSdkDir = null,
                backendOverride = backend,
            )
            assertEquals(0, afterDelete.stats.compiledClasses)
            assertEquals(1, afterDelete.stats.removedClasses)
            assertEquals(
                setOf(
                    "org.firstinspires.ftc.teamcode.One",
                    "org.firstinspires.ftc.teamcode.Two",
                ),
                DexClassNameReader.readClassNames(afterDelete.dexBytes).toSet(),
            )
        }
    }

    @Test
    fun `real CLI d8 fallback compiles incrementally when SDK build-tools is present`(@TempDir tmp: File) {
        val d8Bin = DexCompiler.findD8Binary(null)
        assumeTrue(d8Bin != null, "Android SDK d8 CLI not installed")

        val classesDir = File(tmp, "classes").apply { mkdirs() }
        val cacheDir = File(tmp, "dex-cache")
        val workDir = File(tmp, "work")

        val f1 = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/CliOne", intConst = 1)
        val f2 = emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/CliTwo", intConst = 2)
        val backend = CliD8DexBackend(null)

        fun scan() = ClassfileAnnotationScanner.scanAndFilter(
            listOf(f1, f2), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
        ).includedClasses

        val r1 = DexCompiler.compile(
            classes = scan(), minApi = 24, androidJar = findAndroidJar(),
            classDirectories = listOf(classesDir), classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals("incremental-cli", r1.stats.strategy)
        assertEquals(
            setOf("org.firstinspires.ftc.teamcode.CliOne", "org.firstinspires.ftc.teamcode.CliTwo"),
            DexClassNameReader.readClassNames(r1.dexBytes).toSet(),
        )

        emitValidClass(classesDir, "org/firstinspires/ftc/teamcode/CliTwo", intConst = 99)
        val r2 = DexCompiler.compile(
            classes = scan(), minApi = 24, androidJar = findAndroidJar(),
            classDirectories = listOf(classesDir), classpathFiles = emptyList(),
            cacheDir = cacheDir, workDir = workDir, androidSdkDir = null,
            backendOverride = backend,
        )
        assertEquals(1, r2.stats.compiledClasses)
        assertEquals(1, r2.stats.cachedClasses)
        assertEquals(
            setOf("org.firstinspires.ftc.teamcode.CliOne", "org.firstinspires.ftc.teamcode.CliTwo"),
            DexClassNameReader.readClassNames(r2.dexBytes).toSet(),
        )
    }

    private class CountingFakeDexBackend(
        private val emitUnexpectedExtraDescriptor: Boolean = false,
    ) : DexBackend {
        override val name: String = "fake"
        override val supportsIncrementalPerClass: Boolean = true

        var compilePerClassCalls = 0
        var mergeCalls = 0
        var fullCompileCalls = 0
        var lastCompiledFiles: List<File> = emptyList()

        override fun compilePerClass(
            classFiles: List<File>,
            minApi: Int,
            androidJar: File?,
            classpathFiles: List<File>,
            workDir: File,
        ): Map<String, ByteArray> {
            compilePerClassCalls++
            lastCompiledFiles = classFiles
            val out = LinkedHashMap<String, ByteArray>()
            for (file in classFiles) {
                val info = ClassfileAnnotationScanner.scanAndFilter(
                    listOf(file), emptyList(), emptySet(), emptyList()
                ).includedClasses.single()
                out[DexCompiler.toDescriptor(info.binaryName)] =
                    "DEX:${info.binaryName}:${info.contentSha256}:api=$minApi".toByteArray()
            }
            if (emitUnexpectedExtraDescriptor) {
                out["Lsynth/UnexpectedGlobal;"] = "SYNTH".toByteArray()
            }
            return out
        }

        override fun mergeDexes(
            dexInputs: List<CachedDexInput>,
            minApi: Int,
            workDir: File,
        ): ByteArray {
            mergeCalls++
            return dexInputs.joinToString("\n") {
                String(it.bytesProvider(), Charsets.UTF_8)
            }.toByteArray(Charsets.UTF_8)
        }

        override fun compileFull(
            classes: List<ScannedClassInfo>,
            minApi: Int,
            androidJar: File?,
            classpathFiles: List<File>,
            workDir: File,
        ): ByteArray {
            fullCompileCalls++
            return ("FULL:" + classes.joinToString(",") { "${it.binaryName}=${it.contentSha256}" }).toByteArray()
        }
    }

    private fun emitValidClass(
        root: File,
        internalName: String,
        access: Int = Opcodes.ACC_PUBLIC,
        intConst: Int = 1,
    ): File {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, access, internalName, null, "java/lang/Object", null)
        if ((access and Opcodes.ACC_INTERFACE) == 0) {
            val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
            init.visitCode()
            init.visitVarInsn(Opcodes.ALOAD, 0)
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            init.visitInsn(Opcodes.RETURN)
            init.visitMaxs(1, 1)
            init.visitEnd()

            val m = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "value", "()I", null, null)
            m.visitCode()
            m.visitLdcInsn(intConst)
            m.visitInsn(Opcodes.IRETURN)
            m.visitMaxs(1, 0)
            m.visitEnd()
        } else {
            val f = cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "CONST", "I", null, intConst)
            f.visitEnd()
        }
        cw.visitEnd()

        val outFile = File(root, "$internalName.class")
        outFile.parentFile.mkdirs()
        outFile.writeBytes(cw.toByteArray())
        return outFile
    }

    private fun findCachedR8Jar(): File? {
        val cacheRoot = File(System.getProperty("user.home", ""), ".gradle/caches/modules-2/files-2.1/com.android.tools/r8")
        if (!cacheRoot.isDirectory) return null
        return cacheRoot.walkTopDown()
            .filter { it.isFile && it.name.startsWith("r8-") && it.name.endsWith(".jar") }
            .sortedByDescending { it.name }
            .firstOrNull()
    }

    private fun findAndroidJar(): File? {
        val sdkDir = listOfNotNull(
            System.getenv("ANDROID_HOME")?.let(::File),
            System.getenv("ANDROID_SDK_ROOT")?.let(::File),
            File(System.getProperty("user.home", ""), "Android/Sdk"),
        ).firstOrNull { it.isDirectory } ?: return null
        val platforms = File(sdkDir, "platforms")
        if (!platforms.isDirectory) return null
        return platforms.listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
            ?.sortedByDescending { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
            ?.map { File(it, "android.jar") }
            ?.firstOrNull { it.isFile }
    }
}
