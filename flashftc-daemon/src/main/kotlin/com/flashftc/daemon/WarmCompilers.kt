package com.flashftc.daemon

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.tools.Diagnostic
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

data class CompileOutcome(
    val success: Boolean,
    val elapsedMs: Long,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    fun formattedErrors(): String = errors.joinToString("\n")
}

/**
 * Warm in-process Kotlin JVM compiler (`K2JVMCompiler` 2.4.10 embedded by default, with optional
 * dynamic classloader fallback when a project's `project-spec.json` specifies a custom
 * `kotlinCompilerJar` for a different Kotlin compiler version).
 */
class WarmKotlinCompiler {
    private val embeddedCompiler = K2JVMCompiler()
    private val customLoaders = ConcurrentHashMap<String, DynamicKotlinCompiler>()

    fun compile(
        sourceFiles: List<File>,
        outputDir: File,
        classpathEntries: List<File>,
        friendPaths: List<File> = emptyList(),
        javaSourceRoots: List<File> = emptyList(),
        moduleName: String = "flashftc_module",
        spec: ProjectSpec,
    ): CompileOutcome {
        if (sourceFiles.isEmpty()) return CompileOutcome(success = true, elapsedMs = 0L)
        outputDir.mkdirs()

        val customJar = spec.kotlinCompilerJar.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        if (customJar != null && !spec.kotlinVersion.equals(EMBEDDED_KOTLIN_VERSION, ignoreCase = true)) {
            return compileViaDynamicJar(
                compilerJar = customJar,
                sourceFiles = sourceFiles,
                outputDir = outputDir,
                classpathEntries = classpathEntries,
                friendPaths = friendPaths,
                javaSourceRoots = javaSourceRoots,
                moduleName = moduleName,
                spec = spec,
            )
        }

        return compileEmbedded(
            sourceFiles = sourceFiles,
            outputDir = outputDir,
            classpathEntries = classpathEntries,
            friendPaths = friendPaths,
            javaSourceRoots = javaSourceRoots,
            moduleName = moduleName,
            spec = spec,
        )
    }

