<script lang="ts">
  import { get } from "../lib/api/client.ts";
  import type { CastReport } from "../lib/api/types.ts";

  let { bookId }: { bookId: string } = $props();

  let markdown = $state<string | null>(null);
  let shown = $state(false);
  let note = $state("");
  let seq = 0;

  async function load() {
    const mine = ++seq;
    try {
      const report = await get<CastReport>(`/api/books/${encodeURIComponent(bookId)}/cast/report`);
      if (mine !== seq) return;
      markdown = report.markdown;
      shown = true;
      note = "";
    } catch (err) {
      if (mine !== seq) return;
      note = err instanceof Error ? err.message : "Could not load the report";
    }
  }

  $effect(() => () => seq++); // drop a late answer after unmount
</script>

<section aria-labelledby="report-heading">
  <details>
    <summary id="report-heading">Report</summary>
    {#if note}<p role="status">{note}</p>{/if}
    <!-- One button for all states so keyboard focus survives the load. -->
    <button type="button" aria-expanded={markdown === null ? undefined : shown} onclick={() => (markdown === null ? load() : (shown = !shown))}>
      {markdown === null ? "Load report" : shown ? "Hide report" : "Show report"}
    </button>
    {#if markdown !== null && shown}<pre aria-label="Report text">{markdown}</pre>{/if}
  </details>
</section>

<style>
  pre {
    max-height: 15rem;
    overflow-y: auto;
    white-space: pre-wrap;
    margin-block-start: var(--space);
    padding: var(--space-md);
    border-radius: var(--radius);
    background: var(--surface-container);
  }
</style>
