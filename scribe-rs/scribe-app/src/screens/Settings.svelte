<script lang="ts">
  import { onMount } from "svelte";
  import { get, put } from "../lib/api/client.ts";
  import type { Settings as HelperSettings } from "../lib/api/types.ts";
  import { invoke, type ShellSettings } from "../lib/tauri.ts";

  let { helperOrigin, onsaved, onwizard, onlicenses }: {
    helperOrigin: string | null;
    onsaved: (saved: ShellSettings) => void;
    onwizard: () => void;
    onlicenses: () => void;
  } = $props();
  let form = $state<ShellSettings | null>(null);
  let shellNote = $state("");
  let shellError = $state("");
  let saving = $state(false);
  let helper = $state<HelperSettings | null>(null);
  let helperError = $state("");
  let updating = $state(false);

  async function loadShell() {
    shellError = "";
    try {
      form = await invoke<ShellSettings>("shell_settings");
    } catch {
      shellError = "Could not read desktop settings";
    }
  }

  async function save(event: SubmitEvent) {
    event.preventDefault();
    if (!form || saving) return;
    shellError = "";
    shellNote = "";
    saving = true;
    try {
      const saved = await invoke<ShellSettings>("save_shell_settings", { input: { ...form } });
      form = saved;
      onsaved(saved);
      shellNote = helperOrigin
        ? "Saved. Reopen Scribe to apply changes to the workspace or helper path."
        : "Saved. Select Retry to start the helper.";
    } catch (err) {
      shellError = typeof err === "string" ? err : "Could not save desktop settings";
    } finally {
      saving = false;
    }
  }

  async function loadHelper(origin: string) {
    helperError = "";
    try {
      const saved = await get<HelperSettings>("/api/settings");
      if (helperOrigin === origin) helper = saved;
    } catch (err) {
      if (helperOrigin === origin) helperError = err instanceof Error ? err.message : "Could not read render settings";
    }
  }

  async function keepAwake(event: Event) {
    if (!helper || !helperOrigin || updating) return;
    const box = event.currentTarget as HTMLInputElement;
    const origin = helperOrigin;
    updating = true;
    helperError = "";
    try {
      const saved = await put<HelperSettings>("/api/settings", { keep_awake: box.checked });
      if (helperOrigin === origin) helper = saved;
    } catch (err) {
      if (helperOrigin === origin) {
        box.checked = helper.keep_awake;
        helperError = err instanceof Error ? err.message : "Could not save keep-awake";
      }
    } finally {
      updating = false;
    }
  }

  onMount(() => { loadShell(); });
  $effect(() => {
    helper = null;
    const origin = helperOrigin;
    if (origin) loadHelper(origin);
  });
</script>

<section aria-labelledby="settings-heading">
  <h2 id="settings-heading">Settings</h2>
  {#if form}
    <form onsubmit={save}>
      <fieldset disabled={saving}>
        <legend>Desktop</legend>
        <label>Workspace <input bind:value={form.workspace} required /></label>
        <label>Default render device
          <select bind:value={form.device}>
            <option value="auto">auto</option>
            <option value="cpu">cpu</option>
            <option value="cuda">cuda</option>
          </select>
        </label>
        <label>Helper path <input bind:value={form.helper_path} placeholder="Discover automatically" /></label>
        <button type="submit">Save desktop settings</button>
      </fieldset>
    </form>
  {:else if shellError}
    <button type="button" onclick={loadShell}>Reload desktop settings</button>
  {:else}
    <p>Loading desktop settings…</p>
  {/if}
  {#if shellError}<p role="alert">{shellError}</p>{/if}
  {#if shellNote}<p role="status">{shellNote}</p>{/if}
  <fieldset>
    <legend>Rendering</legend>
    {#if helper}
      <label><input type="checkbox" checked={helper.keep_awake} disabled={updating} onchange={keepAwake} /> Keep awake during renders</label>
    {:else if helperOrigin && helperError}
      <button type="button" onclick={() => helperOrigin && loadHelper(helperOrigin)}>Reload render settings</button>
    {:else if helperOrigin}
      <p>Loading render settings…</p>
    {:else}
      <p>Keep-awake is available when the helper is running.</p>
    {/if}
    {#if helperError && helperOrigin}<p role="alert">{helperError}</p>{/if}
  </fieldset>
  <button type="button" disabled={!helperOrigin} onclick={onwizard}>First-run wizard</button>
  <button type="button" onclick={onlicenses}>Licenses</button>
</section>

<style>
  h2 { color: var(--oxblood); }
  fieldset { margin-block: var(--space); }
  label { display: flex; flex-wrap: wrap; gap: var(--space); align-items: center; margin-block: var(--space); }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
</style>
