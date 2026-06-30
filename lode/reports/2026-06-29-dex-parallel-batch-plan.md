---
type: Report
title: "DEX parallel backlog batch - 2026-06-29"
---

# DEX parallel backlog batch - 2026-06-29

Scope: next DEX/CNT worker batch while mainnet-index-dependent Muesli evidence remains gated. This
plan does not claim new public coverage. Public coverage still requires implementation, export,
ClickHouse load, `/v1/status` and `/v1/dex/coverage` agreement, label evidence, and dashboard
evidence.

## Branch State

- Branch: `work/cnt-dex-followups`.
- Worktree: clean before this batch-plan edit.
- Current deployed Worker when this batch started: `0.1.0+220462deb1f7`.
- Current public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`.

## Parallel Local Batch

- [x] MuesliSwap order-book API aggregate isolation.
  - Owner: worker `Turing the 4th` (`019f1395-4338-7730-ad52-45c7849d3e5c`).
  - Files: `bean-index/src/test/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookFillDecoderTest.java`.
  - Result: the existing real `FullMatch` fixture now proves order-book fills do not populate
    AMM-derived `DexApi` pools, pairs, volumes, trades, or OHLC.
  - Verification: `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test --tests com.zw3rk.bean.index.dex.MuesliSwapOrderBookFillDecoderTest`.
  - Safe in parallel: yes; test-only, Muesli order-book scope.
- [x] SundaeSwap V3 exporter/non-swap guard.
  - Owner: worker `Ampere the 4th` (`019f1395-627f-7ba2-9a40-328398ee3fde`).
  - Files: `bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolSpendFixtureTest.java`.
  - Result: existing real non-swap pool-spend fixtures now prove pool-state export is emitted while
    `dex_swap` and `dex_orderbook_fill` rows stay empty.
  - Verification: `nix develop --accept-flake-config -c gradle :bean-index:test --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolSpendFixtureTest`.
  - Safe in parallel: yes; test-only, Sundae/exporter scope.
- [x] Backlog assignment audit.
  - Owner: explorer `Cicero the 4th` (`019f1395-7dc4-77d0-91c3-0d731077f575`).
  - Files: none.
  - Result: confirmed no public/operator/source-authority gate can be closed locally; identified
    WingRiders production coverage, CNT/CIP-26 reload, deploy evidence, mempool proof, live
    pending/filled proof, Muesli/Genius/Splash/VyFinance source/index work, and final linear landing
    as the next assignable gated batches.
  - Safe in parallel: yes; read-only.

## Operator-Gated Batch

- [ ] WingRiders production coverage.
  - Needs Box B export/index paths, Box A ClickHouse staging/promotion, Worker/static deploy, and
    `--require-dex=WINGRIDERS_V2` public evidence.
  - Safe in parallel with local test work: yes, but requires operator access.
- [ ] CNT/CIP-26 recurring reload evidence.
  - Needs registry mirror refresh/provenance, `--cip26-dir`, staged ClickHouse swap, public CNT label
    evidence, and archived artifacts.
  - Safe in parallel with DEX decoder work: yes, but requires production access.
- [ ] Worker/static deploy evidence after every DEX/CNT route change.
  - Needs `/v1/status`, `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`,
    `/v1/dex/trades`, `/v1/dex/orderbook/fills`, `/v1/cnt/tokens`, label audits, and dashboard
    screenshot evidence.
  - Safe in parallel with protocol research: yes, but should run after the deploy target is known.
- [ ] Deterministic mainnet mempool and live pending/filled proof.
  - Needs controlled-node inbound feed, body capture, stream-frame evidence, and real pending/filled DEX
    order traffic.
  - Safe in parallel with DEX backfills: yes, but blocked on live input availability.

## Source/Index-Gated Batch

- [ ] MuesliSwap AMM `OneSideDeposit` public coverage gate.
  - Needs a real indexed-chain vector or equivalent oracle row; current bounded search did not find
    one.
- [ ] MuesliSwap and GeniusYield public order-book coverage.
  - Needs real fill/cancel vectors, transaction-context decoder proof, export/load, route evidence, and
    UI/status evidence.
- [ ] Splash/Spectrum public coverage.
  - Needs primary deployed-contract mapping/source authority, broader vectors, registered decoders,
    export/load, and public evidence.
- [ ] VyFinance public coverage.
  - Needs primary deployed-source/hash authority or a signed operator manifest before registration.
- [ ] Final linear landing.
  - Needs accepted local/operator commits and a fast-forward-only integration window; no merge commits.

## Already Complete - Do Not Reassign

- Current public DEX/CNT base URL and route map are known: `https://sentry-api.kalxas.com`.
- SundaeSwap V3 is already public coverage.
- Current mainnet CNT table is CIP-26-enriched; only recurring reload health remains open.
- Filtered DEX pairs, trades, and volume routes have current public deploy evidence at Worker
  `0.1.0+220462deb1f7`.

## Current Batch After Minswap V2 Local Evidence

