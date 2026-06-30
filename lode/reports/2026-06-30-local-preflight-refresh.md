---
type: Report
title: "Local CNT/DEX preflight refresh - 2026-06-30"
---

# Local CNT/DEX preflight refresh - 2026-06-30

Scope: refresh the local, no-secret start-readiness probes after rebasing `work/cnt-dex-followups`
onto the latest `master`. This does not close production, full-index, mempool, source-authority, or
landing gates.

## Run

- Capture time: `2026-06-30T01:14:45Z`
- Branch: `work/cnt-dex-followups`
- Artifact: `cnt-dex-gate-preflight-20260630T010000Z.properties`

Commands:

```sh
bash scripts/test/cnt-dex-gate-preflight-test.sh
scripts/cnt-dex-gate-preflight.sh \
  --out=lode/reports/cnt-dex-gate-preflight-20260630T010000Z.properties
```

Result:

- `cnt-dex-gate-preflight-test`: passed.
- `lane_wingriders_ready=false`
- `lane_cnt_cip26_ready=false`
- `lane_worker_deploy_ready=false`
- `lane_mempool_ready=false`
- `lane_full_index_ready=false`
- `lane_splash_authority_ready=false`
- `lane_vyfinance_authority_ready=false`
- `lane_minswap_v2_package_ready=false`
- `lane_minswap_v2_runtime_ready=false`

Only `wrangler_or_npx_ready=true` is locally satisfied. The remaining blockers still require
production paths, ClickHouse access, a complete mainnet index, controlled-node/cardano-node evidence,
release artifacts, pool-pair runtime URL, or primary source-authority manifests.
