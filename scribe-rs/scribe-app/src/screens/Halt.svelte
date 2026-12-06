<script lang="ts">
  import type { Halt } from "../lib/helper.ts";

  let { halt, onretry }: { halt: Halt; onretry: () => void } = $props();
</script>

<section aria-labelledby="halt-title">
  <h2 id="halt-title">{halt.title}</h2>
  <p class="reason" role="alert">{halt.reason}</p>
  <button type="button" onclick={onretry}>Retry</button>
</section>

<style>
  h2 {
    color: var(--oxblood);
  }
  .reason {
    padding: var(--space);
    border: 1px solid var(--sage);
    border-radius: var(--radius);
    color: var(--sage);
  }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
</style>
