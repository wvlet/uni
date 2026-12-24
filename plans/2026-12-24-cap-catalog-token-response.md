# Stop reading a catalog token answer at 1 MiB

## Goals

- A broken or compromised token endpoint can't make an Iceberg REST or Unity Catalog client read an endless body.

## Background

- The client-credentials request set `withMaxResponseBytes`, but only the sync client of Node.js enforces it.
- Other callers download more than that setting today, and must keep working.

## Design

- Lane: Express, approved by the uni-quality run of 2026-12-24.
- An internal `sendCapped` of the sync client stops after `maxResponseBytes`. Only the token request uses it.
- The answer is cut to one byte over the limit, so a small error answer still gives its `error` code and an oversized one is refused.

## Alternatives and Why Not?

- Enforcing `maxResponseBytes` in every sync request: downloads over 16 MiB that work today would fail.
