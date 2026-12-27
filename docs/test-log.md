# Test log (v2)

Automated and device evidence for the v2 slices. The v1 log is archived at
`docs/archive/v1/test-log.md` and is left untouched.

## PDF7 to PDF9, 2026-12-27

Full Player verification passed 47 driver tests, 2,065 Core and 2,107 Full JVM tests with three skips per flavor, lint, release builds, licenses and manifests. On the physical SM-T500, Android 12, isolated reader instrumentation passed 11/11 per flavor. The Core release trial passed 93 PDF1 invocations. The [PDF9 report](perf/player-pdf9.md) includes the preview cancellation fix, repeated preview and jump measurements, device limitations and raw trials. The owner deferred lock tests.

---
## Slice 9 IN5 sentence-boundary agreement (2026-10-06, JVM only, no device claimed)

Method: every para/quote block text in
`spec/fixtures/ingest-parity/*.json` (the same texts IN4 parity proves
equal to the Kotlin pipeline's own block texts) was split with the real
Scribe `split_paragraph` and with Kotlin `SentenceSplitter.splitParagraph`;
per-paragraph sentence-text sequences were compared exactly. Both sides
round-trip every paragraph byte for byte (asserted in the probe).

Corpus: 15 paragraphs (scribe-golden, partial-golden, multivoice-golden,
epub2-minimal; no quote blocks exist in the goldens), 161 Scribe sentences.

Result: 15/15 paragraphs exact (100.0%), 161/161 sentences identical,
same sentence count on every paragraph. Verdict: keep the D-080 rule set
(platform iterator plus Scribe post-fixes); no fuller port. Recorded in D-086.

Environment: Windows 11, OpenJDK 21 (JDK `BreakIterator`, not Android ICU).
The tablet runs different BreakIterator tables, so IN10 re-checks these
numbers on device.

Unit tests: `SentenceSplitterTest`, 41 tests (round trip incl. double
spaces, tabs, newlines, padding, curly quotes, abbreviations at
boundaries, span edge-trim interaction; abbreviations; initials;
ellipses incl. ellipsis-plus-quote; short/long/curly/nested/single
quotes; headings; chapter sid runs; span crossing/nested/inside/split).
Full Player suite green (see the IN5 report).

---

## Slice 9 IN6 dialogue run agreement (2026-10-06, JVM only, no device claimed)

Method: the full on-device chain (container reader plus structure
pipeline plus `SentenceSplitter` plus `DialogueTagger.tagChapter`) ran
over every covered parity fixture; per-block narration/dialogue runs
(kind plus text, adjacent same-kind sentences merged) were compared
exactly with `spec/fixtures/ingest-parity/*.json`. Every block's run
texts were also joined back to its block text (rule 10.1 spacing check).

Corpus: 4 covered fixtures (scribe-golden, partial-golden,
multivoice-golden, epub2-minimal), 8 chapters, 22 blocks, 15 blocks
with runs, 16 runs total (7 heading/break blocks carry sentences but no
runs by parity-file design; their join-to-text was checked instead).

Result: 16/16 runs exact (100%), 22/22 block joins exact, zero
differences. The `multivoice-golden` anchor is pinned: `"We should
leave,"` as dialogue plus ` Alice said.` as narration. Verdict: run
parity met, no extra rules needed. Recorded in D-087.

Sentence-count note: run agreement is the acceptance bar (plan decision
2), and sentence counts agree on all golden blocks. One known
sentence-level difference lives only in synthetic vectors, not the
goldens: a multi-sentence single-quoted region yields one glued dialogue
sentence on the device versus N sentences in Scribe (the IN5
singles-glue compensation, reused never forked), with identical runs.
See D-087.

Environment: Windows 11, OpenJDK 21 (JDK `BreakIterator`, not Android
ICU). Same caveat as IN5: IN10 re-checks on device with real books.

Unit tests: `DialogueTaggerTest`, 24 tests (all 23 shared vectors replay
exactly with round trip, plus mechanics: continuation keys/flags, gold
quote keys, unbalanced/stray/unclosed warnings, scare units, chapter
sids with headings/breaks, span rebasing, five split-pair cases,
apostrophes, nested singles); `DialogueParityTest`, 2 tests (covered
fixtures plus the multivoice anchor). Full Player suite green: 660
tests, 0 failures (634 baseline plus 26 new).

## Slice 9 IN10 device acceptance (2026-10-06, Galaxy Tab E, owner-run)

Build: dev/v2 debug APK (`app-debug.apk`, Slice 8 + 9). Scribe range
bundle used for playback regression: Throne of Magical Arcana ch 278-280
(30:12 audio, RTF 4.38x, bundle validates).

- Rendered-bundle playback on the tablet: pass (278-280 plays).
- EPUB import on the tablet: pass (chapter list, readable text,
  dialogue marked).
- Imported book correctly offers Read + "render audio to listen" hint;
  no Listen path, no crash, no fake playback: pass (IN9 gate holds on
  device).
- Corrupt/DRM failure messages, duplicate re-import, close/reopen
  position restore: pass per owner ("tested everything and it works
  well").
- Import times per book: not recorded.
- Remaining device backlog (not Slice 9): Room v1-v2 migration upgrade
  path, NoClassDefFoundError long-run proof, Slice 8 audition/adapter/
  pack listing, sentence/run agreement re-check on quote-heavy books.

---

## Slice 10 RN10 beep self-check (2026-10-06, JVM only, no device claimed)

What RN10 proved on the JVM: the debug beep engine is deterministic
(same input gives byte-identical PCM), tones are 500 ms at 24 kHz with
440 Hz plus 110 Hz per sentence index, and the debug action renders the
4-tone test chapter through the real RN4 spool plus RN5 assembly plus
RN6 encoder chain with known positions (tone starts 0/1000/2000/3000
ms, ends 500 ms later, duration 4000 ms, 96000 samples). The emitted
manifest plus chapter JSON validate against the RN1 spec rules with
zero errors. The offset computation (`BeepOffset`) is pinned on
synthetic data: constant offsets recovered exactly, even-count x.5
medians round half-even, jitter reports offset plus max deviation, and
the onset detector finds synthetic tone starts within 3 samples.
Release behavior is unchanged (gate tests pin the debug-only wiring
plus registry exclusion both ways).

Provisional fixture value: `encoder_offset_ms` 0 (unchanged until the
Tab E measurement below replaces it). AAC 50 ms tolerance unchanged.

Full Player suite green: 988 tests, 0 failures (954 baseline plus 34
new: 12 BeepTtsEngineTest, 11 BeepOffsetTest, 5 BeepSelfCheckTest, 6
BeepDebugGateTest). Lint clean (0 issues).

---

## Slice 10 RN11 beep chapter (owner device procedure, NOT run)

Do this on the Galaxy Tab E with a debug APK (release builds hide the
beep card by design):

1. Open Settings, then Voices. Confirm the engine row lists `beep`
   (debug only) and a "Beep self-check (debug)" card sits at the
   bottom of the screen.
2. Tap "Render beep chapter". The status line reports the bundle path
   under cache (`beep-check/`), the 4 tone starts, the duration, and
   that validation is clean. If it reports a failure instead, copy the
   exact line into this log and stop.
3. Ear and eye check (RN11 acceptance): import or open the rendered
   chapter so it plays with read-along. Each beep must sound distinct
   (440/550/660/770 Hz) and the highlight must flip at each beep
   within about 300 ms.
4. Offset measurement: copy `audio/ch001.m4a` to the PC, decode to PCM
   (`ffmpeg -i ch001.m4a -ac 1 -ar 24000 beep.wav`), and find the four
   tone onsets (threshold 0.08 with 200 ms re-arm silence, same rule as
   `BeepOffset.detectOnsets`, or by eye in an audio editor). Known
   starts are 0/1000/2000/3000 ms.
5. Feed known vs measured starts into `BeepOffset.diagnose` (or compute
   the median difference by hand): the median is the new
   `encoder_offset_ms` constant (0 when measured zero), and the max
   deviation decides the tolerance (small keeps the provisional 50 ms
   AAC rule; large means RN1 records a looser AAC number with this
   evidence).
6. Record here: build, the four measured onsets, the diagnosed offset
   and deviation, and the highlight verdict (pass or fail with notes).

Result: not run (owner job).

---

## Slice 11 VS7 device acceptance (2026-10-09, Galaxy Tab E, owner-run)

Build: dev/v2 debug APK (`app-debug.apk`, 136.7 MB, built
2026-10-09, slices 8+9+10+11 through VS6).

Owner verdict on issue #18: "everything works great",
proceed. All checklist boxes pass: dialogue-only voice
change stales only dialogue chapters; narrator speed
change stales all rendered with plausible impact numbers;
re-render while listening elsewhere glitch-free; position
preserved through re-render of the current chapter;
cancel keeps old audio playing with the chapter Stale;
real-line audition plus A/B compare good by ear for both
roles; Scribe book voices visible with editing disabled;
chips/badges/counts match reality; Voices link opens the
book voice screen; mixed-voice banner with one-tap
finish; engine mapping preview sensible.

Two verdicts with consequences:
- KEEP choice: owner wants save-without-rendering, not
  discard. Implemented post-run as c1e231a (KEEP shares
  the LATER persist path, no render start; D-123
  updated; LATER-vs-KEEP behavior-identical, stated
  honestly, no fake distinction).
- Estimates: owner reports predicted time "pretty close
  to the real time". No precise predicted-vs-actual
  numbers recorded, so the Slice 10 provisional
  constants (RTF band, 400 ms/word) stand untuned.

---

## Slice 10 RN11 device acceptance (2026-10-08, Galaxy Tab E, owner-run)

Build: dev/v2 debug APK (`app-debug.apk`, 136.6 MB, built
2026-10-08 21:36, slices 8+9+10 plus the RN9 hub-routing
fix 57f480b).

Owner verdict on issue #16: all boxes pass, "no issue",
"everything is perfect". Functional pass covers: beep
chapter render + validation on device with highlight
flipping at each beep within about 300 ms; System TTS
chapter render with read-along (narrator/dialogue distinct
and level-matched, tag pauses natural); multi-chapter
render while charging with screen off; kill mid-render
then resume without redoing finished sentences;
unplug/replug with charging-only on (pause + resume);
partial-book playback with unrendered chapters marked and
the end-of-rendered-portion message; swipe-away with the
render continuing; existing Scribe books still play with
read-along.

Not recorded: the four measured beep onsets, the precise
`encoder_offset_ms` number, max onset deviation,
estimate-vs-actual figures, RTF numbers. The highlight
verdict passing by ear and eye bounds the real offset
inside the 300 ms check window; the fixture value
`encoder_offset_ms` 0 stands as provisional, the 50 ms AAC
tolerance stands, and the D-109 spec question (nonzero
offset vs first-start-0) stays open for lack of a nonzero
measurement: nothing observed contradicts first-start-0,
so no spec amendment was needed.

## VC1 license implementation (agent, 2026-10-09, D-126 option A)

Commands (from player/, all with --no-daemon):

- `.\gradlew.bat :app:assembleCoreDebug` - BUILD SUCCESSFUL (1m 55s)
- `.\gradlew.bat :app:assembleFullDebug` - BUILD SUCCESSFUL (1m 45s)
- `.\gradlew.bat :app:licenseScan` - PASS both:
  core app-core-debug.apk (256 entries, no lib markers);
  full app-full-debug.apk (16 lib entries, notices present).
  Cross-checked by unzipping both APKs: core has no
  sherpa/onnx/espeak/gpl entries; full has 16 .so files
  (libonnxruntime + 3 sherpa libs x 4 ABIs) plus
  assets/gpl-3.0.txt, assets/SOURCE_OFFER.txt, assets/NOTICE.txt.
- `.\gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest`
  - first run: 1340 core tests, 1 failure in
    UnrenderedReaderViewModelTest.jumpToChapter_loadsStartAndSaves
    (the known pre-existing debounce flake, VC5 owns the fix);
    it passes in isolation, unrelated to VC1.
  - full rerun with --rerun-tasks: 243 result files, 2688 tests,
    0 failures, 0 errors across both flavors. Includes the moved
    SherpaPiperEngineTest (testFull only) and the new per-flavor
    FlavorLicensesTest suites (testCore + testFull).

The scan is intentionally not wired into `check` (every test run
would then build two APKs); run the exact assemble + licenseScan
command above to re-verify. Release-build R8/manifest checks and all
device checks stay with VC2/VC7 (owner).

## VC2 release engineering (agent, 2026-10-09, D-129)

Version 2.0.0, versionCode 2 (v1 was 1.0.0/code 1). Signing keeps the
v1 convention (local.properties key, debug fallback + warning); the
release doc is rewritten flavor-aware as `docs/ReleaseSigning.md` (the
v1 sheet stays in `docs/archive/v1/`). No new dependency, no new
permission, minSdk 24 unchanged.

Commands (from player/, all with --no-daemon):

- `.\gradlew.bat :app:assembleCoreRelease :app:assembleFullRelease`
  - BUILD SUCCESSFUL (5m 37s, R8 minify + resource shrink on both).
    One added keep rule (sherpa-onnx JNI bridge for `full`); no other
    keep change needed. Both APKs are debug-signed: no release
    keystore is configured on this machine, so the owner signs the
    distribution build with the real key (same key as v1 for the VC3
    over-install proof).
- `.\gradlew.bat :app:licenseScan :app:releaseManifestCheck`
  - licenseScan PASS both: core app-core-release.apk (224 entries, no
    lib markers); full app-full-release.apk (8 lib entries, notices
    present). The new releaseManifestCheck PASSes every merged release
    manifest (no INTERNET).
- `.\gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest`
  - 2688 tests (1340 core + 1348 full), 0 failures, 0 errors.
    (Stale pre-flavor result dirs ignored in the count.)

Sizes (release APKs):

- app-core-release.apk: 3.5 MB. Only native lib is
  libandroidx.graphics.path.so (Compose, 10 KB); no sherpa/onnx/espeak.
- app-full-release.apk: 55.4 MB. Per-ABI native weight (uncompressed):
  arm64-v8a 30.5 MB, armeabi-v7a 21.2 MB (4 sherpa/onnx libs each).
  x86/x86_64 excluded by the new `abiFilters` (about 70 MB raw saved
  against the 4-ABI spike build at about 130 MB). No per-ABI splits:
  one universal APK per flavor keeps sideloading simple (D-129).

Debug gating unchanged and pinned (`BeepDebugGateTest`,
`ReleaseGuardsTest`, `RenderDebugGateTest` all green in the suite
above); the spike entry stays `BuildConfig.DEBUG`-gated (spike deletion
waits for the SysLong verdict in VC0).

Not claimed: anything on the tablet. The smoke checklist in
`docs/ReleaseSigning.md` is OWNER-RUN; the VC3 over-install proof and
the VC7 soak stay with the owner (VC8).

---

## VC3 upgrade path, JVM parts (agent, 2026-10-09, no device claimed)

Commands (from player/, all with --no-daemon):

- `.\gradlew.bat :app:testCoreDebugUnitTest --tests
  "app.auloud.player.bundle.VC3CompatibilityMatrixTest"` - 4/4 green
  (first run, before docs edits).
- `.\gradlew.bat :app:testCoreDebugUnitTest
  :app:testFullDebugUnitTest` - full flavor failed once in
  `UnrenderedReaderViewModelTest.initialLoad_missingSavedSid_fallsBackToChapterStart`
  (expected saved (0, sid 1), got sentenceSid=99); passes in
  isolation. Same known-flaky class as the VC1 run (VC5 owns the
  debounce fix); unrelated to VC3 (this change only adds a test
  class with no shared state).
- Same command with `--rerun-tasks`: BUILD SUCCESSFUL, 2696 tests
  (1344 core + 1352 full), 0 failures, 0 errors. VC2 baseline was
  2688; the +8 is the new `VC3CompatibilityMatrixTest` (4 tests x 2
  flavors).

Compatibility matrix (format x reader-version x result, all on JVM):

- v1 MP3 bundle (`spec/fixtures/valid-bundle/`, spec 1.0) x v2
  reader: parse OK, `BundleValidator.validate` clean, gate Playable,
  `buildPlayable` 2 items (1832400 ms, 1640100 ms), all paths and
  URIs non-blank. PASS.
- Scribe (PC) bundle (`spec/fixtures/scribe-golden/`, spec 1.1, real
  Scribe pipeline output) x v2 reader: parse OK, validate clean,
  gate Playable, `buildPlayable` 2 items (7450 ms each). PASS.
- PC multi-voice bundle (`spec/fixtures/multivoice-golden/`, spec
  1.0, narrator plus Alice voices) x v2 reader: parse OK, validate
  clean, gate Playable, `buildPlayable` 1 item (1550 ms). PASS.
- 2.0 book (`spec/fixtures/unrendered-golden/`, spec 2.0) x v1
  reader: the v1.0.0 tree is not checked out here, so its gate
  cannot run on this JVM. Read instead at tag `v1.0.0`
  (`player/.../bundle/BundleValidator.kt`): specVersion must be
  "1.0", "1.1" or "1.2", else the named error
  `manifest.json: spec_version "2.0" must be "1.0", "1.1" or "1.2"`.
  A 2.0 book therefore takes the refusal branch; refusal
  cleanliness (named error with file plus rule plus version, no
  throw, fixture dir byte-identical before/after) is proven through
  the same-shaped refusal path in this tree. PASS at the version
  boundary, stated honestly.

Room v1-to-v2 migration: NO JVM test, infeasible with this
harness, and no fake test written instead. Exact reasons: the v1
schema was never exported (`exportSchema = false` in v1; only
`player/app/schemas/.../2.json` exists), and unit tests are plain
JVM JUnit with no Robolectric or room-testing (adding either is a
new dependency needing owner approval). The ms-to-NULL-sid rule the
device check must confirm comes from `ProgressEntity`: `sentenceSid`
is null for ms-based positions (every row written before v2), which
is what the nullable `ADD COLUMN` in `MIGRATION_1_2` yields for
existing rows. Data survival is proven by the owner-run over-install
procedure (`v1.0.0` install, import plus progress, install `2.0.0`
over it with the same key), now written as unticked OWNER-RUN steps
in `docs/ReleaseSigning.md` ("VC3 over-install procedure").

No new dependency, no permission change, no bundle-format change.
Not claimed: anything on the tablet.

---

## VC5 quality sweep (agent, 2026-10-09, JVM only, no device claimed)

### Sentence agreement (quote-heavy probe)

Method: 18 self-authored quote-heavy paragraphs (straight and curly
dialogue with tags, multi-sentence quotes short and long, abbreviations
and initials in dialogue, ellipsis dialogue, scare quotes,
apostrophes, single-quote-mode dialogue, a multi-paragraph open-quote
continuation, a stray inch-mark, question/exclamation dialogue, plus
one narration-only control) ran through the real Scribe splitters
(`text.sentences.split_paragraph` per paragraph plus
`text.dialogue.split_chapter_dialogue` over the chapter) and through
the real on-device chain (`SentenceSplitter.splitChapter` plus
`DialogueTagger.tagChapter`) via a throwaway probe test (deleted after
the run; no fixture committed, no copyrighted text used). Per-block
sentence-text sequences, tagged (text, kind) sequences, and
narration/dialogue runs (adjacent same-kind sentences merged, the IN6
acceptance shape) were compared exactly. Both sides round-trip every
paragraph byte for byte (asserted in both harnesses).

Result:

- Sentences: 17/18 blocks exact; 41 of 44 Scribe sentences identical
  (Kotlin yields 46: the one differing block splits after closing
  `?"`/`!"` before the dialogue tag where pysbd glues -
  `"Are you coming?"` / `he asked.` / `"Yes!"` / `she cried.`).
  Baseline-iterator behavior, erased downstream: the tagged texts on
  that block agree exactly on both sides.
- Tagged sentences: 17/18 blocks exact. The one diff is the known
  accepted singles-glue compensation (multi-sentence single-quoted
  region: 1 glued dialogue sentence on device vs 4 in Scribe,
  recorded in the IN6 entry and D-087).
- Runs: 18/18 blocks, 34/34 runs exact (100%).

Verdict: numbers are good, Android rules left alone (no code change).
The sentence-level `?"`-tag split is BreakIterator baseline behavior,
not a ported rule, and dialogue splitting normalizes it away; adding a
glue rule would fork from Scribe for no user-facing gain.

Environment: Windows 11, OpenJDK 21 (JDK `BreakIterator`, not Android
ICU). The tablet runs different BreakIterator tables; the device
re-check stays owner-deferred with the soak (VC7).

### Flake fix (UnrenderedReaderViewModelTest on virtual time)

Root cause: the class used `Dispatchers.Unconfined` with real-time
`delay` debounces plus a 2 s wall-clock poll loop (`awaitSaved`). Under
full-suite load the settle or the initial save did not land inside the
window (VC1 run: `jumpToChapter_loadsStartAndSaves`; VC3 run:
`initialLoad_missingSavedSid_fallsBackToChapterStart` with the seeded
sid 99 still stored at timeout). Both pass in isolation.

Fix: the whole class now runs on `runTest` with a
`StandardTestDispatcher` injected through the existing `dispatcher`
constructor seam (production code untouched). Real-time waits are gone:
initial loads and saves settle via `advanceUntilIdle`, and the debounce
test proves last-report-wins explicitly (report, advance 25 of 50 ms,
report again, advance past the debounce, assert sid 2 plus the saved
row). The class runs in 0.2 s wall time with zero timing dependence.

One test-only artifact added: `kotlinx-coroutines-test` 1.9.0
(version-matched to the pinned coroutines 1.9.0, same Apache-2.0
license; `testImplementation` only, never ships in either APK, so no
minSdk, permission, or license-scan impact). The Slice 12 plan
prescribes virtual time for this fix, which needs this artifact; no
production dependency added. `ReaderViewModelTest` keeps the same
real-time pattern but has no recorded flake, so it is left alone.

Proof (from player/, all with --no-daemon):

- `.\gradlew.bat :app:testCoreDebugUnitTest --tests
  "app.auloud.player.reader.UnrenderedReaderViewModelTest"
  --rerun-tasks` - 13/13 green.
- `.\gradlew.bat :app:testCoreDebugUnitTest
  :app:testFullDebugUnitTest --rerun-tasks` - three consecutive full
  runs, each 2696 tests (1344 core + 1352 full), 0 failures, 0 errors.
- `.\gradlew.bat :app:lintCoreDebug :app:lintFullDebug` - BUILD
  SUCCESSFUL, 0 errors on both flavors (46 warnings + 2 info per
  flavor, all pre-existing classes: pinned-version notices, which
  need owner approval to change, plus prior Compose/service notes;
  none in files this package touches except the generic version
  notice on the new test artifact).

### TODO/FIXME sweep and backlog

- `TODO|FIXME` over the repo: no hits in Player code or tests. The
  only matches are the Slice 12 plan prose naming this sweep and a
  Scribe UI8 stub note (owner future work, not cheap). Nothing to fix.
- Cheap backlog item (D-124 follow-up: complete-book bulk
  delete-stale-audio routing): judged NOT small and left out. It needs
  a delete path in `BookScreen` (which has no panel VM today), a
  manifest reload to flip complete to partial mid-screen, safe
  handling of the live playback/reader controllers holding deleted
  audio, confirm dialogs on both the Listen and Read branches, and
  tests. Honest deferral, no stub left behind.

No new production dependency, no permission change, no bundle-format
change. Not claimed: anything on the tablet (listening checks and the
device sentence re-check stay owner-deferred).

---

## VC6 docs pass (agent, 2026-10-09, docs only, no device claimed)

Prose only: no code, no bundle-format, no dependency change. README
gains the v2 on-device section (EPUB import to playing rendered book,
requirements, core/full flavors plus model packs, offline System TTS
voice prep, limitations, OWNER-RUN walkthrough with unchecked boxes);
new `docs/07-TestPlan.md` holds the v2 test plan (suites, owner device
rounds, VC8 gate) so the `07-TestPlan.md` pointers in
`docs/archive/v2/plans/Slice12.md` resolve; short v2
addendum appended to `docs/01-PRD.md`; Slice 12 status plus the decided
DCO box in `docs/archive/v2/09-V2Roadmap.md`; v2 status notes in `README.md` and
`docs/04-Roadmap.md`; the open `08-Licenses.md` box annotated, none
ticked. No new DECISIONS entry (no new product decision). Link check:
every path named above exists at head (`docs/07-TestPlan.md`,
`docs/ReleaseSigning.md`, `docs/constants.md`, `docs/test-log.md`,
`docs/archive/v2/plans/Slice12.md`, `docs/08-Licenses.md`,
`docs/archive/v2/09-V2Roadmap.md`, `docs/04-Roadmap.md`, `docs/01-PRD.md`,
`docs/archive/v1/07-Testplan.md`). The README walkthrough is written
for a fresh install but unrun: do not claim it until the owner ticks
its boxes on the Tab E.

---

## UX1 tablet fix batch (agent, 2026-10-10, JVM only, no device claimed)

Owner-reported batch (D-130): hub Listen entry, charging-gate removal,
voice-dropdown feedback, real buttons, synth IPC saving. No bundle-format,
dependency, or permission change. All device proof stays owner-run.

- Charging gate deleted outright (`PAUSE_CHARGER`, `chargingOnly`,
  `isCharging`, ChargingRow, prefs key, service message, error mapping);
  temperature plus storage guards untouched. Renders run unplugged.
- Hub Listen button plus per-row Play buttons ride the existing
  `openChapter`/`partialChapterTarget` path (gating single-sourced).
- Voice dropdown names its empty state ("Loading voices..." while the
  engines start, "No voices available" plus Reload after) reusing the
  existing `refresh()` load path; no new engine code.
- Synth overhead, safe part only: `SystemTtsAdapter.synthesize` no
  longer calls `installedVoices()` per sentence (the driver validates
  the name and fails the render the same way); `AndroidSystemTtsDriver`
  skips redundant `setSpeechRate`/`setVoice` calls when voice plus rate
  are unchanged. No sentence batching, no timing-math touch.
- Remaining per-sentence cost (~3 s/sentence on the Tab E per the
  owner) is engine-bound until a device RTF re-measure (owner job):
  re-record the System TTS RTF band from the debug overlay during the
  soak and retune `RENDER_RTF_LOW`/`RENDER_RTF_HIGH` plus
  `EST_MS_PER_WORD` from real renders (`docs/constants.md` procedure).

Not claimed: anything on the tablet (listen path by ear/eye, dropdown
on cold open, render RTF from the debug overlay, unplugged render runs).

---

## Slice 12 close-out waivers (owner, 2026-10-10, no device numbers)

Three gates closed by owner waiver instead of measurement (D-131, D-132):

- SysLong bench waived. Hypothesis verdict from Tab E specs (quad
  Cortex-A7 1.3 GHz, about 1.5 GB RAM, 32-bit) plus bands in hand
  (System TTS 0.86x to 2.56x, Piper 0.36x, owner-measured about
  3 s/sentence): streaming NOT feasible on the Tab E; v2 is
  background rendering, render-ahead stays NextN 5, Slice 13 is
  faster-devices-only. Flagged as hypothesis: no bench ran, and the
  `:spike` module is retained so a measured SysLong can overturn it.
- Beep onset measurement waived. Offset gate closed with the standing
  default (offset 0, 50 ms AAC tolerance, finalize still refuses
  nonzero). No evidence contradicts first-start-0.
- Source offer filled: Name Zyxary, Email kentandrewparejas@gmail.com,
  URL https://github.com/Zyxavy/Auloud (tag v2.0.0). Embedded in the
  rebuilt `full` release below; owner confirm of the NOTICE.full GPL
  paragraphs still owed before any `full` distribution.

Soak: owner reports multi-day soak good (one-line verdict, no
per-box numbers recorded).

Still owner-open (batched device round): VC2 smoke checklist, VC3
over-install proof, VC8 release tagging.

NOTICE.full confirm recorded 2026-10-10: owner confirmed both GPL
paragraphs (redistribute/modify under GPL-3.0-or-later with text in
assets/gpl-3.0.txt; Corresponding Source via assets/SOURCE_OFFER.txt
valid 3+ years) may ship with the filled offer (Zyxary /
kentandrewparejas@gmail.com / github Zyxavy/Auloud tag v2.0.0).

2026-10-10 correction to the SysLong waiver above: owner evidence
(ReadEra reads aloud on the tablet via live system TTS) challenges
the infeasibility hypothesis. ReadEra uses a live `speak()`
architecture; our band numbers describe the `synthesizeToFile` render
path and do not transfer. Streaming feasibility returns to OPEN for
a live architecture, gated on Slice 13 design plus measurement
(D-131 amended). Background rendering stays the v2.0 story.

---

## VC8 release (2026-10-10): smoke + over-install pass, tagged

Owner verdict: smoke checklist and over-install procedure both
"good and complete" (flavor not specified). Boxes ticked in
`docs/ReleaseSigning.md` on that verdict (the conditional fallback
box marked N/A, nothing lost). Release criteria (`archive/v2/09-V2Roadmap.md`
section 6) all ticked with evidence bases; `07-TestPlan.md` device
rounds ticked. Release APKs at head: core 3.5 MB, full 55.4 MB,
`licenseScan` + `releaseManifestCheck` green, suites green both
flavors. Tags: `slice-12`, `v2.0.0`. Not pushed (push needs owner
permission); until `dev/v2` plus tags are pushed, the SOURCE_OFFER
URL (tag v2.0.0) does not resolve. GitHub tracker admin still owed
(tools down).

---

## Slice 13 ST0: live-`speak()` gate tooling ready (agent, 2026-10-10)

Agent half done; gate numbers are owner device work (not claimed here).
- New pure-Kotlin `StreamGapStats` (`player/app/.../tts/`, thresholds
  median 150 ms / p95 400 ms / max 1 s per Slice13 decision 1): 10/10
  JVM tests green (`:app:testCoreDebugUnitTest --tests
  "...StreamGapStatsTest"`, BUILD SUCCESSFUL).
- Spike app (throwaway, `:spike:assembleDebug` green) gains four live
  buttons using `speak()` to audio out, not `synthesizeToFile`:
  Live20 (20 sentences at 1.0x + 1.5x, start latency + gap verdict),
  LiveSw (narrator/dialogue alternation on one instance, overall +
  switch-only gaps), Live2x (same alternation across two instances,
  sequential hand-off), LiveSil (silent-utterance accuracy at
  100/250/1000 ms).
- Owner run sheet (cool tablet, ReadEra engine + other engine if any):
  tap Live20, LiveSw, Live2x, LiveSil with the screen on, Export, paste
  `spike-results.txt` back; then Live20 once more with the screen off
  and report whether audio continued (a kill is itself gate data for
  ST4). Still owed: stop/restart latency and the 30-minute screen-off
  run (ST0 list), recorded when the numbers land.

## Slice 13 ST0 verdict: NO-GO on the Tab E (owner numbers, 2026-10-10)

Spike `09:54` run, Tab E confirmed (sdk 25, 7.1.1, 32-bit, 1427 MB,
battery 98 to 96%, temp 33.9 to 38.7 C). Thresholds: median 150 ms,
p95 400 ms, max 1 s; start-listen goal a second or two.

- Live20 single voice at 1.0x: n=19, med 526 ms, p95 1648 ms, max
  1648 ms, start latency 10241 ms. NO-GO.
- Live20 single voice at 1.5x: n=19, med 401 ms, p95 658 ms, max
  658 ms, start latency 51307 ms. NO-GO (the 51 s start smells of
  engine warmup variance, not architecture; the gaps alone fail).
- LiveSw one-instance alternation: all med 476 ms, switch-only med
  483 ms, p95 622 ms. NO-GO.
- Live2x two-instance hand-off: med 963 ms, p95 5012 ms, max 5012 ms.
  Dramatically worse; one instance is the less-bad variant by 4-5x.
- LiveSil pause accuracy: 100 ms reads 101, 250 reads 250, 1000 reads
  1000. Silent utterances are exact; pacing is not the problem.
- Context: file-synthesis SysLong on the same run 0.40 RTF
  (NEITHER); the old `systemWarmedRtf` line reads 14.07 with a 20 s
  per-switch gap, confirming those numbers were switch-cost-polluted
  (Samsung voice switching is catastrophic) and never described live
  speech. Piper file path about 0.30x, two models 274 MB (fits RAM,
  still far too slow).

Caveats: the spike picked ru-ru/es-es voices (first offline pair, not
English); a re-run with English voices is available on request but the
margins (best med 2.7x over, best start latency 5x over the goal) do
not justify more device time for the verdict. The screen-off
continuation and 30-minute run were not reported and are moot: with
half-second median gaps the path fails sitting still.

Verdict (D-137): NO-GO, including the single-voice reduced go (Live20
single-voice also fails). Background rendering stays the listening
path. The ST1-ST6 code stays behind `GATE_PASSED=false` as the
faster-device head start, not deleted; `docs/archive/v2/streaming.md` is the
retained design. Slice 13 ends here per plan section 6.

2026-10-10 override (D-138): owner ordered the gate GO anyway ("good
enough", variant (a)). Numbers above stand unchanged; verdict and
`GATE_PASSED` flip, `slice-13` re-tags, #19 reopens to ST7. ST7 by ear
is the next verdict.

Gate-flip verification (agent, 2026-10-10, commit 416b65e tree):
core suite 1417 green + `lintCoreDebug` green; full suite 1425 green
+ `lintFullDebug` green. Both flavors build (`app-core-debug.apk`
14.8 MB, gate-passed, for the ST7 round).

ST7-fix round (agent, 2026-10-10, commit 7444632): owner device
report found three gaps (Listen-now opened silent text with no
autoplay; no voice chosen refused silently; 10 s start with no
feedback; dead mode row). Fixes: hub/chapter autoplay into the
stream (requested chapter wins the fresh-load race via
`pendingStreamChapter`), engine-default voice fallback for unchosen
roles (`streamVoiceNameOrDefault`, non-system still refuses),
"Preparing live voice" spinner (playing with no sid yet), mode-row
Listen buttons start the voice. Verified: core 1419 + full 1427
green, `lintCoreDebug` green; rebuilt `app-core-debug.apk` (14.9 MB)
for the retest.

Slice 13 accepted (owner, 2026-10-10, "that should be it for this
slice"): no per-box ST7 detail reported; acceptance is on the owner
statement, same standing as the v2 soak one-liner. `slice-13`
re-tags at 7444632 (the actual end state); #19 closes.

## V2.1 release build (agent, 2026-10-10, commit 64efd81)

> **Superseded 2026-10-26.** This was the 2.1.0 build. The release tag for
> the v2 line is now `v2.1.6` (tagged at `d678ef1`, the ST7 follow-up
> plus the SOURCE_OFFER fix); `v2.1.0` was deleted because it pointed at
> `dcd43f4`, before the three ST7 fixes. The shipped APK is the 2.1.6
> one in the section below. The numbers here stand as the 2.1.0 record.

Version `2.1.0`, `versionCode` 3 (bump + source-offer tag v2.1.0).
Signed release APKs (release key CN=Auloud, V2 signature; both flavors
share cert `985d45a2...28c9041611`, so either upgrades a v1/v2 install
in place): core 3.5 MB, full 55.4 MB. aapt confirms
`app.auloud.player` code 3 / 2.1.0 / minSdk 24. `licenseScan` PASS all
four APKs; `releaseManifestCheck` PASS (no INTERNET, all three
manifests); both unit suites green on the bumped tree. Tags:
`v2.1.0` at 64efd81 (plus previously unpushed `slice-12`, `v2.0.0`).

- core SHA256: D877BC59C12EF5ECEE79632D08F1EFB9ACA5AEAF7BB21F52CD22AC68FDC11242
- full SHA256: 292D6CC37007CC6E9B5BDBA8535109BC9493138B4D608452834AD7258FEC721D

Not claimed: 2.0.0-to-2.1.0 over-install proof and release smoke on
the tablet (owner device work, same checklist as VC3/VC8). Push +
tags, GitHub release page, and PR are owner-side (this environment
has no git push auth; no MCP release/upload tools exist).

## V2.1.6 release build (agent, 2026-10-26; tag `v2.1.6` at `d678ef1`, the ST7 fixes plus the SOURCE_OFFER fix)

The shipped v2 build. `versionName` "2.1.6", `versionCode` 11 (bump from
2.1.0 code 3). Signed release APK (release key CN=Auloud, V2 signature;
the `full` flavor upgrades a v1/v2 install in place on the same cert
`985d45a2...28c9041611`): `full` 64,592,736 B.

- full SHA256: `72F52FBAA1A57562234A8DC41E3E391AF9D2BF5AF905F3DAE0CADFC7E146D8C0`
  (`player/app/build/outputs/apk/full/release/app-full-release.apk`,
  built 2026-10-26 11:39, after the ST7 fixes)
  - The 10:52 build (sha256 `80156D74…`) carried `assets/SOURCE_OFFER.txt`
    naming `tag v2.1.0`, which had been deleted. Rebuilt with the offer
    pointing at `v2.1.6`; verified by unzipping the APK.
- `:app:lintFullDebug`, `:app:assembleFullRelease`, `:app:releaseManifestCheck`
  BUILD SUCCESSFUL; `licenseScan` PASS (INTERNET present in `full`, absent
  in `core`; no `ACCESS_WIFI_STATE`)
- `:app:testFullDebugUnitTest` 1576 pass, `:app:testCoreDebugUnitTest`
  1553 pass on the tagged tree
- Tag: `v2.1.6` at `d678ef1` (the SOURCE_OFFER fix moved it off `ec3b84d`).
  Replaces the stale `v2.1.0` tag, which had pointed at `dcd43f4` (before
  the ST7 fixes).

Owner device round on the 2.1.6 full build (2026-10-26, no adb):

- **Imported books open (issue #25, closed).** The spinner-past-120-s
  symptom on imported EPUBs and PDFs is gone on the current build. The
  fix it asked for was already shipped: the render-panel load runs under
  a stall budget that names the stage it stopped in
  (`RenderPanelViewModel.kt:82-106`), the chapter-list load is its own
  guarded path (`ChapterLoad.kt:36-70`), and `BookScreen.kt` sets
  `chapters` before the stale scan runs on `Dispatchers.IO`. The report
  was confirming the fix on device, not finding a new defect.

Still open in the 2.1.6 device round: cross-book stop, Listen on B after
A, highlight, preparing state, chapter-end or failure during a switch,
forced re-send replacement, progress save across a book switch, and the
2.0.0-to-2.1.6 over-install proof.
(cross-book stop, Listen on B after A, highlight, preparing state,
chapter-end or failure during a switch, forced re-send replacement,
progress save across a book switch) - owner device work. Push, the
GitHub release page and the PR are owner-side (this environment has no
git push auth).

## TR1 manifest-check scope fix (agent, 2026-10-23)

`releaseManifestCheck` now scans only the merged `coreRelease` and
`fullRelease` manifests. Run from `player/` after the release build:

    .\gradlew.bat --no-daemon :app:releaseManifestCheck

Result: PASS on `processCoreReleaseMainManifest` and
`processFullReleaseMainManifest` with `android.permission.INTERNET`
present. The stale `release/processReleaseMainManifest` output from
2026-10-05 is excluded. The both-flavor unit suites include
`ReleaseManifestTest`, which asserts the source `INTERNET` permission
and no `ACCESS_WIFI_STATE`; both green on 2026-10-23.

## Slice 22 / v3.0.0 (owner, 2026-10-26)

Owner acceptance for the last v3 slice, per `docs/archive/v3/acceptance-slice22.md`.
One-line verdicts, same standing as the v2 soak one-liners; no per-box
numbers were recorded.

- Soak (SO1): run, good. A full multi-voice novel from add-book through
  a transferred bundle, including a mid-render app kill and resume, pause
  and resume, and a range re-render; `scribe validate` clean against the
  Python workflow's bundle.
- Render speed tiers: render good. The tier-vs-worker-count check (8
  workers on `fast`, 1 on `slow`) was not separately recorded.
- Licenses screen (`Settings` > `Licenses`): fair.
- Clean machine: still documented setup only (D-157); no verified
  clean-machine claim.
- Linux: still no artifact (D-190).

`v3.0.0` tagged at the commit below. Agent gates on the tagged tree
(`cargo test`, `cargo clippy --workspace --all-targets -D warnings`,
`cargo deny check`, `uv run pytest`, `uv run ruff check .`, both packer
runs) were green on 2026-10-19 and are not re-run here; the audit commits
since then are Player-side (v2 line) and do not touch the Scribe tree.

## V4 Casting CA4: Crime and Punishment baseline (agent, 2026-11-30)

Command (in `scribe/`): `uv run python -m dev.eval_speakers --predictor resolved --script <C&P work>/script.json --cast <C&P work>/cast.yaml --book crime-and-punishment --json-out local-gold/baseline-cp.json`. Gold: `crime-and-punishment-2ch.yaml` re-anchored in CA3 (105 lines, 0 uncertain). Rules version 3. Source: the Standard Ebooks EPUB in the speakers-gold README.

| Bucket | Correct / total | Accuracy |
|---|---|---|
| Overall | 13/105 | 12.4% |
| High confidence | 3/13 | 23.1% |
| Medium confidence | 4/30 | 13.3% |
| Low confidence | 6/62 | 9.7% |
| Rule explicit | 3/13 | 23.1% |
| Rule pronoun | 4/28 | 14.3% |
| Rule continuation | 0/20 | 0.0% |
| Rule fallback | 6/44 | 13.6% |

Read with care: every one of the 92 misses predicts a default voice (`default_male`/`default_female`) against a gold speaker that the draft cast does not contain ("the old woman" 48, "the orator" 16, Marmeladov 17, "the poor woman" 10, one generic mismatch). The number mostly measures the gold's speaker vocabulary against the cast keys, not the rules. Spot checks also show gold labels that look wrong (Raskolnikov's lines to Alyona Ivanovna labelled "the old woman"), so the labels need a blind review before this baseline drives a rule change.

## V4 Casting CA8: combined baseline and failure groups (agent, 2026-12-03)

Command (in `scribe/`): `uv run python -m dev.eval_speakers --predictor resolved --script local-gold/crime-and-punishment/work/1910ba73-d74e-53b9-811e-fac0571fa903/script.json --cast local-gold/crime-and-punishment/work/1910ba73-d74e-53b9-811e-fac0571fa903/cast.yaml --book crime-and-punishment --script local-gold/pride-and-prejudice/work/aa8924e2-be1e-51f7-8dbe-5a3d90275713/script.json --cast local-gold/pride-and-prejudice/work/aa8924e2-be1e-51f7-8dbe-5a3d90275713/cast.yaml --book pride-and-prejudice --json-out local-gold/baseline.json`. No names map (matches CA4). Rules version 3.

Gold: 2 files, 279 lines, 254 certain, 25 uncertain (excluded from accuracy; the predictor agreed on 1). 279/279 gold lines matched a script quote.

| Bucket | Correct / total | Accuracy |
|---|---|---|
| Overall | 35/254 | 13.8% |
| C&P | 13/105 | 12.4% |
| P&P | 22/149 | 14.8% |
| High confidence | 14/69 | 20.3% |
| Medium confidence | 9/55 | 16.4% |
| Low confidence | 12/130 | 9.2% |
| Rule explicit | 12/56 | 21.4% |
| Rule pronoun | 8/42 | 19.0% |
| Rule alternation | 0/5 | 0.0% |
| Rule continuation | 4/79 | 5.1% |
| Rule fallback | 11/72 | 15.3% |

Misses: 219, all "wrong person" (0 predicted `unknown`, 0 gold `unknown`). By rule fired: continuation 75, fallback 61, explicit 44, pronoun 34, alternation 5.

Misses by cause (recomputed from baseline.json, P&P cast.yaml aliases and the names map; sums to 219):

| Cause | Misses | C&P | P&P | Per rule |
|---|---|---|---|---|
| Speaker absent from the cast (C&P) | 91 | 91 | 0 | fallback 38, pronoun 23, continuation 20, explicit 10 |
| In-cast speaker given a default voice | 37 | 1 | 36 | continuation 19, fallback 8, explicit 7, pronoun 3 |
| Mrs. Bennet over-predicted for another person | 29 | 0 | 29 | continuation 15, fallback 7, pronoun 6, alternation 1 |
| Alias merge, default voice (Mr. Bennet) | 19 | 0 | 19 | continuation 14, fallback 3, explicit 2 |
| Speaker absent from the cast (P&P) | 17 | 0 | 17 | explicit 14, continuation 2, fallback 1 |
| Alias merge, predicted Mrs. Bennet (Mr. Bennet) | 10 | 0 | 10 | explicit 3, fallback 3, continuation 2, pronoun 2 |
| Name form only | 10 | 0 | 10 | explicit 6, continuation 2, alternation 2 |
| Other named wrong person | 6 | 0 | 6 | explicit 2, alternation 2, continuation 1, fallback 1 |

Reading: the cast/gold causes are absent from the cast (108 = 91 C&P + 17 P&P: Charlotte 10, Jane 4, Mary 2, Kitty 1 in P&P), the Mr. Bennet into Mrs. Bennet alias merge (29 = 19 default voice + 10 predicted Mrs. Bennet) and name form only (10, fixed by the names map). The rule-failure causes are an in-cast speaker given a default voice (37: Mrs. Bennet 27, Elizabeth Bennet 9, C&P default_female 1) and Mrs. Bennet over-predicted for another person (29: Elizabeth 7, Jane 6, Bingley 5, Darcy 4, Charlotte 4, Lydia 2, Sir William 1), plus 6 other named-wrong lines. The C&P gold labels flagged in CA4 are still unreviewed, so C&P rule conclusions are unsafe. The CA9 rule tasks are the first two rule-failure causes (66 misses, all P&P). Details in the plan's "Failure groups".

## V4 Casting CA9-1: in-cast speaker given a default voice (agent, 2026-12-03)

Rules version 3 to 4. Same eval command as CA8 (live re-attribution from the script text with the current rules; the stored `attribution_rules_version` in script.json is not read), `--json-out local-gold/candidate.json`, then promoted to `local-gold/baseline.json`.

| Bucket | Correct / total | Accuracy |
|---|---|---|
| Overall | 36/254 | 14.2% |
| C&P | 13/105 | 12.4% |
| P&P | 23/149 | 15.4% |
| High confidence | 14/59 | 23.7% |
| Medium confidence | 9/64 | 14.1% |
| Low confidence | 13/131 | 9.9% |
| Rule explicit | 12/48 | 25.0% |
| Rule pronoun | 8/49 | 16.3% |
| Rule alternation | 0/5 | 0.0% |
| Rule continuation | 5/79 | 6.3% |
| Rule fallback | 11/72 | 15.3% |
| Rule unknown | 0/1 | 0.0% |

Misses 218 (CA8: 219). Misses by cause, CA8 to CA9-1, with the 37 C&P lines in the known-bad "the old woman" gold span (ch2 blocks 35-54, ch3 blocks 5-17) left out of both columns' comparison: in-cast default voice 37 to 35; absent from cast 71 (108 minus the 37 span lines) to 70; Mrs. Bennet over-predicted 29 to 29; alias merge default voice 19 to 15 and alias merge predicted Mrs. Bennet 10 to 14 (pair total 29 to 29); name form only 10 to 11; other named wrong person 6 to 7. The 37 span lines now predict Raskolnikov instead of default_male (17 are really Raskolnikov, 20 are the sticky fallback and continuation problem, left for CA9-2).

Gate: (a) 35/254 to 36/254 PASS, (b) C&P +0.0 pp and P&P +0.7 pp PASS, (c) high-confidence 14/69 to 14/59 (20.3% to 23.7%) PASS, (d) same gold PASS; casting gate: PASS.

With names maps (D-228, re-measured as the CA9-2 baseline): overall 47/254 = 18.5%, C&P 13/105, P&P 34/149, high 21/59 = 35.6%.

Arcana pipeline check (local only, 130-quote sample of 26109): explicit 2, fallback 128, high 2, low 128, identical to CA0.

Voice-quality changes on gold lines, listed on purpose: P&P ch1 and 2.3, 14 Mr. Bennet lines moved from default_male to default_female (the old male came from the possessor "his" in "said his lady", no cue supports male now); P&P 5.22 default_male to default_female (inherits Miss Lucas, now correctly female); P&P 2.10 to 2.17, six lines moved from a wrong-gender default to Mrs. Bennet, because "her father" now resolves to the surface Mr. Bennet and the draft cast aliases Mr. Bennet to Mrs. Bennet (owner decision). The rules now read the right person there.

## V4 Casting CA9-2: Mrs. Bennet over-predicted for another person (agent, 2026-12-03)

Rules version 4 to 5. Eval with names maps (D-228), `--json-out local-gold/candidate.json`, promoted to `local-gold/baseline.json`. Gated against CA9-1 re-measured with names maps (`local-gold/baseline-ca9-1.json`, 47/254, high 21/59). Gate check (c) fails; the owner accepted CA9-2 anyway (D-230).

| Bucket | Correct / total | Accuracy |
|---|---|---|
| Overall | 52/254 | 20.5% |
| C&P | 12/105 | 11.4% |
| P&P | 40/149 | 26.8% |
| High confidence | 30/89 | 33.7% |
| Medium confidence | 11/49 | 22.4% |
| Low confidence | 11/116 | 9.5% |
| Rule explicit | 24/70 | 34.3% |
| Rule pronoun | 10/53 | 18.9% |
| Rule alternation | 2/6 | 33.3% |
| Rule continuation | 7/64 | 10.9% |
| Rule fallback | 9/53 | 17.0% |
| Rule unknown | 0/8 | 0.0% |

Strict, no names map: CA9-1 36/254 = 14.2%, high 14/59 = 23.7%; CA9-2 32/254 = 12.6%, high 14/89 = 15.7%.

Gate (names maps): (a) 47/254 to 52/254 PASS; (b) C&P 13/105 to 12/105 (-1.0 pp) PASS, P&P 34/149 to 40/149 (+4.0 pp) PASS; (c) high-confidence 21/59 = 35.6% to 30/89 = 33.7% FAIL; (d) same gold PASS. Casting gate: FAIL (c), accepted by owner (D-230).

Misses 202 (CA9-1 with names maps: 207). Misses by cause, CA9-1 to CA9-2, both with names maps (the 37 C&P "the old woman" span lines, ch2 blocks 35-54 and ch3 blocks 5-17, counted apart): Mrs. Bennet over-predicted 29 to 2; in-cast default voice 35 to 36; absent from cast C&P 54 to 46; absent from cast P&P 16 to 23; alias merge default voice 15 to 15; alias merge predicted Mrs. Bennet 14 to 10; other named wrong person 7 to 33; span lines 37 to 37 (other named 37 to 13, absent from cast 0 to 24).

Done-when breach, stated plainly: the plan allows no other group to grow by more than 2. "Other named wrong person" grew from 7 to 33 and "absent from cast (P&P)" from 16 to 23. Most of the growth is lines leaving the Mrs. Bennet group for another wrong answer (Jane lines now Elizabeth, Bingley lines now Caroline through the draft cast alias, Mr. Bennet lines now Elizabeth or Darcy), or correct inverted tags ("replied Kitty", "said Charlotte") landing on default voices because the speaker is not in the cast.

Why high-confidence precision dropped: the new inverted-tag extraction is almost always right, but many tags name speakers absent from the cast (Kitty, Lydia, Charlotte, Jane, "the young man", the clerk, the tavern-keeper), the draft cast aliases "Bingley" to Miss Bingley, the C&P ch2/ch3 gold contradicts the text ("answered Raskolnikov" labelled the old woman), and continuation copies high confidence onto the next speaker (see the open owner question). P&P 5.22 ("cried a young Lucas, who came with his sisters", gold default_male) lost its male cue when the unsound relative-clause gender rule was dropped (review fix), so 2 high lines went right to wrong.

Voice-quality changes on gold lines vs CA9-1, listed on purpose (right person or right-gender default to wrong gender or wrong named person):
- C&P 2.25 to 2.32 (8 lines): default_female to Raskolnikov. The beat "and he drew out..." correctly makes 2.25 Raskolnikov; alternation does not start after a fallback line, so the bare lines after it inherit him. By the real speakers the run alternates, so it is half right before and after; the gold labels all 8 the old woman.
- C&P 2.22.1: Raskolnikov to default_male (right-gender default). "thought the young man" is read now, but the cast has no alias for "the young man".
- P&P 2.14.1, 2.14.2, 2.16.1: Mrs. Bennet to Elizabeth (low). CA9-1 was right only through the Mr. Bennet to Mrs. Bennet cast alias; "cried her mother" now skips Kitty as the possessor and Mrs. Bennet is not in chapter 2 history after the chapter reset.
- P&P 5.21.1, 5.21.2: default_female to Elizabeth. "observed Mary, who..." is not read as a tag, and the over-marked continuation carries Elizabeth from 5.20.
- Moved the other way (to the right gender): C&P 2.33 and 3.34 to 3.40 default_female to default_male; P&P 3.9 and 3.10 from Mrs. Bennet to default_male; P&P 5.22 is default_female in both CA9-1 and CA9-2.

Review fixes in this entry's code: a he/she or kin tag that resolves to nobody gives an unknown speaker with a default voice of the tag's gender (never a history speaker of the other gender); the relative-clause possessive gender rule is dropped (it made "said Razumihin, who had seen her face" female); quotes sharing one kin tag in a paragraph share one speaker; a kin-tag match is low confidence (history holds no kinship).

Open owner question: `dev/real_contexts.py` marks a paragraph as continued whenever the previous paragraph ended with dialogue (reviewer count: 2254 marked, about 51 truly open), while `text/dialogue.py` marks it only when the quote is still open. With correct flags, check (c) went 18/48 to 26/70 in the reviewer's measurement. Until that is fixed (CA9-3), check (c) is unreliable.

Open issues from the review (not fixed):
- Pronoun break scope: a pronoun or kin tag ends the explicit search only within its own sentence; a titled mention in the other adjacent sentence ("And gravely glancing at Mr. Darcy," P&P 6.23) can still win as explicit.
- Unknown-gender same-paragraph preference: a speaker of unknown gender named earlier in the paragraph beats a known agreeing speaker for "he"/"she"; right for "the orator ... he added", but it can pick an unknown-gender name over the true referent.
- "observed Mary, who..." (P&P 5.21): an extraction fix is ready (the verb parses as a modifier of the name) but not landed; it turns 5.21 into a right-gender default and does not raise the high-confidence score because Mary is not in the cast.

Arcana pipeline check (local only, 130-quote sample): explicit 6, alternation 1, fallback 123; high 6, medium 1, low 123 (CA9-1: explicit 2, fallback 128).

## 2026-12-06: TS1 gate, Tauri Scribe app (agent-measured)

Build: `npm run tauri build` in `scribe-rs/scribe-app` (release, 1m 08s compile), `target/release/scribe-app.exe`. Bundles produced: MSI 3.42 MiB, NSIS setup 2.28 MiB. Machine: the owner's Windows 11 laptop, empty workspace (no books).

Method: PowerShell script (Start-Process, UI Automation poll for the "Add book" button, then 60 s idle, then `Win32_PerfFormattedData_PerfProc_Process` for `scribe-app.exe` and its `msedgewebview2.exe` descendants; the Python helper is excluded).

| Measure | Run 1 (first launch after build) | Run 2 |
|---|---|---|
| Window shown | not taken | 0.11 s |
| Books screen ("Add book" in the UIA tree) | 5.86 s | 1.55 s |
| Idle private working set, app + WebView2 (7 processes) | 97.3 MB | 98.8 MB |
| Idle working set incl. shared pages (double-counts shared DLLs) | not taken | 374.0 MB |

Reference: egui 282 MB idle (D-159; the metric used then is not recorded). The Task Manager "Memory" column is the private working set, so 99 MB is the comparable number; on that reading RAM is well under egui. The 5.9 s first launch includes a cold WebView2 and the helper start.

Accessibility proxy: the UIA tree names the heading "Books", the button "Add book", "Restart helper", the helper status text and the empty-state text. This is not a Narrator test.

Owner still to check: Windows Narrator reading the book rows and status chips with a real book list (the workspace was empty, so no rows existed), and whether the first-launch time feels slow.

## 2026-12-06: TS10, Send to tablet

The Tauri screen sends a valid bundle through the existing Rust Wi-Fi sender or starts a verified copy through the helper. The Wi-Fi path clears the pairing field on submission, strips the code from returned text, and disables HTTP proxies and redirects for the upload. The helper's USB copy record still drives the On-tablet step.

Automated checks passed: 56 frontend unit tests, Svelte checks, Vite production build, 55 Playwright tests, 44 Rust unit tests, and the Tauri and egui debug builds. Playwright covered keyboard submission and pairing-field clearing with a mock Wi-Fi receiver, plus removable-drive selection, the copy request, byte progress, and verified completion with a mock helper.

Needs device test: send a real bundle over Wi-Fi and open it in the tablet library.

## 2026-12-06: TS11, Models manager

The Models screen reports the state of each Kokoro file and supports verification, download with byte progress and cancellation, sideload, and confirmed deletion. The Rust host checks the exact pinned size and SHA-256 before replacing a model in the workspace.

Both desktop debug builds and Svelte and Vite checks passed. 56 frontend unit tests, 94 Rust unit tests, and 58 Playwright tests passed. The Rust tests used a loopback server for downloads and checked that cancelling or failing verification preserves the installed file and removes the partial download. Playwright tested keyboard access, progress, cancelling after changing screens, and delete confirmation with the shell mock. No full-size model download was run. Cancellation takes effect after the current blocking read returns.

## 2026-12-06: TS12, Voices and Settings

Voices lists the Kokoro and Piper catalogs and reuses Cast's authenticated sample playback. Desktop settings persist workspace, helper path, and default render device through the Rust shell. Keep-awake uses the helper API. Retry loads the saved paths when the helper is halted. When a helper is already running, reopen Scribe to apply path changes.

Both desktop debug builds, the Vite build, Svelte checks, 56 frontend unit tests, 96 Rust unit tests, and 62 Playwright tests passed. A Cast screenshot failed at ten Playwright workers and passed when the full suite ran with four. The new browser tests covered cached WAV playback and Stop with a silent fixture, sample queuing for Piper, the desktop device reaching the render plan, the keep-awake request, and editing settings before retrying a missing helper.

Owner check: listen to a real generated audition clip.

## 2026-12-06: TS13, First-run wizard and Licenses

First run checks whether either Kokoro file is missing. The welcome flow uses the shared Models screen for verified downloads and sideloading and saves the default render device. Settings can reopen the wizard and can open Licenses even when the helper is down. Both desktop apps use the same reader for the license documents beside the executable.

Both desktop debug builds, the Vite build, Svelte checks, 56 frontend unit tests, 96 Rust unit tests, and 65 Playwright tests passed. Browser tests covered keyboard setup and device saving, leaving a download running when skipping the wizard, and displaying license text while the helper is down. The license reader's filesystem tests covered missing and present files. Installed license packaging remains part of the installer work.

## 2026-12-06: TS14, Desktop parity and egui retirement

The [screen comparison](plans/V4-TauriShell.md#ts14-parity-check-and-egui-retirement-owner-gate-then-routine) records the gaps closed in this pass. Both desktop debug builds, the Vite build, Svelte checks, 56 frontend unit tests, 96 Rust unit tests, and 69 Playwright tests passed. The regression cases cover retaining the selected book and render plan on tab switches, remembering the tablet address with a fresh pairing field, starting Overrides with the low-confidence filter, clearing stale reports after a cast write, and clearing validation after a new render is queued.

The first browser run exposed a timing assumption in the Remove test, which was holding an initial list request. The rerun uses the browser clock to hold the Books poll specifically, then releases the stale response after the row disappears. Windows Narrator, the native quit prompt during a live render, audible sample playback, and display scaling remain owner checks.

## 2026-12-06: TS15, Scribe On Air styling

Applied the approved colors, type, spacing, shapes, workflow rail, and speaking cue styles in the Tauri app. Source Serif 4 and Roboto Condensed load from local assets with their OFL notices. Screen captures were regenerated under `scribe-rs/scribe-app/tests/screenshots/light/` and `dark/` (22 per theme, ignored by Git). Reviewed Books in both themes, the Cast table in light, and the quit dialog in dark.

Both desktop debug builds, the Vite build, Svelte checks, 56 frontend unit tests, 96 Rust unit tests, and all 71 Playwright tests in each theme passed. The browser checks exercise system theme changes, local font loading, reduced motion, and keyboard navigation at 130% text size in a 900 by 600 viewport without horizontal overflow. Windows Narrator and native 125% and 150% scaling remain owner checks.

## 2026-12-07: IN2, Windows installer packaging

The CPU helper stage contains 11,272 files, including the manifest. The payload is 762 MiB before compression. The staged helper emitted its ready line and answered an authenticated `GET /api/health` request. The NSIS debug build completed in 5m 52s and produced a 191.13 MiB installer with WebView2 setup skipped for the packaging test.

The x64 NSIS release build completed in 5m 44s and produced `Auloud Scribe_0.1.0_x64-setup.exe` (190.48 MiB). The generated script maps every staged file under `helper/`, requests current-user privileges, displays the AGPL license, creates the Start menu shortcut, offers a desktop shortcut, and runs Microsoft's Evergreen bootstrapper silently when WebView2 is missing.

The 12 helper packaging tests, 52 Rust app and host tests, 56 frontend tests, Ruff checks, Svelte checks, and Vite build passed. Install time, installed file count, the UAC check, and first launch remain owner checks. Automatic discovery of the installed helper is IN3.

## 2026-12-07: IN3, bundled helper discovery

Tested resource precedence over the portable layout, explicit-path precedence and error reporting, fallback when resources are absent, and the existing missing-helper message. The 44 host tests, 11 Tauri tests, 44 egui tests, and workspace Clippy passed. The existing egui performance probe stays opt-in.

A headless host worker started and verified the staged Python helper with no explicit helper path and with the parent `PATH` restricted to Windows System32. The workspace lock identified the running process, and its executable path matched the staged interpreter. The x64 NSIS release installer rebuilt in 5m 01s (190.49 MiB) with all 11,272 helper resources. The installed app's first launch and audio rendering remain owner checks.

## 2026-12-07: IN4, Windows uninstall data rules

An isolated NSIS harness passed with the delete-app-data box checked and unchecked, update mode enabled, corrupted settings, and a workspace inside the install directory. The finish text preserved a Unicode workspace path. The release executable also passed relative-workspace checks with and without an install ancestor matching the saved directory name. Windows unit tests covered workspace overlap, older book data, junctions into and out of cleanup folders, and a failed attempt to rename a guarded parent. The 19 Tauri tests, 44 host tests, and workspace Clippy passed.

An independent review using the available reviewer model covered Tauri's fixed application-file deletes, its two recursive app-data commands disabled by the hook, and the Rust recursive cleanup of the four fixed Auloud directories. Tauri's stock section still removes empty directories belonging to its install tree. The preflight protects the configured workspace and checks existing links before that section runs. An empty historical workspace whose path is unavailable cannot be identified.

The x64 NSIS release was rebuilt in 4m 48s (190.48 MiB). The generated script includes both hooks and all 11,272 helper resources.

Both uninstall checks passed on the Windows 11 development PC using the actual x64 release installer and a disposable install directory and app-data folders. The installed uninstaller ran silently, with `/DELETEAPPDATA` for the checked case. Each installation contained 11,274 files. Both runs removed the application and both GPU overlay folders, and the test book's SHA-256 was unchanged. The unchecked run kept settings and logs. The checked run removed them.

| Delete app data | Install time | Uninstall time |
|---|---:|---:|
| Unchecked | 28.0 s | 9.9 s |
| Checked | 27.4 s | 13.1 s |

## 2026-12-07: IN5 and IN6, CUDA opt-in

The 111 focused Python tests passed with zero skips. Fake pip jobs exercised license acceptance, GPU detection, FIFO behavior, cancellation, failed installations, manifest validation, and removal. The Python wheel built and the CPU helper was restaged with the packaged requirements and pip. The initial full suite exposed a regression in the regular Windows DLL lookup. The overlay takes precedence now only when ONNX Runtime is imported from a directory with an overlay manifest. The focused GPU and DLL regression run passed all 14 selected tests. The full Python rerun passed 1,253 tests with two skips. The skips require a local Piper model and Windows symlink privileges, respectively.

Svelte checks, all 56 frontend unit tests, and all 75 Playwright tests passed. The four GPU browser checks also passed in dark mode. The targeted Rust tests and workspace Clippy passed. The staged Windows helper reported GPU status and rejected setup without license acceptance. A native smoke check used the packaged helper to refuse a restart while a GPU job was running and to establish a fresh connection after an idle restart. The x64 NSIS release build took 7m 35s and produced a 190.51 MiB installer.

The hardware check passed on the RTX 4050 Laptop GPU with NVIDIA driver 576.88 after the owner accepted the CUDA and cuDNN terms. The first job downloaded and installed all five hash-pinned packages from their public feeds. The test script stopped draining the helper's output and had to restart it before it could promote the overlay. The retry used local copies of the same wheels and passed the normal setup job's hash checks and promotion. The wheels total 1,729,738,930 bytes, and the installed overlay occupied 2,677,001,802 bytes. A fresh helper launched through the native host found the overlay, and the build job reported `device: cuda`. Scribe rendered and validated a 93-second chapter from the synthetic Golden Bundle EPUB in 9.8 seconds. The test used a disposable workspace and left the normal app profile alone.

## 2026-12-07: IN7, release rehearsal

The npm license inventory listed 51 installed packages with declared licenses. Both Player flavors assembled. The manifest checks, APK license scan, and both debug unit-test tasks passed. Android SDK `apksigner` verified both APKs and identified the Android Debug certificate. The release key is absent from this machine's Player properties, so the APKs are rehearsal artifacts. Tablet smoke tests remain pending.

The initial `cargo deny check` flagged RUSTSEC-2026-0592. After the approved two-package update, the locked advisory, ban, license, and source checks passed. The desktop and host passed 65 Rust tests. The license generator and helper packaging passed 27 Python tests. Svelte checks, 56 frontend unit tests, and four GPU Playwright tests passed. The GPU panel now distinguishes the 1.73 GB download from the 2.7 GB installed footprint.

The Windows staging command generated notices for 327 components, 15 license texts, and 553 component license files. All 572 entries in the generated checksum manifest verified. The NSIS recipe includes all 573 files in the staged license folder, including the checksum manifest. The source offer points to the Tauri installer build in the release checklist.

The x64 NSIS release build produced a 190.60 MiB installer. The checksum rehearsal wrote and independently verified SHA-256 sums for the installer and both debug-signed APKs. The rehearsal also opened the Scribe license archive and verified that it contains the source offer.

## 2026-12-07 WP1 live sentence controls

Core and Full passed 1,833 and 1,862 JVM tests respectively. The stream regression test covers repeated seeks while paused and ignores callbacks from the superseded utterance. The in-app controls target the current book and chapter through the media session.

Needs device test on the Tab A7. Try repeated previous and next taps during speech and while paused, resume from the selected sentence, then switch between a live and a recorded chapter. Check notification controls and screen-off resume.

## 2026-12-07 WP2 PDF import and narration

The Add book menu names both EPUB and PDF. The PDF import regression test passed in Core and Full. It checks that sentences from an imported PDF reach both the live speech queue and the chapter renderer, using a fake PDF text source and test voices. The live reader displays voice and playback errors.

Needs device test with a text-layer PDF and an installed offline Android voice. Use Listen now, then Make audiobook and play the rendered chapter. Verify that an image-only PDF shows the existing no-text message.

## 2026-12-07 WP3 reader pages

Both debug APKs built. Core passed 1,838 JVM tests and Full passed 1,867. The new tests cover page breaks at complete lines, read-along page turns, the saved layout, and per-book sentence anchors.

Needs device test for the layout switch, page navigation at large font sizes, rotation, reopening in a long sentence, and leaving and resuming read-along follow.

## 2026-12-07 WP4 bookmarks and saved highlights

Both debug APKs built. Core and Full passed the mark tests for selecting text in reverse order across paragraphs, reopening unchanged text, and detecting a changed selection. The Room migration SQL matched the exported version 3 schema in SQLite, preserved a version 2 progress row, and removed its marks when the test book was explicitly deleted.

Needs device test for upgrade from a version 2 database, saving and opening marks across chapters, and selecting and removing marks in Scroll and Pages with TalkBack.

## 2026-12-07 WP5 original PDF view

Both debug APKs built and both JVM suites passed. PDF tests verify timed and legacy page follow, source-page lookup for live speech, and Player import preserving the source page on each sentence. Original PDF uses a bounded bitmap and one open page. Manual navigation works with older Player imports that have no source-page mapping.

Needs device test for bitmap rendering, zoom, screen-off narration, and the temporary copy path for non-seekable document providers.

## 2026-12-07 WP6 original EPUB layout

Both debug APKs built. Core and Full passed the EPUB tests for rejecting external or escaping resource paths, retaining publisher styles while stripping active elements, and requiring a unique text match before following the corresponding section. The viewer keeps one spine document on screen and reads static resources from the archive.

Needs device test with Wi-Fi off for packaged styles, images and fonts, fixed-layout fidelity, section navigation, and switching back to synced text during playback.

## 2026-12-07 WP7 live spoken-word highlighting

Both debug APKs built and lint passed. Core passed 1,845 JVM tests and Full passed 1,874. The new tests cover mapping split utterances to reader offsets, rejecting invalid and stale ranges, and using the sentence when the voice supplies no usable word range.

Needs device test on the Tab A7 with installed offline voices and API 24 sentence fallback. Recorded audio continues to use sentence timings pending the alignment spike.

## 2026-12-07 WP8 local speaker suggestion review

CA9-3 now reads continuations from the production dialogue parser. On the same names maps and gold, overall accuracy stayed 52/254 (20.5%). High-confidence precision went from 30/89 (33.7%) to 24/70 (34.3%). Crime and Punishment scored 12/105 and Pride and Prejudice scored 40/149. Of the 254 certain gold lines, 60 Crime and Punishment lines and 88 Pride and Prejudice lines meet the suggestion request criteria.

The offline Scribe wheel built and exposes `suggest-speakers`. The 75 focused tests passed, including preflight rejection, accepted and malformed responses, abstention, cancellation, and applying a reviewed row through the existing guarded override writer. The local server was unavailable on port 11434, so live model comparisons, latency, and manual correction counts remain open.

## 2026-12-08 WP9 Rust worker frame benchmark

The 70 focused Python benchmark and launcher tests passed. The full Scribe suite run for WP8 passed 1,258 tests with nine skipped, and the Scribe wheel built offline. The benchmark measured sizes 8, 16, 32 and 64 over three cold and warm CUDA rounds, plus pause/resume and a CPU fallback spot check. The default 32 was fastest on CUDA and remains in use. See the [worker frame report](perf/worker-frame-sizes-2026-12-07.md).

## 2026-12-08 WP10 Player voice favorites

Both debug APKs built and lint passed. Core passed 1,848 JVM tests and Full passed 1,877. New tests cover saving and removing favorites across preference store instances, sharing favorites between Settings and book voice menus, and listing available favorites first without changing the book's voices.

Needs device test with a long Google TTS voice list and TalkBack. Play a sample, star it next to the preview button, reopen the voice menu, and verify the star remains after restarting Player.

## 2026-12-09 Player acceptance and WP8 local model pilot

The owner reported that the Player device acceptance pass described in the [prioritization](plans/ReaderAndScribeNext.md) was complete and passed. The owner supplied the overall result.

The corrected replay reproduced 52/254 correct, with 24/70 high-confidence predictions correct. The live, cloud-disabled Qwen2.5 3B run made 154 local requests over the gold chapters. On the 254 certain gold lines it yielded 115 edits, with 19 fixes, nine regressions and 87 wrong-to-wrong changes. The 1,259-test Scribe suite passed with nine skipped. See the [pilot report](perf/local-speaker-suggestions-2026-12-09.md) for per-book accuracy, review load and latency.

## 2026-12-09 WP7 recorded-audio timing spike

Measured 15 ms median onset error on the 16 accepted manual marks from the controlled MP3 and AAC, and 111/157 sentence coverage on the two-chapter Pride and Prejudice MP3 range bundle. The bundle passed Scribe validation. The full Scribe suite passed 1,261 tests with nine skipped, Ruff passed for the changed Python files, and the Scribe wheel built offline. [Timing report and storage proposal](perf/recorded-word-alignment-2026-12-09.md)

## 2026-12-09 WP11 Cast resolution

The helper regression test compares mixed-role quote review with render planning and checks the affected quote count for regex and speed edits. The full Scribe suite passed 1,262 tests with nine skipped. The offline wheel built and contained the Cast resolution module. Replaying the saved Ollama proposals reproduced the published pilot metrics byte for byte.

## 2026-12-09 WP12 Reader navigation

The Reader tests cover saved-mark priority over restoration and reject delayed position reports when rendered or live playback switches to a chapter with the same sid. Core passed 1,851 JVM tests and Full passed 1,880. Both debug APKs built and both lint checks passed. Physical-device verification remains open for switching layouts during detached playback and restoring a mark during playback.

## 2026-12-09 WP13 Desktop Books refresh

The browser suite passed 77 tests, including overlapping retries for the same book, retaining keyboard focus after a stale reply, and removal during polling. Svelte diagnostics passed with zero warnings, all 56 frontend unit tests passed, and the production frontend built.

## 2026-12-09 WP14 Scribe scene preview

Chromium opened a synthetic draft against the real Scribe helper, played a Kokoro scene preview and stopped it. The response contained a non-silent WAV with the saved narrator and dialogue voices. All 78 browser tests and 56 frontend unit tests passed, Svelte diagnostics were clean, and the frontend built. The full Python run passed 1,270 tests with two skips before the final review fixes. The final focused run passed 65 helper tests, including corrupt-model recovery, emoji-only context, and overlapping requests.

## 2026-12-09 WP15 Continue in Player

Both Android variants passed JVM tests, debug builds, and lint. Tests cover selection after a newer Room save, missing books, books with no saved position, and restoration of separate book modes. Screen-off resume, the partial-book route, and layout changes still need a tablet check.

## 2026-12-09 WP16 First-book setup and resend

The rebuilt standalone Windows helper generated a non-silent Kokoro test sample in a fresh workspace. Chromium passed all 79 frontend scenarios, including the setup sample and transfer outcomes. The desktop and host passed 65 Rust tests, and the legacy desktop crate passed its build check. Both Android variants passed tests, APK builds, and lint. Receive tests cover changed audio with an identical manifest and distinguish an identical resend with tablet-only files. The Room instrumentation APK built. A clean Windows install and the instrumentation and Wi-Fi walkthrough on a tablet remain open.

## 2026-12-09 WP17 Find in Book and final verification

The final Android run passed 1,859 Core and 1,888 Full JVM tests, both lint checks, and both debug APK builds. The focused tests cover unreadable chapters, bounded search results, chapter-local sentence IDs, and switching between live and recorded playback. The Room progress and marks instrumentation passed all three tests on a read-only Pixel 8 emulator.

On the emulator, Player received a synthetic two-chapter book, kept Chapter One playing while opening a Chapter Two search result, then sought to the matched sentence when asked. The Library showed Chapter 2 under Continue. Replacing the loaded book with new audio under the same manifest showed **Updated**. Repeating the transfer showed **Already on tablet**, and Continue reopened Chapter Two.

The final Scribe Python suite passed 1,273 tests with two skips. The x64 NSIS installer built with the updated helper. Clean-machine Windows installation and Galaxy Tab checks remain open.

## 2026-12-09 WP18 Experimental live dialogue voices

Core passed 1,864 JVM tests and Full passed 1,893. Both debug builds and lint checks passed. Tests cover the default setting, retained voice choices, paired and conflicting speech tags, uninstalled voices, and live chapter loading with the saved mode. A read-only Pixel 8 emulator verified the default, opt-in, both pickers, restart persistence, and opt-out. Actual voice switching latency, memory, and accuracy still need the Galaxy Tab A7 walkthrough.

## 2026-12-09 WP19 Voice search

Core passed 1,865 JVM tests and Full passed 1,894. Both debug builds and lint checks passed. The search test covers voice names, locale and code matching, favorites order, comparison exclusions, and empty results. A read-only Pixel 8 emulator verified search focus, the no-match state, a fresh query on reopen, and saving a favorite and selecting a voice from the filtered results in Settings.

The Galaxy Tab A7 walkthrough (SM-T500, Android 12) exercised voice search in Settings for Narrator, Male Dialogue, and Female Dialogue. Queries matched voice names, short codes, and locale identifiers. The Narrator and Male Dialogue pickers showed the empty state for unmatched queries. Selecting a Male Dialogue voice updated the setting, and a temporary favorite stayed first after reopening the picker. The test favorite was removed, both experimental slots were reset to **Using Dialogue**, and the experiment was turned off again. Playback and voice-switching performance remain open.

The Player smoke runner exercised Settings voice search and EPUB import on the Full debug APK in a read-only Pixel 8 emulator. It checked search focus and reset, matching and empty results, a temporary favorite, Male Dialogue selection and reset, Female Dialogue search, and the two-chapter import through Android Files. The fixture appeared in Library and was removed through the UI. A second import passed with Android Files reopening in Downloads. Three Python smoke-driver tests passed, along with both Android debug builds, JVM test tasks, and lint tasks. The [Player smoke runbook](ui-runbook.md#automated-player-smoke-tests) describes how to run the journeys and collect XML on failure.

## 2026-12-13 Player acceptance and desktop review

### WP18 live dialogue and Android

The SM-T500 accepted an in-place Full debug update after both signing certificates matched. Two temporary books contained the same two chapters of short dialogue. Each chapter repeated a female tag, a male tag, and an untagged question three times. The debug probe saw 30 speech starts with each setting and no reported speech errors. With the switch on, the two tagged quotes used distinct overrides. The question used the configured Dialogue voice. The tablet returned to Scroll, 1.5x, both slots set to Use Dialogue, and the experiment off. The three temporary books and timing file were removed.

| Single run | Tap to first callback | First voice change gap | Largest sampled Player PSS |
| --- | ---: | ---: | ---: |
| Default | 2,531 ms | 1,882 ms | 155,042 KB |
| Experimental | 2,611 ms | 1,410 ms | 151,559 KB |

The default ran first. Cache warmth and engine startup can affect both runs. These are callback times and Player process samples. Audible gaps, engine memory, sustained performance and screen-off behavior remain unmeasured.

The read-only Android 15 Pixel 8 emulator denied notifications, reopened Library twice without another request, and passed EPUB import. Both flavors target SDK 36 and retain API 24. A repeat Full JVM run exposed a race when live speech stops before chapter loading completes. The loader now preserves the new position. The final build passed 1,869 Core and 1,898 Full JVM tests, both lint tasks, both debug and release builds, and four Python Player tool tests. The release variants used the debug signing fallback.

### WP7 recorded words

The PC produced separate timing files for both controlled chapters in MP3 and AAC. Each codec accepted 16 of 23 manually marked onsets and left seven to sentence fallback. The original novel bundle passed validation. On the Tab A7 the matching novel chapter highlighted "disclosed" at 17 seconds in Scroll at 1.5x and again in Pages at 1.75x after a backward seek. The second chapter had no timings. Reopening chapter one after an APK update reused the cache. The import action and status moved above the sheet fold after the initial walkthrough.

The Android 15 emulator displayed a word highlight on the AAC sample. Changing only the JSON and then changing only the encoded audio both produced the stale timing message. Visual checks do not establish acoustic synchrony or exact decoder delay.

### Scribe and Windows

Scribe passed 1,286 tests with two skips and five warnings. The warnings concern the Starlette test client and Windows process handles in lock tests. The first run used an invalid default role as a manual speaker. The corrected test uses a named character. See [the casting study](perf/local-speaker-review-2026-12-13.md) for measured accuracy and abstentions.

Svelte reported no errors or warnings. All 56 frontend unit tests and 81 Playwright cases passed on the final run. The first browser run timed out on six startup cases. The follow-up checks cover search, explicit speaker acceptance, invalid default roles, cancellation and retry of model downloads. Rust passed 19 app and 48 host tests, build, and Clippy. The two Windows release tests passed. The staged Windows tree passed hash checks for 11,279 helper files and 572 license files. A clean Windows installation, production signing, publication, and the Swift build and iPad walkthrough remain open.

The final local NSIS build produced Auloud Scribe_0.1.0_x64-setup.exe with SHA-256 83d3b71a00a49e5007ea6de7ae9004d5628cf3ff37306603fa94c8bc6bb5c47e.
