<script lang="ts">
  import { onMount } from "svelte";
  import { invoke, type LicenseReport } from "../lib/tauri.ts";

  let { onback }: { onback: () => void } = $props();
  let report = $state<LicenseReport | null>(null);
  let error = $state("");

  async function load() {
    error = "";
    try {
      report = await invoke<LicenseReport>("licenses");
    } catch (err) {
      error = typeof err === "string" ? err : "Could not read licenses";
    }
  }

  onMount(() => { load(); });
</script>

<section aria-labelledby="licenses-heading">
  <h2 id="licenses-heading">Licenses</h2>
  <button type="button" onclick={onback}>Back to Settings</button>
  {#if error}
    <p role="alert">{error}</p>
    <button type="button" onclick={load}>Reload licenses</button>
  {:else if report}
    <p>Folder: {report.folder}</p>
    {#if report.texts.length}
      <p>License texts: {report.texts.join(", ")}</p>
    {/if}
    {#each report.documents as document (document.title)}
      <h3>{document.title}</h3>
      <pre>{document.body}</pre>
    {/each}
  {:else}
    <p role="status">Loading licenses…</p>
  {/if}
</section>

<style>
  pre {
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    font: inherit;
    padding: var(--space-md);
    border-radius: var(--radius);
    background: var(--surface);
  }
</style>
