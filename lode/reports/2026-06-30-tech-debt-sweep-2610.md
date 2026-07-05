---
title: "Rule 7 tech-debt sweep - 2026-06-30"
date: 2026-06-30
type: Report
---

# 2026-06-30 Rule 7 tech-debt sweep

## Scope

- Branch: `work/cnt-dex-followups`
- Pre-sweep `HEAD` commit count: `2610`
- Previous `.tech-debt-baseline`: `2326`
- Gate result before this sweep: `284/50` commits since the last recorded sweep.

This sweep is scoped to the governance ritual evidence and baseline update required by
`make verify-rules`. It does not refactor large classes or change runtime behavior.

## Findings

- `TODO|FIXME|XXX|HACK` scan in the Rule 7 Java directories returned no matches:
  `cbor`, `crypto`, `network-mux`, `network-protocols`, `storage`, `ledger-conway`, `consensus`,
  `config`, and `node-app`.
- Oversized Java files are pre-existing and remain tracked for future dedicated refactors:
  `bean-index/.../OgmiosRpc.java` (`1039`), `plutus-uplc/.../BuiltinCbor.java` (`1050`),
  `node-app/.../Phase2GenesisSoak.java` (`1072`), `bean-wallet/.../UtxoGraphView.java` (`1113`),
  `node-app/.../FromGenesisSync.java` (`1164`),
  `ledger-conway/.../ScriptContextBuilder.java` (`1254`),
  `ledger-conway/.../HardForkApplyTxErrCodec.java` (`1307`),
  `ledger-conway/.../ConwayTx.java` (`1315`), `ledger-conway/.../SnapshotLoader.java` (`1373`),
  `ledger-conway/.../LedgerValidator.java` (`1392`), `plutus-uplc/.../UplcParser.java` (`1405`),
  `ledger-conway/.../LedgerState.java` (`1477`), `node-app/.../FullNodeMain.java` (`1795`), and
  `node-app/.../MultiPeerFollower.java` (`2078`).
- Dependency scan found no unexplained new dependency from this sweep. Current non-test external
  entries are RocksDB JNI, Bouncy Castle, commons-compress, zstd-jni, and JMH.
- No code defect was found during this sweep, so no bug/regression patch was added. The open DEX/CNT
  goal work remains the existing operator, full-index, mempool, source-authority, and linear-landing
  gates recorded in the active plans.

## Verification

- Initial `make verify-rules` failed only at `tech-debt-check` and requested baseline `2610`.
- Rule 7 scan commands completed:
  - `rg -n "TODO|FIXME|XXX|HACK" cbor crypto network-mux network-protocols storage ledger-conway consensus config node-app --glob '*.java'`
  - `find . -name "*.java" -path "*/src/main/*" | grep -v build | xargs wc -l | awk '$1 > 1000' | sort -n`
  - `rg -n "^[[:space:]]*(implementation|api|runtimeOnly)\(" --glob '*.gradle.kts' . | rg -v "test|jqwik|junit|project\("`
- `nix develop --accept-flake-config -c make lint` passed. This includes the local
  `bench-compare`, `perf-diff`, DEX differential, public evidence, pending-order evidence, lode-index,
  and bean-index preview smoke script tests.
- `nix develop --accept-flake-config -c make docs-check` passed.
- `nix develop --accept-flake-config -c make verify-rules` passed after recording
  `.tech-debt-baseline=2610`; `tech-debt-check` reported `0/50` commits since the sweep.
- A separate live RSS/heap sample was not collected in this sweep because the sweep itself changes
  only governance metadata and docs. Runtime deploys should still attach RSS evidence through the
  relevant soak or Fly memory harness before rollout.
