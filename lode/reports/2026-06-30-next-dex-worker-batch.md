---
type: Report
title: "Next DEX worker batch - 2026-06-30"
---

# Next DEX worker batch - 2026-06-30

Scope: split the remaining CNT/DEX goal work into parallel worker assignments while the
mainnet-index-dependent MuesliSwap work remains gated. This plan does not claim new public coverage,
reload health, deterministic mempool proof, or deployment completion. Those gates stay open until the
evidence named below is archived.

Reconciliation note: this report remains useful for command shapes and evidence checklists, but the
newer [Parallel worker assignments - 2026-06-30](2026-06-30-parallel-worker-assignments.md) and
[Post-pending DEX worker batch - 2026-06-30](2026-06-30-post-pending-worker-batch.md) reports are the
worker-ownership source of truth. In particular, assign a fresh full-index worker only to the
SundaeSwap V3 residual plus Splash/Spectrum consumed-order lane; keep MuesliSwap/GeniusYield
real-vector work resume-only until a complete mainnet index exists.

## Branch State

- Branch: `work/cnt-dex-followups`.
- Current local commit when this batch was opened: `6567c1232`.
- Branch relation: `master...HEAD = 0 96`.
- Merge commits in `master..HEAD`: `0`.
- Public API base for no-secret evidence: `https://sentry-api.kalxas.com`.
- Accepted current public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`.
- Implemented-only DEXes may include `WINGRIDERS_V2`; do not treat that as public row coverage.

## Parallel Agent Results

- [x] WingRiders production coverage preflight.
  - Agent: Aquinas the 4th (`019f140b-62ca-71e2-b2ac-5a300e3e8de7`).
  - Result: confirmed `WINGRIDERS_V2` is still implemented-only publicly, produced guarded
    dry-run/filter/load/evidence/claim command shapes, and identified the exact evidence transcript
    required before the helper can set `public_coverage_ready=true`.
- [x] Full-index protocol-discovery preflight.
  - Agent: Kierkegaard the 4th (`019f140b-7ac0-70c3-8a3c-2a217f993527`).
  - Result: confirmed this machine has no usable mainnet off-heap/LSM index paths and corrected the
    audit command matrix: Muesli uses `--require-full-match-redeemer`, GeniusYield uses
    `--require-fill-redeemer`, and cancel audits are separate.
- [x] Deterministic mempool and live pending/filled proof preflight.
  - Agent: Confucius the 4th (`019f140b-8eba-7370-baed-307d6556b924`).
  - Result: produced the controlled-node, `bean-sentry-ingest`, coordinator, SSE capture, body archive,
    and browser-evidence checklist for closing deterministic mainnet body capture and live
    pending/filled proof.
- [x] CNT/CIP-26 reload and Worker/static deploy evidence preflight.
  - Agent: Hilbert the 4th (`019f140b-a290-7451-b7cb-f90b936dd7b7`).
  - Result: produced the recurring registry reload and operational evidence checklist, including
    required `WORKER_VERSION`, `public-dex-cnt-recheck.sh` as drift-only evidence, and the failure
    modes that keep reload/deploy gates open.

## Step-by-step Todo List

- [x] Collect the four preflight outputs and integrate their useful details into this report.
- [x] Turn any agent finding that changes the required evidence contract into a small lode or script
  patch; otherwise keep the result as an operator handoff in this report or its successor.
- [x] Run `make docs` after editing lode reports so generated indexes include this batch.
- [x] Run `make docs-check`, `git diff --check`, and `git diff --cached --check`.
- [x] Prepare this batch-planning update separately from any future code or operator-evidence changes.
- [x] 2026-06-30 validator refresh reconciled the command snippets: `dex-cnt-operational-evidence.sh`
  examples include the required `--worker-version`, ClickHouse access, and screenshot command when a
  screenshot is required; the CNT/CIP-26 reload snippet uses `--skip-registry-refresh` after an
  explicit mirror refresh; and the WingRiders claim step is documented as transcript validation, not a
  replacement for the full operational evidence bundle.

## Operator-gated Worker Assignments

- [ ] WingRiders production coverage worker.
  - Inputs needed: Box B mainnet `MAINNET_IMMUTABLEDB` or existing raw `cntDexExport` directory, Box A
    ClickHouse access, Cloudflare Worker/static deploy credentials, concrete deployed
    `WORKER_VERSION`, `PUBLIC_API_BASE=https://sentry-api.kalxas.com`, `jq`, `curl`, `node`, and
    `nix`/Gradle or `BEAN_INDEX_BIN`.
  - Dry-run path:
    ```sh
    scripts/wingriders-v2-backfill-load.sh \
      --network=mainnet \
      --immutabledb=<MAINNET_IMMUTABLEDB> \
      --raw-out-dir=<raw> \
      --filtered-dir=<filtered> \
      --dry-run
    ```
  - Export/filter path:
    ```sh
    scripts/wingriders-v2-backfill-load.sh \
      --network=mainnet \
      --immutabledb=<MAINNET_IMMUTABLEDB> \
      --raw-out-dir=<raw> \
      --filtered-dir=<filtered> \
      --filter-only
    ```
  - Guarded ClickHouse load path:
    ```sh
    CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
    scripts/wingriders-v2-backfill-load.sh \
      --network=mainnet \
      --export-dir=<raw> \
      --filtered-dir=<filtered> \
      --run-id=<RUN_ID> \
      --apply-schema
    ```
  - Operator evidence path after Worker/static deploy:
    ```sh
    CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
    scripts/dex-cnt-operational-evidence.sh \
      --network=mainnet \
      --api-base=https://sentry-api.kalxas.com \
      --out-dir=<evidence-dir> \
      --run-id=<RUN_ID> \
      --worker-version=<WORKER_VERSION> \
      --require-dex=WINGRIDERS_V2 \
      --require-observatory-screenshot \
      --observatory-screenshot-cmd=<screenshot-cmd>
    ```
  - Public claim path, only after the evidence transcript exists:
    ```sh
    CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
    scripts/wingriders-v2-backfill-load.sh \
      --network=mainnet \
      --export-dir=<raw> \
      --filtered-dir=<filtered> \
      --run-id=<RUN_ID> \
      --public-route-evidence=<evidence-dir>/public-route-evidence.txt \
      --claim-public-coverage
    ```
  - Evidence artifacts: archive `<raw>`, `<filtered>/dex_pool_state.jsonl`,
    `<filtered>/dex_swap.jsonl`, `<filtered>/wingriders-v2-backfill.properties`, and the operational
    evidence bundle containing Worker status, coverage, filtered WingRiders pools/pairs/volume JSON,
    route transcript, label audits, observatory HTML, and screenshot PNG when required.
  - Acceptance: non-empty WingRiders filtered export, staged ClickHouse promotion, Worker/static deploy
    if needed, `public_row_dexes` includes `WINGRIDERS_V2`, filtered public routes return non-empty
    WingRiders rows, `scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2` passes,
    label audits pass, dashboard evidence is archived, and `wingriders-v2-backfill.properties` records
    `clickhouse_load_verified=true` plus `public_coverage_ready=true`.
  - Hazards: current public state excludes `WINGRIDERS_V2`; `public-dex-cnt-recheck.sh` is drift
    evidence only; `--claim-public-coverage` fails without valid `--public-route-evidence`; HTTP
    ClickHouse mode must not receive extra client args after `--`; do not load mixed raw export
    directories through generic loaders; WingRiders stableswap remains out of scope.

