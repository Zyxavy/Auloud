<script lang="ts">
  import BuildChapters from "./BuildChapters.svelte";
  import NarrationPanel from "./NarrationPanel.svelte";
  import SpeechReview from "./SpeechReview.svelte";
  import { get, post, put } from "../lib/api/client.ts";
  import type { BookDetail, BuildMode, BuildResult, Job, PlanResult, Settings } from "../lib/api/types.ts";
  import { toSelectionScope } from "../lib/logic/narration.ts";
  import {
    activeBuildJob,
    BUILD_MODES,
    deviceLabel,
    selectionSummary,
    speedLabel,
    summarizePlan,
    emptyForm,
    finishedLines,
    parsePosition,
    setPages,
    setRange,
    SPEEDS,
    toBuildRequest,
    toggle,
    toSelection,
  } from "../lib/logic/render.ts";

  // Parent keys this component by book, so the form resets on book switch.
  let {
    bookId,
    detail,
    isPdf,
    device,
    jobs = [],
    handoffNote = "",
    handoffActive = false,
    onqueued,
    oncancelhandoff,
    onclearhandoffnote,
  }: {
    bookId: string;
    detail: BookDetail;
    isPdf: boolean;
    device: Settings["device"];
    jobs?: Job[];
    handoffNote?: string;
    handoffActive?: boolean;
    onqueued: (jobId: string, openSendWhenReady: boolean) => void;
    oncancelhandoff?: () => void;
    onclearhandoffnote?: () => void;
  } = $props();

  const DEVICES = ["auto", "cpu", "cuda"];
  let form = $state(emptyForm());
  let plan = $state<PlanResult | null>(null);
  let note = $state("");
  let openSendWhenReady = $state(false);
  let settings = $state<Settings | null>(null);
  let decided = $state<string[]>([]);
  const pending = $derived((detail.speech_review ?? []).filter((row) => !decided.includes(row.id)));
  const statusNote = $derived(handoffNote || note);
  let starting = $state(false);
  let alive = true;
  let seq = 0;

  const base = $derived(`/api/books/${encodeURIComponent(bookId)}`);
  const finished = $derived(finishedLines(detail.bundles));
  const narrationScope = $derived(toSelectionScope(form));
  let previewId = $state<string | null>(null);
  const active = $derived(activeBuildJob(jobs, bookId));
  $effect(() => {
    if (active) previewId = active.codec === "opus" ? null : active.id;
    else if (!jobs.some((job) => job.id === previewId && (job.state === "done" || job.state === "failed"))) {
      previewId = null;
    }
  });

  $effect(() => {
    get<Settings>("/api/settings").then(
      (s) => alive && (settings = s),
      (err) => alive && (note = err instanceof Error ? `Could not load settings: ${err.message}` : "Could not load settings"),
    );
    return () => {
      alive = false;
    };
  });

  $effect(() => {
    device; // The default can change while this book stays open in another tab.
    plan = null;
    seq++;
  });

  function invalidatePlan() {
    plan = null;
    seq++;
  }

  /** Any picker edit makes the plan describe the old selection. */
  function edit(next: typeof form) {
    form = next;
    invalidatePlan();
  }

  /** Mode and continue position do not affect the preflight plan. */
  function setMode(mode: BuildMode) {
    form = { ...form, mode };
    note = "";
    onclearhandoffnote?.();
  }

  function setPosition(positionText: string) {
    form = { ...form, positionText };
    note = "";
    onclearhandoffnote?.();
  }

  function toggleOpenSend(event: Event) {
    openSendWhenReady = (event.currentTarget as HTMLInputElement).checked;
    if (!openSendWhenReady && handoffActive) {
      oncancelhandoff?.();
      note = "Staying on Make audio when this job finishes.";
    }
  }

  async function start(event: MouseEvent) {
    if (pending.length || starting || event.detail > 1) return;
    onclearhandoffnote?.();
    if (form.mode === "continue") {
      const parsed = parsePosition(form.positionText);
      if (!parsed.ok) {
        note = parsed.error;
        return;
      }
    }
    const mine = ++seq;
    starting = true;
    plan = null;
    note = "";
    try {
      const result = await post<PlanResult>(`${base}/plan`, toSelection(form, device));
      if (!alive || mine !== seq || pending.length) return;
      plan = result;
      const built = await post<BuildResult>(`${base}/build`, toBuildRequest(form, device));
      if (!alive) return;
      note = openSendWhenReady ? "" : "Audio queued. Watch Jobs for progress.";
      onqueued(built.job_id, openSendWhenReady);
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not start making audio";
    } finally {
      if (mine !== seq && !note) note = "Settings changed. Select Make audio again.";
      starting = false;
    }
  }

  async function setKeepAwake(event: Event) {
    const box = event.currentTarget as HTMLInputElement;
    try {
      const saved = await put<Settings>("/api/settings", { keep_awake: box.checked });
      if (alive) settings = saved;
    } catch (err) {
      box.checked = settings?.keep_awake ?? box.checked;
      if (alive) note = err instanceof Error ? err.message : "Could not save keep-awake";
    }
  }
</script>

