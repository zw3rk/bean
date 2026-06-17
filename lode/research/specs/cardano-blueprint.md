---
type: Research
title: "Cardano Blueprint — spec digest"
---

# Cardano Blueprint — spec digest

The **Cardano Blueprint** is the vendor-neutral, *implementation-independent*
specification effort for the Cardano protocol — written so that alternative
nodes (like ours) can be built from a shared spec instead of by
reverse-engineering the Haskell node. It is exactly on-point for cardano-bean,
and we use it as a **second authoritative source** to cross-check what we
verified from the Haskell sources (rule 3, rule 11).

> Reconciliation of the two independent research passes: [REVIEW.md](REVIEW.md).

## Canonical location (verified)

- Repo: <https://github.com/cardano-scaling/cardano-blueprint> — org
  **`cardano-scaling`** (the Hydra/Mithril-adjacent org), *not* IntersectMBO,
  cardano-foundation, or pragma-org. IOG-driven (S. Nagel, P. Clark); **not**
  Intersect-governed. Verified via the GitHub API on 2026-06-07.
- Rendered: <https://cardano-scaling.github.io/cardano-blueprint/> (mdBook).
- **License: Apache-2.0** (`spdx_id` confirmed) — compatible with ours, so we
  may adapt its CDDL and reuse its test vectors *with attribution*
  (see [test-fixtures](../test-fixtures/fixture-sources.md)).
- Live: actively maintained (last push 2026-06-02, ~221 commits, not archived);
  recent work is adding Leios N2N protocols (CIP-0164). Still **early/partial**.

## What it is — and isn't

**Descriptive index, with one oracle-grade exception.** Most prose pages are
navigation hubs that explicitly defer to the canonical specs (the Agda Formal
Ledger Specification, the Ouroboros network/consensus PDFs, cardano-ledger
CDDL). Its own ledger page calls itself "more of an entrypoint." The **marketing
("a single source of truth") overstates** what the repo honestly admits is a
work-in-progress with TODOs.

The exception — and the real value to us — is the **Network layer**, where it
vendors actual `.cddl` files + CBOR test vectors that CI validates
(`test/validate-cddl.bats` via `cddlc`). Treat those as oracle-grade; treat
everything else as a friendly map to the real specs.

## Coverage by domain

