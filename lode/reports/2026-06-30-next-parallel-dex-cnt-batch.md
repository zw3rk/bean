---
type: Report
title: "Next parallel DEX/CNT worker batch - 2026-06-30"
---

# Next parallel DEX/CNT worker batch - 2026-06-30

Scope: refresh the remaining DEX/CNT goal work after `4baf11475` and split it into parallel,
non-overlapping worker lanes. This is a planning and handoff artifact only. It does not close public
DEX breadth, recurring CNT/CIP-26 reload, Worker/static deploy, deterministic mainnet mempool,
live pending/filled order, full-index, source-authority, or final landing gates.

Current branch state before this report:

- Branch: `work/cnt-dex-followups`
- Head: `4baf11475`
- `master...HEAD`: `0 125`
- Merge commits on `master..HEAD`: `0`
- Working tree: clean

Parallel explorers:

- Aristotle the 4th (`019f157a-a492-7320-a9a4-5a0ab7c31b38`): operator/deploy/data-load lanes.
- Jason the 4th (`019f157a-c142-7a33-9102-086694582e2f`): full-index protocol audit lanes.
- Carver the 4th (`019f157a-e1db-7bc3-a481-1eae7c4e4113`): deterministic mempool and live
  pending/filled proof lane.
- Epicurus the 4th (`019f157b-0291-7670-a642-cb90da701fad`): Splash/Spectrum and VyFinance
  source-authority lanes.

All four explorers found the same boundary: no clean local implementation/test task remains in these
lanes without the named external input. The next batch should therefore be assigned as parked worker
prompts or operator handoffs, not as local code work.

## Lane 1: WingRiders Public Coverage

Worker prompt:

```text
Own only the WingRiders V2 production public-coverage gate. Do not work on full-index, mempool,
source-authority, CNT reloads, or unrelated DEX discovery. Run the guarded WingRiders export/filter/
load helper, capture operational evidence with --require-dex=WINGRIDERS_V2, and only claim coverage
when public_row_dexes includes WINGRIDERS_V2 and the helper records public_coverage_ready=true.
```

Start blockers:

- Box B mainnet ImmutableDB or existing raw `cntDexExport` output.
- Box A ClickHouse access.
- `jq`, `curl`, `node`, Nix/Gradle or `BEAN_INDEX_BIN`.
- Public API base.
- Concrete `WORKER_VERSION` from the deployed `/v1/status`.
- Screenshot command when dashboard evidence is required.
- Cloudflare credentials only if Worker/static copy or status metadata must change.

Steps:

1. Export/filter WingRiders rows only.
2. Guarded-load filtered rows into ClickHouse staging/canonical tables.
3. Capture operational evidence with public routes, label audits, status metadata, and dashboard
   evidence.
4. Run the helper's public-coverage claim gate only after the public route evidence exists.

Commands:

```sh
RUN_ID=$(date -u +%Y%m%d_%H%M%S)
RAW=/home/angerman/cardano-bean/sentry-dex-mainnet-wingriders-v2-raw-$RUN_ID
FILTERED=/home/angerman/cardano-bean/sentry-dex-mainnet-wingriders-v2-only-$RUN_ID

scripts/wingriders-v2-backfill-load.sh \
  --network=mainnet \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --raw-out-dir="$RAW" \
  --filtered-dir="$FILTERED" \
  --run-id="$RUN_ID" \
  --filter-only

CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/wingriders-v2-backfill-load.sh \
  --network=mainnet \
  --export-dir="$RAW" \
  --filtered-dir="$FILTERED" \
  --run-id="$RUN_ID" \
  --apply-schema

CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/dex-cnt-operational-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir=lode/reports/dex-cnt-operational-mainnet-$RUN_ID \
  --run-id="$RUN_ID" \
  --worker-version="$WORKER_VERSION" \
  --require-dex=WINGRIDERS_V2 \
  --observatory-screenshot-cmd=<cmd> \
  --require-observatory-screenshot

CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/wingriders-v2-backfill-load.sh \
  --network=mainnet \
  --export-dir="$RAW" \
  --filtered-dir="$FILTERED" \
  --run-id="$RUN_ID" \
  --public-route-evidence=lode/reports/dex-cnt-operational-mainnet-$RUN_ID/public-route-evidence.txt \
  --claim-public-coverage
```

