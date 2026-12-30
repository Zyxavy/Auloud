<script lang="ts">
  import { tick } from "svelte";
  import { invoke, listen, type ShellSettings } from "./lib/tauri.ts";
  import { describeState, haltView, type Halt, type HelperConnection } from "./lib/helper.ts";
  import { configure } from "./lib/api/client.ts";
  import { BooksRefresh } from "./lib/logic/books-refresh.ts";
  import Books from "./screens/Books.svelte";
  import JobsTray from "./screens/JobsTray.svelte";
  import HaltScreen from "./screens/Halt.svelte";
  import Setup from "./screens/Setup.svelte";
  import Settings from "./screens/Settings.svelte";
  import Voices from "./screens/Voices.svelte";
  import Licenses from "./screens/Licenses.svelte";

  const requests = new BooksRefresh((next) => (library = next), () => screen === "Books");
  let library = $state.raw(requests.snapshot);

  $effect(() => {
    if (!ready) return;
    requests.poll();
    const timer = setInterval(() => requests.poll(), 2000);
    return () => {
      clearInterval(timer);
      requests.stop();
    };
  });

  let status = $state("Starting the helper");
  let ready = $state(false);
  const tools = ["Jobs", "Models", "Voices", "Settings"] as const;
  const workflow = [
    ["Cast", "cast-heading"],
    ["Make audio", "render-heading"],
    ["Check audio", "validate-heading"],
    ["Send to tablet", "send-heading"],
  ] as const;
  let screen = $state<"Books" | (typeof tools)[number] | "Wizard" | "Licenses">("Books");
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

  function show(name: "Books" | (typeof tools)[number]) {
    if (screen === name) return;
    screen = name;
    window.scrollTo(0, 0);
  }

  async function goToBookSection(event: MouseEvent, id: string) {
    event.preventDefault();
    screen = "Books";
    await tick();
    const target = document.getElementById(id)
      ?? document.querySelector<HTMLElement>('#book-list input[type="radio"]')
      ?? document.getElementById("add-book");
    target?.scrollIntoView({ block: "nearest" });
    target?.focus({ preventScroll: true });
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

<a class="skip-link" href="#workspace-content">Skip to content</a>
<header class="app-bar">
  <h1>Auloud Scribe</h1>
  <div class="helper">
    <p role="status">{status}</p>
    <button type="button" onclick={retry}>Restart helper</button>
  </div>
</header>
<div class="shell" class:with-rail={ready}>
  {#if ready}
    <nav aria-label="Screens">
      <button type="button" aria-current={screen === "Books" ? "page" : undefined} onclick={() => show("Books")}>Books</button>
      {#each workflow as [label, id] (id)}
        <a href={`#${id}`} onclick={(event) => goToBookSection(event, id)}>{label}</a>
      {/each}
      <hr />
      {#each tools as name (name)}
        <button type="button" aria-current={screen === name ? "page" : undefined} onclick={() => show(name)}>{name}</button>
      {/each}
    </nav>
  {/if}
  <main id="workspace-content" tabindex="-1">
    {#if ready}
      {#if booksVisited || screen === "Books"}<div hidden={screen !== "Books"}><Books {device} {requests} {library} /></div>{/if}
      {#if voicesVisited || screen === "Voices"}<div hidden={screen !== "Voices"}><Voices /></div>{/if}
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
      <Setup page={ready && (screen === "Wizard" || screen === "Models") ? screen : null} {device} helperOrigin={ready ? origin : null}
        onsaved={(saved) => (device = saved.device)} onclose={() => { if (screen === "Wizard") screen = "Books"; }} />
    {/key}
    {#if ready}<JobsTray {library} refresh={() => requests.refreshJobs()} expanded={screen === "Jobs"} />{/if}
  </main>
</div>

<style>
  .skip-link {
    position: absolute;
    z-index: 1;
    inset-block-start: var(--space);
    inset-inline-start: var(--space);
    padding: var(--space) var(--space-md);
    border-radius: var(--control-radius);
    background: var(--surface);
  }
  .skip-link:not(:focus) { clip-path: inset(50%); }
  .app-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: var(--space);
    min-block-size: 4rem;
    padding: var(--space) var(--space-lg);
    background: var(--background);
    border-bottom: 1px solid var(--surface-variant);
  }
  .app-bar h1, .helper p { margin: 0; }
  .helper {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: var(--space);
    color: var(--on-surface-variant);
    font-size: 0.875rem;
  }
  .shell {
    display: grid;
    align-items: start;
    gap: var(--space-lg);
    padding: var(--space-lg);
  }
  .shell.with-rail { grid-template-columns: 11rem minmax(0, 1fr); }
  main { min-inline-size: 0; max-inline-size: 85rem; }
  nav {
    position: sticky;
    top: var(--space-md);
    display: grid;
    gap: var(--space-xs);
    max-block-size: calc(100dvh - var(--space-xl));
    overflow-y: auto;
    overscroll-behavior: contain;
    padding: var(--space);
    border: 1px solid var(--surface-variant);
    border-radius: var(--radius);
    background: var(--surface);
  }
  nav button, nav a {
    display: flex;
    align-items: center;
    min-block-size: 2.5rem;
    padding: var(--space-xs) var(--space);
    border: 1px solid transparent;
    border-radius: var(--control-radius);
    background: transparent;
    color: var(--on-surface-variant);
    font: 500 0.875rem/1.25rem var(--body-font);
    text-align: start;
    text-decoration: none;
  }
  nav a { padding-inline-start: var(--space-md); }
  @media (hover: hover) {
    nav :is(button, a):hover { background: var(--surface-container-high); }
  }
  nav button[aria-current="page"] {
    color: var(--on-primary-container);
    background: var(--primary-container);
  }
  nav hr { width: 100%; margin: var(--space) 0; border: 0; border-top: 1px solid var(--surface-variant); }
  @media (max-width: 50rem) {
    .shell.with-rail { grid-template-columns: minmax(0, 1fr); }
    nav { position: static; display: flex; flex-wrap: wrap; overflow: visible; max-block-size: none; }
    nav a { padding-inline-start: var(--space); }
    nav hr { display: none; }
  }
</style>
