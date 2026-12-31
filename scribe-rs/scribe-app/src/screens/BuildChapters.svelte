<script lang="ts">
  import SymbolIcon from "./Symbol.svelte";
  import { onDestroy } from "svelte";
  import { authedFetch, parseError } from "../lib/api/client.ts";
  import type { ChapterEntry, JobChaptersResponse, JobChapterStatus } from "../lib/api/types.ts";
  import { formatAudioTime, isChapterReady } from "../lib/logic/render.ts";

  const POLL_MS = 2000;

  // Parent keys this component by jobId, so cancel, job change, and book change all unmount and stop playback.
  let { jobId, chaptersMeta, terminal }: { jobId: string; terminal: boolean; chaptersMeta: ChapterEntry[] } = $props();

  let chapters = $state<JobChapterStatus[]>([]);
  let loadedOnce = $state(false);
  let pollError = $state("");
  let playbackNote = $state("");

  let loadedChapter = $state<number | null>(null);
  let loadingChapter = $state<number | null>(null);
  let isPlaying = $state(false);
  let currentTime = $state(0);
  let duration = $state(0);
  let audioEl = $state<HTMLAudioElement | undefined>();

  let stopped = false;
  let pollTimer: ReturnType<typeof setTimeout> | null = null;
  let pollController: AbortController | null = null;
  let listenController: AbortController | null = null;
  let listenSeq = 0;
  let blobUrl: string | null = null;

  const titles = $derived(new Map(chaptersMeta.map((c) => [c.index, c.title])));

  function chapterLabel(chapter: number): string {
    const title = titles.get(chapter);
    return title ? `Chapter ${chapter}: ${title}` : `Chapter ${chapter}`;
  }

  function releaseAudio(note = "") {
    listenSeq++;
    listenController?.abort();
    listenController = null;
    loadingChapter = null;
    loadedChapter = null;
    isPlaying = false;
    currentTime = 0;
    duration = 0;
    if (audioEl) {
      audioEl.pause();
      audioEl.removeAttribute("src");
      audioEl.load();
    }
    if (blobUrl) {
      URL.revokeObjectURL(blobUrl);
      blobUrl = null;
    }
    if (note) playbackNote = note;
  }

  function reconcilePlayback(next: JobChapterStatus[]) {
    if (loadingChapter !== null && !isChapterReady(next, loadingChapter)) {
      const ch = loadingChapter;
      releaseAudio(`Chapter ${ch} is no longer ready. Playback stopped.`);
      return;
    }
    if (loadedChapter !== null && !isChapterReady(next, loadedChapter)) {
      const ch = loadedChapter;
      releaseAudio(`Chapter ${ch} is no longer ready. Playback stopped.`);
    }
  }

  async function pollChapters() {
    if (stopped) return;
    const finalRead = terminal;
    pollController = new AbortController();
    try {
      const res = await authedFetch(`/api/jobs/${encodeURIComponent(jobId)}/chapters`, {
        signal: pollController.signal,
      });
      const text = await res.text();
      if (!res.ok) throw parseError(res.status, text);
      const data = (text ? JSON.parse(text) : { chapters: [] }) as JobChaptersResponse;
      if (stopped) return;
      chapters = Array.isArray(data.chapters) ? data.chapters : [];
      loadedOnce = true;
      pollError = "";
      reconcilePlayback(chapters);
    } catch (err) {
      if (stopped || (err instanceof DOMException && err.name === "AbortError")) return;
      pollError = err instanceof Error ? err.message : "Could not load chapter progress";
    } finally {
      pollController = null;
      if (!stopped && !finalRead) {
        pollTimer = setTimeout(() => void pollChapters(), POLL_MS);
      }
    }
  }

  async function listenTo(chapter: number) {
    if (!isChapterReady(chapters, chapter)) return;
    if (loadedChapter === chapter && audioEl && blobUrl) {
      await togglePlayPause();
      return;
    }

    releaseAudio();
    playbackNote = "";
    const mine = ++listenSeq;
    loadingChapter = chapter;
    listenController = new AbortController();

    try {
      const res = await authedFetch(
        `/api/jobs/${encodeURIComponent(jobId)}/chapters/${chapter}/listen`,
        { method: "POST", signal: listenController.signal },
      );
      if (!res.ok) throw parseError(res.status, await res.text());
      const blob = await res.blob();
      if (stopped || mine !== listenSeq || !isChapterReady(chapters, chapter)) return;
      const url = URL.createObjectURL(blob);
      blobUrl = url;
      loadedChapter = chapter;
      loadingChapter = null;
      currentTime = 0;
      duration = 0;
      if (!audioEl) {
        releaseAudio("Audio player unavailable.");
        return;
      }
      audioEl.src = url;
      try {
        await audioEl.play();
      } catch (err) {
        if (stopped || mine !== listenSeq || (err instanceof DOMException && err.name === "AbortError")) return;
        playbackNote = "Could not start chapter playback.";
      }
    } catch (err) {
      if (stopped || mine !== listenSeq || (err instanceof DOMException && err.name === "AbortError")) return;
      loadingChapter = null;
      playbackNote = err instanceof Error ? err.message : "Could not load chapter audio.";
    } finally {
      if (mine === listenSeq) listenController = null;
    }
  }

  async function togglePlayPause() {
    if (!audioEl || loadedChapter === null) return;
    playbackNote = "";
    if (audioEl.paused) {
      try {
        await audioEl.play();
      } catch (err) {
        if (!(err instanceof DOMException && err.name === "AbortError")) {
          playbackNote = "Could not play chapter audio.";
        }
      }
    } else {
      audioEl.pause();
    }
  }

  function seek(event: Event) {
    if (!audioEl || loadedChapter === null) return;
    const target = event.currentTarget as HTMLInputElement;
    const next = Number(target.value);
    if (!Number.isFinite(next)) return;
    audioEl.currentTime = next;
    currentTime = next;
  }

  function syncDuration() {
    if (!audioEl) return;
    duration = Number.isFinite(audioEl.duration) ? audioEl.duration : 0;
  }

  function syncTime() {
    if (!audioEl) return;
    currentTime = Number.isFinite(audioEl.currentTime) ? audioEl.currentTime : 0;
  }

  void pollChapters();

  onDestroy(() => {
    stopped = true;
    if (pollTimer !== null) clearTimeout(pollTimer);
    pollController?.abort();
    releaseAudio();
  });
