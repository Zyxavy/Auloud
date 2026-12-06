<script lang="ts">
  import { authedFetch, get, parseError } from "../lib/api/client.ts";
  import type { BooksResponse, BookSummary, Job, JobsResponse, UploadResult } from "../lib/api/types.ts";
  import { pickBook } from "../lib/dialog.ts";
  import { bookStatus, bookStatusTone, draftProgress, shortTitle } from "../lib/logic/books.ts";

  let books = $state<BookSummary[]>([]);
  let jobs = $state<Job[]>([]);
  let loaded = $state(false);
  let loadError = $state("");
  let note = $state("");
  let adding = $state(false);
  let refreshing = false;

  async function refresh() {
    if (refreshing) return;
    refreshing = true;
    try {
      [books, jobs] = await Promise.all([
        get<BooksResponse>("/api/books").then((r) => r.books),
        get<JobsResponse>("/api/jobs").then((r) => r.jobs),
      ]);
      loaded = true;
      loadError = "";
    } catch (err) {
      loadError = err instanceof Error ? `Could not load books: ${err.message}` : "Could not load books";
    } finally {
      refreshing = false;
    }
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

  $effect(() => {
    refresh();
    const timer = setInterval(refresh, 3000);
    return () => clearInterval(timer);
  });
</script>

<section aria-labelledby="books-heading">
  <h2 id="books-heading">Books</h2>
  <button type="button" onclick={addBook} aria-disabled={adding}>Add book</button>
  {#if loadError}<p role="alert">{loadError}</p>{/if}
  {#if note}<p role="status">{note}</p>{/if}

  {#if loaded && books.length === 0}
    <p>No books yet. Add book to draft your first.</p>
  {:else}
    <ul aria-label="Books">
      {#each books as book (book.id)}
        {@const progress = draftProgress(jobs, book.id)}
        <li>
          <div class="head">
            <strong>{book.title === "" ? book.id : shortTitle(book.title)}</strong>
            <span class="chip" class:warn={bookStatusTone(book) === "warn"}>{bookStatus(book)}</span>
            {#if progress}<span>{progress}</span>{/if}
          </div>
          <div class="meta">
            <span>{book.sentences} sentences, {book.chapters} chapters</span>
            {#if book.bundles > 0}
              <span>{book.valid ? `${book.bundles} bundles, valid` : `${book.bundles} bundles`}</span>
            {/if}
            {#if book.cast_edited}<span>cast edited</span>{/if}
          </div>
        </li>
      {/each}
    </ul>
  {/if}
</section>

<style>
  h2 {
    color: var(--oxblood);
  }
  button {
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--oxblood);
    border-radius: var(--radius);
    background: transparent;
    color: var(--oxblood);
  }
  ul {
    list-style: none;
    padding: 0;
  }
  li {
    margin-block: var(--space);
    padding: var(--space) calc(var(--space) * 2);
    border: 1px solid var(--sage);
    border-radius: var(--radius);
  }
  .head,
  .meta {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space);
    align-items: center;
  }
  .meta {
    font-size: 0.9em;
  }
  .chip {
    padding: 0 var(--space);
    border: 1px solid var(--sage);
    border-radius: var(--radius);
  }
  .chip.warn {
    border-color: var(--oxblood);
    color: var(--oxblood);
    font-weight: 600;
  }
</style>
