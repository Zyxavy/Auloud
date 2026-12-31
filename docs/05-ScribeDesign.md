# Scribe Design (PC/server tool)

Scribe turns an EPUB or PDF into a book bundle (see `03-BundleSpec.md`). Language: Python 3.11+. License: AGPL-3.0-or-later (see D-024).

## 1. Commands

See the [Scribe JSON contract](cli-agent-contract.md) for automation.

All flags verified against `scribe <cmd> --help` on Windows 11 (CP10). `<book>` accepts EPUB or PDF.

| Command | What it does |
| --- | --- |
| `scribe draft <book> --work-dir <path>` | Parse, clean, split, tag speakers. Writes `<work-dir>/<book-id>/` with `script.json`, a draft `cast.yaml` and `cast_report.md`. No audio yet. Default `--work-dir .scribe`. |
| `scribe build <book> --work-dir <path> --out-dir <path> --models-dir models --strict --no-progress` | Render audio from the work folder (using your edited `cast.yaml`) and write the bundle. Resumable. Default output `bundles/<book-id>`. `--strict` aborts on the first chapter error; `--no-progress` disables the rich bar. |
| `scribe validate <bundle>` | Run the bundle checks from the spec (fails loudly, no traceback). |
| `scribe inspect <bundle> --speakers` | Print chapters, durations, speakers, sample sentences (`--speakers` adds per-speaker lines and spoken seconds). |
| `scribe doctor --models-dir models` | Check Python, ffmpeg/ffprobe, espeak-ng, TTS engine, models, spaCy, PyMuPDF, GPU. Prints a table plus `To fix:` hints; never installs or downloads. |
| `scribe voices --sample --out-dir <path> --models-dir models --speed 1.0` | List Kokoro voices, or with `--sample` render one WAV per voice (default `logs/voice-samples` plus `voices.txt`). |
| `scribe version` | Print the Scribe version. |

There is no `--cast` flag: `draft` writes the draft `cast.yaml` into the work folder and `build` reads your edited copy from there.

`build` accepts `--engine {auto,python,rust}` (default `auto`, D-218: rust when VRAM fits a worker, else python). Python checks the sentence cache before it starts Rust. Each unique missing Kokoro request belongs to the first selected chapter that needs it. Rust reports when it has filled that chapter's requests. A chapter that shares requests waits for every owner. Piper stays in Python. See [speech reuse](perf/speech-reuse.md) for the desktop checks. Python admits the chapter when a render slot is available, then assembles, encodes and validates the private pair while later batches run. See [chapter readiness](perf/chapter-pipeline.md) for the handoff and sequential comparison. The orchestrator binary is located via `SCRIBE_ORCHESTRATOR`, then the packaged path, then a cargo build, and `scribe doctor` reports it.

Typical flow: `draft`, edit `cast.yaml`, `build`, `validate`, copy to the tablet.

## 2. Pipeline

```
EPUB/PDF -> extract -> clean -> split sentences -> detect dialogue -> attribute speakers
   -> cast.yaml (edit) -> [Stage A: prep (phonemize/cache-key, optional workers)]
   -> [Stage B: inference workers (K sessions, device auto/cpu/cuda)]
   -> [Stage C: encode pool (ffmpeg, cap 2)] -> [Stage D: ordered assembler]
   -> write text JSON + manifest -> validate
```

Staged render (Option A): prep is skipped by default (phonemize <1% of wall
time); inference runs K sessions (default 2 on CUDA, 1 on CPU); MP3 encoding
overlaps synthesis via a 2-process pool; assembly stays single-process and
in order. Sequential path remains available with `--workers 1` /
`--inference-workers 1`.

Work folder (`.scribe/<book-id>/`):

```
script.json        # tagged text, no audio
cast.yaml          # characters and voices (you edit this)
cast_report.md     # low-confidence lines to review
cache/             # synthesized sentence audio, keyed by hash
out/               # the finished bundle
```

### Sentence cache

Scribe writes loose 24-bit FLAC files by default. With `SCRIBE_CACHE_FORMAT=sqlite16`, workers store 16-bit FLAC blobs in each book's `cache/speech.sqlite3`. SQLite uses WAL and a 10-second busy timeout. Workers commit once per synthesis frame. Both formats use the same sentence keys and float32 assembly spool.

See [Scribe cache storage](perf/scribe-p12.md) for fallback, lock handling, pruning, and publication tradeoffs.

## 3. Data model

```python
Sentence(sid, text, speaker, spans, confidence)
Block(id, type, level, sentences)      # heading | para | quote | break
Chapter(index, title, blocks)
Book(id, title, author, type, chapters)
```

