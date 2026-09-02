# Reconcile the affected set, not the pool

**Status:** design, not implemented. Measured 2026-09-02 on the live magic-164 producer.

## Why this matters now

A Leios certificate freezes the instant a node's verified stake first crosses tau
(`LeiosVoteState.hs` `psCert`), so vote inclusion is a sub-second arrival race inside a
4000 ms window. Measured on darwin-2:

| quantity | value |
|---|---|
| vote window | 4000 ms |
| mempool reconcile, p50 | 3690 ms |
| mempool reconcile, p90 | 4586 ms |
| reconcile duty cycle | 19.5% of wall clock |
| passes exceeding half the window | 100% |
| closure wait (announce seen -> closure held), p50 | 2692 ms |

The reconcile runs to the same scale as the entire vote window, and the closure wait —
the dominant term in our cast latency — overlaps its distribution. The owner's
requirement is 6000 tx/s, which this design must not merely survive but be indifferent to.

## What it costs today

`Mempool.revalidateIncremental()` (ledger-conway) rebuilds the overlay and makes ONE FULL
PASS over every held transaction in arrival order, calling `incrementalDropReason(...)`
— a phase-1 validation — and `applyDelta(...)` per survivor. That is O(pool depth), and
the pool is pinned at its 10 000 cap by the transaction flood.

Measured over one 40 MB log window: 2250 passes at 8100–10 000 held transactions each,
against 4850 traced drops = **2.2 drops per pass**. That trace is throttled for relayed
transactions (`relayedDropTraces.due()`), so it is a LOWER BOUND; the `kept` sequence
shows hundreds leaving on some passes, though those deltas also absorb new admissions.
The conclusion survives either reading: the great majority of each pass re-derives
verdicts that did not change.

Per-transaction cost is ~360 us at depth 10 000, consistent with the independently
measured 127 ms to validate a ~1200-transaction EB closure (~106 us/tx).

## The design

A held transaction's verdict can only change for a bounded set of reasons. Enumerate them
and revalidate only the transactions each reason can reach:

1. **Its inputs were consumed by the new block.** Reachable from the block's spend set via
   the input index — O(block), not O(pool).
2. **It depends on a held transaction that just dropped.** A cascade over the
   producer/consumer edges among held transactions, seeded by (1). Bounded by the size of
   the affected component, which the measurement says is small.
3. **It expired.** Validity intervals are known at admission, so expiry is a
   priority queue keyed on the upper bound — pop while `expiry <= now`, never a scan.
4. **Protocol parameters changed.** Rare, and legitimately invalidates every verdict:
   fall back to the current full pass on a pparams change only.
5. **Its reward-account drain is no longer covered.** The `beginAccountsPass` overlay
   already models this; the affected set is transactions touching accounts the block or a
   dropped transaction altered.

Everything outside the union of (1)-(5) keeps its verdict untouched.

## What must not regress

The current pass is correct in a way a naive incremental version would break, and the
existing comment says so: *a survivor's verdict depends on which OTHER held transactions
survive, not only on the chain's accounts version*. The cascade in (2) is exactly that
dependency, so it must be computed transitively to a fixed point, not one level deep. A
test must pin a chain A->B->C where dropping A drops both B and C.

Ordering must also hold: the pass currently walks `accepted` in arrival order so a
descendant resolves against its ancestor's applied delta. An affected-set pass must
process its members in the same relative arrival order.

## How to verify

- Keep the full pass available behind a flag and run BOTH for a soak, asserting the
  resulting held sets are identical. This is the shadow-comparison pattern already used
  for `reval.shadow`, and it is the only sound way to land this: a divergence is a
  correctness bug, not a performance regression.
- The reconcile duration distribution is already logged (`reconciled for N ms`); success
  is that distribution becoming independent of `kept`.

## What this does NOT claim

It does not claim to fix vote inclusion. The closure wait (p50 2692 ms) overlaps the
reconcile distribution, which is suggestive, but the causal link is unproven — the
`VTRACE` per-hop records and the `seen2closure` decomposition deployed 2026-09-02 are
what would establish it. Reducing reconcile cost is justified on its own terms by the
6000 tx/s requirement.
