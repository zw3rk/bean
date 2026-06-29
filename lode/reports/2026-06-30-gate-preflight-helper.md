---
type: Report
title: "CNT/DEX gate preflight helper - 2026-06-30"
---

# CNT/DEX gate preflight helper - 2026-06-30

Scope: add a repeatable local preflight command for the remaining CNT/DEX worker lanes and fix a stale
mempool handoff note. This does not close any production, full-index, mempool, source-authority, or
landing gate.

## Helper

New command:

```sh
scripts/cnt-dex-gate-preflight.sh
```

The command is read-only and emits machine-readable properties for:

- WingRiders production coverage readiness.
- CNT/CIP-26 reload readiness.
- Worker/static deploy evidence readiness.
- Deterministic mainnet mempool proof readiness.
- Full-index audit readiness.
- Splash/Spectrum source-authority readiness.
- VyFinance source-authority readiness.

It also supports fail-closed lane checks such as:

```sh
scripts/cnt-dex-gate-preflight.sh --require-lane=full-index
scripts/cnt-dex-gate-preflight.sh --require-lane=wingriders
```

The helper checks only local paths, tools, and explicit environment markers. It never contacts
production services and never validates secrets.

## Current Artifact

Current local preflight output is archived at:

- [`cnt-dex-gate-preflight-20260629T232931Z.properties`](cnt-dex-gate-preflight-20260629T232931Z.properties)

Current lane state:

- `lane_wingriders_ready=false`
- `lane_cnt_cip26_ready=false`
- `lane_worker_deploy_ready=false`
- `lane_mempool_ready=false`
- `lane_full_index_ready=false`
- `lane_splash_authority_ready=false`
- `lane_vyfinance_authority_ready=false`

Current blockers include missing mainnet index, missing `/srv/bean-index` inputs, missing ClickHouse
access, missing `WORKER_VERSION`, missing controlled-node indicators, and missing source-authority
manifests.

## Mempool Handoff Fix

[Next parallel DEX/CNT worker batch](2026-06-30-next-parallel-dex-cnt-batch.md) previously said
`scripts/public-mempool-recheck.sh` did not have `--max-age-seconds`. That is stale. The deterministic
mempool proof command now includes `--max-age-seconds=120`, and the note correctly treats the flag as
part of the public route freshness gate while still requiring stream, ClickHouse, and browser
cross-checks.

## Verification

```sh
bash scripts/test/cnt-dex-gate-preflight-test.sh
nix develop --accept-flake-config -c shellcheck \
  scripts/cnt-dex-gate-preflight.sh \
  scripts/test/cnt-dex-gate-preflight-test.sh
bash scripts/test/public-mempool-recheck-test.sh
rg -n --fixed-strings -- '--max-age-seconds' \
  scripts/public-mempool-recheck.sh \
  scripts/test/public-mempool-recheck-test.sh \
  lode/reports/2026-06-30-next-parallel-dex-cnt-batch.md
```

The helper test covers the current missing-input state, invalid arguments, unknown lanes,
fail-closed lane requirements, a fully faked ready state, and a partial ClickHouse/index state.
