package com.flashftc.daemon

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ConstantDynamic
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.TypePath
import org.objectweb.asm.signature.SignatureReader
import org.objectweb.asm.signature.SignatureVisitor
import java.io.File

internal data class ClassBytecodeDeps(
    val binaryName: String,
    val referencedClasses: Set<String>,
    val writtenStaticOwnersOutsideClinit: Set<String>,
    val usesDynamicClassLoading: Boolean,
)

/**
 * Sound bytecode reachability analyzer for Pedro Pathing `@Tuner` classes.
 *
 * Computes the exact transitive closure of hot-reloadable classes reachable from
 * `pedroTunerClasses` (including bytecode references, annotations, generic signatures,
 * invokedynamic/lambda bootstrap handles, inner/outer/nest members, and in-module subtype edges).
 *
 * Returns `true` (safe to mark `FlashManifest.pedroTunerUnchanged = true` on a delta deploy)
 * ONLY when ALL of the following hold:
 * 1. The `@Tuner` class list is non-empty and identical to the active hub tip.
 * 2. Zero classes in the transitive reachability closure of `pedroTunerClasses` changed in this delta.
 * 3. Zero classes in the closure invoke dynamic classloading or reflection (`Class.forName`,
 *    `ClassLoader.loadClass`/`findClass`, `ServiceLoader`, `java.lang.reflect.*`, `MethodHandles.Lookup`).
 * 4. Zero classes in the closure are dashboard-mutable (`@Configurable` for Panels or `@Config` for
 *    FTC Dashboard) or lifecycle hooks (`@OnBeforeHotReload`, `@OnAfterHotReload`, `@OpModeRegistrar`).
 * 5. Zero classes in the closure have mutable static fields (`PUTSTATIC` outside their own `<clinit>`)
 *    that are written by or shared with classes outside the Pedro closure.
 *
 * Any parse error or ambiguity fails safe (`false`) so Pedro always runs a full refresh.
 */
internal class PedroReachabilityAnalyzer {
    private val depsCache = HashMap<String, Pair<String, ClassBytecodeDeps>>()

    fun clearCache() {
        depsCache.clear()
    }

