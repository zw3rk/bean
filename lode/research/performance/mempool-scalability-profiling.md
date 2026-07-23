---
type: Research
title: "Mempool scalability profile: 10k to 250k held transactions"
date: 2026-07-23
status: Measured
---

# Mempool scalability profile: 10k to 250k held transactions

## Bottom line

The 100k+ degradation is not one problem. It is three O(N) operations composed under one object
monitor:

1. **Every successful admission republishes the entire forge snapshot.** `Mempool.admit` ends in
   `refreshForgeSnapshot()`, which executes `List.copyOf(accepted.values())` after every structural
   mutation. At 100k that copy alone allocates 800,056 bytes. A normal accepted transaction allocates
   846,008 bytes, so 94.6% of its measured allocation is the snapshot copy. Filling the 100k fixture
   through the production admission path took 84.66 seconds. Filling to N is O(N²).
2. **The tx-count cap turns every admission at the cap into a whole-pool replay.**
   `admitWithEviction` copies the held set, constructs a scratch overlay, replays the survivors,
   validates the candidate, commits the replacement set, and republishes the forge snapshot. At
   100k this costs 270 ms and allocates 697 MB *per accepted transaction*: about 3.7 tx/s on this
   host before any competing node work. The cap bounds memory, but is not a scalable steady-state
   shedding mechanism.
3. **Adoption revalidates every survivor and decodes its base input again.** Incremental revalidation
   at 100k costs 122 ms and allocates 657 MB in the single-shot driver. A no-drain prune pays the
   same scan and measured 318 ms. Full revalidation costs 8.12 s and allocates 3.47 GB. JFR shows
   LSM lookup/output decoding as the dominant allocator after snapshot copying.

All of those operations run under `Mempool`'s `synchronized` monitor. At 100k an adopt-side
revalidation storm raised ingest p99 latency from 15 ms to 348 ms (23.2x) and produced a 1.65 s
maximum stall. In that run the unfair monitor favored adoption: the adopt thread completed the same
17 passes as its ingest-free reference, so the tail damage landed on ingest instead of lowering
adopt throughput. Which side loses is scheduling-dependent; the shared lock is the invariant.

The corresponding implementation plan is
[mempool-scalability-fix.md](../../plan/mempool-scalability-fix.md).

## What was measured

The harness added by this work has three pieces:

- `MempoolScalabilityBench`: drift-free JMH operations with `-prof gc`;
- `MempoolScalabilityMain`: exact-N mutation driver with time, thread allocation, incremental TSV
  output, and optional JFR; and
- `MempoolContentionMain`: ingest latency with and without a competing revalidation loop.

The fixture is deterministic synthetic ground truth. It uses real signed Conway transactions, a
real off-heap `LsmUtxoStore`, and the same lookup-only `LedgerHandle` view shape as the node. Each
held transaction spends one distinct base UTxO. Transaction construction and signing are outside
the timed admission regions.

The full-operation sweep built one fixture per size at 10k, 50k, and 100k. A production-path 250k
fixture was deliberately not built: the fixture fill itself is the discovered O(N²) operation.
Instead, the harness measures the exact publication primitive,
`List.copyOf(LinkedHashMap.values())`, through 250k. Once snapshot publication is fixed, 250k becomes
a valid full-fixture regression target.

### Environment

- Source base: `29fff1f07c68c2461efb8413f29b63946e2dad24`
- Host: Apple M5, 34,359,738,368 bytes RAM, Darwin 25.5.0 arm64
- JVM: Temurin OpenJDK 25.0.3, `-Xmx6g`
- Build: Gradle 9.4.1, `--max-workers=1`
- Recording: JFR `profile` configuration, 258 seconds

The machine was shared. An unrelated compiler workload overlapped the contention run and the later
JMH confirmation, so their absolute wall times are indicative rather than lab-grade. The primary
full sweep ran separately. Allocation counts, source attribution, asymptotic shape, and within-run
contention ratios are the decision evidence.

