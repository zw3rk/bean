---
type: Research
title: "Praos nonce evolution + snapshot headerState (source-verified)"
---

# Praos nonce evolution + snapshot headerState (source-verified)

Verified against `ouroboros-consensus` (`Ouroboros.Consensus.Protocol.Praos`,
`Praos.VRF`) and `cardano-ledger` (`Cardano.Ledger.BaseTypes`). Drives VRF
leader election (M3) and epoch randomness. Implemented in `Nonce`,
`PraosNonces`, `SnapshotLoader.loadNonces`.

## Nonce type + operations (`BaseTypes`)

- `Nonce` = a 32-byte Blake2b-256 hash, or `NeutralNonce` (identity).
- Combine `⭒`: `Nonce a ⭒ Nonce b = Nonce(Blake2b256(bytes(a) ‖ bytes(b)))`
  (raw concat, no CBOR); neutral is the two-sided identity.
- CBOR: `NeutralNonce → [0]`; `Nonce h → [1, bstr(h)]` (cardano-ledger `BaseTypes.hs` `ToCBOR
  Nonce`: `encodeListLen 1 <> 0` / `encodeListLen 2 <> 1 <> bstr`; the bstr is the 32 raw hash
  bytes, `0x58 0x20 …`).

## Per-block evolving nonce (Conway/Praos — ONE VRF)

`reupdateChainDepState`: `evolving' = evolving ⭒ eta`, where the block's
contribution is a **double** hash over the VRF **output** (64B; draft-03,
NOT the 80B proof):

```
eta = Nonce( Blake2b256( Blake2b256( 0x4E ‖ vrfOutput ) ) )   # 0x4E = "N"
```

(`vrfNonceValue`/`hashVRF SVRFNonce`.) The leader value uses the same VRF output
with an "L" prefix, single hash: `bytesToNatural(Blake2b256("L" ‖ vrfOutput))`.
The VRF input is `Blake2b256(word64BE(slot) ‖ epochNonceBytes)` with the
epoch-nonce bytes **omitted entirely** (not zero-filled) when neutral.

Also per block: `lab' = prevBlockHeaderHash as Nonce` (neutral at origin).
`candidate' = evolving'` while `slot + RandomnessStabilisationWindow <
firstSlotNextEpoch`, else it **freezes** (keeps its value) — the frozen
candidate seeds the next epoch.

## Epoch boundary (`tickChainDepState`)

```
epochNonce'         = candidate ⭒ lastEpochBlockNonce
previousEpochNonce' = epochNonce          # Peras-cert validation only, not leadership
lastEpochBlockNonce'= lab
```

**No extra-entropy term** in consensus-Praos (TPraos had one). `candidate` is
unchanged by the tick.

## Snapshot headerState walk (to load the nonces)

The nonces are in the snapshot's **headerState** (2nd element of
`[ledgerState, headerState]`), not the ledgerState:

```
state          = [1, [ledgerState, headerState]]
headerState    = [tip, chainDep]
chainDep       = [Past…, Current]   # HardFork telescope; take the last (Current) arm
Current        = [bound, praosState]
praosState     = [0(version), [ lastSlot, ocertCounters,
                                evolving(3), candidate(4), epoch(5),
                                prevEpoch(6), lab(7), lastEpochBlock(8) ]]
```

(`bound` is a 3- or 4-element array — the 4th `boundPerasRound` is a recent
Peras addition; skip it generically.) Verified live: the Preview epoch-646
snapshot decodes to three concrete 32-byte nonces (epoch `db1a6eb2…`, evolving
`0b4d4b2f…`, candidate `6afb0d91…`).

## Still deferred

- ~~**Absolute cross-check** of the loaded/derived epoch nonce against an
  independent oracle~~ — **DONE 2026-06-15.** `SnapshotLoader.loadNonces` of a live Preview
  epoch-1329 snapshot decodes the epoch-constant nonces **byte-identically** to a stock
  cardano-node's `cardano-cli query protocol-state`: `epoch = 111d58f6…` (= oracle `epochNonce`)
  and `lastEpochBlock = 5f6b89dc…` (= oracle `lastEpochBlockNonce`); `candidate == evolving`
  (still tracking, before the 1330 freeze), differing from the oracle's current values only by
  expected per-block slot drift. `lastEpochBlock` is the field within-epoch validation never
  exercises (it only feeds the *next* epoch nonce), so this is the first direct confirmation it
  decodes correctly — ruling out a snapshot-decode root cause for the G1 first-boundary divergence.
- ~~Still pending: the full **cross-boundary** self-evolution soak~~ — **RUN LIVE 2026-06-17, and it
  caught the real bug.** Every nonce *component* was correct (decode ✓, applyBlock/tickEpoch ✓
  reference, freeze window 4k/f ✓, lab = prev-hash ✓) — yet a live producer bootstrapped from a
  Preview epoch-1329 snapshot diverged on ~82% of epoch-1331 headers (crypto-only VRF failures) with
  0 forges, while epoch 1330 stayed clean. Root cause was **not** the nonce math but an
  **integration** gap: `HeaderMonitor.check()` had **no idempotency guard**, and the follow loop
  re-delivers some blocks (catch-up→live overlap / batch re-fetch). Re-folding a duplicate
  double-counts its VRF contribution into the evolving/candidate nonce; three duplicates fell in
  epoch 1330's candidate-tracking window, so η(1331) = candidate ⭒ lastEpochBlock was wrong. Epoch
  1330 stayed clean only because its η comes straight from the snapshot's *frozen* candidate, not
  bean's accumulation — which is exactly why the **catch-up** validation (in-order, no duplicates)
  and the **seeded** nonce-verify diagnostic never reproduced it. Fixed: a `lastFoldedSlot` guard in
  `check()` (mirroring `LedgerStateTracker`, which already had one — so the *ledger* state never
  drifted). Regression: `Regression_nonce_duplicate_block_double_fold` (folds across the 0→1 boundary
  and asserts a duplicate leaves η(1) unchanged) + `HeaderMonitorTest`.
- ~~The candidate-freeze slot logic~~ — **done** (`PraosNonces.applyBlock` / `tickEpoch`, H-10):
  per block `candidate' = evolving'` until `slot + stabilityWindow ≥ firstSlotNextEpoch` (then
  frozen) and `lab' = prevHashToNonce(hvPrevHash b)` — the header's **prev-hash** (the parent's
  already-computed hash) cast DIRECTLY to a nonce (neutral at the genesis successor), per
  ouroboros-consensus `reupdateChainDepState`; **not** a re-hash and **not** this header's own bytes
  (matching line "Also per block" above). At the boundary `epoch' = candidate ⭒ lastEpochBlock` and
  `lastEpochBlock' = lab`. Still pending: wiring it into a full header rule, plus the reward/treasury
  update and stake-distribution snapshot (mark/set/go) — large, not block-validity-critical.
  - **Bug fixed 2026-06-14:** `HeaderMonitor` had derived `lab` as `Blake2b256(currentHeaderBytes)`
    — the off-by-one corrupted `lastEpochBlock` and so every self-computed epoch nonce, surfacing as
    5879 crypto-only header divergences from the first block of epoch 1326 on a Preview epoch-1324
    snapshot (1324/1325 read their nonces from the snapshot, so were clean). Corrected to the
    prev-hash; verified live — the catch-up past 1326 dropped divergences 5879 → 0 over 7648 headers
    (the chain is the oracle). Regression: `HeaderMonitorTest.labNonceIsThePrevHashNotThisHeadersOwnHash`.
