---
type: Plan
title: "Sync measurement harness — reliable, precise, comparable numbers for chain validation & block adoption"
---

# Sync measurement harness — reliable, precise, comparable numbers for chain validation & block adoption

> **What this delivers.** A harness that turns "is the node faster now?" into a
> *number with error bars* you can trust and compare across commits. Three pieces:
> a **fixed block corpus** (identical input every run), **JMH micro-benchmarks**
> (isolate one operation, statistically rigorous), and a **network-free replay
> macro-benchmark** (the whole adopt pipeline, end to end). Plus the methodology
> that makes the numbers comparable — A/B interleaving, dispersion reporting,
> noise-aware regression gating — and the correctness coupling that stops us from
> celebrating a fast-but-wrong run.
>
> **Why build this first.** The performance plan
> ([../research/performance/chain-sync-and-block-adoption.md](../research/performance/chain-sync-and-block-adoption.md))
> has *zero* trustworthy baseline today — the only signal is a `printf` per block
> (`NodeFollower.java:331`) and an *observed* "~39 slots/s" from a live soak that
> conflates network and CPU. No optimisation should land without a before/after
> from this harness.
>
> **House rules.** Everything via the nix dev shell and Makefile
> (`nix develop -c make <target>`); never bare `gradle`/`java`. TDD (rule 0): the
> test that demands each piece precedes the piece. JMH is **benchmark-only**, like
> JUnit/jqwik are test-only — never on the runtime classpath. No global mutable
> state (CLAUDE.md) — instrumentation is an injected recorder, no-op by default.

---

## Status — built (2026-06-14)

The harness is implemented and green. A few placements changed from the design
below as the dependency graph dictated; recorded here so the doc matches the code.

**What landed:**
- **Corpus** — `node-app/.../bench/BlockCorpus.java`: binary `blocks.idx` (the
  Java-side source of truth) + `blocks.dat`, SHA-256-verified on load, plus a
  `manifest.json` mirror for `jq`. So Java needs only a JSON **writer** (`Json.java`),
  no parser — lower risk. Exported by `CorpusExportMain` (`make corpus-export`).
- **Instrumentation** — `bench/StageTimer.java` (interface + `NOOP` + thread-safe
  `RecordingStageTimer`), no mutable static state.
- **Decode-once seam (T1.1)** — `NodeFollower.adoptDecodedBlock` (committed
  `d8ae580`): the follow path now decodes each block once instead of 3×;
  behaviour-preserving (existing `NodeFollowerTest` green + new pins).
- **Macro replay** — `bench/ReplayBenchmarkMain.java` (`make bench-replay`):
  network-free, drives the real `adoptDecodedBlock`, toggles
  (`--validate`/`--mempool`), per-stage + blocks/s + heap/GC metrics JSON, with a
  correctness gate (chain reaches the corpus tip **and** the overlay advances to
  the tip slot).
- **Micro (JMH)** — a new `:benchmark` module: `BlockDecodeBench`,
  `Ed25519VerifyBench`, `WitnessVerifyBench`, `UtxoLookupBench` (`make bench`).
  First local numbers (Apple-silicon laptop): decode ≈ 4.3 µs/op, Ed25519 verify
  ≈ 231 µs/op (BouncyCastle); `WitnessVerifyBench` prices the whole-block witness
  load **serial vs fork/join parallel** — 217 ms vs 54.5 ms at a busy block (1024
  witnesses), a **~4× T2 win** that grows with the witness count (2.4× @16, 3.4×
  @256) — the before/after that gates the T2 optimisation; `UtxoLookupBench`
  confirms the off-heap store is *not* a bottleneck — 0.198/0.376/0.482 µs at
  1k/100k/1M entries (O(log n), sub-µs at Preview scale). See
  [../research/performance/chain-sync-and-block-adoption.md](../research/performance/chain-sync-and-block-adoption.md)
  §1 / §2 #3 / §6 T2.4.
- **`ApplyBlockBench` is corpus-gated** (§4 table) — `BlockSink.applyBlock` only
  does real work against a *populated* `LedgerDb` with the spent inputs present,
  and a synthetic empty block measures ~0. It is therefore most meaningful fed
  real corpus blocks; it lands with the macro corpus (the deferred item below),
  whose replay already times the APPLY stage on real data.