## Results

### Exact forge-snapshot publication

| Held txs | Time per copy | Allocation per copy |
|---:|---:|---:|
| 10,000 | 0.071 ms | 80,056 B |
| 50,000 | 0.337 ms | 400,056 B |
| 100,000 | 0.813 ms | 800,056 B |
| 250,000 | 1.389 ms | 2,000,056 B |

Allocation is exactly `8 * N + 56` bytes in this JVM: an O(N) reference array plus the immutable
list wrapper. Time follows the same linear work, with expected cache/GC noise.

### Production-path operations

Times and bytes are per top-level operation except `readmit-drained`, which is normalized per
re-admitted transaction. `fixture-fill-admit` is the mean of the N production admissions used to
reach that size.

| Operation | 10k time / alloc | 50k time / alloc | 100k time / alloc |
|---|---:|---:|---:|
| fixture fill, mean admit | 0.268 ms / n/a | 0.498 ms / n/a | 0.847 ms / n/a |
| fixture fill, total | 2.68 s | 24.88 s | 84.66 s |
| admit with room | 0.266 ms / 126 KB | 0.299 ms / 446 KB | 0.561 ms / 846 KB |
| admit at tx-count cap | 30.6 ms / 69.6 MB | 115.6 ms / 348.5 MB | 270.4 ms / 696.9 MB |
| incremental revalidate | 33.3 ms / 65.6 MB | 89.7 ms / 328.5 MB | 121.8 ms / 657.0 MB |
| prune, no held tx confirmed | 23.7 ms / 65.5 MB | 91.9 ms / 328.5 MB | 317.8 ms / 659.4 MB |
| full revalidate | 1.249 s / 345 MB | 3.321 s / 1.728 GB | 8.120 s / 3.467 GB |
| re-admit drained, per tx | 0.116 ms / 74 KB | 0.143 ms / 251 KB | 0.385 ms / 473 KB |

The 100k `readmit-drained` row represents a 1,024-transaction recovery: about 394 ms and 484 MB for
the top-level operation.

### Monitor contention at 100k

| Phase | p50 | p99 | maximum | mean | admits / 4 s | adopt passes |
|---|---:|---:|---:|---:|---:|---:|
| ingest only | 11.10 ms | 15.01 ms | 15.42 ms | 11.60 ms | 345 | 0 |
| ingest + revalidate storm | 2.58 ms | 347.71 ms | 1,654.19 ms | 19.55 ms | 219 | 17 |

The lower contended median is not an improvement: successful admits burst through between long
revalidation holds. The p99, maximum, mean, and operation count show the starvation tail. The
ingest-free adopt reference also completed 17 passes, so this sample's monitor scheduling favored
the adopt thread completely.

### JMH confirmation

The JMH benchmark exists to keep the size axis and allocation profiler reproducible without
mutation drift. The targeted confirmation used one warmup and two one-second measurement
iterations, one fork, `-prof gc`, and sizes 10k/50k/100k:

| Held txs | Average time | Allocation per operation |
|---:|---:|---:|
| 10,000 | 13.75 ms | 64.10 MB |
| 50,000 | 150.52 ms | 330.91 MB |
| 100,000 | 363.31 ms | 647.43 MB |

Allocation agrees with the single-shot driver and is the stable signal. The wall-time run overlapped
an unrelated compiler workload; rerun it on a quiescent host before setting final latency thresholds.

## JFR attribution

The 258-second recording contains 21,812 execution samples, 61,416 allocation samples, and 448
young collections.

### CPU hot methods

| Method | Execution samples |
|---|---:|
| `LinkedHashMap.valuesToArray` | 37.29% |
| X25519 field multiply | 10.49% |
| `CborReader.readArgument` | 7.15% |
| `HexFormat.formatOptDelimiter` | 6.24% |
| X25519 field square | 5.03% |
| `UtxoRun.find` | 4.93% |
| `ImmutableCollections.listFromArray` | 2.32% |

