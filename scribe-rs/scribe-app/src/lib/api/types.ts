// Response shapes of docs/api.md sections 3 to 7. Field names match the recorded fixtures.

/** Shaped helper error body (api.md section 2). */
export interface ErrorBody {
  file: string;
  rule: string;
  message: string;
}

export interface Versions {
  scribe: string;
  spec: string[];
  api: number;
}

export interface Health {
  ok: boolean;
}

export type DraftStatus = "drafting" | "done" | "failed" | "cancelled" | "none";
export type ValidationStatus = "verified" | "invalid" | "needs_revalidation" | "none";

export interface BookSummary {
  id: string;
  title: string;
  author: string | null;
  source_file: string | null;
  source_type: "epub" | "pdf" | null;
  chapters: number;
  sentences: number;
  drafted: boolean;
  cast_edited: boolean;
  rendering: boolean;
  rendering_percent: number | null;
  draft_status: DraftStatus;
  bundles: number;
  validation_status?: ValidationStatus;
  valid: boolean;
  on_tablet: boolean;
  transfer: unknown;
}

export interface BooksResponse {
  books: BookSummary[];
}

export interface ChapterEntry {
  index: number;
  title: string;
  sentences: number;
  est_seconds: number;
}

export interface BundleEntry {
  revision?: string | null;
  size_bytes?: number | null;
  source_start?: number;
  source_end?: number;
  receipts?: { destination: string; status: "received" | "updated" | "duplicate" | "copied"; current: boolean }[];
  id: string;
  path: string;
  chapters: number;
  duration_ms: number;
  validation_status?: ValidationStatus;
  valid: boolean;
  errors: ErrorBody[];
}

export interface CastSummary {
  characters: number;
  aliases: number;
  overrides: number;
  character_names: string[];
  has_narrator: boolean;
}

export interface SpeechFinding {
  id: string;
  chapter: number;
  sid: number;
  text: string;
  reasons: string[];
  failure: boolean;
  retried: boolean;
}

export interface BookDetail {
  speech_review?: SpeechFinding[];
  id: string;
  title: string;
  author: string | null;
  source_file: string | null;
  source_sha256: string | null;
  drafted: boolean;
  draft_status: DraftStatus;
  draft_error: ErrorBody | null;
  cast_edited: boolean;
  rendering: boolean;
  rendering_percent: number | null;
  chapters: ChapterEntry[];
  total_sentences: number;
  cast: CastSummary;
  bundles: BundleEntry[];
  bundles_dir: string | null;
  validation_status?: ValidationStatus;
  valid: boolean;
  validation: ErrorBody[];
  on_tablet: boolean;
  transfer: { destination: string; dest_bundle: string; verified: boolean } | null;
}

export interface UploadResult {
  book_id: string;
  filename: string;
  status: "drafting";
  job_id: string;
}

export interface DeleteResult {
  book_id: string;
  removed: string[];
}

export type BuildMode = "listen" | "continue" | "throughput";

export interface BuildRequest {
  codec?: "mp3" | "opus";
  omit_source?: boolean;
  chapters?: string;
  pages?: string;
  device?: string;
  render_speed?: "slow" | "balanced" | "fast";
  mode?: BuildMode;
  position?: number;
}

export interface BuildResult {
  job_id: string;
  book_id: string;
  state: JobState;
}

export interface PlanResult {
  book_id: string;
  title: string;
  source_chapters_total: number;
  selected_chapters: number[];
  cached_chapters: number;
  to_render_chapters: number;
  cached_sentences: number;
  to_render_sentences: number;
  estimated_seconds: number | null;
  rtf_used: number | null;
  page_resolution: string;
  is_range: boolean;
  message: string;
}

export type JobState = "queued" | "running" | "paused" | "done" | "failed" | "cancelled" | "interrupted";
export type JobKind = "build" | "draft" | "voices-sample" | "transfer" | "gpu-setup";

export interface JobSummary {
  cached: number;
  rendered: number;
  audio_ms: number;
  wall_s: number;
}

export interface Job {
  codec?: "mp3" | "opus";
  omit_source?: boolean;
  id: string;
  book_id: string | null;
  kind: JobKind;
  state: JobState;
  created: string;
  updated: string;
  pid: number | null;
  exit: number | null;
  summary: JobSummary;
  render_backend?: {
    engine: "rust" | "python";
    workers: number;
    threads: number;
    reason: string;
  } | null;
  error: ErrorBody | null;
  chapters: string | null;
  pages: string | null;
  device: string | null;
  source_file: string | null;
  voices: string[] | null;
  engine: string | null;
  engine_version: string | null;
  text_hash: string | null;
  bundle: string | null;
  destination: string | null;
  dest_bundle: string | null;
  bundle_id: string | null;
  bundle_revision?: string | null;
  bytes_total: number | null;
  bytes_copied: number | null;
  verification: unknown;
}

