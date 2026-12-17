<script lang="ts">
  import { tick } from "svelte";
  import { get, post } from "../lib/api/client.ts";
  import type { BooksResponse, BookSummary, Job, JobsResponse } from "../lib/api/types.ts";
  import { onCloseRequested, invoke } from "../lib/tauri.ts";
  import { jobBookTitle } from "../lib/logic/books.ts";
  import {
    canCancel,
    canPause,
    canResume,
    doneSentences,
    formatRtf,
    formatWall,
    jobLabel,
    rtf,
    shouldCancelClose,
    splitJobs,
  } from "../lib/logic/progress.ts";

  /** Jobs screen: live rows plus the full history, no toggle. The tray (default) folds history away. */
  let { expanded = false }: { expanded?: boolean } = $props();

  let jobs = $state<Job[]>([]);
  let unavailable = $state(false);
  let dialog = $state<HTMLDialogElement>();
  let books = $state<BookSummary[]>([]);
  let showHistory = $state(false);
  let note = $state("");
  let quitOpen = $state(false);
  let acting = false;
  let inflight = 0;
  let scanning = false;
  let generation = 0;
  let returnFocus: HTMLElement | null = null;

  const split = $derived(splitJobs(jobs));

  async function refreshBooks() {
    if (scanning) return;
    scanning = true;
    try {
      books = (await get<BooksResponse>("/api/books")).books;
    } catch {
      books = [];
    } finally {
      scanning = false;
    }
  }

  async function refresh() {
    const mine = ++generation;
    inflight++;
    try {
      void refreshBooks();
      const j = await get<JobsResponse>("/api/jobs");
      if (mine !== generation) return;
      jobs = j.jobs;
      unavailable = false;
    } catch {
      if (mine === generation) unavailable = true; // rows would be stale (the helper may be gone)
    } finally {
      inflight--;
    }
  }

  async function control(job: Job, verb: "pause" | "resume" | "cancel", done: string) {
    if (acting) return;
    acting = true;
    note = "";
    try {
      await post(`/api/jobs/${encodeURIComponent(job.id)}/${verb}`);
      note = done;
    } catch (err) {
      note = err instanceof Error ? `Could not ${verb} the job: ${err.message}` : `Could not ${verb} the job`;
    } finally {
      acting = false;
    }
    await refresh();
    await tick();
    // The clicked button may have vanished (a cancelled row moves to history): fall back to the tray toggle.
    (document.getElementById(`job-${verb}-${job.id}`) ?? document.getElementById("jobs-tray"))?.focus();
  }

  async function stay() {
    quitOpen = false;
    await tick();
    returnFocus?.focus();
  }

  const quit = () => invoke("quit_app");

  // Native modal: focus stays inside and the browser keeps it on screen. Esc takes the safe choice (Stay).
  $effect(() => {
    if (quitOpen && dialog && !dialog.open) dialog.showModal();
    else if (!quitOpen && dialog?.open) dialog.close();
  });

  $effect(() => {
    refresh();
    const timer = setInterval(() => {
      if (inflight === 0) refresh();
    }, 2000);
    return () => clearInterval(timer);
  });

  // Quit never kills a render (jobs run detached and reattach on relaunch); a close with live jobs asks first.
  $effect(() => {
    const off = onCloseRequested(() => {
      if (shouldCancelClose(true, split.live.length > 0, quitOpen)) {
        returnFocus = document.activeElement as HTMLElement | null;
        quitOpen = true;
        tick().then(() => document.getElementById("quit-stay")?.focus());
      } else {
        quit();
      }
    });
    off.catch(() => {}); // outside a working shell the guard is simply absent
    return () => {
      off.then((fn) => fn()).catch(() => {});
    };
  });

</script>

