# Local speaker suggestion pilot

The current suggestion path is ready for further CLI evaluation. The pilot produced 19 useful changes in 115 proposed edits and every eligible quote received a guess. Keep desktop suggestion review deferred until a pilot with a reviewed cast produces fewer wrong guesses and shows when the model will abstain.

## Method

Regenerated both public-domain drafts from the [pinned Standard Ebooks editions](../../spec/fixtures/speakers-gold/README.md#sources-v4-casting-ca1). Reused the cast files from the earlier CA9 evaluation to keep the candidate sets and aliases fixed. Scored all 254 certain gold lines with the existing names maps and excluded the 25 uncertain labels. The canonical gold fingerprint was `cf380e560c9697c015af6bf4ef2b86be1082381791f2f6c71853e76f358d9212`, matching CA9-3. All 279 anchors matched both the fresh draft and the corrected rules replay.

The corrected replay and the actual draft both got 24 of 70 high-confidence predictions correct. They differed on the rule speaker for 27 of the 133 eligible certain quotes. The production path used the fresh draft's low-confidence selection, excluded manual overrides, and supplied neighboring paragraph excerpts. Proposals were joined to the gold by book, chapter, block, and quote. No high-confidence result was eligible and both drafts had zero manual overrides.

Ran portable Ollama `0.40.21` on loopback with `/api/status` reporting cloud disabled. Qwen2.5 3B Instruct Q4_K_M, digest `357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b`, ran entirely on a 6 GB RTX 4050 Laptop GPU at a 4,096-token context. The existing Scribe prototype set temperature to zero and requested the structured cast ID or null.

## Results

| Book | Corrected rules replay | Corrected rules with the edits applied | Actual draft | Actual draft with the edits applied | Correct high-confidence predictions |
| --- | ---: | ---: | ---: | ---: | ---: |
| Crime and Punishment | 12/105 | 8/105 | 7/105 | 5/105 | 3/21 |
| Pride and Prejudice | 40/149 | 52/149 | 40/149 | 52/149 | 21/49 |
| Overall | 52/254 (20.5%) | 60/254 (23.6%) | 47/254 (18.5%) | 57/254 (22.4%) | 24/70 (34.3%) |

| Book | Eligible certain quotes | Gold speaker in cast | Correct suggestions | Abstentions | Actual draft changes (fix / regress / wrong to wrong) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Crime and Punishment | 52 | 2 | 1 | 0 | 46 (0 / 2 / 44) |
| Pride and Prejudice | 81 | 46 | 24 | 0 | 69 (19 / 7 / 43) |
| Overall | 133 | 48 | 25 | 0 | 115 (19 / 9 / 87) |

The full chapter requests included 21 additional lines outside the certain gold set. Crime and Punishment took 15.24 s for 52 requests (241 ms median, 323 ms p95, 2.73 s first request including model load). Pride and Prejudice took 21.21 s for 102 requests with the model warm (208 ms median, 242 ms p95). The figures time the loopback generation calls.

An editor who could identify every correct changed suggestion would have 188 wrong draft labels left to fix, down from 207, after reviewing 115 edits. Applying every proposal would leave 197 wrong labels. Eighteen suggestions agreed with the actual draft, including six correct ones. The current cast excludes the gold speaker on 85 of the 133 eligible quotes, and Crime and Punishment has [known issues with the gold labels](../../spec/fixtures/speakers-gold/README.md#current-content-cp1-re-anchored-in-ca3). Pride and Prejudice shows a gain after review, with 19 useful corrections and 50 incorrect proposed edits. Review the cast and measure an evidence-based abstention policy before deciding on the desktop workflow.

## Reproduce

From `scribe/`, use `scribe draft` on the two pinned EPUBs with `--work-dir <work-root>/<book-id>/work`. Copy the original CA9 `cast.yaml` into each resulting UUID directory. The SHA-256 hashes were `1819dbfba466616c68985a427b51e18f49c3c902a0c2db3b51bd5ae460144a5d` for Crime and Punishment and `179b611cc4fddec510e5db3fc6b44579ed97057cb316301cb0682a1a59b64cf` for Pride and Prejudice. With the model installed locally and cloud disabled, run:

```powershell
uv run python -m dev.eval_speaker_suggestions --model qwen2.5:3b --work-root <work-root> --output <scratch-output>
```

`metrics.json` contains both rules-only counts and the model comparison. The per-book `proposals.json` files include the request latency and proposed review operations.