Acceptance evidence:

- `$FILTERED/dex_pool_state.jsonl`
- `$FILTERED/dex_swap.jsonl`
- `$FILTERED/wingriders-v2-backfill.properties` with `clickhouse_load_verified=true` and
  `public_coverage_ready=true`
- `lode/reports/dex-cnt-operational-mainnet-$RUN_ID/evidence.md`
- `public-worker-status.json`, `public-dex-coverage.json`, `public-route-evidence.txt`
- `public-dex-pools-WINGRIDERS_V2.json`, `public-dex-pairs-WINGRIDERS_V2.json`,
  `public-dex-volume-WINGRIDERS_V2.json`
- `dex-pair-label-audit.{json,txt}`, `cnt-label-audit.{json,txt}`
- dashboard HTML or screenshot evidence

## Lane 2: Recurring CNT/CIP-26 Reload

Worker prompt:

```text
Own only the recurring CNT/CIP-26 production reload. Refresh or validate the Box B token-registry
mirror, run the CNT-only reload helper so it passes the mirror as `--cip26-dir` to the exporter,
staged-swap sentry.cnt_asset in ClickHouse, and archive public CNT/CIP-26 evidence. Do not change DEX
protocol coverage.
```

Start blockers:

- Box B registry mirror path, normally `/srv/bean-index/cip26-registry`.
- Complete mainnet off-heap/LSM index, normally `/srv/bean-index/fg/mainnet-lsm-idx`.
- Box A ClickHouse credentials.
- Production refresh window.
- Public API access.
- Current expected row guard for the known snapshot, currently `EXPECTED_CNT_ROWS=10313963`.

Steps:

1. Refresh or validate the Box B registry mirror.
2. Run `cip26-cnt-reload.sh` with `--registry-mirror`; the helper passes `--cip26-dir` internally.
3. Promote through staging only if registry-enriched rows are non-zero.
4. Archive public CNT route evidence, label audit output, top-CNT/HOSKY label proof, and dashboard
   evidence.

Commands:

```sh
REGISTRY_MIRROR=/srv/bean-index/cip26-registry
PUBLIC_API_BASE=https://sentry-api.kalxas.com
RUN_ID=$(date -u +%Y%m%d_%H%M%S)

scripts/cip26-registry-refresh.sh "$REGISTRY_MIRROR"
cat "$REGISTRY_MIRROR/source.properties"

EXPECTED_CNT_ROWS=10313963 \
scripts/cip26-cnt-reload.sh \
  --network=mainnet \
  --registry-mirror="$REGISTRY_MIRROR" \
  --skip-registry-refresh \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --out-dir=/home/angerman/cardano-bean/sentry-cnt-mainnet-cip26-$RUN_ID \
  --public-api-base="$PUBLIC_API_BASE" \
  -- \
  --host "$BOX_A_CLICKHOUSE_HOST" \
  --user sentry_loader

CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/dex-cnt-operational-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir=lode/reports/dex-cnt-operational-mainnet-$RUN_ID \
  --run-id="$RUN_ID" \
  --worker-version="$WORKER_VERSION" \
  --observatory-screenshot-cmd=<cmd> \
  --require-observatory-screenshot
```

Acceptance evidence:

- `$REGISTRY_MIRROR/source.properties`
- `cnt_asset.jsonl`
- `cip26-source.properties`
- `cnt-reload-evidence.properties`
- `public-route-evidence.txt`
- `cnt-label-audit.{json,txt}`
- operational `evidence.{md,properties}`
- public `/v1/cnt/tokens`, `/v1/cnt/token`, and `/v1/dex/coverage` evidence
- non-zero `cip26_rows`
- proof that CNT-only export did not write DEX side-effect JSONL files

