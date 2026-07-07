---
type: Runbook
title: "Projection foundation reload guard"
---

# Projection foundation reload guard

This is the operator runbook for PF-31/PF-61 through PF-63 evidence. It does not create a new public
metadata claim by itself. Local code can export opt-in merged metadata rows to
`sentry.cnt_asset_metadata`, and local Worker routes have bounded queries that can expose compact
metadata/provenance fields from that table. CIP-25/CIP-68 public coverage stays blocked until those
rows are loaded into the operator ClickHouse, the Worker change is deployed, and staging plus public
smoke evidence exists.

Read first:

- [Projection foundation ARD](../ards/2026-07-06-projection-foundation-ard.md)
- [Projection foundation plan](../plan/projection-foundation-and-token-metadata.md)
- [SundaeSwap V3 DEX backfill](sundae-v3-backfill.md)
- [Projection foundation operator handoff](../handoff/2026-07-06-projection-foundation-operator-guard.md)

## 1. What Is Safe To Claim Today

Current accepted operator shape:

- DEX rows are loaded through protocol-specific guarded helpers such as
  `scripts/sundae-v3-backfill-load.sh` and `scripts/wingriders-v2-backfill-load.sh`, not by pointing
  `config/sentry-clickhouse/load.sh` at a mixed raw export directory.
- CNT-only public reloads go through `scripts/cip26-cnt-reload.sh`. That wrapper refreshes/validates
  the CIP-26 mirror, exports `cnt_asset.jsonl`, stages `sentry.cnt_asset`, checks row/key/core-field
  invariants, swaps the table, and archives public evidence.
- Raw `CntDexExportMain` degraded output is allowed for deterministic local diagnosis. Production
  publication remains fail-closed at the reload wrapper and evidence-guard layer.
- Public `cnt_asset.ticker`, `cnt_asset.decimals`, and `cnt_asset.name` are CIP-26 registry fields
  only. The public API may expose merged CNT metadata from `sentry.cnt_asset_metadata` only after the
  metadata section below passes.
- Opt-in `CntDexExportMain --token-metadata` writes merged rows for `sentry.cnt_asset_metadata`.
  That table is local projection output, not a public route claim by itself.

## 2. DEX Projection Backfill

For the current specialized DEX paths, use the protocol helper that filters and validates rows before
ClickHouse promotion.

Both specialized DEX paths now follow the **B4 RocksDB-primary flip (#97)** — `--rocksdb-index`
(secondary mode) is the default candidate/context source, `--off-heap-index` (LSM) is the explicit,
reversible fallback + byte-identical oracle. No production DEX export path requires `--off-heap-index`
anymore.

SundaeSwap V3 — `--sundae-v3-fast-backfill` narrows the pool scan to the pool policy. It now accepts a
**by-policy candidate scan over the live node's RocksDB `BY_POLICY` CF** (`CntDexExportMain` no longer
guards it to the LSM); `RocksDbReadView.forEachMatchByPolicy` yields byte-identically to the LSM's
by-pool-NFT-prefix scan (`SundaeV3FastBackfillRocksDbVsLsmTest`). The helper defaults to RocksDB:

```sh
NETWORK=mainnet
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
RAW_DIR="/srv/bean-index/backfill/sentry-dex-${NETWORK}-sundae-v3-raw-${RUN_ID}"
FILTERED_DIR="/srv/bean-index/backfill/sentry-dex-${NETWORK}-sundae-v3-only-${RUN_ID}"

# Primary (RocksDB, default — no source flag needed; --rocksdb-index defaults to
# /srv/bean-index/rocksdb/<net>/current, secondary mode, block cache capped at 256 MB):
scripts/sundae-v3-backfill-load.sh \
  --network="$NETWORK" \
  --raw-out-dir="$RAW_DIR" \
  --filtered-dir="$FILTERED_DIR" \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --cip26-dir=/srv/bean-index/cip26-registry/mappings \
  --filter-only

# Fallback / oracle (LSM) — one signal reverts: BEAN_EXPORT_SOURCE=lsm, --source=lsm, or pass
# --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx explicitly.
```

WingRiders V2 — datum-hash pool resolution. `CntDexExportMain --dex=WINGRIDERS_V2` resolves the
datum-hash pool from the pre-built context index, RocksDB or LSM. The helper defaults to RocksDB:

