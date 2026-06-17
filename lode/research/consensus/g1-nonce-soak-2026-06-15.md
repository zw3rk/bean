---
type: Research
title: "G1/G3 soak result — header validation across the epoch boundary (2026-06-15)"
---

# G1/G3 soak result — header validation across the epoch boundary (2026-06-15)

A local Preview soak run that **empirically confirms and quantifies the G1 gap**
([block-producer-readiness.md](../../plan/block-producer-readiness.md) row G1:
*"follow path uses the snapshot's η and pauses at the epoch boundary; not maintained
live"*). This is the soak doing its job — it is **not a newly-discovered bug**, it is
the live evidence that gates the **G3 header-validation enforce-flip**.

## Setup

- Latest `master` at run time, started from a Mithril Conway snapshot:
  `--network preview --snapshot db/preview/db/ledger/114406704 --insecure-snapshot`
  (snapshot point **slot 114406704, epoch 1324**).
- Run with `-Dcardano.bean.libsodium.path=<abs libsodium.dylib>` (CRY-1: the
  hardened-runtime libsodium-vrf fork must be given an absolute path).
- Header validation and phase-2 are **monitor-only** (the default follow path), so
  divergences are *logged, not enforced* — the node keeps following.

## Result

**Bootstrap + follow on latest master is healthy.** The node loaded the snapshot and
caught up ~430k slots (114406704 → ~114836000), crossing **five** epoch boundaries
(1325–1329), still following, no crash, no stall.

**Header validation is clean inside the snapshot epoch and 100%-divergent past it.**

| Window | Slots | Header-validation divergences |
|---|---|---|
| Snapshot epoch 1324 | [114406704, 114480000) — 2566 blocks followed | **0** |
| Epoch 1325 onward (per-epoch nonce self-evolved) | from slot 114480017 | **every header** (13.8k+ and climbing) |

- Preview epoch length = 86400 slots ⇒ epoch 1325 begins at slot **114480000**.
- First divergence: slot **114480017** — 17 slots into epoch 1325. Zero divergences
  in the ~73k slots of epoch 1324 that precede it.
- The divergence message: `[hdrmon] DIVERGENCE: header at slot N (epoch E,
  crypto-only) failed Praos header validation that the network accepted`, preceded
  once by `[hdrmon] past the snapshot epoch 1324 (now 1325): verifying ocert/KES/VRF
  with the evolved nonce; leadership threshold deferred…`.

## Interpretation

The split is **boundary-precise** (divergence begins exactly at the epoch boundary,
not before), **total** (100% of headers past it), and **producer-independent** (every
block, every pool). The only Praos header input that (a) changes exactly at an epoch
boundary and (b) is shared by *every* producer's VRF check is the **epoch nonce η**.
KES/ocert state evolves per-period / per-pool and would not flip 100% of headers at a
boundary. The evidence therefore points squarely at bean's **self-evolved epoch
nonce** disagreeing with the chain's — i.e. the candidate-nonce freeze + per-block
nonce evolution (`PraosNonces.applyBlock`/`tickEpoch`) is not yet maintained live on
the follow path (G1).

## Confirmation step (for the G1 owner)

To turn the leading hypothesis into proof, compare bean's evolved η for epoch 1325
against a `cardano-node` oracle on the same db:
`cardano-cli query protocol-state --testnet-magic 2 | jq -r .csNonce`.
If they differ, the evolved-nonce path is the root cause; if they match, the divergence
is in the VRF/KES/ocert verification rather than the nonce.

## Bearing on the roadmap

- **G3 (header enforce) is BLOCKED** until G1 lands — flipping monitor→enforce now
  would reject 100% of headers from the first epoch boundary and **halt the follow**.
- **G1** (live nonce + per-epoch stake distribution) is the unblocking work; owned in
  the consensus lane (`PraosNonces`, header validation). This note is the live evidence
  to validate the fix against: after the fix, a re-soak should show **0** header
  divergences across ≥2 epoch boundaries.
- Phase-2 divergences seen in the same run (`no Plutus script found for redeemer N`,
  monitor-only) are the **known M5 reference-script / flat-decode gaps** (G5; readiness
  tasks #24/#26), unrelated to the nonce.

See also: [header-and-forge.md](header-and-forge.md),
[../crypto/praos-nonce.md](../crypto/praos-nonce.md).
