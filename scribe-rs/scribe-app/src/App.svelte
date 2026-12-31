<script lang="ts">
  import { tick } from "svelte";
  import { onCloseRequested, invoke, listen, type ShellSettings } from "./lib/tauri.ts";
  import { describeState, haltView, type Halt, type HelperConnection } from "./lib/helper.ts";
  import { configure } from "./lib/api/client.ts";
  import { BooksRefresh } from "./lib/logic/books-refresh.ts";
  import { wifi, models } from "./lib/native.svelte.ts";
  import { splitJobs, jobLabel } from "./lib/logic/progress.ts";
  import { jobBookTitle } from "./lib/logic/books.ts";
  import Books from "./screens/Books.svelte";
  import JobsTray from "./screens/JobsTray.svelte";
  import HaltScreen from "./screens/Halt.svelte";
  import Setup from "./screens/Setup.svelte";
  import Settings from "./screens/Settings.svelte";
  import Voices from "./screens/Voices.svelte";
  import Licenses from "./screens/Licenses.svelte";
  import SymbolIcon from "./screens/Symbol.svelte";
  import type { SymbolName } from "./lib/symbols.ts";

  type BookView = "Books" | "Cast" | "Render" | "Validate" | "Send";
  const tools = ["Jobs", "Models", "Voices", "Settings"] as const;
  type ToolScreen = (typeof tools)[number];
  type Screen = BookView | ToolScreen | "Wizard" | "Licenses";

  const workflow: readonly { view: Exclude<BookView, "Books">; label: string; headingId: string; icon: SymbolName }[] = [
    { view: "Cast", label: "Cast", headingId: "cast-heading", icon: "record_voice" },
    { view: "Render", label: "Make audio", headingId: "render-heading", icon: "headphones" },
    { view: "Validate", label: "Check audio", headingId: "validate-heading", icon: "info" },
    { view: "Send", label: "Send to tablet", headingId: "send-heading", icon: "wifi" },
  ];

  const toolIcons: Record<ToolScreen, SymbolName> = {
    Jobs: "format_list_bulleted",
    Models: "folder",
    Voices: "record_voice",
    Settings: "settings",
  };

  const isBookView = (name: Screen): name is BookView =>
    name === "Books" || name === "Cast" || name === "Render" || name === "Validate" || name === "Send";

  const viewHeadingId: Record<BookView, string> = {
    Books: "books-heading",
    Cast: "cast-heading",
    Render: "render-heading",
    Validate: "validate-heading",
    Send: "send-heading",
  };

  let screen = $state<Screen>("Books");
  let lastBookView = $state<BookView>("Books");
  const requests = new BooksRefresh((next) => (library = next), () => isBookView(screen));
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

  let status = $state("Starting…");
  let ready = $state(false);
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

  function showTool(name: ToolScreen) {
    if (screen === name) return;
    screen = name;
    window.scrollTo(0, 0);
  }

  async function showBookView(next: BookView, focusView = false) {
    screen = next;
    lastBookView = next;
    window.scrollTo(0, 0);
    if (!focusView) return;
    await tick();
    const target =
      (next !== "Books" && !library.selected
        ? document.querySelector<HTMLElement>(".pick-book-list button") ?? document.getElementById("go-to-books")
        : null)
      ?? document.getElementById(viewHeadingId[next])
      ?? document.getElementById("active-book")
      ?? document.getElementById("workspace-content");
    target?.focus();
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
    } else if (isBookView(screen)) {
      booksVisited = true;
      lastBookView = screen;
    } else if (screen === "Voices") {
      voicesVisited = true;
    }
  });
  let returnFocus: HTMLElement | null = null;
  let quitOpen = $state(false);
  let dialog = $state<HTMLDialogElement>();
  async function stay() {
    quitOpen = false;
    await tick();
    returnFocus?.focus();
  }

  const quit = () => invoke("quit_app");

  // Native modal: focus stays inside and the browser keeps it on screen. Esc takes the safe choice (Stay).
  $effect(() => {
    if (quitOpen && dialog && !dialog.open) dialog.showModal();
    else if (!quitOpen && dialog?.open) dialog.close();
  });

  const live = $derived(splitJobs(library.jobs).live);
  const busy = $derived(live.length > 0 || wifi.active || models.downloading);
  $effect(() => {
    const off = onCloseRequested(() => {
      if (quitOpen) return;
      if (busy) {
        returnFocus = document.activeElement as HTMLElement | null;
        quitOpen = true;
        tick().then(() => document.getElementById("quit-stay")?.focus());
      } else {
        quit();
      }
    });
    off.catch(() => {}); // outside a working shell the guard is simply absent
    return () => {
      off.then((fn) => fn()).catch(() => {});
    };
  });

</script>

