<script lang="ts">
  import { onMount, tick } from "svelte";
  import type { ModelRequest } from "../lib/tauri.ts";
  import { models } from "../lib/native.svelte.ts";

  let { onboarding = false }: { onboarding?: boolean } = $props();

  let { report, operation, progress, cancelling, error, note, downloading } = $derived(models);
  let pendingDelete = $state<number | null>(null);
  let keepModel = $state<HTMLButtonElement>();
  const missingBytes = $derived(report?.files.reduce(
    (sum, file) => sum + (file.status === "missing" ? file.size : 0), 0,
  ) ?? 0);

  const mib = (bytes: number) => `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;

  function run(request: ModelRequest) {
    pendingDelete = null;
    return models.run(request);
  }

  async function askDelete(index: number) {
    if (operation) return;
    pendingDelete = index;
    await tick();
    keepModel?.focus();
  }

  onMount(() => { if (!onboarding || !report) run({ action: "verify" }); });
</script>

<section aria-labelledby={onboarding ? undefined : "models-heading"}>
  {#if !onboarding}<h2 id="models-heading">Models</h2>{/if}
  {#if report}
    {#if onboarding}
      {#if missingBytes}
        <p>Download {mib(missingBytes)} to use voices offline.</p>
        {#if !operation}
          <button type="button" class="primary" onclick={() => run({ action: "download_missing" })}>
            {error || note ? "Retry download" : "Download voices"}
          </button>
        {/if}
      {:else if report.files.some((file) => file.status === "unpinned")}
        <p>A local file differs from the verified version. Open the file list below to replace it.</p>
      {/if}
      <details>
        <summary>Already have the files?</summary>
        {@render files()}
      </details>
    {:else}
      {@render files()}
    {/if}
  {/if}
  {#snippet files()}
    {#if report}
    <p>Folder: {report.folder}</p>
    <p>{report.license}</p>
    <ul aria-label="Kokoro model files">
      {#each report.files as file, index (file.name)}
        <li>
          <strong>{file.name}</strong>
          {#if file.status === "missing"}
            <span>Missing ({mib(file.size)} download)</span>
          {:else if file.status === "pinned"}
            <span>Verified ({mib(file.size)})</span>
          {:else}
            <span>Present, does not match the pinned release ({file.actual_size.toLocaleString()} bytes)</span>
          {/if}
          <div class="actions">
            <button type="button" class:primary={!onboarding && file.status === "missing"} aria-label={`Download ${file.name}`} aria-disabled={!!operation}
              onclick={() => run({ action: "download", index })}>Download</button>
            {#if file.status === "missing"}
              <button type="button" aria-label={`Sideload ${file.name}`} aria-disabled={!!operation}
                onclick={() => run({ action: "sideload", index })}>Sideload</button>
            {:else}
              <button type="button" aria-label={`Delete ${file.name}`} aria-disabled={!!operation}
                onclick={() => askDelete(index)}>Delete</button>
            {/if}
          </div>
          {#if pendingDelete === index}
            <p>Delete {file.name} from this workspace? Scribe needs both model files for Kokoro.</p>
            <button type="button" bind:this={keepModel} onclick={() => (pendingDelete = null)}>Keep model</button>
            <button type="button" onclick={() => run({ action: "delete", index })}>Confirm delete</button>
          {/if}
        </li>
      {/each}
    </ul>
    {/if}
    <button type="button" aria-disabled={!!operation} onclick={() => run({ action: "verify" })}>Verify files</button>
  {/snippet}
  {#if error}<p role="alert">{error}</p>{/if}
  <p role="status">
    {#if cancelling}Cancelling after the current read…
    {:else if operation?.action === "verify"}Verifying models…
    {:else if operation?.action === "sideload"}Sideloading model…
    {:else if operation?.action === "delete"}Deleting model…
    {:else if downloading}
      {#if progress && progress.total === progress.downloaded}Verifying downloaded model…
      {:else}Downloading model…{/if}
    {:else}{note}{/if}
  </p>
  {#if downloading}
    {#if progress}
      <progress aria-label="Model download progress" max={progress.total ?? undefined} value={progress.total ? progress.downloaded : undefined}></progress>
      <span>{mib(progress.downloaded)}{progress.total ? ` of ${mib(progress.total)}` : ""}</span>
    {:else}
      <progress aria-label="Model download progress"></progress>
    {/if}
    <button type="button" aria-disabled={cancelling} onclick={() => models.cancel()}>Cancel download</button>
  {/if}
  {#if !report && error}
    <button type="button" onclick={() => run({ action: "verify" })}>Retry</button>
  {/if}
</section>

<style>
  ul { list-style: none; padding: 0; }
  li { margin-block: var(--space); padding: var(--space-md); border: 1px solid var(--outline); border-radius: var(--radius); background: var(--surface); }
  li span { margin-inline-start: var(--space); }
  .actions { display: flex; flex-wrap: wrap; gap: var(--space); margin-block-start: var(--space); }
</style>