Scope: next worker split after local Minswap V2 pending-intent evidence hardening landed in
`f8a67f0fda`. This batch keeps local planning separate from production claims. It must not mark any
public coverage, reload, mempool, full-index, authority, or linear-landing gate complete without the
named evidence.

Current local preflight:

```text
branch=work/cnt-dex-followups
master...HEAD=0 89
merge_commits_in_master..HEAD=0
MAINNET_LSM_DIR=
MAINNET_OFF_HEAP_INDEX=
CLICKHOUSE_HTTP_URL=
WORKER_VERSION=
PUBLIC_API_BASE=
/srv/bean-index/lsm/mainnet/current: missing
/srv/bean-index/lsm/mainnet: missing
/srv/bean-index/fg/mainnet-fg.db: missing
clickhouse-client: missing
wrangler deploy credentials: not present in this worktree
controlled-node inputs: not present in this worktree
```

Active parallel audit agents:

- [x] Backlog classifier: `Hooke the 4th` (`019f13b4-f121-78d3-abc8-5e845c1ceafb`) completed a
  read-only split of the current lode todos into locally unblocked work, deploy/operator/live-input
  gates, and next disjoint worker prompts. Result: no clean unchecked local implementation/test task
  remains under the current constraints, and final fast-forward landing is not safe to assign until
  all accepted commits and operator evidence are present.
