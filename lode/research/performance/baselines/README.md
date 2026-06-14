# Replay-benchmark baselines

Committed reference numbers for the network-free replay benchmark
([../chain-sync-and-block-adoption.md](../chain-sync-and-block-adoption.md),
[../../../plan/sync-measurement-harness.md](../../../plan/sync-measurement-harness.md)).
One JSON file per reference machine — comparisons are only valid **within the same
machine record** (never compare a laptop number to a CI runner).

## Recording a baseline

```bash
# 1. Capture a fixed corpus once (from a local node's settled ImmutableDb):
nix develop -c make corpus-export \
  IMMUTABLE=node-app/db/preview/immutable FROM_BLOCK=<n> COUNT=4096 OUT=corpus/preview-A

# 2. Replay it against the snapshot it follows, writing the metrics here:
nix develop -c make bench-replay \
  CORPUS=corpus/preview-A SNAPSHOT_DIR=<mithril-snapshot-dir> \
  BENCH_VALIDATE=enforce BENCH_RUNS=6 \
  OUT=lode/research/performance/baselines/$(uname -m)-$(uname -s).json
```

Each file is the full metrics document (`config`, `env`, per-run `runs[]`, and the
`summary` with `medianBlocksPerSec` / `madBlocksPerSec` / `correct`).

## Gating a change

```bash
# Re-run the same corpus+config on the candidate, then:
nix develop -c make bench-compare \
  BASE=lode/research/performance/baselines/<machine>.json CAND=candidate.json
```

`bench-compare` flags a regression only when the slowdown exceeds the larger of 5%
and 2×MAD (run-to-run noise does not raise false alarms), and refuses unlike-for-like
or void (`correct=false`) runs. See `scripts/bench-compare.sh`.

> No baseline is committed yet: recording one needs a captured corpus + a Mithril
> snapshot on a reference machine (the macro replay is exercised with real data, not
> in CI). The harness's unit-level guards — corpus round-trip/integrity, the replay
> driver, the JMH smoke test — run in `gradle check`.
