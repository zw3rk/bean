---
type: ADR
title: "ADR-0029: Parallel phase-2 evaluation for the from-genesis soak"
---

# ADR-0029: Parallel phase-2 evaluation for the from-genesis soak

- **Status:** Accepted — design; implementation in progress
  (`work/phase2-parallel-soak`), equivalence-gated
  ([../plan/parallel-phase2-soak.md](../plan/parallel-phase2-soak.md)).
- **Date:** 2026-06-26
- **Related:** [ADR-0027](0027-from-genesis-phase2-soak.md) (the soak this
  accelerates — same acceptance predicate, same production code path),
  [ADR-0008](0008-confine-native-access.md) (the confined FFM crypto whose
  per-call-`Arena` design makes concurrent evaluation thread-safe), and the
  **ed25519-batch settled-history rule** (`crypto-ffi-sodium` `Ed25519BatchNative`,
  [../research/performance/ed25519-batch.md](../research/performance/ed25519-batch.md)):
  the *same* `< k` boundary — a settled-history-only fast path, never the live
  volatile window.

## Context

The from-genesis phase-2 soak ([ADR-0027](0027-from-genesis-phase2-soak.md))
replays the whole settled immutable through the **production** `Phase2Validator`
and compares the recomputed `is_valid` to the chain's, over every Conway script
tx. It is **single-threaded and CPU-bound**: the replay is a sequential fold, and
each redeemer's CEK evaluation runs **inline and blocking** inside that fold
(`Phase2GenesisSoak.evaluate` → `Phase2Validator.evaluateScripts`).

The throughput profile makes the bottleneck unambiguous (preprod, the same mmap'd
ImmutableDB throughout):

| Segment | Work | Throughput |
|---|---|---|
| Byron→Babbage | fold + phase-1, **no** phase-2 scripts | **~7,400 tx/s** |
| Conway | fold + phase-1 + **CEK per redeemer** | **~1,300 tx/s** |

Same disk, same reader — the ~5.7× cliff at the Conway boundary is **pure CEK
compute**, not I/O. The fold itself is cheap; the inline evaluation dominates the
wall clock (~3.5–4 h for one preprod run, and far more for the all-era **G5**
soak). Re-running the soak is the inner loop of every cost-model RCA cycle, so its
wall clock is a direct tax on iteration speed.

## Decision

**Decouple phase-2 evaluation from the sequential fold.** Keep the fold sequential
— it does input *resolution* and UTxO *state advancement*, both cheap — and run the
CEK *evaluations* on a bounded worker pool, concurrently **within and across
blocks**.

### Why this is correct (the settled-history invariant)

This is sound **only because the soak replays settled history** (`< k`, immutable),
and it rests on two facts:

1. **Each evaluation is a pure function** of `(tx, its resolved inputs +
   reference inputs, the per-epoch cost model, the protocol version)`. It reads
   those and returns an `ExBudget`/verdict; it writes no shared state. Two
   redeemers' evaluations never depend on each other's *result* — independent
   within a block and across blocks.
2. **The fold advances state on the _chain's_ recorded `is_valid`, not on our
   recomputed verdict.** On a settled block we already know which inputs were
   consumed (regular on `is_valid=true`, collateral on `false`), so the fold never
   waits for an evaluation to finish to make progress. It races ahead resolving
   inputs and *packaging work*; the evaluations trail behind on the pool.

Because the per-divergence counters (`match` / `dangerous` / `safeDirection` /
`threw`) are **commutative sums**, the totals are **order-independent** — identical
to the sequential run by construction. This is the same philosophy as turbo sync
and the ed25519 batch fast path: trust settled truth, double-check it in bulk.

**Boundary (non-negotiable):** valid **only** for settled history. The live
volatile window (`< k` from the tip) must validate **sequentially**, on its *own*
recomputed `is_valid` (it is *deciding* validity, not double-checking it). This
mirrors the ed25519-batch rule exactly. The soak is 100% settled history, so it is
fully eligible; the production follow path (`FullNodeMain`) is untouched.

### Thread-safety (audited, not assumed)

The eval path is thread-safe by construction:

| Component | Finding |
|---|---|
| `Phase2Validator.evaluateScripts`, `CekMachine.evaluateWithinBudget` | `static`, value-returning — no instance state |
| `Phase2Validator.CAPTURED` (forensic capture) | `ConcurrentHashMap.newKeySet()` **and** gated behind `-Dcardano.bean.phase2.capture` (off in the soak) |
| BLS12-381 / ed25519 / secp256k1 / blake2b FFM (`crypto-ffi-sodium`) | every native call uses a **per-call `Arena.ofConfined()`**; only the one-time symbol lookup uses the read-only `Arena.global()`. No shared mutable scratch segment. |

And a **belt-and-suspenders empirical gate** so we never trust a parallel number on
static analysis alone (see Plan): a regression drives the same blocks through the
sequential and the parallel mode and asserts **identical** totals.

### Design

- **Opt-in toggle** `-Dcardano.bean.phase2.parallel=N`. Unset or `0` ⇒ today's
  exact sequential path, unchanged (so all existing tests and behaviour are
  untouched); `N > 0` ⇒ a fixed pool of `N` workers.
- At each script tx the fold **freezes a small resolved snapshot** — the
  `(input → UtxoEntry)` entries for exactly the keys this tx references
  (`inputs ∪ referenceInputs ∪ collateral`, a harmless superset), captured from the
  evolving `working` map *now* — and packages an **immutable `Phase2Task`**
  (`tx`, `witnessSet`, `epochParams`, `protocolMajor`, chain `is_valid`, frozen
  snapshot). The task is independent of the still-evolving fold state.
- The task is submitted to a **bounded `ThreadPoolExecutor` with
  `CallerRunsPolicy`** — when the queue is full the fold thread runs the task
  itself, giving natural backpressure and bounded memory while preserving
  correctness.
- Workers evaluate + classify into **`LongAdder`** counters. The driver
  **drains** the pool (`shutdown` + `awaitTermination`) before the summary reads
  the counters.

## Consequences

- **~4–6× on the Conway phase-2 portion** (Amdahl-capped by the still-serial fold
  and by box contention), turning the inner RCA loop from ~hours to ~tens of
  minutes — and a larger absolute win for the all-era **G5** soak.
- The soak stays a reusable, CI-able artifact running the **production**
  `Phase2Validator`; parallelism changes *scheduling*, not *what is computed*
  (proven by the equivalence gate).
- **No change to the production node.** This is a soak-harness concern; the live
  follow path validates sequentially on its own verdict.
- **Risk:** an undiscovered `static` mutable in the eval path (a cache/buffer)
  would race. Mitigated by the audit above **and** caught empirically by the
  equivalence regression before any parallel number is trusted.

## Alternatives considered

- **A global `OutRef → TxOut` index + fully fold-free parallel eval.** Cleaner in
  theory, but it duplicates state the fold already maintains and costs more memory
  at genesis scale. The fold is already fast, so *decoupling eval* is the
  lower-risk, smaller change. (Revisit if the off-heap genesis-scale UTxO makes a
  precomputed index cheap.)
- **Parallelize the fold itself.** Impossible — the UTxO fold is an inherently
  sequential dependency (block N+1 spends block N's outputs).
- **Leave it sequential.** Acceptable for a one-off preprod run; untenable as the
  all-era G5 soak and the repeated RCA cycles make wall clock the binding
  constraint.
