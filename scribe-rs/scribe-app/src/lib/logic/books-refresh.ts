import { get } from "../api/client.ts";
import type { BookDetail, BooksResponse, BookSummary, Job, JobsResponse } from "../api/types.ts";

export interface BooksSnapshot {
  books: BookSummary[];
  jobs: Job[];
  unavailable: boolean;
  loaded: boolean;
  loadError: string;
  selected: string | null;
  detail: BookDetail | null;
  detailNote: string;
}

const emptyLibrary: BooksSnapshot = {
  books: [], jobs: [], unavailable: false, loaded: false, loadError: "", selected: null, detail: null, detailNote: "",
};

export class BooksRefresh {
  snapshot = emptyLibrary;
  private jobsVersion = 0;
  private jobsPending = false;
  private readonly active: () => boolean;
  private listVersion = 0;
  private detailVersion = 0;
  private listPending = false;
  private detailPending = false;
  private readonly publish: (snapshot: BooksSnapshot) => void;

  constructor(publish: (snapshot: BooksSnapshot) => void, active: () => boolean) {
    this.active = active;
    this.publish = publish;
  }

  private update(patch: Partial<BooksSnapshot>) {
    this.snapshot = { ...this.snapshot, ...patch };
    this.publish(this.snapshot);
  }

  select(id: string) {
    if (id === this.snapshot.selected) return;
    this.update({ selected: id, detail: null, detailNote: "" });
    return this.refreshDetail();
  }

  /** Apply an already-fetched fresh detail for the active book and supersede in-flight detail polls. */
  applyDetail(bookId: string, detail: BookDetail): boolean {
    if (this.snapshot.selected !== bookId || detail.id !== bookId) return false;
    this.detailVersion++;
    this.detailPending = false;
    this.update({ detail, detailNote: "" });
    return true;
  }

  async refreshJobs() {
    const version = ++this.jobsVersion;
    this.jobsPending = true;
    try {
      const { jobs } = await get<JobsResponse>("/api/jobs");
      if (version === this.jobsVersion) this.update({ jobs, unavailable: false });
    } catch {
      if (version === this.jobsVersion) this.update({ unavailable: true });
    } finally {
      if (version === this.jobsVersion) this.jobsPending = false;
    }
  }

  async refresh(forceDetail = true) {
    if (forceDetail || !this.jobsPending) void this.refreshJobs();
    if (!forceDetail && this.listPending) return false;
    const version = ++this.listVersion;
    this.listPending = true;
    try {
      const { books } = await get<BooksResponse>("/api/books");
      if (version !== this.listVersion) return false;
      const { selected } = this.snapshot;
      const removed = selected !== null && !books.some((book) => book.id === selected);
      if (removed) {
        this.detailVersion++;
        this.detailPending = false;
      }
      const clearDetail = removed ? { selected: null, detail: null, detailNote: "" } : {};
      this.update({ books, loaded: true, loadError: "", ...clearDetail });
      if (forceDetail || !this.detailPending) void this.refreshDetail();
      return true;
    } catch (error) {
      if (version === this.listVersion) this.update({ loadError: requestError("Could not load books", error) });
      return false;
    } finally {
      if (version === this.listVersion) this.listPending = false;
    }
  }

  async refreshDetail() {
    const id = this.snapshot.selected;
    if (!id || !this.active()) return false;
    const version = ++this.detailVersion;
    this.detailPending = true;
    try {
      const detail = await get<BookDetail>(`/api/books/${encodeURIComponent(id)}`);
      if (version !== this.detailVersion) return false;
      this.update({ detail, detailNote: "" });
      return true;
    } catch (error) {
      if (version === this.detailVersion) this.update({ detailNote: requestError("Could not load detail", error) });
      return false;
    } finally {
      if (version === this.detailVersion) this.detailPending = false;
    }
  }

  poll() {
    // A slow detail read can finish while list polling keeps jobs current.
    void this.refresh(false);
  }

  stop() {
    this.jobsVersion++;
    this.jobsPending = false;
    this.listVersion++;
    this.detailVersion++;
    this.listPending = false;
    this.detailPending = false;
    this.update(emptyLibrary);
  }
}

function requestError(message: string, error: unknown): string {
  return error instanceof Error ? `${message}: ${error.message}` : message;
}