- [ ] CNT/CIP-26 recurring reload worker.
  - Inputs needed: `REGISTRY_MIRROR` such as `/srv/bean-index/cip26-registry`,
    `CIP26_MAPPINGS_DIR=$REGISTRY_MIRROR/mappings`, mainnet off-heap/LSM index such as
    `/srv/bean-index/fg/mainnet-lsm-idx`, Box A ClickHouse access, `PUBLIC_API_BASE`, optional
    `EXPECTED_CNT_ROWS`, and `WORKER_VERSION` for full operational evidence.
  - Command sequence:
    ```sh
    REGISTRY_MIRROR=/srv/bean-index/cip26-registry
    PUBLIC_API_BASE=https://sentry-api.kalxas.com

    scripts/cip26-registry-refresh.sh "$REGISTRY_MIRROR"

    EXPECTED_CNT_ROWS=10313963 \
    scripts/cip26-cnt-reload.sh \
      --network=mainnet \
      --registry-mirror="$REGISTRY_MIRROR" \
      --skip-registry-refresh \
      --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
      --out-dir=/home/angerman/cardano-bean/sentry-cnt-mainnet-cip26-$(date -u +%Y%m%dT%H%M%SZ) \
      --public-api-base="$PUBLIC_API_BASE" \
      -- --host "$BOX_A_CLICKHOUSE_HOST" --user sentry_loader

    scripts/cip26-public-evidence.sh --network=mainnet --api-base="$PUBLIC_API_BASE"
    scripts/cnt-label-audit.sh --network=mainnet --api-base="$PUBLIC_API_BASE"
    ```
  - No-secret drift-only path:
    ```sh
    scripts/public-dex-cnt-recheck.sh \
      --network=mainnet \
      --api-base=https://sentry-api.kalxas.com
    ```
    This wrapper refreshes public evidence for the current row set only; it does not close a production
    reload or deploy acceptance gate.
  - Evidence artifacts: registry `source.properties`, registry mapping JSON files, `cnt_asset.jsonl`,
    `cip26-source.properties`, `cnt-reload-evidence.properties`, `public-route-evidence.txt`,
    `cnt-label-audit.txt`, and `cnt-label-audit.json`.
  - Acceptance: registry provenance recorded, non-zero CIP-26 rows, staged promotion completed,
    `/v1/cnt/tokens` and `/v1/cnt/token` agree on the sampled registry-labelled asset, HOSKY remains
    labelled, no CNT-only DEX side-effect artifacts are written, row counts match if
    `EXPECTED_CNT_ROWS` is set, public routes and label audits pass, and dashboard evidence is
    archived.

