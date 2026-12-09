# EPUB import

## Sub-features

File selection, import completion, Library visibility, and fixture removal.

## How to get to it (user POV)

Open **Library > Add book > Import EPUB or PDF**. Select the test EPUB from **Downloads**.

## Driving it with ADB

Run `python player/tools/player_smoke.py --serial <serial> book-import`. The journey puts a uniquely named copy of the synthetic EPUB fixture in Downloads, waits for **Book added**, and checks for that title in Library. It deletes the imported fixture through Library.

## Gotchas

Use an English Android Files screen. If an import failure leaves a book behind, use the unique test title reported in the run to identify it in Library. This journey exercises EPUB import. PDF, cancellation, and audio have separate checks.
