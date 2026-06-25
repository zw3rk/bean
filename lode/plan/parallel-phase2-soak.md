---
type: Plan
title: "Plan: parallel phase-2 evaluation for the from-genesis soak (ADR-0029)"
---

# Plan — parallel phase-2 soak evaluation

Implements [ADR-0029](../decisions/0029-parallel-phase2-soak-evaluation.md):
decouple the CEK evaluation from the sequential fold of the from-genesis phase-2
soak ([ADR-0027](../decisions/0027-from-genesis-phase2-soak.md)) so it stops being
single-threaded CPU-bound, **without changing the result** (equivalence-gated).

Branch: `work/phase2-parallel-soak` (off `work/koios-per-epoch-costmodels`, so it
carries the G2.8 exact per-epoch cost models).

## Increments

### P1 — opt-in toggle + task type (no behaviour change when off)
- `-Dcardano.bean.phase2.parallel=N` (unset/`0` ⇒ today's sequential path,
  byte-for-byte unchanged; `N>0` ⇒ pool of `N`). Thread it from
  `GenesisReplayMain` into `Phase2GenesisSoak`.
- Define an **immutable** `Phase2Task`: `tx`, `witnessSet`, `epochParams`,
  `protocolMajor`, chain `is_valid`, and a frozen
  `Map<Transaction.Input, UtxoEntry>` snapshot.

### P2 — resolve-then-submit in the fold
- In `checkConwayBlock`, when parallel is on, replace the inline
  `evaluate(bt, working, …)` with: build the frozen snapshot for
  `inputs ∪ referenceInputs ∪ collateral` (looked up from `working` **now**),
  package a `Phase2Task`, submit to the pool. Output application + the
  fold-ordered counters (`conwayBlocks`) stay on the fold thread.
- Counters that workers touch (`matched`, `dangerous`, `safeDirection`, `threw`,
  `conwayScriptTxs`, `redeemersEvaluated`) become `LongAdder`.

### P3 — bounded pool + drain
- `ThreadPoolExecutor`, fixed `N` threads, **bounded queue + `CallerRunsPolicy`**
  (backpressure, bounded memory).
- A `close()`/`awaitQuiescence` the `GenesisReplayMain` driver calls after the
  last chunk, before `printSummary` reads the counters.

### P4 — equivalence gate (the trust anchor) — REQUIRED
- `Regression_phase2_parallel_equivalence`: drive the **same** constructed
  script-bearing Conway blocks through a **sequential** and a **parallel** (`N=4`)
  `Phase2GenesisSoak`; assert **identical** `{matched, dangerous, safeDirection,
  threw, conwayScriptTxs, redeemersEvaluated}`.
- Must include a block with **multiple script txs** and an **intra-block
  dependency** (a later tx spending an earlier tx's output) to exercise the
  frozen-snapshot resolution.
- Confirm there is no `static` mutable cache/buffer in `CekMachine` /
  `ScriptContextBuilder` / `CostModel` (grep; the audit in ADR-0029 covers the
  rest). If one exists, fix it (per-eval or synchronized) — it is the only thing
  that could break equivalence.

## Verification

- New regression + all existing `Phase2GenesisSoak`/replay tests green:
  `nix develop -c gradle --no-daemon :node-app:test`.
- UPLC conformance still 999/999 (the eval path is unchanged in *what* it
  computes).
- google-java-format on changed files; Apache-2.0 headers; no AI trailers.

## Acceptance / done

- Equivalence regression passes (parallel totals ≡ sequential totals).
- A full preprod from-genesis soak with `parallel=N` produces the **same** count
  as the sequential G2.8 run (the golden number) at a materially lower wall clock.
- The parallel mode becomes the default driver for the all-era **G5** soak.

## Out of scope

- The live follow path (sequential, validates on its own verdict — the `< k`
  boundary of ADR-0029).
- A precomputed global `OutRef → TxOut` index (the ADR's deferred alternative).
