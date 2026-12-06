<script lang="ts">
  import { onMount } from "svelte";
  import { get } from "../lib/api/client.ts";
  import type { VoicesResponse } from "../lib/api/types.ts";
  import { loadClip, playBlob } from "../lib/audition.ts";

  let engine = $state("kokoro");
  let listing = $state<VoicesResponse | null>(null);
  let loading = $state(true);
  let loadError = $state("");
  let note = $state("");
  let playing = $state<{ name: string; stop: () => void } | null>(null);
  let loadSeq = 0;
  let auditionSeq = 0;

  async function load(next = engine) {
    engine = next;
    const mine = ++loadSeq;
    auditionSeq++;
    stop();
    loading = true;
    listing = null;
    loadError = "";
    note = "";
    try {
      const result = await get<VoicesResponse>(`/api/cast/voices?engine=${encodeURIComponent(next)}`);
      if (mine === loadSeq) listing = result;
    } catch (err) {
      if (mine === loadSeq) loadError = err instanceof Error ? err.message : "Could not load voices";
    } finally {
      if (mine === loadSeq) loading = false;
    }
  }

  async function audition(name: string) {
    const mine = ++auditionSeq;
    stop();
    note = `Loading sample for ${name}…`;
    try {
      const clip = await loadClip(name, engine);
      if (mine !== auditionSeq) return;
      if (clip.kind === "queued") {
        note = `Sample queued (${clip.jobId}). Press Play again when the tray shows it done.`;
        return;
      }
      note = "";
      const player = playBlob(clip.blob, (failed) => {
        if (mine !== auditionSeq) return;
        playing = null;
        if (failed) note = `Could not play ${name}`;
      });
      playing = { name, stop: player.stop };
      await player.started;
    } catch (err) {
      if (mine === auditionSeq) note = err instanceof Error ? `Could not play ${name}: ${err.message}` : `Could not play ${name}`;
    }
  }

  function stop() {
    playing?.stop();
    playing = null;
  }

  onMount(() => {
    load();
    return () => {
      loadSeq++;
      auditionSeq++;
      stop();
    };
  });
</script>

<section aria-labelledby="voices-heading">
  <h2 id="voices-heading">Voices</h2>
  <label>Engine
    <select value={engine} onchange={(event) => load(event.currentTarget.value)}>
      <option value="kokoro">Kokoro</option>
      <option value="piper">Piper</option>
    </select>
  </label>
  <button type="button" onclick={() => load()}>Reload voices</button>
  {#if loading}<p role="status">Loading voices…</p>{/if}
  {#if loadError}<p role="alert">{loadError}</p>{/if}
  {#if note}<p role="status">{note}</p>{/if}
  {#if playing}
    <p>Playing {playing.name} <button type="button" onclick={stop}>Stop</button></p>
  {/if}
  {#if listing}
    {#if listing.sample_text}<p>Sample: {listing.sample_text}</p>{/if}
    {#if listing.note}<p>{listing.note}</p>{/if}
    {#if listing.details.length}
      <ul aria-label="Available voices">
        {#each listing.details as voice (voice.name)}
          <li>
            <strong>{voice.name}</strong> <span>{voice.locale} {voice.gender}</span>
            <button type="button" aria-label={`Play ${voice.name}`} onclick={() => audition(voice.name)}>Play</button>
          </li>
        {/each}
      </ul>
    {:else}
      <p>No voices listed for this engine.</p>
    {/if}
  {/if}
</section>

<style>
  h2 { color: var(--oxblood); }
  ul { list-style: none; padding: 0; }
  li { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space); margin-block: var(--space); }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
</style>
