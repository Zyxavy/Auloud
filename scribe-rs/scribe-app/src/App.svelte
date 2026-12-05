<script lang="ts">
  import { invoke } from "@tauri-apps/api/core";
  import { listen } from "@tauri-apps/api/event";
  import { describeState, type HelperConnection } from "./lib/helper.ts";

  let status = $state("Starting the helper");

  async function refresh() {
    try {
      status = describeState(await invoke<HelperConnection>("helper_connection"));
    } catch {
      // The error text is dropped on purpose: it could echo connection data.
      status = "Could not read the helper state";
    }
  }

  async function retry() {
    await invoke("restart_helper");
  }

  $effect(() => {
    refresh();
    const unlisten = listen("helper-state", refresh);
    return () => {
      unlisten.then((off) => off());
    };
  });
</script>

<main>
  <h1>Auloud Scribe</h1>
  <p role="status">{status}</p>
  <button type="button" onclick={retry}>Restart helper</button>
</main>

<style>
  main {
    padding: calc(var(--space) * 3);
  }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
</style>
