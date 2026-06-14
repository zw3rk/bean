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

- **Absolute cross-check** of the loaded/derived epoch nonce against an
  independent oracle (a synced node's `cardano-cli query protocol-state`, Koios,
  or a second-epoch snapshot). The mechanism is verified against Blake2b and the
  load is structurally verified, but no absolute-value oracle is wired in.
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
