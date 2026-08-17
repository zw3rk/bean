---
type: Overview
title: "Replay-benchmark baselines"
---

# Replay-benchmark baselines

Committed reference numbers for the network-free replay benchmark (the
chain-sync-and-block-adoption research note, not retained in this repository;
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

## First captured baseline (2026-06-14)

`2026-06-14-macos-8core-preview-{none,monitor}.json` — the first real macro
baseline, on an 8-core macOS laptop, JDK 25.0.3. Corpus `preview-baseline`: 512
real Preview Conway blocks (#4366140…, 13784 slots, 2.65 MB), settled by a `make
node` catch-up from the June-10 Mithril snapshot (point slot 114399982), replayed
against that snapshot. Warm (run 0 = warm-up, excluded):

| `--validate` | median blocks/s | dominant stage(s), warm |
|---|---|---|
| `none`    | **7857** (min 6971, MAD 613) | decode ≈ 17 ms + apply ≈ 34 ms / 512 blocks |
| `monitor` | **1488** (min 1182, MAD 138) | **witness_verify ≈ 188 ms** (CONS-2 phase-1) + apply ≈ 60 ms + decode ≈ 28 ms |
| `enforce` | *(diverges — not recorded)* | — |

Findings:
- **The network was the bottleneck**, not bean's compute: 7857 blocks/s replay vs
  the live ~39 slots/s soak ([../vanrossem-soak-result.md](../../ledger/vanrossem-soak-result.md)).
  This is the data the §7 OPEN question wanted: with no validation, decode + apply
  are the whole cost (~50 ms/512 blocks); turning CONS-2 on, **witness verification
  dominates** (~188 ms), which is exactly what T2 (parallel batch witness verify)
  attacks.
- **`enforce` threw on a min-fee parity gap** — bean computed min-fee 175533 for a
  tx that paid 175489 (the network accepted it), ~44 lovelace high. **Root-caused +
  fixed** (`77e4fc7b`): bean sized the tx as `[body, wits, is_valid (, aux)]` but the
  ledger sizes it via `toCBORForSizeComputation` (Alonzo `Tx.hs`) as a fixed 3-element
  `[body, wits, aux/null]` that excludes `is_valid` — so a metadata-bearing tx was 1
  byte too large (×`minFeeA` 44 = the 44-lovelace gap; no-aux txs coincided, hiding
  it). `BlockTransaction.size()` (min-fee, maxTxSize, collateral %) is now byte-exact
  with the ledger (regression `Regression_min_fee_size_excludes_is_valid`). A concrete
  ledger-parity finding the replay surfaced — re-run `enforce` to confirm replay-clean.

Reproduce (the JavaExec runs from `node-app/`, so pass **absolute** paths; run the
capture node with `gradle --no-daemon` so libsodium loads):

```bash
# capture (after a `make node` catch-up has settled blocks):
nix develop -c gradle :node-app:corpusExport -PcorpusArgs="--immutable $PWD/node-app/db/<net>/immutable --out $PWD/corpus/<name> --from-block <n> --count 512 --network <net>"
# replay:
nix develop -c gradle :node-app:replayBench -PreplayArgs="--snapshot $PWD/db/<snap> --corpus $PWD/corpus/<name> --validate none --runs 5 --network <net> --utxo-cache $PWD/corpus/utxo-cache --out <here>.json"
```

The harness's unit-level guards — corpus round-trip/integrity, the replay driver,
the JMH smoke test — run in `gradle check`.
