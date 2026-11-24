# memo for Linux and Windows

Offline-first desktop client built with Tauri (WebKitGTK on Linux, WebView2 on Windows) rendering the web UI (`web/`). Cryptography, SQLite storage (`crates/native`, `crates/sqlite`), HTTP, and keyring access run on the Rust side (`docs/sync.md`).

- **Frontend-Rust IPC:** single Tauri command `call`, passing the call name in the `memo-call` header and raw bytes in both directions (`src/calls.rs`). `NativeBackend` (`web/src/lib/native.ts`) implements the shared `Backend` interface.
- **Keys:** device token, account key, and private key are stored in the Secret Service (GNOME Keyring, KWallet) on Linux (`service = memo`, `user = account`) or Windows Credential Manager (`account.memo`). If no keyring service is available, keys stay in memory only and unlock requires the password on each start. Keys and tokens stay on the Rust side and are not exposed to the webview.
- **Lock / Sign out:** Lock removes local keys and logs out the device while keeping the local database; unlocking requires signing in online. Sign out or remote device revocation deletes the local database (`docs/crypto.md`).
- **HTTP:** `ureq` with rustls and system certificates. Requests go through Rust, which attaches the device token and restricts requests to the signed-in server.
- **Sync:** runs on startup, window focus, 2 s after edits, every 5 min, and on network recovery.
- **Links and exports:** `http`/`https`/`mailto` links in memos open via the system handler (`xdg-open` on Linux, default handler on Windows). Exports save to the Downloads folder.

Data directory is `~/.local/share/memo.desktop/` (mode `0700`) on Linux and `%LOCALAPPDATA%\memo.desktop\` on Windows, containing `account.json` (server, username, user id) and `db/<user id>.db`.

## Build

On Linux, install WebKitGTK 4.1 development headers (`webkit2gtk-4.1` on Arch, `libwebkit2gtk-4.1-dev` on Debian/Ubuntu) and the web toolchain (`web/README.md`). Build `web/dist` before compiling since it is embedded at compile time:

```sh
(cd web && bun run build)
cargo build --release -p memo-desktop   # target/release/memo-desktop
```

On Windows, MSVC build tools are required instead of WebKitGTK, along with `web/dist` built via Git Bash or copied from Linux. The output is a standalone `target\release\memo-desktop.exe`.

## Test

Debug builds support `--serve <port> <data dir> <web dist>`, serving the web UI and handling IPC over HTTP with secrets stored in a local file instead of the keyring. The end-to-end test runs this mode in headless Firefox against a local `memo-server`:

```sh
(cd web && bun run build) && cargo build -p memo-desktop && cargo build --release -p memo-server
(cd web && bun run e2e:desktop)
```

The end-to-end test runs on Linux and does not cover the Tauri window or OS keyring.
