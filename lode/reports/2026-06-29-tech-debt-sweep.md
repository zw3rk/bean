---
title: "Rule 7 tech-debt sweep - 2026-06-29"
date: 2026-06-29
type: Report
---

# 2026-06-29 Rule 7 tech-debt sweep

## Scope

- Branch: `configurable-bean-index-backends`
- Pre-sweep `HEAD` commit count: `2326`
- Previous `.tech-debt-baseline`: `2248`
- Gate result before this sweep: `78/50` commits since the last recorded sweep.

This sweep is scoped to the governance ritual evidence, a stale local CIP-26/CNT reload test fixture,
and the lode todo ledger. It does not refactor existing large classes or change runtime behavior.

## Findings

- `TODO|FIXME|XXX|HACK` scan in the Rule 7 Java directories returned no matches:
  `cbor`, `crypto`, `network-mux`, `network-protocols`, `storage`, `ledger-conway`, `consensus`,
  `config`, and `node-app`.
- Oversized Java files are pre-existing and remain tracked for future dedicated refactors:
  `bean-wallet/.../UtxoGraphView.java` (`1113`), `node-app/.../FullNodeMain.java` (`1446`),
  `node-app/.../MultiPeerFollower.java` (`1206`), `node-app/.../FromGenesisSync.java` (`1164`),
  `bean-index/.../OgmiosRpc.java` (`1039`), `plutus-uplc/.../UplcParser.java` (`1405`),
  `plutus-uplc/.../Builtins.java` (`2884`), and seven `ledger-conway` files over `1000` lines.
- Dependency scan found no unexplained new dependency from this sweep. Current non-test external
  entries are JMH, Bouncy Castle, commons-compress, zstd-jni, and rocksdbjni.
- Concrete local finding fixed: `scripts/test/cip26-cnt-reload-test.sh` had a stale fake
  `/v1/dex/coverage` fixture that omitted `public_row_dexes`. The smoke now matches the Worker/public
  evidence contract.
- Missing-item tracking was refreshed in `lode/plan/bean-cnt-dex-analytics.md` so the latest DEX label,
  CNT/CIP-26, pending-order, deploy/status, and GeniusYield local hardening tasks are explicit todo
  entries.

## Verification

- `bash scripts/test/cip26-cnt-reload-test.sh` passed.
- `make lint` passed. This includes the local `bench-compare` and `perf-diff` gates.
- `make docs-check` passed.
- `make verify-rules` passed before commit with `tech-debt: 0/50 commits since last sweep`; after the
  amended sweep commit it passed again with `tech-debt: 1/50 commits since last sweep`.
- `git diff --check` passed.
- A separate live RSS/heap sample was not collected in this sweep because the edited files are docs,
  governance metadata, and a shell-test fixture rather than runtime code. Runtime changes should still
  attach RSS evidence through the soak or Fly memory harness before rollout.
