# Voice search

## Sub-features

Narrator search, empty results, query reset, experimental voice selection, and favorites.

## How to get to it (user POV)

Open **Settings > Choose voices > Narrator voice**. In **Settings**, enable **Three live voices (experimental)** to expose **Male Dialogue** and **Female Dialogue**.

## Driving it with ADB

Run `python player/tools/player_smoke.py --serial <serial> voice-search`. Look for a match from the installed voice list, the no-match state, and the selected Male Dialogue voice on the Settings row.

## Gotchas

Use an unlocked, English test device with an offline English Android voice and Male Dialogue set to **Using Dialogue**. The engine controls which voice codes are available. Audio requires a separate check.
