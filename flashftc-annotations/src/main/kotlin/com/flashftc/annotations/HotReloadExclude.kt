package com.flashftc.annotations

/**
 * Excludes a class from being packaged into FlashFTC hot-load DEX payloads.
 *
 * Excluded classes remain only in the base APK and are resolved from the parent ClassLoader.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class HotReloadExclude