`script.json` is this model serialized. Audio timings (`start_ms`, `end_ms`) are added only at build time.

## 4. Extraction and cleaning

**EPUB:** `ebooklib` to read the spine in order, `BeautifulSoup` (lxml) to walk each chapter's HTML.

- `h1-h3` become headings; `p` become paragraphs; `blockquote` becomes quote; `hr` or centered asterisks become breaks.
- Keep `em/i` and `strong/b` as `spans`.
- Drop: nav pages, copyright boilerplate, empty paragraphs, footnote markers, image-only pages (log them).
- Merge tiny chapters (under about 200 words) into the next one; give untitled chapters "Chapter N".

**PDF:** PyMuPDF text extraction (pinned `pymupdf>=1.28.2`), then remove repeated headers and footers and page numbers, join hyphenated line breaks, rebuild paragraphs from line spacing. Scanned PDFs with no text layer fail as a draft error (no OCR). Each sentence keeps its 1-based source `page`; the writer computes `pages` marks from final timings (spec v1.1). If the result looks bad (high ratio of short lines), the draft report warns "this PDF looks messy".

**Normalization:** NFC, curly quotes preserved, expand nothing automatically. Add a small replacement file (`pronounce.yaml`) for names and words the TTS mispronounces.

## 5. Sentence splitting

Use `pysbd`. Post-fix: do not split after common abbreviations (Mr., Mrs., Dr., St.), and never split inside a quotation mark pair unless the quote is over 3 sentences.

## 6. Dialogue detection

A small state machine over each paragraph:

- Quote openers: `"`, `“`. Closers: `"`, `”`. Single quotes `‘ ’` count only when no double quotes are in the paragraph.
- **Multi-paragraph quotes:** a paragraph that starts with an opener but never closes continues into the next paragraph, which starts with another opener.
- **Mixed sentences:** a sentence like `"We should leave," she said.` is split at quote boundaries into two sentence records: `"We should leave,"` (dialogue) and `she said.` (narration). The Player joins sentences in a paragraph inline, so the display looks unchanged.
- Apostrophes inside words and stray quote characters are ignored; unbalanced quotes are logged, and the paragraph is treated as narration.

Each sentence gets `kind = narration | dialogue`.

## 7. Speaker attribution (rules, in order)

1. **Explicit tag in the same or adjacent narration:** patterns like `"..." <Name> said/asked/replied/whispered/shouted`, `<Name> said, "..."`. Confidence high.
2. **Pronoun tag:** `he/she said`. Resolve to the most recently mentioned character whose gender matches (from name lists or previous pronouns). Confidence medium.
3. **Alternation:** in a run of short dialogue-only paragraphs between two known speakers, alternate. Confidence medium.
4. **Continuation:** a multi-paragraph quote keeps its speaker.
5. **Fallback:** the previous dialogue speaker, or `dialogue_default`. Confidence low.

Character names come from spaCy `PERSON` entities (`en_core_web_sm`), filtered by frequency near speech verbs. Only the top N characters (default 5) get their own voice; everyone else uses the gender-matched generic voice.

`cast_report.md` lists low-confidence lines with a bit of context so you can fix them in `cast.yaml` (per-line overrides by `sid` or by a regex).

## 8. `cast.yaml`

```yaml
narrator:
  engine: kokoro
  voice: af_sarah
  speed: 1.0
characters:
  Ana:     { voice: bf_emma,  speed: 1.0, pitch: 1.05 }
  Marcus:  { voice: am_adam,  speed: 0.95, pitch: 0.97 }
default_female: { voice: af_bella }
default_male:   { voice: am_michael }
aliases:
  Ana: [Anastasia, "Miss Vega"]
overrides:
  - { chapter: 3, sid: 41, speaker: Marcus }
  - { match: "^\"Run!\"", speaker: Ana }
```

Voice names above are examples; check the names your installed Kokoro version provides. Speed offsets apply; pitch values are accepted and ignored in v1 (no pitch shifting).

Optional emotion nudges (D-210). `scribe build --emotion {off,speed,speed+gain}` (default `off`) multiplies each dialogue sentence's speed by a small factor derived from its attribution cue (`shouted angrily`, `whispered`). Detection uses the speech verb first, then an adverb on that verb; it never reads the dialogue text. The tag is computed at draft time, stored per sentence in `script.json`, and ignored by the bundle format. Users may override with a top-level `emotion_modifiers:` map or disable a character with `emotion: off`. Untagged lines are byte-identical to a build without the feature.

