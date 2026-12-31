<script lang="ts">
  import { onDestroy } from "svelte";
  import { authedFetch, post } from "../lib/api/client.ts";
  import type { SpeechFinding } from "../lib/api/types.ts";
  import { playBlob } from "../lib/audition.ts";
  import SymbolIcon from "./Symbol.svelte";

  let { base, pending, ondecided }: { base: string; pending: SpeechFinding[]; ondecided: (id: string) => void } = $props();
  const reasons: Record<string, string> = {
    silence: "Nearly silent", clipping: "Clipping", too_short: "Unusually short",
    too_long: "Unusually long", gap: "Long gap", level_jump: "Sudden volume change",
    synthesis_failed: "Speech missing. This take contains silence.",
  };
  let busy = $state(false);
  let note = $state("");
  let playing = $state<{ id: string; stop: () => void } | null>(null);
  let alive = true;
  onDestroy(() => {
    alive = false;
    playing?.stop();
  });

  async function act(id: string, action: "listen" | "accept" | "retry") {
    const url = `${base}/speech/${id}/${action}`;
    busy = true;
    note = "";
    playing?.stop();
    try {
      if (action === "listen") {
        const response = await authedFetch(url, { method: "POST" });
        if (!response.ok) throw new Error("This preview is no longer available.");
        const clip = await response.blob();
        if (!alive) return;
        const player = playBlob(clip, (failed) => {
          playing = null;
          if (failed) note = "Could not play this sentence.";
        });
        playing = { id, stop: player.stop };
      } else {
        await post(url);
        ondecided(id);
        note = action === "retry" ? "Retry queued for the next render." : "Take accepted.";
      }
    } catch (error) {
      note = error instanceof Error ? error.message : "Could not review this sentence.";
    } finally {
      busy = false;
    }
  }
</script>

<section aria-labelledby="speech-heading">
  <h4 id="speech-heading">Review speech ({pending.length})</h4>
  <p>Accept each take or retry it once. Resume the job in Jobs to finish the export.</p>
  {#if note}<p role="status">{note}</p>{/if}
  {#each pending.slice(0, 10) as row (row.id)}
    <article>
      <strong>Chapter {row.chapter}, sentence {row.sid}</strong>
      <p>{row.failure ? "Failure" : "Warning"} &middot; {row.reasons.map((r) => reasons[r] ?? r).join(", ")}</p>
      <p>{row.text}</p>
      {#if playing?.id === row.id}
        <button onclick={playing.stop}><SymbolIcon name="stop" />Stop</button>
      {:else}
        <button disabled={busy} onclick={() => act(row.id, "listen")}><SymbolIcon name="play_arrow" />Listen</button>
      {/if}
      <button disabled={busy} onclick={() => act(row.id, "accept")}>{row.failure ? "Accept silence" : "Accept take"}</button>
      {#if !row.retried}
        <button disabled={busy} onclick={() => act(row.id, "retry")}>Retry sentence</button>
      {:else}
        <span>Retry used</span>
      {/if}
    </article>
  {/each}
</section>

<style>
  article {
    border-block-start: 1px solid var(--outline);
    padding-block: var(--space-md);
    overflow-wrap: anywhere;
  }
</style>
