<script lang="ts">
  import { get } from "../lib/api/client.ts";
  import type { QuoteEntry, QuotesPage } from "../lib/api/types.ts";
  import { pageWindow } from "../lib/logic/cast.ts";
  import ScenePreview from "./ScenePreview.svelte";

  // `send` is the cast screen's queued PATCH; `mtime` changes after each write, which refetches the page.
  let { bookId, speakers, mtime, send }: { bookId: string; speakers: string[]; mtime: number; send: (op: unknown) => Promise<void> } = $props();

  let lowOnly = $state(true);
  let page = $state(1);
  let quotes = $state<QuotesPage | null>(null);
  let note = $state("");
  let failed = $state(false); // the last page fetch failed (quotes may still show an older page)
  let picks = $state<Record<string, string>>({}); // keyed "chapter.block.quote"
  let matchText = $state("");
  let matchSpeaker = $state("");
  let openScene = $state<string | null>(null);
  let seq = 0;

  const key = (q: Pick<QuoteEntry, "chapter" | "block" | "quote">) => `${q.chapter}.${q.block}.${q.quote}`;

  async function load() {
    const mine = ++seq;
    const url = `/api/books/${encodeURIComponent(bookId)}/quotes?confidence=${lowOnly ? "low" : "all"}&page=${page}`;
    try {
      const next = await get<QuotesPage>(url);
      if (mine !== seq) return;
      // A Clear can empty the last page: step back to the last non-empty one.
      if (next.quotes.length === 0 && next.total > 0 && page > 1) {
        page = Math.max(1, Math.ceil(next.total / next.per_page));
        return;
      }
      quotes = next;
      failed = false;
      note = "";
    } catch (err) {
      if (mine !== seq) return;
      failed = true;
      note = err instanceof Error ? err.message : "Could not load the quotes";
    }
  }

  $effect(() => {
    void [bookId, lowOnly, page, mtime];
    load();
    return () => seq++; // drop a late answer after unmount
  });

  function setLowOnly(event: Event) {
    lowOnly = (event.currentTarget as HTMLInputElement).checked;
    goToPage(1);
  }

  function goToPage(next: number) {
    openScene = null;
    page = next;
  }

  const hasNext = $derived(quotes ? quotes.page * quotes.per_page < quotes.total : false);

  function override(q: { chapter: number; block: number; quote: number }, speaker: string) {
    delete picks[key(q)]; // fall back to the fresh `resolved` once the echo lands
    return send({ op: "add_override", chapter: q.chapter, block: q.block, quote: q.quote, speaker });
  }

  function clear(q: { chapter: number; block: number; quote: number }) {
    delete picks[key(q)];
    return send({ op: "remove_override", chapter: q.chapter, block: q.block, quote: q.quote });
  }

  function addMatch() {
    const pattern = matchText.trim();
    const speaker = matchSpeaker || speakers[0] || "";
    if (pattern === "" || speaker === "") note = "match needs a pattern and a speaker";
    else send({ op: "add_override", match: pattern, speaker });
  }
</script>

<section class="overrides" aria-labelledby="overrides-heading">
  <h3 id="overrides-heading">Overrides</h3>
  <p class="filter">
    <label><input type="checkbox" checked={lowOnly} onchange={setLowOnly} /> Low confidence only</label>
    {#if quotes}<span>{pageWindow(quotes.total, quotes.page, quotes.per_page)}</span>{/if}
  </p>
  {#if note}<p role="status">{note}</p>{/if}
  {#if failed}<button type="button" onclick={load}>Retry</button>{/if}
  {#if !quotes}
    {#if !failed}<p>Loading quotes…</p>{/if}
  {:else}
    <p>
      <button type="button" disabled={page <= 1} onclick={() => goToPage(page - 1)}>Prev</button>
      <button type="button" disabled={!hasNext} onclick={() => goToPage(page + 1)}>Next</button>
    </p>
    <ul class="quotes" aria-label="Quotes">
      {#each quotes.quotes as q (key(q))}
        {@const was = q.resolved ?? q.speaker}
        <li>
          <p>{key(q)}: {q.text}</p>
          <span>was {q.resolved_roles?.join(", ") ?? was}</span>
          <select aria-label={`Speaker for ${key(q)}`} value={picks[key(q)] ?? was} onchange={(e) => (picks[key(q)] = e.currentTarget.value)}>
            {#each speakers.includes(picks[key(q)] ?? was) ? speakers : [picks[key(q)] ?? was, ...speakers] as speaker (speaker)}<option value={speaker}>{speaker}</option>{/each}
          </select>
          <button type="button" aria-label={`Override ${key(q)}`} onclick={() => override(q, picks[key(q)] ?? was)}>Override</button>
          <button type="button" aria-label={`Clear ${key(q)}`} onclick={() => clear(q)}>Clear</button>
          <button
            type="button"
            aria-label={`Review scene for quote ${key(q)}`}
            aria-expanded={openScene === key(q)}
            onclick={() => openScene = openScene === key(q) ? null : key(q)}
          >Review scene</button>
          {#if openScene === key(q)}
            <ScenePreview {bookId} {mtime} quote={q} />
          {/if}
        </li>
      {/each}
    </ul>
  {/if}
  <p>
    <label>Match <input bind:value={matchText} /></label>
    <select aria-label="Match speaker" value={matchSpeaker || speakers[0]} onchange={(e) => (matchSpeaker = e.currentTarget.value)}>
      {#each speakers as speaker (speaker)}<option value={speaker}>{speaker}</option>{/each}
    </select>
    <button type="button" onclick={addMatch}>Add match</button>
  </p>
</section>

<style>
  .filter { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-md); }
  .filter span { color: var(--on-surface-variant); }
  .quotes {
    list-style: none;
    padding: 0;
    max-height: 30rem;
    overflow-y: auto;
  }
  li {
    border-bottom: 1px solid var(--surface-variant);
    padding-block: var(--space);
  }
</style>
