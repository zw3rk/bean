---
type: Report
title: "CNT/DEX rebase Wave 1 validation - 2026-06-30"
---

# CNT/DEX rebase Wave 1 validation - 2026-06-30

Read-only validation after rebasing `work/cnt-dex-followups` onto local `master`
`9d5ca4f9d`. At the start of this validation the branch head was `e955b6488`, the branch relation
was `master...HEAD = 0 148`, and `git rev-list --count --merges master..HEAD` returned `0`.

## Public API Drift

Spark public-drift worker checked:

- `https://sentry-api.kalxas.com/v1/dex/coverage`
- `https://sentry-api.kalxas.com/v1/status`
- `scripts/cip26-public-evidence.sh --network=mainnet --timeout=30 --require-dex-order-detail`

Result: pass. Status and coverage agree:

- `implemented_dexes`: `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`
- `public_row_dexes`: `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`

CNT/CIP-26 and DEX evidence passed, including public CNT evidence, public DEX coverage, global
trade evidence, order-detail evidence, HOSKY evidence, and public DEX pair evidence. This does not
claim WingRiders public coverage.

## Local Preflight

Source refresh, 2026-07-05: current `scripts/cnt-dex-gate-preflight.sh` now exposes one
`minswap-v2` lane. The split `minswap-v2-package` / `minswap-v2-runtime` rows below are the historical
artifact from this Wave 1 validation.

`scripts/cnt-dex-gate-preflight.sh` reported every local/operator lane blocked:

- `wingriders`: blocked
- `cnt-cip26`: blocked
- `worker-deploy`: blocked
- `mempool`: blocked
- `full-index`: blocked
- `splash-authority`: blocked
- `vyfinance-authority`: blocked
- `minswap-v2-package`: blocked
- `minswap-v2-runtime`: blocked

No lane is ready to start locally. Missing inputs include WingRiders raw export or immutable DB,
mainnet index path, ClickHouse access, `WORKER_VERSION`, CIP-26 registry mirror, controlled-node
topology and socket, source-authority manifests, release tarball/hash, Minswap V2 pool-pairs URL,
and Cloudflare deploy token.

## Master-Change Impact

The Spark impact worker inspected `822d5e199..9d5ca4f9d` and found the 15 new master commits are
RocksDB/backend/query-profile changes. Relevant overlap is in query/API surfaces, especially
`RichHttpServer`, `KupoHttpServer`, UTxO RPC query guards, token leaderboard ranking, and RocksDB
projection persistence. No DEX decoder/export or CNT export script changes were found.

Concrete behavior to keep in mind:

- full-scan query APIs are now explicitly guarded;
- `/cnt/tokens` has bounded limit handling;
- existing RocksDB directories now need matching projection metadata unless explicitly allowed.

No DEX/CNT regression requiring a code patch was found.

## Lode Coherence

The Spark coherence worker found no current-state drift requiring a patch:

- accepted public rows remain `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`;
- `WINGRIDERS_V2` remains implemented/local-ready only;
- operator-gated lanes remain blocked on explicit inputs;
- repeated missing-item entries are historical/proof-oriented, not duplicate active blockers.

## Verification

Baseline docs and focused tests passed:

```sh
git diff --check
bash scripts/lode-check.sh
bash scripts/lode-index.sh --check
nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test \
  --tests 'com.zw3rk.bean.index.http.RichHttpServerTest' \
  --tests 'com.zw3rk.bean.index.dex.MinswapV2QueryIndexPoolPairResolverTest'
nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test \
  --tests 'com.zw3rk.bean.index.http.KupoHttpServerTest' \
  --tests 'com.zw3rk.bean.index.utxorpc.UtxoRpcServiceTest' \
  --tests 'com.zw3rk.bean.index.utxorpc.UtxoRpcServerTest' \
  --tests 'com.zw3rk.bean.index.http.RichHttpServerTest' \
  --tests 'com.zw3rk.bean.index.backend.RocksDbBackendFactoryTest' \
  --tests 'com.zw3rk.bean.index.BeanIndexProjectionAssemblyTest' \
  --tests 'com.zw3rk.bean.index.BeanIndexBackendSelectionTest'
```

Wave 2 is skipped: no stale docs wording and no concrete code regression were found.
