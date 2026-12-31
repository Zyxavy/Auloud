<script lang="ts">
  import { formatSpeakerName, formatQuoteLocation } from "../lib/logic/cast.ts";
  import { get, post } from "../lib/api/client.ts";
  import type { QuoteEntry, QuotesPage, SpeakerSuggestion } from "../lib/api/types.ts";
  import { pageWindow } from "../lib/logic/cast.ts";
  import ScenePreview from "./ScenePreview.svelte";

  // `send` is the cast screen's queued PATCH; `mtime` changes after each write, which refetches the page.
  let { bookId, speakers, mtime, send }: { bookId: string; speakers: string[]; mtime: number; send: (op: unknown, reviewedAt?: number) => Promise<void> } = $props();

  let lowOnly = $state(true);
  let search = $state("");
  let query = $state("");
  let speakerFilter = $state("");
  let local = $state(false);
  let model = $state("qwen2.5:3b");
  let review = $state<{ id: string; at: number; message: string; speaker?: string } | null>(null);
  let reviewSeq = 0;
  const roles = $derived([...new Set([...speakers, "default_female", "default_male"])]);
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
    const params = new URLSearchParams({ confidence: lowOnly ? "low" : "all", page: String(page) });
    if (query) params.set("search", query);
    if (speakerFilter) params.set("speaker", speakerFilter);
    const url = `/api/books/${encodeURIComponent(bookId)}/quotes?${params}`;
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
    void [bookId, lowOnly, page, mtime, query, speakerFilter];
    dismiss();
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

  function dismiss() {
    reviewSeq++;
    review = null;
  }

  async function suggest(q: QuoteEntry) {
    const mine = ++reviewSeq;
    const at = mtime;
    const id = key(q);
    review = { id, at, message: "Asking the local model…" };
    try {
      const path = `/api/books/${encodeURIComponent(bookId)}/quotes/${q.chapter}/${q.block}/${q.quote}/suggest`;
      const result = await post<SpeakerSuggestion>(path, { model: model.trim(), expected_mtime: at, text: q.text });
      if (mine !== reviewSeq) return;
      const speaker = result.suggested_speaker;
      if (!speaker) review = { id, at, message: "No suggestion with a matching name in nearby narration." };
      else if (speaker === q.resolved) review = { id, at, message: `The model agrees with ${formatSpeakerName(speaker)}.` };
      else review = { id, at, speaker, message: `Suggested speaker: ${formatSpeakerName(speaker)}. Nearby narration mentions “${result.evidence}”.` };
    } catch (err) {
      if (mine === reviewSeq) review = { id, at, message: err instanceof Error ? err.message : "Could not get a suggestion." };
    }
  }

  function override(q: QuoteEntry, speaker: string, reviewedAt?: number) {
    dismiss();
    delete picks[key(q)]; // fall back to the fresh `resolved` once the echo lands
    return send({ op: "add_override", chapter: q.chapter, block: q.block, quote: q.quote, speaker }, reviewedAt);
  }

  function clear(q: { chapter: number; block: number; quote: number }) {
    delete picks[key(q)];
    return send({ op: "remove_override", chapter: q.chapter, block: q.block, quote: q.quote });
  }

  function addMatch() {
    const pattern = matchText.trim();
    const speaker = matchSpeaker || speakers[0] || "";
    if (pattern === "" || speaker === "") note = "Enter a pattern and choose a speaker.";
    else send({ op: "add_override", match: pattern, speaker });
  }
</script>

