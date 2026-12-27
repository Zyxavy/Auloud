# PDF9 unlocked tablet results, 2026-12-27

On a physical Galaxy Tab A7 SM-T500 running Android 12 (API 31), the 1,000-page preview produced a page 1 bitmap in a median **79 ms**. Waiting for full import before requesting the same bitmap took **11,744.5 ms**. The preview avoids waiting for extraction. Neither clock measures first legible paint.

## Build and scope

The checkout used WP27 `5acecf6` plus WP28 instrumentation and benchmark build settings. The tablet was externally powered. Chariot Android readiness passed 4/4 with exit 0, receipt `20261227T051757906Z-8273d91c`. All fixtures were generated locally. The preview used local file URIs, with copies in app-private storage. No slow picker provider was measured.

Core and Full each passed 11/11 reader and service tests in the non-debuggable isolated reader build. These include a repeated-phrase selection, live speech past a blank page, silent reopening and explicit resume, the library action callbacks, a saved highlight with an edited note after recreation, and a search jump from page 7 to 9 and back. Two narrow toolbar tests initially missed clipped buttons. Scrolling less than a viewport made the controls reachable. The Full run used the available system voice. No neural pack was installed for this test.

The separate Core performance package used the release build type with debug signing and retention rules for cross-APK calls. R8 initially removed a tracing class used by the test runner. The trial keeps the referenced dependencies and suppresses two missing compile-time annotation warnings in the test APK only. This build differs from distribution. See the [runbook](../ui-runbook.md#unlocked-pdf-measurements-pdf9).

## Preview and import

The [preview measurements](player-pdf9-preview.csv) cover ten independent invocations. The test holds import pending and checks the requested page's pixels. The jump below is the first jump after a fresh pick. With ten samples, nearest-rank p95 equals the worst time.

| 1,000-page fixture | Median ms | p95 and worst ms |
| --- | ---: | ---: |
| Fresh preview, page 1 | 79 | 81 |
| Jump to page 900 | 48 | 50 |
| Reopen staged copy, page 900 | 97.5 | 99 |
| Reopen without original | 105.5 | 108 |
| Resume after cancellation | 101.5 | 103 |

The first preview trial timed out at 60 seconds because a speech observer outlived a cancelled import. WP28 stops that observer when there is no published book to receive progress. The corrected release trial passed preview and selection together in 4.221 seconds, followed by all ten preview repeats. These also check replacement bytes at the same location.

The [PDF1 repeat](player-pdf9.csv) used the build before that cleanup fix. All 93 invocations passed, producing 183 observations. The [original PDF1 procedure](player-pdf1.md) waits for import completion. All pages were extracted, so import time still grows with document length. The app should use the separate preview path for immediate reading.

| Pages | Import to bitmap median / p95 ms | Reopen to bitmap median / p95 ms |
| ---: | ---: | ---: |
| 20 | 1145 / 1215 | 163.5 / 169 |
| 100 | 2226.5 / 2717 | 82 / 119 |
| 1000 | 11744.5 / 12035 | 79.5 / 137 |

All 30 non-exempt placement observations aligned. The diagnostic still reports split text on rotated page 2 for each size. The three damaged penultimate pages raised the expected IOException and extraction recovered on the following pages.

## Speech callbacks

Google TTS used the installed offline voice `en-US-language`. Each cell gives ten request-to-onStart observations in milliseconds, median / p95. The new driver includes first-request engine work but excludes driver construction. This fixture speaks a numbered sentence directly. It does not measure selection lookup or captured sound.

| Pages | Target | New driver | Warm driver |
| ---: | --- | ---: | ---: |
| 20 | 1 | 3380 / 4623 | 93 / 110 |
| 20 | 18 | 3416 / 4723 | 64 / 109 |
| 100 | 1 | 4494 / 4720 | 74.5 / 107 |
| 100 | 90 | 3693.5 / 4863 | 62 / 120 |
| 1000 | 1 | 3364.5 / 8089 | 90.5 / 266 |
| 1000 | 900 | 4722.5 / 5709 | 87 / 140 |

The slowest early request on the 1,000-page fixture took 9,685 ms from initialization, including 8,089 ms after the request. The large new-driver cost persists even with prepared text. The warm callback results alone cannot establish the two-second audible target.

## Repeated navigation

The [Core reader trial](player-pdf9-jumps.txt) checked all 600 requested pages, including oversized page 900. The maximum sampled bitmap cache was 25,006,320 of 25,165,824 bytes in every pass. PSS was sampled every tenth jump and again after two seconds idle. The initial rise in settled PSS did not continue on pass three. Longer endurance remains unmeasured.

| Pass | Forward median / p95 / worst ms | Reverse median / p95 / worst ms | Peak / settled PSS KiB | Open descriptors |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 77 / 110 / 153 | 54 / 81 / 113 | 199526 / 167093 | 124 |
| 2 | 53.5 / 75 / 90 | 52 / 75 / 92 | 185251 / 179523 | 124 |
| 3 | 53 / 71 / 84 | 52.5 / 72 / 78 | 188361 / 178937 | 124 |

## Reader follow-up, December 27

The isolated Full reader build passed 15 tests in 62.969 seconds on the unlocked Tab A7. Chariot's Android readiness adapter passed four checks separately (exit 0, receipt `20261227T081011674Z-0499fda0`). The EPUB test checked WebView pixels for three simulated audible sentence IDs across two sections and verified that stopping cleared the highlight. The PDF tests used live Android speech and checked selection, resume, page changes and a skipped blank page.

In the page 20, 21 and 23 service test, one Android TTS connection served all three pages. Google speech track stop-to-start gaps were 490 and 1,079 ms during the suite and 148 and 124 ms on a separate immediate rerun. The second transition skipped blank page 22. These are two short samples with the installed US English voice at 1x. They do not establish typical latency, first audible sound or an improvement over a different voice and rate.

## Remaining evidence

Screen lock and two-hour battery endurance were deferred. The tablet idled automatically during baseline collection and was awakened. No lock behavior is inferred. API 24, emulator and low-memory hardware runs, physical headset controls, accessibility walkthroughs, captured speech, first paint and the combined annotation, real generation and reopen journey remain open.
