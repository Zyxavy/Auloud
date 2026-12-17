# Tune one book before rendering

In **Make audio**, select chapters or pages and open **Narration settings**. Choose a profile, add a pronunciation rule and use **Check matches** to see how often it applies inside the selection and which other chapters contain matches. Choose a source chapter and starting sentence, then **Preview excerpt**. Switch profiles to compare the same passage. Save to apply the settings to later builds of this book. **Undo** discards edits first, then can restore the previous save while the panel remains mounted.

## Pacing

All values are milliseconds. The first highlighted sentence starts at zero. A heading pause follows a chapter title. Scene breaks add silence after the preceding block. An interruption ends in a dash, optionally followed by a closing quote. A dialogue turn here means a dialogue line at the end of a block. A paired speech tag takes precedence.

| Profile | Sentence | Paragraph | Heading | Scene break | Dialogue turn | Interruption | Paired tag |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Default | 250 | 500 | 800 | 1000 | 500 | Ordinary boundary | 100 |
| Natural | 220 | 450 | 750 | 1000 | 320 | 90 | 100 |
| Dramatic | 350 | 650 | 1100 | 1500 | 530 | 140 | 150 |
| Fast Listening | 150 | 290 | 500 | 650 | 210 | 60 | 70 |

## Pronunciation

Rules use plain respellings. Each field accepts 1 to 120 characters with at least one letter. Letters, numbers, spaces, periods, apostrophes and hyphens are supported. Markup and bracketed phoneme instructions are rejected. A book can have up to 256 distinct rules. Matching ignores case and requires a boundary on both sides (no adjacent letter, digit or underscore). At the earliest match, the longest phrase wins. Replacements run once and cannot trigger other rules. A name can match next to punctuation or a possessive apostrophe.

## Windows check, 17 December 2026

Run [WP9](https://github.com/Zyxavy/Auloud/issues/59) against a copy of the [WP6 fixture](speech-reuse.md) with an unused output folder.

```powershell
uv run --directory scribe --locked --extra ui python dev/bench_narration.py C:\bench\wp6\1-auto-20 C:\bench\wp9
```

The benchmark inserted three different sentences containing Eira in chapters 207, 215 and 225. For 201-220 the match count was two inside and one outside. After saving the respelling ?Ay rah?, Kokoro synthesized the two matching sentences and reused 18 complete chapters. The 211-230 export reused all ten overlapping chapters and synthesized only the new sentence in 225. Both bundles validated and retained the original spelling. The other sentences were already cached.

The first three sentences of 207 produced four mono 24 kHz WAVs. Default lasted 10.02 s, Natural 9.89 s, Dramatic 10.57 s and Fast Listening 9.41 s. No preview needed new synthesis. All four waveforms peaked at 29,203 on the 16-bit scale. Removing zero-valued samples left byte-identical speech in all four files. These checks establish timing and peak level. They do not establish listener preference. Default remains unchanged.
