---
type: object
cluster: bundle-and-fixtures
universe: live
status: verified
verified: 2026-12-08 at 3bed787
entity: ../../../spec/fixtures/
---

# Shared fixtures and parity expectations

The shared fixture tree supplies representative and malformed bundles for cross-project testing.

## Why this shape

A shared fixture gives validators the same input when their behavior is compared. Separate expected results make rule changes visible in review.

## Shape

[Spec fixtures](../../../spec/fixtures/) provide data. [Parity expected results](../../../parity/expected/) record outcomes. [Player's parity test](../../../player/app/src/test/java/app/auloud/player/bundle/ValidatorParityTest.kt) and [Scribe's validator tests](../../../scribe/tests/test_validate.py) show how consumers use the files.

## Connected to

Fixtures exercise the [book bundle](book-bundle.md) contract. The [expected-result exporter](../../../scribe/dev/export_expected.py) records validator outputs.

## If you change this

Find tests that name the altered fixture or result before regenerating expected files. Review the expectation against the relevant rule in the bundle spec.

## Surfaces

Scribe tests, Player tests, and the [parity harness](../../../parity/) read the shared data.

## See

[Fixtures](../../../spec/fixtures/) · [Expected results](../../../parity/expected/)
