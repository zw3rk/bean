---
type: Report
title: "From-db resume drops the live UTxO's volatile window (durable-tip → chain-tip)"
date: 2026-07-22
---

# From-db resume drops the live UTxO volatile window (RCA)

## Symptom (live, 2026-07-22, bundle `c556bbaa8`)

On the **same** bundle:

- a **genesis resync** (empty `db/` → replay from genesis) produced **correct**
  wallet balances (BEAN4–BEAN10 = 10,000 ADA each, funded that day); but
- a **from-db resume-restart** dropped those same wallets to **0**, held ≥90 s
  (not transient), tip advancing normally.

Only difference: resync vs resume. The funds are safe on-chain — this is purely
bean's **live UTxO view**, and only on a **snapshot-less (from-genesis)** net (the
resync path exists ⇒ `snapshotStateBytes == null`; the leios bundle is magic-164
from-genesis).

## Verified root cause (one paragraph, file:line)

**On a from-genesis resume nothing re-applies the UTxO's volatile window
`(durable-checkpoint, local-chain-tip]` from the local `ChainDb`.** The live UTxO
is the off-heap LSM path (`FullNodeMain.java:1892-1897` wires a `MultiForkUtxoSink`
over a `SnapshotUtxoLsm` whenever `snapshotUtxo instanceof SnapshotUtxoLsm` — the
sole live path). On restart that overlay resumes only at its **durable checkpoint**
— `SnapshotUtxoLsm.loadCheckpoint` sets `currentPoint` to the persisted point iff
`checkpoint slot == overlay.highestFlushedSlot()`
(`SnapshotUtxoLsm.java:971-987`), i.e. the durable settled tip — and the sink is
then rooted there (`forkBase = lsm.currentPoint()`, `FullNodeMain.java:1893,1896`).
The one primitive that re-applies the local chain into the UTxO,
`SettledSinkReplay.rebuild` (which walks the whole `ChainDb` — settled `ImmutableDb`
**+** the reloaded volatile-fragment sidecar, `SettledSinkReplay.java:112-165`), is
called **only on the snapshot path** (`FullNodeMain.java:2853-2869`, guarded
`snapshotStateBytes != null`, unchanged since the fast-restart landed in
`c7c4d7e71`). The from-genesis boot rebuilds **σ** (`FromGenesisCertStateReplay`,
`FullNodeMain.java:1226`) and **η** (`FromGenesisEpochNonce.rebuild`,
`FullNodeMain.java:1262`) from the **whole** local chain — both walk `ChainDb.next`
→ `atNumber` across the settled + volatile stores — but **never** the UTxO overlay.
The follow then seeds the per-peer validators at the **local chain tip** and
validates *forward* (`seedPoint = chainDb.tip()`, `FullNodeMain.java:3223-3224`), so
it fetches only blocks **above** the local tip and never re-delivers
`(checkpoint, local-tip]`. The UTxO sink's per-point idempotency guard
(`MultiForkUtxoSink.java:171-174`) then jumps its applied point from the durable
checkpoint straight to `local-tip + 1`, so every UTxO created in the volatile
window — including that day's funding — is **permanently absent** from the view
until a genesis resync rebuilds the runs from slot 0. No error is logged: every
step "succeeds."

## Why fix (1) (`2a0f71ef7`) unmasked it

Fix (1) bounded the sink's fold to the ChainDb's **durable (immutable) tip** and
removed the depth-triggered inline fold (`MultiForkUtxoSink.java:184-197`). Folding
is now delegated entirely to `persistUpTo(durableSlot)` (60 s cadence + shutdown,
`FullNodeMain.java:799-804,914-921`), so the volatile window is **no longer settled
into the durable runs** — it lives only in the in-memory volatile `LedgerHandle`
layers, which a restart discards, and the checkpoint sits at the durable tip. With
nothing re-applying that window on a from-genesis resume, every restart now
**consistently** drops the last-`k` UTxOs.

The gap is **structural and predates fix (1)** — in pure steady state the pre-fix
inline fold also kept exactly `maxHistory (= k)` blocks volatile and folded the
rest, so a clean "fund → restart" lost the same window before fix (1) too. What
masked it in the **live** incident was the fix-1 bug itself: the pre-fix inline
fold's bound was the *sink's volatile depth*, which under fork/reorg churn falls
**below `k` on the committed chain**, so it **over-folded** sub-`k` committed creates
into the durable runs (the RCA of `utxo-reorg-view-corruption.md`). Those recent
creates were therefore in the runs on a resume — masking the loss for exactly the
churned blocks (while simultaneously *causing* the deep-re-anchor view corruption).
Fix (1) correctly stopped the over-fold, so the volatile window is now cleanly
absent from the runs on restart, surfacing this pre-existing from-genesis resume
gap. (The exact pre-fix over-fold interaction with a specific funding block is not
reconstructible from static analysis; the verified fact is the two fold contracts:
"recent sub-`k` creates were in the runs before fix (1), are not after.")

