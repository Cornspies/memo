<script lang="ts">
  import { tick, untrack } from "svelte";
  import { follow } from "../lib/cursor";
  import { dateTime, when } from "../lib/format";
  import { app, backend, clearFilter, errorCode, errorText, filter, go, toast } from "../lib/state.svelte";
  import type { AttachmentView, MemoDetail, MemoSummary } from "../lib/types";
  import ConflictView from "./ConflictView.svelte";
  import HistoryDialog from "./HistoryDialog.svelte";
  import Lightbox from "./Lightbox.svelte";
  import LinkDialog from "./LinkDialog.svelte";
  import Rendered from "./Rendered.svelte";
  import ShareDialog from "./ShareDialog.svelte";

  let { id: openedId, startEditing = false }: { id: string; startEditing?: boolean } = $props();
  // Capture initial memo ID because route updates before async leave cleanup finishes.
  // svelte-ignore state_referenced_locally
  const id = openedId;

  const MAX_IMAGE = 25 * 1024 * 1024;
  const SAVE_DELAY = 400;

  let memo = $state<MemoDetail | null>(null);
  let missing = $state(false);
  // svelte-ignore state_referenced_locally
  let editing = $state(startEditing);
  /** The editor's text, and the text it started from: the body last saved (or loaded). */
  let text = $state("");
  let saved = "";
  let saveTimer: ReturnType<typeof setTimeout> | undefined;
  /** The last load or save. They run one at a time: each needs the `saved` of the one before. */
  let last: Promise<void> = Promise.resolve();
  let textarea = $state<HTMLTextAreaElement | null>(null);
  let contentEl = $state<HTMLDivElement | null>(null);
  let rendered = $state<Rendered | null>(null);
  let dialog = $state<"share" | "history" | "link" | null>(null);
  let viewing = $state<AttachmentView | null>(null);
  let attaching = $state(0);
  let fileInput = $state<HTMLInputElement>();

  const writable = $derived(memo !== null && memo.writable && !memo.conflict);
  const author = $derived.by(() => {
    if (!memo?.updated_by || memo.members.length < 2) return null;
    const member = memo.members.find((m) => m.user_id === memo!.updated_by);
    return member ? (member.trust === "me" ? "you" : member.username) : null;
  });
  const owner = $derived(memo?.members.find((m) => m.user_id === memo!.owner_id)?.username ?? null);

  $effect(() => {
    void app.version;
    untrack(() => void refresh());
  });

  // Leaving the memo: save, drop images the text no longer uses, and discard it if empty.
  $effect(() => () => {
    if (editing) void finish(false);
  });

  function inTurn(task: () => Promise<void>): Promise<void> {
    const run = last.then(task);
    last = run.catch(() => undefined);
    return run;
  }

  function refresh() {
    return inTurn(async () => {
      await saveNow();
      let next: MemoDetail;
      try {
        next = await backend.memo(id);
      } catch (e) {
        if (errorCode(e) === "not_found") missing = true;
        else toast("danger", errorText(e));
        return;
      }
      // Text typed while this loaded is merged by its own save.
      if (text === saved && next.body !== saved) adopt(next.body);
      memo = next;
      missing = false;
      if (next.conflict || !next.writable) editing = false;
    });
  }

  function adopt(body: string) {
    const area = textarea;
    const start = area && follow(text, body, area.selectionStart);
    const end = area && follow(text, body, area.selectionEnd);
    text = saved = body;
    queueMicrotask(() => area?.setSelectionRange(start, end));
  }

  function changed() {
    clearTimeout(saveTimer);
    saveTimer = setTimeout(() => void save(), SAVE_DELAY);
  }

  function save(prune = false) {
    clearTimeout(saveTimer);
    return inTurn(() => saveNow(prune));
  }

  async function saveNow(prune = false) {
    if (text === saved && !prune) return;
    const body = text;
    try {
      const conflict = await backend.edit(id, saved, body, prune);
      saved = body;
      if (conflict) {
        editing = false;
        toast("warning", "This memo was edited elsewhere. Resolve the conflict first.");
      }
    } catch (e) {
      toast("danger", errorText(e));
      if (!editing) text = saved;
    }
  }

  async function finish(stay = true) {
    editing = false;
    await save(true);
    if (memo?.own && text.trim() === "" && memo.server_version === 0 && memo.attachments.length === 0) {
      await backend.remove(id).catch(() => {});
      if (stay) go("/");
      return;
    }
    if (stay) await refresh();
  }

  function startEdit(cursor?: number, clickY?: number) {
    editing = true;
    void tick().then(() => {
      if (!textarea) return;
      if (contentEl) contentEl.scrollTop = 0;
      const pos = cursor !== undefined ? Math.max(0, Math.min(cursor, text.length)) : text.length;
      if (cursor !== undefined && clickY !== undefined) {
        const rect = textarea.getBoundingClientRect();
        const viewportH = textarea.clientHeight;
        const hasScroll = textarea.scrollHeight > viewportH;
        // Collapse height via CSS classes (CSP-safe) so scrollHeight measures the true
        // wrapped Y position of `pos` even when `text.slice(0, pos)` is shorter than the viewport.
        textarea.classList.add("measuring");
        if (hasScroll) textarea.classList.add("measuring-scroll");
        textarea.value = `${text.slice(0, pos)}\u200b`;
        const cursorBottom = textarea.scrollHeight;
        textarea.value = text;
        textarea.classList.remove("measuring", "measuring-scroll");

        const lh = parseFloat(getComputedStyle(textarea).lineHeight) || 22;
        const clickOffsetY = clickY - rect.top;
        const targetY = Math.max(lh, Math.min(clickOffsetY, Math.max(lh, viewportH - lh)));
        const scrollTop = Math.max(0, Math.round(cursorBottom - lh / 2 - targetY));

        textarea.focus({ preventScroll: true });
        textarea.setSelectionRange(pos, pos);
        textarea.scrollTop = scrollTop;
        requestAnimationFrame(() => {
          if (textarea) textarea.scrollTop = scrollTop;
        });
      } else {
        textarea.focus();
        textarea.setSelectionRange(pos, pos);
      }
    });
  }

  function contentClick(event: MouseEvent) {
    if (editing || !writable || memo?.undecoded || event.target !== contentEl) return;
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    const sel = window.getSelection();
    if (sel && !sel.isCollapsed) return;
    const rect = rendered?.bounds();
    if (rect && event.clientY <= rect.bottom) {
      const clampedX = Math.max(rect.left + 1, Math.min(event.clientX, rect.right - 1));
      startEdit(rendered!.offsetAt(clampedX, event.clientY), event.clientY);
    } else {
      startEdit(text.length, event.clientY);
    }
  }

  $effect(() => {
    if (editing && textarea && document.activeElement !== textarea && startEditing) textarea.focus();
  });

  function keydown(event: KeyboardEvent) {
    if ((event.ctrlKey || event.metaKey) && event.key === "s") {
      event.preventDefault();
      void save();
    } else if (event.key === "Escape") {
      void finish();
    }
  }

  function insert(snippet: string) {
    const area = textarea;
    const start = area?.selectionStart ?? text.length;
    const end = area?.selectionEnd ?? text.length;
    const before = text.slice(0, start);
    const prefix = before && !before.endsWith("\n") ? "\n" : "";
    text = before + prefix + snippet + text.slice(end);
    const cursor = start + prefix.length + snippet.length;
    queueMicrotask(() => area?.setSelectionRange(cursor, cursor));
  }

  /** Inserts a link to `target` at the cursor, as `[title](memo:<id>)`. */
  function link(target: MemoSummary) {
    dialog = null;
    const label = (target.title || "Untitled").replace(/[\\[\]]/g, "\\$&");
    const snippet = `[${label}](memo:${target.id})`;
    const start = textarea?.selectionStart ?? text.length;
    const end = textarea?.selectionEnd ?? text.length;
    text = text.slice(0, start) + snippet + text.slice(end);
    const cursor = start + snippet.length;
    queueMicrotask(() => {
      textarea?.focus();
      textarea?.setSelectionRange(cursor, cursor);
    });
    changed();
  }

  async function attach(files: Iterable<File>) {
    for (const file of files) {
      if (!file.type.startsWith("image/")) continue;
      if (file.size > MAX_IMAGE) {
        toast("danger", `${file.name} is larger than 25 MB.`);
        continue;
      }
      attaching++;
      try {
        await save();
        const image = await backend.attachImage(id, file, null);
        insert(`![](attachment:${image.id})\n`);
        await save();
        memo = await backend.memo(id);
      } catch (e) {
        toast("danger", `${file.name}: ${errorText(e)}`);
      } finally {
        attaching--;
      }
    }
  }

  function paste(event: ClipboardEvent) {
    const files = [...(event.clipboardData?.files ?? [])].filter((f) => f.type.startsWith("image/"));
    if (files.length) {
      event.preventDefault();
      void attach(files);
    }
  }

  function drop(event: DragEvent) {
    const files = [...(event.dataTransfer?.files ?? [])];
    if (files.length) {
      event.preventDefault();
      void attach(files);
    }
  }

  async function act(action: () => Promise<unknown>) {
    try {
      await action();
    } catch (e) {
      toast("danger", errorText(e));
    }
  }

  async function remove() {
    if (!memo) return;
    const shared = memo.members.length > 1;
    const question = shared
      ? "Delete this memo for everyone?"
      : "Delete this memo? This cannot be undone.";
    if (!confirm(question)) return;
    await act(async () => {
      await save();
      await backend.remove(id);
      editing = false; // Nothing left to save.
      go("/");
    });
  }

  async function leave() {
    if (!confirm("Leave this shared memo?")) return;
    await act(async () => {
      await backend.leave(id);
      editing = false;
      go("/");
    });
  }

  async function copy() {
    await act(async () => go(`/memo/${await backend.saveAsCopy(id)}`));
  }

  function showTag(tag: string) {
    clearFilter();
    filter.tag = tag;
    go("/");
  }
