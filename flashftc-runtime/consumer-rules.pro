# Keep FlashFTC lifecycle hook entrypoints discovered by FTC SDK ClassManager
-keep class com.flashftc.runtime.FlashFtcHooks { *; }
-keep @com.flashftc.annotations.Pinned class * { *; }
-keepclassmembers class * {
    @com.flashftc.annotations.OnBeforeHotReload *;
    @com.flashftc.annotations.OnAfterHotReload *;
}
