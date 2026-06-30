---
type: Report
title: "CNT/DEX gate preflight helper - 2026-06-30"
---

# CNT/DEX gate preflight helper - 2026-06-30

Scope: add a repeatable local preflight command for the remaining CNT/DEX worker lanes, fix a stale
mempool handoff note, and keep the Minswap V2 production pending-intent package/runtime gates visible.
This does not close any production, full-index, mempool, source-authority, Minswap V2 live-proof, or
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
- Minswap V2 package/release readiness for the `packages.bean-sentry` deployment path.
- Minswap V2 runtime/live-proof readiness for production pending-intent decoding.

It also supports fail-closed lane checks such as:

```sh
scripts/cnt-dex-gate-preflight.sh --require-lane=full-index
scripts/cnt-dex-gate-preflight.sh --require-lane=wingriders
scripts/cnt-dex-gate-preflight.sh --require-lane=minswap-v2-runtime
```

The helper checks only local paths, tools, and explicit environment markers. It never contacts
production services and never validates secrets.

## Current Artifact

Current local preflight output is archived at:

- [`cnt-dex-gate-preflight-20260629T235724Z.properties`](cnt-dex-gate-preflight-20260629T235724Z.properties)

Current lane state:

- `lane_wingriders_ready=false`
- `lane_cnt_cip26_ready=false`
- `lane_worker_deploy_ready=false`
- `lane_mempool_ready=false`
- `lane_full_index_ready=false`
- `lane_splash_authority_ready=false`
- `lane_vyfinance_authority_ready=false`
- `lane_minswap_v2_package_ready=false`
- `lane_minswap_v2_runtime_ready=false`

Current blockers include missing mainnet index, missing `/srv/bean-index` inputs, missing ClickHouse
access, missing `WORKER_VERSION`, missing controlled-node indicators, and missing source-authority
manifests. The Minswap V2-specific blockers are:

- `sentry_release_tarball`
- `sentry_release_hash`
- `minswap_v2_pool_pairs_url`
- `controlled_topology`
- `cardano_node`
- `cardano_socket`
- `clickhouse`
- `worker_version`

## Minswap V2 Lane Extension

The helper now has explicit lanes for the two open production pending-intent items in
[`bean-cnt-dex-analytics.md`](../plan/bean-cnt-dex-analytics.md):

- `minswap-v2-package`: checks for a built `make sentry-release` tarball and SRI hash before the
  flake `packages.bean-sentry` release bump can be treated as ready.
- `minswap-v2-runtime`: checks for a configured pool-pair snapshot URL plus the same controlled-node,
  Unix socket, ClickHouse, and Worker-version markers needed to capture live mainnet pending/filled
  proof.

Both lanes are read-only marker checks. They do not contact production services and do not claim that
the release was published, deployed, fresh on mainnet, or observed in live pending/filled stream data.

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
fail-closed lane requirements, a fully faked ready state, a partial ClickHouse/index state, and a
partial Minswap V2 runtime-marker state.