</script>

{#if missing}
  <div class="center muted">
    <div>
      <p>Memo not found.</p>
      <button onclick={() => go("/")}>Back to memos</button>
    </div>
  </div>
{:else if memo}
  <div class="pane">
    <header class="toolbar">
      <button class="ghost back" aria-label="Back" onclick={() => go("/")}>←</button>
      {#if editing}
        <button class="primary" onclick={() => finish()}>Done</button>
        <button onclick={() => fileInput?.click()} disabled={attaching > 0}>
          {attaching ? "Adding image…" : "Add image"}
        </button>
        <button onclick={() => (dialog = "link")}>Link memo</button>
      {:else if writable}
        <button class="primary" onclick={() => startEdit()}>Edit</button>
      {/if}
      <span class="spacer"></span>
      {#if !editing}
        <button
          class="ghost"
          onclick={() => act(() => backend.setState(id, !memo!.pinned, memo!.archived))}
          title={memo.pinned ? "Unpin" : "Pin to the top"}>{memo.pinned ? "Unpin" : "Pin"}</button
        >
        <button
          class="ghost"
          onclick={() => act(() => backend.setState(id, false, !memo!.archived))}
          title={memo.archived ? "Move back to memos" : "Move to the archive"}
          >{memo.archived ? "Unarchive" : "Archive"}</button
        >
      {/if}
      <button class="ghost" onclick={() => (dialog = "share")}>{memo.own ? "Share" : "Members"}</button>
      <button class="ghost" onclick={() => (dialog = "history")} disabled={memo.server_version === 0}>
        History
      </button>
      {#if memo.own}
        <button class="ghost danger" onclick={remove}>Delete</button>
      {:else}
        <button class="ghost danger" onclick={leave}>Leave</button>
      {/if}
    </header>

    <!-- svelte-ignore a11y_click_events_have_key_events -->
    <!-- svelte-ignore a11y_no_static_element_interactions -->
    <div class="content" bind:this={contentEl} onclick={contentClick}>
      {#if memo.undecoded === "missing_key"}
        <p class="notice warning">Waiting for memo key. Try syncing again.</p>
      {:else if memo.undecoded === "undecryptable"}
        <p class="notice danger">Cannot decrypt this memo.</p>
      {:else if memo.undecoded === "newer_format"}
        <p class="notice warning">Saved by a newer version of memo. Read-only here.</p>
      {/if}
      {#if memo.push_error === "forbidden"}
        <div class="notice danger row">
          <span class="spacer">You no longer have edit access. Save your changes as a new memo.</span>
          <button onclick={copy}>Save as a new memo</button>
        </div>
      {:else if memo.push_error === "older_key"}
        <div class="notice warning row">
          <span class="spacer">
            Server lost this memo's newest key. Changes are saved locally until {memo.own
              ? "the next sync"
              : "its owner syncs"}.
          </span>
          {#if !memo.own}<button onclick={copy}>Save as a new memo</button>{/if}
        </div>
      {:else if memo.push_error === "quota_exceeded"}
        <p class="notice danger">Storage quota full. Changes are saved locally only.</p>
      {:else if memo.push_error === "invalid"}
        <p class="notice danger">Server rejected this change. Edit the memo to retry.</p>
      {/if}

      {#if memo.conflict && memo.conflict_with}
        <ConflictView {memo} />
      {:else if editing}
        <textarea
          class="editor"
          bind:this={textarea}
          bind:value={text}
          oninput={changed}
          onkeydown={keydown}
          onpaste={paste}
          ondrop={drop}
          ondragover={(e) => e.preventDefault()}
          placeholder="Markdown, #tags, - [ ] tasks"
          spellcheck="true"
        ></textarea>
      {:else}
        {#if memo.body.trim()}
          <Rendered
            bind:this={rendered}
            memoId={id}
            body={memo.body}
            attachments={memo.attachments}
            writable={writable && !memo.undecoded}
            ontask={(offset) => act(() => backend.toggleTask(id, offset))}
            ontag={showTag}
            onimage={(a) => (viewing = a)}
            onedit={(offset, clientY) => startEdit(offset, clientY)}
          />
        {:else if !memo.undecoded}
          <!-- svelte-ignore a11y_click_events_have_key_events -->
          <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
          <p class={["muted", { "editable-empty": writable }]} onclick={() => writable && startEdit(0)}>Empty memo.</p>
        {/if}
      {/if}
      {#if memo.linked_from.length && !editing}
        <nav class="backlinks small-text" aria-label="Linked from">
          <span class="muted">Linked from</span>
          {#each memo.linked_from as from (from.id)}
            <button class="ghost small" onclick={() => go(`/memo/${from.id}`)}>{from.title || "Untitled"}</button>
          {/each}
        </nav>
      {/if}
    </div>

    <footer class="small-text muted">
      {#if memo.server_version === 0}
        Not synced yet
      {:else}
        <span title={dateTime(memo.updated_at)}>Changed {when(memo.updated_at)}{author ? ` by ${author}` : ""}</span>
      {/if}
      {#if !memo.own && owner}· Shared by {owner}{/if}
      {#if !memo.writable && !memo.own}· Read-only{/if}
      {#if memo.tags.length}·
        {#each memo.tags as tag}<button class="ghost small tag" onclick={() => showTag(tag)}>#{tag}</button>{/each}
      {/if}
    </footer>
  </div>

  <input
    type="file"
    accept="image/jpeg,image/png,image/webp,image/gif"
    multiple
    hidden
    bind:this={fileInput}
    onchange={(e) => {
      const input = e.currentTarget;
      void attach([...(input.files ?? [])]).then(() => (input.value = ""));
    }}
  />

  {#if dialog === "share"}
    <ShareDialog {memo} onclose={() => (dialog = null)} />
  {:else if dialog === "history"}
    <HistoryDialog {memo} onclose={() => (dialog = null)} />
  {:else if dialog === "link"}
    <LinkDialog exclude={id} onpick={link} onclose={() => (dialog = null)} />
  {/if}
  {#if viewing}
    <Lightbox memoId={id} attachment={viewing} onclose={() => (viewing = null)} />
  {/if}
{:else}
  <div class="center muted">Loading…</div>
{/if}

<style>
  .pane {
    display: flex;
    flex-direction: column;
    height: 100%;
  }
  .toolbar {
    display: flex;
    align-items: center;
    gap: 4px;
    padding: 10px 14px;
    border-bottom: 1px solid var(--border);
    flex-wrap: wrap;
  }
  .back {
    display: none;
  }
  .content {
    flex: 1;
    overflow-y: auto;
    padding: 24px clamp(16px, 4vw, 48px);
    display: flex;
    flex-direction: column;
    min-height: 0;
  }
  .content > :global(.markdown) {
    max-width: 760px;
  }
  .editable-empty {
    cursor: text;
  }
  .editor {
    flex: 1;
    min-height: 0;
    resize: none;
    border: none;
    padding: 0;
    background: transparent;
    font-family: var(--mono);
    font-size: 14px;
    line-height: 1.6;
    max-width: 760px;
  }
  .editor:global(.measuring) {
    flex: none;
    height: 0;
    min-height: 0;
    overflow-y: hidden;
  }
  .editor:global(.measuring-scroll) {
    overflow-y: scroll;
  }
  .editor:focus-visible {
    outline: none;
  }
  .backlinks {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 4px;
    max-width: 760px;
    margin-top: 32px;
    padding-top: 10px;
    border-top: 1px solid var(--border);
  }
  .backlinks button {
    color: var(--accent);
  }
  footer {
    padding: 8px 18px;
    border-top: 1px solid var(--border);
    display: flex;
    gap: 6px;
    flex-wrap: wrap;
    align-items: center;
  }
  .tag {
    color: var(--accent);
    padding: 0 4px;
  }
  @media (max-width: 700px) {
    .back {
      display: block;
    }
  }
</style>
