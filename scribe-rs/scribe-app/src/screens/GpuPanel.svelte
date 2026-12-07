<script lang="ts">
  import { del, get, post } from "../lib/api/client.ts";
  import { streamEvents } from "../lib/api/sse.ts";
  import type { GpuStatus, Job, JobsResponse } from "../lib/api/types.ts";
  import { invoke } from "../lib/tauri.ts";

  let { helperOrigin }: { helperOrigin: string | null } = $props();
  let status = $state<GpuStatus | null>(null);
  let licenseAccepted = $state(false);
  let busy = $state(false);
  let watched = $state<{ id: string } | null>(null);
  const jobId = $derived(watched?.id ?? null);
  let phase = $state("");
  let error = $state("");
  let stalled = $state(false);
  let generation = 0;

  function errorText(err: unknown, fallback: string): string {
    return err instanceof Error ? err.message : typeof err === "string" ? err : fallback;
  }

  async function load(origin: string) {
    const request = ++generation;
    error = "";
    stalled = false;
    try {
      const [gpu, { jobs }] = await Promise.all([get<GpuStatus>("/api/gpu"), get<JobsResponse>("/api/jobs")]);
      if (helperOrigin !== origin || request !== generation) return;
      status = gpu;
      const current = jobs.find((job) => job.kind === "gpu-setup" && ["queued", "running"].includes(job.state));
      watched = current ? { id: current.id } : null;
      phase = current?.state === "queued" ? "Waiting for other jobs" : "Downloading GPU packages";
    } catch (err) {
      if (helperOrigin === origin && request === generation) {
        error = errorText(err, "Could not read GPU status");
        stalled = true;
      }
    }
  }

  async function watch(origin: string, id: string, signal: AbortSignal) {
    try {
      for await (const { data } of streamEvents(id, { signal })) {
        if (data.event === "gpu_download") phase = "Downloading GPU packages";
        if (data.event === "gpu_install") phase = "Verifying and installing GPU packages";
        if (data.event === "gpu_done" || data.event === "gpu_failed") break;
      }
      if (signal.aborted || origin !== helperOrigin) return;
      const job = await get<Job>(`/api/jobs/${encodeURIComponent(id)}`);
      if (signal.aborted || origin !== helperOrigin) return;
      if (job.state === "queued" || job.state === "running") throw new Error("GPU progress disconnected");
      await load(origin);
      if (origin === helperOrigin) {
        if (job.state === "failed") error = job.error?.message ?? "GPU setup failed";
        if (job.state === "cancelled") phase = "GPU setup cancelled";
      }
    } catch (err) {
      if (!signal.aborted && origin === helperOrigin) {
        error = errorText(err, "Could not read GPU setup progress");
        stalled = true;
      }
    }
  }

  $effect(() => {
    const origin = helperOrigin;
    generation++;
    status = null;
    watched = null;
    phase = "";
    error = "";
    stalled = false;
    busy = false;
    licenseAccepted = false;
    if (origin) void load(origin);
  });

  $effect(() => {
    const origin = helperOrigin;
    const job = watched;
    if (!origin || !job) return;
    const abort = new AbortController();
    void watch(origin, job.id, abort.signal);
    return () => abort.abort();
  });

  async function install() {
    const origin = helperOrigin;
    if (!origin || busy || jobId || !licenseAccepted) return;
    busy = true;
    error = "";
    try {
      const job = await post<Job>("/api/gpu/setup", { accept_license: true });
      if (helperOrigin !== origin) return;
      phase = job.state === "queued" ? "Waiting for other jobs" : "Downloading GPU packages";
      watched = { id: job.id };
      licenseAccepted = false;
    } catch (err) {
      if (helperOrigin === origin) error = errorText(err, "Could not start GPU setup");
    } finally {
      if (helperOrigin === origin) busy = false;
    }
  }

  async function remove() {
    const origin = helperOrigin;
    if (!origin || busy || jobId) return;
    busy = true;
    error = "";
    try {
      await del("/api/gpu");
      if (helperOrigin === origin) await load(origin);
    } catch (err) {
      if (helperOrigin === origin) error = errorText(err, "Could not remove GPU support");
    } finally {
      if (helperOrigin === origin) busy = false;
    }
  }

  async function restart() {
    const origin = helperOrigin;
    if (!origin || busy || jobId) return;
    busy = true;
    error = "";
    try {
      await invoke("restart_gpu_helper");
      if (helperOrigin === origin) await load(origin);
    } catch (err) {
      if (helperOrigin === origin) error = errorText(err, "Could not restart the helper");
    } finally {
      if (helperOrigin === origin) busy = false;
    }
  }
</script>

<fieldset>
  <legend>GPU rendering</legend>
  {#if !helperOrigin}
    <p>Start the helper to check GPU support.</p>
  {:else if !status && !error}
    <p role="status">Checking GPU support…</p>
  {:else if status}
    {#if status.detected}<p>{status.name || "NVIDIA GPU detected"}</p>
    {:else}<p>No NVIDIA GPU detected.</p>{/if}
    {#if jobId}
      <p role="status">{phase}</p>
      <progress aria-label="GPU setup progress"></progress>
    {:else if status.restart_required}
      <p>{status.overlay === "installed" ? "Restart the helper to enable GPU rendering." : "Restart the helper to return to CPU rendering."}</p>
      <button type="button" class="primary" disabled={busy} onclick={restart}>Restart helper</button>
    {:else}
      {#if status.overlay === "broken"}<p>GPU support is incomplete. Reinstall or remove it.</p>
      {:else if status.overlay === "installed"}<p>GPU support is installed.</p>{/if}
      {#if status.overlay !== "none"}
        <button type="button" disabled={busy} onclick={remove}>Remove GPU support</button>
      {/if}
      {#if status.detected && status.overlay_dir && status.overlay !== "installed"}
        <p>GPU setup downloads about 1.73 GB and uses about 2.7 GB after installation.</p>
        <a href={status.license_url} target="_blank" rel="noopener noreferrer">Read the NVIDIA CUDA license</a>
        <label><input type="checkbox" bind:checked={licenseAccepted} disabled={busy} /> I accept the NVIDIA CUDA license</label>
        <button type="button" class="primary" disabled={!licenseAccepted || busy} onclick={install}>Install GPU support</button>
      {/if}
      {#if phase === "GPU setup cancelled"}<p role="status">{phase}</p>{/if}
    {/if}
  {/if}
  {#if error}<p role="alert">{error}</p>{/if}
  {#if stalled && helperOrigin}
    <button type="button" onclick={() => helperOrigin && load(helperOrigin)}>Reload GPU status</button>
  {/if}
</fieldset>

<style>
  fieldset { margin-block: var(--space-md); padding: var(--space-md); background: var(--surface); }
  label { display: flex; gap: var(--space); align-items: center; margin-block: var(--space); }
  progress { max-width: 100%; }
</style>
