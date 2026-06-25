---
type: Report
title: "Tech-debt sweep — baseline 1896"
---

# Tech-debt sweep — baseline 1896

Run after the CNT/DEX fast-forward to `master` on 2026-06-25.

## Checks

- `rg TODO|FIXME|XXX|HACK ... -g '*.java'`: one stale `S18 TODO` wording in `ChainSyncResponder`; cleaned to refer to the old item without leaving a TODO marker.
- Tracked Java files over 1000 lines: existing hotspots remain (`Builtins`, `FullNodeMain`, `HardForkApplyTxErrCodec`, `ConwayTx`, `LedgerValidator`, `MultiPeerFollower`, `LedgerState`, `FromGenesisSync`, `UtxoGraphView`, `SnapshotLoader`, `OgmiosRpc`, `ScriptContextBuilder`). No CNT/DEX file crossed the threshold.
- Runtime dependency scan: existing non-project deps are `jmh-core`, `bcprov-jdk18on`, `commons-compress`, and `zstd-jni`; no new dependency family was introduced by the sweep.
- `make lint`: passed; test-pairing still reports broad advisory coverage gaps.
- `make docs-check`: passed.
- Deploy smoke after the CNT/DEX merge: Worker CNT/DEX routes returned HTTP 200; Box A sentry services active; Box B preview/preprod/mainnet rich APIs returned HTTP 200 for `/cnt/tokens?limit=1`.

## Baseline

Recorded `.tech-debt-baseline = 1896`.
