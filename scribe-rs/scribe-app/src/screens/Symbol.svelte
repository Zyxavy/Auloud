<script lang="ts">
  import { symbols, type SymbolName } from "../lib/symbols.ts";

  let { name, label, large = false }: {
    name: SymbolName;
    label?: string;
    large?: boolean;
  } = $props();
</script>

<svg
  class={["symbol", { large }]}
  viewBox={symbols[name].viewBox}
  role={label ? "img" : undefined}
  aria-label={label}
  aria-hidden={label ? undefined : "true"}
  focusable="false"
  fill="currentColor"
>
  <path d={symbols[name].d} />
</svg>

<style>
  .symbol {
    inline-size: 1.25em;
    block-size: 1.25em;
    flex: none;
    margin-inline-end: 0.4em;
    vertical-align: -0.25em;
  }
  .large {
    display: block;
    inline-size: 2rem;
    block-size: 2rem;
    margin-inline-end: 0;
    margin-block-end: var(--space);
    color: var(--on-surface-variant);
  }
</style>