```sh
NETWORK=mainnet
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
RAW_DIR="/srv/bean-index/backfill/sentry-dex-${NETWORK}-wingriders-v2-raw-${RUN_ID}"
FILTERED_DIR="/srv/bean-index/backfill/sentry-dex-${NETWORK}-wingriders-v2-only-${RUN_ID}"

# Primary (RocksDB, default):
scripts/wingriders-v2-backfill-load.sh \
  --network="$NETWORK" \
  --raw-out-dir="$RAW_DIR" \
  --filtered-dir="$FILTERED_DIR" \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --filter-only

# Fallback / oracle (LSM): BEAN_EXPORT_SOURCE=lsm, --source=lsm, or
# --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx.
```

Before promotion, require the helper summary and filtered JSONL files:

```sh
test -s "$FILTERED_DIR/dex_pool_state.jsonl"
test -s "$FILTERED_DIR/dex_swap.jsonl"
grep -E '^filtered_pool_rows=[1-9][0-9]*$' "$FILTERED_DIR"/*-backfill.properties
grep -E '^filtered_swap_rows=[1-9][0-9]*$' "$FILTERED_DIR"/*-backfill.properties
jq -c --arg network "$NETWORK" 'select(.network != $network)' \
  "$FILTERED_DIR/dex_pool_state.jsonl" "$FILTERED_DIR/dex_swap.jsonl" >/tmp/wrong-network.jsonl
test ! -s /tmp/wrong-network.jsonl
```

Promote only through the helper:

```sh
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/sundae-v3-backfill-load.sh \
  --network="$NETWORK" \
  --export-dir="$RAW_DIR" \
  --filtered-dir="$FILTERED_DIR" \
  --apply-schema
```

For WingRiders, replace the helper name with `scripts/wingriders-v2-backfill-load.sh`.

## 3. CNT Snapshot Export And Reload

Use the production wrapper for public CNT reloads. Since Track B4 (ADR-0039), the wrapper reads the
live serving node's RocksDB store by **default** (`--rocksdb-index=/srv/bean-index/rocksdb/<net>/current
--rocksdb-read-mode=secondary`, block cache capped at 256 MB) — the holder/supply/first-mint
projections are precomputed, so there is no holder sort-merge and no 487 GB LSM read. The LSM stays as
the explicit, reversible fallback + byte-identical oracle:

```sh
NETWORK=mainnet
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
OUT_DIR="/srv/bean-index/reload/sentry-cnt-${NETWORK}-cip26-${RUN_ID}"

# Primary (RocksDB, default — no source flag needed):
scripts/cip26-cnt-reload.sh \
  --network="$NETWORK" \
  --registry-mirror=/srv/bean-index/cip26-registry \
  --out-dir="$OUT_DIR" \
  --run-id="$(printf '%s' "$RUN_ID" | tr -cd 'A-Za-z0-9_')" \
  --public-api-base=https://sentry-api.kalxas.com \
  -- --host 10.0.40.1

# Fallback / oracle (LSM) — one signal reverts: BEAN_EXPORT_SOURCE=lsm, --source=lsm, or pass
# --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx explicitly.
```

For a deterministic local/degraded export, stop at export-only and deliberately opt out of metadata
publication checks only when the result is not going public (shown on the LSM fallback here for a
node-independent local run):

```sh
REQUIRE_CIP26_METADATA=0 \
BEAN_EXPORT_SOURCE=lsm \
scripts/cip26-cnt-reload.sh \
  --network=mainnet \
  --registry-mirror=/srv/bean-index/cip26-registry \
  --skip-registry-refresh \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --out-dir=/tmp/cnt-local-degraded \
  --export-only
```

Do not copy the degraded output into `sentry.cnt_asset`. Public reloads keep
`REQUIRE_CIP26_METADATA=1` and must archive `cip26-source.properties`,
`cnt-reload-evidence.properties`, `public-route-evidence.txt`, `cnt-label-audit.txt`, and
`cnt-label-audit.json`.

## 4. ClickHouse Checks

The guard script writes each query into the evidence directory before running it:

```sh
scripts/projection-foundation-guard.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir="lode/reports/projection-foundation-${RUN_ID}" \
  --run-id="$RUN_ID" \
  --max-route-ms=5000 \
  -- --host 10.0.40.1