## Lane 3: Worker/static Deploy Evidence

Worker prompt:

```text
Own only Cloudflare Worker/static deploy evidence for a concrete deploy or reload target. Run local
Worker tests, deploy with explicit status metadata if needed, then capture the operational evidence
bundle. Do not use no-secret drift checks as deploy acceptance.
```

Start blockers:

- Actual deploy or reload target.
- Wrangler authentication and existing Cloudflare secrets.
- Deployed git SHA/build ID.
- `WORKER_VERSION`.
- Public API base.
- Box A ClickHouse read access through `CLICKHOUSE_HTTP_URL` or `clickhouse-client`.
- Screenshot command if screenshot evidence is required.

Steps:

1. Run local Worker/static tests.
2. Deploy with explicit status metadata.
3. Capture operational evidence with routes, ClickHouse counts, label audits, Worker metadata, and
   HTML or screenshot evidence.

Commands:

```sh
nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test

export WORKER_GIT_SHA=$(git rev-parse HEAD)
export WORKER_SHORT_SHA=$(git rev-parse --short=12 HEAD)
export WORKER_DEPLOYED_AT=$(date -u +%Y-%m-%dT%H:%M:%SZ)
export WORKER_VERSION=0.1.0+$WORKER_SHORT_SHA
export WORKER_BUILD_ID=sentry-api-cf-$(date -u +%Y%m%d%H%M%S)-$WORKER_SHORT_SHA

nix develop --accept-flake-config .#coordinator-cf -c bash scripts/sentry-api-cf-deploy.sh

RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/dex-cnt-operational-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir=lode/reports/sentry-api-worker-deploy-$WORKER_SHORT_SHA-$RUN_ID \
  --run-id="$RUN_ID" \
  --worker-version="$WORKER_VERSION" \
  --observatory-screenshot-cmd=<cmd> \
  --require-observatory-screenshot
```

Acceptance evidence:

- `evidence.md`
- `evidence.properties`
- ClickHouse TSVs
- `public-worker-status.json`
- `public-dex-coverage.json`
- DEX/CNT route samples
- `public-observatory-index.html` or `public-observatory-screenshot.png`
- `public-route-evidence.txt`
- `dex-pair-label-audit.{json,txt}`, `cnt-label-audit.{json,txt}`
- `/v1/status` metadata with `version_source=env`, matching `worker_version`, valid `git_sha`,
  UTC `deployed_at`, and non-`unknown` `build_id`

## Lane 4: Deterministic Mainnet Mempool And Live Pending/Filled Proof

Worker prompt:

```text
Own only deterministic mainnet mempool body capture plus live pending/filled DEX-order proof. Do not
work on operator/deploy evidence, full-index protocol audits, public DEX breadth, CNT/CIP-26 reloads,
or source-authority gates. Produce a dated production evidence bundle proving controlled mainnet
inbound traffic, body bytes, public body availability, pending_order stream frames, consumed-output
filled reconciliation, and browser replacement from pending to filled. If any live prerequisite is
missing, stop and write a blocked evidence note. Do not synthesize production events.
```

Start blockers:

- Controlled, synced, well-connected mainnet `cardano-node` access.
- Permission to add the sentry inbound endpoint as a `localRoot` and restart the node.
- Current mainnet sentry inbound endpoint, currently documented as `137.66.56.242:3000`.
- Production log access for sentry/Fly or equivalent.
- Box A ClickHouse read access for `sentry.events`.
- Public coordinator body route: `https://coordinator.kalxas.com/v1/bodies/mainnet/tx/<tx_id>`.
- Production ingest configured with Chain Hub, coordinator, and stream tokens.
- For Minswap V2 decoded intent proof, deployed ingest must also have fresh
  `dex.minswap.v2.pool.pairs.url` context.
