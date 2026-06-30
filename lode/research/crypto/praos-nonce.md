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

## From-genesis producer η (no snapshot) — #119

A from-genesis node has **no Mithril snapshot**, so it has **no `HeaderMonitor`** — and the
snapshot path is the only place bean maintained the network-matching η. A from-genesis **producer**
therefore forged with the genesis **neutral** nonce (and `SeedEpochNonceView` fed the same neutral η
to the leadership schedule). But epoch-N η is the accumulated chain nonce η₀-evolved per epoch, which
is **not** neutral past epoch 0, so a block forged over the wrong η is **rejected** by the network —
the last blocker for ADOPTED production on the magic-164 Leios testnet.

The from-genesis nonce chain **already existed** (`GenesisVrfReplay`, the genesis-sync M8.2 engine —
seeds η₀ = `Blake2b256(shelley-genesis bytes)` (`TPraosVrf.initialNonce`), folds each block's VRF
output via the exact rule above, era-aware 3k/f vs 4k/f window, verified vs the real Preview chain).
The fix is **wiring**, not new math:

- `GenesisVrfReplay.advanceTrusted(SegwitBlock)` — a fold-only entry point (same epoch tick +
  contribution fold, skips the VRF crypto; the local store's blocks are already validated).
- `FromGenesisEpochNonce` (`node-app`) wraps it as a follow `BlockSink` + `EpochNonceView` +
  producer `FollowEpochNonce`. **Rebuilt on boot** from the local `ChainDb` (the nonce twin of
  #117's `FromGenesisCertStateReplay`: the durable UTxO overlay makes the live follow resume from
  the tip, so without the rebuild the engine would miss all historical contributions and stick at
  η₀). `FullNodeMain` feeds its η to **both** the producer (override) and the leadership emitter, so
  the forge and schedule share the **same** real Praos nonce.
- **Forward-only fold** (like `HeaderMonitor`): no unwind on rollback. Sound for forging because the
  η a producer uses — the current epoch's, and the next once frozen — was fixed a stabilisation
  window (≥ 4k/f slots) before the boundary, deeper than any < k-block reorg; only the live,
  unfrozen candidate could be perturbed, and that is never forged with.

**Residuals.** (1) **η₀ provenance** — `Blake2b256(shelley-genesis bytes)` is the
ouroboros-consensus rule, Preview-verified; it must be re-confirmed against a live **magic-164**
node's `PraosState` epoch-0 nonce (a wrong η₀ skews every derived η). (2) The fold reuses
`GenesisVrfReplay`'s era handling, so a magic-164 chain that began in Conway/Dijkstra (Praos, 4k/f)
is covered; a pre-Conway prefix would use the 3k/f TPraos+Babbage window. Cross-check: feed the
engine's emitted non-neutral η hex to `scratchpad/leader_sched.py --eta <hex>` — it yields a
**different** schedule than `--eta <neutral>`, confirming the forge slots moved off the buggy seed.
Tests: `FromGenesisEpochNonceTest` (synthetic ground truth) + `Regression_119_*`.

**Live fix (decode gap, #119).** The first deploy folded only 968/122536 magic-164 blocks — every
**fetched** Dijkstra (arm-8) block threw `malformed era block`, leaving η stuck at η₀. Cause: the
fold decoded via `SegwitBlock.decode`, which does **not** strip the BlockFetch **tag-24** wrapper
`#6.24(...)` that *fetched* blocks are stored with (bean's own *forged* blocks are stored bare — the
968 that folded). Same Dijkstra-era full-block decode gap class as #110/#117; the **header** is fine.
Fixed by decoding via `BlockView` (the proven #117 decoder — strips tag-24, parses the arm-8 ranking
block) and folding from the Praos header (`GenesisVrfReplay.advanceTrusted(arm, headerCbor)`). All
blocks now fold; regression `Regression_119_dijkstra_tag24_block_nonce_fold_decode`.

**Live fix #2 (Leios announcing-RB header, #119).** After the tag-24 fix ~9% of magic-164 blocks
still failed the fold with `Praos header_body must have 10 fields (TPraos has 15)`. Cause: a Leios
**EB-announcing** ranking block carries the EB announcement in its `header_body` (CIP-0164 — in the
header, not the body), so `header_body` has **>10 fields**, and the strict `PraosHeader.decode`
(re-invoked inside `advanceTrusted`) rejected it. The certified VRF output is at field 5 regardless,
so the fold is unaffected. Fix: fold from `BlockView`'s already-decoded **`BlockHeader`** (the
lenient positional `readPraosFields` that tolerates the variable Dijkstra header) via
`GenesisVrfReplay.advanceTrustedPraos(arm, slot, prevHash, vrfOutput)`. A 10-field RB and a 15-field
announcing RB now fold their field-5 VRF identically; all 122k blocks fold. Regression
`Regression_119_leios_announcing_rb_header_nonce_fold`.
