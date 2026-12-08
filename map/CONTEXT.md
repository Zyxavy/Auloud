# Maintain the Auloud System map

## Inputs

- Working: the source file, interface, or workflow changed by the current work package.
- Reference: `../AGENTS.md`, `_meta/schema.md`, and `effects/CONTEXT.md`.

## Process

1. Open the relevant card from the [impact index](effects/CONTEXT.md). Follow its citations to source.
2. When an interface or first-order dependency changes, update the affected cards and routes. Add cards from the [templates](_templates/).
3. From the repository root, regenerate the indexes with `python -I map/_tools/index.py map/objects/bundle-and-fixtures map/objects/scribe-and-desktop map/objects/player`.

## Outputs

Source-linked [object cards](objects/CONTEXT.md), [process cards](processes/CONTEXT.md), and [impact routes](effects/CONTEXT.md).

## Check

Run `python -I map/_tools/links.py map`. Walk from the root entry to the affected card and check its first-order impact against source. Record the verdict in [check.md](check.md).