```

If ClickHouse is available only over HTTP:

```sh
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/projection-foundation-guard.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir="lode/reports/projection-foundation-${RUN_ID}" \
  --run-id="$RUN_ID" \
  --max-route-ms=5000
```

The row-count check is exactly:

```sql
SELECT 'dex_pool_state' AS metric, count() AS rows
FROM sentry.dex_pool_state FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'dex_swap', count()
FROM sentry.dex_swap
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'dex_orderbook_fill', count()
FROM sentry.dex_orderbook_fill
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'cnt_asset', count()
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'cnt_cip26', count()
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}' AND (trim(ticker) != '' OR trim(name) != '' OR decimals != 0)
FORMAT TSV;
```

The key-coverage check is exactly:

```sql
SELECT 'dex_pool_state_keys' AS metric,
       count() AS rows,
       uniqExact(tuple(network, dex, pool_id)) AS keys
FROM sentry.dex_pool_state FINAL
WHERE network = '${NETWORK}'
UNION ALL
SELECT 'cnt_asset_keys',
       count(),
       uniqExact(tuple(network, policy_id, asset_name))
FROM sentry.cnt_asset FINAL
WHERE network = '${NETWORK}'
FORMAT TSV;
```

The append-only duplicate check is exactly:

```sql
SELECT 'dex_swap_duplicate_groups' AS metric, count() AS groups
FROM
(
  SELECT network, dex, pool_id, tx_id, slot_no, order_ref
  FROM sentry.dex_swap
  WHERE network = '${NETWORK}'
  GROUP BY network, dex, pool_id, tx_id, slot_no, order_ref
  HAVING count() > 1
)
UNION ALL
SELECT 'dex_orderbook_fill_duplicate_groups', count()
FROM
(
  SELECT network, dex, tx_id, order_ref, fill_index
  FROM sentry.dex_orderbook_fill
  WHERE network = '${NETWORK}'
  GROUP BY network, dex, tx_id, order_ref, fill_index
  HAVING count() > 1
)
FORMAT TSV;
```

Passing predicates:

- `dex_pool_state`, `dex_swap`, `cnt_asset`, and `cnt_cip26` are non-zero.
- `dex_pool_state_keys.rows == dex_pool_state_keys.keys`.
- `cnt_asset_keys.rows == cnt_asset_keys.keys`.
- both duplicate group counts are zero.

## 5. Promotion And Rollback

CNT reload promotion is an atomic table rename inside `scripts/cip26-cnt-reload.sh`. The wrapper names
the backup table in `cnt-reload-evidence.properties` as `clickhouse_backup_table`. If public evidence
fails after a swap, restore the backup by renaming the bad table aside:

```sql
RENAME TABLE sentry.cnt_asset TO sentry.cnt_asset_bad_${RUN_ID},
             sentry.cnt_asset_before_cip26_${RUN_ID}_cip26 TO sentry.cnt_asset;
```

Then rerun:

```sh
NETWORK=mainnet REQUIRE_CIP26_METADATA=1 \
config/sentry-clickhouse/cnt-dex-verify.sh -- --host 10.0.40.1

scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir="lode/reports/public-dex-cnt-recheck-rollback-${RUN_ID}"
```

DEX protocol backfills are append-only inserts through staging tables. Keep the stage table names from
the helper output. For example, Sundae uses `sentry.dex_pool_state_sundae_v3_${RUN_ID}` and
`sentry.dex_swap_sundae_v3_${RUN_ID}`. If a just-promoted DEX backfill must be removed before
acceptance, delete exactly the staged keys and wait for mutations to finish:

```sql
ALTER TABLE sentry.dex_swap
DELETE WHERE (network, dex, pool_id, tx_id, slot_no, order_ref) IN
(
  SELECT network, dex, pool_id, tx_id, slot_no, order_ref
  FROM ${DEX_SWAP_STAGE}
);

ALTER TABLE sentry.dex_pool_state
DELETE WHERE (network, dex, pool_id, slot_no, tx_id) IN
(
  SELECT network, dex, pool_id, slot_no, tx_id
  FROM ${DEX_POOL_STAGE}
);