- [x] Public/deploy evidence auditor: `James the 4th`
  (`019f13b5-024c-7273-8b0f-7b4f71d2b42f`) reran the no-secret public checks successfully against
  `https://sentry-api.kalxas.com`. Result: live Worker is `0.1.0+220462deb1f7` at git
  `220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed `2026-06-29T13:12:20Z`; implemented DEXes
  are `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, and `WINGRIDERS_V2`; public row DEXes remain
  `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- [x] Protocol/source/full-index auditor: `Linnaeus the 4th`
  (`019f13b5-14ef-7940-b06b-4af12b3b9bb8`) confirmed the remaining protocol gates are input-bound:
  Splash/Spectrum and VyFinance need primary deployed-source/hash authority, WingRiders needs
  production backfill/load/public evidence, Sundae residual order-kind evidence needs a full-index
  audit, Minswap V2 production proof needs controlled live mempool traffic, and MuesliSwap/GeniusYield
  need real-vector full-index discovery.

No-secret public recheck commands:

```sh
OUT=lode/reports/public-dex-cnt-recheck-$(date -u +%Y%m%dT%H%M%SZ)
mkdir -p "$OUT"
curl -fsS --max-time 30 https://sentry-api.kalxas.com/v1/status > "$OUT/status.json"
curl -fsS --max-time 30 'https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet' > "$OUT/dex-coverage.json"
bash scripts/cip26-public-evidence.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --require-dex-order-detail --timeout=30 | tee "$OUT/cip26-public-evidence.txt"
bash scripts/dex-pair-label-audit.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --require-dex=MINSWAP_V1 --require-dex=MINSWAP_V2 --require-dex=SUNDAESWAP_V3 --timeout=30 --out="$OUT/dex-pair-label-audit.json" | tee "$OUT/dex-pair-label-audit.txt"
bash scripts/cnt-label-audit.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --timeout=30 --out="$OUT/cnt-label-audit.json" | tee "$OUT/cnt-label-audit.txt"
```

These commands are evidence refreshes for the already public row set. They are not a substitute for
`scripts/dex-cnt-operational-evidence.sh` after a production reload/deploy.

Next handoff-ready worker prompts:

- [ ] Minswap V2 production pending-intent worker.
  - Ownership: `sentry-ingest` runtime config plus evidence artifacts only; do not edit decoder code
    unless live evidence exposes a specific bug.
  - Inputs needed: production bean-index endpoint
    `/dex/minswap-v2/pool-pairs`, `chainhub.url`, `chainhub.token`, `coordinator.url`, and a
    controlled mainnet ingest process.
  - Config to set: `dex.minswap.v2.pool.pairs.url`,
    `dex.minswap.v2.pool.pairs.refresh.millis`, and
    `dex.minswap.v2.pool.pairs.stale.millis`.
  - Acceptance: cache freshness is archived against mainnet, at least one real `MINSWAP_V2`
    `pending_order` has decoded intent, and at least one consumed-output filled/reconciled event is
    captured. Missing, stale, duplicate, malformed, or hash-only context must still leave orders
    visible without guessed intent.
- [ ] Full-index protocol-discovery worker.
  - Ownership: audit-output JSON under `lode/reports/` and follow-up fixture todo entries only.
  - Inputs needed: complete mainnet off-heap/LSM index or db-sync-equivalent source.
  - Commands: run `:bean-index:sundaeV3OrderAudit`, `:bean-index:sundaeV3PoolSpendAudit`,
    `:bean-index:muesliAmmOneSideDepositAudit`, `:bean-index:muesliOrderBookAudit`,
    `:bean-index:geniusYieldOrderBookAudit`, and `:bean-index:splashSpectrumConsumedOrderAudit` with
    fail-closed `--require-*` gates and archive JSON output before assigning decoder/fixture workers.
  - Splash/Spectrum command shape:
    `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:splashSpectrumConsumedOrderAudit -PsplashSpectrumConsumedOrderAuditArgs="--off-heap-index=<MAINNET_OFF_HEAP_INDEX> --out=lode/reports/<run>-splash-spectrum-consumed-orders.json --require-spent-order --require-consumed-tx --require-before-pool-context --require-after-pool-context"`.
  - Sundae residual order-kind command shape:
    `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3OrderAudit -PsundaeV3OrderAuditArgs="--off-heap-index=<MAINNET_OFF_HEAP_INDEX> --out=lode/reports/<run>-sundae-v3-order-audit.json --require-record-order"`.
  - Sundae residual pool-spend command shape:
    `nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit -PsundaeV3PoolSpendAuditArgs="--off-heap-index=<MAINNET_OFF_HEAP_INDEX> --out=lode/reports/<run>-sundae-v3-pool-spend-audit.json --require-non-swap-order --require-after-pool-context"`.
- [ ] WingRiders production coverage worker.
  - Ownership: `scripts/wingriders-v2-backfill-load.sh`, Box B export, Box A staged ClickHouse
    promotion, Worker/static coverage metadata, and archived evidence.
  - Inputs needed: Box B mainnet index paths, Box A ClickHouse access, Cloudflare deploy credentials,
    and a production window.
  - Acceptance: `public_row_dexes` includes `WINGRIDERS_V2`,
    `scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2` passes, filtered public
    route samples are non-empty, label audits pass, and dashboard evidence is archived.
  - Dry/filter command shape:
    `scripts/wingriders-v2-backfill-load.sh --network=mainnet --immutabledb=<MAINNET_IMMUTABLEDB> --raw-out-dir=<raw> --filtered-dir=<filtered> --filter-only`.
  - Public-claim command shape:
    `scripts/wingriders-v2-backfill-load.sh --network=mainnet --immutabledb=<MAINNET_IMMUTABLEDB> --raw-out-dir=<raw> --filtered-dir=<filtered> --public-route-evidence=<file> --claim-public-coverage -- <clickhouse args>`.
- [ ] CNT/CIP-26 recurring reload worker.
  - Ownership: `scripts/cip26-registry-refresh.sh`, `scripts/cip26-cnt-reload.sh`, export/load
    artifacts, and public CNT label evidence.
  - Inputs needed: Box B registry mirror, export path, Box A ClickHouse promotion access, and public
    route window.
  - Acceptance: non-zero `cip26_rows`, staged ClickHouse swap, `/v1/cnt/tokens`, `/v1/cnt/token`,
    `cnt-label-audit`, HOSKY label proof, and dashboard evidence are archived for the refresh.
- [ ] Worker/static deploy evidence worker.
  - Ownership: route evidence bundle only after a concrete Worker/static deploy or DEX/CNT reload.
  - Inputs needed: deploy target and credentials.
  - Acceptance: `/v1/status`, `/v1/dex/coverage`, `/v1/dex/pools`, `/v1/dex/pairs`,
    `/v1/dex/volume`, no-pair `/v1/dex/trades`, `/v1/dex/orderbook/fills`, `/v1/cnt/tokens`,
    `/v1/cnt/token`, label audits, Worker version metadata, and observatory screenshot or HTML
    evidence are archived.
- [ ] Source-authority worker for Splash/Spectrum and VyFinance.
  - Ownership: primary-source or signed-operator manifest evidence only.
  - Inputs needed: authoritative deployed-contract/source/hash mapping for unresolved
    Splash/Spectrum families and VyFinance validators/policies.
  - Acceptance: exact live credentials map to source/deployed artifacts, or the public coverage gates
    remain blocked with updated lode evidence.
  - Splash/Spectrum unresolved families include `cfmm:v2`, `cfmm:v4`, `stable:v1`, and both
    `weighted:v1` credentials.
  - VyFinance must remain provisional until public contract source, official deployed hashes, an audit
    appendix/hash list, or a signed operator manifest exists; app/API-observed identifiers are not
    enough for public registration.

Non-assignable locally until inputs change:

- [ ] Do not spawn implementation workers for public coverage, deploy/reload closure, deterministic
  mainnet mempool proof, live pending/filled proof, or final fast-forward landing unless the required
  external inputs are present.
- [ ] Do not close the goal on planning alone. Completion still requires the open production/operator
  gates in the analytics and UI polish todo ledgers to be checked with evidence.

Local non-goals for this batch:

- Re-running current public no-secret scripts may be useful for drift detection, but it only refreshes
  public evidence for the already deployed `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3` row set.
  It does not close WingRiders, MuesliSwap, GeniusYield, Splash/Spectrum, VyFinance, CNT recurring
  reload, deterministic mempool, or live pending/filled gates.
- Creating additional synthetic fixtures is deferred until a protocol audit identifies a missing local
  regression. The active blocker for the remaining public DEX work is real mainnet evidence or primary
  deployed-source authority, not another synthetic green path.