- [ ] Worker/static deploy evidence worker.
  - Inputs needed: concrete deploy target, Worker credentials, public API base, ClickHouse access,
    `WORKER_VERSION`, optional screenshot command, and the git SHA/build ID for the deployed bundle.
  - Command shape:
    ```sh
    CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
    scripts/dex-cnt-operational-evidence.sh \
      --network=mainnet \
      --api-base=https://sentry-api.kalxas.com \
      --out-dir=<evidence-dir> \
      --worker-version=<WORKER_VERSION> \
      --require-observatory-screenshot \
      --observatory-screenshot-cmd=<screenshot-cmd> \
      <optional --require-dex / --require-orderbook-dex args>
    ```
    If HTTP ClickHouse is not used, pass the `clickhouse-client` arguments after `--` instead. When
    `--require-observatory-screenshot` is present, either `--observatory-screenshot-cmd` or
    `OBSERVATORY_SCREENSHOT_CMD` is required.
  - Acceptance: `/v1/status` and `/v1/dex/coverage` agree, route samples are non-empty where required,
    Worker metadata is parseable, label audits pass, top-CNT/CIP-26 evidence is healthy, and screenshot
    or HTML evidence is archived.

- [ ] Deterministic mainnet mempool and live pending/filled proof worker.
  - Inputs needed: either a dated redacted distributed-sentry Cloudflare collector/R2 evidence bundle
    (`SENTRY_COLLECTOR_R2_EVIDENCE`; older notes used `SENTRY_MEMPOOL_FLEET_EVIDENCE`, but current
    `scripts/cnt-dex-gate-preflight.sh` no longer reads that legacy alias) or a controlled,
    well-connected mainnet `cardano-node` dialing the sentry as a `localRoots`
    peer; current mainnet sentry inbound endpoint such as `137.66.56.242:3000`; production
    sentry/ingest logs; ClickHouse read access; matching Worker `STREAM_INGEST_TOKEN` and ingest
    `chainhub.token`; coordinator URL/token; and, for Minswap V2 decoded intent proof, a production
    bean-index `/dex/minswap-v2/pool-pairs` endpoint.
  - Controlled-node topology shape when using the single-peer harness:
    ```json
    {
      "localRoots": [{
        "accessPoints": [{ "address": "137.66.56.242", "port": 3000 }],
        "advertise": false,
        "trustable": true,
        "valency": 1
      }],
      "publicRoots": [ "...normal mainnet peers..." ],
      "useLedgerAfterSlot": -1
    }
    ```
  - Ingest config shape:
    ```properties
    chainhub.url = https://sentry-api.kalxas.com
    chainhub.token = <same as STREAM_INGEST_TOKEN>
    coordinator.url = https://coordinator.kalxas.com
    dex.minswap.v2.pool.pairs.url = http://<bean-index>/dex/minswap-v2/pool-pairs
    dex.minswap.v2.pool.pairs.refresh.millis = 60000
    dex.minswap.v2.pool.pairs.stale.millis = 300000
    ```
  - Public stream capture:
    ```sh
    timeout 1800 curl -Ns \
      'https://sentry-api.kalxas.com/v1/stream?network=mainnet' \
      > stream-frames.txt
    ```
  - Evidence artifacts: `run.properties`, redacted sentry-fleet collector/R2 evidence or
    controlled-node topology and logs, sentry logs proving inbound `in=1+` plus rising `tx_id_seen`,
    `tx_body_seen`, and body upload counters, redacted ingest config, ClickHouse before/after counts,
    `tx-body-seen.jsonl`, `bodies/mainnet/<tx_id>.cbor`, `coordinator-fetches.tsv`,
    `stream-frames.txt`, `pending-order-events.jsonl`, `filled-reconciliation.json`, and browser/UI
    evidence.
  - Acceptance for deterministic body capture: the sentry-fleet collector/R2 feed or controlled node
    feed is documented as delivering inbound TxSubmission2 traffic, sentry counters rise, ClickHouse
    has matching mainnet `tx_body_seen` rows with raw keys, coordinator body GETs return `200`,
    archived CBOR byte counts and SHA-256 digests match, and public `/v1/mempool?network=mainnet`
    shows fresh `last_seen` plus body availability.
  - Acceptance for live pending/filled proof: public mainnet SSE has one `pending_order` with
    `status:"pending"` and one with `status:"filled"`; both match on `network`, `dex`, `tx_id`,
    `output_index`, and `coin`; pending has non-empty decoded `intent`; filled is tied to a later
    captured spending tx that consumes `<pending_tx_id>#<output_index>`; browser evidence shows the
    pending row replaced by filled with decoded intent, body-captured state, and timestamps.

