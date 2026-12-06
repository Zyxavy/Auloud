<script lang="ts">
  import { tick } from "svelte";
  import { authedFetch, del, get, parseError, post } from "../lib/api/client.ts";
  import type { BookDetail, BooksResponse, BookSummary, Job, JobsResponse, UploadResult } from "../lib/api/types.ts";
  import { pickBook } from "../lib/dialog.ts";
  import type { ShellSettings } from "../lib/tauri.ts";
  import Cast from "./Cast.svelte";
  import Render from "./Render.svelte";
  import Send from "./Send.svelte";
  import Validate from "./Validate.svelte";
  import { bookStatus, bookStatusTone, cancellableDraft, draftProgress, shortTitle, stepper } from "../lib/logic/books.ts";

  let { device }: { device: ShellSettings["device"] } = $props();
  let books = $state<BookSummary[]>([]);
  let jobs = $state<Job[]>([]);
  let loaded = $state(false);
  let loadError = $state("");
  let note = $state("");
  let adding = $state(false);
  let selected = $state<string | null>(null);
  let tabletAddress = $state("");
  let wifiSending = $state(false);
  let validationRevision = $state(0);
  let pendingRemove = $state<string | null>(null);
  let detail = $state<BookDetail | null>(null);
  let detailNote = $state("");
  let acting = false;
  let inflight = 0;
  let generation = 0;
  const stepLabels: Record<string, string> = {
    extract: "Read text", draft: "Draft", cast: "Cast", render: "Make audio", validate: "Check audio", transfer: "Send",
  };

  /** Focus the first of these ids that exists (a button the user was on may have vanished). */
  async function focusFirst(...ids: string[]) {
    await tick();
    for (const id of ids) {
      const el = document.getElementById(id);
      if (el) return el.focus();
    }
  }

  /** Newest request wins: a slower, older answer is dropped so it cannot resurrect a removed row. */
  async function refresh() {
    const mine = ++generation;
    inflight++;
    try {
      const [b, j] = await Promise.all([
        get<BooksResponse>("/api/books").then((r) => r.books),
        get<JobsResponse>("/api/jobs").then((r) => r.jobs),
      ]);
      if (mine !== generation) return;
      books = b;
      jobs = j;
      if (selected && !books.some((x) => x.id === selected)) selected = null;
      if (pendingRemove && !books.some((x) => x.id === pendingRemove)) {
        pendingRemove = null;
        focusFirst("add-book");
      }
      loaded = true;
      loadError = "";
      loadDetail();
    } catch (err) {
      if (mine !== generation) return;
      loadError = err instanceof Error ? `Could not load books: ${err.message}` : "Could not load books";
    } finally {
      inflight--;
    }
  }

  /** Fetch the selected book's detail; an answer for a book no longer selected is dropped. */
  async function loadDetail() {
    const id = selected;
    if (!id) return;
    try {
      const d = await get<BookDetail>(`/api/books/${encodeURIComponent(id)}`);
      if (selected !== id) return;
      detail = d;
      detailNote = "";
    } catch (err) {
      if (selected === id) detailNote = err instanceof Error ? `Could not load detail: ${err.message}` : "Could not load detail";
    }
  }

  const poll = () => {
    if (inflight === 0) refresh();
  };

  async function addBook() {
    if (adding) return;
    adding = true;
    note = "";
    try {
      const picked = await pickBook();
      if (!picked) return;
      const form = new FormData();
      form.append("file", new Blob([picked.bytes]), picked.name);
      const res = await authedFetch("/api/books/upload", { method: "POST", body: form });
      const text = await res.text();
      if (!res.ok) throw parseError(res.status, text);
      const done = JSON.parse(text) as UploadResult;
      note = `Added ${done.filename}: drafting`;
      await refresh();
    } catch (err) {
      note = err instanceof Error ? `Could not add the book: ${err.message}` : "Could not add the book";
    } finally {
      adding = false;
    }
  }

  /** Run one row action; errors land in the status line (the client strips the token from them). */
  async function act(failure: string, run: () => Promise<string>, focusAfter: string[]) {
    if (acting) return;
    acting = true;
    note = "";
    try {
      note = await run();
    } catch (err) {
      note = err instanceof Error ? `${failure}: ${err.message}` : failure;
    } finally {
      acting = false;
    }
    await refresh(); // always a fresh list, even if a poll was in flight
    await focusFirst(...focusAfter, "add-book");
  }

  const cancelDraft = (job: Job) =>
    act("Could not cancel the draft", async () => {
      await post(`/api/jobs/${encodeURIComponent(job.id)}/cancel`);
      return "Cancelled the draft";
    }, [`remove-${job.book_id}`]);

  async function askRemove(id: string) {
    pendingRemove = id;
    await tick();
    document.getElementById(`confirm-${id}`)?.focus();
  }

  async function keepBook(id: string) {
    pendingRemove = null;
    await tick();
    document.getElementById(`remove-${id}`)?.focus();
  }

  async function removeBook(id: string) {
    pendingRemove = null;
    await act("Could not remove the book", async () => {
      await del(`/api/books/${encodeURIComponent(id)}`);
      return "Removed the book";
    }, [`remove-${id}`]);
  }

  $effect(() => {
    selected;
    detail = null;
    detailNote = "";
    loadDetail();
  });

  $effect(() => {
    refresh();
    const timer = setInterval(poll, 3000);
    return () => clearInterval(timer);
  });
