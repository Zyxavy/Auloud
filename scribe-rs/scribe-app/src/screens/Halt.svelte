<script lang="ts">
  import type { Halt } from "../lib/helper.ts";

  let { halt, onretry }: { halt: Halt; onretry: () => void } = $props();
</script>

<section aria-labelledby="halt-title">
  <h2 id="halt-title">{halt.title}</h2>
  <p class="reason" role="alert">{halt.reason}</p>
  <button type="button" class="primary" onclick={onretry}>Retry</button>
</section>

<style>
  .reason {
    padding: var(--space);
    border: 1px solid var(--outline);
    border-radius: var(--radius);
    background: var(--surface);
  }
</style>