SELECT database, table, mutation_id, is_done, latest_fail_reason
FROM system.mutations
WHERE database = 'sentry'
  AND table IN ('dex_swap', 'dex_pool_state')
ORDER BY create_time DESC
LIMIT 20;
```

For `sentry.cnt_asset_metadata`, prefer the same staged-table pattern: load into a run-id table,
check expanded source counts and key coverage, then atomically swap the replacing table or insert by
anti-join. Do not promote metadata rows by ad hoc `INSERT SELECT` from an unchecked export directory.

## 6. CIP-25/CIP-68 Metadata Export And Checks

`CntDexExportMain --token-metadata` writes `cnt_asset_metadata.jsonl` in the same export directory as
the CNT files. A full replay can include CIP-25 mint-time metadata because the exporter folds
`AssetMetadataProjection` over the replayed blocks before the snapshot emits rows. The index source
follows the B4 flip — `--rocksdb-index` primary (secondary mode), `--off-heap-index` fallback:

```sh
NETWORK=mainnet
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
OUT_DIR="/srv/bean-index/backfill/sentry-cnt-metadata-${NETWORK}-${RUN_ID}"
CNT_DEX_ARGS="--network=$NETWORK"
CNT_DEX_ARGS="$CNT_DEX_ARGS --immutabledb=/srv/bean-index/fg/mainnet-fg.db"
CNT_DEX_ARGS="$CNT_DEX_ARGS --rocksdb-index=/srv/bean-index/rocksdb/mainnet/current --rocksdb-read-mode=secondary"
CNT_DEX_ARGS="$CNT_DEX_ARGS --cip26-dir=/srv/bean-index/cip26-registry/mappings"
CNT_DEX_ARGS="$CNT_DEX_ARGS --out-dir=$OUT_DIR --token-metadata"
# Fallback / oracle: swap the --rocksdb-index line for
#   --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx

BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256 nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="$CNT_DEX_ARGS"

test -s "$OUT_DIR/cnt_asset_metadata.jsonl"
```

> **Box-capacity caveat (metadata export only).** Unlike the `--cnt-only` CNT reload (which reads only
> the precomputed projections and folds nothing), this `--token-metadata` export STILL folds
> `--immutabledb` for CIP-25 via `AssetMetadataProjection` — on **either** source. So switching this
> path to `--rocksdb-index` does **not** reduce the from-genesis fold/heap footprint that swap-thrashed
> `idx`; the RocksDB win here is emit-speed + 46 GB-vs-487 GB disk for the holder/supply/first-mint
> projections, not fold avoidance. Making the metadata export truly light (sourcing CIP-25 from the
> RocksDB `mintHistory`/`asset_history` CF instead of folding `--immutabledb`) is a **separate future
> task** ([fold-free CIP-25-as-CF export PRD](../plan/cip25-metadata-cf-foldfree-export-prd.md), #96) —
> do not conflate it with the B4 CNT flip.

For a current-state CNT-only export, the metadata snapshot can include CIP-68 reference-UTxO metadata
and CIP-26 fields, but it cannot reconstruct CIP-25 mint metadata unless the from-genesis
`AssetMetadataProjection` fold is also available:

```sh
CNT_DEX_ARGS="--network=$NETWORK"
CNT_DEX_ARGS="$CNT_DEX_ARGS --immutabledb=/srv/bean-index/fg/mainnet-fg.db --cnt-only"
CNT_DEX_ARGS="$CNT_DEX_ARGS --rocksdb-index=/srv/bean-index/rocksdb/mainnet/current --rocksdb-read-mode=secondary"
CNT_DEX_ARGS="$CNT_DEX_ARGS --cip26-dir=/srv/bean-index/cip26-registry/mappings"
CNT_DEX_ARGS="$CNT_DEX_ARGS --out-dir=$OUT_DIR --token-metadata"
# Fallback / oracle: swap the --rocksdb-index line for
#   --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx

BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256 nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="$CNT_DEX_ARGS"
```

Do not treat a successful local metadata export as public sentry support. Public acceptance still
requires staged ClickHouse load evidence, deployed Worker route evidence, and public route smoke
evidence.

Once `sentry.cnt_asset_metadata` has been staged, use the same guard with the table name and required
source set:

```sh
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/projection-foundation-guard.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --metadata-table=sentry.cnt_asset_metadata \
  --require-source=cip25 \
  --require-source=cip68 \
  --require-decimals-source=cip26 \
  --out-dir="lode/reports/projection-foundation-metadata-${RUN_ID}" \
  --run-id="$RUN_ID"
