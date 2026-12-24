# memo for Android

Offline-first Android client using Compose Multiplatform for the UI and `memo-core` (`crates/android` over `crates/native`) with SQLite (`crates/sqlite`) for local storage and sync (`docs/sync.md`).

- **Kotlin-Rust bridge:** single JNI function `Native.call(request, data)` taking a JSON request (UTF-8 bytes) and optional binary payload, returning an encoded reply (`crates/native/src/lib.rs`).
- **Keys:** device token, account key, and private key are stored in a file encrypted with an Android Keystore key (`AccountFile.kt`). Signing out or revoking the device deletes local data.
- **HTTP:** `HttpURLConnection` with bearer token auth (`Http.kt`).
- **Sync:** runs on startup, foreground, 2 s after edits, every 5 min in the foreground, on network recovery, and hourly in the background via WorkManager.
- **Rendering:** memo bodies render natively from `memo_core::render::to_blocks` rather than a WebView. A lazy list lays out only what is on the screen, so long memos open as fast as short ones.
- **Images:** `memo-core` validates types and strips metadata; Android applies EXIF rotation, downscales to 2560 px (configurable, on by default), converts HEIC to JPEG, and generates WebP thumbnails (`Images.kt`).

## Toolchain

- JDK 17 or newer, Android SDK with platform 37.2 (`ANDROID_HOME`, default `~/Android/Sdk`).
- NDK **30.0.16248370** (r30), matching `build-rust.sh` and `app/build.gradle.kts`.
- Rust targets: `rustup target add aarch64-linux-android x86_64-linux-android`.

Gradle uses the wrapper (9.9.4, checksum-pinned). Each build runs `build-rust.sh` to compile `libmemo.so` for `arm64-v8a` and `x86_64` with 16 KB page alignment.

```sh
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds allow cleartext HTTP so the emulator can reach a local `memo-server` at `http://10.0.2.2:8080`. Release builds require HTTPS.

## Release build

Generate a signing keystore once outside the repository:

```sh
keytool -genkeypair -keystore ~/memo-release.jks -alias memo -keyalg RSA -keysize 4096 -validity 10000
```

`assembleRelease` signs the APK when these environment variables are set (otherwise the APK is unsigned and cannot be installed):

```sh
export MEMO_KEYSTORE=$HOME/memo-release.jks MEMO_KEY_ALIAS=memo
export MEMO_KEYSTORE_PASSWORD=… MEMO_KEY_PASSWORD=…
./gradlew assembleRelease               # app/build/outputs/apk/release/app-release.apk
```

CI (`.github/workflows/release.yml`) uses the repository secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_STORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.

## Dependencies

Exact versions are set in `gradle/libs.versions.toml`, and all resolved artifacts are pinned in `gradle.lockfile`s. After changing a version:

```sh
./gradlew buildEnvironment dependencies :shared:dependencies :app:dependencies --write-locks
```

## Layout

```
shared/         Compose Multiplatform UI, shared NativeBackend, and iosMain platform layer
app/            AndroidHost (Keystore, HTTP, images, WorkManager), MainActivity
build-rust.sh   builds libmemo.so into app/src/main/jniLibs
```
