<script lang="ts">
  import { ApiError, get, patch } from "../lib/api/client.ts";
  import type { CastImpact, CastPayload, PatchResult, VoicesResponse } from "../lib/api/types.ts";
  import { loadClip, playBlob } from "../lib/audition.ts";
  import Overrides from "./Overrides.svelte";
  import Report from "./Report.svelte";
  import SymbolIcon from "./Symbol.svelte";
  import { formatVoiceLabel } from "../lib/logic/voices.ts";
  import { formatSpeakerName, formatSpeakerRole, AUDITION_ENGINE, mergeVoiceOptions, parseSpeed, speakerOptions } from "../lib/logic/cast.ts";

  // Parent keys this component by book, so one instance serves one book.
  let { bookId }: { bookId: string } = $props();

  let cast = $state<CastPayload | null>(null);
  let catalog = $state<VoicesResponse>();
  const details = $derived(new Map(catalog?.details?.map(d => [d.name, d])));
  const voiceLabel = (id: string) => formatVoiceLabel(id, details.get(id));
  let note = $state("");
  let conflict = $state(false);
  let showMinor = $state(false);
  let reportRevision = $state(0);
  let speedEdits = $state<Record<string, string>>({});
  let playing = $state<{ voice: string; stop: () => void } | null>(null);
  let impact = $state<CastImpact | null>(null);
  let review: HTMLDialogElement;
  let alive = true;
  let writes: Promise<void> = Promise.resolve();
  const inFlight = new Set<string>(); // set_speed writes not yet answered
  let auditionSeq = 0;

  const base = $derived(`/api/books/${encodeURIComponent(bookId)}/cast`);
  const options = $derived(cast ? mergeVoiceOptions(cast.stats.map((s) => s.voice), catalog?.voices ?? []) : []);
  const castRows = $derived([...(cast?.stats ?? [])].sort((a, b) => Number(b.kind === "narrator") - Number(a.kind === "narrator")));

  function adopt(next: CastPayload) {
    cast = next;
    speedEdits = Object.fromEntries(next.stats.map((s) => [s.character, String(s.speed)]));
  }

  async function load() {
    note = "";
    conflict = false;
    try {
      const next = await get<CastPayload>(base);
      if (!alive) return;
      adopt(next);
      // Dropdown options are best effort: the table renders from the cast alone.
      get<VoicesResponse>(`/api/cast/voices?engine=${AUDITION_ENGINE}`).then((r) => alive && (catalog = r), () => {});
    } catch (err) {
      if (alive) note = err instanceof Error ? err.message : "Could not load the cast";
    }
  }

  $effect(() => {
    load();
    return () => {
      alive = false;
      review?.close("cancel");
      playing?.stop();
    };
  });

  /** One atomic PATCH. Writes queue so each sends the newest mtime; a stale mtime is a conflict, not a failure. */
  function send(op: unknown, reviewedAt?: number): Promise<void> {
    writes = writes.then(async () => {
      if (!alive || !cast) return;
      try {
        const body = { ops: [op], expected_mtime: reviewedAt ?? cast.mtime };
        if (cast.impact_preview) {
          impact = await patch<CastImpact>(base + "?preview=true", body);
          if (!alive) return;
          if (impact.sentences) {
            review.returnValue = "cancel";
            review.showModal();
            await new Promise<void>((resolve) => review.addEventListener("close", () => resolve(), { once: true }));
            if (!alive || review.returnValue !== "save") {
              if (alive) adopt(cast);
              return;
            }
          }
        }
        const done = await patch<PatchResult>(base, body);
        if (!alive) return;
        adopt(done);
        reportRevision++;
        const chapters = done.affected?.chapters;
        note = chapters?.length
          ? `Cast changes saved. Make audio again for ${chapters.length === 1 ? "chapter" : "chapters"} ${chapters.join(", ")}.`
          : "Cast changes saved.";
        conflict = false;
      } catch (err) {
        if (!alive) return;
        note = err instanceof Error ? err.message : "Could not save the cast";
        // Typed speed edits stay on screen; Reload is explicit.
        conflict = err instanceof ApiError && err.rule === "conflict";
      }
    });
    return writes;
  }

  async function setVoice(character: string, event: Event) {
    const select = event.currentTarget as HTMLSelectElement;
    await send({ op: "set_voice", character, voice: select.value });
    // A failed write leaves the old voice in the cast: show it, not the rejected pick.
    select.value = cast?.stats.find((s) => s.character === character)?.voice ?? select.value;
  }

  function commitSpeed(character: string, current: number) {
    const parsed = parseSpeed(speedEdits[character] ?? "");
    if (!parsed.ok) note = parsed.error;
    else if (parsed.value !== current && !inFlight.has(`${character}:${parsed.value}`)) {
      // Enter then blur fire back to back: send the same value once.
      const key = `${character}:${parsed.value}`;
      inFlight.add(key);
      send({ op: "set_speed", character, speed: parsed.value }).finally(() => inFlight.delete(key));
    }
  }

  async function setFirstPerson(event: Event) {
    const select = event.currentTarget as HTMLSelectElement;
    await send({ op: "set_first_person", value: select.value });
    select.value = cast?.first_person ?? select.value;
  }

  async function audition(voice: string) {
    playing?.stop();
    note = "";
    const mine = ++auditionSeq;
    try {
      const clip = await loadClip(voice, AUDITION_ENGINE);
      if (!alive || mine !== auditionSeq) return; // a newer Play superseded this fetch
      if (clip.kind === "queued") {
        note = `sample queued (${clip.jobId}): press Play again when the tray shows it done`;
        return;
      }
      const player = playBlob(clip.blob, (failed) => {
        playing = null;
        if (failed && alive) note = `Could not play ${voiceLabel(voice)}`;
      });
      playing = { voice, stop: player.stop };
      await player.started;
    } catch (err) {
      if (alive) note = err instanceof Error ? `Could not play ${voiceLabel(voice)}: ${err.message}` : `Could not play ${voiceLabel(voice)}`;
    }
  }