export interface JobsResponse {
  jobs: Job[];
}

export type JobChapterState = "ready" | "rendering" | "pending" | "failed";

export interface JobChapterStatus {
  chapter: number;
  state: JobChapterState;
}

export interface JobChaptersResponse {
  chapters: JobChapterStatus[];
}

/** One SSE event body (api.md section 4); phase markers add more keys. */
export interface JobEventData {
  event: string;
  chapter?: number;
  sid?: number | null;
  cached?: number;
  rendered?: number;
  audio_ms?: number;
  wall_s?: number;
  [key: string]: unknown;
}

export interface Settings {
  keep_awake: boolean;
  device: "auto" | "cpu" | "cuda";
}

export interface GpuStatus {
  detected: boolean;
  name: string | null;
  overlay: "none" | "installed" | "broken";
  overlay_dir: string | null;
  active: boolean;
  restart_required: boolean;
  license_url: string;
}

export interface CastStat {
  character: string;
  kind: "narrator" | "character" | "generic";
  voice: string;
  speed: number;
  lines: number;
  minutes: number;
  low: number;
}

export interface MinorEntry {
  speaker: string;
  lines: number;
  resolved: string;
  example: unknown;
}

export interface CastImpact {
  chapters: number[];
  sentences: number;
  requests: number | null;
  estimated_seconds: number | null;
}

export interface CastPayload {
  impact_preview?: boolean;
  book_id: string;
  mtime: number;
  has_comments: boolean;
  /** The cast document itself stays opaque; Python owns its shape. */
  cast: Record<string, unknown>;
  first_person: string;
  stats: CastStat[];
  minor: MinorEntry[];
  quotes_total: number;
  low_confidence_total: number;
  has_audio: boolean;
  validation: ErrorBody[];
  comment_warning?: string;
  affected?: { quotes: number; chapters?: number[] };
  saved_comments?: unknown;
}

export interface PatchResult extends CastPayload {
  applied: number;
}

export interface QuoteEntry {
  chapter: number;
  block: number;
  quote: number;
  text: string;
  speaker: string;
  confidence: "high" | "low";
  rule?: string;
  resolved?: string | null;
  resolved_roles?: string[];
  overridden?: boolean;
}

export interface SpeakerSuggestion {
  suggested_speaker: string | null;
  evidence: string | null;
  elapsed_ms: number;
}

export interface QuotesPage {
  book_id: string;
  total: number;
  page: number;
  per_page: number;
  confidence: "all" | "low";
  quotes: QuoteEntry[];
}

export interface ScenePassage {
  title: string;
  mtime: number;
  lines: { text: string; speaker: string; selected: boolean }[];
}

export interface CastReport {
  book_id: string;
  mtime: number;
  markdown: string;
  html: string;
  low_confidence: QuoteEntry[];
}

export interface VoiceDetail {
  name: string;
  locale: string;
  gender: string;
}

export interface VoicesResponse {
  voices: string[];
  source: "engine" | "palette";
  engine: string;
  engine_version: string;
  sample_text: string;
  text_hash: string;
  details: VoiceDetail[];
  note?: string;
}

export interface SampleResult {
  cached?: boolean;
  job_id?: string;
  state?: JobState;
  voices: string[];
  engine: string;
  engine_version: string;
  text_hash: string;
  coalesced?: boolean;
}

export interface ValidateResult {
  book_id: string;
  valid: boolean;
  validation: ErrorBody[];
  bundles: BundleEntry[];
}

export type NarrationProfile = "default" | "natural" | "dramatic" | "fast";

export interface NarrationRule {
  match: string;
  say: string;
}

export interface NarrationSettings {
  profile: NarrationProfile;
  rules: NarrationRule[];
  revision: string;
}

export interface NarrationSaveRequest {
  profile: NarrationProfile;
  rules: NarrationRule[];
  revision: string;
}

export interface NarrationSelectionScope {
  chapters?: string;
  pages?: string;
}

export interface NarrationMatchesRequest extends NarrationSelectionScope {
  profile: NarrationProfile;
  rules: NarrationRule[];
}

export interface NarrationMatchCount {
  inside: number;
  outside: number;
  other_chapters: number[];
}

export interface NarrationMatchesResult {
  counts: NarrationMatchCount[];
  first_chapter: number;
}

export interface NarrationPreviewRequest extends NarrationMatchesRequest {
  chapter?: number;
  sid?: number;
  count: number;
}