    fun isPedroReachableClosureUnchanged(
        filterResult: ClassFilterResult,
        previousPedroTunerClasses: List<String>,
        changedClassNames: Set<String>,
    ): Boolean {
        val tunerClasses = filterResult.pedroTunerClasses
        if (tunerClasses.isEmpty()) return false
        if (tunerClasses != previousPedroTunerClasses) return false
        if (changedClassNames.isEmpty()) return false

        val included = filterResult.includedClasses
        val includedByName = HashMap<String, AnalyzedClass>(included.size * 2)
        val subtypesByParent = HashMap<String, MutableList<String>>()
        for (cls in included) {
            includedByName[cls.binaryName] = cls
        }
        for (cls in included) {
            val superName = cls.superName
            if (superName != null && superName in includedByName) {
                subtypesByParent.getOrPut(superName) { ArrayList(2) }.add(cls.binaryName)
            }
            for (iface in cls.interfaces) {
                if (iface in includedByName) {
                    subtypesByParent.getOrPut(iface) { ArrayList(2) }.add(cls.binaryName)
                }
            }
        }

        // Prune stale cache entries for classes no longer in the module
        if (depsCache.size > includedByName.size + 32) {
            depsCache.keys.retainAll(includedByName.keys)
        }

        val dashboardOrHookClasses = HashSet<String>(
            filterResult.panelsConfigClasses.size +
                filterResult.ftcDashboardConfigClasses.size +
                filterResult.beforeReloadClasses.size +
                filterResult.afterReloadClasses.size +
                filterResult.registrarClasses.size,
        ).apply {
            addAll(filterResult.panelsConfigClasses)
            addAll(filterResult.ftcDashboardConfigClasses)
            addAll(filterResult.beforeReloadClasses)
            addAll(filterResult.afterReloadClasses)
            addAll(filterResult.registrarClasses)
        }

        // BFS over bytecode references + in-module subtypes starting from pedroTunerClasses
        val reachable = HashSet<String>(tunerClasses.size * 8)
        val queue = ArrayDeque<String>(tunerClasses.size * 8)
        for (root in tunerClasses) {
            if (root !in includedByName) return false
            if (reachable.add(root)) {
                queue.addLast(root)
            }
        }

        val mutablePedroStatics = HashSet<String>()
        while (queue.isNotEmpty()) {
            val currName = queue.removeFirst()
            if (currName in changedClassNames) return false
            if (currName in dashboardOrHookClasses) return false

            val currCls = includedByName[currName] ?: return false
            val deps = getOrAnalyzeDeps(currCls) ?: return false
            if (deps.usesDynamicClassLoading) return false

            for (owner in deps.writtenStaticOwnersOutsideClinit) {
                if (owner in includedByName) {
                    mutablePedroStatics.add(owner)
                }
            }

            for (ref in deps.referencedClasses) {
                if (ref in includedByName && reachable.add(ref)) {
                    queue.addLast(ref)
                }
            }
            val subtypes = subtypesByParent[currName]
            if (subtypes != null) {
                for (sub in subtypes) {
                    if (reachable.add(sub)) {
                        queue.addLast(sub)
                    }
                }
            }
        }

        // Keep only owners that actually belong to the Pedro closure
        mutablePedroStatics.retainAll(reachable)

        // Verify no class outside the Pedro closure directly mutates a Pedro-reachable static field
        // or references a Pedro-reachable class whose static fields are mutated outside <clinit>.
        for (cls in included) {
            if (cls.binaryName in reachable) continue
            val deps = getOrAnalyzeDeps(cls) ?: return false
            for (writtenOwner in deps.writtenStaticOwnersOutsideClinit) {
                if (writtenOwner in reachable) return false
            }
            if (mutablePedroStatics.isNotEmpty()) {
                for (ref in deps.referencedClasses) {
                    if (ref in mutablePedroStatics) return false
                }
            }
        }

        return true
    }

    private fun getOrAnalyzeDeps(cls: AnalyzedClass): ClassBytecodeDeps? {
        val cached = depsCache[cls.binaryName]
        if (cached != null && cached.first == cls.contentSha256) {
            return cached.second
        }
        val parsed = analyzeClassDeps(cls.file) ?: return null
        depsCache[cls.binaryName] = cls.contentSha256 to parsed
        return parsed
    }

