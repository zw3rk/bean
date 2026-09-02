# Reconcile the affected set, not the pool

**Status:** design, not implemented. Measured 2026-09-02 on the live magic-164 producer.

## CORRECTION (2026-09-02, same day)

**The numbers this plan originally cited as reconcile cost were misread, and the causal
claim built on them is falsified.** Both corrections are recorded here rather than edited
away, because the plan may still be worth doing on other grounds.

The log line read as reconcile duration is `⚒️ [forge-readiness] the mempool was
UNRECONCILED for N ms`. That is the gap the mempool spends WAITING to be brought up to a
new block — during which the producer can neither forge nor vote, as the line itself says
— not the cost of `revalidateIncremental`. So "p50 3690 ms, p90 4586 ms, 19.5% duty cycle"
describe waiting, not work, and the derived per-transaction cost (~360 us) is meaningless.

The claim that these gaps drove the Leios inclusion oscillation is ALSO falsified, by a
control window that should have been run before the claim was made:

| window | per-seat inclusion | behind | catchup | stall | largest gaps (ms) |
|---|---|---|---|---|---|
| 16:05-16:28Z | 17% | 75 | 23 | 0 | 6401 6250 6244 5882 |
| 15:40-16:03Z | 59% | 70 | 23 | 0 | 6300 6214 6092 6063 |

Indistinguishable. Tip lag does not separate a bad inclusion window from a good one. The
earlier 14:12-14:39Z correlation was real but not diagnostic — the same signature is
present when inclusion is fine.

**Method note, the important part:** two successive hypotheses for the oscillation (the
relay subscriber cap, then reconcile tip lag) were each built from things observed DURING a
collapse, with no control window. Both died the moment one was run. Any future claim here
must present the control alongside the correlation.

## Why this may still be worth doing

`revalidateIncremental` is O(pool depth) by inspection and the pool is pinned at its 10 000
cap by the transaction flood. The owner's stated requirement is 6000 tx/s, which this design
should make the pass indifferent to. That argument stands on its own and does not depend on
the falsified measurements above.

What is NOT established: what the pass actually costs. `incrementalDropReason` is cheap by
inspection — staleness, input presence, validity interval, parent-state rules, no script
execution and no witness verification — and `applyDelta` explicitly skips validation. So the
"the pass is expensive" premise is unsupported, and the first step is to TIME the pass
directly rather than infer it from a gap.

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