<a class="skip-link" href="#workspace-content">Skip to content</a>
<header class="app-bar">
  <h1>Auloud Scribe</h1>
  <div class="helper">
    <p role="status">{status}</p>
  </div>
</header>
<div class="shell" class:with-rail={ready}>
  {#if ready}
    <nav aria-label="Screens">
      <button type="button" class="motion-select" aria-current={screen === "Books" ? "page" : undefined} onclick={() => showBookView("Books")}><SymbolIcon name="menu_book" />Books</button>
      {#each workflow as item (item.view)}
        <button
          type="button"
          class="step-nav motion-select"
          aria-current={screen === item.view ? "page" : undefined}
          onclick={() => showBookView(item.view, true)}
        ><SymbolIcon name={item.icon} />{item.label}</button>
      {/each}
      <hr />
      {#each tools as name (name)}
        <button type="button" class="motion-select" aria-current={screen === name ? "page" : undefined} onclick={() => showTool(name)}><SymbolIcon name={toolIcons[name]} />{name}</button>
      {/each}
    </nav>
  {/if}
  <main id="workspace-content" tabindex="-1">
    {#if ready}
      {#if booksVisited || isBookView(screen)}
        <div hidden={!isBookView(screen)}>
          <Books
            {device}
            {requests}
            {library}
            view={isBookView(screen) ? screen : lastBookView}
            onnavigate={(next) => showBookView(next, true)}
          />
        </div>
      {/if}
      {#if voicesVisited || screen === "Voices"}<div class="view-panel" hidden={screen !== "Voices"}><Voices /></div>{/if}
    {:else if halt}<HaltScreen {halt} onretry={retry} />{/if}
    {#if !ready && screen !== "Settings" && screen !== "Licenses"}
      <button type="button" onclick={() => (screen = "Settings")}><SymbolIcon name="settings" />Settings</button>
    {/if}
    {#if screen === "Settings" || screen === "Licenses"}
      <div class="view-panel" hidden={screen !== "Settings"}>
        <Settings helperOrigin={ready ? origin : null} onsaved={(saved) => (device = saved.device)}
          onwizard={() => (screen = "Wizard")} onlicenses={() => (screen = "Licenses")} />
      </div>
    {/if}
    {#if screen === "Licenses"}
      <div class="view-panel">
        <Licenses onback={() => (screen = "Settings")} />
      </div>
    {/if}
    {#key setupKey}
      <Setup page={ready && (screen === "Wizard" || screen === "Models") ? screen : null}
        showRecovery={ready && screen === "Books"} onresume={() => (screen = "Wizard")}
        onclose={() => (screen = "Books")} />
    {/key}
    {#if wifi.note && (screen !== "Send" || library.selected !== wifi.book)}
      <p role="status">Wi-Fi · {wifi.title} · {wifi.note}</p>
    {/if}
    {#if wifi.active && wifi.cancellable}
      <button type="button" disabled={wifi.cancelling} onclick={() => wifi.cancel()}>Cancel Wi-Fi send</button>
    {/if}
    {#if ready}<JobsTray {library} refresh={() => requests.refreshJobs()} expanded={screen === "Jobs"} />{/if}
  </main>
</div>

  <dialog bind:this={dialog} aria-labelledby="quit-heading" aria-describedby="quit-body" oncancel={(e) => { e.preventDefault(); stay(); }}>
    {#if quitOpen}
      <h3 id="quit-heading">Quit with running jobs?</h3>
      <div id="quit-body">
        {#if !busy}
          <p>No running jobs anymore. Quitting is safe.</p>
        {:else}
          <p>Audio jobs keep running after Scribe closes. Other jobs may stop.</p>
          <ul>
            {#if wifi.active}<li>Wi-Fi send for {wifi.title} will stop.</li>{/if}
            {#if models.downloading}<li>Model download will stop.</li>{/if}
            {#each live as job (job.id)}
              <li>{jobLabel(job)}: {jobBookTitle(library.books, job)}</li>
            {/each}
          </ul>
        {/if}
      </div>
      <button type="button" onclick={quit}>Quit</button>
      <button type="button" id="quit-stay" onclick={stay}>Stay</button>
    {/if}
  </dialog>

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
  nav button {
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
  }
  nav button.step-nav { padding-inline-start: var(--space-md); }
  @media (hover: hover) {
    nav button:hover { background: var(--surface-container-high); }
  }
  nav button[aria-current="page"] {
    color: var(--on-primary-container);
    background: var(--primary-container);
  }
  nav hr { width: 100%; margin: var(--space) 0; border: 0; border-top: 1px solid var(--surface-variant); }
  @media (max-width: 50rem) {
    .shell.with-rail { grid-template-columns: minmax(0, 1fr); }
    nav { position: static; display: flex; flex-wrap: wrap; overflow: visible; max-block-size: none; }
    nav button.step-nav { padding-inline-start: var(--space); }
    nav hr { display: none; }
  }
</style>
