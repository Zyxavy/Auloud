# Local speaker review with expanded casts

Keep local suggestions off by default. In the final run, 11 of 33 proposed edits fixed a wrong speaker, 10 replaced a correct speaker, and 12 replaced one wrong speaker with another. Review the scene before accepting a change.

## Method

I reused the [pilot drafts](local-speaker-suggestions-2026-12-09.md) and replaced their casts in the evaluation copies. The [study casts](../../scribe/dev/study_casts/) add characters identified in the earlier failure analysis. They contain no quote overrides. They reflect a manual review of missing names, so this measures the effect of providing candidate names on these books. It does not estimate accuracy on unseen books. The current cast format normalizes Mr. and Mrs. Bennet to the same key. The study keeps Mrs. Bennet and leaves Mr. Bennet out.

With these casts, the version 6 rule replay matched 96/254 certain labels. The saved pilot drafts resolved to 90/254. The suggestion experiment used the saved drafts because the desktop reviews persisted low-confidence quotes. The 25 uncertain labels were excluded from scores. All 279 anchors matched.

Ollama 0.40.21 ran Qwen2.5 3B on loopback with cloud disabled. The model produced an answer for every eligible certain quote. Scribe withheld a proposed speaker when nearby narration contained neither the name nor a cast alias. A character mentioned only in dialogue supplied no evidence.

## Results

| Book | Eligible | Withheld | Agreed with draft | Proposed edits | Fixed | Regressed |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Crime and Punishment | 52 | 27 | 4 | 21 | 5 | 8 |
| Pride and Prejudice | 81 | 63 | 6 | 12 | 6 | 2 |

The filter reduced review volume and discarded useful corrections too. The raw replies would have corrected 31 and broken 15. The filtered replies would have raised the draft score by one line if every edit were accepted. An earlier pass over the same saved drafts and study casts proposed 32 edits, fixed 11 and broke 9. The model varied even at temperature zero. Both runs used the same eligibility and evidence rules. The separate rule replay changed between runs to exclude pronoun-only lead-ins.

## Reproduce

From `scribe/`, use the [pilot work directories](local-speaker-suggestions-2026-12-09.md#reproduce) and a new output directory. Start the local model server with cloud disabled.

```powershell
uv run python -m dev.eval_speaker_suggestions --model qwen2.5:3b --work-root <pilot-root> --reviewed-casts dev/study_casts --output <new-output>
```

Read `metrics.json` for the cast hashes and scores. Each book's `proposals.json` records both the raw model response and the filtered suggestion. Keep those files local because they contain quote text.
