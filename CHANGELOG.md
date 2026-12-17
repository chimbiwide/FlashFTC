# Changelog

All notable changes to FlashFTC are documented in this file.

## [0.5.0] - 2026-12-15

First public release of FlashFTC (`com.flashftc`, hosted at `https://chimbiwide.github.io/FlashFTC/maven` and GitHub Releases).

### Core Hot-Loading & Competition Safety
- From-scratch Kotlin hot-loading runtime (`:flashftc-runtime`, `minSdk 24`, Android 7.1.2 REV Control Hub compatible) with zero external library dependencies (no Sinister, no Slothboard fork).
- Wired USB ADB and Wi-Fi ADB (`192.168.43.1:5555`) support via pure-Kotlin ADB Smart Socket client (`:flashftc-adb`) with HTTP/1.1 Keep-Alive tunneling and USB-to-Wi-Fi `tcpip 5555` bootstrapping.
- Clock-proof base-APK fingerprinting (`ApkFingerprint`), automatic competition `release`-build lock, active-OpMode lifecycle queuing, self-healing boot fallback, and loopback-only (`127.0.0.1:18345`) on-hub server.
- Supports mixed Kotlin+Java and pure-Java FTC `TeamCode` projects.

### Sub-Second Performance Engine
- Zero-`dex2oat` `BaseDexClassLoader(..., optimizedDirectory = null)` on API 24-25 and `InMemoryDexClassLoader` on API 26+, single-ClassLoader multi-DEX delta overlays, and 4-core parallel pre-indexed OpMode loading.
- Warm background compiler & delta D8 daemon (`:flashftc-daemon` / `flashd`) with in-process `K2JVMCompiler` + `javac` + ASM/`@kotlin.Metadata` ABI widening over Unix domain sockets.
- Zero-crate pure-Rust native `flash` CLI (`flashftc-native`) delivering ~60-240 ms incremental deploys and ~8 ms unchanged checks on a live REV Control Hub v1.0.

### FTC Ecosystem Dashboards
- Zero-hard-dependency cached-reflection live reload adapters for **Panels** (`@Configurable`), **Pedro Pathing Tuning** (`@Tuner`, with ASM bytecode reachability skipping on unrelated edits), and **FTC Dashboard** (`@Config`), with exact base-APK rollback on `flash clear`.

### Team & IDE UX Polish
- True 1-line install: applying `com.flashftc` automatically injects `debugImplementation("com.flashftc:flashftc-runtime:0.5.0")`, keeping competition `release` APKs 100% free of the runtime.
- Android Studio 1-click Run configurations via `:TeamCode:flashInitIde` / `flash init-ide` (5 `.run/*.run.xml` configs).
- Live asynchronous Driver Hub toasts (0 ms hot-path cost) and auto-clearing Driver Station error warning banners surfaced in `flash status`, `flash doctor`, and `flashftc status`.
- Smart "Full APK Required" drift detector for `@Pinned` classes, `AndroidManifest.xml`, `res/`/`assets/`, and Gradle dependencies.
- Fast batched `flash doctor` pit diagnostics (~88 ms on USB Control Hub v1.0) with plain-ASCII `[OK]` / `[WARN]` / `[FAIL]` output and Linux REV `2207:0011` udev diagnostics.
