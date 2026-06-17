---
type: Review
title: "Review — external specs research (rule 11)"
---

# Review — external specs research (rule 11)

Reconciliation of independent research passes before we rely on a third-party
spec. Currently covers: **Cardano Blueprint**.

## Cardano Blueprint

Two independent passes (web research + GitHub API + raw-file fetches), then a
critical self-verification of the load-bearing facts. → digest:
[cardano-blueprint.md](cardano-blueprint.md).

### Agreed (high confidence — self-verified)

- **Canonical location**: repo `cardano-scaling/cardano-blueprint`, site
  `cardano-scaling.github.io/cardano-blueprint`, **Apache-2.0**, branch `main`,
  last push 2026-06-02. Self-verified via `gh api` on 2026-06-07.
- **It is descriptive/index** except the **Network** layer, which vendors real,
  CI-validated CDDL + CBOR test vectors (handshake `test-0..4`, etc.).
- **Network facts match canonical**: 8-byte SDU header; handshake
  `[0/1/2/3,…]` with versions 13/14 and 4-field `nodeToNodeVersionData`; Conway
  block arm `[7, conway.block]`; KeepAlive `word16` cookie.
- **Crypto is absent** — no VRF/KES/DSIGN chapter; no cross-check value for
  rule 10.
- **Ledger CDDL not vendored** (links out), **but** ships a Conway
  conformance-vector tarball (tx + before/after state triples).

### Reconciled conflicts

- **Does it document the SDU header?** Pass 1 said no (looked at the network
  *index*); pass 2 said yes (the *Multiplexing* page). **Self-verified: yes** —
  the `network/multiplexing.html` page gives the exact 8-byte layout. It does
  **not** tabulate the numeric mini-protocol IDs (each protocol section states
  its own number).

### Corrected initial assumptions

- The pre-research guess put the Blueprint under "a PRAGMA/IntersectMBO org."
  **It is under `cardano-scaling`** (IOG-driven, not Intersect-governed). No
  source we fetched links the Blueprint *directly* to Amaru or PRAGMA — the tie
  is thematic (node diversity), not documented. Treat as unverified.
- **`ns7` vs `ns8`** is **not** an error in our CLAUDE.md. Canonical
  `ouroboros-consensus` uses `ns8`/`telescope8` (8 eras incl. Dijkstra); the
  Blueprint uses `ns7` (7 eras). Both place Conway header at index 6 / block at
  arm 7. Our `ns8` is correct; the Blueprint simply lags one trailing era.

### Open (carry into implementation)

- **OPEN:** pin a commit SHA before vendoring any Blueprint artifact; record in
  [../test-fixtures/SOURCES.md](../test-fixtures/SOURCES.md).
- **OPEN (M1):** the Blueprint pins handshake versions 13/14 — confirm the live
  negotiated version on the wire (folds into the network REVIEW's handshake
  OPEN: [../ouroboros-network/REVIEW.md](../ouroboros-network/REVIEW.md)).
- **OPEN (M2):** inspect `vectors.tar.gz` encoding/layout before use.
