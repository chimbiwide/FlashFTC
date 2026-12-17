# Publishing FlashFTC (Zero-Secret GitHub-Only Setup)

FlashFTC publishes automatically via `.github/workflows/release.yml` using **only GitHub's built-in `GITHUB_TOKEN`** — zero external accounts, zero GPG keys, zero repository secrets, and zero manual approval wait:

1. **GitHub Pages Maven Repository (`https://chimbiwide.github.io/FlashFTC/maven`)** on the `gh-pages` branch:
   - `com.flashftc:flashftc-annotations` (JVM JAR + sources)
   - `com.flashftc:flashftc-adb` (JVM JAR + sources)
   - `com.flashftc:flashftc-runtime` (Android AAR + sources)
   - `com.flashftc:flashftc-plugin` + `com.flashftc:com.flashftc.gradle.plugin` (Gradle plugin)
   - Automatically preserves all previously published versions and merges `maven-metadata.xml`.
2. **GitHub Releases (`https://github.com/chimbiwide/FlashFTC/releases`)**:
   - Self-contained native `flash` + warm `flashd` bundles for 5 targets (`linux-x86_64`, `linux-aarch64`, `macos-arm64`, `macos-x86_64`, `windows-x86_64`)
   - Standalone JVM CLI zip (`flashftc-<version>.zip`)
   - `SHA256SUMS.txt`

---

## One-Time Setup (Takes 30 Seconds, Zero Secrets)

1. Push your commits and the first release tag (`v0.5.0`):
   ```bash
   git push origin main
   git tag -a v0.5.0 -m "Release FlashFTC v0.5.0"
   git push origin v0.5.0
   ```
   GitHub Actions runs automatically, creates the `gh-pages` branch with your Maven repository, builds all 5 native bundles, and publishes the GitHub Release.
2. Enable GitHub Pages once (after the workflow creates `gh-pages`):
   - Open your repo on GitHub -> **Settings -> Pages**
   - Under **Build and deployment**, set **Source** = **Deploy from a branch**
   - Select **Branch**: `gh-pages` and folder `/ (root)` -> click **Save**
3. Within ~1 minute, `https://chimbiwide.github.io/FlashFTC/maven` is live and any FTC team can install `id 'com.flashftc' version '0.5.0'` directly over the internet!

*(Check **Settings -> Actions -> General -> Workflow permissions** if the workflow fails to push `gh-pages`: make sure **Read and write permissions** is allowed, though `permissions: contents: write` in `release.yml` already handles this on standard repos.)*

---

## Cutting Future Releases

1. Bump the version in:
   - `build.gradle.kts` (`version = findProperty("flashftc.version")?.toString() ?: "0.5.1"`)
   - `flashftc-native/Cargo.toml` (`version = "0.5.1"`)
   - `flashftc-plugin/src/main/kotlin/com/flashftc/gradle/FlashFtcPlugin.kt` (`DEFAULT_PLUGIN_VERSION`)
   - `flashftc-annotations/src/main/kotlin/com/flashftc/protocol/FlashProtocol.kt` (`runtimeVersion`)
   - `flashftc-daemon/src/main/kotlin/com/flashftc/daemon/DaemonServer.kt` (`DAEMON_VERSION`)
   - `CHANGELOG.md` and `README.md`
2. Push the matching tag:
   ```bash
   git push origin main
   git tag -a v0.5.1 -m "Release FlashFTC v0.5.1"
   git push origin v0.5.1
   ```
   The workflow automatically preserves `0.5.0`, adds `0.5.1` to `gh-pages/maven`, and creates the `v0.5.1` GitHub Release.

---

## Testing Packaging Locally

```bash
./gradlew check :flashftc-plugin:validatePlugins \
  :flashftc-annotations:publishAllPublicationsToLocalRepoRepository \
  :flashftc-adb:publishAllPublicationsToLocalRepoRepository \
  :flashftc-runtime:publishAllPublicationsToLocalRepoRepository \
  :flashftc-plugin:publishAllPublicationsToLocalRepoRepository

find build/maven-repo -maxdepth 5
```