```

Do not pass `--require-decimals-source=cip68` until CIP-68 decimals are parsed, exported, and tested.

The metadata source-count check is exactly:

```sql
SELECT expanded_source AS source, count() AS rows
FROM
(
  SELECT arrayJoin(arrayFilter(x -> x != '', splitByChar('+', source))) AS expanded_source
  FROM ${METADATA_TABLE}
  WHERE network = '${NETWORK}'
)
GROUP BY expanded_source
ORDER BY expanded_source
FORMAT TSV;
```

The metadata key-coverage check is exactly:

```sql
SELECT 'metadata_keys' AS metric,
       count() AS rows,
       uniqExact(tuple(network, policy_id, asset_name)) AS keys
FROM ${METADATA_TABLE}
WHERE network = '${NETWORK}'
FORMAT TSV;
```

The missing-decimals check is exactly:

```sql
SELECT expanded_source AS source,
       countIf(decimals_source = '' OR decimals_source IS NULL) AS missing_decimals
FROM
(
  SELECT arrayJoin(arrayFilter(x -> x != '', splitByChar('+', source))) AS expanded_source,
         decimals_source
  FROM ${METADATA_TABLE}
  WHERE network = '${NETWORK}'
)
WHERE expanded_source IN ('cip26', 'cip68')
GROUP BY expanded_source
ORDER BY expanded_source
FORMAT TSV;
```

`--require-decimals-source=<src>` does **not** require every `<src>`-tagged row to carry decimals —
CIP-26 leaves `decimals` optional and CIP-68 decimals are not yet parsed, so a source-tagged row with a
NULL `decimals` and empty `decimals_source` is CIP-faithful, not a defect. The guard enforces two
invariants instead: (a) **capture** — at least one row has `decimals_source = <src>` (from
`clickhouse-metadata-decimals-source-counts.tsv`), so the source's decimals are actually represented;
and (b) **integrity** — no row has a non-NULL `decimals` value with an empty `decimals_source`
(`orphan_decimals = 0`). The `missing_decimals` metric above is retained as evidence only, not a gate.

Metadata publication blockers:

- no staged `sentry.cnt_asset_metadata` table in the operator ClickHouse;
- missing `source`, `policy_id`, `asset_name`, `decimals`, or `decimals_source` fields;
- zero expanded source rows for a source being claimed;
- key coverage mismatch for `(network, policy_id, asset_name)`;
- public Worker route does not expose and bound the new metadata fields after deployment;
- staging guard output is absent.

## 7. Public Smoke And Cost Checks

The guard probes these public routes and fails if any route is not HTTP 200, returns invalid JSON,
returns an empty array, or exceeds `--max-route-ms`:

- `/v1/cnt/tokens?network=${NETWORK}&limit=5`
- `/v1/cnt/token?network=${NETWORK}&policy=<sample-policy>&name=<sample-asset-name>`
- `/v1/dex/pairs?network=${NETWORK}&limit=5`
- `/v1/dex/pools?network=${NETWORK}&limit=5`
- `/v1/dex/trades?network=${NETWORK}&limit=5`

Archive:

- `public-route-timings.tsv`
- `public-cnt-tokens.json`
- `public-cnt-token.json`
- `public-dex-pairs.json`
- `public-dex-pools.json`
- `public-dex-trades.json`
- `evidence.properties`

For a production DEX/CNT deployment, also run the broader existing public evidence helpers:

```sh
scripts/dex-cnt-operational-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir="lode/reports/dex-cnt-operational-${RUN_ID}" \
  --run-id="$RUN_ID" \
  --worker-version="<value from /v1/status>"

scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir="lode/reports/public-dex-cnt-recheck-${RUN_ID}"
```

## 8. PF-62/PF-63 Acceptance Rule

PF-62 is not complete until the staging ClickHouse database or staged production tables have a
passing guard output directory linked from lode. PF-63 is not complete until the production public
routes pass after deployment and the handoff records the exact evidence directory.

If staging/operator access is unavailable, record that blocker in the handoff and leave PF-62/PF-63
unchecked.
