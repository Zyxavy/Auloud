<script lang="ts">
  import { invoke, listen } from "./lib/tauri.ts";
  import { describeState, type HelperConnection } from "./lib/helper.ts";
  import { configure } from "./lib/api/client.ts";
  import Books from "./screens/Books.svelte";

  let status = $state("Starting the helper");
  let ready = $state(false);

  async function refresh() {
    try {
      const conn = await invoke<HelperConnection>("helper_connection");
      status = describeState(conn);
      ready = conn.state === "running";
      if (ready) configure(conn);
    } catch {
      ready = false;
      // The error text is dropped on purpose: it could echo connection data.
      status = "Could not read the helper state";
    }
  }

  async function retry() {
    try {
      await invoke("restart_helper");
    } catch {
      ready = false;
      status = "Could not read the helper state";
    }
  }

  $effect(() => {
    const unlisten = listen("helper-state", refresh);
    refresh();
    return () => {
      unlisten.then((off) => off());
    };
  });
</script>

<main>
  <h1>Auloud Scribe</h1>
  <p role="status">{status}</p>
  <button type="button" onclick={retry}>Restart helper</button>
  {#if ready}<Books />{/if}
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
