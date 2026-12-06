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
  let generation = 0;
  let returnFocus: HTMLElement | null = null;

  const split = $derived(splitJobs(jobs));

  /** Newest request wins, like the Books poll. */
  async function refresh() {
    const mine = ++generation;
    inflight++;
    try {
      const [j, b] = await Promise.all([
        get<JobsResponse>("/api/jobs").then((r) => r.jobs),
        get<BooksResponse>("/api/books").then((r) => r.books),
      ]);
      if (mine !== generation) return;
      jobs = j;
      books = b;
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
    {@const speed = rtf(job.summary)}
    {@const scan = books.find((b) => b.id === job.book_id)?.rendering_percent ?? null}
    <li>
      <div class="line">
        <strong>{label}: {title}</strong>
        <span class="chip" class:warn={job.state === "failed"}>{job.state}</span>
        <span>{doneSentences(job.summary)} sentences ({job.summary.cached} cached)</span>
      </div>
      <div class="line">
        {#if speed !== null}<span>RTF {formatRtf(speed)}</span>{/if}
        <span>wall {formatWall(job.summary.wall_s)}</span>
        {#if scan !== null}
          <!-- The book scan's number, never the job's own percent: the jobs feed carries no totals. -->
          <progress max="100" value={scan} aria-label={`Book scan of ${title}`}></progress>
          <span>scan {scan}%</span>
        {/if}
      </div>
      {#if job.error}<p class="error">error {job.error.rule}: {job.error.message}</p>{/if}
      <div class="line">
        {#if canPause(job.state)}
          <button type="button" id={`job-pause-${job.id}`} aria-label={`Pause job ${label} of ${title}`} onclick={() => control(job, "pause", "Pausing at the next sentence")}>Pause</button>
        {/if}
        {#if canResume(job.state)}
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
          <p>These renders continue detached and reattach on relaunch:</p>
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
    margin-top: calc(var(--space) * 3);
    border-top: 1px solid var(--sage);
  }
  h2 {
    color: var(--oxblood);
  }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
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
    border: 1px solid var(--sage);
    border-radius: var(--radius);
  }
  .line {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
  }
  .chip {
    padding: 0 var(--space);
    border: 1px solid var(--sage);
    border-radius: var(--radius);
  }
  .chip.warn,
  .error {
    border-color: var(--oxblood);
    color: var(--oxblood);
  }
  dialog {
    padding: calc(var(--space) * 2);
    border: 2px solid var(--oxblood);
    border-radius: var(--radius);
    background: var(--paper);
  }
</style>
