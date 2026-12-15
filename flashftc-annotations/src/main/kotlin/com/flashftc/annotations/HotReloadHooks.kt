package com.flashftc.annotations

/**
 * Annotates a zero-argument `static` (Java) or `@JvmStatic` / Kotlin `object` method to be invoked
 * immediately BEFORE the current hot-loaded generation is unloaded and replaced.
 *
 * Use this to stop background threads, close sockets, or release resources owned by hot-loaded code.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class OnBeforeHotReload

/**
 * Annotates a zero-argument `static` (Java) or `@JvmStatic` / Kotlin `object` method to be invoked
 * immediately AFTER a new hot-loaded generation is loaded and its OpModes are registered.
 *
 * Use this to refresh custom frameworks, tuning registries, or dashboard bindings.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class OnAfterHotReload