    private fun compileEmbedded(
        sourceFiles: List<File>,
        outputDir: File,
        classpathEntries: List<File>,
        friendPaths: List<File>,
        javaSourceRoots: List<File>,
        moduleName: String,
        spec: ProjectSpec,
    ): CompileOutcome {
        val t0 = System.nanoTime()
        val args = K2JVMCompilerArguments()

        // Apply any project-specific Kotlin compiler args first (e.g. -Xno-call-assertions, -opt-in=...)
        if (spec.kotlinCompilerArgs.isNotEmpty()) {
            val filteredArgs = filterSafeCompilerArgs(spec.kotlinCompilerArgs)
            if (filteredArgs.isNotEmpty()) {
                embeddedCompiler.parseArguments(filteredArgs.toTypedArray(), args)
            }
        }

        val validCp = classpathEntries.filter { it.exists() }.toMutableList()
        val hasStdlib = validCp.any { isKotlinStdlibEntry(it) }
        if (!hasStdlib) {
            embeddedStdlibJar?.let { validCp.add(it) }
        }

        args.destination = outputDir.absolutePath
        args.classpath = validCp.joinToString(File.pathSeparator) { it.absolutePath }
        args.jvmTarget = spec.jvmTarget.ifBlank { "1.8" }
        args.suppressDeprecatedJvmTargetWarning = true
        args.noStdlib = true
        args.noReflect = true
        args.moduleName = moduleName.ifBlank { "flashftc_module" }

        val validFriends = friendPaths.filter { it.exists() }
        if (validFriends.isNotEmpty()) {
            args.friendPaths = validFriends.map { it.absolutePath }.toTypedArray()
        }

        val validJavaRoots = javaSourceRoots.filter { it.exists() }
        if (validJavaRoots.isNotEmpty()) {
            args.javaSourceRoots = validJavaRoots.map { it.absolutePath }.toTypedArray()
        }

        args.freeArgs = sourceFiles.map { it.absolutePath }

        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        val collector = object : MessageCollector {
            override fun clear() {
                errors.clear()
                warnings.clear()
            }

            override fun hasErrors(): Boolean = errors.isNotEmpty()

            override fun report(
                severity: CompilerMessageSeverity,
                message: String,
                location: CompilerMessageSourceLocation?,
            ) {
                val loc = if (location != null) {
                    "${location.path}:${location.line}:${location.column}: "
                } else {
                    ""
                }
                when {
                    severity.isError -> errors.add("$loc$message")
                    severity.isWarning -> warnings.add("$loc$message")
                }
            }
        }

        val exitCode = try {
            embeddedCompiler.exec(collector, Services.EMPTY, args)
        } catch (t: Throwable) {
            errors.add("K2JVMCompiler threw ${t.javaClass.simpleName}: ${t.message}")
            ExitCode.INTERNAL_ERROR
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        val ok = exitCode == ExitCode.OK && errors.isEmpty()
        if (!ok && errors.isEmpty()) {
            errors.add("Kotlin compilation failed with exit code $exitCode")
        }
        return CompileOutcome(
            success = ok,
            elapsedMs = elapsedMs,
            errors = errors,
            warnings = warnings,
        )
    }

    private fun compileViaDynamicJar(
        compilerJar: File,
        sourceFiles: List<File>,
        outputDir: File,
        classpathEntries: List<File>,
        friendPaths: List<File>,
        javaSourceRoots: List<File>,
        moduleName: String,
        spec: ProjectSpec,
    ): CompileOutcome {
        val t0 = System.nanoTime()
        val key = runCatching { compilerJar.canonicalPath }.getOrElse { compilerJar.absolutePath }
        val dyn = customLoaders.computeIfAbsent(key) { DynamicKotlinCompiler(compilerJar) }

        val validCp = classpathEntries.filter { it.exists() }.toMutableList()
        val hasStdlib = validCp.any { isKotlinStdlibEntry(it) }
        if (!hasStdlib) {
            embeddedStdlibJar?.let { validCp.add(it) }
        }
        val cliArgs = ArrayList<String>()
        cliArgs.addAll(filterSafeCompilerArgs(spec.kotlinCompilerArgs))
        cliArgs.add("-d")
        cliArgs.add(outputDir.absolutePath)
        if (validCp.isNotEmpty()) {
            cliArgs.add("-classpath")
            cliArgs.add(validCp.joinToString(File.pathSeparator) { it.absolutePath })
        }
        cliArgs.add("-jvm-target")
        cliArgs.add(spec.jvmTarget.ifBlank { "1.8" })
        cliArgs.add("-no-stdlib")
        cliArgs.add("-no-reflect")
        cliArgs.add("-module-name")
        cliArgs.add(moduleName.ifBlank { "flashftc_module" })
        val validFriends = friendPaths.filter { it.exists() }
        if (validFriends.isNotEmpty()) {
            cliArgs.add("-Xfriend-paths=${validFriends.joinToString(",") { it.absolutePath }}")
        }
        for (root in javaSourceRoots.filter { it.exists() }) {
            cliArgs.add("-Xjava-source-roots=${root.absolutePath}")
        }
        for (src in sourceFiles) {
            cliArgs.add(src.absolutePath)
        }

        return dyn.exec(cliArgs, t0)
    }

    private class DynamicKotlinCompiler(jarFile: File) {
        private val loader = URLClassLoader(
            arrayOf(jarFile.toURI().toURL()),
            ClassLoader.getPlatformClassLoader(),
        )
        private val compilerClass = loader.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        private val compiler = compilerClass.getDeclaredConstructor().newInstance()
        private val execMethod = compilerClass.getMethod(
            "exec",
            java.io.PrintStream::class.java,
            Array<String>::class.java,
        )

        fun exec(cliArgs: List<String>, startNanos: Long): CompileOutcome {
            val baos = java.io.ByteArrayOutputStream()
            val ps = java.io.PrintStream(baos, true, StandardCharsets.UTF_8.name())
            val exit = try {
                execMethod.invoke(compiler, ps, cliArgs.toTypedArray())?.toString() ?: "INTERNAL_ERROR"
            } catch (t: Throwable) {
                ps.println("Dynamic K2JVMCompiler threw: ${t.message}")
                "INTERNAL_ERROR"
            }
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            val text = baos.toString(StandardCharsets.UTF_8.name()).trim()
            val ok = exit == "OK"
            val errors = if (ok) emptyList() else text.lines().filter { it.isNotBlank() }.ifEmpty {
                listOf("Kotlin compiler exited with $exit")
            }
            return CompileOutcome(success = ok, elapsedMs = elapsedMs, errors = errors)
        }
    }

    companion object {
        const val EMBEDDED_KOTLIN_VERSION = "2.4.10"

        private val embeddedStdlibJar: File? = runCatching {
            val uri = Unit::class.java.protectionDomain?.codeSource?.location?.toURI()
            uri?.let(::File)?.takeIf { it.exists() }
        }.getOrNull()

        /**
         * Strips positional or destination/classpath overrides from user compiler args so `flashd`
         * controls output staging, classpath, and incremental source file selection cleanly.
         */
        internal fun filterSafeCompilerArgs(rawArgs: List<String>): List<String> {
            val out = ArrayList<String>(rawArgs.size)
            var i = 0
            while (i < rawArgs.size) {
                val arg = rawArgs[i]
                when {
                    arg == "-d" || arg == "-classpath" || arg == "-cp" || arg == "-module-name" -> {
                        i += 2
                    }
                    arg.startsWith("-Xfriend-paths=") || arg.startsWith("-Xjava-source-roots=") -> {
                        i += 1
                    }
                    else -> {
                        out.add(arg)
                        i += 1
                    }
                }
            }
            return out
        }

        private fun isKotlinStdlibEntry(file: File): Boolean {
            val name = file.name.lowercase(Locale.ROOT)
            return name.startsWith("kotlin-stdlib") && name.endsWith(".jar")
        }
    }
}

/**
 * Warm in-process Java compiler backed by JDK `ToolProvider.getSystemJavaCompiler()`.
 */
class WarmJavaCompiler {
    private val javac by lazy {
        ToolProvider.getSystemJavaCompiler()
            ?: throw IllegalStateException(
                "No system Java compiler found. Run flashd on a full JDK (JAVA_HOME), not a JRE."
            )
    }

