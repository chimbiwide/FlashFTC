package com.flashftc.runtime

import android.os.Build
import dalvik.system.BaseDexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Marker interface implemented by FlashFTC's child-first hot-reload class loader components
 * ([ChildFirstDexClassLoader] and [ChildFirstFilterClassLoader]).
 */
interface HotLoadedClassLoader

/**
 * Child-first [BaseDexClassLoader] enabling hot-swapping of FTC TeamCode classes without
 * restarting the Robot Controller process.
 *
 * Passing `optimizedDirectory = null` (the default) uses ART's `PathClassLoader` / direct
 * `DexFile` open path on Android 7.1.2 (API 25, REV Control Hub), completely bypassing the
 * ~470 ms synchronous `dex2oat` AOT compilation fork while keeping ART's JIT enabled.
 *
 * Supports multi-DEX delta overlays via colon-separated `dexPath = "${deltaN}:...:${baseDex}"`
 * inside ONE single ClassLoader instance: Android's `DexPathList.findClass` searches entries in
 * order (`deltaN` first, then older deltas, then `baseDex`), guaranteeing 100% JVM-sound class
 * identity across changed and unchanged classes.
 *
 * Uses per-class locking ([ConcurrentHashMap]) instead of a coarse ClassLoader-wide monitor so
 * multi-threaded class loading (such as [ClassScanner]'s 4-core pre-indexed loader) scales across
 * all CPU cores without lock contention or lock-striping deadlocks.
 *
 * Unlike standard parent-first class loaders, classes inside [hotReloadPackages] are resolved
 * from the hot-loaded DEX payload FIRST, shadowing older versions baked into the base APK.
 *
 * Classes in JDK, Android, Kotlin stdlib, FTC SDK, FlashFTC runtime, Android `R`/`BuildConfig`,
 * or marked `@Pinned` / listed in [pinnedClasses] or [pinnedPackages] ALWAYS delegate parent-first
 * so shared SDK types (`OpMode`, `HardwareMap`, `@TeleOp`, etc.) and pinned state singletons
 * preserve exact class identity across reloads.
 */
class ChildFirstDexClassLoader(
    dexPath: String,
    optimizedDirectory: String? = null,
    parent: ClassLoader,
    hotReloadPackages: Collection<String>,
    pinnedClasses: Collection<String> = emptyList(),
    pinnedPackages: Collection<String> = emptyList(),
) : BaseDexClassLoader(
    dexPath,
    optimizedDirectory?.let(::File),
    null,
    parent,
), HotLoadedClassLoader {

    private val policy = ClassDelegationPolicy(
        hotReloadPackages = hotReloadPackages,
        pinnedClasses = pinnedClasses,
        pinnedPackages = pinnedPackages,
    )

    private val classLoadLocks = ConcurrentHashMap<String, Any>()

    internal fun shouldLoadChildFirst(name: String): Boolean = policy.shouldLoadChildFirst(name)

    private fun lockForClass(name: String): Any {
        val existing = classLoadLocks[name]
        if (existing != null) return existing
        val fresh = Any()
        return classLoadLocks.putIfAbsent(name, fresh) ?: fresh
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        // Lock-free fast path for already-loaded classes
        findLoadedClass(name)?.let { loaded ->
            if (resolve) resolveClass(loaded)
            return loaded
        }

        // Fast parent-first path for SDK/Android/JDK/Kotlin/@Pinned classes
        if (!policy.shouldLoadChildFirst(name)) {
            return super.loadClass(name, resolve)
        }

        // Per-class lock enables true 4-core parallel loading across distinct TeamCode classes
        // while still deduplicating concurrent loads of the same class name.
        synchronized(lockForClass(name)) {
            findLoadedClass(name)?.let { loaded ->
                if (resolve) resolveClass(loaded)
                return loaded
            }

            try {
                val c = findClass(name)
                if (resolve) resolveClass(c)
                return c
            } catch (_: ClassNotFoundException) {
                // Class is not in hot-loaded DEX (e.g. excluded/pinned/generated) -> fall back to parent
            }
        }

        return super.loadClass(name, resolve)
    }

    companion object {
        init {
            registerAsParallelCapable()
        }
    }
}

