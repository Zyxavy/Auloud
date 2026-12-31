<script lang="ts">
  import { onDestroy, onMount, tick } from "svelte";
  import { authedFetch, del, get, parseError, post } from "../lib/api/client.ts";
  import type { BookDetail, Job, UploadResult, ValidateResult } from "../lib/api/types.ts";
  import { onBookDrop, pickBook, takeDroppedBook } from "../lib/dialog.ts";
  import { invoke, type ShellSettings } from "../lib/tauri.ts";
  import { wifi as transfer } from "../lib/native.svelte.ts";
  import Cast from "./Cast.svelte";
  import Render from "./Render.svelte";
  import Send from "./Send.svelte";
  import Validate from "./Validate.svelte";
  import BookCover from "./BookCover.svelte";
  import SymbolIcon from "./Symbol.svelte";
  import type { SymbolName } from "../lib/symbols.ts";
  import type { BooksRefresh, BooksSnapshot } from "../lib/logic/books-refresh.ts";
  import { bookStatus, bookStatusTone, cancellableDraft, draftProgress, stepper } from "../lib/logic/books.ts";
  import {
    evaluateTrackedJob,
    verifyHandoffExport,
    type SendHandoffTarget,
    type TrackedHandoff,
  } from "../lib/logic/send.ts";

  type BookView = "Books" | "Cast" | "Render" | "Validate" | "Send";
  type SubView = Exclude<BookView, "Books">;

  let { device, requests, library, view, onnavigate }: {
    device: ShellSettings["device"];
    requests: BooksRefresh;
    library: BooksSnapshot;
    view: BookView;
    onnavigate: (next: BookView) => void;
  } = $props();

  let { books, jobs, loaded, loadError, selected, detail, detailNote } = $derived(library);
  let note = $state("");
  let adding = $state(false);
  let tabletAddress = $state("");
  void invoke<string>("tablet_address").then((saved) => { tabletAddress ||= saved; }).catch(() => {});
  let validationRevision = $state(0);
  let pendingRemove = $state<string | null>(null);
  let selectedBook = $derived(books.find((book) => book.id === selected));
  let acting = false;

  let trackedHandoff = $state<TrackedHandoff | null>(null);
  let handoffVerifying = $state(false);
  let handoffNote = $state("");
  let handoffNoteBookId = $state<string | null>(null);
  let sendHandoff = $state<SendHandoffTarget | null>(null);
  let handoffVerifySeq = 0;
  let handoffTargetSeq = 0;

  onDestroy(() => {
    handoffVerifySeq++;
  });

  function clearHandoffNote() {
    handoffNote = "";
    handoffNoteBookId = null;
  }

  function cancelTrackedHandoff(bookId: string) {
    if (!trackedHandoff || trackedHandoff.bookId !== bookId) return;
    trackedHandoff = null;
    handoffVerifying = false;
    handoffVerifySeq++;
    clearHandoffNote();
  }

  function handleBuildQueued(bookId: string, jobId: string, openSendWhenReady: boolean) {
    validationRevision++;
    handoffVerifySeq++;
    handoffVerifying = false;
    if (sendHandoff?.bookId === bookId) sendHandoff = null;
    if (openSendWhenReady && jobId) {
      trackedHandoff = { bookId, jobId };
      handoffNote = "Audio queued. Send to tablet will open when this job finishes.";
      handoffNoteBookId = bookId;
    } else {
      if (trackedHandoff?.bookId === bookId) trackedHandoff = null;
      clearHandoffNote();
    }
    void requests.refresh();
  }

  async function verifyAndOpenSend(
    current: TrackedHandoff,
    bundleId: string,
    bundleRevision: string,
    seq: number,
  ) {
    const encoded = encodeURIComponent(current.bookId);
    try {
      const validated = await post<ValidateResult>(`/api/books/${encoded}/validate`);
      if (seq !== handoffVerifySeq) return;
      if (selected !== current.bookId) {
        trackedHandoff = null;
        handoffVerifying = false;
        handoffNote = "Did not open Send to tablet because the active book changed.";
        handoffNoteBookId = null;
        return;
      }

      const freshDetail = await get<BookDetail>(`/api/books/${encoded}`);
      if (seq !== handoffVerifySeq) return;

      const check = verifyHandoffExport({
        trackedBookId: current.bookId,
        selectedBookId: selected,
        bundleId,
        bundleRevision,
        validated,
        freshDetail,
      });

      trackedHandoff = null;
      handoffVerifying = false;

      if (selected === current.bookId && freshDetail.id === current.bookId) {
        requests.applyDetail(current.bookId, freshDetail);
      }

      if (!check.ok) {
        handoffNote = check.reason;
        handoffNoteBookId = selected === current.bookId ? current.bookId : null;
        return;
      }

      clearHandoffNote();
      if (!transfer.active && transfer.book === current.bookId) transfer.note = "";
      sendHandoff = {
        token: ++handoffTargetSeq,
        bookId: current.bookId,
        bundleId,
        bundleRevision,
        bundlePath: check.bundle.path,
      };
      onnavigate("Send");
    } catch (err) {
      if (seq !== handoffVerifySeq) return;
      trackedHandoff = null;
      handoffVerifying = false;
      const detailMsg = err instanceof Error && err.message ? err.message : "verification failed";
      handoffNote = `Did not open Send to tablet: ${detailMsg}`;
      handoffNoteBookId = selected === current.bookId ? current.bookId : null;
    }
  }

  $effect(() => {
    const current = trackedHandoff;
    if (!current) return;

    if (selected !== current.bookId) {
      trackedHandoff = null;
      handoffVerifying = false;
      handoffVerifySeq++;
      handoffNote = "Did not open Send to tablet because the active book changed.";
      handoffNoteBookId = null;
      return;
    }

    if (handoffVerifying) return;

    const decision = evaluateTrackedJob(current, jobs, selected);
    if (decision.kind === "wait") return;

    if (decision.kind === "block") {
      const pausedForReview = jobs.some(
        (job) => job.id === current.jobId && job.state === "paused" && job.exit === 3,
      );
      trackedHandoff = null;
      handoffNote = decision.reason;
      handoffNoteBookId = current.bookId;
      if (pausedForReview) void requests.refreshDetail();
      return;
    }

    handoffVerifying = true;
    handoffNote = "Checking finished export before opening Send to tablet...";
    handoffNoteBookId = current.bookId;
    const seq = ++handoffVerifySeq;
    void verifyAndOpenSend(current, decision.bundleId, decision.bundleRevision, seq);
  });

  let visitedFor = $state<string | null>(null);
  let visited = $state<Record<SubView, boolean>>({
    Cast: false,
    Render: false,
    Validate: false,
    Send: false,
  });

  $effect(() => {
    if (selected !== visitedFor) {
      visitedFor = selected;
      visited = { Cast: false, Render: false, Validate: false, Send: false };
    }
    if (selected && view !== "Books" && !visited[view]) {
      visited = { ...visited, [view]: true };
    }
  });

  const stepLabels: Record<string, string> = {
    extract: "Read text", draft: "Draft", cast: "Cast", render: "Make audio", validate: "Check audio", transfer: "Send",
  };
  const stepIcons: Record<string, SymbolName> = {
    extract: "menu_book", draft: "format_list_bulleted", cast: "record_voice", render: "headphones", validate: "info", transfer: "wifi",
  };
  const viewTitles: Record<SubView, string> = {
    Cast: "Cast",
    Render: "Make audio",
    Validate: "Check audio",
    Send: "Send to tablet",
  };
  const viewHeadings: Record<SubView, string> = {
    Cast: "cast-heading",
    Render: "render-heading",
    Validate: "validate-heading",
    Send: "send-heading",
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
    if (await requests.refreshDetail()) await focusFirst(view === "Books" ? "detail-heading" : viewHeadings[view]);
  }

  async function moveBookSelection(event: KeyboardEvent, index: number) {
    let next: number | null = null;
    if (event.key === "ArrowDown") next = (index + 1) % books.length;
    else if (event.key === "ArrowUp") next = (index - 1 + books.length) % books.length;
    else if (event.key === "Home") next = 0;
    else if (event.key === "End") next = books.length - 1;
    if (next === null) return;
    event.preventDefault();
    const book = books[next];
    if (!book) return;
    requests.select(book.id);
    await tick();
    document.getElementById(`book-select-${book.id}`)?.focus();
  }

  async function chooseBookForView(bookId: string) {
    if (await requests.select(bookId) && view !== "Books") await focusFirst(viewHeadings[view]);
  }

  let addButton = $state<HTMLButtonElement>();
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

