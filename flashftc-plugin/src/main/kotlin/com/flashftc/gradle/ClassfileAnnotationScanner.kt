package com.flashftc.gradle

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.security.MessageDigest

internal data class ScannedClassInfo(
    val file: File,
    val binaryName: String,
    val superName: String?,
    val interfaces: List<String>,
    val contentSha256: String,
    val isPinned: Boolean,
    val pinIncludeSubclasses: Boolean,
    val isExcluded: Boolean,
    val isInterface: Boolean,
    val isOpModeCandidate: Boolean,
    val hasOpModeRegistrar: Boolean,
    val hasBeforeReloadHook: Boolean,
    val hasAfterReloadHook: Boolean,
    val hasHardwareAnnotation: Boolean,
    val isPanelsConfig: Boolean = false,
    val hasPedroTuner: Boolean = false,
    val isFtcDashboardConfig: Boolean = false,
)

internal data class ClassFilterOutcome(
    val includedClasses: List<ScannedClassInfo>,
    val pinnedClassNames: Set<String>,
    val excludedClassNames: Set<String>,
    val pinnedClassHashes: Map<String, String> = emptyMap(),
    val opModeClasses: List<String> = emptyList(),
    val registrarClasses: List<String> = emptyList(),
    val beforeReloadClasses: List<String> = emptyList(),
    val afterReloadClasses: List<String> = emptyList(),
    val hardwareClasses: List<String> = emptyList(),
    val panelsConfigClasses: List<String> = emptyList(),
    val pedroTunerClasses: List<String> = emptyList(),
    val ftcDashboardConfigClasses: List<String> = emptyList(),
)

/**
 * Fast single-pass ASM bytecode scanner over compiled `.class` files that simultaneously:
 * 1. Computes per-file SHA-256 content hashes (reused by incremental per-class D8 caching).
 * 2. Discovers `@Pinned` classes (plus transitive subclasses when `includeSubclasses = true`),
 *    `@HotReloadExclude` classes, and Android generated `R` / `R$*` / `BuildConfig` classes.
 * 3. Pre-indexes FTC entry points & hooks so the Control Hub only loads ~12 classes instead of
 *    scanning every class in the DEX via reflection:
 *    - `opModeClasses`: concrete public classes annotated with `@TeleOp` or `@Autonomous` (not `@Disabled`)
 *    - `registrarClasses`: classes containing a method annotated with `@OpModeRegistrar`
 *    - `beforeReloadClasses`: classes containing a method annotated with `@OnBeforeHotReload`
 *    - `afterReloadClasses`: classes containing a method annotated with `@OnAfterHotReload`
 *    - `hardwareClasses`: classes annotated with FTC hardware device annotations
 */
internal object ClassfileAnnotationScanner {
    private const val PINNED_DESC = "Lcom/flashftc/annotations/Pinned;"
    private const val EXCLUDE_DESC = "Lcom/flashftc/annotations/HotReloadExclude;"

    private const val TELEOP_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/TeleOp;"
    private const val AUTONOMOUS_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/Autonomous;"
    private const val DISABLED_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/Disabled;"
    private const val OPMODE_REGISTRAR_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/OpModeRegistrar;"

    private const val BEFORE_RELOAD_DESC = "Lcom/flashftc/annotations/OnBeforeHotReload;"
    private const val AFTER_RELOAD_DESC = "Lcom/flashftc/annotations/OnAfterHotReload;"

    private const val PANELS_CONFIGURABLE_DESC = "Lcom/bylazar/configurables/annotations/Configurable;"
    private const val PANELS_IGNORE_CONFIGURABLE_DESC = "Lcom/bylazar/configurables/annotations/IgnoreConfigurable;"
    private const val PEDRO_TUNER_DESC = "Lcom/pedropathing/tuning/autotune/Tuner;"
    private const val FTC_DASHBOARD_CONFIG_DESC = "Lcom/acmerobotics/dashboard/config/Config;"

    private val HARDWARE_ANNOTATION_DESCS = setOf(
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/I2cDeviceType;",
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/MotorType;",
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/ServoType;",
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/AnalogSensorType;",
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/DigitalIoDeviceType;",
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/DeviceProperties;",
        "Lcom/qualcomm/robotcore/hardware/configuration/annotations/DevicesProperties;",
    )

