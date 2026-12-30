<script lang="ts">
  import { onMount, tick } from "svelte";
  import { authedFetch, del, parseError, post } from "../lib/api/client.ts";
  import type { Job, UploadResult } from "../lib/api/types.ts";
  import { onBookDrop, pickBook, takeDroppedBook } from "../lib/dialog.ts";
  import { invoke, type ShellSettings } from "../lib/tauri.ts";
  import Cast from "./Cast.svelte";
  import Render from "./Render.svelte";
  import Send from "./Send.svelte";
  import Validate from "./Validate.svelte";
  import type { BooksRefresh, BooksSnapshot } from "../lib/logic/books-refresh.ts";
  import { bookStatus, bookStatusTone, cancellableDraft, draftProgress, stepper } from "../lib/logic/books.ts";

  let { device, requests, library }: {
    device: ShellSettings["device"];
    requests: BooksRefresh;
    library: BooksSnapshot;
  } = $props();
  let { books, jobs, loaded, loadError, selected, detail, detailNote } = $derived(library);
  let note = $state("");
  let adding = $state(false);
  let tabletAddress = $state("");
  void invoke<string>("tablet_address").then((saved) => { tabletAddress ||= saved; }).catch(() => {});
  let wifiSending = $state(false);
  let validationRevision = $state(0);
  let pendingRemove = $state<string | null>(null);
  let selectedBook = $derived(books.find((book) => book.id === selected));
  let acting = false;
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

  async function retryBooks() {
    if (await requests.refresh()) await focusFirst("add-book");
  }

  async function retryDetails() {
    if (await requests.refreshDetail()) await focusFirst("detail-heading");
  }

  let addButton: HTMLButtonElement;
  onMount(() => {
    const listener = onBookDrop(() => {
      if (addButton?.getClientRects().length) void addBook(takeDroppedBook);
    });
    return () => { void listener.then((stop) => stop()); };
  });

  async function addBook(read = pickBook) {
    if (adding) return;
    adding = true;
    note = "";
    try {
      const picked = await read();
      if (!picked) return;
      const form = new FormData();
      form.append("file", new Blob([picked.bytes]), picked.name);
      const res = await authedFetch("/api/books/upload", { method: "POST", body: form });
      const text = await res.text();
      if (!res.ok) throw parseError(res.status, text);
      const done = JSON.parse(text) as UploadResult;
      note = `Added ${done.filename}: drafting`;
      await requests.refresh();
      requests.select(done.book_id);
    } catch (err) {
      note = typeof err === "string" ? err : err instanceof Error ? `Could not add the book: ${err.message}` : "Could not add the book";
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
    await requests.refresh(); // always a fresh list, even if a poll was in flight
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
    if (pendingRemove && !books.some((book) => book.id === pendingRemove)) {
      pendingRemove = null;
      void focusFirst("add-book");
    }
  });
</script>

<section class="books" aria-labelledby="books-heading">
  <header class="books-header">
    <h2 id="books-heading">Books</h2>
    <button bind:this={addButton} id="add-book" class="primary" type="button" onclick={() => addBook()} aria-disabled={adding}>{adding ? "Adding book…" : "Add book"}</button>
    <span>Or drop an EPUB or PDF here</span>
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
                <input type="radio" name="book" value={book.id} checked={selected === book.id} onchange={() => requests.select(book.id)} />
                <strong>{title}</strong>
              </label>
              <span class="chip" class:warn={tone === "warn"} class:ready={book.valid && book.validation_status !== "needs_revalidation" && !book.rendering && tone !== "warn"}>{bookStatus(book)}</span>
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
            {#key selected}<Render bookId={selected} {detail} {device} {jobs}
              isPdf={selectedBook?.source_type === "pdf"}
              onqueued={() => { validationRevision++; void requests.refresh(); }} />{/key}
            {#key [selected, validationRevision]}<Validate bookId={selected} {detail} onchecked={() => void requests.refresh()} />{/key}
            {#key selected}<Send {detail} {jobs} onreceived={() => void requests.refresh()} bind:address={tabletAddress} bind:sending={wifiSending} />{/key}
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