- A real live DEX order and later consuming transaction, or explicit operator approval for a
  low-value mainnet order plan.

Steps:

1. Configure the controlled node feed through `localRoots` or normal relay peering.
2. Archive sanitized topology, restart logs, and sentry inbound/log evidence.
3. During the live window, capture `/v1/status`, public mempool rows, ClickHouse body rows, stream
   frames, coordinator body fetches, and browser evidence.
4. Select one pending order tx and one spending/fill tx.
5. Prove CBOR body SHA-256, decoded pending intent, filled reconciliation, and browser replacement.

Commands:

```sh
RUN=$(date -u +%Y%m%dT%H%M%SZ)
OUT=lode/reports/mainnet-mempool-order-proof-$RUN
mkdir -p "$OUT/bodies/mainnet" "$OUT/browser"

curl -fsS https://sentry-api.kalxas.com/v1/status -o "$OUT/status.json"

bash scripts/public-mempool-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id="$RUN" \
  --out-dir="$OUT/public-mempool" \
  --require-rows \
  --require-body \
  --max-age-seconds=120

timeout 600 curl -Ns "https://sentry-api.kalxas.com/v1/stream?network=mainnet" \
  > "$OUT/stream-frames.txt" || true

awk '/^event: pending_order$/{getline; sub(/^data: /,""); print}' \
  "$OUT/stream-frames.txt" > "$OUT/pending-order-posts.jsonl"

clickhouse-client --query "
SELECT event_kind, count() AS rows, max(observed_at) AS newest
FROM sentry.events
WHERE network='mainnet'
  AND event_kind IN ('tx_id_seen','tx_body_seen')
  AND observed_at > now() - INTERVAL 30 MINUTE
GROUP BY event_kind
ORDER BY event_kind
FORMAT TabSeparatedWithNames" > "$OUT/clickhouse-counts.tsv"

clickhouse-client --query "
SELECT observed_at, sensor_id,
       JSONExtractString(payload,'tx_id') AS tx_id,
       JSONExtractUInt(payload,'tx_size_bytes') AS tx_size_bytes,
       JSONExtractString(payload,'tx_cbor_sha256') AS tx_cbor_sha256,
       JSONExtractString(payload,'raw_object_key') AS raw_object_key,
       JSONExtractString(payload,'hash_verified') AS hash_verified,
       JSONExtractString(payload,'decode_status') AS decode_status
FROM sentry.events
WHERE network='mainnet'
  AND event_kind='tx_body_seen'
  AND observed_at > now() - INTERVAL 30 MINUTE
ORDER BY observed_at DESC
LIMIT 100
FORMAT JSONEachRow" > "$OUT/tx-body-seen.jsonl"

printf 'method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\n' \
  > "$OUT/coordinator-fetches.tsv"
for tx in "$PENDING_TX" "$SPENDING_TX"; do
  path="/v1/bodies/mainnet/tx/$tx"
  fetched_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  status="$(curl -sS -w '%{http_code}' -o "$OUT/bodies/mainnet/$tx.cbor" \
    "https://coordinator.kalxas.com$path")"
  bytes="$(wc -c < "$OUT/bodies/mainnet/$tx.cbor" | tr -d ' ')"
  sha="$(shasum -a 256 "$OUT/bodies/mainnet/$tx.cbor" | awk '{print $1}')"
  printf 'GET\t%s\t%s\t%s\t%s\t%s\n' "$path" "$status" "$bytes" "$sha" "$fetched_at" \
    >> "$OUT/coordinator-fetches.tsv"
done
```

Note: `scripts/public-mempool-recheck.sh` has `--require-rows`, `--require-body`, and
`--max-age-seconds` gates for the public route sample. Freshness must still also be cross-checked
against stream frame timestamps, ClickHouse `max(observed_at)`, and archived browser evidence.

Acceptance evidence:

- controlled-node sanitized topology and restart/log excerpt
- sentry inbound/log excerpt with body upload growth
- `status.json`
- `public-mempool/*`
- `clickhouse-counts.tsv`
- `tx-body-seen.jsonl`
- `bodies/mainnet/*.cbor`
- `coordinator-fetches.tsv`
- `stream-frames.txt`
- `pending-order-posts.jsonl`
- decoded pending order JSON
- filled reconciliation JSON proving the fill spends `<pending_tx_id>#<output_index>`
- browser screenshot/HTML and DevTools WS/SSE frame evidence

No-secret drift command while waiting:

```sh
RUN=$(date -u +%Y%m%dT%H%M%SZ)
bash scripts/public-mempool-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id="$RUN"
```

## Lane 5: Full-index Protocol Audits

Worker prompt:

```text
Own only full-index protocol audit evidence. Use a complete mainnet off-heap/LSM index openable by
OffHeapIndex.openExisting. Archive JSON from the audit mains. Do not touch ClickHouse, Worker deploy,
public API, mempool, or source-authority gates.
```

Start blockers:

- Complete mainnet off-heap/LSM index. ImmutableDB alone is not sufficient.
- Index must expose `matches`, `spentAt`, `byPaymentCred`, `byPolicy`, `byCreatingTx`,
  `bySpendingTx`, `txById`, `datumByHash`, and `tip`.

Preflight:

```sh
IDX="${MAINNET_OFF_HEAP_INDEX:-${MAINNET_LSM_DIR:?set complete mainnet off-heap/LSM index dir}}"
RUN=$(date -u +%Y%m%dT%H%M%SZ)
for d in matches spentAt byPaymentCred byPolicy byCreatingTx bySpendingTx txById datumByHash; do
  test -d "$IDX/$d"
done
test -f "$IDX/tip"
```

Commands:

```sh
nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolAudit \
  -PsundaeV3PoolAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-audit.json --fail-on-asymmetric-fees"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3OrderAudit \
  -PsundaeV3OrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-record-order-audit.json --require-record-order"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
  -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-audit.json --require-non-swap-order --require-after-pool-context"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3PoolSpendAudit \
  -PsundaeV3PoolSpendAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-pool-spend-record-audit.json --require-order-kind=record --require-after-pool-context"

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:sundaeV3OrderAudit \
  -PsundaeV3OrderAuditArgs="--off-heap-index=${IDX} --out=lode/reports/${RUN}-sundae-v3-spent-stake-order-audit.json --require-spent-order --require-additional-stake-variant"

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

Parallel split:

- Start a new Sundae residual + Splash/Spectrum consumed-order worker when the complete index exists.
- Resume the existing Muesli/GeniusYield owner only when the same full-index input exists. Do not
  spawn duplicate Muesli/GeniusYield workers while that owner is waiting.

No-index readiness command:

```sh
nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test \
  --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolAuditTest \
  --tests com.zw3rk.bean.index.dex.SundaeSwapV3OrderAuditTest \
  --tests com.zw3rk.bean.index.dex.SundaeSwapV3PoolSpendAuditTest \
  --tests com.zw3rk.bean.index.dex.SplashSpectrumConsumedOrderAuditTest \
  --tests com.zw3rk.bean.index.dex.MuesliSwapAmmOneSideDepositAuditTest \
  --tests com.zw3rk.bean.index.dex.MuesliSwapOrderBookAuditTest \
  --tests com.zw3rk.bean.index.dex.GeniusYieldOrderBookAuditTest \
  --rerun-tasks