</script>

<section class="build-chapters" aria-labelledby="build-chapters-heading">
  <h4 id="build-chapters-heading">Chapter progress</h4>
  {#if pollError}<p role="alert">{pollError}</p>{/if}
  {#if playbackNote}<p role="status">{playbackNote}</p>{/if}

  <audio
    bind:this={audioEl}
    preload="metadata"
    onloadedmetadata={syncDuration}
    ondurationchange={syncDuration}
    ontimeupdate={syncTime}
    onplay={() => (isPlaying = true)}
    onpause={() => (isPlaying = false)}
    onended={() => (isPlaying = false)}
    onerror={() => {
      if (loadedChapter !== null) {
        isPlaying = false;
        playbackNote = "Could not play chapter audio.";
      }
    }}
  ></audio>

  {#if loadedChapter !== null}
    <div class="player" role="region" aria-label="Chapter audio player">
      <div class="player-head">
        <strong>{chapterLabel(loadedChapter)}</strong>
        <span class="time">{formatAudioTime(currentTime)} / {formatAudioTime(duration)}</span>
      </div>
      <div class="player-controls">
        <button type="button" onclick={togglePlayPause}>
          <SymbolIcon name={isPlaying ? "pause" : "play_arrow"} />
          {isPlaying ? "Pause" : "Play"}
        </button>
        <input
          type="range"
          aria-label="Seek chapter audio"
          min="0"
          max={duration > 0 ? duration : 0}
          step="0.1"
          value={currentTime}
          disabled={duration <= 0}
          oninput={seek}
        />
        <button type="button" onclick={() => releaseAudio()}><SymbolIcon name="stop" />Stop</button>
      </div>
    </div>
  {/if}

  {#if chapters.length === 0}
    <p class="empty-chapters">{loadedOnce ? "Waiting for chapters to start…" : "Loading chapter progress…"}</p>
  {:else}
    <ol class="chapter-list" aria-label="Selected chapter progress">
      {#each chapters as entry (entry.chapter)}
        {@const active = loadedChapter === entry.chapter}
        {@const loading = loadingChapter === entry.chapter}
        <li>
          <span class="chapter-name">{chapterLabel(entry.chapter)}</span>
          <span
            class="chip"
            class:ready={entry.state === "ready"}
            class:warn={entry.state === "failed"}
          >{entry.state}</span>
          {#if entry.state === "ready"}
            <button
              type="button"
              disabled={loading}
              aria-label={active ? (isPlaying ? `Pause chapter ${entry.chapter}` : `Play chapter ${entry.chapter}`) : `Listen to chapter ${entry.chapter}`}
              onclick={() => listenTo(entry.chapter)}
            >
              {#if loading}
                Loading…
              {:else if active}
                <SymbolIcon name={isPlaying ? "pause" : "play_arrow"} />
                {isPlaying ? "Pause" : "Play"}
              {:else}
                <SymbolIcon name="play_arrow" />
                Listen
              {/if}
            </button>
          {/if}
        </li>
      {/each}
    </ol>
  {/if}
</section>

<style>
  .build-chapters {
    margin-block: var(--space-md);
    padding: var(--space-md);
    border: 1px solid var(--surface-variant);
    border-radius: var(--control-radius);
    background: var(--surface-container);
  }
  .player {
    margin-block-end: var(--space-md);
    padding: var(--space);
    border: 1px solid var(--outline);
    border-radius: var(--control-radius);
    background: var(--surface);
    display: grid;
    gap: var(--space);
  }
  .player-head,
  .player-controls {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--space);
  }
  .player-head {
    justify-content: space-between;
  }
  .player-controls input[type="range"] {
    flex: 1 1 8rem;
    min-inline-size: 0;
  }
  .time {
    font-variant-numeric: tabular-nums;
    color: var(--on-surface-variant);
    font-size: 0.875rem;
  }
  .chapter-list {
    list-style: none;
    padding: 0;
    margin: 0;
    display: grid;
    gap: var(--space-xs);
  }
  .chapter-list li {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--space);
    padding-block: var(--space-xs);
    border-block-start: 1px solid var(--surface-variant);
  }
  .chapter-list li:first-child {
    border-block-start: 0;
  }
  .chapter-name {
    flex: 1 1 10rem;
    min-inline-size: 0;
  }
  .empty-chapters {
    margin-block-end: 0;
    color: var(--on-surface-variant);
  }
</style>