<section id="jobs-tray" tabindex="-1" aria-labelledby="jobs-heading" class:expanded>
  <h2 id="jobs-heading">Jobs ({split.live.length})</h2>
  {#if note}<p role="status">{note}</p>{/if}
  {#if unavailable}<p role="status">Jobs unavailable</p>{/if}
  {#if !expanded && split.history.length > 0}
    <button type="button" aria-expanded={showHistory} onclick={() => (showHistory = !showHistory)}>
      {showHistory ? `Hide history (${split.history.length})` : `History (${split.history.length})`}
    </button>
  {/if}

  {#snippet row(job: Job)}
    {@const title = jobBookTitle(books, job)}
    {@const label = jobLabel(job)}
    {@const gpu = job.kind === "gpu-setup"}
    {@const backend = job.render_backend}
    {@const speed = rtf(job.summary)}
    {@const scan = books.find((b) => b.id === job.book_id)?.rendering_percent ?? null}
    <li>
      <div class="line">
        <strong>{gpu ? label : `${label}: ${title}`}</strong>
        <span class="chip" class:warn={job.state === "failed"} class:ready={job.state === "done"}>{job.state}</span>
        {#if !gpu}<span>{doneSentences(job.summary)} sentences ({job.summary.cached} cached)</span>{/if}
      </div>
      {#if !gpu}<div class="line">
        {#if speed !== null}<span>RTF {formatRtf(speed)}</span>{/if}
        <span>wall {formatWall(job.summary.wall_s)}</span>
        {#if scan !== null}
          <!-- The book scan's number, never the job's own percent: the jobs feed carries no totals. -->
          <progress max="100" value={scan} aria-label={`Book scan of ${title}`}></progress>
          <span>scan {scan}%</span>
        {/if}
      </div>{/if}
      {#if backend}
        <div class="backend">
          {backend.engine === "rust" ? "Rust" : "Python"} backend ·
          {backend.workers} {backend.workers === 1 ? "worker" : "workers"} ·
          {backend.threads} {backend.threads === 1 ? "thread" : "threads"} per worker
          {#if backend.reason}<div>{backend.reason}</div>{/if}
        </div>
      {/if}
      {#if job.kind === "build" && job.state === "paused" && job.exit === 3}
        <p>Review flagged sentences in Make audio, then resume this job.</p>
      {/if}
      {#if job.error}<p role="alert">Error {job.error.rule}: {job.error.message}</p>{/if}
      <div class="line">
        {#if !gpu && canPause(job.state)}
          <button type="button" id={`job-pause-${job.id}`} aria-label={`Pause job ${label} of ${title}`} onclick={() => control(job, "pause", "Pausing at the next sentence")}>Pause</button>
        {/if}
        {#if !gpu && canResume(job.state)}
          <button type="button" id={`job-resume-${job.id}`} aria-label={`Resume job ${label} of ${title}`} onclick={() => control(job, "resume", "Resumed the job")}>Resume</button>
        {/if}
        {#if canCancel(job.state)}
          <button type="button" id={`job-cancel-${job.id}`} aria-label={`Cancel job ${label} of ${title}`} onclick={() => control(job, "cancel", "Cancelled the job")}>Cancel</button>
        {/if}
      </div>
    </li>
  {/snippet}

  {#if !unavailable}
    {#if split.live.length === 0}<p>No running jobs.</p>{/if}
    <ul aria-label="Running jobs">
      {#each split.live as job (job.id)}{@render row(job)}{/each}
    </ul>
    {#if expanded && split.history.length === 0}<p>No settled jobs yet.</p>{/if}
    {#if expanded || showHistory}
      <ul aria-label="Job history" class="history">
        {#each split.history as job (job.id)}{@render row(job)}{/each}
      </ul>
    {/if}
  {/if}

  <dialog bind:this={dialog} aria-labelledby="quit-heading" aria-describedby="quit-body" oncancel={(e) => { e.preventDefault(); stay(); }}>
    {#if quitOpen}
      <h3 id="quit-heading">Quit with running jobs?</h3>
      <div id="quit-body">
        {#if split.live.length === 0}
          <p>No running jobs anymore. Quitting is safe.</p>
        {:else}
          <p>Audio jobs keep running after Scribe closes. Other jobs may stop.</p>
          <ul>
            {#each split.live as job (job.id)}
              <li>{jobLabel(job)}: {jobBookTitle(books, job)} ({doneSentences(job.summary)} sentences)</li>
            {/each}
          </ul>
        {/if}
      </div>
      <button type="button" onclick={quit}>Quit</button>
      <button type="button" id="quit-stay" onclick={stay}>Stay</button>
    {/if}
  </dialog>
</section>

<style>
  section {
    margin-block-start: var(--space-lg);
    padding-block-start: var(--space-md);
    border-top: 1px solid var(--surface-variant);
  }
  section:not(.expanded) h2 { font: 500 1.25rem/1.4 var(--body-font); }
  ul {
    list-style: none;
    padding: 0;
  }
  .history {
    max-height: 240px;
    overflow-y: auto;
  }
  li {
    margin-block: var(--space);
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--outline);
    border-radius: var(--radius);
    background: var(--surface);
  }
  .line {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
  }
  .backend {
    overflow-wrap: anywhere;
  }
</style>