</script>

<dialog bind:this={review} aria-labelledby="impact-heading">
  <h2 id="impact-heading">Review cast change</h2>
  {#if impact}
    <p>{impact.sentences} {impact.sentences === 1 ? "sentence changes" : "sentences change"} in
      {impact.chapters.length === 1 ? "chapter" : "chapters"} {impact.chapters.join(", ")}.</p>
    {#if impact.requests === null}
      <p>Install the voice models for a synthesis estimate.</p>
    {:else if impact.requests === 0}
      <p>All speech is cached. Only chapter assembly is needed.</p>
    {:else}
      <p>{impact.requests} new speech {impact.requests === 1 ? "request" : "requests"} across those chapters.
        {#if impact.estimated_seconds !== null}About {Math.ceil(impact.estimated_seconds)} seconds of synthesis.{/if}</p>
    {/if}
    <p>Make audio updates only the chapters you select.</p>
  {/if}
  <form method="dialog">
    <button value="cancel">Cancel</button>
    <button value="save">Save cast change</button>
  </form>
</dialog>

<section class="cast" aria-labelledby="cast-heading">
  <h3 id="cast-heading" tabindex="-1">Cast</h3>
  {#if note}<p role="status">{note}</p>{/if}
  {#if conflict}<button type="button" onclick={load}>Reload their version</button>{/if}
  {#if playing}
    <p><span class="on-air">On air</span> playing {voiceLabel(playing.voice)} <button type="button" onclick={() => playing?.stop()}><SymbolIcon name="stop" />Stop</button></p>
  {/if}

  {#if !cast}
    {#if note}<button type="button" onclick={load}>Retry</button>{:else}<p>Loading cast…</p>{/if}
  {:else}
    <div role="table" aria-label="Cast">
      <div role="row" class="row head">
        <span role="columnheader">Character</span>
        <span role="columnheader">Voice</span>
        <span role="columnheader">Speed</span>
        <span role="columnheader">Lines</span>
        <span role="columnheader">Audition</span>
      </div>
      {#each castRows as stat (stat.character)}
        <div role="row" class="row">
          <span role="cell" class="cue">{formatSpeakerName(stat.character)}{#if formatSpeakerRole(stat.kind)} · {formatSpeakerRole(stat.kind)}{/if}</span>
          <span role="cell">
            <span class="compact-label" aria-hidden="true">Voice</span>
            <select aria-label={`Voice for ${formatSpeakerName(stat.character)}`} value={stat.voice} onchange={(e) => setVoice(stat.character, e)}>
              {#each options as voice (voice)}<option value={voice}>{voiceLabel(voice)}</option>{/each}
            </select>
          </span>
          <span role="cell">
            <span class="compact-label" aria-hidden="true">Speed</span>
            <input
              aria-label={`Speed for ${formatSpeakerName(stat.character)}`}
              bind:value={speedEdits[stat.character]}
              onblur={() => commitSpeed(stat.character, stat.speed)}
              onkeydown={(e) => e.key === "Enter" && commitSpeed(stat.character, stat.speed)}
            />
          </span>
          <span role="cell">{stat.lines} lines, {stat.minutes} min{stat.low > 0 ? `, ${stat.low} low` : ""}</span>
          <span role="cell">
            <button type="button" aria-label={`Play sample for ${formatSpeakerName(stat.character)} (${voiceLabel(stat.voice)})`} onclick={() => audition(stat.voice)}><SymbolIcon name="play_arrow" />Play sample</button>
          </span>
        </div>
      {/each}
    </div>

    <p class="first">
      <label>
        First person
        <select aria-label="First person" value={cast.first_person} onchange={setFirstPerson}>
          {#each speakerOptions(cast.stats) as speaker (speaker)}<option value={speaker}>{formatSpeakerName(speaker)}</option>{/each}
        </select>
      </label>
    </p>
    {#if cast.comment_warning}<p>{cast.comment_warning}</p>{/if}
    {#each cast.validation as finding (finding.rule + finding.message)}
      <p>{finding.rule}: {finding.message}</p>
    {/each}
    {#if cast.minor.length > 0}
      <button type="button" aria-expanded={showMinor} onclick={() => (showMinor = !showMinor)}>
        {showMinor ? "Hide minor" : `Minor (${cast.minor.length})`}
      </button>
      {#if showMinor}
        <ul aria-label="Minor speakers">
          {#each cast.minor as entry (entry.speaker)}
            <li>{formatSpeakerName(entry.speaker)}: {entry.lines} lines read by {formatSpeakerName(entry.resolved)}</li>
          {/each}
        </ul>
      {/if}
    {/if}
    <Overrides {bookId} speakers={speakerOptions(cast.stats)} mtime={cast.mtime} {send} />
    {#key reportRevision}<Report {bookId} />{/key}
  {/if}
</section>

<style>
  dialog {
    max-inline-size: min(32rem, 90vw);
    max-block-size: 85vh;
    background: var(--surface);
    color: inherit;
    border: 1px solid var(--outline);
    border-radius: var(--space-md);
  }
  dialog form {
    display: flex;
    justify-content: flex-end;
    gap: var(--space-md);
  }

  .cast { container-type: inline-size; }
  .row {
    display: grid;
    grid-template-columns: minmax(0, 2fr) minmax(0, 3fr) minmax(0, 1fr) minmax(0, 2fr) minmax(7rem, 1.5fr);
    gap: var(--space);
    align-items: center;
    padding-block: calc(var(--space) / 2);
    border-bottom: 1px solid var(--surface-variant);
  }
  /* 150 rows stay cheap: off-screen rows skip layout and paint. */
  .row:not(.head) {
    content-visibility: auto;
    contain-intrinsic-size: auto 2.75rem;
  }
  .head {
    background: var(--surface-container);
    color: var(--on-surface-variant);
    font-size: 0.875rem;
    font-weight: 500;
  }
  input {
    width: 5em;
  }
  .compact-label { display: none; }
  .row select { inline-size: 100%; }
  .row button { white-space: nowrap; }
  @container (max-width: 37rem) {
    .row.head {
      position: absolute;
      inline-size: 1px;
      block-size: 1px;
      overflow: hidden;
      clip-path: inset(50%);
    }
    .row:not(.head) {
      grid-template-columns: minmax(0, 1fr) auto;
      padding-block: var(--space-md);
      contain-intrinsic-block-size: auto 9rem;
    }
    .row .cue { grid-column: 1 / -1; }
    .compact-label {
      display: block;
      margin-block-end: var(--space-xs);
      color: var(--on-surface-variant);
      font-size: 0.875rem;
    }
  }
  ul {
    list-style: none;
    padding: 0;
  }
</style>