    companion object {
        internal fun analyzeClassDeps(file: File): ClassBytecodeDeps? {
            if (!file.isFile) return null
            return try {
                analyzeClassBytesDeps(file.readBytes())
            } catch (_: Throwable) {
                null
            }
        }

        internal fun analyzeClassBytesDeps(bytes: ByteArray): ClassBytecodeDeps? {
            return try {
                val reader = ClassReader(bytes)
                var binaryName = ""
                val refs = HashSet<String>(32)
                val writtenStatics = HashSet<String>(4)
                var usesDynamic = false

                fun recordInternalName(raw: String?) {
                    if (raw.isNullOrEmpty()) return
                    if (raw[0] == '[') {
                        runCatching {
                            val elem = Type.getType(raw).elementType
                            if (elem.sort == Type.OBJECT) {
                                refs.add(elem.internalName.replace('/', '.'))
                            }
                        }
                    } else {
                        refs.add(raw.replace('/', '.'))
                    }
                }

                fun recordType(type: Type) {
                    when (type.sort) {
                        Type.OBJECT -> refs.add(type.internalName.replace('/', '.'))
                        Type.ARRAY -> recordType(type.elementType)
                        Type.METHOD -> {
                            recordType(type.returnType)
                            for (arg in type.argumentTypes) {
                                recordType(arg)
                            }
                        }
                    }
                }

                fun recordDescriptor(desc: String?) {
                    if (desc.isNullOrEmpty()) return
                    runCatching { recordType(Type.getType(desc)) }
                }

                val sigVisitor = object : SignatureVisitor(Opcodes.ASM9) {
                    override fun visitClassType(name: String?) {
                        recordInternalName(name)
                    }
                }

                fun recordSignature(sig: String?) {
                    if (sig.isNullOrEmpty()) return
                    runCatching { SignatureReader(sig).accept(sigVisitor) }
                }

                fun checkDynamicMethod(owner: String?, methodName: String?) {
                    if (owner == null) return
                    when {
                        owner == "java/lang/Class" && methodName == "forName" -> usesDynamic = true
                        owner == "java/lang/ClassLoader" &&
                            (methodName == "loadClass" || methodName == "findClass") -> usesDynamic = true
                        owner == "java/util/ServiceLoader" -> usesDynamic = true
                        owner.startsWith("java/lang/reflect/") -> usesDynamic = true
                        owner == "java/lang/invoke/MethodHandles\$Lookup" -> usesDynamic = true
                    }
                }

                fun recordConstant(value: Any?) {
                    when (value) {
                        is Type -> recordType(value)
                        is Handle -> {
                            recordInternalName(value.owner)
                            recordDescriptor(value.desc)
                            checkDynamicMethod(value.owner, value.name)
                        }
                        is ConstantDynamic -> {
                            recordDescriptor(value.descriptor)
                            recordConstant(value.bootstrapMethod)
                            for (i in 0 until value.bootstrapMethodArgumentCount) {
                                recordConstant(value.getBootstrapMethodArgument(i))
                            }
                        }
                    }
                }

                fun newAnnotationCollector(): AnnotationVisitor {
                    return object : AnnotationVisitor(Opcodes.ASM9) {
                        override fun visit(name: String?, value: Any?) {
                            recordConstant(value)
                        }

                        override fun visitEnum(name: String?, descriptor: String?, value: String?) {
                            recordDescriptor(descriptor)
                        }

                        override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor {
                            recordDescriptor(descriptor)
                            return this
                        }

                        override fun visitArray(name: String?): AnnotationVisitor = this
                    }
                }

                val annCollector = newAnnotationCollector()

                reader.accept(
                    object : ClassVisitor(Opcodes.ASM9) {
                        override fun visit(
                            version: Int,
                            access: Int,
                            name: String,
                            signature: String?,
                            superName: String?,
                            interfaces: Array<out String>?,
                        ) {
                            binaryName = name.replace('/', '.')
                            recordInternalName(superName)
                            if (interfaces != null) {
                                for (iface in interfaces) recordInternalName(iface)
                            }
                            recordSignature(signature)
                        }

                        override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) {
                            recordInternalName(owner)
                            recordDescriptor(descriptor)
                        }

                        override fun visitNestHost(nestHost: String?) {
                            recordInternalName(nestHost)
                        }

                        override fun visitNestMember(nestMember: String?) {
                            recordInternalName(nestMember)
                        }

                        override fun visitPermittedSubclass(permittedSubclass: String?) {
                            recordInternalName(permittedSubclass)
                        }

                        override fun visitInnerClass(
                            name: String?,
                            outerName: String?,
                            innerName: String?,
                            access: Int,
                        ) {
                            recordInternalName(name)
                            recordInternalName(outerName)
                        }

                        override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
                            recordDescriptor(descriptor)
                            return annCollector
                        }

                        override fun visitTypeAnnotation(
                            typeRef: Int,
                            typePath: TypePath?,
                            descriptor: String?,
                            visible: Boolean,
                        ): AnnotationVisitor {
                            recordDescriptor(descriptor)
                            return annCollector
                        }

                        override fun visitField(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            value: Any?,
                        ): FieldVisitor {
                            recordDescriptor(descriptor)
                            recordSignature(signature)
                            return object : FieldVisitor(Opcodes.ASM9) {
                                override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }

                                override fun visitTypeAnnotation(
                                    typeRef: Int,
                                    typePath: TypePath?,
                                    desc: String?,
                                    visible: Boolean,
                                ): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }
                            }
                        }

                        override fun visitMethod(
                            access: Int,
                            name: String?,
                            descriptor: String?,
                            signature: String?,
                            exceptions: Array<out String>?,
                        ): MethodVisitor {
                            recordDescriptor(descriptor)
                            recordSignature(signature)
                            if (exceptions != null) {
                                for (ex in exceptions) recordInternalName(ex)
                            }
                            val isClinit = name == "<clinit>"
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }

                                override fun visitTypeAnnotation(
                                    typeRef: Int,
                                    typePath: TypePath?,
                                    desc: String?,
                                    visible: Boolean,
                                ): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }

