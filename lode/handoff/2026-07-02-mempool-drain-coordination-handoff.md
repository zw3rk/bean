---
type: Report
title: "Handoff — fix/leios-mempool-drain ↔ B3.4b EB-fold coordination (shared follow-sink seam)"
date: 2026-07-02
---

# Handoff — coordinating `fix/leios-mempool-drain` with the landed B3.4b EB-fold

For the teammate carrying **`fix/leios-mempool-drain`** (`MempoolPruneBlockSink`). While your branch was
in flight, the leios block-adoption B3.4b work landed on **`leios-m8`**, and it touches the **same
follow-sink seam** (`NodeFollower` + `FullNodeMain.composeFollowSink` + `BlockSink`). This note is the
pickup so your rebase merges cleanly and neither fix silently disables the other. It is a coordination
note, not a capability claim.

## Landing state
- **Your branch:** `fix/leios-mempool-drain`, based on `leios-m8` @ `13a44693e` (with your uncommitted
  `MempoolPruneBlockSink.java` + `MempoolPruneBlockSinkTest.java` WIP).
- **leios-m8 has advanced** to ~`b913d2b58` with the B3.4b EB→UTxO fold + supporting changes. Rebase
  `fix/leios-mempool-drain` onto the new `leios-m8` before landing.
- **leios-m8 status:** full `gradle test` (all modules) = **0 failures**.

## Read first
- [../plan/leios-block-adoption-milestone.md](../plan/leios-block-adoption-milestone.md) (B3.4b).
- [../research/leios/from-genesis-utxo-eb-gap.md](../research/leios/from-genesis-utxo-eb-gap.md).
- This session's B3.4b commits: `6c3dfa0a5` (capture), `718b34efc`/`b913d2b58` (docs), `6e065f9f1`
  (demo-wire consumer + fold).

## What landed that overlaps your branch
1. **`BlockSink` gained a 3-arg default** — `applyBlock(LedgerPoint, byte[], List<byte[]> ebTxBodies)`
   (default delegates to the 2-arg). This is how an adopted RB's Endorser-Block tx bodies reach the
   UTxO fold. `SnapshotUtxoLsm` + `MultiForkUtxoSink` override it; `MultiForkUtxoSink` was refactored
   (2-arg + 3-arg both delegate to a private `applyForward`).
2. **`EbFoldingBlockSink`** — a new `BlockSink` **decorator** wrapping the UTxO sink in
   `FullNodeMain`'s follow-sink composition (when `--leios-wire != none`). On `applyBlock`, it resolves
   the adopted RB's fetched EB tx bodies (by slot) and folds them via the 3-arg apply; otherwise it
   delegates the 2-arg. It **forwards** `rollbackTo` / `appliedPoint` / `realignTo` / the 3-arg apply to
   its delegate.
3. **`NodeFollower` demo path** — now runs a demo EB **consumer** (`LeiosEbFollower.followInto`,
   initiator mux 18/19) alongside the demo servers, into the same `LeiosRelayStore`
   (`demoLeiosStore != null`). This is additive + guarded; off the demo wire it is inert.
4. **`FullNodeMain`** — wraps the UTxO sink with `EbFoldingBlockSink` + a `demoLeiosStoreRef` lazy
   source, in the same block that composes the follow sink.

## Coordination — the three things to get right on rebase
1. **Expect conflicts in `NodeFollower`, `FullNodeMain` (the follow-sink composition), and possibly
   `BlockSink`.** Resolve so **both** the mempool-prune sink **and** the EB-fold decorator survive —
   they are orthogonal (one prunes the mempool on adopted blocks; the other folds EB spends into the
   UTxO). Neither should replace the other.
2. **A decorator sink MUST forward the 3-arg `applyBlock`.** If `MempoolPruneBlockSink` **wraps**
   another sink (rather than sitting as a sibling in a `CompositeBlockSink`), it must override
   `applyBlock(point, raw, ebTxBodies)` to delegate to the inner sink — otherwise, when the prune sink
   is the outer wrapper, the EB fold (which travels via the 3-arg) is silently dropped. Use
   `EbFoldingBlockSink` as the template (it forwards the 3-arg + rollback/appliedPoint/realignTo). If
   your prune sink is a plain sibling (fan-out in a `CompositeBlockSink`), the inherited 3-arg default
   is fine and no change is needed — but confirm which shape yours is.
3. **Composition order is free for correctness, but keep the UTxO sink's `appliedPoint` authoritative.**
   The follow loop uses the UTxO sink's `appliedPoint()` as the resume point (#74/#75). Any decorator
   in front of it must forward `appliedPoint`/`realignTo` (EbFoldingBlockSink does). Don't let a prune
   decorator shadow the UTxO sink's resume point.

## Verify after your rebase
- `nix develop -c gradle :node-app:test --tests "*MempoolPruneBlockSink*" --tests
  "com.zw3rk.bean.node.EbFoldingBlockSinkTest" --tests
  "com.zw3rk.bean.node.regression.Regression_leios_eb_fetch_folded_at_adoption"` — both fixes
  green together.
- Then the full `:node-app:test` + `:network-protocols:test` (both were green pre-rebase).

## Do NOT
- Do not drop the 3-arg `applyBlock` when merging a wrapping prune sink (silently disables the EB fold).
- Do not remove the `NodeFollower` demo consumer (it's the demo-wire half of B3.4b; guarded, inert off
  the demo wire).
