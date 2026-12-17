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
| **v0.5 Kotlin OpMode delta (`Shogun-BioBuzz`, toast + drift check + Panels/Pedro)** | **237 ms** median (**193 ms** min, 20 warm runs) | **7.6 KB** delta | **~371x** |
| **v0.5 Java delta (`Shogun-BioBuzz`, toast + drift check + Panels/Pedro)** | **129 ms** median (**106 ms** min, 10 warm runs) | **7.2 KB** delta | **~685x** |

On-hub reload runs in **14–55 ms** with zero `dex2oat`, 4-core parallel pre-indexed OpMode loading, single-`ClassLoader` multi-DEX delta overlays, ASM reachability-based Pedro tuner skipping (`dash=1–2 ms` on unrelated edits), and persistent HTTP/1.1 Keep-Alive tunnels. The v0.5 Driver Hub toast is dispatched on a separate background thread and measured **0 ms** median (`notify=0ms`) on the on-hub hot path; the drift check adds **0 extra ADB round trips** on delta deploys.

## FTC Ecosystem Dashboards (Panels, Pedro Pathing & FTC Dashboard)

FlashFTC includes built-in, **zero-hard-dependency** cached-reflection hot-reload adapters for the major FTC tuning and dashboard frameworks—with **no Sinister dependency and no Slothboard fork required**:

| Dashboard | Annotations Hot-Reloaded | Live Refresh Mechanism | Control Hub Adapter Time | Clean `flash clear` Rollback |
| --- | --- | --- | ---: | --- |
| **FTC Dashboard** (`com.acmerobotics.dashboard:dashboard` `0.4.17–0.6.0`) | `@Config` (skipping `@Disabled`) | Atomic `withConfigRoot` swap + live `RECEIVE_CONFIG` WebSocket push (`:8000`) + live `SAVE_CONFIG` bound to new `ChildFirstDexClassLoader` | **2 ms** median (`1–3 ms`) | Restores exact base-APK `@Config` categories & values |
| **Panels** (`com.bylazar:fullpanels:1.0.9+`) | `@Configurable` (skipping `@IgnoreConfigurable`) | Evicts stale classes, preserves live UI-tuned values (3-way merge), pushes `initialConfigurables`/`configurables` live over WS (`:8002`) | **8 ms** median (`7–14 ms`) | Restores exact base-APK configurables & UUIDs |
| **Pedro Pathing Tuning** (`com.pedropathing:tuning:1.0.1+`) | `@Tuner` | Updates `TunerRegistrar` procedures + `ImageRegistrar` live on HTTP autotuner (`:10158/api/tuners`) with selective active-session abort; skips refresh via ASM reachability closure when `@Tuner` classes & helpers are unchanged | **1–2 ms** unchanged (`37–52 ms` on `@Tuner`/helper edits) | Restores exact original base-APK tuner IDs |
| **Absent Dashboards** | — | Static cached availability check | **0 ms** | No-op |

- **Zero overhead when unused:** Each adapter checks library presence once and caches the result, adding **0 ms** when a dashboard is not installed.
- **Fault-isolated:** Dashboard refreshes run independently after OpMode swap; an error in any dashboard adapter can never break OpMode hot-loading.
- **PC-side ASM pre-indexing:** `flashftc-plugin` and `flashd` pre-index `@Configurable`, `@Tuner`, and `@Config` classes in the same single ASM pass (<1 ms), surfacing `dash <ms> [Panels(N), Pedro(N), FtcDashboard(N)]` on deploy and `Dashboards: ...` in `flash status`.
- **Custom adapters:** Teams can also register their own adapters programmatically via `FlashRuntime.getInstance()?.registerDashboardAdapter(...)`.

## Modules

