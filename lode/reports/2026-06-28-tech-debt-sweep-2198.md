---
type: Report
title: "Tech-debt sweep — baseline 2198"
---

# Tech-debt sweep — baseline 2198

Run on 2026-06-28 after the DEX decoder hardening checkpoints reached 50 commits since the previous
rule-7 sweep.

## Checks

- Debt marker sweep over the runbook's Java module set:
  `rg -n "TODO|FIXME|XXX|HACK" --glob '*.java' cbor crypto network-mux network-protocols storage
  ledger-conway consensus config node-app` returned no matches.
- Tracked Java files over 1000 lines, excluding `.claude` worktrees:
  `UtxoGraphView`, `FullNodeMain`, `MultiPeerFollower`, `FromGenesisSync`, `OgmiosRpc`,
  `UplcParser`, `Builtins`, `SnapshotLoader`, `HardForkApplyTxErrCodec`, `LedgerState`,
  `ScriptContextBuilder`, `ConwayTx`, and `LedgerValidator`.
- File-size triage:
  - `LedgerValidator` remains ADR-gated by
    [ADR-0015](../decisions/0015-split-ledger-validator-utxo-utxow.md).
  - `Builtins` remains ADR-gated by
    [ADR-0016](../decisions/0016-extract-data-cbor-from-builtins.md).
  - `FullNodeMain`, `MultiPeerFollower`, and `FromGenesisSync` remain active node/sync orchestration
    files; split after producer/follower churn settles.
  - `SnapshotLoader`, `LedgerState`, and `HardForkApplyTxErrCodec` remain focused extraction
    candidates, not opportunistic edits for this DEX-tracking checkpoint.
  - `ConwayTx`, `ScriptContextBuilder`, `UplcParser`, `OgmiosRpc`, and `UtxoGraphView` remain known
    size-pressure files to revisit when the owning feature area changes.
- Runtime dependency scan, excluding test and project dependencies:
  `jmh-core` in `benchmark`, `bcprov-jdk18on` in `crypto`, `commons-compress` and `zstd-jni` in
  `node-app`, and `rocksdbjni` in `bean-index`.
  - `commons-compress`/`zstd-jni` are the ADR-0014 Mithril snapshot decompression exception.
  - `rocksdbjni` is backend-local and documented by the configurable-backend follow-on work.
  - `jmh-core` is confined to the benchmark module, not the product runtime path.
- `nix develop --accept-flake-config -c make lint`: passed. The test-pairing checker still emits
  broad advisory warnings and exits successfully; script smoke tests passed, including DEX/CNT
  evidence helpers and preview smoke.
- `nix develop --accept-flake-config -c make docs-check`: passed with the existing ADR numbering
  warnings.
- Performance smoke coverage: the lightweight performance/differential script tests under `make lint`
  passed (`bench-compare-test`, `perf-diff-test`, and DEX differential smoke). A full RSS/heap
  measurement was not rerun in this local sweep because this checkpoint only added decoder tests,
  lode tracking, and an opt-in decoder factory.

## Follow-up Backlog

- Implement ADR-0015: extract UTXOW witness rules from `LedgerValidator`.
- Split `FullNodeMain` startup composition after current node/bootstrap changes settle.
- Extract domain-specific snapshot readers from `SnapshotLoader`.
- Extract governance proposal deposit lifecycle and stake/pool certificate mutation helpers from
  `LedgerState`.
- Split `HardForkApplyTxErrCodec` by failure family if it changes again.
- Extract peer session lifecycle, peer health, and branch-selection/fetch logic from
  `MultiPeerFollower` after follower churn settles.
- After from-genesis sync stabilizes, split `FromGenesisSync` into header collection,
  block-fetch scheduling, peer-pool scoring, and store/ledger application components.

## Baseline

Recorded `.tech-debt-baseline = 2198`.