## Full-index and Authority-gated Worker Assignments

- [ ] Full-index protocol-discovery worker.
  - Inputs needed: complete mainnet off-heap or LSM index, or an equivalent indexed chain source.
  - Current local blocker: this worktree has no usable mainnet index. `MAINNET_OFF_HEAP_INDEX` and
    `MAINNET_LSM_DIR` are unset, and `/srv/bean-index/lsm/mainnet/current`,
    `/srv/bean-index/lsm/mainnet`, and `/srv/bean-index/fg/mainnet-fg.db` are missing.
  - Commands to run with fail-closed `--require-*` gates once the index exists:
    ```sh
    IDX="${MAINNET_OFF_HEAP_INDEX:-${MAINNET_LSM_DIR:?set complete mainnet off-heap/LSM index dir}}"
    RUN="$(date -u +%Y%m%dT%H%M%SZ)"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3OrderAudit \
      -PsundaeV3OrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-order-audit.json --require-record-order"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
      -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-audit.json --require-non-swap-order --require-after-pool-context"

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
      -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-record-audit.json --require-order-kind=record --require-after-pool-context"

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

    nix develop --accept-flake-config -c gradle --no-daemon :bean-index:splashSpectrumConsumedOrderAudit \
      -PsplashSpectrumConsumedOrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-splash-spectrum-consumed-orders.json --require-spent-order --require-consumed-tx --require-before-pool-context --require-after-pool-context"
    ```
  - Handoff gates: assign a Sundae residual fixture worker only after `order_kinds.record > 0`; assign
    Muesli AMM `OneSideDeposit` work only after `steps.one_side_deposit > 0`; assign Muesli
    order-book fill/cancel implementation only after the full-match and cancel artifacts have positive
    redeemer counts; assign GeniusYield order-book work only after config, order candidate, spent
    order, and fill/cancel redeemer artifacts exist; assign Splash/Spectrum consumed-order context work
    only after spent orders, consumed txs, and before/after pool contexts are present.
  - Acceptance: JSON artifacts are archived under `lode/reports/`, failing audits remain explicit
    blockers, and only successful real-vector audits spawn decoder/fixture implementation workers.

- [ ] Source-authority worker for Splash/Spectrum and VyFinance.
  - Inputs needed: primary deployed-contract/source/hash mapping, official signed operator manifest,
    audit appendix, or another durable authority tying live credentials to source artifacts.
  - Acceptance: exact live credentials map to source/deployed artifacts. Without that, keep
    Splash/Spectrum and VyFinance local-only/provisional and do not register public coverage.

## Non-assignable Until Inputs Change

- [ ] Do not assign final fast-forward landing until all accepted local/operator commits and evidence
  are present and `master...HEAD` plus merge-count checks are rerun.
- [ ] Do not close public DEX breadth, recurring CNT/CIP-26 health, deterministic mempool proof, live
  pending/filled proof, deploy/status evidence, Splash/Spectrum, VyFinance, MuesliSwap, or GeniusYield
  gates from planning alone.
- [ ] Do not spawn synthetic fixture-only implementation workers unless a real audit identifies a
  concrete missing regression. The active blockers are production access, complete indexes, live
  traffic, or primary source authority.