- **Comparison gate** — `scripts/bench-compare.sh` + `scripts/test/bench-compare-test.sh`
  (`make bench-compare`, run in `make lint`): noise-aware (max of 5% and 2×MAD),
  refuses unlike-for-like or void runs.

**Deviations from the design (and why):**
- **Plumbing lives in `node-app`, not `testkit`.** `StageTimer`/`BlockSource` must
  be *downstream* of the adopt path (which is in `node-app`), and `:benchmark`
  depends on `node-app` — so a `testkit` home would invert the dependency. The
  corpus/JSON/replay/export all sit in `node-app/.../bench/`.
- **`:benchmark` holds the JMH micro layer only.** The macro replay is a `node-app`
  `JavaExec` main (it reuses `node-app`'s composition and shares `BlockCorpus`).
- **JMH is wired manually** (annotation processor + a `JavaExec` runner), not via
  `me.champeau.jmh` — independent of Gradle-plugin churn, and benchmarks live in
  `src/main` so the smoke test exercises them in `gradle check`.

**CI coverage & what's deferred:**
- The harness's unit-level guards (corpus round-trip/integrity, the replay driver,
  `StageTimer`, the JMH smoke test) run in `gradle check` → already gated by CI
  (`make verify-rules test`). The `bench-compare` gate test runs in `make lint`.
- **First macro baseline captured (2026-06-14):** an 8-core macOS laptop, 512 real
  Preview blocks — `none` 7857 blocks/s, `monitor` 1488 blocks/s (witness_verify
  dominant); `enforce` blocked on a min-fee parity gap. Committed under
  [../research/performance/baselines](../research/performance/baselines/README.md);
  it answered the perf plan's "where is the CPU going" question (the network, not
  bean, was the bottleneck — see that doc §7).
- **Still deferred (needs more infra, not in CI):** a committed *small CI* corpus +
  automated macro regression job, baselines on more reference machines, and the
  corpus-derived *touched-set UTxO digest* (the current gate is tip + overlay-point
  equality; `utxoDigest` is not yet emitted).

---

## 0. What "reliable, precise, comparable" actually requires

The whole design follows from five non-negotiables. Each is a known way node
benchmarks go wrong; the harness is built to defeat them.

1. **Eliminate the network — it is the dominant non-reproducible variable.**
   Live sync speed is mostly your *peer's* response time, which varies run to run
   and cannot be held constant. To measure *bean's* validation/adoption, the macro
   benchmark **replays blocks from local disk**, no sockets. The network is
   measured separately and never mixed into a compute number.
2. **Identical input every run.** A pinned, versioned **corpus** (a start snapshot
   + a fixed slot range of real blocks) with a manifest (network, slot range,
   count, bytes, SHA-256, source commit). Same bytes for commit A and commit B, on
   every machine.