```

## Lane 6: Splash/Spectrum And VyFinance Source Authority

Splash/Spectrum prompt:

```text
Own only Splash/Spectrum source-authority evidence. Obtain or verify a primary deployed-contract
manifest mapping unresolved live credentials to repo commit, artifact path, validator name, script
hash, and mainnet ref UTxO. Do not register Splash/Spectrum and do not assign consumed-order
full-index work from this lane.
```

Splash/Spectrum required mappings:

- `cfmm:v2` `6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69`
- `cfmm:v4` `f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc`
- `stable:v1` `5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b`
- `weighted:v1` `cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f`
- `weighted:v1` `f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e`

Also require corrected mainnet `depositStable`/`redeemStable` refs or explicit stable exclusion,
beacon deployment evidence, and order-validator/version boundaries.

VyFinance prompt:

```text
Own only VyFinance source-authority evidence. Obtain one durable authority artifact: public contract
source with reproducible deployed hashes, audit appendix/hash list, official static deployed-hash
manifest, or signed operator manifest. Do not implement or register VyFinance from /lp, Koios, app
bundle data, or provisional fixtures.
```

Do not register if:

- Evidence is only Splash API, `spectrum.fi/settings.json`, Koios, VyFinance `/lp`, app bundle data,
  or provisional fixtures.
- Splash unresolved families remain unmapped.
- Stable refs still point to unresolved mainnet refs.
- Beacon policy or order boundaries are absent.
- VyFinance still has only GitHub org forks, `cardano-contracts-registry` with only
  `projects/minswap.json`, app version `1.0.159`, and mutable `/lp` rows.
- The artifact is a parser/spec fixture, generated hash mismatch, `fakePoolHashValue`, or unsigned
  operator note.

No-secret refresh command while waiting:

```sh
bash scripts/source-authority-recheck.sh --run-id=$(date -u +%Y%m%dT%H%M%SZ)
```

Readiness checks:

```sh
nix develop --accept-flake-config -c bash scripts/test/source-authority-recheck-test.sh

nix develop --accept-flake-config -c gradle --no-daemon :bean-index:test \
  --tests com.zw3rk.bean.index.dex.SplashSpectrumFixtureSeedTest \
  --tests com.zw3rk.bean.index.dex.VyFinanceFixtureSeedTest \
  --rerun-tasks
```

## Lane 7: Final Linear Landing

Worker prompt:

```text
Own only final linear landing after all accepted local/operator commits are present. Do not merge.
Verify clean status, master...HEAD, and merge count. Land only by fast-forward.
```

Commands:

```sh
git status --short --branch
git rev-list --left-right --count master...HEAD
git rev-list --count --merges master..HEAD
```

Do not start this lane until accepted local/operator commits and required evidence bundles are already
present.

## No-secret Drift Checks

These are useful while waiting, but they do not close deploy/reload/public-coverage gates:

```sh
RUN=$(date -u +%Y%m%dT%H%M%SZ)

bash scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id="$RUN"

bash scripts/public-mempool-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id="$RUN"

bash scripts/source-authority-recheck.sh \
  --run-id="$RUN"
```

## Local Verification-only Set

These checks can be run without production inputs. Passing them keeps helpers ready, but does not
close the remaining gates:

```sh
nix develop --accept-flake-config -c bash scripts/test/wingriders-v2-backfill-load-test.sh
nix develop --accept-flake-config -c bash scripts/test/cip26-registry-refresh-test.sh
nix develop --accept-flake-config -c bash scripts/test/cip26-cnt-reload-test.sh
nix develop --accept-flake-config -c bash scripts/test/cnt-label-audit-test.sh
nix develop --accept-flake-config -c bash scripts/test/dex-pair-label-audit-test.sh
nix develop --accept-flake-config -c bash scripts/test/cip26-public-evidence-test.sh
nix develop --accept-flake-config -c bash scripts/test/dex-cnt-operational-evidence-test.sh
nix develop --accept-flake-config -c bash scripts/test/public-dex-cnt-recheck-test.sh
nix develop --accept-flake-config -c bash scripts/test/sentry-api-cf-deploy-test.sh
nix develop --accept-flake-config -c bash scripts/test/source-authority-recheck-test.sh
nix develop --accept-flake-config -c bash scripts/test/public-mempool-recheck-test.sh
nix develop --accept-flake-config -c bash scripts/test/pending-order-local-evidence-test.sh
nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test
```
