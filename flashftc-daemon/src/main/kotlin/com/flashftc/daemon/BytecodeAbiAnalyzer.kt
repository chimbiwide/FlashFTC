package com.flashftc.daemon

import org.jetbrains.kotlin.metadata.ProtoBuf
import org.jetbrains.kotlin.metadata.deserialization.Flags
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.security.MessageDigest

/**
 * Full single-pass ASM + Kotlin-metadata analysis of a single compiled `.class` file.
 *
 * Combines:
 * 1. Exact FTC hot-reload annotation & pinning metadata (matching `ClassfileAnnotationScanner`).
 * 2. Strict ABI fingerprint ([abiHash]) covering class header, superclass/interfaces, generics,
 *    nest/sealed hierarchy, non-private fields + `ConstantValue` (`const val` / `static final`),
 *    non-private method descriptors/exceptions/annotations/defaults, class annotations, and
 *    `@kotlin.Metadata` (`d1`, `d2`, `k`, `mv`, `xi`).
 * 3. Kotlin inline-member detection ([hasNonPrivateInline]) decoded directly from `@kotlin.Metadata`
 *    protobuf flags so editing even the *body* of a non-private `inline fun` or `inline` property
 *    accessor widens automatically to a full recompile.
 */
data class AnalyzedClass(
    val file: File,
    val binaryName: String,
    val superName: String?,
    val interfaces: List<String>,
    val sourceFile: String?,
    val contentSha256: String,
    val abiHash: String,
    val kotlinMetadataKind: Int,
    val hasNonPrivateInline: Boolean,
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
) {
    /** Package prefix derived from [binaryName], or empty string for the default package. */
    val packageName: String
        get() {
            val dot = binaryName.lastIndexOf('.')
            return if (dot > 0) binaryName.substring(0, dot) else ""
        }

    /** True for Kotlin file facades (`*Kt.class`, k=2) or multi-file parts (k=5) indexed in `.kotlin_module`. */
    val isKotlinPackageFacade: Boolean
        get() = kotlinMetadataKind == 2 || kotlinMetadataKind == 5
}

data class ClassFilterResult(
    val includedClasses: List<AnalyzedClass>,
    val pinnedClassNames: Set<String>,
    val excludedClassNames: Set<String>,
    val opModeClasses: List<String>,
    val registrarClasses: List<String>,
    val beforeReloadClasses: List<String>,
    val afterReloadClasses: List<String>,
    val hardwareClasses: List<String>,
    val panelsConfigClasses: List<String> = emptyList(),
    val pedroTunerClasses: List<String> = emptyList(),
    val ftcDashboardConfigClasses: List<String> = emptyList(),
)

object BytecodeAbiAnalyzer {
    private const val PINNED_DESC = "Lcom/flashftc/annotations/Pinned;"
    private const val EXCLUDE_DESC = "Lcom/flashftc/annotations/HotReloadExclude;"
    private const val KOTLIN_METADATA_DESC = "Lkotlin/Metadata;"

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

    fun analyzeClassFile(file: File, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): AnalyzedClass? {
        if (!file.isFile || !file.name.endsWith(".class")) return null
        return try {
            val bytes = file.readBytes()
            analyzeClassBytes(file, bytes, digest)
        } catch (_: Exception) {
            null
        }
    }

    fun analyzeClassBytes(
        file: File,
        bytes: ByteArray,
        digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    ): AnalyzedClass? {
        val contentSha256 = sha256Hex(digest, bytes)
        val reader = ClassReader(bytes)

        var classVersion = 0
        var classAccess = 0
        var binaryName = ""
        var classSignature: String? = null
        var superName: String? = null
        var interfaces: List<String> = emptyList()
        var sourceFile: String? = null
        var nestHost: String? = null
        val nestMembers = ArrayList<String>()
        val permittedSubclasses = ArrayList<String>()
        val namedInnerClasses = ArrayList<String>()
        var outerClassDesc: String? = null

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

        var kotlinMetadataKind = 0
        val kotlinD1 = ArrayList<String>()
        val kotlinD2 = ArrayList<String>()

        val classAnnotations = ArrayList<String>()
        val fieldSignatures = ArrayList<String>()
        val methodSignatures = ArrayList<String>()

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
                    classVersion = version
                    classAccess = access
                    binaryName = name.replace('/', '.')
                    classSignature = signature
                    superName = superClass?.replace('/', '.')
                    interfaces = ifaces?.map { it.replace('/', '.') } ?: emptyList()
                }