| Module | Description |
| --- | --- |
| `:flashftc-annotations` | `@Pinned`, `@HotReloadExclude`, `@OnBeforeHotReload`, `@OnAfterHotReload`, zero-dependency wire protocol (delta overlay manifests, `DELTA_BASE_MISMATCH`, dashboard pre-index & telemetry), and pure-Kotlin DEX/multi-DEX class reader |
| `:flashftc-adb` | Pure-Kotlin ADB Smart Socket protocol client (`127.0.0.1:5037`) with persistent HTTP/1.1 Keep-Alive `PersistentFlashSession` + warm session pool, wired USB & Wi-Fi ADB (`192.168.43.1:5555`), USB-to-Wi-Fi `tcpip 5555` bootstrapping, auto-gzip over Wi-Fi, direct `tcp:<port>` tunneling, ADB `sync:` staged pushes, and `?toast=false` forwarding |
| `:flashftc-runtime` | Android AAR (`minSdk 24`, Android 7.1.2 Control Hub compatible) with single-ClassLoader multi-DEX delta overlay (`ChildFirstDexClassLoader`), 4-core parallel pre-indexed OpMode loading, zero-dependency live adapters for **Panels**, **Pedro Pathing**, and **FTC Dashboard**, asynchronous **Driver Hub toasts and hot-load error warning banner** (`DriverStationFeedback`), automatic FTC SDK `@OnCreate`/`@OnCreateEventLoop`/`@OnDestroy` hooks, atomic `RegisteredOpModes` hot-swapping, active-OpMode lifecycle queuing, HTTP/1.1 Keep-Alive loopback server, and delta-stack reboot persistence |
| `:flashftc-plugin` | Gradle 9.1 Configuration Cache compatible plugin (`id("com.flashftc")`) with **1-line install** (`debugImplementation` runtime auto-injection), `flashInitIde` (Android Studio Run configurations), smart **"Full APK Required" drift detector** (`BaseApkDriftDetector`), `flashExportSpec`, incremental per-class D8 + delta DEX fast-path with automatic `DELTA_BASE_MISMATCH` fallback, single-pass ASM pre-indexing (`@Pinned`, OpModes, Panels/Pedro/FTC Dashboard), and `flashDeploy` / `flashLoad` / `flashStatus` / `flashConnectWifi` / `flashClear` tasks (supports mixed Kotlin+Java and pure-Java FTC projects) |
| `:flashftc-daemon` | Warm background JVM compiler & deploy daemon (`flashd`) with in-process `K2JVMCompiler` + `javac` incremental compilation, ASM + Kotlin metadata ABI soundness widening (`const val`, `inline fun`, `static final`, signatures, deletions), warm in-process D8 delta DEX engine, base-APK drift checking (`BaseApkDriftChecker`), persistent Keep-Alive ADB transport, and Unix domain socket NDJSON IPC |
| `flashftc-native` | Zero-dependency pure-Rust native `flash` CLI with native ADB Smart Socket client, `flash doctor` pit diagnostics, `flash init-ide`, low-overhead `flash watch`, microsecond `flash bench`, `NO_COLOR`/non-TTY aware output, and `flashd` Unix socket client |
| `:flashftc-cli` | Standalone JVM CLI (`flashftc devices`, `status`, `wifi`, `deploy`, `watch`, `bench`, `clear`, `logs`) |

## Cross-Platform & Language Support

- **Cross-platform:** The pure-Kotlin core (`:flashftc-adb`, `:flashftc-plugin`, `:flashftc-daemon`, `:flashftc-cli`) and zero-crate Rust `flash` CLI build and run across **Linux, macOS, and Windows** with no external native ADB libraries required.
- **Mixed Kotlin+Java and Pure-Java FTC projects:** Works seamlessly whether your `TeamCode` module uses Kotlin + Java or pure Java with no Kotlin Gradle plugin applied.

## Quick Start (FTC Project Integration)

### 1. Add the FlashFTC Maven repository and apply the plugin

FlashFTC is hosted directly at `https://chimbiwide.github.io/FlashFTC/maven` (just like Panels and Pedro Pathing). Applying the plugin **automatically adds** `debugImplementation 'com.flashftc:flashftc-runtime:0.5.0'` for you, so the runtime is present in your debug (practice) APK and **never included in competition `release` APKs**.

**In `settings.gradle`:**

```groovy
pluginManagement {
    repositories {
        maven { url = "https://chimbiwide.github.io/FlashFTC/maven" }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
```

**In root `build.gradle`:**

```groovy
plugins {
    // ... your existing Android / Kotlin plugins ...
    id 'com.flashftc' version '0.5.0' apply false
}

allprojects {
    repositories {
        maven { url = "https://chimbiwide.github.io/FlashFTC/maven" }
        // ... your existing repositories ...
    }
}
```

**In `TeamCode/build.gradle` (1 line):**

```groovy
apply plugin: 'com.android.application'
// apply plugin: 'org.jetbrains.kotlin.android' // omit for pure-Java TeamCode projects
apply plugin: 'com.flashftc'
```

*(If your `TeamCode/build.gradle` uses a `plugins {}` block instead of `apply plugin:`, write `id 'com.flashftc' version '0.5.0'` directly there.)*

