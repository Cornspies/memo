<script lang="ts">
  import { tick } from "svelte";
  import { loadAttachment } from "../lib/attachments";
  import { backend, go } from "../lib/state.svelte";
  import type { AttachmentView } from "../lib/types";

  let {
    memoId,
    body,
    attachments,
    writable = false,
    ontask,
    ontag,
    onimage,
    onedit,
  }: {
    memoId: string;
    body: string;
    attachments: AttachmentView[];
    writable?: boolean;
    ontask?: (offset: number) => void;
    ontag?: (tag: string) => void;
    onimage?: (attachment: AttachmentView) => void;
    onedit?: (offset: number, clientY: number) => void;
  } = $props();

  let html = $state("");
  let container: HTMLDivElement;

  $effect(() => {
    const source = body;
    backend.render(source).then((rendered) => {
      if (source === body) html = rendered;
    });
  });

  $effect(() => {
    void html;
    void attachments;
    void writable;
    tick().then(hydrate);
  });

  /** Fills in what the renderer leaves to the client: image sources and task boxes. */
  function hydrate() {
    for (const img of container.querySelectorAll<HTMLImageElement>("img[data-attachment]")) {
      const attachment = attachments.find((a) => a.id === img.dataset.attachment);
      if (!attachment) {
        img.alt = img.alt || "Missing image";
        continue;
      }
      const shown = attachment.thumb ?? attachment;
      img.width = shown.width;
      img.height = shown.height;
      const kind = attachment.thumb ? "thumbnail" : "original";
      if (!(kind === "thumbnail" ? attachment.thumb_available : attachment.available)) {
        img.alt = "Uploading…";
        continue;
      }
      loadAttachment(memoId, attachment, kind).then(
        (loaded) => {
          if (!loaded) img.alt = "Uploading…";
          else if (loaded.renderable) img.src = loaded.url;
          else img.alt = "Invalid image. Click to download.";
        },
        () => (img.alt = "Image unavailable"),
      );
    }
    for (const box of container.querySelectorAll<HTMLInputElement>("input[data-task]")) {
      box.disabled = !writable || !ontask;
    }
  }

  function parseRange(el: HTMLElement | null | undefined): [number, number] | null {
    const raw = el?.dataset.r;
    if (!raw) return null;
    const sep = raw.indexOf(":");
    if (sep < 0) return null;
    const from = Number(raw.slice(0, sep));
    const to = Number(raw.slice(sep + 1));
    return Number.isFinite(from) && Number.isFinite(to) ? [from, to] : null;
  }

  function caretAtPoint(x: number, y: number): { node: Node; offset: number } | null {
    const doc = document as Document & {
      caretPositionFromPoint?: (x: number, y: number) => { offsetNode: Node; offset: number } | null;
      caretRangeFromPoint?: (x: number, y: number) => Range | null;
    };
    if (doc.caretPositionFromPoint) {
      const pos = doc.caretPositionFromPoint(x, y);
      if (pos) return { node: pos.offsetNode, offset: pos.offset };
    }
    if (doc.caretRangeFromPoint) {
      const range = doc.caretRangeFromPoint(x, y);
      if (range) return { node: range.startContainer, offset: range.startOffset };
    }
    return null;
  }

  function offsetFromCode(pre: HTMLElement, caret: { node: Node; offset: number } | null): number | null {
    const lines = pre.dataset.lines ? pre.dataset.lines.split(",").filter(Boolean).map(Number) : [];
    const codeEl = pre.querySelector("code") ?? pre;
    if (lines.length > 0 && caret && codeEl.contains(caret.node)) {
      const range = document.createRange();
      range.setStart(codeEl, 0);
      range.setEnd(caret.node, caret.offset);
      const rawLines = range.toString().split("\n");
      if (rawLines.length > lines.length) {
        const last = lines.length - 1;
        const codeText = codeEl.textContent?.replace(/\n$/, "") ?? "";
        const lastLine = codeText.split("\n")[last] ?? "";
        return lines[last] + lastLine.length;
      }
      const lineIdx = rawLines.length - 1;
      return lines[lineIdx] + rawLines[lineIdx].length;
    }
    return null;
  }

  function offsetFromCaret(caret: { node: Node; offset: number } | null, clientX: number): number | null {
    if (!caret || !container.contains(caret.node) || caret.node.nodeType !== Node.TEXT_NODE) return null;
    const parent = caret.node.parentElement;
    const pre = parent?.closest<HTMLElement>("pre[data-lines]");
    if (pre && container.contains(pre)) {
      return offsetFromCode(pre, caret);
    }
    const owner = parent?.closest<HTMLElement>("[data-r]");
    if (!owner || !container.contains(owner)) return null;
    const r = parseRange(owner);
    if (!r) return null;
    const [from, to] = r;
    if (owner.tagName === "A") {
      const rect = owner.getBoundingClientRect();
      return clientX < (rect.left + rect.right) / 2 ? from : to;
    }
    const len = caret.node.textContent?.length ?? 0;
    if (owner === parent && (owner.tagName === "SPAN" || owner.tagName === "CODE")) {
      if (to - from === len) return from + caret.offset;
      if (len === 0) return from;
      return from + Math.round((caret.offset / len) * (to - from));
    }
    const rect = owner.getBoundingClientRect();
    return clientX < rect.left ? from : to;
  }

  export function offsetAt(clientX: number, clientY: number, targetEl: HTMLElement | null = null): number {
    const caret = caretAtPoint(clientX, clientY);
    const caretEl = caret
      ? caret.node.nodeType === Node.ELEMENT_NODE
        ? (caret.node as HTMLElement)
        : caret.node.parentElement
      : null;

    const pre = (caretEl && container.contains(caretEl) ? caretEl : targetEl)?.closest<HTMLElement>("pre[data-lines]");
    if (pre && container.contains(pre)) {
      const direct = offsetFromCode(pre, caret);
      if (direct !== null) return direct;
      const codeEl = pre.querySelector<HTMLElement>("code") ?? pre;
      const cr = codeEl.getBoundingClientRect();
      if (cr.width > 0 && cr.height > 0) {
        const clampedX = Math.max(cr.left + 1, Math.min(clientX, cr.right - 1));
        const clampedY = Math.max(cr.top + 1, Math.min(clientY, cr.bottom - 1));
        const retried = offsetFromCode(pre, caretAtPoint(clampedX, clampedY));
        if (retried !== null) return retried;
      }
      const r = parseRange(pre);
      if (r) {
        const pr = pre.getBoundingClientRect();
        return clientY < (pr.top + pr.bottom) / 2 ? r[0] : r[1];
      }
      return body.length;
    }

    const fromText = offsetFromCaret(caret, clientX);
    if (fromText !== null) return fromText;

    const scope = targetEl?.closest<HTMLElement>("td, th, [data-r]") ?? null;
    const searchRoot = scope && container.contains(scope) ? scope : container;
    const inlineLeaves = [...searchRoot.querySelectorAll<HTMLElement>("span[data-r], code[data-r], a[data-r]")];
    let bestOnLine: { el: HTMLElement; rect: DOMRect; r: [number, number]; dist: number } | null = null;
    for (const el of inlineLeaves) {
      const r = parseRange(el);
      if (!r) continue;
      for (const rect of el.getClientRects()) {
        if (rect.top - 1 <= clientY && rect.bottom + 1 >= clientY) {
          const dist = clientX < rect.left ? rect.left - clientX : clientX > rect.right ? clientX - rect.right : 0;
          if (!bestOnLine || dist < bestOnLine.dist || (dist === bestOnLine.dist && rect.right > bestOnLine.rect.right)) {
            bestOnLine = { el, rect, r, dist };
          }
        }
      }
    }
    if (bestOnLine) {
      const { el, rect, r } = bestOnLine;
      if (el.getClientRects().length > 1 && rect.width > 0) {
        const probeX =
          clientX <= rect.left
            ? rect.left + 0.5
            : clientX >= rect.right
              ? rect.right - 0.5
              : clientX;
        const probed = offsetFromCaret(caretAtPoint(probeX, (rect.top + rect.bottom) / 2), clientX);
        if (probed !== null) return probed;
      }
      return clientX < rect.left ? r[0] : r[1];
    }

    const blockRange = parseRange(scope && container.contains(scope) ? scope : null);
    if (blockRange && scope) {
      const sr = scope.getBoundingClientRect();
      return clientY < (sr.top + sr.bottom) / 2 ? blockRange[0] : blockRange[1];
    }

    const cr = container.getBoundingClientRect();
    if (clientY < cr.top) return 0;
    if (clientY > cr.bottom) return body.length;

    // Click landed in a vertical gap between blocks: pick the closest block edge.
    const blocks = container.querySelectorAll<HTMLElement>(
      "p[data-r], h1[data-r], h2[data-r], h3[data-r], h4[data-r], h5[data-r], h6[data-r], li[data-r], pre[data-r], hr[data-r], blockquote[data-r]",
    );
    let above: { bottom: number; to: number } | null = null;
    let below: { top: number; from: number } | null = null;
    for (const el of blocks) {
      const r = parseRange(el);
      if (!r) continue;
      const rect = el.getBoundingClientRect();
      if (rect.top <= clientY && rect.bottom >= clientY) {
        return clientY < (rect.top + rect.bottom) / 2 ? r[0] : r[1];
      }
      if (rect.bottom <= clientY && (!above || rect.bottom >= above.bottom)) {
        above = { bottom: rect.bottom, to: r[1] };
      } else if (rect.top >= clientY && (!below || rect.top < below.top)) {
        below = { top: rect.top, from: r[0] };
      }
    }
    if (above && below) {
      return clientY - above.bottom <= below.top - clientY ? above.to : below.from;
    }
    if (above) return above.to;
    if (below) return below.from;
    return body.length;
  }

  export function bounds(): DOMRect | null {
    return container ? container.getBoundingClientRect() : null;
  }

  function click(event: MouseEvent) {
    const target = event.target as HTMLElement;
    const memoLink = target.closest<HTMLAnchorElement>("a[data-memo]");
    if (memoLink) {
      event.preventDefault();
      go(`/memo/${memoLink.dataset.memo}`);
      return;
    }
    const link = target.closest<HTMLAnchorElement>("a[href]");
    if (link) {
      if (backend.native) {
        // The desktop window does not open new windows: links go to the default browser.
        event.preventDefault();
        backend.openLink(link.href);
      }
      return;
    }
    if (target instanceof HTMLInputElement && target.dataset.task) {
      event.preventDefault();
      ontask?.(Number(target.dataset.task));
      return;
    }
    const tag = target.closest<HTMLElement>(".tag[data-tag]");
    if (tag?.dataset.tag) {
      ontag?.(tag.dataset.tag);
      return;
    }
    if (target instanceof HTMLImageElement && target.dataset.attachment) {
      const attachment = attachments.find((a) => a.id === target.dataset.attachment);
      if (attachment) onimage?.(attachment);
      return;
    }
    if (!writable || !onedit) return;
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    const sel = window.getSelection();
    if (sel && !sel.isCollapsed) return;
    onedit(offsetAt(event.clientX, event.clientY, target), event.clientY);
  }
</script>

<!-- svelte-ignore a11y_click_events_have_key_events -->
<div class="markdown" class:editable={writable && !!onedit} bind:this={container} onclick={click} role="presentation">
  <!-- Safe: memo_core::render escapes raw HTML and allows only safe links. -->
  {@html html}
</div>

<style>
  .markdown :global(img.attachment) {
    max-width: min(100%, 512px);
  }
</style>
