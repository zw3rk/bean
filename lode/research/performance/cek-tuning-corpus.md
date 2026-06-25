---
type: Research
title: "Idea: a real-world Plutus corpus + measurement harness for CEK tuning"
status: Idea — not scheduled
---

# Idea — real-world CEK tuning corpus + measurement harness

> **Status: captured idea, not scheduled.** No ADR yet. Promote to an ADR + plan
> when we decide to build it. Recorded 2026-06-26.

## Motivation

Phase-2 (Plutus / CEK) evaluation is the measured bottleneck of the from-genesis
soak: the same ImmutableDB reader does ~7,400 tx/s pre-Conway (no scripts) and
drops to ~1,300 tx/s in Conway — a ~5.7× cliff that is **pure CEK compute**
([ADR-0029](../../decisions/0029-parallel-phase2-soak-evaluation.md) parallelises
*around* it; this idea is about making the machine itself faster). To tune the CEK
machine **where it actually matters**, we need a representative real-world workload
and a repeatable way to measure it — not just synthetic micro-benchmarks or the
conformance corpus (which exercises correctness/coverage, not real-script cost
distribution).

## Proposed shape

1. **Capture a corpus.** Dump the last `N` blocks' Plutus scripts together with
   everything an evaluation needs — the peeled script (flat), the redeemer, the
   datum, the resolved inputs + reference inputs (the `ScriptContext` materials),
   the per-epoch cost model + protocol version — and the **expected outcome**: the
   chain's `is_valid` and, where derivable, the on-chain `ExBudget`. Persist as a
   **golden** corpus.
   - Reuse the resolution path the soak already has (`Phase2GenesisSoak` resolves
     each script tx's inputs from the carried UTxO) and the existing forensic
     dump (`-Dcardano.bean.phase2.capture`, `Phase2Validator.maybeCapture`) —
     generalise it from "first error per purpose" to "every script in the window".
   - A real-world corpus naturally over-weights the hot validators (DEXes, common
     minting policies), which is exactly the distribution we want to tune for.

2. **Replay + measure.** Run the corpus through the CEK machine collecting
   **performance** metrics (distinct from the modeled budget):
   - wall-clock per script + aggregate; CEK step counts; allocation/GC pressure;
   - **per-builtin** time and call counts (which builtins dominate — `Data` CBOR
     de/encode? `equalsData`? the BLS pairings via blst FFM? ed25519/secp256k1
     verify?);
   - time spent in FFM/native vs pure-JVM CEK;
   - environment-lookup / term-representation hot paths.
   - Home: the `benchmark` module (already JMH) for the stable micro-suite, plus a
     bulk profiling harness over the full corpus (flamegraph / async-profiler).

3. **Pin correctness while profiling.** Each golden asserts the **result +
   `ExBudget`** match (the conformance budget invariant) so any CEK tuning that
   changes a number fails loudly — we tune speed, never silently move cost.

## What this is NOT

- Not the conformance suite: that asserts the *modeled* `ExBudget` against upstream
  goldens (coverage/correctness). This measures **actual CPU/wall-clock** to find
  where to optimise.
- Not [ADR-0029](../../decisions/0029-parallel-phase2-soak-evaluation.md): that
  parallelises evaluation across cores (throughput); this makes a *single*
  evaluation cheaper (latency / per-core efficiency). They compose.

## Open questions (for when we pick it up)

- Where to source the on-chain `ExBudget` per redeemer (block witness data vs a
  Koios/oracle cross-check) for the "expected cost" golden.
- Corpus size / refresh cadence (last `N` blocks, per-network) and how to vendor it
  without bloating the repo (off-repo artifact + a manifest, like the conformance
  corpus provenance).
- Whether to profile the deployed cost model's *step/builtin* accounting alongside
  wall-clock, to see where modeled cost and real cost diverge.
