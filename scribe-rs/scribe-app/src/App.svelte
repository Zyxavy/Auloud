<script lang="ts">
  import { invoke, listen, type ShellSettings } from "./lib/tauri.ts";
  import { describeState, haltView, type Halt, type HelperConnection } from "./lib/helper.ts";
  import { configure } from "./lib/api/client.ts";
  import Books from "./screens/Books.svelte";
  import JobsTray from "./screens/JobsTray.svelte";
  import HaltScreen from "./screens/Halt.svelte";
  import Models from "./screens/Models.svelte";
  import Settings from "./screens/Settings.svelte";
  import Voices from "./screens/Voices.svelte";

  let status = $state("Starting the helper");
  let ready = $state(false);
  // Screens in nav order (egui Screen::all); later tasks append entries here.
  const screens = ["Books", "Jobs", "Models", "Voices", "Settings"] as const;
  let screen = $state<(typeof screens)[number]>("Books");
  let device = $state<ShellSettings["device"]>("auto");
  let origin = $state<string | null>(null);
  let modelsVisited = $state(false);
  let halt = $state<Halt | null>(null);

  async function refresh() {
    try {
      const conn = await invoke<HelperConnection>("helper_connection");
      status = describeState(conn);
      ready = conn.state === "running";
      halt = haltView(conn);
      if (ready) {
        configure(conn);
        origin = conn.base_url;
      }
    } catch {
      ready = false;
      halt = null;
      // The error text is dropped on purpose: it could echo connection data.
      status = "Could not read the helper state";
    }
  }

  async function retry() {
    try {
      if (halt) modelsVisited = false;
      await invoke("restart_helper");
      await refresh();
    } catch {
      ready = false;
      status = "Could not read the helper state";
    }
  }

  $effect(() => {
    const unlisten = listen("helper-state", refresh);
    refresh();
    invoke<ShellSettings>("shell_settings").then((saved) => { device = saved.device; }, () => {});
    return () => {
      unlisten.then((off) => off());
    };
  });
</script>

<main>
  <h1>Auloud Scribe</h1>
  <p role="status">{status}</p>
  <button type="button" onclick={retry}>Restart helper</button>
  {#if ready}
    <nav aria-label="Screens">
      {#each screens as name (name)}
        <button type="button" aria-current={screen === name ? "page" : undefined} onclick={() => {
          screen = name;
          if (name === "Models") modelsVisited = true;
        }}>{name}</button>
      {/each}
    </nav>
    {#if screen === "Books"}<Books {device} />{/if}
    {#if screen === "Voices"}<Voices />{/if}
    <JobsTray expanded={screen === "Jobs"} />
  {:else if halt}<HaltScreen {halt} onretry={retry} />{/if}
  {#if !ready && screen !== "Settings"}
    <button type="button" onclick={() => (screen = "Settings")}>Settings</button>
  {/if}
  {#if screen === "Settings"}
    <Settings helperOrigin={ready ? origin : null} onsaved={(saved) => (device = saved.device)} />
  {/if}
  {#if modelsVisited}
    <div hidden={!ready || screen !== "Models"}><Models /></div>
  {/if}
</main>

<style>
  main {
    padding: calc(var(--space) * 3);
  }
  nav {
    display: flex;
    gap: var(--space);
    margin-block: var(--space);
  }
  button[aria-current="page"] {
    background: var(--oxblood);
    color: var(--paper);
  }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
</style>
