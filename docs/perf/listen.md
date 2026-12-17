# Listen during rendering

In **Make audio**, select chapters or pages, then choose a mode. **Listen now** prioritizes the first selected chapter. **Continue reading** starts at a selected source chapter, follows the remaining selection and wraps to earlier chapters. A missing or unselected position uses the first selected chapter. **Maximum throughput** keeps all workers available and can finish chapters out of order.

Use **Listen** on a ready chapter. Playback uses private MP3s after validation and commit. Pause, seek or choose another ready chapter. A recast or cancellation invalidates previews. Retry and resume recheck the private chapters. No device position or prefetch is needed. The final bundle retains source order.

## Windows helper check, 17 December 2026

[WP8](https://github.com/Zyxavy/Auloud/issues/58) used the [WP6 workspace](speech-reuse.md), CPU balanced mode and a fresh private render for each selection of 201-220. Run from the repository root with an unused destination on the same volume as the models.

```powershell
uv run --directory scribe --locked --extra ui python dev/bench_listen.py C:\bench\wp6\1-auto-20 C:\bench\wp8
```

| Mode | First source chapter | First decoded second | MP3 request | Export complete |
| --- | ---: | ---: | ---: | ---: |
| Listen now | 201 | 2.86 s | 27 ms | 20.10 s |
| Continue reading | 217 | 3.22 s | 14 ms | 21.96 s |
| Maximum throughput | 202 | 2.99 s | 18 ms | 18.95 s |

The timer starts at the build request. The helper launches a real child process. The test client polls every 50 ms, fetches the entire first ready MP3 while later chapters are unfinished and decodes one second with FFmpeg. The desktop polls separately every two seconds. These times exclude speaker output and desktop polling delay. Export time ends at job completion before independent validation.

All three runs checked 520 cached sentences, made zero synthesis calls and had no out-of-range trace entries. Each rejected playback of 221, had no published manifest at first playback and passed final bundle validation with 201-220 in order. One run per mode shows that playback overlapped assembly and encoding. It cannot establish a speed ranking or predict cold synthesis latency.
