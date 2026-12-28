# smartshare-android

Kotlin / Jetpack Compose companion app for **SmartShare** (`minSdk 31`, Android 12+), tuned for **ultra-light local PCs** (cloud APK builds via GitHub Actions + `adb`-only deployment to your physical phone).

## Ultra-Light Phone Testing Workflow (Zero Gradle/NDK on Local PC)
1. Push `smartshare-core` and `smartshare-android` under the same GitHub account/org.
2. GitHub Actions ([android-apk.yml](.github/workflows/android-apk.yml)) cross-compiles `smartshare-core` (`arm64-v8a` only), generates UniFFI Kotlin bindings, builds `app-debug.apk`, and uploads it as a workflow artifact.
3. On Pond Linux, install **only `adb`**:
   ```bash
   sudo pacman -S android-tools
   adb install -r app-debug.apk
   ```
   *(Works over USB cable or Wireless Debugging via `adb pair` / `adb connect`.)*

## Low-RAM Local Build Option (if building locally later)
- `gradle.properties` caps JVM heap to `-Xmx1024m` and workers to `2`.
- `app/build.gradle.kts` builds only `arm64-v8a` (no `x86_64` emulator bloat).
- `./scripts/build-rust.sh` builds with `CARGO_BUILD_JOBS=2` by default.

## App Structure (Phase 1)
- `MainActivity.kt` — Material 3 Compose UI (`Devices`, `Send`, `Apps [Phase 2]`, `Settings`) + `smartshare://pair?...` deep-link handling.
- `SmartShareService.kt` — Foreground Service (`connectedDevice`) keeping the local P2P session active.
- `ShareReceiverActivity.kt` — Native Android Share Sheet receiver (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`).
- `ClipboardBridge.kt` — Foreground clipboard read + Shizuku privilege check for background clipboard & Phase 2 App Streaming.
- `SmartShareCoreBridge.kt` — Attachment point for generated UniFFI bindings (`uniffi.smartshare_core.SmartShareHandle`).
