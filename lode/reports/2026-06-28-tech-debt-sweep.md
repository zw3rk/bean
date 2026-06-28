---
type: Report
title: "Tech-debt sweep — baseline 2148"
---

# Tech-debt sweep — baseline 2148

Run on 2026-06-28 after the MuesliSwap AMM Deposit and bounded OneSideDeposit search checkpoints.

## Checks

- Debt marker sweep over the runbook's Java module set:
  `grep -rnE "TODO|FIXME|XXX|HACK" --include="*.java" cbor crypto network-mux network-protocols
  storage ledger-conway consensus config node-app` returned no matches.
- Tracked Java files over 1000 lines, excluding `.claude` worktrees, remain known hotspots:
  `Builtins`, `FullNodeMain`, `HardForkApplyTxErrCodec`, `ConwayTx`, `LedgerValidator`,
  `MultiPeerFollower`, `LedgerState`, `FromGenesisSync`, `UtxoGraphView`, `SnapshotLoader`,
  `OgmiosRpc`, `ScriptContextBuilder`, and `UplcParser`.
- File-size triage:
  - `LedgerValidator` remains ADR-gated by
    [ADR-0015](../decisions/0015-split-ledger-validator-utxo-utxow.md).
  - `Builtins` remains ADR-gated by
    [ADR-0016](../decisions/0016-extract-data-cbor-from-builtins.md).
  - `FullNodeMain`, `MultiPeerFollower`, and `FromGenesisSync` are active node/sync orchestration
    files; split after current producer/follower churn settles.
  - `SnapshotLoader`, `LedgerState`, and `HardForkApplyTxErrCodec` are recorded size-pressure
    candidates for future focused extraction, not safe opportunistic sweep edits.
  - `ConwayTx`, `ScriptContextBuilder`, and `UplcParser` remain cohesive enough to leave during this
    sweep.
- Runtime dependency scan, excluding `.claude` worktrees:
  `jmh-core` in `benchmark`, `bcprov-jdk18on` in `crypto`, `commons-compress` and `zstd-jni` in
  `node-app`, and `rocksdbjni` in `bean-index`.
  - `commons-compress`/`zstd-jni` are the ADR-0014 Mithril snapshot decompression exception.
  - `rocksdbjni` is backend-local and documented in
    [configurable-backend-rocksdb-follow-on.md](../plan/configurable-backend-rocksdb-follow-on.md).
  - `jmh-core` is confined to the benchmark module, not the product runtime path.
- `nix develop --accept-flake-config -c make lint`: passed. The test-pairing checker still emits
  broad advisory warnings and exited successfully.
- `nix develop --accept-flake-config -c make docs-check`: passed with the existing ADR numbering
  warnings.
- MuesliSwap documentation reconciliation: stale old/new AMM and generic non-swap checklist wording
  in [muesliswap.md](../research/dex/muesliswap.md) was updated to match current evidence:
  two old/new vectors plus real `Withdraw`/`Deposit` non-swap vectors are pinned; `OneSideDeposit`,
  malformed/wrong-address negatives, external comparison, backfill/load, and public evidence remain
  open.
- Performance smoke coverage: the lightweight performance/differential script tests under `make lint`
  passed (`bench-compare-test`, `perf-diff-test`, and DEX differential smoke). A full RSS/heap
  measurement was not rerun in this local sweep because it requires the production-like replay/runtime
  harness and no performance-sensitive runtime code changed in this checkpoint.

## Follow-up Backlog

- Implement ADR-0015: extract UTXOW witness rules from `LedgerValidator` into a focused same-module
  validator, preserving behavior and existing ledger tests.
- Split `FullNodeMain` startup composition into snapshot/bootstrap loading, validation/governance
  wiring, peer/follow wiring, and producer wiring helpers.
- Extract domain-specific snapshot readers from `SnapshotLoader` so CBOR navigation stays shared but
  stake, pparams, gov-state, nonce/block-count loading live in focused helpers.
- Extract governance proposal deposit lifecycle and stake/pool certificate mutation helpers from
  `LedgerState` without changing the single-writer rollback contract.
- If `HardForkApplyTxErrCodec` changes again, split failure-family encode/decode helpers from shared
  Mary value/output codec utilities.
- Extract peer session lifecycle, peer health, and branch-selection/fetch logic from
  `MultiPeerFollower` after follower churn settles.
- After from-genesis sync stabilizes, split `FromGenesisSync` into header collection,
  block-fetch scheduling, peer-pool scoring, and store/ledger application components.

## Baseline

Recorded `.tech-debt-baseline = 2148`.
