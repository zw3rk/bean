# Reconcile by the confirmed set, not the pool

**Status:** designed, not implemented. 2026-09-02.
**Motivates:** the leios signing ceiling — see
`lode/reports/2026-09-01-leios-signing-root-cause-self-inflicted-flood.md`.

## The problem, measured

Per-block reconciliation is O(pool) and does almost no useful work:

```
REVALIDATE(incremental) kept=10000 dropped=0 (full=true) noopVerdicts=8 shadowDiv=0
```

At depth 10000 that pass costs 2.8-4.5 s. The Leios vote window is 4 slots =
4000 ms, so the pass is wider than the window it has to fit inside: the producer
is forge-blind, its tip is not the announcing RB when the vote gate fires
(`tip-not-announcer`), and both the vote and any leader slot inside the window
are lost. Proven by natural experiment on one build and flag set: depth 10000 →
378 windows across 354 blocks; depth 0 → **0 windows across 49 blocks**.

R1's no-op fast path (`-Dcardano.bean.mempool.reval.noop`) is armed and sound
(`shadowDiv=0`) but **never fires in steady state** — `noopVerdicts` froze at 8
across 31 consecutive full passes. `reconciliationIsNoOp` requires a block that
confirms *nothing held*; when this node is the network's transaction source,
every block confirms held transactions, so the predicate is false by
construction.

## Where the cost actually is

`pruneConfirmed(ids, slot)` is already cheap in its removal loop — O(|ids|)
`removeAccepted` calls. **All** the O(pool) cost is the `revalidate()` that
follows it, which builds one fresh overlay over the whole held set.

So the target is not the removal. It is skipping the rebuild when the block's
effect on the held set is bounded.

## Design

Replace the binary `reconciliationIsNoOp` with a three-way verdict:

1. **NO-OP** — nothing held is touched. Today's R1 fast path, unchanged.
2. **BOUNDED** — the only disqualifiers are (a) the block confirms held txs
   and/or (b) it spent inputs held txs read, *and* the affected closure is small
   relative to the pool. Take a new bounded path.
3. **FULL** — anything else (account/cert/gov relevance, a TTL or validity
   bound tripping, a slot regression, an unbounded closure). Today's full pass.

### The bounded path

- Affected roots = confirmed-and-held ids, plus held txs reading a block-spent
  input. Both are O(|ids| + |spends|) via `accepted` and `watchedInputRefs`.
- Dependent closure = transitive readers of those roots' outputs, walked through
  `watchedInputRefs`. Bounded; abort to FULL past a closure-size cap.
- Remove exactly the closure, undoing **exactly** its overlay contributions.

### The one hard part

Undoing a removed tx's overlay contribution — its input tombstones and produced
outputs — without a full rebuild. **Do not hand-roll this.** I6's
`admitWithEviction` already journals overlay contributions so a rejected
candidate restores the overlay bit-for-bit; reuse that journal. This is the
whole risk of the change: get it wrong and a spent output is resurrected, which
is a consensus fault, not a performance regression.

Soundness rests on the same argument I6 and R1 both use: the overlay's base is
the LIVE view, so the block's spends and produces are already visible through
it; the overlay layers only the held txs' own contributions.

### Why the workload makes this worth it

The observed generator runs `BRAID=0` — "independent one-in one-out dust
spends", deliberately unchained. So the dependent closure is typically **empty**
and the bounded path degenerates to "drop exactly the confirmed ids". That is
the common case on this network, and it is the cheapest case to get right.

## Rollout

Default **OFF** behind its own flag (e.g.
`-Dcardano.bean.mempool.reval.confirmedSet`), exactly as R1 and I6 shipped.
Reuse R1's shadow-verify (`revalShadowEvery`): run the honest full pass on every
Nth bounded verdict and count disagreements. `shadowDiv` must stay 0 — it is a
soundness alarm, and `489144bba` now surfaces it on the `REVALIDATE` line.

## Tests to write first (red before green)

1. A block confirming held txs with **no dependents** takes the bounded path:
   pool loses exactly those, every survivor is untouched, `revalidationPasses`
   does not advance.
2. A block confirming a held tx **with** a dependent drops the whole closure and
   nothing else.
3. A block spending an input a held tx reads drops that tx (BadInputsUTxO) via
   the bounded path.
4. Any account/cert/gov-relevant held tx forces FULL — never bounded.
5. A closure past the cap aborts to FULL rather than walking far.
6. Shadow verify agrees with the full pass across a randomised block/pool
   matrix — `shadowDiv == 0`.
7. The existing partition invariant still holds: every `pruneConfirmed` advances
   exactly one of {passes, noopVerdicts, boundedVerdicts}.

## Explicitly not the fix

- Lowering `mempool.txcount` — a workaround; also makes the pool reject or churn
  rather than reconcile cheaply.
- Lowering `maxAgeSlots` — the 2026-08-29 sawtooth; drops legitimate txs.
- Re-deriving an O(1) shed — **I6 already exists, is armed, and works.**
  Admission is not the problem.
