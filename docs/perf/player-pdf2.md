# PDF2 tablet evidence for issue #85

The final build passed all ten preview runs after the change to render a cached page before byte comparison finishes. It also passed the navigation and cold restart checks. Only the earlier build went through the Android picker.

On 2026-12-22, a Samsung Galaxy Tab A7 (SM-T500, Android 12, API 31) resumed a 1,000-page PDF at page 900 after a cold restart. The [PDF2 checks](../plans/PlayerPdfReader.md) remain open. No run timed the first legible page.

The full Player verification command `.\scripts\verify.ps1 player` passed, including 45 Python tests, according to the implementation run.

## Tablet UI before the diagnostic install

The UI checks used the existing isolated `app.auloud.player.performance` installation. The reports did not record its APK hashes.

1. At 11:41, **Add book** and **Import EPUB or PDF** opened the picker. Selecting the synthetic PDF in Downloads showed page 1 of 1,000. Entering 900 and tapping **Go** showed the printed page 900. After closing the reader, **Resume PDF** reopened that page.
2. In the 11:55 retest, a force-stop left no app process. Android reported a cold launch with a new process. **Resume PDF** showed the page 900 text again. The accessibility tree identified the image as `PDF page 900`.

`PdfPlacementTest` wrote the 2,001,543-byte fixture before its rotated page 2 text assertion failed at line 96. The UI check used that file. It did not resolve the extraction failure.

## Earlier diagnostic instrumentation

An earlier `PdfPreviewDeviceTest` failed at line 58 on the build reported as `f13858ebc1849797a5189a46ca7ec1330229aa69`. Both APKs differed from the later pair. The cause remains unexplained.

| APK | Earlier failure, SHA-256 | Diagnostic passes, SHA-256 |
| --- | --- | --- |
| Performance app | `91dd823eb704c7f4ef1b1e7e6f5270be3486a8d99493e59a4d69493a3ec56526` | `60c4e6d73a31abcfbe85eb9555ed90a9d271644bcf55538eba4c68182daa6cdb` |
| Test | `7ff9cbe3016341c52197f713242b8c0e8bd9aefa8aa1519eacfe766bd823ce15` | `96cad4527be1b2a9cb02c146fa8465bda3eef61db9c0ab61971eec300ab20a13` |

The diagnostic pair passed twice after installation at 11:59. The 12:10 series used the same pair, with Player 2.1.6 (11). All ten repetitions passed in distinct instrumentation processes. Only those ten contribute to the table. Battery temperature was 31 °C and thermal status was 0 before and after the series.

`bitmapReadyMs` measures time until the rendered bitmap was ready. Every row reports `firstPaint=unmeasured`. The process proportional set size (PSS) sample includes other process memory and does not establish peak usage. Each bitmap occupied 4,194,000 bytes.

| Step | Page | Bitmap ready, ms, median (min to max) | PSS, KiB, median (min to max) |
| --- | ---: | ---: | ---: |
| before cancellation | 900 | 41 (40 to 41) | 49441.5 (48441 to 49864) |
| after cancellation | 900 | 102 (98 to 102) | 51163.5 (49459 to 51806) |
| fresh pick | 1 | 70.5 (68 to 78) | 52206 (51592 to 52557) |
| jump | 900 | 47.5 (44 to 50) | 53366.5 (53187 to 53462) |
| staged | 900 | 121 (118 to 124) | 54140.5 (53950 to 54407) |
| offline original | 900 | 96 (94 to 97) | 56313.5 (55679 to 56732) |
| replacement | 1 | 84.5 (79 to 88) | 67406.5 (66011 to 67797) |
| offline replacement | 1 | 74 (69 to 80) | 67991 (67080 to 68328) |

To reproduce the table, group the [80 raw samples](player-pdf2.csv) by `label`. Sort each metric independently and average values five and six. The first and last values give the range. Each label had consistent page, ink count, and bitmap hash across runs. The replacement retained its distinct page 1 hash offline.

## Final instrumentation

The final performance build ran Player 2.1.6 (11). The installed APKs matched these SHA-256 hashes.

| APK | SHA-256 |
| --- | --- |
| App | `dbdbe613605ed5e87affeae3119ef5d6807535bbc312f8dd3bbf48b7a91de4e3` |
| Test | `234b96c48db8e85170e0132a01c15c13a6a50eef7df3c3aff8240d6dc6bde623` |

All ten runs passed. Each step has ten bitmap readiness samples except jump, which ran twice per trial. First legible paint remains unmeasured. Pixel hashes stayed stable across runs for each step.

| Step | Page | Bitmap ready, ms, median (min to max) | Pixel hash (Int) |
| --- | ---: | ---: | ---: |
| after cancellation | 900 | 80 (79 to 86) | 616088505 |
| before cancellation | 900 | 31 (31 to 32) | 616088505 |
| cancel comparison | 900 | 77.5 (77 to 78) | 616088505 |
| fresh pick | 1 | 53.5 (53 to 54) | -1586749025 |
| jump | 900 | 46.5 (42 to 49) | 616088505 |
| late change | 900 | 74 (72 to 74) | 616088505 |
| offline late change | 1 | 65 (62 to 66) | -1148194371 |
| offline original | 900 | 94 (82 to 101) | 616088505 |
| offline replacement | 1 | 63 (53 to 76) | -1148194371 |
| replacement | 1 | 82 (81 to 84) | -1148194371 |
| replacement frame | 1 | 13 (11 to 19) | -1148194371 |
| restore original | 1 | 62.5 (59 to 65) | -1586749025 |
| staged | 900 | 74 (73 to 76) | 616088505 |

The late change first showed cached page 900. The replacement frame switched to the changed page 1, which retained its hash offline. Restoring the original recovered its distinct page 1 hash.

The blocked-extraction check passed. `PdfPreviewDeviceTest` rendered the first or saved page before extraction began. With extraction still blocked, it jumped directly from page 1 to page 900 without extracting the intervening pages.

## Final tablet UI recheck

On the final build, **Resume PDF** showed page 900 of 1,000 with the printed page text visible. **Next page** showed page 901 and its text. Entering 900 and tapping **Go** brought back page 900. After a force-stop and cold restart, **Resume PDF** again showed the printed text of page 900.

## Remaining evidence

- Repeat the Android picker check on the final build.
- Time ten fresh picks and ten reopens per local text fixture through first legible paint. Report median, p95, worst case, and slow-provider copy time separately. Compare latency and memory with PDF1. The subsecond median target remains unverified.
- Check cancellation and restart during preparation, revoked access, low space, damaged files, and protected files. Verify retry or reselect, preserved position, and absence of incomplete library entries. The cold restart covered an existing library item.
