// Book list helpers and the detail stepper, ported from scribe-ui/src/books.rs.
import type { BookDetail, BookSummary, Job } from "../api/types.ts";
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

export type StepStatus = "done" | "pending" | "failed";

/** One stepper row (extract, draft, cast, render, validate, transfer). */
export interface StepState {
  label: string;
  status: StepStatus;
  note: string;
}

/** Read-only stepper from a book detail plus the list's cast-edited flag (the detail document does not carry it). */
export function stepper(detail: BookDetail, castEdited: boolean): StepState[] {
  const ok = (b: boolean): StepStatus => (b ? "done" : "pending");
  let draft: [StepStatus, string];
  switch (detail.draft_status) {
    case "done":
      draft = ["done", `${detail.chapters.length} chapters`];
      break;
    case "failed":
    case "cancelled":
      draft = ["failed", `draft ${detail.draft_status}`];
      break;
    case "drafting":
      draft = ["pending", "drafting…"];
      break;
    default:
      draft = ["pending", "not drafted"];
  }
  const hasNarrator = detail.cast?.has_narrator === true;
  const noBundles = detail.bundles.length === 0;
  const validate: [StepStatus, string] = detail.valid
    ? ["done", "bundle validates"]
    : noBundles
      ? ["pending", "nothing to validate"]
      : ["failed", "bundle invalid"];
  return [
    { label: "extract", status: ok(detail.total_sentences > 0), note: `${detail.total_sentences} sentences` },
    { label: "draft", status: draft[0], note: draft[1] },
    {
      label: "cast",
      status: ok(hasNarrator),
      note: castEdited && hasNarrator ? "edited since draft: re-render to apply" : hasNarrator ? "narrator assigned" : "no cast yet",
    },
    { label: "render", status: ok(!noBundles), note: noBundles ? "no bundles" : `${detail.bundles.length} bundles` },
    { label: "validate", status: validate[0], note: validate[1] },
    { label: "transfer", status: ok(detail.on_tablet), note: detail.on_tablet ? "on tablet" : "not transferred" },
  ];
}
