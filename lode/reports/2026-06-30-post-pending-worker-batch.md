---
type: Report
title: "Post-pending DEX worker batch - 2026-06-30"
---

# Post-pending DEX worker batch - 2026-06-30

Scope: plan the successor parallel worker batch after the synthetic pending-order local evidence
bundle. This is a planning and handoff report only. It does not close public DEX breadth, CNT/CIP-26
reload health, deterministic mainnet mempool capture, live pending/filled order proof, source
authority, deploy/status evidence, or final branch landing.

## Opening State

- Branch: `work/cnt-dex-followups`.
- Opening HEAD for this batch: `965790ebb`.
- Branch relation: `master...HEAD = 0 107`.
- Merge commits in `master..HEAD`: `0`.
- Public API base for no-secret checks: `https://sentry-api.kalxas.com`.
- Public row DEX set remains `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- `WINGRIDERS_V2` remains implemented-only until per-protocol export/load/deploy evidence passes.

## Local Input Preflight

The local machine still lacks the inputs needed to execute production, full-index, or deployment
workers directly:

```text
MAINNET_OFF_HEAP_INDEX=<unset>
MAINNET_LSM_DIR=<unset>
MAINNET_IMMUTABLEDB=<unset>
CLICKHOUSE_HTTP_URL=<unset>
WORKER_VERSION=<unset>
PUBLIC_API_BASE=<unset>
BEAN_INDEX_BIN=<unset>

/srv/bean-index/fg/mainnet-lsm-idx: missing
/srv/bean-index/fg/mainnet-fg.db: missing
/srv/bean-index/lsm/mainnet/current: missing
/srv/bean-index/lsm/mainnet: missing
/srv/bean-index/cip26-registry: missing

