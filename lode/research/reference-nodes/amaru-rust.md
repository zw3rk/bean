---
type: Research
title: "Amaru (Rust, PRAGMA) — the snapshot-bootstrap model"
---

# Amaru (Rust, PRAGMA) — the snapshot-bootstrap model

Web research (not checked out locally): <https://github.com/pragma-org/amaru>.

## What we copy

The **snapshot bootstrap** ([ADR-0004](../../decisions/0004-conway-snapshot-bootstrap.md)):
instead of replaying from genesis, load a trusted Conway ledger-state snapshot
and validate forward — Byron and intermediate eras are never implemented.

- Snapshots can be extracted from a Haskell node (`DebugEpochState` → CBOR,
  named `{SLOT}.{HEADER_HASH}.cbor`) or obtained signed via Mithril.
- Amaru targets Conway onward, full phase-1/phase-2 ledger rules (governance was
  the last gap), era transitions via the HFC.
- P2P built on TxPipe's Pallas/ouroboros-compatible Rust stack.

## Status

Active development, alpha/beta; aims to run as a block-producing node alongside
the Haskell node. Validates that the snapshot-first, Conway-only strategy is
viable for an alternative node.
