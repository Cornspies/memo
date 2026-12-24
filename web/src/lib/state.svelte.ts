// App state: session, sync status, toasts, list filter, and route.

import { webBackend } from "./backend";
import { nativeBackend, nativeTransport } from "./native";
import { nextDay } from "./format";
import type { Backend, Has, MemoFilter, SavedFilter, Session, SyncEvent, SyncStatus } from "./types";
import { BackendError } from "./types";

const transport = nativeTransport();
export const backend: Backend = transport ? nativeBackend(transport) : webBackend();

export interface Toast {
  id: number;
  kind: "info" | "warning" | "danger";
  text: string;
  memoId?: string;
}

export const app = $state({
  session: null as Session | null,
  sync: { syncing: false, last: null, error: null, unsynced: false } as SyncStatus,
  /** Bumped whenever data may have changed; views reload on it. */
  version: 0,
  toasts: [] as Toast[],
});

export const filter = $state({
  query: "",
  tag: null as string | null,
  archived: false,
  has: [] as Has[],
  /** Day picked in the calendar (local midnight, Unix ms). */
  day: null as number | null,
});

export const QUICK_FILTERS: [Has, string][] = [
  ["open_tasks", "Open tasks"],
  ["tasks", "Tasks"],
  ["links", "Links"],
  ["images", "Images"],
  ["code", "Code"],
];

export function listFilter(): MemoFilter {
  return {
    query: filter.query,
    tag: filter.tag,
    archived: filter.archived,
    has: [...filter.has],
    created_from: filter.day,
    created_before: filter.day === null ? null : nextDay(filter.day),
  };
}

/** Resets filter state, preserving the search query. */
export function clearFilter(archived = false) {
  filter.archived = archived;
  filter.tag = null;
  filter.has = [];
  filter.day = null;
}

export function applySaved(saved: SavedFilter) {
  clearFilter();
  filter.query = saved.query;
  filter.tag = saved.tag;
  filter.has = [...saved.has];
}

export function isSaved(saved: SavedFilter): boolean {
  return (
    !filter.archived &&
    filter.day === null &&
    filter.query.trim() === saved.query.trim() &&
    filter.tag === saved.tag &&
    filter.has.length === saved.has.length &&
    saved.has.every((h) => filter.has.includes(h))
  );
}

/** Routes: `#/memo/<id>`, `#/settings`, or the list. */
export const route = $state({ memo: null as string | null, settings: false });

function parseRoute() {
  const hash = location.hash.slice(1);
  route.memo = /^\/memo\/([0-9a-f-]{36})$/.exec(hash)?.[1] ?? null;
  route.settings = hash === "/settings";
}
parseRoute();
window.addEventListener("hashchange", parseRoute);

export function go(path: string) {
  location.hash = path;
}

let toastId = 0;

export function toast(kind: Toast["kind"], text: string, memoId?: string) {
  const id = toastId++;
  app.toasts.push({ id, kind, text, memoId });
  if (kind === "info") setTimeout(() => dismiss(id), 6000);
}

export function dismiss(id: number) {
  const index = app.toasts.findIndex((t) => t.id === id);
  if (index >= 0) app.toasts.splice(index, 1);
}

function describe(event: SyncEvent): [Toast["kind"], string, string?] | null {
  switch (event.type) {
    case "reset":
      return ["info", "Full resync completed."];
    case "conflict":
      return ["warning", "Conflicting edits on a memo.", event.memo_id];
    case "restored_copy":
      return [
        "warning",
        event.reason === "deleted"
          ? "A memo you edited was deleted elsewhere; your edit was saved as a new memo."
          : "Access to an edited memo was revoked; your edit was saved as a private copy.",
        event.copy,
      ];
    case "delete_rejected":
      return ["info", "Memo was not deleted because it changed elsewhere.", event.memo_id];
    case "push_rejected":
      return [
        "danger",
        event.reason === "quota_exceeded"
          ? "Storage quota full. Some changes remain local."
          : event.reason === "forbidden"
            ? "Edit access lost. Save your local changes as a copy."
            : "Server rejected a change.",
        event.memo_id,
      ];
    case "server_lost_data":
      return ["info", "Server had older data for a memo; local copy was re-uploaded.", event.memo_id];
    case "older_key":
      return ["warning", "Server lost a shared memo's newest key. Its owner has to sync first.", event.memo_id];
    case "cannot_decrypt":
      return ["danger", "Cannot decrypt a memo.", event.memo_id];
    case "newer_format":
      return ["warning", "Memo requires a newer app version to edit.", event.memo_id];
    case "key_rejected":
      return ["danger", "Shared memo key failed verification.", event.memo_id];
    case "key_changed":
      return ["danger", "A contact's key changed on the server. Verify before sharing."];
    case "pin_conflict":
      return ["danger", "Conflicting keys pinned for a contact across devices."];
    case "vault_newer_format":
      return ["warning", "Contact list requires a newer app version."];
    case "vault_undecryptable":
      return ["danger", "Cannot decrypt contact list."];
    case "rollback":
      return null;
  }
}

backend.on((event) => {
  switch (event.type) {
    case "session":
      app.session = event.session;
      break;
    case "sync":
      app.sync = event.status;
      break;
    case "changed":
      app.version++;
      break;
    case "events":
      for (const e of event.events) {
        const described = describe(e);
        if (described) toast(...described);
      }
      break;
  }
});

document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible") backend.poke();
});
window.addEventListener("focus", () => backend.poke());
window.addEventListener("beforeunload", (event) => {
  if (app.sync.unsynced && !backend.native) event.preventDefault();
});

const MESSAGES: Record<string, string> = {
  network: "Cannot reach the server.",
  bad_url: "Invalid server address.",
  bad_server: "Invalid server address.",
  invalid_credentials: "Wrong username or password.",
  invite_invalid: "Invalid or expired invite code.",
  rate_limited: "Too many attempts. Try again later.",
  recovery_key_invalid: "Invalid recovery key. Check for typos.",
  key_changed: "This user's key changed. Verify their fingerprint before sharing.",
  not_pinned: "Contact key not synced yet. Sync and try again.",
  unknown_member: "Server lists an unconfirmed member. Remove them first.",
  read_only: "This memo is read-only.",
  in_conflict: "Resolve the conflict first.",
  not_owner: "Only the owner can do this.",
  quota_exceeded: "Storage quota full.",
  too_large: "File is too large.",
  malformed: "Unsupported image format (use JPEG, PNG, WebP, or GIF).",
  bad_image: "Unsupported image format (use JPEG, PNG, WebP, or GIF).",
  decrypt: "Decryption failed.",
  kdf_params: "Server sent invalid key derivation parameters.",
};

export function errorText(error: unknown, overrides: Record<string, string> = {}): string {
  if (error instanceof BackendError) return overrides[error.code] ?? MESSAGES[error.code] ?? error.message;
  return error instanceof Error ? error.message : String(error);
}

export function errorCode(error: unknown): string | null {
  return error instanceof BackendError ? error.code : null;
}

export async function loadSession() {
  try {
    app.session = await backend.session();
  } catch {
    app.session = { state: "offline" };
  }
}
