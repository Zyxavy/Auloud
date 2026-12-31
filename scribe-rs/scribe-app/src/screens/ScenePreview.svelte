<script lang="ts">
  import { authedFetch, parseError } from "../lib/api/client.ts";
  import type { QuoteEntry, ScenePassage } from "../lib/api/types.ts";
  import { playBlob } from "../lib/audition.ts";
  import SymbolIcon from "./Symbol.svelte";

  let { bookId, mtime, quote }: { bookId: string; mtime: number; quote: QuoteEntry } = $props();
  const path = $derived(
    `/api/books/${encodeURIComponent(bookId)}/quotes/${quote.chapter}/${quote.block}/${quote.quote}/scene`,
  );
  let scene = $state<ScenePassage | null>(null);
  let note = $state("");
  let playback = $state<"idle" | "generating" | "playing">("idle");
  let request: AbortController | undefined;
  let stop: (() => void) | undefined;

  function stopAudio() {
    request?.abort();
    request = undefined;
    stop?.();
    stop = undefined;
    playback = "idle";
  }

  async function load(signal: AbortSignal) {
    scene = null;
    note = "Loading scene…";
    try {
      const response = await authedFetch(path, { signal });
      if (!response.ok) throw parseError(response.status, await response.text());
      const next: ScenePassage = await response.json();
      if (signal.aborted) return;
      scene = next;
      note = "";
    } catch (err) {
      if (!signal.aborted) note = err instanceof Error ? err.message : "Could not load the scene.";
    }
  }

  $effect(() => {
    void mtime;
    const loader = new AbortController();
    void load(loader.signal);
    return () => {
      loader.abort();
      stopAudio();
    };
  });

  async function play(expectedMtime: number) {
    stopAudio();
    const mine = new AbortController();
    request = mine;
    playback = "generating";
    note = "Generating preview…";
    try {
      const response = await authedFetch(path, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ expected_mtime: expectedMtime }),
        signal: mine.signal,
      });
      if (!response.ok) throw parseError(response.status, await response.text());
      const blob = await response.blob();
      if (mine.signal.aborted) return;
      playback = "playing";
      note = "Playing preview.";
      const playing = playBlob(blob, (failed) => {
        playback = "idle";
        stop = undefined;
        if (!mine.signal.aborted) note = failed ? "Could not play the preview." : "";
      });
      stop = playing.stop;
      await playing.started;
    } catch (err) {
      if (mine.signal.aborted) return;
      playback = "idle";
      note = err instanceof Error ? err.message : "Could not play the preview.";
    }
  }

  function cancelPreview() {
    stopAudio();
    note = "";
  }
</script>

<div class="scene">
  {#if scene}
    <p>Chapter {quote.chapter} · {scene.title}</p>
    <ol>
      {#each scene.lines as line (line)}
        <li>
          <strong>{line.speaker}</strong>{#if line.selected} <span class="selected">Selected quote</span>{/if}
          <div>{line.text}</div>
        </li>
      {/each}
    </ol>
    <button
      type="button"
      onclick={() => playback === "idle" ? scene && play(scene.mtime) : cancelPreview()}
    ><SymbolIcon name={playback === "idle" ? "play_arrow" : "stop"} />{playback === "idle" ? "Play preview" : "Stop preview"}</button>
  {/if}
  <p class="status" role="status">{note}</p>
</div>

<style>
  .scene {
    margin-block-start: var(--space-md);
    padding: var(--space-md);
    background: var(--surface-container);
    overflow-wrap: anywhere;
  }
  ol { padding-inline-start: var(--space-lg); }
  li + li { margin-block-start: var(--space); }
  .selected { font-size: 0.875rem; color: var(--on-surface-variant); }
  .status:empty { margin: 0; }
</style>
