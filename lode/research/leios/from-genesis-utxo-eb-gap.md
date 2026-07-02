---
type: Research
title: "From-genesis UTxO gap: Leios Endorser-Block spends are never applied (#129)"
---

# From-genesis UTxO gap: Leios Endorser-Block spends are never applied (#129)

**Status:** root-caused with hard evidence; UTxO-application layer fixed +
regression-guarded; end-to-end follow wiring (EB fetch) is the remaining
deployment step.

## Symptom

The magic-164 (Linear Leios) producer (`FullNodeMain --network leios --producer
--leios-wire none`) built and diffused the **BEAN2** pool-registration transaction
`8dcd9d3b…013130`, which spends input
`01c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d#0` — a 10 000-ADA
BEAN1 change output. The network **rejected** it as a double-spend
(`AllInputsAreSpent`): the input had already been spent on the canonical chain.
Bean's `query utxo` served the input as **unspent** at tip.

## Ground truth (stock `cardano-node 11.0.1.164`, same chain)

`query utxo --tx-in 01c5d93d…#0 --tx-in b27acaec…#0`:

| input | canonical (stock node) | bean |
|---|---|---|
| `01c5d93d…#0` (IN1) | **SPENT** since RB 100700 / slot 2 149 134 | present (10 000 ADA) |
| `b27acaec…#0` (IN2) | unspent | unspent |

(`/Volumes/Cardano/bean-reg164-fresh/PATH2-VERDICT.txt`: at slot 2 149 134 / block
100700, `in1` flipped 1→0. `path2-run.sh` pins `IN1=01c5d93d…#0`,
`IN2=b27acaec…#0`.)

## What the chain actually contains

- **Create.** RB **100609** (slot 2 147 365, issuer `9a8ebc1b…`, a network node —
  so the txid is canonical) carries tx `01c5d93d…`, a 3-key Dijkstra body
  `{0:[20611547…#3], 1:[10 000-ADA → BEAN1], 2:fee}`. Bean and the stock node agree
  the output `01c5d93d…#0` exists.
- **Spend.** An **exhaustive byte-substring scan of bean's entire ImmutableDB
  (125 056 ranking blocks)** finds the literal txid `01c5d93d…` (which only appears
  when a later tx *references it as an input*) in **zero** blocks. No ranking
  block's `tx_bodies` spends it.
- RB **100700** (slot 2 149 134) is byte-identical for both nodes (hash
  `db4e473f…`). Its `tx_bodies` holds 436 unrelated 1-in-1-out transfers (a load
  generator); none spends `01c5d93d…#0`. Its header carries an **11th `header_body`
  field** (10-field header on non-announcing blocks): `f[10] = 82 5820 ed1ce3a8…056f
  19 6ef7` — an **`announced_eb`** of hash `ed1ce3a8…056f`, size **28 407 B**. That
  Endorser Block is a `tx_hash → tx_size` reference map fetched separately over the
  Leios protocol; **one of its referenced transactions spends `01c5d93d…#0`.**

So the spend lives **only in a Leios Endorser Block**, not in any ranking block.

## Root cause

Bean's from-genesis / live UTxO applies **only ranking-block transactions**:

- `SnapshotUtxoLsm.applyBlock` → `UtxoBlockDiff.of(ConwayBlockBody.decode(segments
  0-3))` — the four Conway-shaped body segments only.
- `MultiForkUtxoSink.diffOf` — same.

It **never applies the transactions of the announced/certified Endorser Block**
(the EB rides in the header, its bodies diffuse separately). On a Linear-Leios net
where transactions flow through the EB pipeline, every **EB-only spend** is
invisible to bean's UTxO: the input is never tombstoned, `query utxo` serves a coin
the network has already consumed, and the producer forges a double-spend.

This is not a per-input decoder miss (cf. #82/#84/#158 mark/set/go drops) — it is a
**whole transaction class**: *every* transaction included via a Leios Endorser
Block rather than directly in a ranking block. A broad from-genesis UTxO
correctness gap for Leios.

`--leios-wire none` compounds it: the deployed producer opens no Leios protocol, so
it never even *fetches* the EBs whose transactions it would need to apply.

## Fix (this change)

`UtxoBlockDiff.of(ConwayBlockBody rbBody, List<byte[]> endorserBlockTxBodies)` and
`SnapshotUtxoLsm.applyBlock(point, rawBlock, endorserBlockTxBodies)` fold the
ranking block **together with** its Endorser Block's transaction bodies (RB txs
first, then EB txs, newest-wins), so an EB spend tombstones its input. An empty EB
list reproduces the prior RB-only behaviour byte-for-byte, so no existing caller
changes. `LeiosEbApplicator.applyEb` already resolves an EB's `tx_hash` references
to their fetched bytes; this closes the loop on the UTxO side.

Regression: `Regression_129_from_genesis_leios_eb_spend_not_applied` seeds
`01c5d93d…#0` present, applies a Dijkstra ranking block whose `tx_bodies` does not
touch it **plus** an EB transaction that spends it, and asserts the input is gone —
while the RB-only path (the deployed behaviour) leaves it present (the bug).
`UtxoBlockDiffTest` adds the EB-fold unit cases.

## Remaining (deployment-level, out of this change)

To make the deployed producer's UTxO correct end-to-end it must **fetch** the
announced/certified EBs and their referenced transaction bodies over the Leios
fetch protocol (mux 19) and feed them to `applyBlock(point, rb, ebTxBodies)`. Today
`--leios-wire none` fetches nothing, so until that wiring lands the producer's
live UTxO stays incomplete on a Leios net and must not be trusted to build
spending transactions. The UTxO-application layer is now ready for that wiring.
