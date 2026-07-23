---
type: Plan
title: "Mempool scalability fix: shared snapshots, affected-set revalidation, and short commits"
date: 2026-07-23
status: Proposed
---

# Mempool scalability fix

## Objective

Make a 100k-250k held-transaction mempool operationally boring:

- normal admission cost must not grow linearly with the held count;
- a block that affects no held transaction must not scan or decode the whole pool;
- shedding one transaction must not replay all survivors;
- forge reads remain lock-free and consistent;
- rejection, local-origin protection, dependency cascade, rollback re-admission, and full ledger
  validation remain byte-for-byte correct.

The measured basis is
[mempool-scalability-profiling.md](../research/performance/mempool-scalability-profiling.md).

## Decision

Implement four work packages in order:

1. replace the flat copy-on-write forge snapshot with a structurally shared append representation;
2. make the held-set overlay and revalidation dependency-indexed;
3. move count/byte-cap eviction onto those indexes without weakening atomicity; and
4. split transaction-intrinsic validation from the short state-dependent commit.

Do not start by adding an ingest queue, raising the cap, or publishing a time-stale flat snapshot.
Those approaches hide load or move it to another thread without removing the O(N) work, and a stale
post-removal forge view is unsafe.

## Invariants

Every work package must preserve these properties:

- `forgeSnapshot()` never waits for a mempool writer.
- A published snapshot is immutable and internally consistent.
- After a destructive commit, the published view contains no removed transaction.
- A rejected candidate changes no held membership, overlay state, byte count, age, origin, drained
  buffer, or published view.
- A local-origin transaction is never selected or cascade-dropped merely to admit a relayed
  candidate.
- Arrival order remains the forge/diffusion order.
- A descendant cannot survive a removed parent.
- A pparams change still runs the full ledger-validation rebuild.
- Randomized equivalence against the current reference implementation is the correctness oracle;
  performance assertions are separate.

## WP0 — keep the profile as a regression gate

Land the benchmark module changes first. Preserve:

- sizes 10k, 50k, 100k, and 250k;
- exact per-operation time and thread allocation;
- incremental row output, so an interrupted large run retains evidence;
- the exact flat-copy primitive as a historical baseline;
- a drift-free JMH path with `-prof gc`;
- a deterministic two-thread contention driver; and
- optional JFR.

Add a quiescent-host runner that records the git SHA, JVM, heap, CPU, and command line beside the
TSV/JSON. Keep long profiles manual; CI should run 1k/10k smoke sizes and correctness tests.

Acceptance:

- benchmark compile and 1k/10k smoke pass with `--max-workers=1`;
- no benchmark operation silently changes the requested starting size; and
- a killed driver leaves a header plus every completed row.

## WP1 — structurally shared lock-free forge publication

### Representation

Introduce an immutable `PublishedMempool`/`ChunkedTxList` state rather than materializing one flat
list on every append.

A practical first implementation:

- sealed immutable chunks of 1,024 `Tx` references;
- one immutable tail chunk copied on append;
- the sealed-chunk spine copied only when a tail is sealed; and
- a custom immutable `List<Tx>` view with O(1) indexed access and a chunk-aware iterator.

Appending normally copies at most 1,024 references instead of N. Sealing a chunk copies the
`N / 1024` chunk references once per 1,024 appends. A destructive change may rebuild the chunked
state in O(N); that cost is paid for the uncommon operation that actually invalidates membership,
not for every successful ingest.

Track local-origin publication separately. Relayed admission must not execute
`Set.copyOf(localOriginIds)` when the origin set did not change. Either:

- give local-origin state its own version and republish only on a local-origin mutation; or
- publish origin alongside each chunked entry and have the lock-free provider consume the same
  published state.

The second option gives the strongest cross-field consistency. Keep the existing public APIs as
adapters until all consumers have moved.

### Safety tests

- reader/writer stress: a lock-free reader continuously iterates while writers append, remove, and
  rebuild; every observed view is immutable, ordered, duplicate-free, and self-consistent;
- destructive publication: immediately after remove/prune/revalidate returns, no reader can obtain
  the removed id from the new published state;
- append publication: every successful append is visible in the state published by that commit;
- local-origin state and transaction membership are from the same published version; and
- existing forge, TxSubmission2, N2C monitor, and relaxed-local tests remain green.

### Performance gate

On a quiescent host:

- append-publication allocation at 250k is below 32 KB and has no positive N slope beyond chunk
  boundary noise;
- `admit-fits` at 10k/50k/100k/250k stays within 2x across the size axis after subtracting
  transaction validation; and
- `LinkedHashMap.valuesToArray` disappears from the normal-admit JFR hot path.

If 1,024-reference tail copies are still material, use a small persistent-vector spine. Do not
return to a flat copy or weaken destructive publication.

## WP2 — affected-set revalidation and an incrementally maintained overlay

### Indexes

Maintain explicit state for the dependency graph:

- input -> held transaction that spends it;
- produced output -> producing held transaction and decoded `UtxoEntry`;
- transaction -> parent ids and child ids;
- transaction -> its spent inputs and produced outputs;
- expiry/invalid-hereafter -> transaction ids in deadline order; and
- first-admission slot -> transaction ids when TTL is enabled.