    private const val NON_CONCRETE_MASK =
        Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE or Opcodes.ACC_ENUM or Opcodes.ACC_ANNOTATION

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun scanAndFilter(
        classFiles: Collection<File>,
        hotReloadPackages: List<String>,
        configuredPinnedClasses: Set<String>,
        configuredPinnedPackages: List<String>,
    ): ClassFilterOutcome {
        val hotPrefixes = hotReloadPackages
            .map { it.trim().removeSuffix(".") }
            .filter { it.isNotEmpty() }
            .map { "$it." }
        val pinnedPkgPrefixes = configuredPinnedPackages
            .map { it.trim().removeSuffix(".") }
            .filter { it.isNotEmpty() }
            .map { "$it." }

        val sha256Digest = MessageDigest.getInstance("SHA-256")
        val scanned = ArrayList<ScannedClassInfo>(classFiles.size)
        for (file in classFiles) {
            if (!file.isFile || !file.name.endsWith(".class")) continue
            val info = inspectClassFile(file, sha256Digest) ?: continue
            scanned.add(info)
        }

        // Compute direct pinned & subclass-inheriting pinned roots
        val pinned = LinkedHashSet<String>(configuredPinnedClasses)
        val pinnedSubclassRoots = LinkedHashSet<String>()
        val excluded = LinkedHashSet<String>()

        for (cls in scanned) {
            if (cls.isPinned) {
                pinned.add(cls.binaryName)
                if (cls.pinIncludeSubclasses) {
                    pinnedSubclassRoots.add(cls.binaryName)
                }
            }
            if (cls.isExcluded) {
                excluded.add(cls.binaryName)
            }
        }

        // Propagate @Pinned(includeSubclasses = true) transitively across subclasses/implementations
        var changed = true
        while (changed) {
            changed = false
            for (cls in scanned) {
                if (cls.binaryName in pinnedSubclassRoots) continue
                val extendsPinned = cls.superName != null && cls.superName in pinnedSubclassRoots
                val implementsPinned = cls.interfaces.any { it in pinnedSubclassRoots }
                if (extendsPinned || implementsPinned) {
                    pinned.add(cls.binaryName)
                    pinnedSubclassRoots.add(cls.binaryName)
                    changed = true
                }
            }
        }

        val includedByName = LinkedHashMap<String, ScannedClassInfo>(scanned.size)
        val pinnedHashes = LinkedHashMap<String, String>()
        for (cls in scanned) {
            val name = cls.binaryName
            if (isGeneratedResourceOrConfig(name)) {
                excluded.add(name)
                continue
            }
            if (isPinnedName(name, pinned, pinnedPkgPrefixes)) {
                pinned.add(name)
                pinnedHashes.putIfAbsent(name, cls.contentSha256)
                continue
            }
            if (isExcludedName(name, excluded)) {
                excluded.add(name)
                continue
            }
            if (hotPrefixes.isEmpty() || hotPrefixes.any { name.startsWith(it) }) {
                includedByName.putIfAbsent(name, cls)
            }
        }

        val includedSorted = includedByName.values.sortedBy { it.binaryName }
        val opModeClasses = ArrayList<String>()
        val registrarClasses = ArrayList<String>()
        val beforeReloadClasses = ArrayList<String>()
        val afterReloadClasses = ArrayList<String>()
        val hardwareClasses = ArrayList<String>()
        val panelsConfigClasses = ArrayList<String>()
        val pedroTunerClasses = ArrayList<String>()
        val ftcDashboardConfigClasses = ArrayList<String>()

        for (cls in includedSorted) {
            if (cls.isOpModeCandidate) opModeClasses.add(cls.binaryName)
            if (cls.hasOpModeRegistrar) registrarClasses.add(cls.binaryName)
            if (cls.hasBeforeReloadHook) beforeReloadClasses.add(cls.binaryName)
            if (cls.hasAfterReloadHook) afterReloadClasses.add(cls.binaryName)
            if (cls.hasHardwareAnnotation) hardwareClasses.add(cls.binaryName)
            if (cls.isPanelsConfig) panelsConfigClasses.add(cls.binaryName)
            if (cls.hasPedroTuner) pedroTunerClasses.add(cls.binaryName)
            if (cls.isFtcDashboardConfig) ftcDashboardConfigClasses.add(cls.binaryName)
        }

        return ClassFilterOutcome(
            includedClasses = includedSorted,
            pinnedClassNames = pinned,
            excludedClassNames = excluded,
            pinnedClassHashes = LinkedHashMap(pinnedHashes.toSortedMap()),
            opModeClasses = opModeClasses,
            registrarClasses = registrarClasses,
            beforeReloadClasses = beforeReloadClasses,
            afterReloadClasses = afterReloadClasses,
            hardwareClasses = hardwareClasses,
            panelsConfigClasses = panelsConfigClasses,
            pedroTunerClasses = pedroTunerClasses,
            ftcDashboardConfigClasses = ftcDashboardConfigClasses,
        )
    }

    private fun isGeneratedResourceOrConfig(name: String): Boolean {
        return name.endsWith(".R") || name.contains(".R$") || name.endsWith(".BuildConfig")
    }

    private fun isPinnedName(name: String, pinned: Set<String>, pinnedPkgPrefixes: List<String>): Boolean {
        if (name in pinned) return true
        if (pinnedPkgPrefixes.any { name.startsWith(it) }) return true
        val outer = outerClassName(name)
        return outer != null && outer in pinned
    }

    private fun isExcludedName(name: String, excluded: Set<String>): Boolean {
        if (name in excluded) return true
        val outer = outerClassName(name)
        return outer != null && outer in excluded
    }

