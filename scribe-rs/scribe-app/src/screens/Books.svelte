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
  import { bookStatus, bookStatusTone, cancellableDraft, draftProgress, stepper } from "../lib/logic/books.ts";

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
  let selectedBook = $derived(books.find((book) => book.id === selected));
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

  async function retryBooks() {
    if (inflight > 0) return;
    await refresh();
    if (!loadError) await focusFirst("add-book");
  }

  async function retryDetails() {
    await loadDetail();
    if (!detailNote) await focusFirst("detail-heading");
  }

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

<section class="books" aria-labelledby="books-heading">
  <header class="books-header">
    <h2 id="books-heading">Books</h2>
    <button id="add-book" class="primary" type="button" onclick={addBook} aria-disabled={adding}>{adding ? "Adding book…" : "Add book"}</button>
  </header>
  {#if loadError}
    <div class="recovery">
      <p role="alert">{loadError}</p>
      <button type="button" onclick={retryBooks}>Retry loading books</button>
    </div>
  {/if}
  {#if note}<p role="status">{note}</p>{/if}

  {#if books.length > 0}
    <div class="workspace">
      <ul id="book-list" aria-label="Books">
        {#each books as book (book.id)}
          {@const progress = draftProgress(jobs, book.id)}
          {@const title = book.title || book.id}
          {@const cancelable = cancellableDraft(jobs, book.id)}
          {@const tone = bookStatusTone(book)}
          <li class:selected={selected === book.id}>
            <div class="head">
              <label>
                <input type="radio" name="book" value={book.id} bind:group={selected} />
                <strong>{title}</strong>
              </label>
              <span class="chip" class:warn={tone === "warn"} class:ready={book.valid && !book.rendering && tone !== "warn"}>{bookStatus(book)}</span>
              {#if progress}<span class="draft-progress">{progress}</span>{/if}
            </div>
            <div class="meta">
              <span>{book.sentences} sentences, {book.chapters} chapters</span>
              {#if book.bundles > 0}
                <span>{book.bundles} {book.bundles === 1 ? "audiobook" : "audiobooks"}</span>
              {/if}
              {#if book.cast_edited}<span>cast edited</span>{/if}
            </div>
            <div class="actions">
              {#if selected === book.id}
                <a class="view-book" href="#detail-heading">Go to book details</a>
              {/if}
              {#if cancelable}
                <button type="button" aria-label={`Cancel draft of ${title}`} onclick={() => cancelDraft(cancelable)}>Cancel draft</button>
              {/if}
              {#if pendingRemove !== book.id}
                <button type="button" id={`remove-${book.id}`} aria-label={`Remove ${title}`} onclick={() => askRemove(book.id)}>Remove</button>
              {/if}
            </div>
            {#if pendingRemove === book.id}
              <div class="confirmation">
                <p id={`remove-note-${book.id}`}>This removes the imported book, its draft, and its audiobooks from this workspace.</p>
                <div class="actions">
                  <button type="button" class="danger" id={`confirm-${book.id}`} aria-label={`Confirm remove of ${title}`} aria-describedby={`remove-note-${book.id}`} onclick={() => removeBook(book.id)}>Confirm remove</button>
                  <button type="button" aria-label={`Cancel remove of ${title}`} onclick={() => keepBook(book.id)}>Cancel remove</button>
                </div>
              </div>
            {/if}
          </li>
        {/each}
      </ul>
      {#if selected}
        <section class="detail" aria-labelledby="detail-heading">
          <h3 id="detail-heading" tabindex="-1">{detail?.title || selectedBook?.title || "Book details"}</h3>
          {#if detailNote}
            <div class="recovery">
              <p role="alert">{detailNote}</p>
              <button type="button" onclick={retryDetails}>Retry loading book details</button>
            </div>
          {/if}
          {#if detail}
            <ol aria-label="Book steps">
              {#each stepper(detail, selectedBook?.cast_edited ?? false) as step (step.label)}
                <li class="step">
                  <strong>{stepLabels[step.label]}</strong>
                  <span class="chip" class:warn={step.status === "failed"} class:ready={step.status === "done"}>{step.status === "done" ? "Done" : step.status === "failed" ? "Failed" : "Pending"}</span>
                  {#if step.note}<span class="step-note">{step.note}</span>{/if}
                </li>
              {/each}
            </ol>
          {:else if !detailNote}
            <p role="status">Loading book details…</p>
          {/if}
          {#if detail}
            {#if detail.drafted}
              {#key selected}<Cast bookId={selected} />{/key}
            {:else}
              <h3 id="cast-heading" tabindex="-1">Cast</h3>
              <p>Cast appears after drafting.</p>
            {/if}
            {#key selected}<Render bookId={selected} {detail} {device}
              isPdf={selectedBook?.source_type === "pdf"}
              onqueued={() => validationRevision++} />{/key}
            {#key [selected, validationRevision]}<Validate bookId={selected} {detail} />{/key}
            {#key selected}<Send {detail} {jobs} bind:address={tabletAddress} bind:sending={wifiSending} />{/key}
          {/if}
        </section>
      {:else}
        <section class="detail selection-prompt" aria-labelledby="choose-book-heading">
          <h3 id="choose-book-heading">Select a book</h3>
          <p>Open a book to review its cast, make audio, or send it to your tablet.</p>
        </section>
      {/if}
    </div>
  {:else if loaded && !loadError}
    <div class="empty">
      <h3>No books yet.</h3>
      <p>Use Add book to import an EPUB or PDF and start its draft.</p>
    </div>
  {:else if !loadError}
    <p role="status">Loading books…</p>
  {/if}
</section>

<style>
  .books { container-type: inline-size; }
  .books-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: var(--space);
    margin-block-end: var(--space-lg);
  }
  .books-header h2 { margin: 0; }
  .workspace { display: grid; align-items: start; gap: var(--space-lg); }
  ul, ol {
    list-style: none;
    padding: 0;
    margin: 0;
  }
  ul { display: grid; gap: var(--space); align-self: start; }
  ul > li {
    padding: var(--space-md);
    border: 1px solid var(--surface-variant);
    border-radius: var(--control-radius);
    background: var(--surface);
  }
  ul > li.selected {
    border-color: var(--primary);
    background: var(--primary-container);
    color: var(--on-primary-container);
  }
  label {
    display: flex;
    gap: var(--space);
    align-items: baseline;
    flex-basis: 100%;
    min-inline-size: 0;
    cursor: pointer;
  }
  label input { flex: none; margin: 0; }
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
  .draft-progress, .meta, .step-note { font-variant-numeric: tabular-nums; }
  .view-book { padding-block: var(--space); font-size: 0.875rem; color: inherit; }
  .confirmation { margin-block-start: var(--space); }
  .confirmation p { margin-block-end: var(--space); font-size: 0.875rem; }
  .confirmation .danger { background: var(--error); border-color: var(--error); color: var(--on-error); }
  .confirmation .danger:hover { background: var(--surface); color: var(--error); }
  .detail { min-inline-size: 0; }
  .detail h3 { overflow-wrap: anywhere; scroll-margin-block-start: var(--space-md); }
  .selection-prompt, .empty {
    padding: var(--space-lg);
    border: 1px solid var(--surface-variant);
    border-radius: var(--control-radius);
    background: var(--surface-container);
    color: var(--on-surface-variant);
  }
  .selection-prompt h3, .empty h3 { margin-block-end: var(--space); color: var(--on-surface); }
  .selection-prompt p, .empty p, .recovery p { margin-block-end: 0; }
  .recovery { display: grid; justify-items: start; gap: var(--space); margin-block-end: var(--space-md); }
  ol {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(100%, 10rem), 1fr));
    gap: var(--space-md) var(--space-lg);
    margin-block-end: var(--space-xl);
    padding: var(--space-md);
    border-radius: var(--control-radius);
    background: var(--surface-container);
  }
  .step {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
    align-content: start;
  }
  .step-note { flex-basis: 100%; color: var(--on-surface-variant); font-size: 0.875rem; }
  @container (min-width: 51rem) {
    .workspace { grid-template-columns: minmax(16rem, 19rem) minmax(0, 1fr); }
  }
</style>
