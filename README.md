# DeskBridge — Android ↔ Windows Bidirectional Device Bridge

Local-first, zero-cloud bidirectional device bridge combining a **Rust + Tauri v2 + native `wgpu`** desktop suite with a **2-plane Android architecture** (Kotlin Companion App + ADB `app_process` Shell Agent).

## Architecture Overview

- **`proto/bridge.proto`**: Shared Protobuf contract for pairing, control, clipboard, files, notifications, and biometric authorization.
- **`desktop/crates/bridge-protocol`**: Binary 16-byte envelope framing, compact 24-byte HID/sensor packets, Protobuf (`prost`) codecs, and P-256 ECDH + HKDF-SHA256 + AES-256-GCM session cryptography.
- **`desktop/crates/bridge-transport`**: Unified transport abstraction over USB (ADB tunnels) and Wi-Fi (mDNS discovery + TLS 1.3 TCP + AEAD UDP datagrams).
- **`desktop/crates/bridge-mirror`**: Hardware decode pipeline hooks, native `wgpu` YUV→RGB viewport architecture, and gaming keymapper profiles.
- **`desktop/crates/bridge-daemon`**: Orchestrator connecting transports, device state, and desktop adapters.
- **`desktop/tauri-app`**: Tauri v2 + React/TypeScript Control Hub (separate from the native `wgpu` viewport to eliminate IPC video bottlenecks).
- **`android/core-protocol`**: Pure Kotlin JVM protocol, crypto, and framing library (100% testable today on JDK 21 without Android Studio or a phone).
- **`android/app`**: Jetpack Compose Kotlin Companion App (`Camera2`, `AudioRecord`, Touchpad UI, `SensorManager`, `BiometricPrompt`, `NotificationListenerService`, File sharing).

## Current Toolchain Prerequisites (Windows 10/11)

1. **Java JDK 21** — Runs Gradle `8.11.1` and builds `android/core-protocol` today.
2. **Rust (`x86_64-pc-windows-msvc`) + Visual Studio Build Tools 2022 ("Desktop development with C++")** — Required to build `desktop/tauri-app` and Windows native COM/Win32 integrations (`x86_64-pc-windows-gnu` can build and test the core workspace crates today).
3. **Android Command-Line Tools (`cmdline-tools`)** — Needed only when compiling `android/app` into an APK (`platforms;android-35`, `build-tools;35.0.0`, `platform-tools`). No Android Studio IDE required.

## Quick Verification Commands

```powershell
# 1. Build & test Rust core workspace
cargo test --workspace

# 2. Build & typecheck Tauri React frontend
npm.cmd --prefix desktop/tauri-app run build

# 3. Build & test pure-Kotlin protocol module (JDK 21 only)
.\android\gradlew.bat -p android :core-protocol:test
```