Optional configuration (all values below are defaults or examples):

```groovy
flashFtc {
    hotReloadPackages = ['org.firstinspires.ftc.teamcode']
    pinnedClasses = ['org.firstinspires.ftc.teamcode.game.PoseStorage'] // or annotate with @Pinned
    connectionMode = 'AUTO'      // AUTO (prefers USB, falls back to Wi-Fi) | USB | WIFI | SERIAL
    wifiHost = '192.168.43.1'    // REV Control Hub default Wi-Fi IP
    wifiPort = 5555
    autoConnectWifi = true
    autoAddRuntime = true        // set false to manage the runtime dependency yourself
    notifyDriverStation = true   // Driver Hub toast after every hot-load (-Pflash.toast=false to disable)
}
```

- Projects that already declare `implementation 'com.flashftc:flashftc-runtime:...'` (or `debugImplementation` / `api`) keep working unchanged: the plugin detects the existing declaration and does **not** add a duplicate.
- To opt out of the auto-injection, set `autoAddRuntime = false` and add the dependency yourself.

### 2. Optional: Install the Prebuilt Native `flash` CLI + `flashd` (~60–240 ms deploys, zero Rust required)

If you want only Gradle / Android Studio hot-loading (~657 ms), skip straight to Step 3. To unlock ~60–240 ms deploys, `flash watch`, and 88 ms `flash doctor` diagnostics without installing Rust:

Linux / macOS:

```bash
curl -fsSL https://raw.githubusercontent.com/chimbiwide/FlashFTC/main/scripts/install.sh | sh
```

Windows (PowerShell):

```powershell
irm https://raw.githubusercontent.com/chimbiwide/FlashFTC/main/scripts/install.ps1 | iex
```

