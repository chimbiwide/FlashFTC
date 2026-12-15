package com.flashftc.runtime

import android.content.Context
import com.flashftc.annotations.OnAfterHotReload
import com.flashftc.annotations.OnBeforeHotReload
import com.flashftc.protocol.FlashManifest
import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import com.qualcomm.robotcore.eventloop.opmode.Disabled
import com.qualcomm.robotcore.eventloop.opmode.OpMode
import com.qualcomm.robotcore.eventloop.opmode.OpModeManager
import com.qualcomm.robotcore.eventloop.opmode.OpModeRegistrar
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import com.qualcomm.robotcore.util.RobotLog
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMeta
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal data class LoadedClassEntry(
    val className: String,
    val loadedClass: Class<*>? = null,
    val loadWarning: String? = null,
    val loadError: Throwable? = null,
)

internal data class DiscoveredOpMode(
    val meta: OpModeMeta,
    val opModeClass: Class<out OpMode>,
)

internal data class HookMethod(
    val declaringClass: Class<*>,
    val method: Method,
    val instance: Any?,
)

internal data class ScanResult(
    val opModes: List<DiscoveredOpMode>,
    val registrarMethods: List<Method>,
    val beforeReloadHooks: List<HookMethod>,
    val afterReloadHooks: List<HookMethod>,
    val hardwareConfigClasses: List<Class<*>>,
    val warnings: List<String>,
    val inspectedClassCount: Int = 0,
)

/**
 * Scans classes in a [LoadedGeneration] to discover FTC OpModes (`@TeleOp`, `@Autonomous`),
 * `@OpModeRegistrar` methods, FlashFTC lifecycle hooks (`@OnBeforeHotReload`, `@OnAfterHotReload`),
 * and custom hardware configuration classes.
 *
 * When `manifest.preIndexed == true`, ONLY the union of pre-indexed class names from the build-time
 * ASM pass is loaded (~12 classes instead of 150+), and each class only runs the reflection checks
 * for its indexed categories—eliminating `declaredMethods` and `@kotlin.Metadata` reflection over
 * all non-matching classes.
 */
internal object ClassScanner {
    private const val TAG = "FlashFTC:Scanner"
    internal const val PARALLEL_LOAD_THRESHOLD = 4
    internal const val LOADER_THREAD_COUNT = 4

