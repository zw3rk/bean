---
type: Report
title: "Session report — from-genesis turbo sync (header-pace fix, correctness fixes, and an RCA that retracted itself)"
---

# Session report — from-genesis turbo sync (2026-06-20 → 06-22)

## Objective

Speed up the trustless **from-genesis network sync** (P2P download + validate, no
CDN), then root-cause and fix every issue that surfaced — with the discipline that
each bug gets a regression test and nothing ships on faith.

## What shipped (all ff-merged to master, linear)

### 1. Header-pace fix (M8-net #31) — the headline win

The single ChainSync **header connection's peer** paced the whole sync: a live A/B
measured a slow header peer at **21 MB/s** (header-starved — `reorder=0`, pipeline
empty) vs **38 MB/s** with a fast one, on identical code; the peer was chosen
first-connectable (random). Fix: **header-peer grading + proactive migration** —
`openHeader` tries known-fast peers first (graded by the fetch scoreboard, since a
fast fetch peer is a fast header peer), and the header migrates every 50 units to a
decisively-faster (`≥1.5×`) peer, re-intersecting at the last produced point
(zero-gap). Commit `3d17d243`; pure helpers (`headerCandidateOrder`,
`shouldUpgradeHeader`) with +/- unit tests.

Measured (1 Gbit box, mainnet from genesis):

| metric | round-robin | cap=2 + curator | **header-graded** |
|---|---|---|---|
| avg store | ~31 MB/s | 35.8 MB/s | **~73 MB/s** |
| to 239 GB (settled tip) | killed ~146 m | 101 m | **55 m — 1.84×** |
| to 200 GB (settled) | — | ~88 m | **46 m — 1.9×** |
| link duty (busy) | 38 % | 45 % | **75 %** |

The pipeline signature flipped from **header-starved** (`reorder=0`) to
**store-bound** (`reorder` piles) — the header is no longer the bottleneck; the
store (UTxO fold + decode) is.

### 2. Two real bugs, found by *measurement*, fixed + regression-tested

- **Reorder-buffer orphan leak** (`a9c44800`, `Regression_hedge_orphan_reorder`):
  a Fix-B hedge race re-added an already-stored seq to the reorder buffer as a
  never-drained orphan (piled to ~1460 ≫ the 194 cap — heading for OOM). Fixed with
  a **stored-seq watermark** (`acceptDeposit`/`alreadyStored`).
- **Short-BlockFetch chain gap** (`ccae4a99`, `Regression_short_fetch_chain_gap`):
  `collectBatch` returns whatever a peer sent before `BatchDone`, so a peer serving
  a partial range (or `NoBlocks` — lacks the range / on a fork) yielded a short
  batch with no error; the worker deposited it as a stored chain **gap** (a
  chain-link violation + a lost unit). Reproduced deterministically with a bounded
  `--max` run (`stored=5994000`, `chainLinkViol=6`); a cranked-migration run with 0
  violations *falsified* the header-migration hypothesis first. Fixed by requiring
  `raw.size() == points.size()` (`fetchedAllBlocks`) → short fetch retries on
  another peer. **This made the sync correct to the true tip.**

Both were caught only because we ran and *measured* live (interim monitoring +
`jcmd` thread dumps), not from unit tests alone.

### 3. Documentation

- `lode/research/performance/from-genesis-network-sync.md` — consolidated
  network-sync report (the levers with commit + gain + safety, the A/B ladder, the
  ceilings, and a dedicated correctness/safety section).
- `lode/plan/from-genesis-sync-future-work.md` — A2 (parallel segmented header
  streams) detailed, and **why deferred**: after #31 the bottleneck moved off the
  header onto the store, and the network already *bursts* to ~line speed, so more
  header parallelism is capped until the store is scaled.

## The RCA that retracted itself (honest record)

I flagged an `inFlight=193/194` "permit over-hold" at the caught-up tip and spent
substantial effort (instrumented runs, a per-site permit ledger) to pin it. The
verdict: **it was a misread, not a bug.** That `sync-mon` field was
`availablePermits/cap` — `193/194` means **193 free, 1 held** (the single blocked
header at the live tip), a perfectly balanced caught-up state. The per-site ledger
proved the semaphore is correct throughout (`held = gap + 1` across the bulk sync,
draining to `held → 0` at a bounded clean exit with `stored=6000000,
chainLinkViol=0`). I **retracted** the earlier "cosmetic over-hold" claim (RCA-#40
and the report were based on the same misread), corrected the report, and made the
diagnostic unmisreadable — `sync-mon` now prints **`inFlightHeld`** (`= cap −
available`). Net code change from the whole RCA: that one clarity line (`dced1062`).

An OOM (`exit 137`) seen during the chase was separately confirmed
**environmental** — a shared box where another session's 16.8 GB `bean-index` soak
+ clickhouse, vs a 44 GB heap, tripped the OS OOM-killer; mitigated by running at
32 GB to coexist. Not a code leak.

## Where we are now

- **Integrated to master** (ff-merge, linear; tip `dced1062`). Several
  master-advance races from a concurrent session were handled by rebasing each
  time. **Not pushed** (origin is outward-facing).
- The from-genesis sync: ~73 MB/s sustained (store-bound), reaches the **true
  mainnet tip** correctly (`chainLinkViol=0`, full 13.576 M-block chain), with
  clear diagnostics.
- **Todo list complete** (#40–#45 resolved).

## Open follow-ups (deferred, documented)

- **Store parallelism / off-heap UTxO** — the *current* limiter and the genuine
  next throughput lever (ADR-0006/0010).
- **A2 — parallel segmented header streams** — the header ceiling-breaker; premature
  until the store is scaled and a ≥10 Gbit link makes single-peer header enumeration
  the proven gate. Scoped in `from-genesis-sync-future-work.md`.

## Lessons

- The session's biggest "open bug" was my own misreading of a diagnostic — corrected
  in the record, not papered over; the chase still produced a real improvement (an
  unmisreadable counter).
- Two genuine bugs were caught only by running + measuring live; both now have
  regressions. "Investigate, don't speculate" earned its keep (the cranked-migration
  run that falsified the wrong hypothesis before the short-fetch fix).