3. **Isolate the variable under test.** Micro (JMH) measures *one* operation with
   JIT warmup, dead-code elimination defeated (`Blackhole`), and fork isolation.
   Macro measures the *pipeline* (so it catches pipelining, lock contention, GC —
   things micro can't). You need both; neither alone is enough.
4. **Report dispersion, not a single number.** Every result is *N* runs →
   **median + spread** (MAD or stdev) + min. A bare "1234 blocks/s" is not a
   measurement. A regression is only real when it clears the noise floor.
5. **Couple speed to correctness.** Every macro run asserts the replayed adoption
   reproduces the **exact** expected end-state (tip + UTxO digest), reusing the
   soak oracle. A faster run that computes the wrong thing is a bug, not a win.

---

## 1. Architecture

```
                         ┌─────────────────────────────────────────┐
   make snapshot ───────▶│  CORPUS  (fixtures, versioned)           │
   make corpus-export    │  start-snapshot + blocks/ + manifest.json│
                         └───────────────┬─────────────────────────┘
                                         │ same bytes every run
              ┌──────────────────────────┼───────────────────────────┐
              ▼                                                        ▼
   ┌─────────────────────┐                          ┌──────────────────────────────┐
   │ MICRO  (JMH)        │                          │ MACRO  (replay, no network)    │
   │ decode / verify /   │                          │ adopt K blocks from corpus     │
   │ apply / utxo-lookup │                          │ toggles: monitor|enforce,      │
   │ → ops/s, ns/op, CI  │                          │   CONS-1 on/off, parallel on/off│
   └─────────────────────┘                          │ → blocks/s, slots/s, MB/s,     │
                                                     │   per-stage ns, heap, GC       │
                                                     │ + end-state correctness assert │
                                                     └───────────────┬────────────────┘
                                                                     ▼
                              scripts/bench-compare.sh  (A/B interleaved, median+spread, regression gate)
                              lode/research/performance/baselines/<machine>.json
```

- **`testkit`** gains the shared plumbing: `BlockCorpus` loader, `CorpusManifest`
  (+ SHA-256 verification), `StageTimer` (instrumentation), `BenchResult` JSON
  writer. These are reused by both layers and tested in isolation.
- **`:benchmark`** is a new leaf module (sits above the modules it measures, deps
  flow downward into `cbor`/`network-protocols`/`ledger-conway`/`node-app`/`testkit`).
  It hosts the JMH `@Benchmark` classes and the `ReplayBenchmark` main class.
- **`node-app`** gets one surgical refactor: adoption reads from a `BlockSource`
  interface (live `BlockFetchClient` vs `CorpusBlockSource`) and accepts an
  injected `StageTimer` (no-op default). This refactor *is* T1.1 "decode-once" from
  the performance plan — the harness and the first optimisation share the seam.

---

## 2. The block corpus

**Capture.** bean already persists raw, body-hash-checked block bytes in the
`ImmutableDb`/`ChainDb` and bootstraps via `make snapshot` (Mithril, no replay).
So a corpus is *a start snapshot + the ChainDb blocks over a slot range*. Provide
a `make corpus-export` target (a small `node-app` tool) that:

- reads the `ChainDb` for `[startSlot, endSlot]`, writing block bytes to
  `corpus/<net>-<startSlot>-<endSlot>/blocks.dat` with a fixed-size offset index
  (mirroring `ImmutableDb`'s own layout — reuse it),
- copies the start `SnapshotUtxo`/`RawUtxoStore` files as `start-snapshot/`,
- records the expected end-state (final tip point + a UTxO digest, see §5),
- writes `manifest.json`.

**Manifest** (provenance, per the project's fixture norms — see
[../research/test-fixtures/SOURCES.md](../research/test-fixtures/SOURCES.md)):

```json
{
  "network": "preprod", "startSlot": 90396800, "endSlot": 90483200,
  "blockCount": 4096, "totalBytes": 73400320,
  "blocksSha256": "…", "snapshotPoint": {"slot": 90396800, "hash": "…"},
  "expectedTip": {"slot": 90483136, "hash": "…", "blockNo": 3210456},
  "expectedUtxoDigest": "…",
  "sourceCommit": "de29b2f", "capturedAt": "2026-06-14", "beanVersion": "…"
}
```

**Two sizes.**
- **CI corpus** — small (≈2–4k blocks, one era-stable window, no hard-fork
  boundary), committed or fetched from a pinned URL; runs in minutes, gates PRs.
- **Local corpus** — large (a full epoch, ~283k slots; optionally a hard-fork
  window for the worst case), kept out of git (a `make corpus-fetch` pulls it),
  for the real before/after numbers.

**Why real blocks, not synthetic:** witness counts, script density, and block
sizes drive cost; only real chain data has the true distribution. Pick windows
deliberately — a quiet window and a *dense* window (many-witness / many-script
blocks) — and report both; a mean over a quiet window hides the cost that bites at
the tip during busy periods.

---

## 3. Instrumentation — `StageTimer` (no global state, no-op by default)

A small recorder threaded through the adopt path, so the *same code* is timed in
the replay harness and untaxed in production.

```java
// testkit — an interface, not a singleton; production passes StageTimer.NOOP.
public interface StageTimer {
  StageTimer NOOP = (stage, nanos) -> {};
  void record(Stage stage, long nanos);          // Stage = DECODE|HEADER_VERIFY|WITNESS_VERIFY|APPLY|PERSIST|MEMPOOL
  default <T> T time(Stage s, Supplier<T> body) { long t0 = System.nanoTime(); try { return body.get(); } finally { record(s, System.nanoTime()-t0); } }
}
```

- **No mutable static state** (CLAUDE.md). The follower holds a `StageTimer`
  field; `FullNodeMain` injects `NOOP`; the benchmark injects an accumulating
  recorder.
- **Measure the measurement.** A harness self-test runs the replay with the timer
  ON vs OFF and reports the overhead; per-stage numbers are only published with
  that overhead stated. `System.nanoTime()` granularity (~tens of ns) means we
  time *stages*, never individual `Ed25519.verify` calls in the macro path — those
  belong to JMH (§4).
- **Aggregation** is per-stage sum + count + a cheap histogram (fixed buckets), not
  a per-block list, to keep allocation off the hot path.

---

## 4. Micro layer — JMH

JMH gives the rigor (warmup, forks, statistical CIs, `Blackhole`) that hand-rolled
`nanoTime` loops can't. Benchmark the operations §2/§3 of the research doc flagged,
each fed from the corpus so inputs are real:

| Benchmark | Isolates | Key question |
|---|---|---|
| `BlockDecodeBench` | `BlockView.decode` + `ConwayBlockBody.decode` | cost of one full decode (T1.1 removes ~3) |
| `WitnessVerifyBench` | `Witnessing.vkeyWitnessesValid` — **serial vs parallel** params | the T2 win, per-block |
| `Ed25519VerifyBench` | one `Ed25519.verify` | the irreducible crypto unit |
| `ApplyBlockBench` | `BlockSink.applyBlock` against a warm overlay | UTxO apply cost, decode excluded |
| `UtxoLookupBench` | `RawUtxoStore` O(log n) lookup (warm/cold page cache) | confirm storage is not the bottleneck |

Harness config (committed as annotations so runs are reproducible):

```java
@BenchmarkMode(Mode.AverageTime) @OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1) @Measurement(iterations = 10, time = 1)
@Fork(value = 3, jvmArgsAppend = {"-Xmx2g","-Xms2g","--enable-native-access=ALL-UNNAMED"})
@State(Scope.Benchmark)
public class WitnessVerifyBench {
  @Param({"serial","parallel"}) String mode;
  // @Setup loads a fixed block from BlockCorpus; @Benchmark consumes via Blackhole
}
```

JMH emits JSON (`-rf json -rff micro.json`); the compare script (§6) reads it.

---

## 5. Macro layer — the replay benchmark

The centrepiece. A `ReplayBenchmark` main class that adopts the corpus **with no
network**, so the number is pure compute + local IO and reproducible run to run.

**The one refactor it requires** (and which the perf plan wants anyway): extract a
`BlockSource` seam.

```java
interface BlockSource { /* yields decoded blocks in order, or raw+decoded once */ }
//  live:   BlockFetchClient-backed  (existing path)
//  replay: CorpusBlockSource        (reads corpus/blocks.dat, decodes ONCE)
```

The adopt routine (today `persistRolledForwardBlock`) is split so its
validate→persist→apply core takes a `BlockSource` + `StageTimer` + a
`ValidationMode`, with the network client on one side and the corpus on the other.
Doing decode-once here is T1.1.

**Toggles** (so we can price each validation layer independently — the data the
perf plan needs to choose what to build):

| Flag | Values |
|---|---|
| `--validate` | `none` (today's follow) · `monitor` · `enforce` |
| `--cons1` | header KES+VRF+leader on/off |
| `--witness` | `serial` · `parallel` · `skip` (assume-valid) |
| `--pipeline` | fetch-ahead depth W (0 = serial; corpus source makes this a decode-ahead) |

**Metrics emitted** (machine-parseable JSON):

```json
{ "corpus": "preprod-90396800-90483200", "blocks": 4096, "slots": 86336, "bytes": 73400320,
  "wallMs": 41230, "blocksPerSec": 99.3, "slotsPerSec": 2094.2, "mbPerSec": 1.70,
  "stageNs": {"decode":…, "headerVerify":…, "witnessVerify":…, "apply":…, "persist":…, "mempool":…},
  "peakHeapMb": 612, "gcMs": 380, "allocBytes": …,
  "config": {"validate":"enforce","cons1":true,"witness":"parallel","pipeline":50},
  "endState": {"tip": {...}, "utxoDigest": "…"}, "correct": true,
  "jdk":"25.0.3","gc":"G1","cpu":"Apple M3 Max","cores":16, "runIndex":2 }
```

**Correctness assertion (non-negotiable):** after replay, the final tip and a
**UTxO digest** (a stable hash over the sorted `(txin → txout-bytes)` set) must
equal the corpus manifest's `expectedTip`/`expectedUtxoDigest`, themselves derived
from / cross-checked against a stock cardano-node oracle (reuse
`scripts/soak-crosscheck.sh` + `make oracle`). `"correct": false` invalidates the
run. This is what keeps "assume-valid" and "parallel witness" honest — they must
still produce the identical ledger.

Driven by `make bench-replay CORPUS=… ARGS="--validate enforce --witness parallel"`.

---

## 6. Methodology — making numbers comparable

This section is the difference between "a number" and "a number you can act on."

- **Repetition.** Each macro config runs *N*=5 (configurable); **drop run 0**
  (JIT warm-up + cold page cache), report **median + MAD** and **min** over the
  rest. JMH handles this for micro internally.
- **Pinned environment.** Equal `-Xms`/`-Xmx`, a fixed GC (G1 unless a run is
  explicitly studying GC), JDK from the nix shell (25.0.3). The result JSON records
  CPU model, core count, JDK, GC; **comparisons are only valid within the same
  machine record** — never compare a laptop number to a CI number.
- **A/B interleaving** (`scripts/bench-compare.sh`). To compare commit A vs B,
  build both, then run **A,B,A,B,…** interleaved (not all-A-then-all-B) so thermal
  throttling and background load cancel out. Report the **paired ratio** B/A with a
  CI, plus the absolute medians.
- **Noise-aware regression gate.** Flag a regression only when the change exceeds
  the larger of (a) a fixed threshold (default **5%** on `blocksPerSec`) and (b)
  **2×MAD** of the baseline. Below that it is noise — say so, don't alarm.
- **Cold vs warm, stated explicitly.** *Warm* (corpus + snapshot resident in page
  cache) isolates **compute** — the default for comparing validation changes.
  *Cold* (drop caches before the run, where the OS permits) measures **mmap/disk**
  for the off-heap store at scale. Every published number says which.
- **One variable at a time.** The compare script refuses to compare two result
  files whose `config` or `corpus` or `cpu` differ — you cannot accidentally
  attribute a corpus change to a code change.

---

## 7. Build & tooling wiring

- **Gradle.** New `:benchmark` module (Kotlin DSL). Apply the `me.champeau.jmh`
  plugin there only (a buildSrc convention `cardano-bean.jmh-conventions` keeps the
  version pinned). JMH + its deps live solely in that module's benchmark
  classpath — never runtime (consistent with "JUnit/jqwik are test-only"). The
  `--enable-native-access` flag is already granted via the existing convention;
  the replay path needs it for VRF/blst.
- **Makefile** (self-documenting, the project's sole entrypoint — rule 16):

  ```
  corpus-export:  ## 📼 Export a block corpus from the local ChainDb (START=, END=, NET=)
  corpus-fetch:   ## ⬇  Fetch the pinned local benchmark corpus (large; not in git)
  bench:          ## ⏱  Run JMH micro-benchmarks (BENCH=<class> to scope) → micro.json
  bench-replay:   ## 🎞  Replay a corpus with no network (CORPUS=, ARGS="--validate …") → replay.json
  bench-baseline: ## 📌 Record current results as the baseline for this machine
  bench-compare:  ## 📊 A/B current vs REF=<git-ref> (interleaved, median+spread, regression gate)
  ```

  All bodies are `nix develop -c gradle :benchmark:…` / `scripts/bench-compare.sh`.
- **Baselines** committed at
  `lode/research/performance/baselines/<cpu-slug>.json` (one per reference
  machine), with full machine metadata so a stale baseline is obvious.
- **CI** (`.github/workflows/ci.yml`): a `bench-ci` job runs the **CI corpus**
  through `bench-replay` in one fixed config and compares to the committed baseline
  for the CI runner, failing on a regression past the gate. Keep it short
  (minutes); the large local corpus is for humans, not CI.

---

## 8. Step-by-step implementation increments (TDD-ordered)

Each is one focused, independently-committable increment; write the failing test
first (rule 0/4/8), then the code, then refactor under green.

1. **`CorpusManifest` + `BlockCorpus` loader (`testkit`).**
   *Test first:* positive — loads a tiny hand-built corpus, block count/bytes match
   manifest; negative — a flipped byte fails the SHA-256 check, a truncated
   `blocks.dat` throws, a slot gap is rejected. Then implement the loader.
2. **`make corpus-export` tool (`node-app`).** *Test first:* export a 3-block range
   from a fixture ChainDb, re-load it, assert round-trip equality + manifest
   correctness. Then the exporter. Produces the **CI corpus**.
3. **`StageTimer` (`testkit`).** *Test first:* `NOOP` records nothing; an
   accumulating recorder sums per stage; `time()` attributes elapsed to the right
   stage. Then implement.
4. **`BlockSource` seam + decode-once refactor (`node-app`).** *Test first:* a
   regression test pinning that adoption from a `CorpusBlockSource` yields the same
   tip + UTxO digest as today's path, and that a block is decoded **once** (assert
   via a counting decoder). This is **T1.1** — behaviour-preserving. Then refactor
   `persistRolledForwardBlock`.
5. **`ReplayBenchmark` main + JSON metrics (`:benchmark`).** *Test first:* replay
   the 3-block fixture, assert metrics JSON schema + `correct:true` + tip matches.
   Then implement the runner and `make bench-replay`.
6. **Establish the first baseline.** Run on the reference machine(s), commit
   `baselines/<cpu>.json`. **This is the moment the perf plan unblocks.**
7. **JMH micro module (`:benchmark`).** *Test first:* a smoke test that each
   `@Benchmark` runs one short iteration without error (JMH `-wi 0 -i 1 -f 1` in a
   unit test). Then the real benchmarks + `make bench`.
8. **`scripts/bench-compare.sh` + CI gate.** *Test first:* feed the script
   synthetic A/B JSON — it flags a 20% regression, passes a 1% noise delta, and
   refuses mismatched configs/corpora. Then wire `make bench-compare` and the
   `bench-ci` job.
9. **Harness trust suite (§9).** The null-change and determinism tests.

Only after 1–6 should any T1/T2/T3 optimisation from the perf plan be attempted —
each lands with a `bench-compare` ratio in its commit message.

---

## 9. How we know the harness itself is trustworthy

A measurement tool that can't be trusted is worse than none. Four guards:

1. **End-state correctness** (built into every macro run, §5): replay reproduces
   the oracle's exact tip + UTxO digest, else the run is void.
2. **Null-change test:** run `bench-compare` of a commit against *itself*. It must
   report ~0% within noise. If A-vs-A shows a "regression," the harness is too
   noisy — fix the methodology (more runs, better pinning) before trusting any
   real comparison.
3. **Determinism:** the same corpus + code, run twice, lands within the reported
   MAD. If not, dispersion is understated.
4. **Overhead disclosure:** the `StageTimer`-on vs -off delta is measured and
   reported, so per-stage numbers carry their own error bar and the totals are
   taken from timer-off runs.

---

## Definition of done

- `make corpus-export`/`corpus-fetch`, `make bench`, `make bench-replay`,
  `make bench-baseline`, `make bench-compare` all green via the nix shell.
- A committed CI corpus + a CI regression gate that fails on >5% / >2×MAD
  `blocksPerSec` drop.
- A committed baseline per reference machine.
- The harness trust suite (§9) passes, including the null-change test.
- The decode-once `BlockSource` refactor (increment 4) is in and behaviour-pinned
  by a regression test.
- `nix develop -c make verify-rules` green; `lode/` links resolve (`make
  docs-check`); no banned commit trailers.

---

## Sources / cross-links

- Performance analysis & roadmap this serves:
  [../research/performance/chain-sync-and-block-adoption.md](../research/performance/chain-sync-and-block-adoption.md).
- Hot-path & instrumentation seams (verified): `NodeFollower.java:224-253,275-334,365`;
  `Witnessing.java:51-58`; `BlockView.java:102-125`;
  `SnapshotUtxo.java:94-96`; `RawUtxoStore` per
  [../decisions/0010-off-heap-ledger-storage.md](../decisions/0010-off-heap-ledger-storage.md).
- Corpus provenance norms: [../research/test-fixtures/SOURCES.md](../research/test-fixtures/SOURCES.md),
  [../research/test-fixtures/fixture-sources.md](../research/test-fixtures/fixture-sources.md).
- Oracle for the correctness assertion: `scripts/soak-crosscheck.sh`,
  `make oracle` ([../runbooks/m6-soak-crosscheck.md](../runbooks/m6-soak-crosscheck.md)).
- JMH: `https://github.com/openjdk/jmh`; Gradle plugin `me.champeau.jmh`
  `https://github.com/melix/jmh-gradle-plugin`.
