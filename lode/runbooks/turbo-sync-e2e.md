# Turbo-sync end-to-end test and nightly perf

`make turbo-sync-e2e`, `make bench-nightly`, `make bench-compare`, `make bench-baseline`.
Sources: `node-app/src/test/java/com/zw3rk/bean/node/sync/TurboSyncE2eMain.java`,
`scripts/bench-nightly-compare.py`, `config/e2e/`, `config/perf/`.

## 1. turbo-sync-e2e

What it proves, in order (any failure exits 1):

1. Inputs: the first `TURBO_E2E_CHUNKS` chunks of `TURBO_E2E_NETWORK` (default preprod, 1200) are
   fetched from the public Mithril CDN, six at a time. The digest list is fetched from the
   aggregator and certified against its certificate chain (to the bundled genesis key), exactly as
   `TurboChunkSyncMain` does; every chunk is checked against that list on download, on every cache
   hit and again by turbo itself (`CertifiedChunkSource`).
2. Turbo: `TurboChunkSync` over those chunks into a fresh `ImmutableDb` (sharded validate and
   store): all chunks applied, no chain-link or witness violation, every block stored, and the live
   heap (post-GC pool usage, sampled every 100 ms) under `--max-live-mb` (1500; measured 740-950 MB) with `-Xmx2g`.
3. Reference: the conventional fold, one block at a time through `MultiEraReplay.applyBlock`, same
   genesis seed. Tip hash, block count, tip block number, UTxO count, total coin and an
   order-independent SHA-256 sum over all UTxO entries must be equal to turbo's.
4. Pinned: the same values must equal `config/e2e/turbo-sync-<network>.expected`. The span is
   immutable and certified, so the values do not move; rewrite with
   `make turbo-sync-e2e TURBO_E2E_ARGS=--update-expected` after a deliberate change, and say why in
   the commit.

Genesis files (byron, shelley) are in `config/e2e/<network>/`.

### Cache and CI

`TURBO_E2E_CACHE` (default `build/e2e-cache/turbo-sync`) holds `<network>/digests.json`,
`digests.certified.sha256` and `<network>/immutable/NNNNN.chunk`. The 1200 preprod chunks are
about 2.2 GB on disk. Cache the directory in CI with `actions/cache`, key
`turbo-e2e-<network>-<chunks>-v1` (chunks never change, so the key never needs the date). A cold run
downloads (about 3 min with 6 threads on a fast link); a warm run opens no connection when the
aggregator is unreachable: it falls back to the cached digest list only if its SHA-256 equals the
stamp written when it was certified online, and prints `OFFLINE`. With a warm cache and a reachable
aggregator the only traffic is the certification (about 130 certificates).

### Finding that the test produced

Preprod has runs of empty chunk files from chunk 166 (no block landed in that 6 h window). Turbo
refused them as a truncation (P33) and could not pass chunk 166 on preprod. A source that checks
each chunk against the certified list may now serve an empty one
(`ChunkSource.certifiesEmptyChunks`, true for `CertifiedChunkSource` only); an uncertified source
keeps the refusal. Regression: `Regression_turbo_certified_empty_chunk_continues`.

## 2. Nightly perf

`make bench-nightly` runs a short JMH profile of the subset that is stable on shared runners
(Ed25519 verify, block decode, cert-state fold n=450, block packer 250/1000, UTxO lookup 1k/100k,
witness verify 256 serial): 2 forks, each 3 x 1 s warm-up then 5 x 1 s measurement. Every
measurement follows its own warm-up, and the error bars (JMH 99.9 % confidence half-width) span
both forks. JSON goes to `build/bench/nightly-<flavour>.json` (flavour `hotspot`, or `graal` when
`BENCH_JAVA=<path to a GraalVM java>` is set; the devshell ships only Temurin 25, so GraalVM must
come from outside it, for example a Nix store `graalvm-ce-25`). Excluded on purpose: the Mempool
benches (6 GB heaps, minutes per case) and the parallel witness mode (depends on the runner's core
count). Run them by hand with `gradle :benchmark:jmh`.

`make bench-baseline` wraps the last result as `config/perf/baseline-<runner>-<flavour>.json`
(runner label, machine, UTC time, JVM). `BENCH_RUNNER` names the runner; CI sets it, for example
`github-ubuntu-24.04-2core`, and the first nightly run's artifact is committed as that runner's
baseline. A baseline from another machine is never a valid reference: `bench-compare` prints both
labels, refuses a different JVM flavour (exit 2) and warns on a different runner label.

`make bench-compare` (pure Python, standard library, no network) prints per-benchmark baseline,
current, both error bars, delta and delta beyond the error bars, and exits 1 only if some
benchmark is more than 25 % slower than the baseline even after granting both error bars:
`(current - baseline - (err_current + err_baseline)) / baseline > 0.25`. Why 25 %: two-core shared
runners drift 10-20 % on identical code, which the error bars only partly capture, while a real
regression (an extra pass, a lost cache, an accidental quadratic) is typically 2x or more.
Smaller moves are shown as `worse` or `better` and never fail. Missing baseline: pass with a
notice (`BENCH_REQUIRE=1` makes it exit 2).
