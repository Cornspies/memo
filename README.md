# memo

Self-hosted, end-to-end encrypted notes with offline sync and sharing between users.
Clients: web (Svelte), desktop for Linux and Windows (Tauri), Android and iOS (Compose Multiplatform). Server: Rust (axum + SQLite).

See [docs/README.md](docs/README.md) for the specification.

```
crates/core     shared Rust: types, crypto, merge, sync engine
crates/server   memo-server
crates/sqlite   SQLite local store for native clients
crates/wasm     WASM bindings for the browser
crates/native   shared native bridge (Android, iOS, and desktop)
crates/android  JNI bridge for Android
crates/ios      C-ABI bridge for iOS
web/            Svelte frontend (browser + Tauri)
desktop/        Tauri app
android/        Android app and shared Compose Multiplatform module
ios/            iOS Xcode wrapper
docs/           specification
```

## Build

```sh
(cd web && bun install && bun run build)   # optional: embeds the web app into memo-server
cargo build --release -p memo-server
```

Toolchain and development instructions: [web/README.md](web/README.md), [android/README.md](android/README.md), [ios/README.md](ios/README.md), [desktop/README.md](desktop/README.md).
