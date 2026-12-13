<script lang="ts">
  import { onMount, tick } from "svelte";
  import { invoke, runModels, type ModelProgress, type ModelReport, type ModelRequest } from "../lib/tauri.ts";
  import SetupSample from "./SetupSample.svelte";

  let { offerTestSample = false }: { offerTestSample?: boolean } = $props();

  let report = $state<ModelReport | null>(null);
  let operation = $state<ModelRequest | null>(null);
  let progress = $state<ModelProgress | null>(null);
  let cancelling = $state(false);
  let error = $state("");
  let note = $state("");
  let pendingDelete = $state<number | null>(null);
  let keepModel = $state<HTMLButtonElement>();
  const downloading = $derived(operation?.action === "download" || operation?.action === "download_missing");
  const missingBytes = $derived(report?.files.reduce(
    (sum, file) => sum + (file.status === "missing" ? file.size : 0), 0,
  ) ?? 0);

  const mib = (bytes: number) => `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;

  async function run(request: ModelRequest) {
    if (operation) return;
    operation = request;
    pendingDelete = null;
    progress = null;
    error = "";
    note = "";
    try {
      const result = await runModels(request, (value) => {
        if (downloading) progress = value;
      });
      if (result) {
        report = result;
        error = result.error ?? "";
        note = result.note;
      }
    } catch (err) {
      error = typeof err === "string" ? err : "Could not run model operation";
    } finally {
      operation = null;
      cancelling = false;
      progress = null;
    }
  }

  async function cancel() {
    if (!downloading || cancelling) return;
    cancelling = true;
    try {
      await invoke("models_cancel");
    } catch {
      error = "Could not cancel the download";
      cancelling = false;
    }
  }

  async function askDelete(index: number) {
    if (operation) return;
    pendingDelete = index;
    await tick();
    keepModel?.focus();
  }

  onMount(() => { run({ action: "verify" }); });
</script>

<section aria-labelledby="models-heading">
  <h2 id="models-heading">Models</h2>
  {#if report}
    <p>Folder: {report.folder}</p>
    <p>{report.license}</p>
    {#if offerTestSample && missingBytes}
      <button type="button" class="primary" aria-disabled={!!operation}
        onclick={() => run({ action: "download_missing" })}>Download missing files ({mib(missingBytes)})</button>
      <p>Scribe downloads missing files from GitHub and keeps existing copies.</p>
    {/if}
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
            <button type="button" class:primary={!offerTestSample && file.status === "missing"} aria-label={`Download ${file.name}`} aria-disabled={!!operation}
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
    {/if}
    <button type="button" aria-disabled={cancelling} onclick={cancel}>Cancel download</button>
  {/if}
  <button type="button" aria-disabled={!!operation} onclick={() => run({ action: "verify" })}>Verify files</button>
  {#if offerTestSample && !operation && !error && report?.files.length === 2 && report.files.every((file) => file.status === "pinned")}
    <SetupSample />
  {/if}
</section>

<style>
  ul { list-style: none; padding: 0; }
  li { margin-block: var(--space); padding: var(--space-md); border: 1px solid var(--outline); border-radius: var(--radius); background: var(--surface); }
  li span { margin-inline-start: var(--space); }
  .actions { display: flex; flex-wrap: wrap; gap: var(--space); margin-block-start: var(--space); }
</style>
