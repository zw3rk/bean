---
type: Report
title: "CNT/DEX gate preflight refresh - 2026-06-30 06:11 UTC"
---

# CNT/DEX gate preflight refresh - 2026-06-30 06:11 UTC

Scope: read-only local preflight for the remaining CNT/DEX backlog lanes. This report records current
start blockers only. It does not close production coverage, reload, deploy, mempool, full-index,
source-authority, or final landing gates.

Run id: `20260630T061114Z`

**2026-07-05 source refresh:** the archived files below are historical output. Current
`scripts/cnt-dex-gate-preflight.sh` writes an evidence directory via `--out-dir=<dir>` and uses the
unified lane name `minswap-v2`; it no longer accepts `--out` or `minswap-v2-package`.

Artifacts:

- Baseline:
  [`cnt-dex-gate-preflight-20260630T061114Z/preflight.properties`](cnt-dex-gate-preflight-20260630T061114Z/preflight.properties)
- Supplemental local package probe:
  [`cnt-dex-gate-preflight-20260630T061114Z/preflight-with-sentry-release.properties`](cnt-dex-gate-preflight-20260630T061114Z/preflight-with-sentry-release.properties)

Command:

```sh
scripts/cnt-dex-gate-preflight.sh \
  --out-dir=lode/reports/cnt-dex-gate-preflight-20260630T061114Z

SENTRY_RELEASE_TARBALL=build/bean-sentry-dist-fbb64de1d.tar.gz \
SENTRY_RELEASE_HASH=sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M= \
  scripts/cnt-dex-gate-preflight.sh \
  --require-lane=minswap-v2 \
  --out-dir=lode/reports/cnt-dex-gate-preflight-20260630T061114Z
```

## Result

The baseline run, which intentionally used only ambient environment, found only the local Wrangler/npx
tool probe ready. A supplemental local package probe with the ignored release tarball and matching SRI
hash found `lane_minswap_v2_package_ready=true`.

Every production, index, source-authority, mempool/live, runtime, deploy, and final-landing lane still
has missing start inputs.

| Lane | Ready | Blockers |
| --- | --- | --- |
| WingRiders production coverage | false | `immutabledb_or_raw_export`, `clickhouse`, `worker_version` |
| CNT/CIP-26 production reload | false | `registry_mirror`, `mainnet_index`, `clickhouse` |
| Worker/static deploy evidence | false | `cloudflare_token`, `worker_version` |
| Deterministic mempool/live proof | false | `controlled_topology`, `cardano_node`, `cardano_socket`, `clickhouse`, `worker_version` |
| Full-index protocol audits | false | `mainnet_index` |
| Splash/Spectrum source authority | false | `splash_manifest` |
| VyFinance source authority | false | `vyfinance_manifest` |
| Minswap V2 local release package probe | true with supplemental env | none |
| Minswap V2 runtime/live proof | false | `minswap_v2_pool_pairs_url`, `controlled_topology`, `cardano_node`, `cardano_socket`, `clickhouse`, `worker_version` |

## Local probes

- `wrangler_or_npx_ready=true`
- `index_ready=false`
- `immutabledb_ready=false`
- `registry_ready=false`
- `clickhouse_ready=false`
- `worker_version_ready=false`
- `cloudflare_token_ready=false`
- `controlled_topology_ready=false`
- `cardano_node_ready=false`
- `cardano_socket_ready=false`
- `splash_authority_ready=false`
- `vyfinance_authority_ready=false`
- `minswap_v2_pool_pairs_url_ready=false`
- Supplemental package probe: `sentry_release_tarball_ready=true`,
  `sentry_release_hash_matches=true`, `lane_minswap_v2_package_ready=true`

## Gate status

The remaining todo entries stay open. The next useful work requires at least one external input:
production export/load credentials, a complete mainnet off-heap/LSM index, source-authority manifests,
controlled-node mempool evidence, Minswap V2 runtime configuration, a concrete Worker deploy/reload
window, or final landing approval. The supplemental package probe closes only the local package-check
ambiguity in this report; it does not publish a production bundle or close runtime/deploy evidence.