<section class="overrides" aria-labelledby="overrides-heading">
  <details>
    <summary id="overrides-heading">Overrides</summary>
    <form class="filter" onsubmit={(event) => { event.preventDefault(); query = search.trim(); goToPage(1); }}>
      <label>Search quotes <input type="search" bind:value={search} /></label>
      <button type="submit">Search</button>
      <label>Current speaker
        <select value={speakerFilter} onchange={(e) => { speakerFilter = e.currentTarget.value; goToPage(1); }}>
          <option value="">All speakers</option>
          {#each roles as name (name)}<option value={name}>{formatSpeakerName(name)}</option>{/each}
        </select>
      </label>
      {#if query}<button type="button" onclick={() => { search = query = ""; goToPage(1); }}>Clear search</button>{/if}
    </form>
    <p class="filter">
      <label><input type="checkbox" checked={lowOnly} onchange={setLowOnly} /> Low confidence only</label>
      {#if quotes}<span>{pageWindow(quotes.total, quotes.page, quotes.per_page)}</span>{/if}
    </p>
    {#if speakers.length > 1}
      <label><input type="checkbox" bind:checked={local} onchange={dismiss} /> Local speaker suggestions (experimental)</label>
      {#if local}
        <p>Ask Ollama about one quote at a time. It receives the quote, nearby paragraphs and cast names. Disable cloud features in Ollama first.</p>
        <label>Installed model <input bind:value={model} oninput={dismiss} /></label>
      {/if}
    {/if}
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
        {#if quotes.total === 0}<li>No matching quotes. Try another speaker or turn off the low confidence filter.</li>{/if}
        {#each quotes.quotes as q (key(q))}
          {@const was = q.resolved ?? q.speaker}
          {@const chosen = picks[key(q)] ?? was}
          <li>
            <p>{formatQuoteLocation(q)}: {q.text}</p>
            <span class="role" style:border-color={`hsl(${roles.indexOf(was) * 137.5} 52% 50%)`}>was {q.resolved_roles?.map(formatSpeakerName).join(", ") ?? formatSpeakerName(was)}</span>
            <select aria-label={`Speaker for ${formatQuoteLocation(q)}`} value={chosen} onchange={(e) => (picks[key(q)] = e.currentTarget.value)}>
              {#if !speakers.includes(chosen)}<option disabled value={chosen}>{formatSpeakerName(chosen)}</option>{/if}
              {#each speakers as speaker (speaker)}<option value={speaker}>{formatSpeakerName(speaker)}</option>{/each}
            </select>
            <button type="button" aria-label={`Override ${formatQuoteLocation(q)}`} disabled={!speakers.includes(chosen)} onclick={() => override(q, chosen)}>Override</button>
            <button type="button" aria-label={`Clear ${formatQuoteLocation(q)}`} onclick={() => clear(q)}>Clear</button>
            <button
              type="button"
              aria-label={`Review scene for quote ${formatQuoteLocation(q)}`}
              aria-expanded={openScene === key(q)}
              onclick={() => openScene = openScene === key(q) ? null : key(q)}
            >Review scene</button>
            {#if local && speakers.length > 1 && q.confidence === "low" && !q.overridden}
              {#if review && review.id === key(q)}
                <p role="status">{review.message}</p>
                {#if review.speaker}
                  <button type="button" onclick={() => review?.speaker && override(q, review.speaker, review.at)}>Accept suggestion</button>
                {/if}
                <button type="button" onclick={dismiss}>Dismiss</button>
              {:else}
                <button type="button" disabled={!model.trim() || !!review} aria-label={`Suggest speaker for ${formatQuoteLocation(q)}`} onclick={() => suggest(q)}>Suggest speaker</button>
              {/if}
            {/if}
            {#if openScene === key(q)}
              <ScenePreview {bookId} {mtime} quote={q} />
            {/if}
          </li>
        {/each}
      </ul>
    {/if}
    <details>
      <summary>Match quotes with a regular expression</summary>
      <p>
        <label>Match <input bind:value={matchText} /></label>
        <select aria-label="Match speaker" value={matchSpeaker || speakers[0]} onchange={(e) => (matchSpeaker = e.currentTarget.value)}>
          {#each speakers as speaker (speaker)}<option value={speaker}>{formatSpeakerName(speaker)}</option>{/each}
        </select>
        <button type="button" onclick={addMatch}>Add match</button>
      </p>
    </details>
  </details>
</section>

<style>
  .filter { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-md); }
  .filter span { color: var(--on-surface-variant); }
  .role { border-inline-start: 0.3rem solid; padding-inline-start: var(--space); }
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