Or download a self-contained platform archive (`linux-x86_64`, `linux-aarch64`, `macos-arm64`, `macos-x86_64`, `windows-x86_64`) from [GitHub Releases](https://github.com/chimbiwide/FlashFTC/releases).

<details>
<summary>Building from source / local development (<code>mavenLocal()</code>)</summary>

```bash
git clone https://github.com/chimbiwide/FlashFTC.git
cd FlashFTC

# Publish plugin & runtime to mavenLocal and install the warm flashd daemon:
./gradlew publishToMavenLocal :flashftc-daemon:installDist

# Optional: build the zero-dependency Rust native `flash` CLI locally:
cargo build --release --manifest-path flashftc-native/Cargo.toml
```

Then add `mavenLocal()` to `pluginManagement { repositories { ... } }` in your FTC project's `settings.gradle` and to `allprojects { repositories { ... } }` in your root `build.gradle`. For maintainer release instructions, see [PUBLISHING.md](PUBLISHING.md).

</details>

### 3. Install ONE baseline APK

```bash
# Once (or whenever FlashFTC warns "Full APK reinstall required"):
./gradlew :TeamCode:installDebug
```

### 4. Hot-Load Every Code Edit

#### Option 1: Android Studio Run button (one-time setup)

```bash
./gradlew :TeamCode:flashInitIde --configuration-cache
```

Then pick **FlashFTC Deploy (Gradle)** in the Run dropdown and press `Shift+F10`. See [Step 2 of the guide](#2-one-line-android-studio-setup).

#### Option 2: Fast Gradle (~657 ms delta with Configuration Cache)

```bash
# Every code edit after installing the baseline APK (works over wired USB OR Wi-Fi ADB):
./gradlew :TeamCode:flashDeploy --configuration-cache
# (alias: ./gradlew :TeamCode:flashLoad --configuration-cache)
```

#### Option 3: Ultra-Fast Native `flash` CLI + Warm `flashd` Daemon (~60–300 ms)

Export your project spec once (and re-run whenever `build.gradle` dependencies change — `flash` also bootstraps it automatically if missing):

```bash
# Once per project (or after changing build.gradle dependencies):
./gradlew :TeamCode:flashExportSpec --configuration-cache

# Hot-load every edit (auto-starts warm `flashd` daemon on first run):
flash

# Instant file-watcher mode (auto-deploys on every save):
flash watch

# Diagnostics, IDE setup & fast native ADB / runtime utilities:
flash doctor                    # pit & setup diagnostics ([OK] / [WARN] / [FAIL])
flash init-ide                  # same as ./gradlew :TeamCode:flashInitIde
flash devices
flash status
flash bench --iterations 20
flash wifi --bootstrap          # enable Wi-Fi ADB (tcpip 5555) from USB
flash --no-toast                # deploy without a Driver Hub toast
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

# Deploy without a Driver Hub toast
./gradlew :TeamCode:flashDeploy -Pflash.toast=false

# Inspect connected hubs, active generation, and live OpModes
./gradlew :TeamCode:flashStatus

# Clear persisted hot-load & restore base-APK OpModes live (e.g. before competition)
./gradlew :TeamCode:flashClear
```

## Complete Step-by-Step Replication & Demo Guide

This guide reproduces everything from a clean machine and shows exactly what to capture for a GitHub README or Engineering Portfolio. All sample output below is real output captured on a REV Control Hub v1.0 (Android 7.1.2, FTC SDK 12.0) running the `Shogun-BioBuzz` Kotlin TeamCode project (154 classes, 12 OpModes) over USB.

### 1. Prerequisites & USB / Wi-Fi Control Hub Setup

**You need:**

- JDK 17 or newer (Android Studio's bundled JBR works) and the Android SDK Platform-Tools (`adb`).
- An FTC SDK project (FTC SDK 10.x–12.x) that builds and installs with `./gradlew :TeamCode:installDebug`.
- Optional but recommended: Rust (`rustup`) to build the native `flash` CLI.
- A REV Control Hub connected with a USB-C data cable, **or** your laptop joined to the Control Hub's Wi-Fi network.

**Put `flash` and `adb` on your PATH** (Linux/macOS example; adjust paths to your clone and SDK):

```bash
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
mkdir -p ~/.local/bin && ln -sf "$PWD/flashftc-native/target/release/flash" ~/.local/bin/flash
```

**Linux: allow USB access to the REV Control Hub (USB ID `2207:0011`).** Without this rule, `adb devices` shows `no permissions` or nothing at all. Create `/etc/udev/rules.d/52-rev-control-hub.rules`:

```bash
echo 'SUBSYSTEM=="usb", ATTR{idVendor}=="2207", ATTR{idProduct}=="0011", MODE="0666", GROUP="plugdev"' | sudo tee /etc/udev/rules.d/52-rev-control-hub.rules
sudo udevadm control --reload-rules && sudo udevadm trigger
adb kill-server && adb start-server
```

Unplug and re-plug the hub, then run `adb devices`; it should list the hub as `device`.

**Windows:** Install the Google USB Driver from the Android Studio SDK Manager (or the REV Hardware Client, which installs the driver). If the hub appears under "Other devices" in Device Manager, update its driver and point it at `<Android SDK>\extras\google\usb_driver`. Run `flash` from PowerShell or the Android Studio terminal; Gradle tasks work everywhere.

**macOS:** No driver is needed. Install Platform-Tools (Android Studio or `brew install android-platform-tools`) and run `adb devices`.

**Wi-Fi instead of USB:** Join the Control Hub's Wi-Fi network (the hub is `192.168.43.1`). While still plugged in over USB once, run `flash wifi --bootstrap` (or `./gradlew :TeamCode:flashConnectWifi -Pflash.bootstrap=true`) to enable ADB on port `5555`. After that, `connectionMode = 'AUTO'` falls back to Wi-Fi automatically when USB is unplugged.

**Install the baseline APK and verify everything with `flash doctor`:**

```bash
cd /path/to/your/FtcRobotController-project
./gradlew :TeamCode:installDebug
./gradlew :TeamCode:flashExportSpec --configuration-cache
flash doctor
```

Real output with everything set up (all checks green):

```text
FlashFTC Doctor (v0.5.0)

  [OK]   ADB Server           127.0.0.1:5037 reachable (protocol v41)
         Binary: /home/user/Android/Sdk/platform-tools/adb
  [OK]   Target Control Hub   USB: de55d91bca8a7af5 (Control Hub v1.0)
         Android 7.1.2 (API 25, arm64-v8a) | wlan0: 192.168.43.1 | Wi-Fi ADB port: 5555
  [OK]   Robot Controller     com.qualcomm.ftcrobotcontroller installed & running (PID 12756)
  [OK]   FlashFTC Runtime     ONLINE on 127.0.0.1:18345 (v0.1.0, uptime 12s, 0 OpModes)
         Base APK fp: 1b34d4da6d91 | Hot-load: base APK (ready for hot-reload)
         Active OpMode: $Stop$Robot$ (idle) | Dashboards: Panels, Pedro
  [OK]   flashd Daemon        READY (stopped - auto-starts on first 'flash' deploy)
         Binary: /home/user/develop/FlashFTC/flashftc-daemon/build/install/flashd/bin/flashd
  [OK]   Project Spec         Found (/home/user/develop/FlashFTC/Test-FTC-Repos/Shogun-BioBuzz/TeamCode/build/intermediates/flashftc/project-spec.json)
  [OK]   Android Studio IDE   5 FlashFTC run configuration(s) in /home/user/develop/FlashFTC/Test-FTC-Repos/Shogun-BioBuzz/.run

All 7 checks passed in 88ms - ready for fast deploys!
```

Every `[WARN]` or `[FAIL]` line prints the exact fix command underneath it. Two common ones:

```text
  [FAIL] FlashFTC Runtime     NOT REACHABLE on 127.0.0.1:18345
         Fix: Apply id 'com.flashftc' in TeamCode/build.gradle and run './gradlew :TeamCode:installDebug' once
  [WARN] Android Studio IDE   No .run/FlashFTC*.run.xml configs in /path/to/project
         Fix: flash init-ide  (or ./gradlew :TeamCode:flashInitIde --configuration-cache)
```

> [!NOTE]
> The Robot Controller app can take 30–45 seconds after launch to finish starting (especially with many libraries installed). If `FlashFTC Runtime` shows `NOT REACHABLE` right after an install, wait for the Robot Controller to finish booting and run `flash doctor` again.

### 2. One-Line Android Studio Setup

Generate Android Studio Run configurations once per project:

```bash
./gradlew :TeamCode:flashInitIde --configuration-cache
```

Real output:

```text
> Task :TeamCode:flashInitIde
FlashFTC Android Studio Run Configurations -> /path/to/project/.run
   Created (5):    FlashFTC Deploy (Gradle).run.xml, FlashFTC Deploy (Native Fast).run.xml, FlashFTC Watch (Auto-Deploy).run.xml, FlashFTC Status.run.xml, FlashFTC Clear (Pre-Competition).run.xml
   Next steps in Android Studio:
     1. Open the Run Configurations dropdown in the top toolbar (next to the green Run button).
     2. Select 'FlashFTC Deploy (Gradle)' -- or 'FlashFTC Deploy (Native Fast)' if the `flash` CLI is installed.
     3. Click Run (or press Shift+F10 / Ctrl+R) for instant sub-second hot-loading.
     4. Before competition matches, run 'FlashFTC Clear (Pre-Competition)' to restore the base APK.
```

| Run configuration | What it runs |
| --- | --- |
| `FlashFTC Deploy (Gradle)` | `:TeamCode:flashDeploy --configuration-cache` |
| `FlashFTC Deploy (Native Fast)` | `flash` (requires the native CLI on your PATH) |
| `FlashFTC Watch (Auto-Deploy)` | `flash watch` (deploys on every save) |
| `FlashFTC Status` | `:TeamCode:flashStatus` |
| `FlashFTC Clear (Pre-Competition)` | `:TeamCode:flashClear` |

In Android Studio:

1. Open (or re-sync) the project. The configurations appear automatically because they live in `.run/` at the project root (commit `.run/` so your whole team gets them).
2. Open the **Run configurations dropdown** in the top toolbar, next to the green Run button.
3. Select **FlashFTC Deploy (Gradle)** (or **FlashFTC Deploy (Native Fast)** if `flash` is on your PATH).
4. Press **`Shift+F10`** (Windows/Linux) or **`Ctrl+R`** (macOS). Each code edit is now one keypress away from running on the robot.

Re-running `flashInitIde` updates FlashFTC-managed files and leaves files you customized alone. Pass `-Pflash.overwriteIde=true` (or `flash init-ide --overwrite`) to regenerate them anyway.

> [!TIP]
> Keep the stock Android Studio **TeamCode** configuration for full APK installs (the first install, and whenever FlashFTC tells you a full reinstall is required). Use **FlashFTC Deploy** for everything else.

### 3. Ultra-Fast Native `flash` + `flash watch` Walkthrough

```bash
cd /path/to/project
flash            # first run auto-starts the warm flashd daemon and sends a full DEX
```

```text
FlashFTC [USB: de55d91bca8a7af5] FULL APPLIED in 1092ms (src 138ms | kotlinc 0ms | abi 1ms | d8 791ms | adb 47ms | hub 88ms | dash 43ms [Panels(0), Pedro(4)]) - 344.2 KB, 12 OpModes
```

Edit one line of an OpMode (for example a telemetry caption) and run `flash` again. Only the changed classes are sent as a delta:

```text
FlashFTC [USB: de55d91bca8a7af5] DELTA APPLIED in 238ms (src 2ms | kotlinc 130ms | d8 32ms | adb 13ms | hub 53ms | dash 2ms [Panels(0), Pedro(0)]) - 7.6 KB, 12 OpModes
```

Running `flash` with no code changes costs about 8–10 ms:

```text
FlashFTC [USB: de55d91bca8a7af5] UNCHANGED in 9ms (src 2ms | kotlinc 0ms | d8 0ms | adb 3ms | hub 0ms) - 12 OpModes
```

How to read the timing line: `kotlinc`/`d8` are PC-side compile and dex, `adb` is the USB/Wi-Fi transfer, `hub` is the on-robot class loading and OpMode swap, and `dash` is the dashboard refresh (included in `hub`). Every 10th delta is compacted into one full DEX automatically, so an occasional `FULL APPLIED` line in a long session is expected.

**Watch mode** deploys on every file save:

```bash
flash watch
```

```text
FlashFTC Watch active (58 source files across 1 root, poll=50ms, debounce=30ms, Ctrl+C to stop)
   Watching: /path/to/project/TeamCode/src/main/java
[initial] FlashFTC [USB: de55d91bca8a7af5] UNCHANGED in 44ms (src 2ms | kotlinc 0ms | d8 2ms | adb 24ms | hub 0ms) - 12 OpModes
[src/main/java/org/firstinspires/ftc/teamcode/teleOp/testTele.kt] FlashFTC [USB: de55d91bca8a7af5] DELTA APPLIED in 259ms (src 2ms | kotlinc 128ms | d8 23ms | adb 12ms | hub 87ms | dash 37ms [Panels(0), Pedro(4)]) - 7.6 KB, 12 OpModes
```

Check what is running on the hub at any time:

```bash
flash status
```

```text
Target:       USB: de55d91bca8a7af5 (Control Hub v1.0)
FlashFTC:     ONLINE (v0.1.0, uptime=127s)
Base APK:     fp=1b34d4da6d91
Hot-Loaded:   true (gen=gen-1797318595309-bb590f00, sha=bb590f00931c, deltaDepth=1)
OpMode:       active=$Stop$Robot$ (running=false, pending=none)
Dashboards:   Panels, Pedro
Loaded OpModes (12):
  [AUTONOMOUS] Qual Auto Blue (BioBuzz) -> Qual TeleOp Blue
  [TELEOP] Qual TeleOp Blue (BioBuzz)
  ...
```

If an OpMode is running when you deploy, the update is queued and applied the moment you press STOP on the Driver Hub. Use `flash --force-stop` to stop the OpMode immediately instead.

Colors are turned off automatically when output is piped or redirected, when `NO_COLOR` is set, or when `TERM=dumb`.

### 4. Live Dashboard Demos (Zero Robot Controller Restart)

Each demo uses the same loop: open the dashboard in a browser, change a value or class in code, run `flash`, and watch the dashboard update without restarting the Robot Controller app. Connect your laptop to the Control Hub's Wi-Fi network for the browser (USB alone is enough for `flash`).

**Panels (`@Configurable`)** — requires `com.bylazar:fullpanels` in `TeamCode`.

1. Add a configurable class:

    ```kotlin
    @Configurable
    object ShooterTuning {
        @JvmField var targetRpm = 3000.0
    }
    ```

2. Install the baseline APK once, then open Panels at `http://192.168.43.1:8001` (Panels' live data channel is the WebSocket on `:8002`).
3. Add a second field (for example `@JvmField var hoodAngle = 0.35`) and run `flash`.
4. The deploy line shows `dash ... [Panels(1), ...]` and the new field appears in the Panels Configurables page within a second. Values you already tuned in the UI are preserved.

**Pedro Pathing Tuning (`@Tuner`)** — requires `com.pedropathing:tuning`.

1. Open the Pedro tuner page served by the robot on `:10158` (API at `http://192.168.43.1:10158/api/tuners`).
2. Add or rename a `@Tuner` class and run `flash`.
3. The deploy line shows `[... Pedro(N)]` and the tuner list updates in place. Re-load `http://192.168.43.1:10158/api/tuners` to show the new entry in a screenshot.

**FTC Dashboard (`@Config`)** — requires `com.acmerobotics.dashboard:dashboard`.

1. Add a config class:

    ```java
    @Config
    public class DriveConstants {
        public static double MAX_SPEED = 0.8;
    }
    ```

2. Install the baseline APK once, then open FTC Dashboard at `http://192.168.43.1:8080/dash` (its live WebSocket runs on `:8000`).
3. Add a new `public static` field, or change a default value, and run `flash`.
4. The deploy line shows `[... FtcDashboard(N)]` and the Configuration panel updates immediately.

After each demo, `flash clear` restores the exact base-APK dashboard entries, which is a nice before/after shot.

### 5. Driver Hub Toast, Error Warning Banner & "Full APK Required" Warning

**Live toast after every hot-load.** Every successful deploy shows a short message on the Robot Controller and on the connected Driver Hub:

```text
FlashFTC: loaded in 88ms (12 OpModes) [Pedro]
```

Other messages are `FlashFTC: update queued - stop OpMode to apply` (an OpMode was running) and `FlashFTC: cleared - restored base APK` (after `flash clear`). The toast runs on a background thread and adds 0 ms to the deploy. To see it in the robot log:

```bash
adb logcat -v tag | grep FlashFTC
```

```text
I FlashFTC:Runtime: Applied gen-1797315053279-a4efe266 in 88ms (write=3ms, cl=23ms, scan=8ms, swap=1ms, dash=43ms [Panels(0), Pedro(4)], notify=0ms, deltaDepth=0, preIndexed=true, classes=13/154)
I FlashFTC:Feedback: Dispatched toast (ONLY_LOCAL): FlashFTC: loaded in 88ms (12 OpModes) [Pedro]
```

`ONLY_LOCAL` means no Driver Hub was connected at that moment; with a Driver Hub paired the log shows `BOTH` and the toast appears on both screens. Turn toasts off per deploy with `flash --no-toast` or `-Pflash.toast=false`, for the whole project with `flashFtc { notifyDriverStation = false }`, or inside the APK with `<meta-data android:name="com.flashftc.toast" android:value="false"/>`.

**Error warning banner.** If a hot-load fails on the robot, the Driver Hub shows a persistent warning banner (the same yellow banner the FTC SDK uses for its own warnings) instead of failing silently:

```text
FlashFTC hot-load error: <first line of the error>
```

The banner also surfaces in `flash status` and `flash doctor`, and clears itself on the next `flash` deploy (even with no new code edits) or on `flash clear`. Real log from a live test:

```text
W FlashFTC:Feedback: Driver Station warning set: FlashFTC hot-load error: Unsupported Content-Encoding: br
I FlashFTC:Feedback: Driver Station warning cleared
I FlashFTC:Feedback: Dispatched toast (ONLY_LOCAL): FlashFTC: loaded in 97ms (12 OpModes) [Pedro]
```

**Smart "Full APK Required" drift warning.** Some changes cannot be hot-loaded: `@Pinned` classes (they live in the base APK so their state survives reloads), `AndroidManifest.xml`, files under `res/` or `assets/`, and Gradle dependencies. FlashFTC remembers what the installed APK was built from and tells you exactly which file or class needs a full reinstall. To demo it:

1. Change a `@Pinned` class, for example `PoseStorage.kt` (`60_000` -> `61_000`), and run `flash`:

    ```text
    FlashFTC [USB: de55d91bca8a7af5] UNCHANGED in 144ms (src 2ms | kotlinc 131ms | d8 0ms | adb 5ms | hub 0ms) - 12 OpModes
    WARNING: Full APK reinstall required (changes below cannot be hot-reloaded):
      - @Pinned class changed: org.firstinspires.ftc.teamcode.game.PoseStorage
      -> Run: ./gradlew :TeamCode:installDebug  (or Run in Android Studio)
    ```

2. Edit `TeamCode/src/main/res/raw/readme.md` and run `flash`:

    ```text
    WARNING: Full APK reinstall required (changes below cannot be hot-reloaded):
      - res/ or assets/ changed: src/main/res/raw/readme.md
      -> Run: ./gradlew :TeamCode:installDebug  (or Run in Android Studio)
    ```

3. The Gradle task shows the same warning:

    ```text
    WARNING: Full APK reinstall required -- base-APK-only inputs changed since last installDebug:
      - @Pinned class changed: org.firstinspires.ftc.teamcode.game.PoseStorage
      Run `./gradlew :TeamCode:installDebug` (or Android Studio Run) once to update the base APK.
    ```

4. Undo the change (or run `./gradlew :TeamCode:installDebug`) and run `flash` again: the warning disappears.

### 6. Recommended Demo Shots / Screen-Capture Checklist

Record your screen and the Driver Hub at the same time (phone camera on a tripod, or the Driver Hub's screen mirrored) so the PC and robot side appear together.

| # | Shot | How to set it up | What it shows |
| --- | --- | --- | --- |
| 1 | `flash doctor` all green | Terminal, full width, after setup | Setup is verified in one command |
| 2 | Android Studio Run dropdown | Dropdown open with the 5 **FlashFTC** configurations visible | One-click IDE integration |
| 3 | Play button -> terminal timing | Press `Shift+F10` on **FlashFTC Deploy**, capture the Run window with the `DELTA APPLIED in ...ms` line | Sub-second deploy from the IDE |
| 4 | Driver Hub toast | Side by side with shot 3: Driver Hub showing `FlashFTC: loaded in ...ms` | The robot confirms the new code is live |
| 5 | OpMode list updated | Rename an OpMode, `flash`, open the Driver Hub OpMode list | New OpMode appears with no restart |
| 6 | Panels live update | Browser on `:8001` next to the editor; add a `@Configurable` field and `flash` | Dashboard updates with no restart |
| 7 | Pedro tuner live update | Browser on `:10158` next to the editor; add/rename a `@Tuner` and `flash` | Tuner list updates with no restart |
| 8 | FTC Dashboard live update | Browser on `:8080/dash`; add a `@Config` field and `flash` | Config panel updates with no restart |
| 9 | Drift warning | Edit `PoseStorage.kt` or a `res/` file, `flash` | FlashFTC tells you exactly when a full APK install is needed |
| 10 | Error banner | Driver Hub showing `FlashFTC hot-load error: ...`, then clearing after the next deploy | Failures are visible, never silent |
| 11 | Before vs after | Stopwatch: `installDebug` (~88 s) vs `flash` (~0.3 s) | The headline speedup |
| 12 | Pre-competition clear | Run **FlashFTC Clear (Pre-Competition)**, Driver Hub shows `FlashFTC: cleared - restored base APK` | Competition hygiene |

Tips for clean captures: use a large terminal font, run with `NO_COLOR=1` if your recording software washes out colors, and run `flash` once before recording so the warm daemon is ready (the first deploy after starting the daemon is slower).

## Annotations

- `@Pinned(includeSubclasses = true)` — Keeps a class (and its subclasses by default) in the base APK ClassLoader so its static/singleton state (e.g. `PoseStorage`) survives across hot-reloads. Changes to a pinned class need a full APK install; FlashFTC warns you when that happens.
- `@HotReloadExclude` — Excludes a class from hot-load DEX bundles.
- `@OnBeforeHotReload` — Zero-arg `static` / `@JvmStatic` / Kotlin `object` method invoked right before the previous generation is replaced.
- `@OnAfterHotReload` — Zero-arg `static` / `@JvmStatic` / Kotlin `object` method invoked right after the new generation is active.

## Safety & Competition Hygiene

- **Runtime never ships in competition APKs:** With the 1-line install the runtime is added as `debugImplementation`, so `release` builds do not contain it at all.
- **No mid-OpMode crashes:** If an OpMode is running when you deploy, FlashFTC persists and queues the update and swaps it automatically the instant the OpMode stops.
- **Clock-proof base-APK invalidation:** FlashFTC fingerprints the installed APK's `classes*.dex` and `AndroidManifest.xml` ZIP CRCs (`ApkFingerprint`), so flashing a fresh competition APK **always** wipes any cached or staged hot-load bundles (including delta overlay stacks) on boot—even if a REV Control Hub loses power and its system clock resets to 1970.
- **Automatic release-build competition lock:** In non-debuggable `release` builds (or if `<meta-data android:name="com.flashftc.enabled" android:value="false"/>` is set), FlashFTC automatically clears any leftover caches, refuses to load hot-loaded code, and does not start the local HTTP server.
- **Self-healing fallback & intact base APK:** TeamCode is never stripped from your base APK. If a persisted bundle or delta stack is ever corrupted or fails verification on boot, FlashFTC deletes it and falls back cleanly to your intact base-APK OpModes.
- **Loopback-only server:** The on-hub HTTP server binds exclusively to `127.0.0.1:18345` and is accessed through ADB's `host:transport` + `tcp:18345` tunnel, exposing zero unauthenticated endpoints on the robot's Wi-Fi network.
