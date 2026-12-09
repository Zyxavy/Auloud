import { get } from "../api/client.ts";
import type { BookDetail, BooksResponse, BookSummary, Job, JobsResponse } from "../api/types.ts";

export interface BooksSnapshot {
  books: BookSummary[];
  jobs: Job[];
  loaded: boolean;
  loadError: string;
  selected: string | null;
  detail: BookDetail | null;
  detailNote: string;
}

export class BooksRefresh {
  snapshot: BooksSnapshot = {
    books: [], jobs: [], loaded: false, loadError: "", selected: null, detail: null, detailNote: "",
  };
  private listVersion = 0;
  private detailVersion = 0;
  private listPending = false;
  private detailPending = false;
  private readonly publish: (snapshot: BooksSnapshot) => void;

  constructor(publish: (snapshot: BooksSnapshot) => void) {
    this.publish = publish;
  }

  private update(patch: Partial<BooksSnapshot>) {
    this.snapshot = { ...this.snapshot, ...patch };
    this.publish(this.snapshot);
  }

  select(id: string) {
    if (id === this.snapshot.selected) return;
    this.update({ selected: id, detail: null, detailNote: "" });
    void this.refreshDetail();
  }

  async refresh(forceDetail = true) {
    const version = ++this.listVersion;
    this.listPending = true;
    try {
      const [{ books }, { jobs }] = await Promise.all([
        get<BooksResponse>("/api/books"), get<JobsResponse>("/api/jobs"),
      ]);
      if (version !== this.listVersion) return false;
      const { selected } = this.snapshot;
      const removed = selected !== null && !books.some((book) => book.id === selected);
      if (removed) {
        this.detailVersion++;
        this.detailPending = false;
      }
      const clearDetail = removed ? { selected: null, detail: null, detailNote: "" } : {};
      this.update({ books, jobs, loaded: true, loadError: "", ...clearDetail });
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
    if (!id) return false;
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
    if (!this.listPending) void this.refresh(false);
  }

  stop() {
    this.listVersion++;
    this.detailVersion++;
    this.listPending = false;
    this.detailPending = false;
  }
}

function requestError(message: string, error: unknown): string {
  return error instanceof Error ? `${message}: ${error.message}` : message;
}
