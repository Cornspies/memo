# memo web app

Svelte 5 + TypeScript browser client, built with Vite and embedded into `memo-server` (and reused by `desktop/` via `src/lib/native.ts`). In the browser it is online-only (`docs/sync.md`), keeping memos in memory and warning before tab close when changes are unsynced.

`memo-core` runs as WebAssembly (`crates/wasm`) inside a Web Worker, keeping Argon2 and decryption off the main thread and holding keys in worker memory. Reloading keeps the session cookie and prompts for the password to re-derive keys and replace the existing device.

## Toolchain

- Rust with the `wasm32-unknown-unknown` target: `rustup target add wasm32-unknown-unknown`
- `wasm-bindgen-cli` matching the exact version pinned in `crates/wasm/Cargo.toml`:
  `cargo install wasm-bindgen-cli --version 0.2.130 --locked`
- [Bun](https://bun.sh) (uses `bunfig.toml` exact pinning and a 14-day minimum package age)

## Commands

```sh
bun install
bun run build        # WASM (build-wasm.sh) + Vite -> dist/, embedded by memo-server
bun run check        # svelte-check
bun run wasm         # rebuild src/wasm/ after Rust changes
bun run dev          # Vite on http://localhost:5173, proxying /api to 127.0.0.1:8080
bun run e2e          # end-to-end test in headless Firefox
bun run e2e:desktop  # end-to-end test against memo-desktop --serve (desktop/README.md)
```

For `bun run dev`, configure `memo-server` with `public_url = "http://localhost:5173"` so cookie-authenticated writes pass the `Origin` check.

## End-to-end test

`e2e/run.ts` runs against `../target/release/memo-server` in headless Firefox over WebDriver BiDi (`e2e/bidi.ts`), covering registration, editing, images, unlock after reload, sharing, conflicts, recovery, revision history, revocation, archiving, export, password changes, and mobile layout. Requires `firefox` on `PATH`:

```sh
bun run build && cargo build --release -p memo-server && bun run e2e
```

Environment options: `MEMO_SERVER` overrides the server binary, `E2E_SHOTS=<dir>` saves screenshots, and `E2E_KEEP=1` preserves the temporary directory.

## Layout

```
src/lib/types.ts        Backend interface and read models (mirrors memo_core::sync::view)
src/lib/backend.ts      Browser Backend forwarding calls to the worker
src/lib/worker.ts       Web Worker: WASM client, HTTP, sync scheduling, account flows
src/lib/native.ts       Desktop Backend: Tauri IPC to memo-core
src/lib/images.ts       Image validation, rotation, downscaling, thumbnails
src/lib/exported.ts     Exported Markdown file names and memo links
src/lib/state.svelte.ts Session, sync status, notifications, routing
src/components/         UI components
e2e/                    End-to-end tests
```

## Content Security Policy

The server sends `script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; img-src 'self' blob:`. Avoid inline scripts, `style="…"` attributes (use classes or Svelte's `style:` directive), Svelte transitions (which inject `<style>` elements), and `data:` URLs. Rendered memo HTML comes from `memo_core::render`, which escapes raw HTML.

Downloaded image blobs are cached in the worker up to 128 MiB with LRU eviction (`crates/wasm`).
