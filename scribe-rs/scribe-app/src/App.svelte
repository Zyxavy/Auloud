<script lang="ts">
  import { invoke, listen, type ShellSettings } from "./lib/tauri.ts";
  import { describeState, haltView, type Halt, type HelperConnection } from "./lib/helper.ts";
  import { configure } from "./lib/api/client.ts";
  import Books from "./screens/Books.svelte";
  import JobsTray from "./screens/JobsTray.svelte";
  import HaltScreen from "./screens/Halt.svelte";
  import Setup from "./screens/Setup.svelte";
  import Settings from "./screens/Settings.svelte";
  import Voices from "./screens/Voices.svelte";
  import Licenses from "./screens/Licenses.svelte";

  let status = $state("Starting the helper");
  let ready = $state(false);
  // Screens in nav order (egui Screen::all); later tasks append entries here.
  const screens = ["Books", "Jobs", "Models", "Voices", "Settings"] as const;
  let screen = $state<(typeof screens)[number] | "Wizard" | "Licenses">("Books");
  let device = $state<ShellSettings["device"]>("auto");
  let origin = $state<string | null>(null);
  let booksVisited = $state(false);
  let voicesVisited = $state(false);
  let setupKey = $state(0);
  let wizardPending = false;
  let initialized = false;
  let halt = $state<Halt | null>(null);

  async function refresh() {
    if (!initialized) return;
    try {
      const conn = await invoke<HelperConnection>("helper_connection");
      status = describeState(conn);
      ready = conn.state === "running";
      halt = haltView(conn);
      if (ready) {
        configure(conn);
        origin = conn.base_url;
        if (wizardPending) {
          wizardPending = false;
          screen = "Wizard";
        }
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
      if (halt) setupKey++;
      await invoke("restart_helper");
      await refresh();
    } catch {
      ready = false;
      status = "Could not read the helper state";
    }
  }

  $effect(() => {
    const unlisten = listen("helper-state", refresh);
    Promise.allSettled([
      invoke<ShellSettings>("shell_settings"),
      invoke<boolean>("setup_needed"),
    ]).then(([settings, setup]) => {
      if (settings.status === "fulfilled") device = settings.value.device;
      wizardPending = setup.status === "fulfilled" && setup.value;
      initialized = true;
      refresh();
    });
    return () => {
      unlisten.then((off) => off());
    };
  });
  $effect(() => {
    if (!ready) {
      booksVisited = false;
      voicesVisited = false;
    } else if (screen === "Books") {
      booksVisited = true;
    } else if (screen === "Voices") {
      voicesVisited = true;
    }
  });
</script>

<main>
  <h1>Auloud Scribe</h1>
  <p role="status">{status}</p>
  <button type="button" onclick={retry}>Restart helper</button>
  {#if ready}
    <nav aria-label="Screens">
      {#each screens as name (name)}
        <button type="button" aria-current={screen === name ? "page" : undefined} onclick={() => (screen = name)}>{name}</button>
      {/each}
    </nav>
    {#if booksVisited || screen === "Books"}<div hidden={screen !== "Books"}><Books {device} /></div>{/if}
    {#if voicesVisited || screen === "Voices"}<div hidden={screen !== "Voices"}><Voices /></div>{/if}
    <JobsTray expanded={screen === "Jobs"} />
  {:else if halt}<HaltScreen {halt} onretry={retry} />{/if}
  {#if !ready && screen !== "Settings" && screen !== "Licenses"}
    <button type="button" onclick={() => (screen = "Settings")}>Settings</button>
  {/if}
  {#if screen === "Settings" || screen === "Licenses"}
    <div hidden={screen !== "Settings"}>
      <Settings helperOrigin={ready ? origin : null} onsaved={(saved) => (device = saved.device)}
        onwizard={() => (screen = "Wizard")} onlicenses={() => (screen = "Licenses")} />
    </div>
  {/if}
  {#if screen === "Licenses"}
    <Licenses onback={() => (screen = "Settings")} />
  {/if}
  {#key setupKey}
    <Setup page={ready && (screen === "Wizard" || screen === "Models") ? screen : null} {device}
      onsaved={(saved) => (device = saved.device)} onclose={() => { if (screen === "Wizard") screen = "Books"; }} />
  {/key}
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