    private val loaderThreadCounter = AtomicInteger(1)
    private val loaderPool: ThreadPoolExecutor = ThreadPoolExecutor(
        LOADER_THREAD_COUNT,
        LOADER_THREAD_COUNT,
        120L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread(r, "FlashFTC-Loader-${loaderThreadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val HARDWARE_ANNOTATION_NAMES = setOf(
        "com.qualcomm.robotcore.hardware.configuration.annotations.I2cDeviceType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.MotorType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.ServoType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.AnalogSensorType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.DigitalIoDeviceType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.DeviceProperties",
        "com.qualcomm.robotcore.hardware.configuration.annotations.DevicesProperties",
    )

    private val hardwareAnnotationClasses: Array<Class<out Annotation>> by lazy {
        HARDWARE_ANNOTATION_NAMES.mapNotNull { name ->
            runCatching {
                @Suppress("UNCHECKED_CAST")
                Class.forName(name) as Class<out Annotation>
            }.getOrNull()
        }.toTypedArray()
    }

    fun scan(generation: LoadedGeneration): ScanResult {
        val manifest = generation.manifest
        return if (manifest.preIndexed) {
            scanPreIndexed(manifest, generation.classLoader)
        } else {
            scanAllClasses(generation.classNames, generation.classLoader)
        }
    }

    /**
     * Determines whether a DEX class name can be safely skipped during a non-pre-indexed fallback
     * scan (e.g. raw CLI deploy without manifest).
     *
     * Skips D8 synthetic lambdas, Kotlin companion/WhenMappings/DefaultImpls/inline-lambda classes,
     * anonymous numeric inner classes (`Foo$1`), and Android `R`/`BuildConfig` classes, while
     * preserving named static inner classes (`Outer$InnerOpMode`, `Outer$InnerHookObject`).
     */
    internal fun shouldSkipInFallbackScan(className: String): Boolean {
        if (className.endsWith(".R") || className.contains(".R$") || className.endsWith(".BuildConfig")) {
            return true
        }
        val firstDollar = className.indexOf('$')
        if (firstDollar < 0) return false

        if (className.contains("\$\$ExternalSyntheticLambda") ||
            className.contains("\$\$Lambda\$") ||
            className.contains("\$-CC") ||
            className.contains("\$inlined\$") ||
            className.endsWith("\$Companion") ||
            className.endsWith("\$WhenMappings") ||
            className.endsWith("\$DefaultImpls")
        ) {
            return true
        }

        // Anonymous inner classes end with $<digits> (e.g. Foo$1, Foo$bar$2)
        val lastDollar = className.lastIndexOf('$')
        if (lastDollar >= 0 && lastDollar + 1 < className.length) {
            var allDigits = true
            for (i in (lastDollar + 1) until className.length) {
                val c = className[i]
                if (c !in '0'..'9') {
                    allDigits = false
                    break
                }
            }
            if (allDigits) return true
        }

        return false
    }

    /**
     * Collects the deduplicated ordered union of pre-indexed candidate class names from [manifest].
     */
    internal fun collectPreIndexedCandidates(manifest: FlashManifest): List<String> {
        val hasExtras = manifest.registrarClasses.isNotEmpty() ||
            manifest.beforeReloadClasses.isNotEmpty() ||
            manifest.afterReloadClasses.isNotEmpty() ||
            manifest.hardwareClasses.isNotEmpty()
        if (!hasExtras) {
            return manifest.opModeClasses.distinct()
        }
        val all = LinkedHashSet<String>(
            manifest.opModeClasses.size +
                manifest.registrarClasses.size +
                manifest.beforeReloadClasses.size +
                manifest.afterReloadClasses.size +
                manifest.hardwareClasses.size
        )
        all.addAll(manifest.opModeClasses)
        all.addAll(manifest.registrarClasses)
        all.addAll(manifest.beforeReloadClasses)
        all.addAll(manifest.afterReloadClasses)
        all.addAll(manifest.hardwareClasses)
        return ArrayList(all)
    }

    /**
     * Loads [candidates] via [classLoader], fanning out across the persistent 4-thread
     * `FlashFTC-Loader` daemon pool (matching RK3328's 4 Cortex-A53 cores) when
     * `candidates.size >= PARALLEL_LOAD_THRESHOLD`, and returns results in exact candidate index order.
     */
    internal fun loadClassesForPreIndexed(
        candidates: List<String>,
        classLoader: ClassLoader,
    ): Array<LoadedClassEntry> {
        val n = candidates.size
        if (n == 0) return emptyArray()
        if (n < PARALLEL_LOAD_THRESHOLD) {
            return Array(n) { i -> tryLoadClass(classLoader, candidates[i]) }
        }

        val outcomes = arrayOfNulls<LoadedClassEntry>(n)
        runParallelIndexLoop(n) { idx ->
            outcomes[idx] = tryLoadClass(classLoader, candidates[idx])
        }
        return Array(n) { i -> outcomes[i] ?: tryLoadClass(classLoader, candidates[i]) }
    }

    private fun runParallelIndexLoop(count: Int, task: (Int) -> Unit) {
        val nextIndex = AtomicInteger(0)
        val workerCount = minOf(LOADER_THREAD_COUNT, count)
        val poolWorkers = (workerCount - 1).coerceAtLeast(0)
        val latch = CountDownLatch(poolWorkers)

        val workLoop = {
            while (true) {
                val idx = nextIndex.getAndIncrement()
                if (idx >= count) break
                task(idx)
            }
        }

        for (w in 0 until poolWorkers) {
            val submitted = try {
                loaderPool.execute {
                    try {
                        workLoop()
                    } finally {
                        latch.countDown()
                    }
                }
                true
            } catch (_: Throwable) {
                false
            }
            if (!submitted) {
                latch.countDown()
            }
        }

        // Calling thread participates as worker #0 to avoid an idle context switch
        workLoop()

        if (poolWorkers > 0) {
            try {
                latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun tryLoadClass(classLoader: ClassLoader, className: String): LoadedClassEntry {
        return try {
            LoadedClassEntry(
                className = className,
                loadedClass = classLoader.loadClass(className),
            )
        } catch (t: Throwable) {
            LoadedClassEntry(
                className = className,
                loadWarning = "Failed to load $className: ${t.javaClass.simpleName}: ${t.message}",
                loadError = t,
            )
        }
    }

    private data class OpModeCandidateOutcome(
        val opMode: DiscoveredOpMode? = null,
        val warning: String? = null,
        val error: Throwable? = null,
        val errorClassName: String? = null,
        val isLoadError: Boolean = false,
    )

    private fun scanPreIndexed(
        manifest: FlashManifest,
        classLoader: ClassLoader,
    ): ScanResult {
        val opModes = ArrayList<DiscoveredOpMode>(manifest.opModeClasses.size)
        val registrars = ArrayList<Method>(manifest.registrarClasses.size)
        val beforeHooks = ArrayList<HookMethod>(manifest.beforeReloadClasses.size)
        val afterHooks = ArrayList<HookMethod>(manifest.afterReloadClasses.size)
        val hardwareClasses = ArrayList<Class<*>>(manifest.hardwareClasses.size)
        val warnings = ArrayList<String>()

        val hasExtras = manifest.registrarClasses.isNotEmpty() ||
            manifest.beforeReloadClasses.isNotEmpty() ||
            manifest.afterReloadClasses.isNotEmpty() ||
            manifest.hardwareClasses.isNotEmpty()

        // Ultra-fast common path: only @TeleOp/@Autonomous OpMode classes (zero declaredMethods)
        if (!hasExtras) {
            val candidates = deduplicateOrdered(manifest.opModeClasses)
            if (candidates.size >= PARALLEL_LOAD_THRESHOLD) {
                val outcomes = arrayOfNulls<OpModeCandidateOutcome>(candidates.size)
                runParallelIndexLoop(candidates.size) { idx ->
                    val className = candidates[idx]
                    val loaded = tryLoadClass(classLoader, className)
                    val clazz = loaded.loadedClass
                    if (clazz == null) {
                        outcomes[idx] = OpModeCandidateOutcome(
                            warning = loaded.loadWarning,
                            error = loaded.loadError,
                            errorClassName = className,
                            isLoadError = true,
                        )
                    } else {
                        val localOpModes = ArrayList<DiscoveredOpMode>(1)
                        val localWarnings = ArrayList<String>(1)
                        var inspectErr: Throwable? = null
                        try {
                            scanOpModeClass(clazz, localOpModes, localWarnings)
                        } catch (t: Throwable) {
                            localWarnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                            inspectErr = t
                        }
                        outcomes[idx] = OpModeCandidateOutcome(
                            opMode = localOpModes.firstOrNull(),
                            warning = localWarnings.firstOrNull(),
                            error = inspectErr,
                            errorClassName = className,
                            isLoadError = false,
                        )
                    }
                }
                for (i in outcomes.indices) {
                    val outcome = outcomes[i] ?: continue
                    outcome.opMode?.let { opModes.add(it) }
                    outcome.warning?.let { warnings.add(it) }
                    val err = outcome.error
                    if (err != null && outcome.errorClassName != null) {
                        if (outcome.isLoadError) {
                            RobotLog.ww(TAG, err, "Skipping unloadable class %s", outcome.errorClassName)
                        } else {
                            RobotLog.ww(TAG, err, "Error inspecting class %s", outcome.errorClassName)
                        }
                    }
                }
            } else {
                for (i in candidates.indices) {
                    val className = candidates[i]
                    val clazz = loadClassOrWarn(classLoader, className, warnings) ?: continue
                    try {
                        scanOpModeClass(clazz, opModes, warnings)
                    } catch (t: Throwable) {
                        warnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                        RobotLog.ww(TAG, t, "Error inspecting class %s", className)
                    }
                }
            }
            return ScanResult(
                opModes = opModes,
                registrarMethods = registrars,
                beforeReloadHooks = beforeHooks,
                afterReloadHooks = afterHooks,
                hardwareConfigClasses = hardwareClasses,
                warnings = warnings,
                inspectedClassCount = candidates.size,
            )
        }

        val opModeSet = manifest.opModeClasses.toHashSet()
        val registrarSet = manifest.registrarClasses.toHashSet()
        val beforeSet = manifest.beforeReloadClasses.toHashSet()
        val afterSet = manifest.afterReloadClasses.toHashSet()
        val hardwareSet = manifest.hardwareClasses.toHashSet()
        val candidates = collectPreIndexedCandidates(manifest)
        val loadedEntries = loadClassesForPreIndexed(candidates, classLoader)

        for (i in loadedEntries.indices) {
            val entry = loadedEntries[i]
            val className = entry.className
            val clazz = entry.loadedClass
            if (clazz == null) {
                entry.loadWarning?.let { warnings.add(it) }
                entry.loadError?.let { RobotLog.ww(TAG, it, "Skipping unloadable class %s", className) }
                continue
            }
            try {
                if (className in opModeSet) {
                    scanOpModeClass(clazz, opModes, warnings)
                }
                val needRegistrars = className in registrarSet
                val needBefore = className in beforeSet
                val needAfter = className in afterSet
                if (needRegistrars || needBefore || needAfter) {
                    scanMethods(
                        clazz = clazz,
                        scanRegistrars = needRegistrars,
                        scanBeforeHooks = needBefore,
                        scanAfterHooks = needAfter,
                        registrarsOut = registrars,
                        beforeOut = beforeHooks,
                        afterOut = afterHooks,
                    )
                }
                if (className in hardwareSet && hasHardwareTypeAnnotation(clazz)) {
                    hardwareClasses.add(clazz)
                }
            } catch (t: Throwable) {
                warnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                RobotLog.ww(TAG, t, "Error inspecting class %s", className)
            }
        }

        return ScanResult(
            opModes = opModes,
            registrarMethods = registrars,
            beforeReloadHooks = beforeHooks,
            afterReloadHooks = afterHooks,
            hardwareConfigClasses = hardwareClasses,
            warnings = warnings,
            inspectedClassCount = candidates.size,
        )
    }

    private fun deduplicateOrdered(names: List<String>): List<String> {
        if (names.size <= 1) return names
        val seen = LinkedHashSet<String>(names.size * 2)
        seen.addAll(names)
        return ArrayList(seen)
    }

    private fun scanAllClasses(
        classNames: List<String>,
        classLoader: ClassLoader,
    ): ScanResult {
        val opModes = ArrayList<DiscoveredOpMode>()
        val registrars = ArrayList<Method>()
        val beforeHooks = ArrayList<HookMethod>()
        val afterHooks = ArrayList<HookMethod>()
        val hardwareClasses = ArrayList<Class<*>>()
        val warnings = ArrayList<String>()
        var inspected = 0

        for (i in classNames.indices) {
            val className = classNames[i]
            if (shouldSkipInFallbackScan(className)) continue
            inspected++

            val clazz = loadClassOrWarn(classLoader, className, warnings) ?: continue
            try {
                scanOpModeClass(clazz, opModes, warnings)
                scanMethods(
                    clazz = clazz,
                    scanRegistrars = true,
                    scanBeforeHooks = true,
                    scanAfterHooks = true,
                    registrarsOut = registrars,
                    beforeOut = beforeHooks,
                    afterOut = afterHooks,
                )
                if (hasHardwareTypeAnnotation(clazz)) {
                    hardwareClasses.add(clazz)
                }
            } catch (t: Throwable) {
                warnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                RobotLog.ww(TAG, t, "Error inspecting class %s", className)
            }
        }

        return ScanResult(
            opModes = opModes,
            registrarMethods = registrars,
            beforeReloadHooks = beforeHooks,
            afterReloadHooks = afterHooks,
            hardwareConfigClasses = hardwareClasses,
            warnings = warnings,
            inspectedClassCount = inspected,
        )
    }

    private fun loadClassOrWarn(
        classLoader: ClassLoader,
        className: String,
        warnings: MutableList<String>,
    ): Class<*>? {
        return try {
            classLoader.loadClass(className)
        } catch (t: Throwable) {
            warnings.add("Failed to load $className: ${t.javaClass.simpleName}: ${t.message}")
            RobotLog.ww(TAG, t, "Skipping unloadable class %s", className)
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun scanOpModeClass(
        clazz: Class<*>,
        out: MutableList<DiscoveredOpMode>,
        warnings: MutableList<String>,
    ) {
        if (clazz.isAnnotationPresent(Disabled::class.java)) return

        val teleOp = clazz.getAnnotation(TeleOp::class.java)
        val autonomous = clazz.getAnnotation(Autonomous::class.java)
        if (teleOp == null && autonomous == null) return

        if (teleOp != null && autonomous != null) {
            warnings.add("${clazz.name} has both @TeleOp and @Autonomous; skipping")
            return
        }

        if (!OpMode::class.java.isAssignableFrom(clazz)) {
            warnings.add("${clazz.name} is annotated as OpMode but does not extend OpMode")
            return
        }

        val mods = clazz.modifiers
        if (Modifier.isAbstract(mods) || Modifier.isInterface(mods) || !Modifier.isPublic(mods)) {
            return
        }
        // Only query enclosingClass (which parses DEX InnerClasses metadata) for non-static nested classes
        if (!Modifier.isStatic(mods) && clazz.name.indexOf('$') >= 0 && clazz.enclosingClass != null) {
            warnings.add("${clazz.name} is a non-static inner OpMode class; skipping")
            return
        }

        val hasNoArgCtor = try {
            val ctor = clazz.getDeclaredConstructor()
            Modifier.isPublic(ctor.modifiers)
        } catch (_: NoSuchMethodException) {
            false
        }
        if (!hasNoArgCtor) {
            warnings.add("${clazz.name} has no public zero-arg constructor; skipping")
            return
        }

        val builder = OpModeMeta.Builder()
            .setSource(OpModeMeta.Source.ANDROID_STUDIO)

        val rawName: String
        val rawGroup: String
        if (teleOp != null) {
            builder.setFlavor(OpModeMeta.Flavor.TELEOP)
            rawName = teleOp.name
            rawGroup = teleOp.group
        } else {
            builder.setFlavor(OpModeMeta.Flavor.AUTONOMOUS)
            rawName = autonomous!!.name
            rawGroup = autonomous.group
            if (autonomous.preselectTeleOp.isNotBlank()) {
                builder.setTransitionTarget(autonomous.preselectTeleOp.trim())
            }
        }

        val finalName = rawName.trim().ifEmpty { clazz.simpleName }
        if (!OpModeMeta.nameIsLegalForOpMode(finalName, false)) {
            warnings.add("${clazz.name} has illegal OpMode name '$finalName'; skipping")
            return
        }

        builder.setName(finalName)
        if (rawGroup.isNotBlank()) {
            builder.setGroup(rawGroup.trim())
        }

        out.add(
            DiscoveredOpMode(
                meta = builder.build(),
                opModeClass = clazz as Class<out OpMode>,
            )
        )
    }

    /**
     * Single-pass method inspector covering `@OpModeRegistrar`, `@OnBeforeHotReload`, and
     * `@OnAfterHotReload` so `clazz.declaredMethods` is allocated at most once per class.
     */
    private fun scanMethods(
        clazz: Class<*>,
        scanRegistrars: Boolean,
        scanBeforeHooks: Boolean,
        scanAfterHooks: Boolean,
        registrarsOut: MutableList<Method>,
        beforeOut: MutableList<HookMethod>,
        afterOut: MutableList<HookMethod>,
    ) {
        val methods = clazz.declaredMethods
        if (methods.isEmpty()) return

        var kotlinObjectChecked = false
        var kotlinObjectInstance: Any? = null

        for (i in methods.indices) {
            val method = methods[i]

            if (scanRegistrars && method.isAnnotationPresent(OpModeRegistrar::class.java)) {
                val mods = method.modifiers
                if (Modifier.isStatic(mods) && Modifier.isPublic(mods)) {
                    val params = method.parameterTypes
                    val validSignature =
                        (params.size == 1 && params[0] == OpModeManager::class.java) ||
                            (params.size == 2 && params[0] == Context::class.java && params[1] == OpModeManager::class.java)
                    if (validSignature) {
                        registrarsOut.add(method)
                    }
                }
            }

            if (scanBeforeHooks || scanAfterHooks) {
                val isBefore = scanBeforeHooks && method.isAnnotationPresent(OnBeforeHotReload::class.java)
                val isAfter = scanAfterHooks && method.isAnnotationPresent(OnAfterHotReload::class.java)
                if (!isBefore && !isAfter) continue
                if (method.parameterTypes.isNotEmpty()) continue

                val isStatic = Modifier.isStatic(method.modifiers)
                val targetInstance = if (isStatic) {
                    null
                } else {
                    if (!kotlinObjectChecked) {
                        kotlinObjectChecked = true
                        kotlinObjectInstance = resolveKotlinObjectInstance(clazz)
                    }
                    kotlinObjectInstance ?: continue
                }

                method.isAccessible = true
                val hook = HookMethod(clazz, method, targetInstance)
                if (isBefore) beforeOut.add(hook)
                if (isAfter) afterOut.add(hook)
            }
        }
    }

    private fun resolveKotlinObjectInstance(clazz: Class<*>): Any? {
        return runCatching {
            val field = clazz.getDeclaredField("INSTANCE")
            if (Modifier.isStatic(field.modifiers)) {
                field.isAccessible = true
                field.get(null)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun hasHardwareTypeAnnotation(clazz: Class<*>): Boolean {
        val resolved = hardwareAnnotationClasses
        if (resolved.isNotEmpty()) {
            for (i in resolved.indices) {
                if (clazz.isAnnotationPresent(resolved[i])) return true
            }
            return false
        }
        return clazz.declaredAnnotations.any { ann ->
            ann.annotationClass.java.name in HARDWARE_ANNOTATION_NAMES
        }
    }
}
