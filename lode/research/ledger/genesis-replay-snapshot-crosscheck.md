---
type: Research
title: "Genesis replay vs cardano-node ledger snapshot (UTxO domain cross-check)"
---

# Genesis replay vs cardano-node ledger snapshot (UTxO domain cross-check)

The **M8.10 snapshot gate**: proof that `cardano-bean`'s era-agnostic UTxO replay
from genesis (`UtxoProjection`) reconstructs the **same UTxO** that a stock
`cardano-node` computed, by comparing bean's replayed UTxO at a snapshot's slot
against cardano-node's own on-disk ledger snapshot.

Code:
[`UtxoProjection`](../../../node-app/src/main/java/com/zw3rk/bean/node/replay/UtxoProjection.java)
(replay), [`GenesisUtxo`](../../../node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisUtxo.java)
(initial UTxO), [`SnapshotUtxoLsm`](../../../node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotUtxoLsm.java)
(`forEachLiveOutput` enumerates the snapshot's UTxO).

## Method

1. Seed the UTxO from the Preview **byron-genesis** (`GenesisUtxo.fromByronGenesis`).
2. Replay every immutable block **in slot order** via `UtxoProjection.applyBlock`,
   stopping after the last block with `slot ≤ S` for a snapshot at slot `S`
   (block slot read from the era-dispatched header — TPraos for arm ≤ 5, Praos for
   arm ≥ 6).
3. Enumerate cardano-node's snapshot UTxO (`db/preview/db/ledger/<S>/tables`, the
   `utxohd-mem` backend — `tables` is the **complete** UTxO at `S`) via
   `SnapshotUtxoLsm.forEachLiveOutput`.
4. Compare the two TxIn domains.

Snapshot chosen: `S = 114399982` (immutable tip is slot 114426952 > S, so S is fully
replayable from immutable data).

## Result — the gate PASSES (verified 2026-06-17)

```
snapshot 114399982 entries          = 3,064,929
bean replayed entries               = 3,064,936   (after 4,366,140 blocks)
MISSING (in snapshot, not in bean)  = 0      ← every cardano-node UTxO reconstructed
EXTRA   (in bean, not in snapshot)  = 7      = exactly the genesis survivors
```

**`MISSING = 0`**: bean's genesis replay reconstructs **cardano-node's entire UTxO
domain** — all 3,064,929 entries — across Alonzo→Babbage→Conway, including 237
phase-2-invalid transactions (collateral, not inputs, consumed).

The only difference is **7 extra entries**, which are **exactly** the 7
`genesisSurvivors` — the byron-genesis `nonAvvmBalances` entries with **0 lovelace**.
A 0-coin balance is not a real UTxO (Shelley+ outputs require `positive_coin ≥ 1`), so
cardano-node never carries them. Removing the 7 zero-coin placeholders makes the
domains **identical**.

## Findings / follow-ups

1. **`GenesisUtxo` now skips zero-coin balances. (DONE)** The cross-check proves a
   0-coin byron-genesis balance produces no UTxO, so `GenesisUtxo.fromByronGenesis`
   filters `lovelace == 0`. The genesis UTxO domain now matches cardano-node's exactly
   (the 7-entry `EXTRA` is eliminated). The `GenesisUtxoTest` golden assertions were
   updated (Preview: 1 funded entry, not 8) with this cross-check as the rationale
   (owner-approved per the test-change policy).

2. **`ConwayTx.decodeMultiAsset` 0-quantity outputs — investigated, NOT a bug.** The
   *value* tally (a secondary check, not the domain) hit **846** `decodeMultiAsset`
   failures over the 3M outputs, all one cause: a real **Babbage** (arm 6) output with
   a native-asset quantity of **0**, which bean's `requireAmountDomain` rejects
   (`output asset amount must be >= 1`). Investigation against cardano-ledger
   (`eras/mary/.../Value.hs`, `Coin.hs`) shows this is **era-dependent**:
   - **Conway** output value → `decodePositiveCoin`, which **rejects 0** ("Expected a
     positive Coin. Got 0"). bean's strict rule is **correct** here.
   - **Pre-Conway (Babbage)** → `decodeWord64` then `prune` — 0 allowed and dropped.

   bean **never decodes a pre-Conway output *value* in production**: it validates the
   Conway tip, and the snapshot/queries read Conway-normalized outputs (no zeros). The
   replay crosses Babbage but uses the **raw output bytes** (`rawOutputs`), not this
   decoder — which is why the domain came out exact regardless. So the 846 failures are
   purely an artifact of the cross-check's best-effort coin tally decoding historical
   Babbage outputs with the (correct) Conway-strict decoder; **no production code was
   changed** (relaxing it would wrongly let bean admit a 0-quantity Conway output that
   cardano-node rejects). The coin gap (`29,955,414,342,630,461` vs
   `29,955,750,368,883,144`) is entirely those 846 un-summed Babbage outputs. A future
   multi-era *validator* that decodes Babbage output values will need the pre-Conway
   `prune` behaviour; `decodeMultiAsset`'s javadoc records this.

## Reproduce

```
DB=<repo>/db/preview/db ; CFG=<repo>/config/preview
CP=$(find . -path '*/build/classes/java/main' -type d | tr '\n' ':')
# (compile SnapCross.java — see this commit's message / the transcript)
java -Xmx14g --enable-native-access=ALL-UNNAMED -cp "$CP:<bcprov>:<zstd-jni>" \
  SnapCross "$CFG" "$DB" 114399982 114399982
```

A JUnit IT is impractical here: the comparison needs the *full* domain (no sampling),
a ~4.3 M-block replay, the 14 GB Preview DB + the ledger snapshot, and ~4–6 GB heap
(the `integrationTest` default is 2 GB). The contiguous no-dangling-input invariant is
gated as an IT instead — see
[`PreviewGenesisReplayIT`](../../../node-app/src/integrationTest/java/com/zw3rk/bean/node/replay/PreviewGenesisReplayIT.java).
