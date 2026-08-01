---
type: Plan
title: "Leios fork recovery — plan of attack"
date: 2026-08-01
---

# Leios fork recovery — plan of attack

Derived from three independent RCA passes; evidence in
[lode/research/leios/eb-park-cascade.md](../research/leios/eb-park-cascade.md).

## Framing

Two defects compose into a ratchet. Fixing either alone leaves the producer
fragile; fixing them in the wrong order leaves it wedged.

- **F (fork factory)** — Gate B ENFORCE parks a CertRB, pinning the adopted tip
  while the forge keeps appending. Chain = network prefix + own blocks.
- **T (fork trap)** — on the next boot, `fallbackStart` is the volatile tip, so
  every peer whose common ancestor is below it is **permanently banned**, and every
  recovery gate degenerates to fail-open because `candidateTips` is empty.

T is the reason a fork is terminal. F is only one of several things that can
*create* one (a crash mid-reorg, a self-forge on a stale parent, and a network
orphan of our own block all do it too). **So T is the higher-value fix**, and it
is the one that makes the node survivable without operator resyncs.

Already done (2026-08-01): Gate B → MONITOR on darwin-2
(`darwin2-ops-20260801T052459Z`) + resync from genesis. Node is at the network tip,
adopting from multiple peers, 0 parks, 0 divergence. **That is mitigation, not a
fix** — it removes F's *cost*, not T, and not the seed.

## Ordering

```
P0  stop the bleeding (DONE)      → node healthy on Musashi
P1  T: un-ban + re-seed           → forks stop being terminal
P2  F-seed: the seen-tx set       → Gate B stops false-rejecting
P3  F-cost: park must not pin     → enforce can be re-enabled safely
P4  hardening + re-enable enforce
```

Each phase is independently shippable and independently verifiable. **Do not
re-enable `-Dcardano.bean.leios.eb.enforce=true` before P4.**

---

## P1 — the fork trap (highest value)

**Change 1a — do not ban on a descending-but-below-seed anchor.**
`MultiPeerFollower.java:3519-3521` currently returns the same `false` as the
genuinely-adversarial cases, and `:3447-3453` turns that into a permanent ban. But
the offered-points gate at `:3431-3439` has *already proved* the anchor is a point
bean itself offered, and `:3511-3514` proves it is a stored block on our chain. An
anchor below the seed is therefore not evidence of a foreign chain — it is evidence
that **bean** is on the wrong fork.

Make `fastForwardToAnchor` tri-state: `OK` / `NOT_OURS` (→ ban, unchanged) /
`BELOW_SEED` (→ no ban; re-derive the validator by folding stored headers from the
chain start to the anchor, which is exactly the walk the snapshot-seed branch at
`:3525-3548` already performs).

**Change 1b — seed from the settled tip, not the volatile tip.**
`FullNodeMain.java:3324`: use `chainDb.settledTip()` (`ChainDb.java:1054`) instead
of `chainDb.tip()`, restoring the invariant `fast-restart-rca.md:260-274` relies on.
A self-forged volatile tip can then never become the ban floor. One line.

**Change 1c — the missing quorum escape.** Mirror `failOpenOrBan`
(`:3781-3823`): count distinct peers whose intersection lands strictly below our
tip; at ≥ quorum on the *same* ancestor, log loudly, `unban()` them, and arm the
existing re-anchor path with that ancestor, bounded by k as today. On boot E this
would have fired within seconds with 8 distinct peers agreeing.