`LinkedHashMap.valuesToArray` is the array materialization underneath
`List.copyOf(accepted.values())`; it is the single largest CPU site by a wide margin.

### Allocation pressure

| Site | Allocation pressure |
|---|---:|
| `CborReader.skipValue` | 38.48% |
| `ConwayOutputCodec.decodeOutput` | 12.76% |
| `LinkedHashMap$LinkedValues.toArray` | 10.94% |
| `Transaction.Value.ada` | 5.61% |
| `HashMap.newNode` | 5.19% |
| `Credential.<init>` | 4.64% |
| `ImmutableCollections.listFromArray` | 3.94% |

The two snapshot-copy sites total 14.88% of sampled allocation over a run that also includes
several full revalidations. The larger combined decoder/ledger-entry share is the cost of resolving
and decoding the same base inputs on every whole-pool revalidation.

GC recorded 3.17 s of total pause time across 448 pauses: median 5.95 ms, p99 18.2 ms, maximum
55.0 ms. GC is a material consequence, not the root cause; the root cause is repeated O(N)
materialization and replay.

## Source-level RCA

### 1. Copy-on-every-admit makes ingestion O(N)

`putAccepted` increments `contentVersion`. The public synchronized `admit` calls
`refreshForgeSnapshot()` in a `finally`, and the version change forces:

```text
cachedSnapshot = List.copyOf(accepted.values())
```

This preserves a valuable property—forge reads never wait for the mempool monitor—but moves the
entire O(N) cost into every writer. Under a sustained flood, total work to grow from zero to N is
the triangular sum `1 + 2 + ... + N`.

Delayed publication alone is unsafe. A stale snapshot after an append merely omits a new
transaction; a stale snapshot after a removal can still expose a confirmed, expired, or otherwise
invalid transaction to the forge. The replacement must preserve immediate, consistent publication
for destructive mutations while making append publication structurally shared.

### 2. The cap replays N survivors for one eviction

At the count cap, full-validation admission routes to `admitWithEviction`. Its atomic
decide-then-commit semantics are correct, but the implementation copies the held list, creates a
scratch `OverlayUtxoMap`, resolves and reapplies every survivor, validates the candidate, replaces
the held set, and then pays snapshot publication. The measured 696.9 MB at 100k is the overlay
replay, not the one victim.

### 3. Adoption has no affected-set index

`revalidateIncremental` creates a fresh overlay and scans every accepted transaction in arrival
order. For each input it consults the live base; a kept transaction's delta is then replayed.
`pruneConfirmed` invokes that pass even when the adopted block confirms none of the held
transactions.

The mempool has the information needed to avoid the scan—each held transaction's inputs, outputs,
parents, and validity interval—but does not index it. Consequently a block that affects zero held
transactions still allocates 659 MB at 100k.

### 4. One monitor couples all costs

Admission, removal, revalidation, pruning, snapshot reads, and policy updates synchronize on the
same `Mempool` instance. A long whole-pool pass is therefore also a backpressure and tail-latency
event for unrelated ingestion. Lock-free forge reads prevent the forge itself from joining that
queue, but do not protect the ingest/adopt interaction.

## Conclusions

- Do not raise the tx-count cap as the scalability fix. A higher cap delays shedding and makes each
  at-cap admission more expensive.
- Do not optimize LSM lookup alone. It will help revalidation, but cannot remove the
  copy-on-every-admit or scratch-replay costs.
- Do not replace `List.copyOf` with another flat array copy. The representation, not the API call,
  must share structure across appends.
- Keep the existing safety semantics: atomic reject-without-eviction, local-origin protection,
  dependency cascade, rollback re-admission, and a lock-free consistent forge view.
- Implement the work in the order in the fix plan: structurally shared publication first, affected
  set/overlay indexes second, cap eviction on those indexes third, then shorten the monitor-held
  admission phase.
