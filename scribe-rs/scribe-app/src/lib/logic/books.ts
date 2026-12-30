// Book list helpers and the detail stepper, ported from scribe-ui/src/books.rs.
import type { BookDetail, BookSummary, Job } from "../api/types.ts";
import { jobControls, isTerminal } from "./progress.ts";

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
  return job && jobControls(job.kind, job.state).cancel ? job : null;
}

/** Draft progress line, or null when no draft runs. */
export function draftProgress(jobs: Job[], bookId: string): string | null {
  const job = draftJob(jobs, bookId);
  return job ? `${job.state}: ${job.summary.rendered + job.summary.cached} sentences` : null;
}

/** Job row title: the book's short title, else the raw id (sample jobs carry no book). */
export function jobBookTitle(books: BookSummary[], job: Job): string {
  const book = books.find((b) => b.id === job.book_id);
  if (book && book.title !== "") return shortTitle(book.title);
  return job.book_id || job.kind;
}

/** One-line status chip (rendering wins over draft). */
export function bookStatus(book: BookSummary): string {
  if (book.rendering) return book.rendering_percent == null ? "Making audio" : `Making audio ${book.rendering_percent}%`;
  if (book.draft_status === "failed") return "Draft failed";
  if (book.draft_status === "cancelled") return "Draft cancelled";
  if (book.draft_status === "drafting") return "Drafting";
  if (book.validation_status === "needs_revalidation") return "Audio needs checking";
  if (book.validation_status === "invalid") return "Audio check failed";
  if (book.valid) return "Ready";
  if (book.bundles > 0) return "Audio needs checking";
  return book.draft_status === "done" ? "Draft ready" : "Not made yet";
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
  let validate: [StepStatus, string];
  if (noBundles) validate = ["pending", "nothing to validate"];
  else if (detail.validation_status === "needs_revalidation") validate = ["pending", "audio needs checking"];
  else if (detail.valid) validate = ["done", "audio checks passed"];
  else validate = ["failed", "audio check failed"];
  const receipts = detail.bundles.flatMap((bundle) => bundle.receipts ?? []);
  let transfer = "not sent to tablet";
  if (detail.on_tablet) transfer = "on tablet";
  else if (receipts.some((r) => r.current && r.status !== "copied")) transfer = "some audiobooks received";
  else if (receipts.some((r) => r.status !== "copied")) transfer = "previous version sent";
  else if (receipts.some((r) => r.current)) transfer = "copied to folder";
  return [
    { label: "extract", status: ok(detail.total_sentences > 0), note: `${detail.total_sentences} sentences` },
    { label: "draft", status: draft[0], note: draft[1] },
    {
      label: "cast",
      status: ok(hasNarrator),
      note: castEdited && hasNarrator ? "cast changed: make audio again to apply" : hasNarrator ? "narrator assigned" : "no cast yet",
    },
    { label: "render", status: ok(!noBundles), note: noBundles ? "no audio yet" : `${detail.bundles.length} ${detail.bundles.length === 1 ? "audiobook" : "audiobooks"}` },
    { label: "validate", status: validate[0], note: validate[1] },
    { label: "transfer", status: ok(detail.on_tablet), note: transfer },
  ];
}
