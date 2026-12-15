# FlashFTC

Presented by Team 27598

Fast, from-scratch Kotlin hot-loading library for **FIRST Tech Challenge (FTC)** robots (Control Hub & Robot Controller phones), supporting both **wired USB ADB** and **Wi-Fi ADB** connections.

Instead of rebuilding and reinstalling a ~50 MB APK and restarting the Robot Controller (~25–60s + Driver Station reconnect), FlashFTC compiles and dexes *only* your changed `TeamCode` classes and streams them over an ADB tunnel directly into the running Robot Controller, hot-swapping OpModes and updating the Driver Station dropdown in **~1–2 seconds** with **zero app restart**.

## Why another fast loading library

The current best hot-loading library for FTC is [Sloth](https://github.com/Dairy-Foundation/Sloth).
However, due to how Sloth works, it resulted in our current opmodes not loading in the driver hub during states competition last year, wrecking our chances of competition. 
Of course no one wants to actually wait 2 minutes for the code to load with standard android loading, so we started to develop our custom solution during the summer time, with zero dependencies on other libraries such as Sinister, faster load time than Sloth and a wide range of improvements over Sloth.


After using it internally for about 3 months we can confidently say **FlashFTC** is a faster, safer and better version of Sloth.

We welcome any issues and PRs.

## Modules

| Module | Description |
| --- | --- |
| `:flashftc-annotations` | `@Pinned`, `@HotReloadExclude`, `@OnBeforeHotReload`, `@OnAfterHotReload`, zero-dependency wire protocol, and pure-Kotlin DEX/multi-DEX class reader |
| `:flashftc-adb` | Pure-Kotlin ADB Smart Socket protocol client (`127.0.0.1:5037`) supporting wired USB, Wi-Fi ADB (`192.168.43.1:5555` or custom host), USB-to-Wi-Fi `tcpip 5555` bootstrapping, direct `tcp:<port>` tunneling, and ADB `sync:` staged pushes |
| `:flashftc-runtime` | Android AAR (`minSdk 24`, Android 7.1.2 Control Hub compatible) with child-first `DexClassLoader`, automatic FTC SDK `@OnCreate`/`@OnCreateEventLoop`/`@OnDestroy` hooks, atomic `RegisteredOpModes` hot-swapping, active-OpMode lifecycle queuing, loopback HTTP control server, and reboot persistence |
| `:flashftc-plugin` | Gradle plugin (`id("com.flashftc")`) with incremental Kotlin/Java compile, ASM `@Pinned` scanning, fast in-process D8 dexing, and `flashDeploy` / `flashLoad` / `flashStatus` / `flashConnectWifi` / `flashClear` tasks |
| `:flashftc-cli` | Standalone CLI (`flashftc devices`, `status`, `wifi`, `deploy`, `clear`, `logs`) |

## Quick Start (FTC Project Integration)

### 1. Publish or include FlashFTC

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

Or include FlashFTC directly as a Gradle composite build (`includeBuild("..")`).

### 2. Apply the plugin and add the runtime in `TeamCode/build.gradle`

```groovy
plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android'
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

### 3. Install ONE baseline APK, then hot-load in ~1–2 seconds!

```bash
# Once (or whenever you change Gradle dependencies, resources, or AndroidManifest):
./gradlew :TeamCode:installDebug

# Every code edit after that (works over wired USB OR Wi-Fi ADB!):
./gradlew :TeamCode:flashDeploy
# (alias: ./gradlew :TeamCode:flashLoad)
```

### 4. Connection Modes & CLI Overrides

```bash
# Auto-detect (prefers wired USB Control Hub, falls back to Wi-Fi 192.168.43.1:5555)
./gradlew :TeamCode:flashDeploy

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

- **No mid-OpMode crashes:** If an OpMode is running when you run `flashDeploy`, FlashFTC persists and queues the update and swaps it automatically the instant the OpMode stops.
- **Clock-proof base-APK invalidation:** FlashFTC fingerprints the installed APK's `classes*.dex` and `AndroidManifest.xml` ZIP CRCs (`ApkFingerprint`), so flashing a fresh competition APK **always** wipes any cached or staged hot-load bundles on boot—even if a REV Control Hub loses power and its system clock resets to 1970.
- **Automatic release-build competition lock:** In non-debuggable `release` builds (or if `<meta-data android:name="com.flashftc.enabled" android:value="false"/>` is set), FlashFTC automatically clears any leftover caches, refuses to load hot-loaded code, and does not start the local HTTP server.
- **Self-healing fallback & intact base APK:** TeamCode is never stripped from your base APK. If a persisted bundle is ever corrupted or fails verification on boot, FlashFTC deletes it and falls back cleanly to your intact base-APK OpModes.
- **Loopback-only server:** The on-hub HTTP server binds exclusively to `127.0.0.1:18345` and is accessed through ADB's `host:transport` + `tcp:18345` tunnel, exposing zero unauthenticated endpoints on the robot's Wi-Fi network.
