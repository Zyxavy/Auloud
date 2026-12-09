<script lang="ts">
  import { tick } from "svelte";
  import { invoke, type ShellSettings } from "../lib/tauri.ts";
  import Models from "./Models.svelte";
  import GpuPanel from "./GpuPanel.svelte";

  let { page, device, helperOrigin, onsaved, onclose }: {
    page: "Wizard" | "Models" | null;
    device: ShellSettings["device"];
    helperOrigin: string | null;
    onsaved: (settings: ShellSettings) => void;
    onclose: () => void;
  } = $props();
  let step = $state<"welcome" | "models" | "device">("welcome");
  let choice = $state<ShellSettings["device"]>("auto");
  let saving = $state(false);
  let error = $state("");
  let heading = $state<HTMLHeadingElement>();
  let modelsVisited = $state(false);
  const showModels = $derived(page === "Models" || (page === "Wizard" && step === "models"));

  $effect(() => {
    if (showModels) modelsVisited = true;
  });

  $effect(() => {
    if (page !== "Wizard") {
      step = "welcome";
      error = "";
    } else {
      choice = device;
    }
  });

  async function go(next: typeof step) {
    if (saving) return;
    step = next;
    await tick();
    heading?.focus();
  }

  async function finish() {
    if (saving) return;
    saving = true;
    error = "";
    try {
      const settings = await invoke<ShellSettings>("shell_settings");
      onsaved(await invoke<ShellSettings>("save_shell_settings", { input: { ...settings, device: choice } }));
      onclose();
    } catch (err) {
      error = typeof err === "string" ? err : "Could not save the default device";
    } finally {
      saving = false;
    }
  }
</script>

<div hidden={page === null} role={page === "Wizard" ? "region" : undefined} aria-label={page === "Wizard" ? "First-run setup" : undefined}>
  {#if page === "Wizard"}
    {#key step}
      <h2 bind:this={heading} tabindex="-1">
        {step === "welcome" ? "Welcome to Auloud Scribe" : step === "models" ? "Set up Kokoro models" : "Choose a device"}
      </h2>
    {/key}
    {#if step === "welcome"}
      <p>Add an ebook, draft it, make audio, then send it to your tablet.</p>
    {:else if step === "models"}
      <p>Download both Kokoro files or select local copies. Scribe verifies each file before installing it.</p>
    {:else}
      <label>Default device
        <select bind:value={choice} disabled={saving}>
          <option value="auto">auto</option>
          <option value="cpu">cpu</option>
          <option value="cuda">cuda</option>
        </select>
      </label>
      <GpuPanel {helperOrigin} />
      {#if error}<p role="alert">{error}</p>{/if}
    {/if}
  {/if}
  {#if modelsVisited}
    <div hidden={!showModels}><Models offerTestSample={page === "Wizard" && step === "models"} /></div>
  {/if}
  {#if page === "Wizard"}
    <div class="actions">
      {#if step === "welcome"}
        <button type="button" class="primary" onclick={() => go("models")}>Continue</button>
      {:else if step === "models"}
        <button type="button" onclick={() => go("welcome")}>Back</button>
        <button type="button" class="primary" onclick={() => go("device")}>Next</button>
      {:else}
        <button type="button" disabled={saving} onclick={() => go("models")}>Back</button>
        <button type="button" class="primary" disabled={saving} onclick={finish}>Finish</button>
      {/if}
      <button type="button" disabled={saving} onclick={onclose}>Skip</button>
    </div>
  {/if}
</div>

<style>
  .actions { display: flex; flex-wrap: wrap; gap: var(--space); margin-block: var(--space); }
</style>