</script>

<section aria-labelledby="books-heading">
  <h2 id="books-heading">Books</h2>
  <button id="add-book" class="primary" type="button" onclick={addBook} aria-disabled={adding}>Add book</button>
  {#if loadError}<p role="alert">{loadError}</p>{/if}
  {#if note}<p role="status">{note}</p>{/if}

  {#if loaded && books.length === 0}
    <p>No books yet. Add book to draft your first.</p>
  {:else}
    <ul id="book-list" aria-label="Books">
      {#each books as book (book.id)}
        {@const progress = draftProgress(jobs, book.id)}
        {@const title = book.title === "" ? book.id : shortTitle(book.title)}
        {@const cancelable = cancellableDraft(jobs, book.id)}
        {@const tone = bookStatusTone(book)}
        <li class:selected={selected === book.id}>
          <div class="head">
            <label>
              <input type="radio" name="book" value={book.id} bind:group={selected} />
              <strong>{title}</strong>
            </label>
            <span class="chip" class:warn={tone === "warn"} class:ready={book.valid && !book.rendering && tone !== "warn"}>{bookStatus(book)}</span>
            {#if progress}<span>{progress}</span>{/if}
          </div>
          <div class="meta">
            <span>{book.sentences} sentences, {book.chapters} chapters</span>
            {#if book.bundles > 0}
              <span>{book.bundles} {book.bundles === 1 ? "audiobook" : "audiobooks"}</span>
            {/if}
            {#if book.cast_edited}<span>cast edited</span>{/if}
          </div>
          <div class="actions">
            {#if cancelable}
              <button type="button" aria-label={`Cancel draft of ${title}`} onclick={() => cancelDraft(cancelable)}>Cancel draft</button>
            {/if}
            {#if pendingRemove === book.id}
              <button type="button" id={`confirm-${book.id}`} aria-label={`Confirm remove of ${title}`} onclick={() => removeBook(book.id)}>Confirm remove</button>
              <button type="button" aria-label={`Cancel remove of ${title}`} onclick={() => keepBook(book.id)}>Cancel remove</button>
            {:else}
              <button type="button" id={`remove-${book.id}`} aria-label={`Remove ${title}`} onclick={() => askRemove(book.id)}>Remove</button>
            {/if}
          </div>
        </li>
      {/each}
    </ul>
  {/if}

  {#if selected}
    <section class="detail" aria-labelledby="detail-heading">
      <h3 id="detail-heading">{detail?.title ? `Detail: ${detail.title}` : "Detail"}</h3>
      {#if detailNote}<p role="alert">{detailNote}</p>{/if}
      {#if detail}
        <ol aria-label="Book steps">
          {#each stepper(detail, books.find((b) => b.id === selected)?.cast_edited ?? false) as step (step.label)}
            <li class="step">
              <span class="chip" class:warn={step.status === "failed"} class:ready={step.status === "done"}>{step.status === "failed" ? "Failed" : step.status}</span>
              <strong>{stepLabels[step.label]}</strong>
              <span>{step.note}</span>
            </li>
          {/each}
        </ol>
      {:else if !detailNote}
        <p>Loading detail…</p>
      {/if}
      {#if detail}
        {#if detail.drafted}
          {#key selected}<Cast bookId={selected} />{/key}
        {:else}
          <h3 id="cast-heading" tabindex="-1">Cast</h3>
          <p>Cast appears after drafting.</p>
        {/if}
        {#key selected}<Render bookId={selected} {detail} {device}
          isPdf={books.find((b) => b.id === selected)?.source_type === "pdf"}
          onqueued={() => validationRevision++} />{/key}
        {#key [selected, validationRevision]}<Validate bookId={selected} {detail} />{/key}
        {#key selected}<Send {detail} {jobs} bind:address={tabletAddress} bind:sending={wifiSending} />{/key}
      {/if}
    </section>
  {/if}
</section>

<style>
  ul,
  ol {
    list-style: none;
    padding: 0;
  }
  ul > li {
    margin-block: var(--space);
    padding: var(--space);
    border: 1px solid var(--outline);
    border-radius: var(--radius);
    background: var(--surface);
  }
  ul > li.selected {
    background: var(--primary-container);
    color: var(--on-primary-container);
  }
  label {
    display: inline-flex;
    gap: var(--space);
    align-items: center;
  }
  .head,
  .actions,
  .meta {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
  }
  .meta {
    color: var(--on-surface-variant);
    font-size: 0.875rem;
    margin-block: var(--space);
  }
  li.selected .meta { color: var(--on-primary-container); }
  .detail { margin-block-start: var(--space-xl); }
  .step {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
    margin-block: var(--space);
  }
</style>