jq: present
curl: present
node: present
nix: present
gradle: missing outside nix develop
clickhouse-client: missing
wrangler: missing
cardano-cli: missing
```

## Parallel Audit Results

- [x] Operator/deploy lane audited by Hegel the 4th
  (`019f14a0-b0be-7973-916e-867ef42f8305`): no bounded no-secret local implementation, test, or
  documentation task remains for WingRiders public coverage, CNT/CIP-26 reload, Worker/static deploy
  evidence, or public label/deploy gates. These remain blocked on Box B/Box A/Cloudflare inputs or an
  actual reload/deploy window.
- [x] Full-index lane audited by Noether the 4th
  (`019f14a0-ca00-74f2-b8e1-5451a2b0804c`): no complete mainnet off-heap/LSM index is available
  locally. Keep Sundae/Splash residual audits separate from the Muesli/GeniusYield resume-only
  real-vector lane, and use the stronger fill/cancel `--require-*` gates below when the index exists.
- [x] Source-authority lane audited by Euclid the 4th
  (`019f14a0-db86-7900-9d3b-5a8ff130592d`): no current no-secret source-authority recheck, local
  fixture hardening, or todo patch remains before new primary deployed-source/hash authority appears
  for Splash/Spectrum or VyFinance.
- [x] Lode drift audited by Mencius the 4th
  (`019f14a0-ed91-7212-9a7f-6a60eaadc792`): post-pending local evidence is already mirrored in both
  plans. The missing item was a current successor-batch note from `965790ebb`, plus clarification that
  older branch-state numbers are historical snapshots.

## Validator Refresh After Local Worker/Static Gate

- [x] Branch/input preflight after `6ebab7fd7`: `master...HEAD = 0 114`, merge count `0`, all
  production input environment variables remain unset, the known `/srv/bean-index/...` mainnet index
  and CIP-26 registry paths are missing, and only `jq`, `curl`, `node`, and `nix` are present outside
  `nix develop`.
- [x] Local-actionability validator Hypatia the 4th
  (`019f14fc-cb54-7420-8f4a-8e19a4bdbe48`) found no bounded local implementation, regression-test,
  or docs task that can run without production ClickHouse/Cloudflare access, a complete mainnet
  off-heap/LSM index, controlled mainnet mempool input, or new primary source-authority evidence.
- [x] Operator/deploy validator Huygens the 4th
  (`019f14fc-e215-7f50-9e76-6176d8c3864f`) confirmed the script option surfaces and focused shell
  tests are current. Corrections recorded here: `--claim-public-coverage` validates only the
  `public-route-evidence.txt` transcript from the operational evidence bundle; dashboard evidence
  belongs to `dex-cnt-operational-evidence.sh`, not to `cip26-cnt-reload.sh`; and `CLICKHOUSE_HTTP_URL`
  should be used only with scripts that support it.
- [x] Full-index validator Peirce the 4th (`019f14fc-f488-7770-b8dc-ebb7ce53cc49`) confirmed the
  Gradle task names, `-P...Args` properties, and `--require-*` flags below still match the code and
  tests. It found no complete mainnet `OffHeapIndex`/LSM manifests locally, so no full-index worker can
  run in this checkout.
- [x] Source-authority validator Lorentz the 4th (`019f14fd-0e91-7772-9dda-ab1b88eee5dc`) confirmed
  Splash/Spectrum and VyFinance still need primary deployed-source/hash authority or signed operator
  evidence before any public-coverage worker is safe. The only Splash/Spectrum exception is the parked
  consumed-order audit, which still requires the missing complete mainnet index.
- [x] Todo-ledger validator Hume the 4th (`019f14fd-2269-7260-a738-694fb51bb633`) confirmed the
  analytics and UI ledgers already mirror the local Worker/static test gate and the parked worker
  lanes; no unchecked item from the batch reports is missing from the todo list.

## Step-by-step Todo List

- [x] Reconfirm current branch state after the pending-order local evidence bundle.
- [x] Reconfirm local input availability for mainnet index, ClickHouse, Worker deploy, CIP-26 mirror,
  and controlled-node/mempool work.
- [x] Split the remaining backlog across independent read-only audits: operator/deploy,
  full-index/real-vector, source-authority, and lode-drift tracking.
- [x] Record the post-pending successor worker batch in this report and mirror it into the analytics
  and UI todo ledgers.
- [x] Launch the latest no-secret validator batch after the local Worker/static test gate:
  local-actionability, operator/deploy, full-index, source-authority, and todo-ledger coherence lanes
  ran in parallel and returned the refresh recorded above.
- [x] Apply the latest validator handoff corrections: keep WingRiders public-coverage claiming tied to
  `public-route-evidence.txt`, keep dashboard evidence under the operational evidence command, and keep
  all public/operator gates parked until their named inputs exist.
- [ ] WingRiders production coverage worker stays parked until Box B mainnet export or raw
  `cntDexExport`, Box A ClickHouse, Cloudflare deploy credentials if needed, concrete
  `WORKER_VERSION`, and public `--require-dex=WINGRIDERS_V2` evidence exist.
- [ ] CNT/CIP-26 recurring reload worker stays parked until the Box B registry mirror, complete
  mainnet index, Box A ClickHouse, staged promotion window, public `/v1/cnt/*` evidence, HOSKY/top-CNT
  label proof, `cnt-label-audit`, and separate operational dashboard evidence exist.
- [ ] Worker/static deploy evidence worker stays parked until there is a concrete deploy or reload
  target with deployed git/build metadata, public route samples, label audits, and HTML or screenshot
  evidence.
- [ ] Deterministic mainnet mempool and live pending/filled proof worker stays parked until a
  controlled mainnet node feeds sentry inbound and production evidence can archive body bytes,
  timestamps, public body availability, stream frames, one decoded pending order, one filled event,
  and browser replacement evidence.
- [ ] Sundae + Splash full-index residual audit worker is ready but blocked on a complete mainnet
  off-heap/LSM index. It owns `sundaeV3OrderAudit`, `sundaeV3PoolSpendAudit`, and
  `splashSpectrumConsumedOrderAudit` JSON artifacts plus a handoff report. It must include
  `sundaeV3PoolSpendAudit
  --require-non-swap-order --require-after-pool-context` plus targeted
  `--require-order-kind=<kind>` probes before assigning fixture follow-ups.
- [ ] Muesli/GeniusYield real-vector worker is resume-only and blocked on the same full-index input.
  Do not spawn a duplicate all-lane worker while the existing owner waits for index access.
- [ ] Splash/Spectrum and VyFinance source-authority worker stays parked until primary deployed
  source/hash evidence, official validator/hash manifest, audit appendix/hash list, signed operator
  manifest, or equivalent durable authority exists.
- [ ] Final linear-history landing stays parked until all accepted local/operator commits are present;
  then re-check clean status, `master...HEAD`, and merge count before fast-forward-only landing.

## Canonical Full-index Commands

Use these commands only when a complete mainnet off-heap/LSM index openable by `OffHeapIndex.openExisting`
is available:

```sh
set -euo pipefail
IDX="${MAINNET_OFF_HEAP_INDEX:-${MAINNET_LSM_DIR:?set complete mainnet off-heap/LSM index dir}}"
RUN="$(date -u +%Y%m%dT%H%M%SZ)"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3OrderAudit \
  -PsundaeV3OrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-order-audit.json --require-record-order"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
  -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-audit.json --require-non-swap-order --require-after-pool-context"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
  -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-record-audit.json --require-order-kind=record --require-after-pool-context"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:splashSpectrumConsumedOrderAudit \
  -PsplashSpectrumConsumedOrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-splash-spectrum-consumed-orders.json --require-spent-order --require-consumed-tx --require-before-pool-context --require-after-pool-context"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:muesliAmmOneSideDepositAudit \
  -PmuesliAmmOneSideDepositAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-muesli-oneside.json --require-one-side-deposit"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:muesliOrderBookAudit \
  -PmuesliOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-muesli-orderbook-fullmatch.json --require-spent-order --require-full-match-redeemer"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:muesliOrderBookAudit \
  -PmuesliOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-muesli-orderbook-cancel.json --require-spent-order --require-cancel-redeemer"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:geniusYieldOrderBookAudit \
  -PgeniusYieldOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-geniusyield-orderbook-fill.json --require-config --require-order-candidate --require-spent-order --require-fill-redeemer"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:geniusYieldOrderBookAudit \
  -PgeniusYieldOrderBookAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-geniusyield-orderbook-cancel.json --require-config --require-order-candidate --require-spent-order --require-cancel-redeemer"
```

Handoff gates:

- Assign a Sundae residual fixture worker only after `order_kinds.record > 0`.
- Assign Splash/Spectrum consumed-order follow-up only after spent orders, consumed txs, and
  before/after pool contexts are present, and keep source-authority gates separate.
- Assign Muesli AMM `OneSideDeposit` work only after `steps.one_side_deposit > 0`.
- Assign Muesli order-book fill/cancel implementation only after the full-match and cancel artifacts
  have positive redeemer counts.
- Assign GeniusYield order-book work only after config, order candidate, spent order, and fill/cancel
  redeemer artifacts exist.

## Non-assignable Until Inputs Change

- Do not close public DEX coverage, CNT/CIP-26 reload, Worker/static deploy, deterministic mempool,
  live pending/filled, source-authority, or linear-landing gates from this plan.
- Do not spawn synthetic fixture-only decoder workers unless a real audit identifies a concrete
  missing vector or regression.
- Do not treat no-secret drift-only rechecks as production reload or deploy acceptance.
