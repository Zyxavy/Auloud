# PDF1 initial baseline, 2026-12-22

The 1,000-page import extracted every page before rendering page 1. Median time to the bitmap was 11,956.5 ms. Reopening the imported book took 78 ms to the bitmap. Neither measurement covers picker return or a library tap to first legible paint. The run also lacks audio capture, so the [reader targets](../plans/PlayerPdfReader.md#evidence-and-release-criteria) remain open.

## Trial boundaries

The [anonymized trials](player-pdf1.csv) contain 183 rows. All 93 instrumentation logs reported `OK (1 test)`. No trial failed. Each `run` identifies one invocation. For each size, the driver ran ten imports with paired reopens, one placement test with 11 observations, then ten pairs of early and late speech tests. Each speech invocation produced two rows. Blank fields indicate inapplicable or unrecorded values.

Tables show the median and full range of ten observations per cell. Times use device elapsed time in milliseconds. OS caches may have been warm. No profile established a performance bottleneck.

## Import and reopen

Each of the 30 imports extracted the full page count. The import clock covers the first recorded import milestone (`first_ms`), completion and then page 1 bitmap readiness. Reopen uses a separate clock within the same trial. Bitmap times include the preceding work. Peak proportional set size (PSS) is the highest sample in each phase, in kB.

| Measure | 20 pages | 100 pages | 1,000 pages |
| --- | ---: | ---: | ---: |
| `first_ms` | 998.5 (984 to 1024) | 1810 (1772 to 1827) | 9428.5 (9322 to 9499) |
| `complete_ms` | 1076 (1042 to 1101) | 2162 (2121 to 2179) | 11894.5 (11816 to 11966) |
| `import_bitmap_ms` | 1190.5 (1116 to 1221) | 2262 (2207 to 2311) | 11956.5 (11895 to 12028) |
| `reopen_ms` | 93.5 (36 to 98) | 18 (17 to 57) | 20 (19 to 50) |
| `reopen_bitmap_ms` | 167.5 (94 to 172) | 81 (73 to 128) | 78 (76 to 127) |
| `pss_peak_kb` | 60879.5 (58995 to 61518) | 157067.5 (156612 to 166369) | 152646.5 (138337 to 162968) |
| `reopen_pss_peak_kb` | 62042 (59626 to 67308) | 33853 (31433 to 39047) | 37301.5 (32512 to 43678) |

## Speech startup

Each invocation requested the first sentence on the target page with a new driver, then repeated it with the warm driver. A new driver does not guarantee a cold system engine. All 120 rows end the startup interval at the TTS `onStart` callback. The initialization column includes driver setup. The request columns start at the speech request. Audible onset remains unmeasured.

| Pages | Target page | New driver, initialization | New driver, request | Warm, request |
| ---: | ---: | ---: | ---: | ---: |
| 20 | 1 | 2782.5 (2532 to 2812) | 2625.5 (2334 to 2651) | 62.5 (59 to 69) |
| 20 | 18 | 2802 (2781 to 2818) | 2633 (2624 to 2661) | 65 (60 to 84) |
| 100 | 1 | 2779 (2580 to 2823) | 2624.5 (2347 to 2669) | 63.5 (59 to 68) |
| 100 | 90 | 2799.5 (2744 to 2825) | 2636.5 (2605 to 2650) | 63.5 (57 to 100) |
| 1000 | 1 | 4638 (2777 to 4885) | 4478.5 (2606 to 4690) | 63.5 (56 to 103) |
| 1000 | 900 | 4972.5 (2808 to 5123) | 4818.5 (2663 to 4970) | 62 (57 to 82) |

## Placement and recovery

The 33 placement rows cover numbered text, mixed page sizes, rotation, crop offsets, columns, hyphenation, repeated lines, an image-only page and damaged copies. On all three [rotated pages](player-pdf1-p2.png), all 34 target boxes intersected ink, yet PDFBox split words such as `Page` after the first letter. The [cropped page](player-pdf1-p3.png) also had 34 hits in 34 boxes. Both examples come from the generated 1,000-page fixture. Ink overlap alone cannot establish reading order.

The damaged copies raised the expected `java.io.IOException` on pages 19, 99 and 999 respectively. Extraction resumed on pages 20, 100 and 1,000. API 24 remains untested.

## Run identity and reproduction

The physical Galaxy Tab A7 SM-T500 ran Android 12 (API 31) on AC power with Google TTS, `en-US-language` and speaker output. The tests generated local PDFs. The run did not record a picker provider or slow-provider copy time.

The Core debug performance build came from a dirty checkout at `f13858ebc1849797a5189a46ca7ec1330229aa69`. The measured APK SHA-256 values supersede the stale `summary.txt` entry.

| APK | SHA-256 |
| --- | --- |
| app_apk | `60C4E6D73A31ABCFBE85EB9555ED90A9D271644BCF55538EBA4C68182DAA6CDB` |
| test_apk | `96CAD4527BE1B2A9CB02C146FA8465BDA3EEF61DB9C0AB61971EEC300AB20A13` |

## Final placement rerun

The earlier APK pair produced the linked CSV and overlays. The final run repeated placement only. Import and speech timings still refer to the earlier pair.

The final performance build ran Player 2.1.6 (11). The installed APKs matched these SHA-256 hashes.

| APK | SHA-256 |
| --- | --- |
| App | `dbdbe613605ed5e87affeae3119ef5d6807535bbc312f8dd3bbf48b7a91de4e3` |
| Test | `234b96c48db8e85170e0132a01c15c13a6a50eef7df3c3aff8240d6dc6bde623` |

| Pages | Placement assertions | Aligned non-exempt rows | Overlays | Exempt damaged page |
| ---: | --- | ---: | ---: | ---: |
| 20 | Pass | 10/10 | 11/11 | 19 |
| 100 | Pass | 10/10 | 11/11 | 99 |
| 1,000 | Pass | 10/10 | 11/11 | 999 |

Each image-only page 7 showed ink. Rotated page 2 still split words in all three fixtures. The test records the split as a diagnostic. Each damaged penultimate page raised java.io.IOException, failed alignment and reported 24 misplaced lines. The assertions exempt those three rows. The following pages passed.

## Reproduce the baseline

With the performance APK pair installed, run the [fixture and trial driver](../../player/tools/pdf1_baseline.py) from `player/` with an empty output directory. Replace the device placeholder before running.

```powershell
uv run --no-project python tools/pdf1_baseline.py <device> build/pdf1-repeat --counts 20 100 1000 --trials 10
```
