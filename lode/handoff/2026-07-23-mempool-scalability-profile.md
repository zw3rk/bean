---
type: Handoff
title: "Mempool scalability profiling handoff"
date: 2026-07-23
status: Ready to land
---

# Mempool scalability profiling handoff

## Landing state

- Worktree: `/Users/angerman/Projects/iohk/bean-mempool-profile`
- Branch: `mempool-profile`
- Base at recovery: `29fff1f07c68c2461efb8413f29b63946e2dad24`
- Scope: benchmark harness, measured report, and implementation plan only; no production behavior
  changed.

## Read first

- [Mempool scalability profile](../research/performance/mempool-scalability-profiling.md)
- [Mempool scalability fix plan](../plan/mempool-scalability-fix.md)
- `benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolBenchFixture.java`
- `benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolScalabilityBench.java`
- `benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolScalabilityMain.java`
- `benchmark/src/main/java/com/zw3rk/bean/benchmark/MempoolContentionMain.java`

## Accepted state

- The interrupted Claude session was recovered from
  `1bf8a833-250d-45ab-a9b1-3abdb4cc7d62` / profiling subagent
  `agent-addce2c8a615f7123`.
- The original sweep was terminated during its 250k fixture build and emitted no table. A thread
  dump showed `Mempool.admit -> refreshForgeSnapshot -> List.copyOf(accepted.values())`.
- The driver now builds each full-size fixture once, writes every row immediately, isolates the
  exact publication primitive through 250k, and records the production-path fill time separately.
- The full 10k/50k/100k sweep completed with a 250k publication row and JFR.
- A 100k contention run completed.
- `:benchmark:compileJava` and the 1k/5k smoke profile passed with `--max-workers=1`.
- The targeted 10k/50k/100k incremental-revalidate JMH GC profile completed; allocation measured
  64.10 MB, 330.91 MB, and 647.43 MB per operation.

## Evidence

Generated artifacts are under the ignored benchmark build directory:

- `benchmark/benchmark/build/mempool-scalability.tsv`
- `benchmark/benchmark/build/mempool-scalability.jfr`
- `benchmark/benchmark/build/mempool-scale-smoke.tsv`
- `benchmark/benchmark/build/mempool-scale-smoke.jfr`
- `benchmark/build/mempool-jmh-incremental.json`

Headline evidence:

- 100k ordinary admit: 0.561 ms, 846,008 B;
- 100k snapshot copy alone: 0.813 ms, 800,056 B;
- 100k fixture production fill: 84.66 s;
- 100k at-cap admit: 270 ms, 696.9 MB;
- 100k incremental revalidate: 122 ms, 657.0 MB;
- contention p99: 15 ms -> 348 ms; maximum 1.65 s; and
- JFR top CPU method: `LinkedHashMap.valuesToArray`, 37.29%.

## Blockers / pickup points

- Absolute JMH timing should be rerun on a quiescent host; an unrelated compiler workload shared the
  machine during the confirmation. Allocation results and the primary sweep are usable.
- The 250k full fixture intentionally remains unrun until WP1 removes O(N) publication from every
  seed admission.
- This branch must be rebased onto current `master`, reverified, and fast-forwarded before the
  repository split work begins.

## Next safe move

1. Run LODE index generation/check.
2. Run benchmark/check verification, commit the branch, rebase it onto current `master`, rerun the
   proportional checks, and fast-forward local `master`.
3. Start WP1 from [the fix plan](../plan/mempool-scalability-fix.md) as a separate branch.
