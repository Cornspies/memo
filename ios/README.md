# memo for iOS

Offline-first iOS client sharing the Compose Multiplatform UI and `NativeBackend` (`android/shared`) with `memo-core` (`crates/ios` over `crates/native`) and SQLite (`crates/sqlite`).

- **Kotlin-Rust bridge:** C-ABI static library (`crates/ios`, `memo_call` / `memo_free`) bound to Kotlin/Native via `cinterop` (`android/shared/src/nativeInterop/cinterop/memo.def`).
- **Keys:** device token, account key, and private key are stored in the iOS Keychain (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, excluded from iCloud Keychain). The Keychain outlives the app: an account whose database is gone is removed at start. The SQLite database in `Application Support/memo/db` is excluded from iCloud backups.
- **HTTP:** `NSURLSession` with redirects disabled and bearer token auth (`IosHttp.kt`). Local HTTP networking is allowed for self-hosted testing; public servers require HTTPS.
- **Sync:** runs on startup, foreground, 2 s after edits, every 5 min in the foreground, on network recovery (`NWPathMonitor`), and in the background via `BGAppRefreshTask` (`memo.app.sync`).
- **Images:** `memo-core` validates types and strips metadata; UIKit applies EXIF rotation, downscales to 2560 px (configurable, on by default), converts HEIC to JPEG, and generates JPEG thumbnails (`IosImages.kt`).

## Toolchain (macOS)

- Xcode 16 or newer (iOS 16+ deployment target).
- JDK 17 or newer (e.g. `brew install openjdk@21`, linked so `/usr/libexec/java_home` finds it).
- Rust with iOS targets:
  ```sh
  rustup target add aarch64-apple-ios aarch64-apple-ios-sim
  ```

## Build and run

1. Open `ios/Memo.xcodeproj` in Xcode.
2. In **Signing & Capabilities**, pick your Apple ID team and (if needed for a physical device) set a unique **Bundle Identifier** (default `app.memo.ios`).
3. Choose an iOS Simulator or connected iPhone and press **Run** (`⌘R`).

Xcode's **Build Rust & Compose Multiplatform** run-script phase runs `ios/build-ios-deps.sh`, which compiles `libmemo_ios.a` for the active SDK/architecture and builds `MemoUI.framework` via `android/gradlew :shared:embedAndSignAppleFrameworkForXcode`.

To build the Rust static libraries manually from the command line:

```sh
./ios/build-rust.sh
```

## Layout

```
crates/ios/     C-ABI staticlib (`memo_call` / `memo_free`) over `crates/native`
android/shared/ Compose Multiplatform UI, shared `NativeBackend`, and `iosMain` platform layer
ios/Memo/       SwiftUI host app (`MemoApp.swift`), `Info.plist`, and app icon
ios/Memo.xcodeproj  Xcode project wired to `build-ios-deps.sh`
```