| Domain | Status | Value to cardano-bean |
|---|---|---|
| **Network / mux** | Real CDDL + vectors | **High** — cross-check M1 codecs |
| Ledger / Conway CDDL | Links out (not vendored); TODO | Low for CDDL; **but ships conformance vectors** |
| Consensus (Praos) | Prose only, links to papers/PDF | Background reading |
| **Crypto** (VRF/KES/DSIGN) | **Absent** — no chapter | **None** — use cardano-base + Haskell |
| Plutus | Prose chapters (CEK, builtins) | Phase-2 background |
| Codecs (canonical CBOR, tag-24) | TODO placeholder | None — use Haskell sources |
| Client (N2C) | LocalStateQuery only (+CBOR example) | Later (we're N2N-first) |
| Genesis/config, addresses, rewards | Absent | None |

## Network CDDL — what we can reuse (M1)

All under `src/network/`, Apache-2.0, imported into our corpus alongside the
foliage/ouroboros-consensus CDDL (see [cddl-sources](../cbor-cddl/cddl-sources.md)).
Cross-checks [mux-wire-format](../ouroboros-network/mux-wire-format.md),
[handshake](../ouroboros-network/handshake.md),
[mini-protocols](../ouroboros-network/mini-protocols.md):

- **Multiplexing page** documents the 8-byte SDU header
  (`u32 time ‖ 1-bit M ‖ 15-bit num ‖ u16 len`) — matches our notes. It does
  **not** tabulate the numeric mini-protocol IDs (those live per-protocol).
- **Handshake** `messages.cddl`: `propose=[0,table]`, `accept=[1,vn,data]`,
  `refuse=[2,reason]`, `queryReply=[3,table]`; **versions 13/14**;
  `nodeToNodeVersionData = [networkMagic, initiatorOnlyDiffusionMode,
  peerSharing, query]`. **This answers our standing OPEN on the v13/14
  versionData arity** (4-tuple) — but keep "confirm on the wire": the Blueprint
  pins 13/14 and may lag the live negotiated version.
  Plus 5 hex-CBOR golden vectors `test-data/test-0..4` (`test-0 = 8200a0 =
  [0,{}]`) — directly usable handshake codec fixtures.
- **ChainSync / BlockFetch / TxSubmission2 / KeepAlive** all have vendored
  message CDDL. Conway block arm `[7, conway.block]`, KeepAlive cookie is a
  `word16` — both match our notes.
- `src/codecs/base.cddl`: shared types + the era-tag helpers. **Framing is
  authoritative; block/tx/header *bodies* are NOT vendored** — they are
  `cddlc`-imported from cardano-ledger. For the Conway 10-field `header_body`,
  the 448-byte KES sig, and `KES signs serialize'(pvMajor, header_body)`, go to
  cardano-ledger / `Praos/Header.hs` — the Blueprint does not spell these out.

## Ledger conformance vectors (M2)

`src/ledger/conformance-test-vectors/vectors.tar.gz` — **(transaction,
before-state, after-state)** triples auto-generated from a fork of
cardano-ledger's **Conway** test suite, intended for alternative ledger impls to
verify phase-1 compliance. Protocol-params are de-duplicated by hash. **Caveat:
a subset** — Ledger-V9 tests and two oversized ref-script tests
(`{Tx,Body}RefScriptsSizeTooBig`) were dropped; supplement with cardano-ledger's
own golden. A candidate input to our `conformance-tests` module
(see [fixture-sources](../test-fixtures/fixture-sources.md)).

## Where it lags canonical sources — verify, don't trust blindly

- **Unversioned moving target** (`main`, deep-links to `main`). **Pin a commit
  SHA** whenever we cite or vendor anything, and re-diff periodically.
- **Era-tag naming differs (semantics agree).** Blueprint `base.cddl` uses
  `ns7`/`telescope7` over **7 eras** (no Dijkstra); canonical
  `ouroboros-consensus/cddl/base.cddl` uses `ns8`/`telescope8` over **8 eras**
  `<byron…conway, dijkstra>`. **Both put Conway header at index 6 and block at
  arm `[7,…]`** — they agree on Conway's position; the Blueprint is simply one
  trailing era behind. Our CLAUDE.md `ns8` is correct; do not "fix" it down.
- **Canonical-CBOR / tag-24 hashing guidance is a TODO** — no corroboration of
  our "preserve original wrapped bytes for hashing" rule; rely on the Haskell.
- **Crypto / genesis / addresses / rewards absent** — zero cross-check value
  there. Rule-10 crypto facts come from cardano-base + `Praos/{VRF,Header}.hs`.
- Conformance vectors are a **subset** (see above).

## How we use it

1. **Cross-check oracle** for M1 network codecs: diff our hand-written
   CBOR encoders/decoders against the Blueprint CDDL *and* the canonical
   foliage/ouroboros-consensus CDDL; they must agree, and where they disagree
   the **Haskell source wins** (the Blueprint is descriptive).
2. **Golden fixtures**: handshake `test-0..4`, the Conway conformance tarball.
3. **Onboarding map** to the canonical specs it links (kept in Sources below).

## OPEN

- **OPEN:** when we vendor any Blueprint artifact, record the **pinned commit
  SHA + path + Apache-2.0 attribution** in
  [test-fixtures/SOURCES.md](../test-fixtures/SOURCES.md).
- **OPEN (M2):** extract `vectors.tar.gz` and confirm the on-disk encoding
  (JSON vs CBOR) + directory layout before wiring into `conformance-tests`.
- **OPEN:** re-check the live N2N version vs the Blueprint's pinned 13/14 during
  the Preview handshake probe (folds into the network REVIEW OPEN).

## Sources

- Blueprint repo / site (above); TOC `src/SUMMARY.md`; `src/codecs/base.cddl`;
  `src/network/node-to-node/**/messages.cddl`; `src/ledger/conformance-test-vectors/`.
- Canonical targets it points to (cite these directly too): Conway CDDL in
  cardano-ledger; Formal Ledger Spec
  <https://intersectmbo.github.io/formal-ledger-specifications/>; Ouroboros
  network spec PDF (already our authority — see
  [spec-digest](../ouroboros-network/spec-digest.md)); consensus report PDF
  <https://ouroboros-consensus.cardano.intersectmbo.org/pdfs/report.pdf>.
