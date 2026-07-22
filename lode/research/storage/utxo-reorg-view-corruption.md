---
type: Report
title: "Live UTxO view corruption on a deep re-anchor — the settled overlay runs are never rolled back"
date: 2026-07-22
---

# Live UTxO view corruption on a deep re-anchor (RCA)

The leios producer's live UTxO view silently went STALE/wrong on 2026-07-21/22
(bundle `d69480183`): after heavy fork/reorg churn (a ~3.4 h private fork, a
genesis resync, another fork, many peer-run adoptions) `query utxo`/balance read
**0 or an old value** for genesis-funded wallets (BEAN2–BEAN10 = 0, BEAN1 stuck
at its pre-flood 9688) while bean was on the **correct** canonical chain the whole
time. A **genesis resync** (wipe `db/leios`, rebuild the UTxO from genesis) fully
recovered the balances **on the same chain (block 68,5xx) before and after** — so
this was a **pure live-UTxO-view corruption, not a chain/fork issue**, and no error
was logged (the `NoSuchFileException` run-file spam in the log is the already-fixed
`a09faa6f` multi-writer incident, all dated 2026-07-14, and is **not** this).

## Verified root cause (one paragraph)

**The settled LSM overlay runs are never rolled back.** The production leios
follow path drives the live UTxO through a `MultiForkUtxoSink`
(`FullNodeMain.java:1892-1897` wires it whenever `snapshotUtxo instanceof
SnapshotUtxoLsm`, which is always the real off-heap path; the `SnapshotUtxoLsm`
becomes the query view only, republished via `adoptHandle`). A rollback —
`MultiForkUtxoSink.rollbackTo` (`MultiForkUtxoSink.java:203-219`) — only
`truncateTo`s the **volatile** `LedgerHandle` layers
(`LedgerHandle.java:146-152`, "Rolling back is thus a chain walk, never a
value-undo"); it **never undoes** the `put`/`delete`(tombstone) writes that the
sink's fold cadence (`applyForwardDiff` → `forks.foldThrough(settleUpTo.slot())`,
`MultiForkUtxoSink.java:167-184` → `LedgerHandle.foldThrough`,
`LedgerHandle.java:98-136` → `settled.put/delete/flush`) has already **settled**
into the `LsmUtxoStore` overlay. That is safe **only** under the fold invariant
"a block is folded only once it is `≥ maxHistory` (= k = 2160) deep in the
**selected** fork, and honest Praos never rolls back `> k`." The trusted-seed
**deep re-anchor** breaks that invariant on purpose: `reAnchorToTrustedPeer`
(`MultiPeerFollower.java:3773-3811`) builds a `ChainDbReorgExecutor(...,
allowDeepRollback=true)` (`ChainDbReorgExecutor.java:156-160`) whose
`coordinator.reorg(ancestorHash, ancestorPoint, built, /*allowDeepRollback*/true)`
(`ChainDbReorgExecutor.java:442-443`) permits a fork **deeper than k** and then
calls `sink.rollbackTo(commonAncestorPoint)` (`ReorgCoordinator.java:112`) with an
ancestor **below the folded frontier** — because the fold used the (now-orphaned)
private fork's **depth**, not the canonical settled frontier. The orphaned fork's
folded creates/spends (e.g. a genesis-funded UTxO's spend on the flood fork)
therefore remain permanently in the overlay runs, and the live view (canonical
volatile layers over the corrupted settled backing) reads them — a funded UTxO
drops to 0 — **until a genesis resync wipes the runs**. No error surfaces: both the
fold and the truncate "succeed."

Nothing in the live reorg path repairs the runs: `snapshotUtxo.reset()` /
`overlay.truncate()` are called **only** in the startup resume reconciliation
(`FullNodeMain.java:595,605,661`), never from `ReorgCoordinator` or
`ChainDbReorgExecutor`. So a live deep re-anchor cannot self-heal; only a
restart-time reset or a full resync can — matching the observed recovery.

## Candidate mechanisms, ranked (file:line)

| # | Candidate | Verdict |
|---|-----------|---------|
| **(a)+(b)** | **Rollback is incomplete for the settled portion: `rollbackTo` truncates volatile layers (`MultiForkUtxoSink.java:209`, `LedgerHandle.java:146`) but the folded settled runs are never undone; a deep re-anchor (`allowDeepRollback=true`, `MultiPeerFollower.java:3804-3810` → `ReorgCoordinator.java:112`) rolls back *below the folded frontier*.** | **PRIMARY — proven by the synthetic repro below.** Fits "resync recovers on the same chain," "a funded UTxO reads 0," and "no error logged." |
| (a) ep17-class | `SnapshotUtxoLsm.rollbackTo` (`SnapshotUtxoLsm.java:433-446`) is a **no-op** when the target is not in `volatilePoints`/`settledPoint`/`basePoint` → `currentPoint` stays high → the slot-based idempotency guard (`SnapshotUtxoLsm.java:398-401`) skips re-applied blocks → view frozen. | **Real bug, but the SINGLE-PEER path only** — NOT the production leios sink. Since production uses `MultiForkUtxoSink` (whose `rollbackTo` has no such guard), this did not cause the leios incident. Worth fixing regardless (same "view frozen" class; contributes to the "stuck" facet if the single-peer path is ever used). |
| (d) apply decoupled from tip / swallowed throw | A mid-branch sink apply throw is handled by rolling chain+sinks back and rethrowing (`ReorgCoordinator.java:116-151`), which `MultiPeerFollower` swallows as a disconnect. | Contributes to the *transient* "thrash" facet, but the chain+sink are left **consistent** (both rolled back), so it is self-healing on the next adoption — not the terminal corruption. |
| (c) compaction drops live entries under rollback | `LsmSortedStore`/`LsmUtxoStore` compaction (`LsmUtxoStore.java:479-554`) keeps base-shadowing tombstones (`baseFloor`) and merges immutably. | **Ruled out** — compaction is data-transparent; it never drops a live entry, and the `baseFloor` guard is correct. Not the cause. |
| (e) run-file eviction on crash-restart | `deleteRunFilesNotIn` on `open` (`LsmUtxoStore.java:190,810`) discards runs absent from the manifest. | **Ruled out for the silent case** — this is the already-fixed `a09faa6f` multi-writer race, now fenced by `acquireDirLock` (`LsmUtxoStore.java:769-789`); its symptom is a loud `NoSuchFileException`, and today's corruption logged none. |

## Failing-signature reconciliation

- **BEAN2–BEAN10 = 0 (today's funding not reflected).** A genesis-/faucet-funded
  UTxO that was spent on the orphaned flood fork; that spend fell `≥ maxHistory`
  deep on the private fork and was **folded** (tombstone) into the overlay runs.
  The deep re-anchor to canonical rolls back below the fold, but the run tombstone
  is not undone → the funded UTxO reads **absent (0)**. This is exactly what the
  repro reproduces (`X` below).
- **BEAN1 = 9688 pre-flood (flood spends not reflected).** The partner direction:
  the *pre-flood* funding is canonical + settled and stays; the flood-drain spends
  lived on the fork bean re-anchored away from and, being either dropped-volatile
  or applied-on-an-orphaned-branch, never reached the canonical view — a stale
  (too-high) balance. Same root: the volatile/settled split diverges from the
  canonical tip across a deep reorg.
- **Thrash then stuck (BEAN2: 0→9781→12607→0).** The transient thrash is ordinary
  in-window reorg churn (apply/rollback of volatile layers — self-healing); the
  **terminal "stuck at 0"** is when the orphaned spend crosses the fold boundary
  and settles into the runs, at which point no re-follow can restore it.
- **Resync recovers on the same chain.** Only wiping + rebuilding the overlay runs
  clears the orphaned folded state; the chain (ImmutableDB) was already correct.
  Confirmed by code: `reset`/`truncate` are startup-only
  (`FullNodeMain.java:595,605,661`).

Note the existing equivalence gate never caught this: `MultiForkUtxoSinkTest`
(`selectedForkViewEqualsTheLegacySnapshotSinkView…`) deliberately pins its
rollbacks to **stay above the flushed boundary** ("stay above the flushed boundary
(out of the rollback contract below it)", `MultiForkUtxoSinkTest.java:122-127`) —
i.e. it avoids exactly the sub-folded-frontier region where the bug lives.

## Synthetic repro (RED)

`node-app/src/test/java/com/zw3rk/bean/node/regression/Regression_utxo_reorg_below_fold_frontier_drops_utxo.java`

Drives the **real** production sink (`MultiForkUtxoSink` over a `MultiForkUtxo`
rooted on a `SnapshotUtxoLsm`'s settled backing — the `FullNodeMain` wiring) with a
small synthetic `maxHistory=3` (the faithful scaling of the k=2160 fold/rollback
boundary; the bug is scale-invariant). It:

1. funds `X` at slot 101 (spend base `AA`, create `X`) — a UTxO on **both** forks;
2. spends `X` at slot 102 — a spend that exists **only** on the orphaned suffix;
3. applies filler blocks 103–105 so blocks 101 and 102 fall `> maxHistory` deep and
   **fold** into the overlay runs (asserted: `highestFlushedSlot() == 102`, i.e. the
   orphaned spend of `X` is now settled);
4. deep-re-anchors: `sink.rollbackTo(slot 101)` — **below** the folded frontier (102)
   — then re-applies a canonical block that does not touch `X`.

Oracle (hand-computed canonical state at slot 101): `AA` spent, `X` **live** (value
`xOut`), canonical output live. The test asserts `X` is live.

**RED on current code** (captured 2026-07-22, `:node-app:test`, `@Disabled` removed):

```
Regression_utxo_reorg_below_fold_frontier_drops_utxo >
  fundedUtxoSpentOnlyOnAnOrphanedSuffixSurvivesADeepReAnchor(Path) FAILED
  org.opentest4j.AssertionFailedError: X (funded at slot 101, spent only on the
  orphaned suffix) must be live after the deep re-anchor to slot 101 — but the
  folded orphan spend is never rolled back
    ==> expected: <a200581d6011111111111111111111111111111111111111111111111111111111011a0090f560>
        but was: <<ABSENT>>
```

(`a2 00 581d 60 11…11 01 1a 0090f560` = the Conway TxOut `{0: addr, 1: 9_500_000}`
of `X` — it should be live; it reads absent.) The other assertions pass: the fold
happened at 102, `AA` is correctly spent, the canonical output is live — only the
orphaned-fold UTxO is corrupted, matching "BEAN1 stale/other wallets fine, the
funded one reads 0." The committed test carries `@Disabled` (with the reason +
this doc linked) so `:node-app:check` stays green; **removing the annotation drives
the fix red→green.**

## Fix proposal (not shipped here)

The settled backing must become **rollback-aware** so a rollback below the folded
frontier undoes the settled writes — mirroring how ep17 was fixed for the η engine
(`FromGenesisEpochNonce` gained an **undo-log** rollback;
`SyntheticLeiosEtaReorgFoldTest`). The UTxO is another derived state and needs the
same treatment. Options, with trade-offs:

1. **Bound the fold by the canonical *immutable* frontier, not the selected fork's
   depth (smallest, most-correct-by-construction).** Fold a block into the overlay
   runs only when it is `≤` the ChainDb's **durable/immutable** tip (already
   `≥ k` deep on the *committed* chain), never merely `≥ maxHistory` deep in the
   volatile window of whatever fork is currently selected. `persistUpTo(durableSlot)`
   (`MultiForkUtxoSink.java:292-310`) already folds bounded by the chain store's
   durable tip; make **that the only fold path** and drop the inline
   depth-triggered fold in `applyForwardDiff` (`MultiForkUtxoSink.java:167-184`).
   Then a block on an un-committed (private/orphaned) fork is **never** folded, so a
   deep re-anchor's `truncateTo` fully reverts it (it is still a volatile layer).
   *Trade-off:* the volatile window can grow while a fork is un-committed (bounded
   by the re-anchor depth, which is exactly the orphan run bean must be able to
   discard); memory is bounded by the same k the chain store already retains. This
   is the preferred fix — it restores the invariant the no-value-undo design relies
   on rather than adding an undo path.

2. **An undo-log on the overlay (ep17-shaped, most general).** Record, per settled
   fold, the prior settled value of each key it overwrote (the base value or the
   previous run entry), keyed by fold slot; on a rollback below the folded frontier,
   replay the undo entries newest→oldest down to the target slot. Reuses the
   `LsmUtxoStore` write path (`put`/`delete`) for the inverse. *Trade-off:* extra
   durable state proportional to the fold churn within the deepest allowed
   re-anchor; more moving parts than (1).

3. **Reset-and-rebuild on a deep re-anchor (bluntest, safe).** When
   `ReorgCoordinator.reorg(..., allowDeepRollback=true)` rolls back below
   `overlay.highestFlushedSlot()`, `overlay.truncate()` the runs and re-derive the
   settled prefix from the ImmutableDB up to the ancestor before re-applying the
   branch — the live equivalent of the resync that recovers today. *Trade-off:* a
   deep re-anchor pays a re-fold cost (bounded, rare); simplest to get provably
   correct, and a good **interim** guard even if (1) lands. It also fixes the
   single-peer `SnapshotUtxoLsm.rollbackTo` no-op class (candidate (a)) if applied
   there symmetrically.

Recommended: ship (1) as the durable fix (removes the ability to fold un-committed
state at all), with (3) as an immediate belt-and-braces guard on the deep-re-anchor
seam. Whichever lands, remove `@Disabled` from the repro to gate it.

## Verification run

- `:node-app:test` with the repro's `@Disabled` removed → **FAILED** at the `X`
  assertion (output above): the funded UTxO reads `<ABSENT>`. Proof of root cause.
- Committed artifact carries `@Disabled`, so `:storage:check`/`:node-app:check`
  stay green (RCA + repro only; no production fix shipped).
