package com.flashftc.annotations

/**
 * Marks a class as pinned to the base APK's ClassLoader so FlashFTC will NEVER
 * hot-swap it into a child ClassLoader.
 *
 * Use `@Pinned` for:
 * - State holders that should survive across hot-reloads (for example, an autonomous-to-teleop `PoseStorage` object)
 * - Startup configuration classes scanned once at Robot Controller boot (e.g. dashboard/Panels config hooks)
 * - Classes holding native handles or singleton hardware resources that must not be recreated
 *
 * @param includeSubclasses When `true` (default), direct and transitive subclasses in the hot-reload
 *   package are also automatically pinned.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class Pinned(
    val includeSubclasses: Boolean = true,
)