**Must not break (#52).** The offered-points gate stays untouched — bean still only
anchors on a point it offered. Re-seeding must fold **real stored headers** into a
fresh `PeerHeaderValidator` and keep `foldReachedAnchor`'s gapless assertion; never
seed a validator at a point it did not fold to (that would re-open #78). Un-banning
buys the right to *look*, never to skip validation: the suffix still goes through
`CandidateFragment.extend` (full Praos/KES/VRF) and the k-bound.

**Tests (red first).** A `MultiPeerFollower` harness with a chain store holding a
2-block private fork and a peer offering the common ancestor:
`Regression_fork_below_seed_does_not_ban` (peer registers, no ban),
`Regression_foreign_chain_still_bans` (the `NOT_OURS` case is unchanged),
`Regression_quorum_reanchor_off_private_fork` (≥N peers ⇒ re-anchor, ≤ k deep).

---

## P2 — the Gate B seed

**Change 2a — thread the seen-tx set through Gate B and the fold.**
`LeiosEbValidatingGate.computeVerdict:169` must skip transactions an earlier
certified EB already folded, exactly as `LeiosEbApplicator.java:86` does
(`if (reuse.seen(ref.txHash())) continue`) — which its own Javadoc at `:45-47`
already claims it mirrors. Mirror the same skip in
`UtxoBlockDiff.applyEndorserTx:148` so a re-referenced tx cannot re-`Present` an
output that was spent in between.

**Change 2b — stop swallowing decode failures.**
`LeiosEbValidatingGate.java:185-191` must count and log skips. A closure entry the
gate skips but the fold applies is a guaranteed false-reject, and today it is
invisible.

**Change 2c — align the decoders.** The gate decodes with `DijkstraTx`, the fold
with `ConwayTx`; they disagree on arity and on the 4-element `is_valid=false` form.
Pick one path for both.

**Tests — synthetic ground truth, no oracle** (CLAUDE.md §"Synthetic ground truth"):

- `Regression_gateb_reref_across_ebs` — settled `G#0`; chain `T1: G#0→T1#0`,
  `T2: T1#0→T2#0`, `T3: T2#0→T3#0`. EB k references `[T1,T2]`, EB k+1 references
  `[T2,T3]` (the legal overlap `LeiosSeenTxSet` exists for). Drive announce/CertRB
  pairs through the **production** `EbFoldingBlockSink` + `LeiosEbValidatingGate` in
  ENFORCE. Assert both fold, and the final handle has `T3#0` present with
  `G#0/T1#0/T2#0` absent. **Fails today** with `input not found in UTxO: T1…#0` —
  the exact production string.
- `Regression_gateb_fold_skip_parity` — a 4-element `is_valid=false` tx plus a tx
  spending its collateral-return in one closure; assert the set the gate applied
  equals the set the fold applied. Fails today.
- `Regression_gateb_closure_hash_binding` — two EBs at the same announce slot,
  certify the second, assert the gate validated the certified one. Fails today
  (`txsForSlot` returns the first).

---

## P3 — a park must never pin the tip

**Change 3a — bind the closure to the certified EB hash.**
`EbFoldingBlockSink.obtainClosure:441-445` must resolve by `(announceSlot, ebHash)`;
add `LeiosRelayStore.txsForPoint(DemoPoint)` beside the slot-only `txsForSlot:167`,
and prefer `LeiosProducerService.ebTxsForEbHash:598`. A slot-only fallback must log
loudly.

**Change 3b — make the memo base-aware.** Key
`LeiosEbValidatingGate.memo` on `(ebHash, base identity)`, or simply do not memoize
non-`FOLD` verdicts. A `PARK` must never outlive the base it was computed against.

**Change 3c — short-circuit the deterministic park.** For a verdict that cannot
change while the node is blocked on that block (closure bytes fixed, base frozen),
do not burn the 120 s window to reach the same body-only fold. Retry only where the
verdict is genuinely transient (a closure still being fetched — and closure-fetch
misses were 0 in the incident).

**Change 3d — gate the settled-replay path.** `EbFoldingBlockSink` should override
`applyDecoded` rather than letting `BlockSink.java:61-63` route boot
`ParallelSettledReplay` to the ungated 3-arg pass-through at `:390-392`.

---

## P4 — hardening, then re-enable enforce

- `CandidateRegistry.ban` gets a TTL, so any residual mis-ban self-heals.
- Split the `:3450` message so the four `false` returns are distinguishable live.
- Check the return of `chainDb.rollbackTo` at `ReorgCoordinator.java:159` and fail
  loud instead of logging a rollback that did not happen.
- Move `healUnappliedLocalBlocks`/`sink.rollbackTo` (`:119`/`:121`) inside the try.
- Log the `durableSettledFrontier` value — it was needed and unavailable.
- Re-enable `-Dcardano.bean.leios.eb.enforce=true` only after P2/P3 are green **and**
  a synthetic enforce soak over settled history with injected duplicate/out-of-order
  re-delivery shows 0 false-rejects (CLAUDE.md §"Synthesize soaks").

## Verification gates

| phase | gate |
|---|---|
| P1 | 3 regressions green; a from-genesis leios run that survives a deliberately induced 2-block private fork without an operator wipe |
| P2 | 3 regressions green; `:node-app:test` + `:consensus:test` green |
| P3 | park-window regression: a deterministic reject folds body-only immediately, a transient one still retries |
| P4 | synthetic enforce soak, 0 false-rejects; then flip on darwin-2 and watch 24 h |

## Explicitly out of scope

Whether any rejected EB was *genuinely* invalid. Certification on a `trustNoVerify`
net proves availability, not validity, and bean's own vote path does no phase-1
validation — so neither "the network accepted it" nor "bean voted for it" settles
it. P2's tests make the question moot for the re-reference class.
