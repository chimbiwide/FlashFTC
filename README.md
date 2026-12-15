# FlashFTC

Presented by Team 27598

Fast, from-scratch Kotlin hot-loading library for **FIRST Tech Challenge (FTC)** robots (Control Hub & Robot Controller phones), supporting both **wired USB ADB** and **Wi-Fi ADB** connections.

Instead of rebuilding and reinstalling a ~50 MB APK and restarting the Robot Controller (~25–60s + Driver Station reconnect), FlashFTC compiles and dexes *only* your changed `TeamCode` classes and streams them over a persistent ADB tunnel directly into the running Robot Controller, hot-swapping OpModes and updating the Driver Station dropdown in **~60–230 ms** with the native `flash` CLI + `flashd` daemon (or **~650 ms** via Gradle) with **zero app restart**.

## Why another fast loading library

The current best hot-loading library for FTC is [Sloth](https://github.com/Dairy-Foundation/Sloth).
However, due to how Sloth works, it resulted in our current opmodes not loading in the driver hub during states competition last year, wrecking our chances of competition. 
Of course no one wants to actually wait 2 minutes for the code to load with standard android loading, so we started to develop our custom solution during the summer time, with zero dependencies on other libraries such as Sinister, faster load time than Sloth and a wide range of improvements over Sloth.


After using it internally for about 3 months we can confidently say **FlashFTC** is a faster, safer and better version of Sloth.

We welcome any issues and PRs.

## Benchmarks (Live REV Control Hub v1.0, Android 7.1.2, USB ADB)

Measured end-to-end (source edit -> live OpMode hot-swap on REV Control Hub v1.0, RK3328 quad Cortex-A53, Android 7.1.2 API 25, FTC SDK 12.0):

| Workflow | 1-Line Edit Latency | Payload Size | Speedup vs Full APK |
| --- | ---: | ---: | ---: |
| Stock Gradle `installDebug` (full APK + app restart) | ~88,000 ms | ~50 MB | 1x |
| FlashFTC v0.1 (initial Gradle hot-load) | 1,910 ms | 344 KB | ~46x |
| FlashFTC v0.2 (Gradle CC + incremental D8 + pre-index) | 809 ms | 344 KB | ~109x |
| FlashFTC v0.3 Gradle Delta (`flashDeploy --configuration-cache`) | **657 ms** (642–679 ms) | **5.5 KB** delta | ~134x |
| **FlashFTC v0.3 Native `flash` + `flashd` — Kotlin (`Shogun-BioBuzz`, 154 cls)** | **228 ms** median (**199 ms** best) | **5.5 KB** delta | **~386x** |
| **FlashFTC v0.3 Native `flash` + `flashd` — Java (`Shogun-BioBuzz`)** | **106 ms** median | **5.5 KB** delta | **~830x** |
| **FlashFTC v0.3 Native `flash` + `flashd` — Pure Java (`Shogun-Decode`, 63 `.java`)** | **92 ms** median (**85 ms** best) | **3.3 KB** delta | **~957x** |
| **FlashFTC v0.3 Native `flash` + `flashd` — Pure Java (`Robo-Decode`, 38 `.java`)** | **61 ms** median (**56 ms** best) | **2.1 KB** delta | **~1,443x** |
| **Unchanged 0-edit deploy (`flash`)** | **12 ms** (`BioBuzz`) / **8.6 ms** (`Shogun`) | 0 B | — |
| **Native `flash` Keep-Alive ping (`flash bench`)** | **1.8 ms** p50 (cold `devices` 4–5 ms, `status` 8–12 ms) | — | — |
| **v0.4 All 3 Dashboards Active — Java `@Config`/`@Configurable` delta** | **133 ms** median (**122 ms** min) | **0.9 KB** delta | **~662x** |
| **v0.4 All 3 Dashboards Active — Kotlin OpMode delta** | **275 ms** median (**268 ms** min) | **7.8 KB** delta | **~320x** |

On-hub reload runs in **14–52 ms** with zero `dex2oat`, 4-core parallel pre-indexed OpMode loading, single-`ClassLoader` multi-DEX delta overlays, and persistent HTTP/1.1 Keep-Alive tunnels.

## FTC Ecosystem Dashboards (Panels, Pedro Pathing & FTC Dashboard)

FlashFTC includes built-in, **zero-hard-dependency** cached-reflection hot-reload adapters for the major FTC tuning and dashboard frameworks—with **no Sinister dependency and no Slothboard fork required**:

| Dashboard | Annotations Hot-Reloaded | Live Refresh Mechanism | Control Hub Adapter Time | Clean `flash clear` Rollback |
| --- | --- | --- | ---: | --- |
| **FTC Dashboard** (`com.acmerobotics.dashboard:dashboard` `0.4.17–0.6.0`) | `@Config` (skipping `@Disabled`) | Atomic `withConfigRoot` swap + live `RECEIVE_CONFIG` WebSocket push (`:8000`) + live `SAVE_CONFIG` bound to new `ChildFirstDexClassLoader` | **2 ms** median (`1–3 ms`) | Restores exact base-APK `@Config` categories & values |
| **Panels** (`com.bylazar:fullpanels:1.0.9+`) | `@Configurable` (skipping `@IgnoreConfigurable`) | Evicts stale classes, preserves live UI-tuned values (3-way merge), pushes `initialConfigurables`/`configurables` live over WS (`:8002`) | **8 ms** median (`7–14 ms`) | Restores exact base-APK configurables & UUIDs |
| **Pedro Pathing Tuning** (`com.pedropathing:tuning:1.0.1+`) | `@Tuner` | Updates `TunerRegistrar` procedures + `ImageRegistrar` live on HTTP autotuner (`:10158/api/tuners`) with selective active-session abort | **33 ms** median (`27–44 ms`) | Restores exact original base-APK tuner IDs |
| **Absent Dashboards** | — | Static cached availability check | **0 ms** | No-op |

- **Zero overhead when unused:** Each adapter checks library presence once and caches the result, adding **0 ms** when a dashboard is not installed.
- **Fault-isolated:** Dashboard refreshes run independently after OpMode swap; an error in any dashboard adapter can never break OpMode hot-loading.
- **PC-side ASM pre-indexing:** `flashftc-plugin` and `flashd` pre-index `@Configurable`, `@Tuner`, and `@Config` classes in the same single ASM pass (<1 ms), surfacing `dash <ms> [Panels(N), Pedro(N), FtcDashboard(N)]` on deploy and `Dashboards: ...` in `flash status`.
- **Custom adapters:** Teams can also register their own adapters programmatically via `FlashRuntime.getInstance()?.registerDashboardAdapter(...)`.

## Modules

| Module | Description |
| --- | --- |
| `:flashftc-annotations` | `@Pinned`, `@HotReloadExclude`, `@OnBeforeHotReload`, `@OnAfterHotReload`, zero-dependency wire protocol (delta overlay manifests, `DELTA_BASE_MISMATCH`, dashboard pre-index & telemetry), and pure-Kotlin DEX/multi-DEX class reader |
| `:flashftc-adb` | Pure-Kotlin ADB Smart Socket protocol client (`127.0.0.1:5037`) with persistent HTTP/1.1 Keep-Alive `PersistentFlashSession` + warm session pool, wired USB & Wi-Fi ADB (`192.168.43.1:5555`), USB-to-Wi-Fi `tcpip 5555` bootstrapping, auto-gzip over Wi-Fi, direct `tcp:<port>` tunneling, and ADB `sync:` staged pushes |
| `:flashftc-runtime` | Android AAR (`minSdk 24`, Android 7.1.2 Control Hub compatible) with single-ClassLoader multi-DEX delta overlay (`ChildFirstDexClassLoader`), 4-core parallel pre-indexed OpMode loading, zero-dependency live adapters for **Panels**, **Pedro Pathing**, and **FTC Dashboard**, automatic FTC SDK `@OnCreate`/`@OnCreateEventLoop`/`@OnDestroy` hooks, atomic `RegisteredOpModes` hot-swapping, active-OpMode lifecycle queuing, HTTP/1.1 Keep-Alive loopback server, and delta-stack reboot persistence |
| `:flashftc-plugin` | Gradle 9.1 Configuration Cache compatible plugin (`id("com.flashftc")`) with `flashExportSpec`, incremental per-class D8 + delta DEX fast-path with automatic `DELTA_BASE_MISMATCH` fallback, single-pass ASM pre-indexing (`@Pinned`, OpModes, Panels/Pedro/FTC Dashboard), and `flashDeploy` / `flashLoad` / `flashStatus` / `flashConnectWifi` / `flashClear` tasks (supports mixed Kotlin+Java and pure-Java FTC projects) |
| `:flashftc-daemon` | Warm background JVM compiler & deploy daemon (`flashd`) with in-process `K2JVMCompiler` + `javac` incremental compilation, ASM + Kotlin metadata ABI soundness widening (`const val`, `inline fun`, `static final`, signatures, deletions), warm in-process D8 delta DEX engine, persistent Keep-Alive ADB transport, and Unix domain socket NDJSON IPC |
| `flashftc-native` | Zero-dependency pure-Rust native `flash` CLI (~597 KB binary, ~0.7 ms cold start) with native ADB Smart Socket client, low-overhead `flash watch`, microsecond `flash bench`, and `flashd` Unix socket client |
| `:flashftc-cli` | Standalone JVM CLI (`flashftc devices`, `status`, `wifi`, `deploy`, `watch`, `bench`, `clear`, `logs`) |

## Cross-Platform & Language Support

- **Cross-platform:** The pure-Kotlin core (`:flashftc-adb`, `:flashftc-plugin`, `:flashftc-daemon`, `:flashftc-cli`) and zero-crate Rust `flash` CLI build and run across **Linux, macOS, and Windows** with no external native ADB libraries required.
- **Mixed Kotlin+Java and Pure-Java FTC projects:** Works seamlessly whether your `TeamCode` module uses Kotlin + Java or pure Java with no Kotlin Gradle plugin applied.

## Quick Start (FTC Project Integration)

### 1. Clone, publish locally, and build `flashd` + native `flash`

```bash
git clone https://github.com/chimbiwide/FlashFTC.git
cd FlashFTC

# Publish FlashFTC runtime & Gradle plugin to mavenLocal and install the warm flashd daemon:
./gradlew publishToMavenLocal :flashftc-daemon:installDist

# Optional (recommended for ~60–230 ms deploys): build the zero-dependency Rust native `flash` CLI:
cargo build --release --manifest-path flashftc-native/Cargo.toml
# Binary: flashftc-native/target/release/flash
```

In your FTC project's `settings.gradle`:

```groovy
pluginManagement {
    repositories {
        mavenLocal()
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
```

Ensure `mavenLocal()` is also listed under `allprojects { repositories { ... } }` in your root `build.gradle` (or include FlashFTC directly as a Gradle composite build via `includeBuild(...)`).

### 2. Apply the plugin and add the runtime in `TeamCode/build.gradle`

```groovy
plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android' // omit for pure-Java TeamCode projects
    id 'com.flashftc' version '0.1.0'
}

dependencies {
    implementation 'com.flashftc:flashftc-runtime:0.1.0'
}

flashFtc {
    hotReloadPackages = ['org.firstinspires.ftc.teamcode']
    connectionMode = 'AUTO'      // AUTO (prefers USB, falls back to Wi-Fi) | USB | WIFI | SERIAL
    wifiHost = '192.168.43.1'    // REV Control Hub default Wi-Fi IP
    wifiPort = 5555
    autoConnectWifi = true
}
```

### 3. Install ONE baseline APK

```bash
# Once (or whenever you change Gradle dependencies, resources, or AndroidManifest):
./gradlew :TeamCode:installDebug
```

### 4. Hot-Load Every Code Edit

#### Option 1: Fast Gradle (~657 ms delta with Configuration Cache)

```bash
# Every code edit after installing the baseline APK (works over wired USB OR Wi-Fi ADB):
./gradlew :TeamCode:flashDeploy --configuration-cache
# (alias: ./gradlew :TeamCode:flashLoad --configuration-cache)
```

#### Option 2: Ultra-Fast Native `flash` CLI + Warm `flashd` Daemon (~60–230 ms!)

Export your project spec once (and re-run whenever `build.gradle` dependencies change — `flash` also bootstraps it automatically if missing):

```bash
# Once per project (or after changing build.gradle dependencies):
./gradlew :TeamCode:flashExportSpec --configuration-cache

# Hot-load every edit in ~60–230 ms (auto-starts warm `flashd` daemon on first run):
flash

# Instant file-watcher mode (auto-deploys on every save):
flash watch

# Fast native ADB & runtime utilities (~2–12 ms cold start):
flash devices
flash status
flash bench --iterations 20
flash wifi --bootstrap          # enable Wi-Fi ADB (tcpip 5555) from USB
flash clear                     # clear persisted hot-load & restore base-APK OpModes
flash daemon status             # inspect warm flashd daemon
flash daemon stop               # stop warm flashd daemon
```

### 5. Gradle Connection Modes & CLI Overrides

```bash
# Auto-detect (prefers wired USB Control Hub, falls back to Wi-Fi 192.168.43.1:5555)
./gradlew :TeamCode:flashDeploy --configuration-cache

# Force wired USB ADB only
./gradlew :TeamCode:flashDeploy -Pflash.mode=USB

# Force Wi-Fi ADB (auto-connects 192.168.43.1:5555 or custom IP)
./gradlew :TeamCode:flashDeploy -Pflash.mode=WIFI -Pflash.host=192.168.43.1 -Pflash.port=5555

# Bootstrap Wi-Fi ADB (tcpip 5555) while plugged in over USB
./gradlew :TeamCode:flashConnectWifi -Pflash.bootstrap=true

# Force-stop an actively running OpMode instead of queuing until STOP
./gradlew :TeamCode:flashDeploy -Pflash.forceStop=true

# Inspect connected hubs, active generation, and live OpModes
./gradlew :TeamCode:flashStatus

# Clear persisted hot-load & restore base-APK OpModes live (e.g. before competition)
./gradlew :TeamCode:flashClear
```

## Annotations

- `@Pinned(includeSubclasses = true)` — Keeps a class (and its subclasses by default) in the base APK ClassLoader so its static/singleton state (e.g. `PoseStorage`) survives across hot-reloads.
- `@HotReloadExclude` — Excludes a class from hot-load DEX bundles.
- `@OnBeforeHotReload` — Zero-arg `static` / `@JvmStatic` / Kotlin `object` method invoked right before the previous generation is replaced.
- `@OnAfterHotReload` — Zero-arg `static` / `@JvmStatic` / Kotlin `object` method invoked right after the new generation is active.

## Safety & Competition Hygiene

- **No mid-OpMode crashes:** If an OpMode is running when you deploy, FlashFTC persists and queues the update and swaps it automatically the instant the OpMode stops.
- **Clock-proof base-APK invalidation:** FlashFTC fingerprints the installed APK's `classes*.dex` and `AndroidManifest.xml` ZIP CRCs (`ApkFingerprint`), so flashing a fresh competition APK **always** wipes any cached or staged hot-load bundles (including delta overlay stacks) on boot—even if a REV Control Hub loses power and its system clock resets to 1970.
- **Automatic release-build competition lock:** In non-debuggable `release` builds (or if `<meta-data android:name="com.flashftc.enabled" android:value="false"/>` is set), FlashFTC automatically clears any leftover caches, refuses to load hot-loaded code, and does not start the local HTTP server.
- **Self-healing fallback & intact base APK:** TeamCode is never stripped from your base APK. If a persisted bundle or delta stack is ever corrupted or fails verification on boot, FlashFTC deletes it and falls back cleanly to your intact base-APK OpModes.
- **Loopback-only server:** The on-hub HTTP server binds exclusively to `127.0.0.1:18345` and is accessed through ADB's `host:transport` + `tcp:18345` tunnel, exposing zero unauthenticated endpoints on the robot's Wi-Fi network.
