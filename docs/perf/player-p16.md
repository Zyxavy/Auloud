# P16 tablet transfer and playback checks

Tab A7 transfer and import over USB and private Wi-Fi passed on 2026-12-21. Tab E and API 24 measurements remain pending.

| Target | Outstanding evidence |
| --- | --- |
| Tab A7 (SM-T500, Android 12, API 31) | Playback and listening with the imported book |
| Tab E (SM-T560NU, Android 7.1.1, API 25) | Private Wi-Fi transfer and import, seeks, taps, screen-off progress and listening |
| Minimum supported Android (API 24) | Separate compatibility run on an API 24 device or emulator |

The [P15 host comparison](scribe-p15.md#host-results) measured 26.025% fewer ZIP bytes with Opus and the original included. Omitting the original as well saved 72.636% against default MP3. Neither figure predicts elapsed transfer time. The [Tab A7 playback baseline](scribe-p15.md#final-tab-a7-playback-results) passed all 300 seeks, three synthetic taps and ten short screen-off checks.

## Tab A7 transfer results

The isolated `packbench` pair ran on Android 12, API 31. The tablet had the address 192.168.0.109 on a private /24 network. All 40 measured uploads imported, and the runner removed both test packages and confirmed the original Player was unchanged. Each cell gives the median in milliseconds [minimum, maximum] across five trials, excluding the two warmups.

| Transport | Source | Codec | ZIP bytes | Total | Send | Receipt | Room registration |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| USB | included | MP3 | 27,134,735 | 1652 [1620, 1918] | 919 [897, 986] | 289 [266, 507] | 6 [6, 13] |
| USB | included | Opus | 20,072,959 | 1337 [1306, 1439] | 702 [688, 792] | 310 [299, 333] | 6 [6, 7] |
| USB | omitted | MP3 | 14,486,961 | 936 [908, 1028] | 520 [496, 593] | 169 [147, 177] | 8 [7, 9] |
| USB | omitted | Opus | 7,425,185 | 613 [591, 636] | 257 [234, 293] | 197 [189, 211] | 12 [10, 28] |
| Wi-Fi | included | MP3 | 27,134,735 | 2931 [2845, 2996] | 2224 [2150, 2261] | 282 [264, 313] | 7 [4, 9] |
| Wi-Fi | included | Opus | 20,072,959 | 2322 [2272, 2507] | 1675 [1615, 1720] | 313 [296, 529] | 6 [4, 10] |
| Wi-Fi | omitted | MP3 | 14,486,961 | 1703 [1646, 1894] | 1293 [1168, 1445] | 168 [151, 182] | 8 [7, 8] |
| Wi-Fi | omitted | Opus | 7,425,185 | 1037 [936, 1212] | 650 [606, 842] | 209 [195, 229] | 12 [9, 46] |

Over Wi-Fi, Opus with the original included cut median total time by 20.8%. Omitting the original as well cut it by 64.6% against the default MP3 bundle. Receipt time depends on what the bundle contains, not on ZIP size. Omitting the original cut median receipt by about 110 ms. The raw rows and hashes are in [player-p16-tab-a7-wifi.json](player-p16-tab-a7-wifi.json) and [player-p16-tab-a7-usb.json](player-p16-tab-a7-usb.json). The intervals overlap, so don't sum them.

## Measure transfer and import

1. Use [bench_p15.py](../../scribe/dev/bench_p15.py) to [generate the four ZIPs](scribe-p15.md#reproduce-the-host-comparison) once. Keep the same inputs and Player build across tablets.
2. Follow the [isolated Android setup](scribe-p15.md#reproduce-the-isolated-android-trials) through audio readback. Record the model, OS, SDK, build and network conditions. Keep PowerShell in `player`.
3. Connect both machines to the same private network. Confirm the tablet has a reachable RFC 1918 IPv4 address on `wlan0`. Run `python tools/p15_transfer.py --serial $serial --transport wifi`.
4. For an optional USB control, select the USB ADB serial and run `python tools/p15_transfer.py --serial $serial --transport usb`. A forwarded connection leaves Wi-Fi coverage open.
5. Preserve each successful run's `logs/p15/wifi.json` or `logs/p15/usb.json` under `docs/perf/` with the device and transport in the filename before rerunning.

The [driver](../../player/tools/p15_transfer.py) sends 32 KiB chunks. Exclude the two warmups with the original included. Five rounds alternate codec and source policy order, giving five MP3 and Opus pairs per policy and 20 measured uploads. The [receiver test](../../player/app/src/packageDevice/java/app/auloud/player/P15TransferTest.kt) checks each fresh import and removes the trial book.

Compare ZIP bytes and median milliseconds [minimum, maximum] by tablet, transport, source policy and codec. Keep the raw hashes and report any failed imports. Client time through the HTTP response (`total_ns`) includes the send (`send_ns`). Sending and receipt can overlap. Receiver time (`receipt_ns`) includes work before registration (`pre_registration_ns`) and Room registration (`registration_ns`). Report each interval separately. Never sum them.

## Check playback

Run `P15SeekTest` on the staged files. Record [missing markers and worst absolute timestamp and marker errors](scribe-p15.md#what-counts-as-a-seek-check) by codec. Both errors must stay within 50 ms. A missing marker fails.

Both tablets support the [tap and screen commands](scribe-p15.md#check-taps-and-screen-off-playback-on-tab-a7). Save the three Opus jump outcomes and five screen-off intervals per codec. Check progress within 500 ms of elapsed time and watch for backward jumps on wake. These tests cannot establish tap latency, audible continuity or endurance.

Import the book separately into the isolated app. Compare early, middle and late spoken lines with the highlight after tapping. Listen with the screen off and check position on wake. Record these observations separately before [cleanup](scribe-p15.md#clean-up-the-isolated-install). Keep API 24 results separate from both Samsung runs.
