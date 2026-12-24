# Specification

memo is a self-hosted, end-to-end encrypted note-taking app. Notes ("memos") are Markdown with image attachments, sync across devices, work offline, and can be shared with users on the same server.

| Document | Contents |
|---|---|
| [threat-model.md](threat-model.md) | Security guarantees, visible metadata, and limitations |
| [crypto.md](crypto.md) | Key hierarchy, primitives, encodings, account and sharing flows |
| [sync.md](sync.md) | Offline-first sync protocol, conflict handling, client state machine |
| [api.md](api.md) | HTTP API reference (`/api/v1`) |
| [server.md](server.md) | Database schema, storage layout, limits, configuration, admin CLI |

## Components

```
crates/core     Rust library: types, crypto, merge, sync engine
crates/server   Rust server (axum + SQLite): API, auth, encrypted blob storage
crates/wasm     WASM bindings for the browser (in-memory store)
web/            Svelte + TypeScript frontend (browser and desktop)
desktop/        Tauri desktop client using crates/native and crates/sqlite
android/        Compose Multiplatform Android client using crates/android and crates/sqlite
ios/            The same client for iOS, using crates/ios and crates/sqlite
```

Cryptography, payload formats, and three-way merging are implemented in `crates/core`.

## Glossary

| Term | Meaning |
|---|---|
| memo | Encrypted Markdown note with attachment references |
| owner | User who created a memo (only the owner can share, revoke, or delete it) |
| member | User with `read` or `write` access to a memo (including the owner) |
| memo key | Random symmetric key per memo, rotated on member removal (`key_version`) |
| account key | Random symmetric key per user protecting their private key and vault |
| vault | Encrypted per-user document holding pinned contact keys, shares, and settings |
| device | Logged-in client instance with a revocable bearer token or session cookie |
| cursor | Position in the per-user change log used for incremental sync |