/**
 * Filtering parent [ClassLoader] used beneath `final class InMemoryDexClassLoader` on Android 8.0+
 * (API 26+) to achieve child-first delegation without subclassing `InMemoryDexClassLoader` or
 * touching hidden ART APIs.
 *
 * For any class matching [ClassDelegationPolicy.shouldLoadChildFirst] that is present in
 * [childDefinedClasses], this filter throws [ClassNotFoundException], causing the child
 * [InMemoryDexClassLoader] to load the hot-reloaded definition from its RAM [ByteBuffer](s).
 * All other classes (SDK, Android, JDK, `@Pinned`, or excluded base-APK classes not in the payload)
 * delegate directly to [parent].
 */
internal class ChildFirstFilterClassLoader(
    parent: ClassLoader,
    hotReloadPackages: Collection<String>,
    pinnedClasses: Collection<String> = emptyList(),
    pinnedPackages: Collection<String> = emptyList(),
    private val childDefinedClasses: Set<String>,
) : ClassLoader(parent), HotLoadedClassLoader {

    private val policy = ClassDelegationPolicy(
        hotReloadPackages = hotReloadPackages,
        pinnedClasses = pinnedClasses,
        pinnedPackages = pinnedPackages,
    )

    internal fun shouldInterceptForChild(name: String): Boolean {
        return name in childDefinedClasses && policy.shouldLoadChildFirst(name)
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (shouldInterceptForChild(name)) {
            throw ClassNotFoundException(name)
        }
        return super.loadClass(name, resolve)
    }

    companion object {
        init {
            registerAsParallelCapable()
        }
    }
}

internal object InMemoryDexLoaderFactory {
    fun canLoadInMemory(layerCount: Int, anyZip: Boolean): Boolean {
        if (anyZip || layerCount <= 0) return false
        return if (layerCount == 1) {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        } else {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
        }
    }

    fun create(
        dexBuffer: ByteBuffer,
        parent: ClassLoader,
        hotReloadPackages: Collection<String>,
        pinnedClasses: Collection<String>,
        pinnedPackages: Collection<String>,
        childDefinedClasses: Set<String>,
    ): ClassLoader {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            throw UnsupportedOperationException("InMemoryDexClassLoader requires Android 8.0+ (API 26)")
        }
        val filterParent = ChildFirstFilterClassLoader(
            parent = parent,
            hotReloadPackages = hotReloadPackages,
            pinnedClasses = pinnedClasses,
            pinnedPackages = pinnedPackages,
            childDefinedClasses = childDefinedClasses,
        )
        return InMemoryDexClassLoader(dexBuffer, filterParent)
    }

    /**
     * Loads an ordered overlay stack of DEX buffers (`[deltaN, ..., base]`) into a single
     * [InMemoryDexClassLoader] on Android 8.1+ (API 27+), with zero disk writes.
     */
    fun createMulti(
        dexBuffers: Array<ByteBuffer>,
        parent: ClassLoader,
        hotReloadPackages: Collection<String>,
        pinnedClasses: Collection<String>,
        pinnedPackages: Collection<String>,
        childDefinedClasses: Set<String>,
    ): ClassLoader {
        if (dexBuffers.size == 1) {
            return create(
                dexBuffer = dexBuffers[0],
                parent = parent,
                hotReloadPackages = hotReloadPackages,
                pinnedClasses = pinnedClasses,
                pinnedPackages = pinnedPackages,
                childDefinedClasses = childDefinedClasses,
            )
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            throw UnsupportedOperationException("Multi-buffer InMemoryDexClassLoader requires Android 8.1+ (API 27)")
        }
        val filterParent = ChildFirstFilterClassLoader(
            parent = parent,
            hotReloadPackages = hotReloadPackages,
            pinnedClasses = pinnedClasses,
            pinnedPackages = pinnedPackages,
            childDefinedClasses = childDefinedClasses,
        )
        return InMemoryDexClassLoader(dexBuffers, filterParent)
    }
}
