---
type: Research
title: "Where the CDDL lives (our conformance oracle)"
---

# Where the CDDL lives (our conformance oracle)

We vendor/track these CDDLs as the conformance corpus for `cbor` and the codecs
(`conformance-tests` module). All paths are local reference repos.

## Ledger (era types)

- `cardano-ledger/eras/conway/test-suite/cddl-files/conway.cddl` — Conway block,
  header, tx_body, witness set, certificates, governance, operational cert.
- `cardano-ledger/eras/conway/test-suite/cddl-files/conway_extra.cddl` — shared defs.
- `cardano-ledger/eras/conway/test-suite/cddl-files/real/` — "real" (non-mock)
  crypto sizes: `crypto.cddl` gives `kes_signature .size 448`, `vrf_cert`, keys.
  > Note: this is the path in our **local** checkout. Upstream `master` has since
  > moved these to `eras/conway/impl/cddl/data/` (where the Blueprint deep-links);
  > reconcile the path when we next sync the reference repo.

## Network (protocol messages + era wrappers)

- `foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/`
  — `chain-sync.cddl`, `block-fetch.cddl`, `handshake-node-to-node.cddl`,
    `handshake-node-to-client.cddl`, `txsubmission2`.
- `ouroboros-consensus/ouroboros-consensus-cardano/cddl/node-to-node/`
  — `chainsync/header.cddl`, `blockfetch/block.cddl` (the era-indexed wrappers:
    block arm `[7, conway]`, header `ns8` arm 6 — `ns8`/`telescope8` is over 8
    eras incl. Dijkstra).
- **Cardano Blueprint** `src/network/node-to-node/**/messages.cddl` — a second,
  Apache-2.0 source for the mini-protocol message CDDL + handshake golden
  vectors. Its `base.cddl` uses `ns7` (7 eras, Conway still index 6); framing is
  authoritative, block/tx bodies are imported from cardano-ledger. See
  [../specs/cardano-blueprint.md](../specs/cardano-blueprint.md).

## Storage (on-disk)

- `ouroboros-consensus/.../cddl/disk/` — ImmutableDB chunk + index, VolatileDB
  block file, ledger snapshot (`[1, [ledgerState, headerState]]`). Note the
  Conway `NewEpochState` body is `any` in the CDDL — real encoding is in
  cardano-ledger's `EncCBOR` (see [ADR-0004](../../decisions/0004-conway-snapshot-bootstrap.md)).

## How we use it

`conformance-tests` runs round-trip golden checks: decode a corpus vector,
re-encode, assert byte-identical (catches canonicalization regressions). Capture
additional golden vectors from live Preview traffic and from the Haskell node.
**Prefer porting existing upstream golden/conformance vectors** (all Apache-2.0)
over hand-rolling — catalog + licenses in
[../test-fixtures/fixture-sources.md](../test-fixtures/fixture-sources.md).
