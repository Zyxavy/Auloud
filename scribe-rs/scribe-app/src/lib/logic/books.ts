// Book list helpers ported from scribe-ui/src/books.rs (the stepper moves with TS4).
import type { BookSummary, Job } from "../api/types.ts";
import { canCancel, isTerminal } from "./progress.ts";

export type Tone = "neutral" | "warn";

const TITLE_LIMIT = 60;

/** Row titles truncate so a 200-char title cannot push the chips off the row. */
export function shortTitle(title: string): string {
  const chars = [...title];
  return chars.length <= TITLE_LIMIT ? title : chars.slice(0, TITLE_LIMIT - 1).join("") + "…";
}

/** Newest non-terminal draft job for a book (the jobs list is newest first). */
export function draftJob(jobs: Job[], bookId: string): Job | null {
  return (
    jobs.find((j) => j.book_id === bookId && j.kind === "draft" && !isTerminal(j.state)) ??
    null
  );
}

/** The draft job Cancel draft would act on, or null (an interrupted draft offers Resume instead). */
export function cancellableDraft(jobs: Job[], bookId: string): Job | null {
  const job = draftJob(jobs, bookId);
  return job && canCancel(job.state) ? job : null;
}

/** Draft progress line, or null when no draft runs. */
export function draftProgress(jobs: Job[], bookId: string): string | null {
  const job = draftJob(jobs, bookId);
  return job ? `${job.state}: ${job.summary.rendered + job.summary.cached} sentences` : null;
}

/** Job row title: the book's short title, else the raw id (sample jobs carry no book). */
export function jobBookTitle(books: BookSummary[], job: Job): string {
  const book = books.find((b) => b.id === job.book_id);
  if (book) return book.title === "" ? job.book_id : shortTitle(book.title);
  return job.book_id === "" ? job.kind : job.book_id;
}

/** One-line status chip (rendering wins over draft). */
export function bookStatus(book: BookSummary): string {
  if (!book.rendering) return `draft: ${book.draft_status}`;
  return book.rendering_percent == null ? "rendering" : `rendering ${book.rendering_percent}%`;
}

/** A failed or cancelled draft is the only bad news; a render in flight reads neutral. */
export function bookStatusTone(book: BookSummary): Tone {
  return !book.rendering && ["failed", "cancelled"].includes(book.draft_status) ? "warn" : "neutral";
}
