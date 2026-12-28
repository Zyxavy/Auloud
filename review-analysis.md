# PDF2 #85 Review Analysis: PickedDocument.kt and PdfPreviewDeviceTest.kt

## Goal
Open the first or saved page before full import (PDF2 #85 from GitHub issue #85).

## Files Reviewed
- `player/app/src/main/java/app/auloud/player/storage/PickedDocument.kt` (untracked new file)
- `player/app/src/performanceDevice/java/app/auloud/player/ingest/PdfPreviewDeviceTest.kt` (untracked new file)

---

## Blockers Identified

### Blocker 1: Buffer Reuse Bug in `matchesOrMissing()` — **PRECISE LOCATION: PickedDocument.kt:131-147**

The `matchesOrMissing` method compares URI content with local file content by reading 32KB chunks in a `while(true)` loop. The `expected` and `actual` ByteArrays are **declared once outside the loop and reused across iterations** (lines 132-133):

```kotlin
val expected = ByteArray(32 * 1024)
val actual = ByteArray(expected.size)
while (true) {
    val count = cached.read(expected)    // short reads leave stale data
    ...
    val read = input.read(actual, offset, count - offset)  // short reads leave stale data
    ...
    if (!expected.contentEquals(actual)) return false  // compares ALL 32KB including stale bytes
}
```

**Problem**: When `cached.read(expected)` returns fewer than 32KB (a "short read"), the bytes at indices `[count..31]` in `expected` retain whatever was there from the **previous** iteration. Similarly, `input.read(actual, offset, count - offset)` may not fill the entire buffer, leaving stale data from the previous iteration in `actual[count..31]`. The `contentEquals` call on line 145 compares all 32KB, including these stale bytes from the previous iteration.

**Consequence**: The comparison is unreliable. It can produce:
- **False negatives**: Content reported as not-matching when stale bytes disagree
- **False positives**: Content reported as matching when stale bytes from a different content happen to coincide

This directly undermines the "same-URI new content", "same-content", and "byte comparison under short reads" checks, as the method cannot be trusted to accurately compare PDF content.

**Fix**: Create new ByteArrays each iteration, or track the exact byte count read and compare only those bytes:
```kotlin
while (true) {
    val count = cached.read(expected)
    if (count < 0) return input.read() == -1
    // Compare only the first 'count' bytes
    if (!expected.copyOfRange(0, count).contentEquals(
         actual.copyOfRange(0, count))) return false
    ...
}
```

---

### Blocker 2: `matchesOrMissing()` Returns `true` for Missing URI — **PRECISE LOCATION: PickedDocument.kt:127-129**

When the content URI can't be opened (e.g., SAF permission revoked, file deleted), `matchesOrMissing` catches `FileNotFoundException` and returns `true` (line 128), meaning "the local file matches a missing URI."

**Problem**: This causes incorrect resume behavior:
- If a user resumes a picked document but the source URI is no longer accessible, the code at line 45 (`if (local.isFile && matchesOrMissing(uri, local))`) will still use the stale local cached file, even though the source is gone
- If the local file also doesn't exist, the code proceeds to copy from the URI, which will fail with "Select the document again." (line 101)

**Consequence**: Resume sessions can silently display stale content or fail unexpectedly when the source URI is revoked or the file is deleted. This is a direct blocker for "missing-source resume" verification.

**Fix**: Either return `false` when the URI can't be opened (forcing re-pick), or add explicit handling for the missing-source case before the `matchesOrMissing` check.

---

### Blocker 3: No Cancellation Handling in `PickedDocument.pick()` — **PRECISE LOCATION: PickedDocument.kt:36-121**

The `pick` method's `return@picked` lambda (line 36) has **no `try/catch CancellationException` block**. If cancellation is requested during execution:

- URI permissions acquired at lines 103-107 are never released
- `clearStale()` at line 51 is never called, leaving stale files in the PDF preview directory
- The local file may be left in a partially written state
- The `ParcelFileDescriptor` descriptor may leak

The test's cancellation model (`ImportViewModel.runImport` calling `awaitCancellation()`) works because the `ViewModel` layer handles it, but the lower-level `PickedDocument` has no defense against cancellation. This is a blocker for "cancellation" verification.

**Fix**: Wrap the main `picked` lambda body in `try / catch (e: CancellationException)` that ensures cleanup.

---

### Blocker 4: `session()` Tautology Checks — **PRECISE LOCATION: PdfPreviewDeviceTest.kt:80,82**

The test at lines 80 and 82 checks:
```kotlin
check(session(true, 900, original) == saved)
```

However, `session()` is a `suspend fun` returning `Unit` (no explicit return type). Thus `Unit == Unit` is **always `true`**, making these `check` calls tautologies that **verify nothing**. The "actual resumed page" and "fresh-pick latency claims" are not actually tested — there is no timing measurement, and the page-resume claim is not meaningfully asserted.

**Consequence**: The test passes trivially without verifying resume correctness or latency. This is a blocker for confirming whether the "actual resumed page and fresh-pick latency claims hold."

**Fix**: Have `session()` return the `File` result from `picker.pick()`, or return a meaningful value (e.g., the hash or page result), and compare actual page numbers/timing values.

---

### Blocker 5: `findings.json` Untracked File Hygiene — **PRECISE LOCATION: D:/Projects/Auloud/findings.json**

The `findings.json` file in the workspace root is **untracked** and appears to be a planning/design artifact (it contains the PDF2 #85 goal definition, test items, and design descriptions). It is not a code file and its presence as an untracked file is a hygiene concern — it has no business being in the working tree without being either committed or `.gitignored`.

**Consequence**: Untracked file pollution; could cause confusion in CI or future operations.

**Fix**: Either add to `.gitignore` or commit with an appropriate message.

---

## Summary of Non-Blocking Observations

| Check | Status | Notes |
|------|--------|-------|
| Same-URI new content | **Blocked** by Blocker 1 (buffer bug) and Blocker 2 (missing URI) | `matchesOrMissing` cannot be trusted |
| Same-content | **Blocked** by Blocker 1 | Buffer reuse makes comparison unreliable |
| Missing-source resume | **Blocked** by Blocker 2 | Returns `true` for missing URI, enabling stale resume |
| Cancellation | **Blocked** by Blocker 3 | No `CancellationException` handling in `pick()` |
| Descriptor management | Generally OK | No explicit cleanup leaks, but error paths could be more robust |
| Byte comparison under short reads | **Blocked** by Blocker 1 | Fundamental buffer reuse bug |
| Same-size fixture assertions | OK (but dependent) | Line 88 checks `replacement.size == original.size`; line 64 checks content equality |
| Actual resumed page claims | **Blocked** by Blocker 4 | Tautology checks on lines 80, 82 |
| Fresh-pick latency claims | **Not tested** | No timing measurements in test |

## Git Hygiene

- `git diff --check`: Passes (no whitespace errors; the LF/CRLF warnings are config-only, not actual errors)
- Untracked files: `findings.json`, `PdfPreviewDeviceTest.kt`, `PickedDocument.kt`, plus several test/tool files
- `findings.json` should be gitignored or committed; it's a design artifact, not code