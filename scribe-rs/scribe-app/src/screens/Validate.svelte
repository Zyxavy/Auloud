<script lang="ts">
  import { post } from "../lib/api/client.ts";
  import type { BookDetail, ValidateResult } from "../lib/api/types.ts";
  import { lines } from "../lib/logic/validate.ts";

  let { bookId, detail, onchecked }: { bookId: string; detail: BookDetail; onchecked: () => void } = $props();

  let result = $state<ValidateResult | null>(null);
  let note = $state("");
  let busy = $state(false);
  let seq = 0;

  async function run() {
    if (busy) return;
    const mine = ++seq;
    busy = true;
    result = null;
    note = "Checking audio…";
    try {
      const r = await post<ValidateResult>(`/api/books/${encodeURIComponent(bookId)}/validate`);
      if (mine !== seq) return;
      result = r;
      note = "";
      onchecked();
    } catch (err) {
      if (mine !== seq) return;
      note = err instanceof Error ? `Could not check audio: ${err.message}` : "Could not check audio";
    } finally {
      if (mine === seq) busy = false;
    }
  }

  $effect(() => () => seq++); // drop a late answer after unmount
</script>

<section aria-labelledby="validate-heading">
  <h3 id="validate-heading" tabindex="-1">Check audio</h3>
  {#if note}<p role="status">{note}</p>{/if}
  {#if !busy && detail.validation_status === "needs_revalidation"}
    <p>Some audio is unverified. Select Check audio to verify it before sending.</p>
  {:else if result}
    <ul aria-label="Validation results">
      {#each lines(result) as line, i (i)}<li>{line}</li>{/each}
    </ul>
  {/if}
  {#if detail.bundles.length === 0}
    <p>Make an audiobook before checking the audio.</p>
  {:else}
    <button type="button" class="primary" aria-disabled={busy} onclick={run}>{result && detail.validation_status !== "needs_revalidation" ? "Check again" : "Check audio"}</button>
  {/if}
</section>

<style>
  ul {
    list-style: none;
    padding: 0;
  }
</style>
