# System map card schema

- An object card identifies an owning file or interface, its reason for existing, and the direct consumers of a change. Copy the [object template](../_templates/object.md).
- A process card identifies inputs, the steps that run, outputs, and direct effects. Use relative paths in the `consumes` and `produces` fields for links to object cards. Copy the [process template](../_templates/process.md).
- Use `live` for current code and contracts, `leftover` for retired paths kept for history or compatibility, and `ghost` for planned or unwired paths.
- Use `verified` after checking citations and impact against source. Record the date and source commit. Use `stub` for incomplete cards and `stale` when a card needs rechecking.
- Record external referrers on the card that owns the path when the owner identifies them.