    private fun outerClassName(name: String): String? {
        val idx = name.indexOf('$')
        return if (idx > 0) name.substring(0, idx) else null
    }

    private fun inspectClassFile(file: File, sha256Digest: MessageDigest): ScannedClassInfo? {
        return try {
            val bytes = file.readBytes()
            val contentSha256 = sha256Hex(sha256Digest, bytes)
            val reader = ClassReader(bytes)

            var binaryName = ""
            var superName: String? = null
            var interfaces: List<String> = emptyList()
            var classAccess = 0
            var isPinned = false
            var pinIncludeSubclasses = true
            var isExcluded = false
            var hasTeleOp = false
            var hasAutonomous = false
            var hasDisabled = false
            var hasOpModeRegistrar = false
            var hasBeforeReloadHook = false
            var hasAfterReloadHook = false
            var hasHardwareAnnotation = false
            var hasPanelsConfigurable = false
            var hasPanelsIgnoreConfigurable = false
            var hasPedroTuner = false
            var hasFtcDashboardConfig = false

            val methodVisitor = object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    when (descriptor) {
                        OPMODE_REGISTRAR_DESC -> hasOpModeRegistrar = true
                        BEFORE_RELOAD_DESC -> hasBeforeReloadHook = true
                        AFTER_RELOAD_DESC -> hasAfterReloadHook = true
                        PEDRO_TUNER_DESC -> if (visible) hasPedroTuner = true
                    }
                    return null
                }
            }

            reader.accept(
                object : ClassVisitor(Opcodes.ASM9) {
                    override fun visit(
                        version: Int,
                        access: Int,
                        name: String,
                        signature: String?,
                        superClass: String?,
                        ifaces: Array<out String>?,
                    ) {
                        classAccess = access
                        binaryName = name.replace('/', '.')
                        superName = superClass?.replace('/', '.')
                        interfaces = ifaces?.map { it.replace('/', '.') } ?: emptyList()
                    }

                    override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                        return when (descriptor) {
                            PINNED_DESC -> {
                                isPinned = true
                                object : AnnotationVisitor(Opcodes.ASM9) {
                                    override fun visit(name: String?, value: Any?) {
                                        if (name == "includeSubclasses" && value is Boolean) {
                                            pinIncludeSubclasses = value
                                        }
                                    }
                                }
                            }
                            EXCLUDE_DESC -> {
                                isExcluded = true
                                null
                            }
                            TELEOP_DESC -> {
                                hasTeleOp = true
                                null
                            }
                            AUTONOMOUS_DESC -> {
                                hasAutonomous = true
                                null
                            }
                            DISABLED_DESC -> {
                                hasDisabled = true
                                null
                            }
                            in HARDWARE_ANNOTATION_DESCS -> {
                                hasHardwareAnnotation = true
                                null
                            }
                            PANELS_CONFIGURABLE_DESC -> {
                                if (visible) hasPanelsConfigurable = true
                                null
                            }
                            PANELS_IGNORE_CONFIGURABLE_DESC -> {
                                if (visible) hasPanelsIgnoreConfigurable = true
                                null
                            }
                            FTC_DASHBOARD_CONFIG_DESC -> {
                                if (visible) hasFtcDashboardConfig = true
                                null
                            }
                            else -> null
                        }
                    }

                    override fun visitMethod(
                        access: Int,
                        name: String,
                        descriptor: String,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): MethodVisitor? {
                        if (name == "<init>" || name == "<clinit>") return null
                        return methodVisitor
                    }
                },
                ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
            )

            if (binaryName.isEmpty()) return null

            val isConcretePublic =
                (classAccess and Opcodes.ACC_PUBLIC) != 0 &&
                    (classAccess and NON_CONCRETE_MASK) == 0

            ScannedClassInfo(
                file = file,
                binaryName = binaryName,
                superName = superName,
                interfaces = interfaces,
                contentSha256 = contentSha256,
                isPinned = isPinned,
                pinIncludeSubclasses = pinIncludeSubclasses,
                isExcluded = isExcluded,
                isInterface = (classAccess and Opcodes.ACC_INTERFACE) != 0,
                isOpModeCandidate = isConcretePublic && (hasTeleOp || hasAutonomous) && !hasDisabled,
                hasOpModeRegistrar = hasOpModeRegistrar,
                hasBeforeReloadHook = hasBeforeReloadHook,
                hasAfterReloadHook = hasAfterReloadHook,
                hasHardwareAnnotation = hasHardwareAnnotation,
                isPanelsConfig = hasPanelsConfigurable && !hasPanelsIgnoreConfigurable,
                hasPedroTuner = hasPedroTuner,
                isFtcDashboardConfig = hasFtcDashboardConfig && !hasDisabled,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Hex(digest: MessageDigest, bytes: ByteArray): String {
        digest.reset()
        val hash = digest.digest(bytes)
        val chars = CharArray(hash.size * 2)
        var i = 0
        for (b in hash) {
            val v = b.toInt() and 0xFF
            chars[i++] = HEX_CHARS[v ushr 4]
            chars[i++] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}
