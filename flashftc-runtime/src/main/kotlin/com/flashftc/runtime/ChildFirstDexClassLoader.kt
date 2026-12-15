package com.flashftc.runtime

import android.os.Build
import dalvik.system.BaseDexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.File
import java.nio.ByteBuffer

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

    internal fun shouldLoadChildFirst(name: String): Boolean = policy.shouldLoadChildFirst(name)

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        synchronized(this) {
            findLoadedClass(name)?.let { loaded ->
                if (resolve) resolveClass(loaded)
                return loaded
            }

            if (policy.shouldLoadChildFirst(name)) {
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
    }
}

/**
 * Filtering parent [ClassLoader] used beneath `final class InMemoryDexClassLoader` on Android 8.0+
 * (API 26+) to achieve child-first delegation without subclassing `InMemoryDexClassLoader` or
 * touching hidden ART APIs.
 *
 * For any class matching [ClassDelegationPolicy.shouldLoadChildFirst] that is present in
 * [childDefinedClasses], this filter throws [ClassNotFoundException], causing the child
 * [InMemoryDexClassLoader] to load the hot-reloaded definition from its RAM [ByteBuffer].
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
}

internal object InMemoryDexLoaderFactory {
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
}