Replace replay-derived `working` state with a layered indexed view:

1. a held-spent input resolves to absent;
2. a held-produced, unspent output resolves from the decoded produced-output index; and
3. otherwise resolve from the live base.

Admission adds one transaction's input/output delta. Removal walks the affected descendant closure
and reverses each delta. The overlay no longer needs an N-transaction replay to become correct.

### Adoption interface

Extend the prune/adopt handoff to provide the inputs spent by the adopted block/chunk, not only its
transaction ids. `MempoolPruneBlockSink` already decodes block transactions and is the correct place
to accumulate this set across a reorg batch.

For one adopted chunk:

1. remove directly confirmed held transaction ids;
2. seed the affected queue from held transactions spending block-spent inputs;
3. cascade through the child index;
4. add transactions whose validity/TTL deadline has passed;
5. reverse only those deltas; and
6. publish the resulting destructive snapshot once.

A no-drain/no-conflict block should do O(block inputs + expired count), not O(mempool).

### Correctness oracle

Keep a test-only reference rebuild. Use jqwik-generated held DAGs, base-UTxO changes, validity
intervals, pparams transitions, multi-block batches, rollbacks, and drained re-admission. After each
operation compare:

- ordered held ids;
- byte count;
- local-origin membership;
- resolvability of every input/output touched by the scenario;
- drained buffer behavior; and
- admission verdict for the next generated candidate.

### Performance gate

At 100k:

- no-drain/no-conflict prune: under 5 ms and under 10 MB allocated;
- one directly affected independent transaction: cost independent of N;
- a dependency chain of length K: time/allocation proportional to K, not N; and
- a pparams-change full rebuild remains allowed to be O(N), is explicitly labeled, and is not used
  on ordinary adoption.

## WP3 — dependency-safe O(affected) shedding

The current tx-count cap uses a scratch replay to guarantee atomicity. Preserve the guarantee with
the WP2 graph instead of replaying N survivors.

Before committing:

1. validate the candidate against the current indexed view;
2. compute the candidate's held ancestors;
3. choose oldest non-local victims outside that ancestor set;
4. reject any victim whose descendant closure contains a local-origin transaction;
5. compute the complete removal closure and freed bytes/count without mutation;
6. ensure the candidate still resolves in the proposed state; and
7. commit the removal deltas plus candidate delta atomically under the state version.

If no safe closure exists, reject the candidate without mutation. This retains the current
decide-then-commit rule and local-origin promise.

Acceptance:

- all POOL-01 and tx-count-cap regression tests pass;
- generated DAG tests prove rejection leaves state byte-for-byte unchanged;
- at-cap admission at 100k is under 5 ms and under 10 MB for an independent one-victim case; and
- cost scales with the removed dependency closure, not the survivor count.

Keep the deployed cap conservative until WP3 lands. It remains an emergency memory bound, not a
throughput controller.

## WP4 — shorten the monitor-held admission phase

After WP1-WP3 remove the large N-dependent critical sections, split admission:

1. outside the state lock: envelope decode/canonicalization, tx id, size, witness verification, and
   transaction-intrinsic checks;
2. inside a versioned read/decision: input resolution, parameter/current-slot checks, and
   construction of an immutable `AdmissionDelta`; and
3. short commit: if the state version is unchanged, apply the delta and publish; otherwise retry the
   state-dependent decision, never the intrinsic crypto.

Do not let validation mutate the live overlay before the verdict. The delta must be pure so retry
and rejection are naturally state-preserving.

Use a dedicated lock rather than method-wide `synchronized` only if it makes ownership explicit;
changing lock syntax by itself is not a scalability fix.

Contention acceptance at 100k:

- ingest p99 with an adopt storm is less than 2x ingest-only p99;
- no single wait attributable to adoption exceeds 50 ms for a no-conflict block;
- adopt throughput with ingest is at least 90% of the ingest-free reference; and
- Java Flight Recorder shows no long monitor hold containing whole-pool replay or Ed25519 work.

## Sequencing and rollout

1. Land WP0 alone.
2. Implement WP1 behind no runtime flag if equivalence/stress tests are exhaustive; otherwise add a
   temporary old/new publication mode for one release.
3. Rerun the full 10k-250k operation sweep. The first 250k production-path fixture becomes a WP1
   acceptance artifact.
4. Implement WP2 with a test-only reference mode and dual-run comparison in tests.
5. Implement WP3 on the WP2 indexes; do not independently optimize the scratch replay.
6. Implement WP4 only after profiles show the remaining lock-held work.
7. Deploy with the existing conservative count cap. Observe admit latency, adopt duration, held
   count, GC, and snapshot version lag before changing the cap.

Rollback remains code-version rollback. No on-disk format changes are required; all proposed state
is rebuilt from the live base and held transactions at process start.

## Required verification

- targeted Google Java Format only on edited files; never `make format`;
- `:ledger-conway:check`, `:node-app:check`, and `:benchmark:compileJava` with
  `--max-workers=1`;
- JMH GC profile at 10k/50k/100k/250k;
- exact mutation sweep and contention profile;
- JFR hot-method, allocation-site, GC-pause, and monitor-hold review;
- randomized reference equivalence; and
- clean `git status` with no unrelated formatting changes.
