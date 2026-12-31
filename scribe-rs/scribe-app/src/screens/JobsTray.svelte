<script lang="ts">
  import { formatVoiceLabel } from "../lib/logic/voices.ts";
  import { tick } from "svelte";
  import { post } from "../lib/api/client.ts";
  import type { BooksSnapshot } from "../lib/logic/books-refresh.ts";
  import type { Job } from "../lib/api/types.ts";
  import { jobBookTitle } from "../lib/logic/books.ts";
  import {
    jobControls,
    doneSentences,
    formatRtf,
    formatWall,
    jobLabel,
    jobStateLabel,
    rtf,
    splitJobs,
  } from "../lib/logic/progress.ts";

  /** Jobs screen: live rows plus the full history, no toggle. The tray (default) folds history away. */
  let { expanded = false, library, refresh }: {
    expanded?: boolean;
    library: BooksSnapshot;
    refresh: () => Promise<void>;
  } = $props();

  let { jobs, books, unavailable } = $derived(library);
  let showHistory = $state(false);
  let note = $state("");
  let acting = false;

  const split = $derived(splitJobs(jobs));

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
    {@const controls = jobControls(job.kind, job.state)}
    {@const gpu = job.kind === "gpu-setup"}
    {@const backend = job.render_backend}
    {@const speed = rtf(job.summary)}
    {@const scan = books.find((b) => b.id === job.book_id)?.rendering_percent ?? null}
    <li>
      <div class="line">
        {#if job.kind === "draft" && job.pages}<span>Pages {job.pages}</span>{/if}
        {#if job.kind === "transfer" && job.bytes_copied != null}
          <span>{job.bytes_copied.toLocaleString()}{job.bytes_total != null ? " of " + job.bytes_total.toLocaleString() : ""} bytes copied</span>
        {:else if job.kind === "voices-sample" && job.voices?.length}
          <span>{job.voices.map(id => formatVoiceLabel(id)).join(", ")}</span>
        {/if}
        <strong>{gpu ? label : `${label}: ${title}`}</strong>
        <span class="chip" class:warn={job.state === "failed"} class:ready={job.state === "done"}>{jobStateLabel(job.state)}</span>
        {#if job.kind === "build"}<span>{doneSentences(job.summary)} sentences ({job.summary.cached} reused)</span>{/if}
      </div>
      {#if job.kind === "build"}<div class="line">
        <span>Elapsed {formatWall(job.summary.wall_s)}</span>
        {#if scan !== null}
          <!-- The book scan's number, never the job's own percent: the jobs feed carries no totals. -->
          <progress max="100" value={scan} aria-label={`Book scan of ${title}`}></progress>
          <span>scan {scan}%</span>
        {/if}
      </div>{/if}
      {#if job.kind === "build" && (backend || speed !== null)}
        <details>
          <summary>Technical details</summary>
          {#if speed !== null}<span>RTF {formatRtf(speed)}</span>{/if}
          {#if backend}
            <div class="backend">
              {backend.engine === "rust" ? "Rust" : "Python"} backend ·
              {backend.workers} {backend.workers === 1 ? "worker" : "workers"} ·
              {backend.threads} {backend.threads === 1 ? "thread" : "threads"} per worker
              {#if backend.reason}<div>{backend.reason}</div>{/if}
            </div>
          {/if}
        </details>
      {/if}
      {#if job.kind === "build" && job.state === "paused" && job.exit === 3}
        <p>Review flagged sentences in Make audio, then resume this job.</p>
      {/if}
      {#if job.error}<p role="alert">Error {job.error.rule}: {job.error.message}</p>{/if}
      <div class="line">
        {#if controls.pause}
          <button type="button" id={`job-pause-${job.id}`} aria-label={`Pause job ${label} of ${title}`} onclick={() => control(job, "pause", "Pausing at the next sentence")}>Pause</button>
        {/if}
        {#if controls.resume}
          <button type="button" id={`job-resume-${job.id}`} aria-label={`Resume job ${label} of ${title}`} onclick={() => control(job, "resume", "Resumed the job")}>Resume</button>
        {/if}
        {#if controls.cancel}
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
