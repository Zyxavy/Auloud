<script lang="ts">
  import { post } from "../lib/api/client.ts";
  import type { BookDetail, ValidateResult } from "../lib/api/types.ts";
  import { lines } from "../lib/logic/validate.ts";

  let { bookId, detail }: { bookId: string; detail: BookDetail } = $props();

  let result = $state<ValidateResult | null>(null);
  let note = $state("");
  let busy = $state(false);
  let seq = 0;

  async function run() {
    if (busy) return;
    const mine = ++seq;
    busy = true;
    result = null;
    note = "Validating...";
    try {
      const r = await post<ValidateResult>(`/api/books/${encodeURIComponent(bookId)}/validate`);
      if (mine !== seq) return;
      result = r;
      note = "";
    } catch (err) {
      if (mine !== seq) return;
      note = err instanceof Error ? `Could not validate: ${err.message}` : "Could not validate";
    } finally {
      if (mine === seq) busy = false;
    }
  }

  $effect(() => () => seq++); // drop a late answer after unmount
</script>

<section aria-labelledby="validate-heading">
  <h3 id="validate-heading">Validate</h3>
  {#if note}<p role="status">{note}</p>{/if}
  {#if result}
    <ul aria-label="Validation results">
      {#each lines(result) as line, i (i)}<li>{line}</li>{/each}
    </ul>
  {/if}
  {#if detail.bundles.length === 0}
    <p>Render a bundle first, then validate it.</p>
  {:else}
    <button type="button" aria-disabled={busy} onclick={run}>{result ? "Re-validate" : "Validate"}</button>
  {/if}
</section>

<style>
  h3 {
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
</style>