                override fun visitSource(source: String?, debug: String?) {
                    sourceFile = source
                }

                override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) {
                    outerClassDesc = "OUTER:$owner:$name:$descriptor"
                }

                override fun visitNestHost(host: String?) {
                    nestHost = host
                }

                override fun visitNestMember(nestMember: String?) {
                    if (nestMember != null) nestMembers.add(nestMember)
                }

                override fun visitPermittedSubclass(permittedSubclass: String?) {
                    if (permittedSubclass != null) permittedSubclasses.add(permittedSubclass)
                }

                override fun visitInnerClass(
                    name: String?,
                    outerName: String?,
                    innerName: String?,
                    access: Int,
                ) {
                    // Only named non-private inner classes are part of external ABI; anonymous
                    // method-local lambdas (innerName == null) cannot be referenced by other files.
                    if (innerName != null && (access and Opcodes.ACC_PRIVATE) == 0) {
                        namedInnerClasses.add("$name|$outerName|$innerName|$access")
                    }
                }

                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor {
                    when (descriptor) {
                        PINNED_DESC -> isPinned = true
                        EXCLUDE_DESC -> isExcluded = true
                        TELEOP_DESC -> hasTeleOp = true
                        AUTONOMOUS_DESC -> hasAutonomous = true
                        DISABLED_DESC -> hasDisabled = true
                        in HARDWARE_ANNOTATION_DESCS -> hasHardwareAnnotation = true
                        PANELS_CONFIGURABLE_DESC -> if (visible) hasPanelsConfigurable = true
                        PANELS_IGNORE_CONFIGURABLE_DESC -> if (visible) hasPanelsIgnoreConfigurable = true
                        FTC_DASHBOARD_CONFIG_DESC -> if (visible) hasFtcDashboardConfig = true
                    }

                    val annBuf = StringBuilder()
                    annBuf.append("ANN:").append(descriptor).append(':').append(visible).append('(')
                    return CanonicalAnnotationVisitor(annBuf, onFinished = {
                        annBuf.append(')')
                        classAnnotations.add(annBuf.toString())
                    }, onField = { key, value ->
                        if (descriptor == PINNED_DESC && key == "includeSubclasses" && value is Boolean) {
                            pinIncludeSubclasses = value
                        } else if (descriptor == KOTLIN_METADATA_DESC && key == "k" && value is Int) {
                            kotlinMetadataKind = value
                        }
                    }, onArrayElement = { arrayKey, elem ->
                        if (descriptor == KOTLIN_METADATA_DESC && elem is String) {
                            if (arrayKey == "d1") kotlinD1.add(elem)
                            else if (arrayKey == "d2") kotlinD2.add(elem)
                        }
                    })
                }

                override fun visitField(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    value: Any?,
                ): FieldVisitor? {
                    if ((access and Opcodes.ACC_PRIVATE) != 0) return null
                    val fieldAnns = ArrayList<String>()
                    val constValRepr = formatConstantValue(value)
                    return object : FieldVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(desc: String, visible: Boolean): AnnotationVisitor {
                            val buf = StringBuilder()
                            buf.append(desc).append(':').append(visible).append('(')
                            return CanonicalAnnotationVisitor(buf, onFinished = {
                                buf.append(')')
                                fieldAnns.add(buf.toString())
                            })
                        }

                        override fun visitEnd() {
                            fieldAnns.sort()
                            fieldSignatures.add(
                                "F:$name:$descriptor|acc=$access|sig=$signature|val=$constValRepr|anns=$fieldAnns"
                            )
                        }
                    }
                }

                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor? {
                    val isPrivate = (access and Opcodes.ACC_PRIVATE) != 0
                    val isClinit = name == "<clinit>"
                    val isInit = name == "<init>"
                    if (isClinit) return null

                    val methodAnns = ArrayList<String>()
                    val paramAnns = ArrayList<String>()
                    var defaultValStr = ""

                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(desc: String, visible: Boolean): AnnotationVisitor? {
                            if (!isInit) {
                                when (desc) {
                                    OPMODE_REGISTRAR_DESC -> hasOpModeRegistrar = true
                                    BEFORE_RELOAD_DESC -> hasBeforeReloadHook = true
                                    AFTER_RELOAD_DESC -> hasAfterReloadHook = true
                                    PEDRO_TUNER_DESC -> if (visible) hasPedroTuner = true
                                }
                            }
                            if (isPrivate) return null
                            val buf = StringBuilder()
                            buf.append(desc).append(':').append(visible).append('(')
                            return CanonicalAnnotationVisitor(buf, onFinished = {
                                buf.append(')')
                                methodAnns.add(buf.toString())
                            })
                        }

                        override fun visitParameterAnnotation(
                            parameter: Int,
                            desc: String,
                            visible: Boolean,
                        ): AnnotationVisitor? {
                            if (isPrivate) return null
                            val buf = StringBuilder()
                            buf.append("P").append(parameter).append(':').append(desc).append(':').append(visible).append('(')
                            return CanonicalAnnotationVisitor(buf, onFinished = {
                                buf.append(')')
                                paramAnns.add(buf.toString())
                            })
                        }

                        override fun visitAnnotationDefault(): AnnotationVisitor? {
                            if (isPrivate) return null
                            val buf = StringBuilder("DEF(")
                            return CanonicalAnnotationVisitor(buf, onFinished = {
                                buf.append(')')
                                defaultValStr = buf.toString()
                            })
                        }

                        override fun visitEnd() {
                            if (isPrivate) return
                            methodAnns.sort()
                            paramAnns.sort()
                            val exStr = exceptions?.sorted()?.joinToString(",") ?: ""
                            methodSignatures.add(
                                "M:$name:$descriptor|acc=$access|sig=$signature|ex=$exStr|def=$defaultValStr|anns=$methodAnns|panns=$paramAnns"
                            )
                        }
                    }
                }
            },
            // SKIP_CODE skips method bytecode (including LineNumberTable & LocalVariableTable inside Code),
            // while keeping SourceFile (visitSource) intact for fast source-to-class tracking.
            ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )

        if (binaryName.isEmpty()) return null

        val hasNonPrivateInline = detectNonPrivateInline(
            kind = kotlinMetadataKind,
            d1 = kotlinD1,
            d2 = kotlinD2,
        )

        // Assemble canonical deterministic ABI string
        classAnnotations.sort()
        nestMembers.sort()
        permittedSubclasses.sort()
        namedInnerClasses.sort()
        fieldSignatures.sort()
        methodSignatures.sort()

        val abiBuilder = StringBuilder(512)
        abiBuilder.append("C:").append(binaryName)
            .append("|v=").append(classVersion)
            .append("|acc=").append(classAccess)
            .append("|sig=").append(classSignature)
            .append("|super=").append(superName)
            .append("|ifaces=").append(interfaces.joinToString(","))
            .append("|outer=").append(outerClassDesc)
            .append("|nh=").append(nestHost)
            .append("|nm=").append(nestMembers.joinToString(","))
            .append("|ps=").append(permittedSubclasses.joinToString(","))
            .append("|ic=").append(namedInnerClasses.joinToString(","))
            .append('\n')
        for (a in classAnnotations) abiBuilder.append(a).append('\n')
        for (f in fieldSignatures) abiBuilder.append(f).append('\n')
        for (m in methodSignatures) abiBuilder.append(m).append('\n')

        val abiHash = sha256Hex(digest, abiBuilder.toString().toByteArray(Charsets.UTF_8))

        val isConcretePublic =
            (classAccess and Opcodes.ACC_PUBLIC) != 0 &&
                (classAccess and NON_CONCRETE_MASK) == 0

        return AnalyzedClass(
            file = file,
            binaryName = binaryName,
            superName = superName,
            interfaces = interfaces,
            sourceFile = sourceFile,
            contentSha256 = contentSha256,
            abiHash = abiHash,
            kotlinMetadataKind = kotlinMetadataKind,
            hasNonPrivateInline = hasNonPrivateInline,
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
    }

    /**
     * Applies FlashFTC package filtering, `@Pinned` (with transitive subclass propagation),
     * `@HotReloadExclude`, and generated `R`/`BuildConfig` filtering across [allClasses].
     */
    fun filterAndIndex(
        allClasses: Collection<AnalyzedClass>,
        hotReloadPackages: List<String>,
        configuredPinnedClasses: Set<String>,
        configuredPinnedPackages: List<String>,
    ): ClassFilterResult {
        val hotPrefixes = hotReloadPackages
            .map { it.trim().removeSuffix(".") }
            .filter { it.isNotEmpty() }
            .map { "$it." }
        val pinnedPkgPrefixes = configuredPinnedPackages
            .map { it.trim().removeSuffix(".") }
            .filter { it.isNotEmpty() }
            .map { "$it." }

        val pinned = LinkedHashSet<String>(configuredPinnedClasses)
        val pinnedSubclassRoots = LinkedHashSet<String>()
        val excluded = LinkedHashSet<String>()

        for (cls in allClasses) {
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

        // Propagate @Pinned(includeSubclasses = true) transitively
        var changed = true
        while (changed) {
            changed = false
            for (cls in allClasses) {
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

        val includedByName = LinkedHashMap<String, AnalyzedClass>(allClasses.size)
        for (cls in allClasses) {
            val name = cls.binaryName
            if (isGeneratedResourceOrConfig(name)) {
                excluded.add(name)
                continue
            }
            if (isPinnedName(name, pinned, pinnedPkgPrefixes)) {
                pinned.add(name)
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

        return ClassFilterResult(
            includedClasses = includedSorted,
            pinnedClassNames = pinned,
            excludedClassNames = excluded,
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

    /**
     * Checks `@kotlin.Metadata` protobuf flags to determine whether this Kotlin class or package
     * facade declares any non-private `inline` function or `inline` property getter/setter.
     */
    private fun detectNonPrivateInline(kind: Int, d1: List<String>, d2: List<String>): Boolean {
        if (kind != 1 && kind != 2 && kind != 5) return false
        if (d1.isEmpty()) return false
        return try {
            val d1Arr = d1.toTypedArray()
            val d2Arr = d2.toTypedArray()
            when (kind) {
                1 -> {
                    val (_, cls) = JvmProtoBufUtil.readClassDataFrom(d1Arr, d2Arr)
                    hasInlineInMembers(cls.functionList, cls.propertyList)
                }
                2, 5 -> {
                    val (_, pkg) = JvmProtoBufUtil.readPackageDataFrom(d1Arr, d2Arr)
                    hasInlineInMembers(pkg.functionList, pkg.propertyList)
                }
                else -> false
            }
        } catch (_: Throwable) {
            // Fail-safe: if metadata format cannot be decoded, conservatively treat as inline-bearing
            // so body edits widen cleanly to a full recompile rather than risking stale inlining.
            true
        }
    }

    private fun hasInlineInMembers(
        functions: List<ProtoBuf.Function>,
        properties: List<ProtoBuf.Property>,
    ): Boolean {
        for (fn in functions) {
            if (Flags.IS_INLINE.get(fn.flags) && isExternalVisibility(Flags.VISIBILITY.get(fn.flags))) {
                return true
            }
        }
        for (prop in properties) {
            if (!isExternalVisibility(Flags.VISIBILITY.get(prop.flags))) continue
            if (Flags.HAS_GETTER.get(prop.flags) && prop.hasGetterFlags() &&
                Flags.IS_INLINE_ACCESSOR.get(prop.getterFlags)
            ) {
                return true
            }
            if (Flags.HAS_SETTER.get(prop.flags) && prop.hasSetterFlags() &&
                Flags.IS_INLINE_ACCESSOR.get(prop.setterFlags)
            ) {
                return true
            }
        }
        return false
    }

    private fun isExternalVisibility(vis: ProtoBuf.Visibility?): Boolean = when (vis) {
        ProtoBuf.Visibility.PRIVATE,
        ProtoBuf.Visibility.PRIVATE_TO_THIS,
        ProtoBuf.Visibility.LOCAL -> false
        else -> true
    }

    private fun isGeneratedResourceOrConfig(name: String): Boolean =
        name.endsWith(".R") || name.contains(".R$") || name.endsWith(".BuildConfig")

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

    private fun formatConstantValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> "S:${value.length}:$value"
        is Int -> "I:$value"
        is Long -> "J:$value"
        is Float -> "F:${java.lang.Float.floatToRawIntBits(value)}"
        is Double -> "D:${java.lang.Double.doubleToRawLongBits(value)}"
        is Type -> "T:${value.descriptor}"
        is ByteArray -> "BA:${value.joinToString(",")}"
        is IntArray -> "IA:${value.joinToString(",")}"
        is LongArray -> "JA:${value.joinToString(",")}"
        is FloatArray -> "FA:${value.joinToString(",") { java.lang.Float.floatToRawIntBits(it).toString() }}"
        is DoubleArray -> "DA:${value.joinToString(",") { java.lang.Double.doubleToRawLongBits(it).toString() }}"
        is Array<*> -> "A:[${value.joinToString(",") { formatConstantValue(it) }}]"
        else -> "${value.javaClass.simpleName}:$value"
    }

    private class CanonicalAnnotationVisitor(
        private val out: StringBuilder,
        private val arrayKey: String? = null,
        private val onFinished: (() -> Unit)? = null,
        private val onField: ((String?, Any?) -> Unit)? = null,
        private val onArrayElement: ((String?, Any?) -> Unit)? = null,
    ) : AnnotationVisitor(Opcodes.ASM9) {
        private val entries = ArrayList<String>()

        override fun visit(name: String?, value: Any?) {
            onField?.invoke(name, value)
            if (arrayKey != null) {
                onArrayElement?.invoke(arrayKey, value)
            }
            val prefix = if (name != null) "$name=" else ""
            entries.add(prefix + formatConstantValue(value))
        }

        override fun visitEnum(name: String?, descriptor: String?, value: String?) {
            val prefix = if (name != null) "$name=" else ""
            entries.add("${prefix}E:$descriptor:$value")
        }

        override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor {
            val sub = StringBuilder()
            if (name != null) sub.append(name).append('=')
            sub.append('@').append(descriptor).append('(')
            return CanonicalAnnotationVisitor(sub, onFinished = {
                sub.append(')')
                entries.add(sub.toString())
            })
        }

        override fun visitArray(name: String?): AnnotationVisitor {
            val sub = StringBuilder()
            if (name != null) sub.append(name).append('=')
            sub.append('[')
            return CanonicalAnnotationVisitor(
                out = sub,
                arrayKey = name,
                onFinished = {
                    sub.append(']')
                    entries.add(sub.toString())
                },
                onArrayElement = onArrayElement,
            )
        }

        override fun visitEnd() {
            if (arrayKey == null) {
                entries.sort()
            }
            for (i in entries.indices) {
                if (i > 0) out.append(',')
                out.append(entries[i])
            }
            onFinished?.invoke()
        }
    }

    internal fun sha256Hex(digest: MessageDigest, bytes: ByteArray): String {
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