    fun compile(
        javaFiles: List<File>,
        outputDir: File,
        classpathEntries: List<File>,
        spec: ProjectSpec,
    ): CompileOutcome {
        if (javaFiles.isEmpty()) return CompileOutcome(success = true, elapsedMs = 0L)
        outputDir.mkdirs()

        val t0 = System.nanoTime()
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        val validCp = classpathEntries.filter { it.exists() }

        val options = ArrayList<String>(16)
        options.add("-d")
        options.add(outputDir.absolutePath)
        if (validCp.isNotEmpty()) {
            options.add("-classpath")
            options.add(validCp.joinToString(File.pathSeparator) { it.absolutePath })
        }
        val sourceCompat = normalizeJavaVersion(spec.javaSourceCompatibility)
        val targetCompat = normalizeJavaVersion(spec.javaTargetCompatibility)
        if (sourceCompat.isNotEmpty()) {
            options.add("-source")
            options.add(sourceCompat)
        }
        if (targetCompat.isNotEmpty()) {
            options.add("-target")
            options.add(targetCompat)
        }
        options.add("-encoding")
        options.add("UTF-8")
        options.add("-Xlint:-options")
        options.add("-proc:none")

        val ok = javac.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8).use { fm ->
            val units = fm.getJavaFileObjectsFromFiles(javaFiles)
            val task = javac.getTask(null, fm, diagnostics, options, null, units)
            task.call() == true
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        for (d in diagnostics.diagnostics) {
            val src = d.source?.name?.let { "$it:${d.lineNumber}:${d.columnNumber}: " }.orEmpty()
            val msg = "$src${d.getMessage(Locale.ROOT)}"
            when (d.kind) {
                Diagnostic.Kind.ERROR -> errors.add(msg)
                Diagnostic.Kind.WARNING, Diagnostic.Kind.MANDATORY_WARNING -> warnings.add(msg)
                else -> Unit
            }
        }
        if (!ok && errors.isEmpty()) {
            errors.add("javac failed with no diagnostic message")
        }
        return CompileOutcome(
            success = ok && errors.isEmpty(),
            elapsedMs = elapsedMs,
            errors = errors,
            warnings = warnings,
        )
    }

    companion object {
        internal fun normalizeJavaVersion(raw: String): String {
            val cleaned = raw.trim().removePrefix("VERSION_").replace('_', '.')
            return when (cleaned) {
                "1.8", "8" -> "1.8"
                else -> cleaned
            }
        }
    }
}