<section aria-labelledby="render-heading">
  <h3 id="render-heading" tabindex="-1">Make audio</h3>
  {#if statusNote}<p role="status">{statusNote}</p>{/if}
  {#if detail.speech_review?.length}
    <SpeechReview {base} {pending} ondecided={(id) => decided.push(id)} />
  {/if}
  {#if previewId}
    {#key previewId}
      <BuildChapters jobId={previewId} terminal={!active} chaptersMeta={detail.chapters} />
    {/key}
  {/if}
  {#if finished.length > 0}
    <ul aria-label="Finished audiobooks">
      {#each finished as line, index (index)}<li>{line}</li>{/each}
    </ul>
  {/if}
  {#if detail.chapters.length === 0}
    <p>Draft the book before making audio.</p>
  {:else}
    <p>{selectionSummary(form, detail.chapters.length)}</p>
    <details>
      <summary>Customize</summary>
      <fieldset disabled={starting} class="options">
        <fieldset class="chapters">
          <legend>Chapters</legend>
          {#each detail.chapters as chapter (chapter.index)}
            <label>
              <input type="checkbox" checked={form.picked.includes(chapter.index)} onchange={() => edit(toggle(form, chapter.index))} />
              {chapter.index}. {chapter.title} ({chapter.sentences} sentences)
            </label>
          {/each}
        </fieldset>
        <p>
          <label>
            Chapters (range)
            <input value={form.rangeText} oninput={(e) => edit(setRange(form, e.currentTarget.value))} />
          </label>
        </p>
        {#if isPdf}
          <p>
            <label>
              Pages
              <input value={form.pagesText} oninput={(e) => edit(setPages(form, e.currentTarget.value))} />
            </label>
          </p>
        {/if}
        <fieldset>
          <legend>Device</legend>
          <label><input type="radio" name="device" checked={form.deviceOverride === null} onchange={() => edit({ ...form, deviceOverride: null })} /> App default ({deviceLabel(device)})</label>
          {#each DEVICES as device (device)}
            <label><input type="radio" name="device" checked={form.deviceOverride === device} onchange={() => edit({ ...form, deviceOverride: device })} /> {deviceLabel(device)}</label>
          {/each}
        </fieldset>
        <fieldset>
          <legend>Speed</legend>
          <label><input type="radio" name="speed" checked={form.speedOverride === null} onchange={() => edit({ ...form, speedOverride: null })} /> App default (balanced)</label>
          {#each SPEEDS as speed (speed)}
            <label><input type="radio" name="speed" checked={form.speedOverride === speed} onchange={() => edit({ ...form, speedOverride: speed })} /> {speedLabel(speed)}</label>
          {/each}
        </fieldset>
        <fieldset>
          <legend>Mode</legend>
          {#each BUILD_MODES as option (option.value)}
            <label>
              <input type="radio" name="mode" checked={form.mode === option.value} onchange={() => setMode(option.value)} />
              {option.label}
            </label>
          {/each}
          {#if form.mode === "continue"}
            <label class="continue-position">
              Start from chapter (optional)
              <input
                type="text"
                inputmode="numeric"
                value={form.positionText}
                oninput={(e) => setPosition(e.currentTarget.value)}
                placeholder="e.g. 5"
              />
            </label>
          {/if}
        </fieldset>
        <fieldset>
          <legend>Tablet storage</legend>
          <label>
            <input type="checkbox" checked={form.compact} onchange={() => edit({ ...form, compact: !form.compact })} />
            Make compact audio (Opus)
          </label>
          {#if form.compact}
            <p>Listen after the book is ready. Live chapter previews need MP3.</p>
          {/if}
          <label>
            <input type="checkbox" checked={form.omitSource} onchange={() => edit({ ...form, omitSource: !form.omitSource })} />
            Leave out the original ebook
          </label>
          {#if form.omitSource}
            <p>Player cannot show the original PDF or EPUB or verify the source file.</p>
          {/if}
          {#if form.compact || form.omitSource}
            <p>Requires a Player that can open version 1.3 books.</p>
          {/if}
        </fieldset>
        <NarrationPanel {base} scope={narrationScope} onsaved={invalidatePlan} />
        {#if settings}
          <label><input type="checkbox" checked={settings.keep_awake} onchange={setKeepAwake} /> Keep awake while making audio</label>
        {:else if !note}
          <p>keep-awake: loading…</p>
        {/if}
      </fieldset>
    </details>
    <p>
      <label class="handoff-option">
        <input type="checkbox" checked={openSendWhenReady} disabled={starting} onchange={toggleOpenSend} />
        Open Send when ready
      </label>
    </p>
    <p><button type="button" class="primary" disabled={pending.length > 0} aria-disabled={starting || pending.length > 0} onclick={start}>Make audio</button></p>
    {#if starting}<p role="status">{plan ? "Starting audio..." : "Checking chapters..."}</p>{/if}
    {#if plan}
      {@const summary = summarizePlan(plan)}
      <section class="plan" aria-label="Plan">
        <strong>{summary.scope}</strong>
        <p>Chapters: {summary.chapters}</p>
        <p>Sentences: {summary.sentences}</p>
        <p>{summary.estimate}</p>
        {#if summary.pages}<p>Pages: {summary.pages}</p>{/if}
        {#if summary.rangeNote}<p>{summary.rangeNote}</p>{/if}
      </section>
    {/if}
  {/if}
</section>

<style>
  .chapters {
    max-height: 11rem;
    overflow-y: auto;
  }
  label {
    display: block;
  }
  ul {
    list-style: none;
    padding: 0;
  }
  summary {
    cursor: pointer;
  }
  .options {
    border: 0;
    padding: 0;
    min-width: 0;
  }
  .plan {
    margin-block: var(--space-md);
    padding: var(--space-md);
    border-radius: var(--radius);
    background: var(--surface-container);
  }
  .continue-position {
    margin-block-start: var(--space);
  }
</style>