## 9. Synthesis

```python
class TTSEngine:
    sample_rate: int
    def synth(self, text: str, voice: str, speed: float) -> np.ndarray: ...
```

Implementations: `KokoroEngine` (native 24 kHz, matching the spec) and `PiperEngine` (resampled to 24 kHz). Adding an engine means one new class.

- **Cache:** each sentence's audio is stored under a hash of (text, voice, speed, pitch, engine version). Editing `cast.yaml` re-synthesizes only changed lines. Builds resume after a crash.
- **Pauses (silence inserted after each sentence):** 250 ms sentence, 500 ms paragraph, 800 ms heading, 1000 ms scene break. Configurable.
- **Loudness:** deterministic peak gain to -1 dBFS per voice plus a chapter peak cap. Gain leaves sentence lengths and cache keys unchanged.
- **Long text:** synthesize one sentence at a time (keeps engines within their limits and gives exact timings).

## 10. Assembly and timings

Before assembly, `inspect_speech` uses the optional Rust `scribe_inspect_speech` function to check sentence audio. Python maps its result to ordered reason codes and falls back to NumPy if needed. The [P13 speech benchmark](perf/scribe-p13.md#speech-inspection) found identical reason lists across 544 calls per round.

Chapter exports spool float32 speech to a private temporary file while collecting voice peaks and counting speech and pause samples. Each sentence starts at the current offset and ends before its following pause. Convert both offsets to milliseconds only when recording timings.

Replay at most 48,000 samples at a time, apply voice and chapter gain in sequence, and insert silence from the timing plan. Rust handles peak detection and PCM16 conversion with a NumPy fallback. Pipe mono 24 kHz PCM16 into FFmpeg for 64 kbps CBR MP3. Check the encoded duration with ffprobe against the sample count within 50 ms. The encoder releases the spool on completion, cancellation or failure. See [Phase 2 measurements](perf/rust-migration-phase2.md).

Each chapter keeps one FFprobe result during a build. Encode or resume checks the audio SHA-256 around the probe. Bundle validation reuses that result only for a matching staged copy. Explicit validation always probes rendered audio again. The [P13 export benchmark](perf/scribe-p13.md#export-and-explicit-validation) measured 50 probes for 50 unchanged chapters, down from 100. FFprobe remains authoritative under D-255 because the experimental MP3 inspector accepted damaged payloads.

## 11. Module layout

```
scribe/
  cli.py            # typer commands
  extract/          # epub.py, pdf.py, clean.py
  text/             # sentences.py, dialogue.py, speakers.py, cast.py
  tts/              # base.py, kokoro.py, piper.py, cache.py, inference.py
  audio/            # assemble.py, encode.py
  bundle/           # writer.py, validate.py, models.py
  tests/
```

## 12. Dependencies

`ebooklib`, `beautifulsoup4`, `lxml`, `pysbd`, `spacy` (+ URL-pinned `en_core_web_sm`), `pyyaml`, `numpy`, `soundfile`, `typer`, `rich`, `pytest`; TTS: `kokoro-onnx` + `onnxruntime` (needs `espeak-ng` 1.52.0); `ffmpeg` and `ffprobe` on PATH; `pymupdf` pinned (PDF text extraction); optional `pyrubberband` (unused: pitch is ignored in v1).

## 13. Errors and logging

- Fail early on missing ffmpeg or models; print how to install.
- [Narration settings](perf/narration.md) in Make audio let readers compare pacing and respell names for one book. CLI builds read the same saved settings. A pause change reassembles the selection using cached speech.
- [Listen during rendering](perf/listen.md) in Make audio. The CLI accepts `--mode listen`, `--mode continue --position 217` or `--mode throughput` (default). Position is a source chapter. Missing or unselected positions use the first selected chapter.
- [Speech review](perf/speech-review.md) checks sentence audio before assembly. Desktop builds and `scribe build --review-speech` pause before export for unresolved warnings or missing speech (exit 3). Listen, accept or queue a single retry in Make audio, then resume the job or repeat the CLI command with the same work folder. Without the flag the CLI reports findings and continues.
- A bad chapter logs a warning and, in strict mode (`--strict`), aborts.
- Every run writes `scribe.log` with counts: chapters, sentences, dialogue lines, low-confidence lines, seconds of audio, real-time factor.

## 14. Testing

- Unit tests: quote splitting (curly, straight, multi-paragraph, unbalanced), abbreviations, speaker rules.
- Golden test: a small public-domain EPUB whose script JSON and timing structure are checked in.
- Bundle test: `validate` on every produced bundle in CI.
