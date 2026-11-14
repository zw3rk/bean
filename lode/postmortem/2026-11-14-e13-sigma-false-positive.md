---
type: Postmortem
title: "Postmortem: E13 \"σ higher than the reference under the flood\" was a snapshot-vs-live comparison (false positive)"
---

# Postmortem: E13 "σ higher than the reference under the flood" was a false positive

- **Date:** measured 2026-10-28; closed 2026-11-14
- **Severity:** none in the product. The finding was triaged as a Tier-1 fork risk (wrong σ → wrong leader
  election) in the 2026-11-13 fork-risk triage, so it cost a deep investigation.
- **Status:** Closed, no code change. An aligned re-measurement matched on every pool.
- **Components:** the measurement method, not `LedgerStateTracker` / `IncrementalStake`

## What was reported

Epoch-40 stake on the magic-164 Leios testnet, bean versus the Haskell reference node on darwin-5: 131 of 150 pools
identical, and 19 pools higher in bean by 425–773 ADA each (11,968.978286 ADA in total). The 19 were all our flood
wallets' pools. The working theory was that flood transactions folded through certified EB closures were missing from
bean's σ fold.

## Why it was wrong

The two sides were different quantities, taken at different times:

- **bean:** `[freeze-perpool] epoch 40` is the stake snapshot frozen at the epoch boundary (2026-10-28T00:00Z). The
  label is the epoch being entered (`LedgerState.java`, the freeze logging).
- **reference:** `GetStakeDistribution2` (local-state query 811825). Consensus answers it with
  `SL.poolsByTotalStakeFraction`, which reads the **live instant stake at query time**, not a frozen snapshot. The
  query ran at 02:33Z, 2.5 h after the boundary.

During those 2.5 h the flood paid fees out of exactly those 19 pools' delegators' UTxOs (≈70k txs × ~0.17 ADA), so the
live stake was lower than the boundary mark. The signs of a time skew, which are what to look for next time:

- the per-pool excess sums **exactly** to the difference in total active stake (no stake moved between pools);
- only pools whose delegators were transacting differ, all in the same direction;
- every reference fraction divides by the circulation, not by the total active stake (live, not frozen).

## The aligned check that closed it (2026-11-14, epoch 108, under the RATE=600 flood)

Compare frozen with frozen, for the same epoch:

1. bean (darwin-2 Leios producer, needs `-Dcardano.bean.freeze.perpool=true`; the log is over 5 GB, so read a bounded tail):
   `tail -c 3000000000 ~/bean/leios/node.log | grep -a -F -e '[freeze-perpool] epoch N ' -e '[freeze-total] epoch N '`
2. reference (darwin-5), **during epoch N**: `GetStakeSnapshots` (local-state query 821480) for all pools, and take
   the **mark** value per pool and the mark total. The reference keeps only the last three snapshots, so a past
   epoch cannot be re-queried later.
3. The per-pool values must be identical.

Result: 154 of 154 pools identical; total active stake 229,229,484,715,150 lovelace on both sides.

A live-to-live comparison also works: `GetStakeDistribution2` on bean's N2C socket and on the reference at the same
tip hash (check the tip before and after; bean answers it from live stake too, `LedgerStakeQueries.java`).

## Lessons

- **Compare like with like.** A frozen snapshot is only comparable with a frozen snapshot of the same epoch, and a live
  query only with a live query at the same tip. Write down which query each side answered and at what time.
- When a divergence equals a total-stake difference exactly and touches only active wallets, suspect timing before the
  fold.
- G16 (EB closure applied after the RB's transactions in the UTxO view) was considered and ruled out as a cause: σ
  keeps its own stake index (`IncrementalStake`), and its fold applies the closure before the RB's own transactions,
  as upstream does.