<div class="books-shell">
  {#if handoffNote && !(view === "Render" && handoffNoteBookId === selected)}
    <p class="handoff-banner" role="status">{handoffNote}</p>
  {/if}
  <section class="books view-panel" aria-labelledby="books-heading" hidden={view !== "Books"}>
    <header class="books-header">
      <h2 id="books-heading" tabindex="-1">Books</h2>
      <div class="header-actions">
        <button bind:this={addButton} id="add-book" class="primary" type="button" onclick={() => addBook()} aria-disabled={adding}><SymbolIcon name="add" />{adding ? "Adding book…" : "Add book"}</button>
        <span class="drop-hint"><SymbolIcon name="folder" />Or drop an EPUB or PDF here</span>
      </div>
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
          {#each books as book, i (book.id)}
            {@const progress = draftProgress(jobs, book.id)}
            {@const title = book.title || book.id}
            {@const cancelable = cancellableDraft(jobs, book.id)}
            {@const tone = bookStatusTone(book)}
            <li class="motion-select" class:selected={selected === book.id}>
              <div class="book-row">
                <BookCover {title} author={book.author} compact />
                <div class="book-body">
                  <div class="head">
                    <button
                      type="button"
                      id={`book-select-${book.id}`}
                      class="book-select"
                      aria-pressed={selected === book.id}
                      onclick={() => requests.select(book.id)}
                      onkeydown={(event) => moveBookSelection(event, i)}
                    >
                      <strong>{title}</strong>
                    </button>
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
                      <button type="button" class="link-action" onclick={() => document.getElementById("detail-heading")?.focus()}>Go to book details</button>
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
                </div>
              </div>
            </li>
          {/each}
        </ul>
        {#if selected}
          <section class="detail" aria-labelledby="detail-heading">
            <div class="detail-head">
              <BookCover title={detail?.title || selectedBook?.title || "Book details"} author={detail?.author ?? selectedBook?.author} />
              <h3 id="detail-heading" tabindex="-1">{detail?.title || selectedBook?.title || "Book details"}</h3>
            </div>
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
                    <span class="step-title"><SymbolIcon name={stepIcons[step.label] ?? "menu_book"} /><strong>{stepLabels[step.label]}</strong></span>
                    <span class="chip" class:warn={step.status === "failed"} class:ready={step.status === "done"}>{step.status === "done" ? "Done" : step.status === "failed" ? "Failed" : "Pending"}</span>
                    {#if step.note}<span class="step-note">{step.note}</span>{/if}
                  </li>
                {/each}
              </ol>
              <div class="workflow-links" aria-label="Book workflow actions">
                <button type="button" onclick={() => onnavigate("Cast")}><SymbolIcon name="record_voice" />Open Cast</button>
                <button type="button" class="primary" onclick={() => onnavigate("Render")}><SymbolIcon name="headphones" />Open Make audio</button>
                <button type="button" onclick={() => onnavigate("Validate")}><SymbolIcon name="info" />Open Check audio</button>
                <button type="button" onclick={() => onnavigate("Send")}><SymbolIcon name="wifi" />Open Send to tablet</button>
              </div>
            {:else if !detailNote}
              <p role="status">Loading book details…</p>
            {/if}
          </section>
        {:else}
          <section class="detail selection-prompt" aria-labelledby="choose-book-heading">
            <SymbolIcon name="menu_book" large />
            <h3 id="choose-book-heading">Select a book</h3>
            <p>Open a book to review its cast, make audio, or send it to your tablet.</p>
          </section>
        {/if}
      </div>
    {:else if loaded && !loadError}
      <div class="empty">
        <SymbolIcon name="menu_book" large />
        <h3>No books yet.</h3>
        <p>Use Add book to import an EPUB or PDF and start its draft.</p>
      </div>
    {:else if !loadError}
      <p role="status">Loading books…</p>
    {/if}
  </section>

  {#if view !== "Books"}
    {#if books.length === 0}
      <section class="empty view-panel" aria-labelledby={viewHeadings[view]}>
        <SymbolIcon name="menu_book" large />
        <h2 id={viewHeadings[view]} tabindex="-1">{viewTitles[view]}</h2>
        <p>No books yet. Add an EPUB or PDF on the Books screen first.</p>
        <button id="go-to-books" type="button" class="primary" onclick={() => onnavigate("Books")}><SymbolIcon name="menu_book" />Go to Books</button>
      </section>
    {:else if !selected}
      <section class="selection-prompt view-panel" aria-labelledby={viewHeadings[view]}>
        <SymbolIcon name="menu_book" large />
        <h2 id={viewHeadings[view]} tabindex="-1">{viewTitles[view]}</h2>
        <p>Select a book to continue to {viewTitles[view]}.</p>
        <ul class="pick-book-list" aria-label="Choose a book">
          {#each books as book (book.id)}
            <li>
              <button type="button" onclick={() => chooseBookForView(book.id)}>{book.title || book.id}</button>
            </li>
          {/each}
        </ul>
      </section>
    {:else}
      <div class="book-bar">
        <label class="book-switcher">
          Active book
          <select id="active-book" aria-label="Active book" value={selected} onchange={(e) => requests.select(e.currentTarget.value)}>
            {#each books as book (book.id)}
              <option value={book.id}>{book.title || book.id}</option>
            {/each}
          </select>
        </label>
        <button type="button" onclick={() => onnavigate("Books")}>All books</button>
      </div>
      {#if detailNote}
        <div class="recovery">
          <p role="alert">{detailNote}</p>
          <button type="button" onclick={retryDetails}>Retry loading book details</button>
        </div>
      {/if}
      {#if !detail && !detailNote}
        <p role="status">Loading book details…</p>
      {/if}
    {/if}
  {/if}

  {#if selected && detail}
    {#key selected}
      {#if visited.Cast || view === "Cast"}
        <div class="view-panel" hidden={view !== "Cast"}>
          {#if detail.drafted}
            <Cast bookId={selected} />
          {:else}
            <section aria-labelledby="cast-heading">
              <h2 id="cast-heading" tabindex="-1">Cast</h2>
              <p>Cast appears after drafting.</p>
            </section>
          {/if}
        </div>
      {/if}
      {#if visited.Render || view === "Render"}
        <div class="view-panel" hidden={view !== "Render"}>
          <Render
            bookId={selected}
            {detail}
            {device}
            {jobs}
            isPdf={selectedBook?.source_type === "pdf"}
            handoffNote={handoffNoteBookId === selected ? handoffNote : ""}
            handoffActive={trackedHandoff?.bookId === selected}
            onqueued={(jobId, openSendWhenReady) => handleBuildQueued(selected, jobId, openSendWhenReady)}
            oncancelhandoff={() => cancelTrackedHandoff(selected)}
            onclearhandoffnote={clearHandoffNote}
          />
        </div>
      {/if}
      {#if visited.Validate || view === "Validate"}
        <div class="view-panel" hidden={view !== "Validate"}>
          {#key validationRevision}
            <Validate bookId={selected} {detail} onchecked={() => void requests.refresh()} />
          {/key}
        </div>
      {/if}
      {#if visited.Send || view === "Send"}
        <div class="view-panel" hidden={view !== "Send"}>
          {#key sendHandoff?.bookId === selected ? sendHandoff.token : 0}
            <Send
              {detail}
              {jobs}
              onreceived={() => void requests.refresh()}
              bind:address={tabletAddress}
              handoff={sendHandoff?.bookId === selected ? sendHandoff : null}
            />
          {/key}
        </div>
      {/if}
    {/key}
  {/if}
</div>

<style>
  .books-shell { container-type: inline-size; }
  .books-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: var(--space);
    margin-block-end: var(--space-lg);
  }
  .books-header h2 { margin: 0; }
  .header-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--space);
  }
  .drop-hint {
    display: inline-flex;
    align-items: center;
    padding: var(--space-xs) var(--space);
    border: 1px dashed var(--outline);
    border-radius: var(--control-radius);
    color: var(--on-surface-variant);
    font-size: 0.875rem;
  }
  .book-row {
    display: flex;
    align-items: flex-start;
    gap: var(--space-md);
  }
  .book-body {
    flex: 1 1 0;
    min-inline-size: 0;
  }
  .detail-head {
    display: flex;
    flex-wrap: wrap;
    align-items: flex-start;
    gap: var(--space-md);
    margin-block-end: var(--space-md);
  }
  .detail-head h3 {
    flex: 1 1 8rem;
    min-inline-size: 0;
    margin: 0;
  }
  .step-title {
    display: inline-flex;
    align-items: center;
  }
  .workspace { display: grid; align-items: start; gap: var(--space-lg); }
  ul, ol {
    list-style: none;
    padding: 0;
    margin: 0;
  }
  #book-list { display: grid; gap: var(--space); align-self: start; }
  #book-list > li {
    padding: var(--space-md);
    border: 1px solid var(--surface-variant);
    border-radius: var(--control-radius);
    background: var(--surface);
  }
  #book-list > li.selected {
    border-color: var(--primary);
    background: var(--primary-container);
    color: var(--on-primary-container);
  }
  .book-select {
    flex: 1 1 100%;
    min-inline-size: 0;
    padding: 0;
    min-block-size: 2rem;
    border: 0;
    background: transparent;
    color: inherit;
    font: 500 1rem/1.4 var(--body-font);
    text-align: start;
  }
  button.book-select:not(:disabled):not([aria-disabled="true"]):hover { background: transparent; text-decoration: underline; }
  .head,
  .actions,
  .meta,
  .workflow-links {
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
  .link-action { font-size: 0.875rem; }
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
  .selection-prompt h2, .selection-prompt h3, .empty h2, .empty h3 { margin-block-end: var(--space); color: var(--on-surface); }
  .selection-prompt p, .empty p, .recovery p { margin-block-end: var(--space); }
  .recovery { display: grid; justify-items: start; gap: var(--space); margin-block-end: var(--space-md); }
  ol {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(100%, 10rem), 1fr));
    gap: var(--space-md) var(--space-lg);
    margin-block-end: var(--space-lg);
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
  .book-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: var(--space);
    margin-block-end: var(--space-lg);
    padding: var(--space) var(--space-md);
    border: 1px solid var(--surface-variant);
    border-radius: var(--control-radius);
    background: var(--surface-container);
  }
  .book-switcher {
    min-width: 0;
    max-width: 100%;
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--space);
    font-size: 0.875rem;
    color: var(--on-surface-variant);
  }
  .book-switcher select { min-width: 0; max-width: 100%; color: var(--on-surface); }
  .pick-book-list {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
  }
  @container (min-width: 51rem) {
    .workspace { grid-template-columns: minmax(16rem, 19rem) minmax(0, 1fr); }
  }
</style>