## Does fix (3) (`DeepReanchorRederive`) share the gap? — NO (verified)

Fix (3) does **not** have the volatile-window gap. `DeepReanchorRederive`
(`DeepReanchorRederive.java:146-148`) resets the overlay to **`base`** (the
genesis/snapshot anchor) and calls `SettledSinkReplay.rebuild(chainDb, coreSink,
base)` — replaying from `base` over the **whole** `ChainDb` (settled + volatile
fragment). So the re-derive re-applies the *entire* chain including the volatile
window; its `Regression_deep_reanchor_below_frontier_reheals_utxo` gate exercises
re-applying blocks above the reset base (X funded at 101, replayed from base 100).
The difference from the resume path is precisely that the resume rebuilds from the
**durable checkpoint** (skipping the window) whereas the deep-re-anchor rebuilds
from **`base`** (covering it). No change needed to fix (3).

## The fix

On a **from-genesis** resume (`snapshotStateBytes == null`), after the overlay
resume reconciliation, re-apply the local `ChainDb` window
`(checkpoint, local-tip]` into the **UTxO sub-sink only** (`foldedUtxoSink` — the
`MultiForkUtxoSink`, EB-fold-wrapped on Leios; **not** the composed `followSink`,
whose σ/η/gov are already at the tip from their own boot replays and must not be
re-fed). This is the from-db analogue of what the snapshot path already does and of
what a genesis replay does for the whole chain. It **reuses** `SettledSinkReplay`
(the existing local-chain block-apply primitive) via a small `ResumeUtxoReplay`
seam, so:

- it composes with **fix (1)**: the re-applied window lands in the volatile layers,
  and the next `persistUpTo(durableSlot)` still folds only the ≥`k`-deep prefix —
  the fold stays durable-tip-bounded;
- it composes with **fix (3)**: an orthogonal live-reorg self-heal, unchanged;
- it is **σ-safe**: only the UTxO sub-sink is fed, so the from-genesis σ/η/gov
  trackers are untouched (σ already has the window from
  `FromGenesisCertStateReplay`);
- it is **fail-graceful**: `SettledSinkReplay` catches a per-block apply throw and
  stops at the last good point (`SettledSinkReplay.java:152-162`), so a Leios
  missing-EB-closure at worst degrades to the prior behaviour for the residual tail,
  never a wedge.

Wired in `FullNodeMain` immediately after the snapshot-path replay block:

```java
if (snapshotStateBytes == null
    && snapshotUtxo instanceof SnapshotUtxoLsm lsmResume
    && foldedUtxoSink != null
    && lsmResume.currentPoint() != null) {
  ResumeUtxoReplay.rebuild(chainDb, foldedUtxoSink, lsmResume.currentPoint());
}
```

## Repro (RED→GREEN)

`node-app/.../regression/Regression_utxo_resume_loses_volatile_window.java` drives
the **real** production stack — `ChainDb`/`ImmutableDb`, `RawUtxoStore` base,
`LsmUtxoStore` overlay, `SnapshotUtxoLsm` query view, `MultiForkUtxo`,
`MultiForkUtxoSink`, `SettledSinkReplay` — with the `k`=2160 boundary scaled to a
durable checkpoint of slot 102 (CLAUDE.md synthetic-ground-truth):

1. fund `X` at slot **104** (spend `R`, create `X`) — in the volatile window
   `(102, 105]`, so fix (1) never folds it into the runs;
2. `persistUpTo(102)` — checkpoint at the durable tip (101,102 folded; `X` stays
   volatile);
3. **simulate the resume**: close + reopen the base/overlay from disk (the checkpoint
   file survives), so `SnapshotUtxoLsm.loadCheckpoint` resumes `currentPoint` at 102
   and the sink is rooted there — the runs hold `X` **absent** (asserted);
4. invoke `ResumeUtxoReplay.rebuild(chainDb, sink, resumePoint=102)` — the real
   resume rebuild path — then apply the next follow block (106).

Oracle (hand-computed): `X` funded at 104, never spent ⇒ **LIVE** (value `xOut`).

- **RED** (repro commit, `ResumeUtxoReplay.rebuild` a documented no-op mirroring the
  from-genesis gap): `X` reads `<ABSENT>` after the resume — the assertion fails.
- **GREEN** (fix commit, `ResumeUtxoReplay.rebuild` replays the window): `X` is live,
  and a following block composes on top.

The existing invariants remain green (none regress):
`Regression_utxo_reorg_below_fold_frontier_drops_utxo` (fold-bound),
`Regression_deep_reanchor_below_frontier_reheals_utxo` (deep-re-anchor self-heal),
`Regression_single_peer_reorg_utxo_rollback` (single-peer rollback), and the genesis
replay path (`SettledSinkReplay` / `FromGenesisCertStateReplay`).
