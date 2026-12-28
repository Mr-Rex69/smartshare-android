# smartshare-android

Kotlin / Jetpack Compose companion app for **SmartShare** (`minSdk 31`, Android 12+).

Consumes `../smartshare-core` via UniFFI / `cargo-ndk` (see `scripts/build-rust.sh`).

## What's Scaffolded (Phase 1)
- `MainActivity.kt` — Material 3 Compose UI (`Devices`, `Send`, `Apps [Phase 2]`, `Settings`) + `smartshare://pair?...` deep-link handling.
- `SmartShareService.kt` — Foreground Service (`connectedDevice`) keeping the local P2P session active.
- `ShareReceiverActivity.kt` — Native Android Share Sheet receiver (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`).
- `ClipboardBridge.kt` — Foreground clipboard read + Shizuku privilege check for background clipboard & Phase 2 App Streaming.
- `SmartShareCoreBridge.kt` — Clean attachment boundary for UniFFI bindings generated from `smartshare-core`.

## Prerequisites (not yet installed on this host)
- Android Studio / Android SDK (`platform-35`, build-tools, NDK)
- Gradle & `adb`
- `rustup target add aarch64-linux-android x86_64-linux-android` + `cargo install cargo-ndk`

## Phase 2 Blueprint: Chromebook-style App Streaming
- Android side automatically launches `scrcpy-server` via **Shizuku** (with wireless ADB fallback) using `--new-display`, `--start-app`, and `--flex-display`.
- Linux side decodes the hardware-encoded video/audio into native Wayland/GTK4 windows + PipeWire audio.