                                override fun visitParameterAnnotation(
                                    parameter: Int,
                                    desc: String?,
                                    visible: Boolean,
                                ): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }

                                override fun visitAnnotationDefault(): AnnotationVisitor = annCollector

                                override fun visitTypeInsn(opcode: Int, type: String?) {
                                    recordInternalName(type)
                                }

                                override fun visitMultiANewArrayInsn(desc: String?, numDimensions: Int) {
                                    recordDescriptor(desc)
                                }

                                override fun visitFieldInsn(
                                    opcode: Int,
                                    owner: String?,
                                    fieldName: String?,
                                    fieldDesc: String?,
                                ) {
                                    recordInternalName(owner)
                                    recordDescriptor(fieldDesc)
                                    if (opcode == Opcodes.PUTSTATIC && owner != null) {
                                        val ownerBinary = owner.replace('/', '.')
                                        if (!(isClinit && ownerBinary == binaryName)) {
                                            writtenStatics.add(ownerBinary)
                                        }
                                    }
                                }

                                override fun visitMethodInsn(
                                    opcode: Int,
                                    owner: String?,
                                    methodName: String?,
                                    methodDesc: String?,
                                    isInterface: Boolean,
                                ) {
                                    recordInternalName(owner)
                                    recordDescriptor(methodDesc)
                                    checkDynamicMethod(owner, methodName)
                                }

                                override fun visitInvokeDynamicInsn(
                                    methodName: String?,
                                    methodDesc: String?,
                                    bootstrapMethodHandle: Handle?,
                                    vararg bootstrapMethodArguments: Any?,
                                ) {
                                    recordDescriptor(methodDesc)
                                    recordConstant(bootstrapMethodHandle)
                                    for (arg in bootstrapMethodArguments) {
                                        recordConstant(arg)
                                    }
                                }

                                override fun visitLdcInsn(value: Any?) {
                                    recordConstant(value)
                                }

                                override fun visitTryCatchBlock(
                                    start: Label?,
                                    end: Label?,
                                    handler: Label?,
                                    type: String?,
                                ) {
                                    recordInternalName(type)
                                }

                                override fun visitInsnAnnotation(
                                    typeRef: Int,
                                    typePath: TypePath?,
                                    desc: String?,
                                    visible: Boolean,
                                ): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }

                                override fun visitTryCatchAnnotation(
                                    typeRef: Int,
                                    typePath: TypePath?,
                                    desc: String?,
                                    visible: Boolean,
                                ): AnnotationVisitor {
                                    recordDescriptor(desc)
                                    return annCollector
                                }
                            }
                        }
                    },
                    ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
                )

                if (binaryName.isEmpty()) return null
                refs.remove(binaryName)
                ClassBytecodeDeps(
                    binaryName = binaryName,
                    referencedClasses = refs,
                    writtenStaticOwnersOutsideClinit = writtenStatics,
                    usesDynamicClassLoading = usesDynamic,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
