---
type: Runbook
title: "Runbook - SundaeSwap V3 DEX backfill"
---

# SundaeSwap V3 DEX backfill

This runbook is the guarded path for publishing experimental SundaeSwap V3 rows into the public
Sentry DEX cache. It is intentionally narrower than the full CNT/DEX reload path: only
`SUNDAESWAP_V3` rows are exported, validated, staged, and promoted.

Do not point `config/sentry-clickhouse/load.sh` at a raw experimental `cntDexExport` directory. A
full raw directory can contain already-loaded Minswap rows, and loading it directly can duplicate
production `dex_swap` data.

## Preconditions

- Box B has the updated `bean-index` source or bundle containing `SundaeSwapV3PoolAuditMain` with
  `--out=<file>` and `CntDexExportMain` with
  `--dex-only --dex=<DEX> --sundae-v3-fast-backfill`.
- Box B has the settled stores:
  - `/srv/bean-index/fg/mainnet-lsm-idx`
  - `/srv/bean-index/fg/mainnet-fg.db`
- The Cardano Token Registry mirror exists at `/srv/bean-index/cip26-registry/mappings`.
- Box A ClickHouse schema has the additive bid/ask fee columns in `sentry.dex_pool_state` and the
  additive order-detail columns in `sentry.dex_swap`.
- If running from Box B, the source export contains the `CLICKHOUSE_HTTP_URL` helper that splits
  multi-statement SQL into one HTTP request per statement. Box B reaches ClickHouse at
  `http://10.0.40.1:8123/`; do not rely on `clickhouse-client` or HTTP `multiquery=1`.
- The source export writes `sundae-v3-fast-backfill.properties` beside the raw JSONL files. The helper
  fails closed without that summary, so a promoted artifact always preserves the fast-path phase
  counters.
- The public Worker/static bundle can serve `/v1/dex/trades` order-detail fields.

## 1. Archive The Pool-Audit Gate

Run this on Box B before export or load. Keep the JSON artifact even if the audit exits non-zero.

```sh
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
nix develop -c gradle :bean-index:sundaeV3PoolAudit \
  -PsundaeV3PoolAuditArgs="--off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --out=lode/reports/sundae-v3-pool-audit-${RUN_ID}.json --fail-on-asymmetric-fees"
```

The artifact must include:

- `dex:"SUNDAESWAP_V3"`
- `pool_candidates`
- `decoded`
- `asymmetric_fees`
- `statuses`

With the directional-fee schema extension in place, non-zero `asymmetric_fees` is informational: those
rows should also be counted as decoded, and the bid/ask values must be present in exported
`dex_pool_state` rows. If the audit exits non-zero because an unsupported status remains, do not
register/backfill Sundae publicly until that status is fixed or the exclusion is explicitly accepted in
lode.

## 2. Create A Filtered Artifact

First run the helper in dry-run mode:

```sh
scripts/sundae-v3-backfill-load.sh \
  --network=mainnet \
  --raw-out-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-raw-$(date -u +%Y%m%dT%H%M%SZ) \
  --filtered-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-$(date -u +%Y%m%dT%H%M%SZ) \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --cip26-dir=/srv/bean-index/cip26-registry/mappings \
  --dry-run
```

Then run filter-only:

```sh
scripts/sundae-v3-backfill-load.sh \
  --network=mainnet \
  --raw-out-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-raw-<run> \
  --filtered-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-<run> \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --cip26-dir=/srv/bean-index/cip26-registry/mappings \
  --filter-only
```

The helper now runs the sparse Sundae fast path: it scans the off-heap pool-policy index, exports
decoded pool-state rows from current unspent pool UTxOs, and decodes only candidate blocks that spent
decoded Sundae swap-order outputs for exact order-context trades.

Do not rerun the old full-from-genesis Box B export casually. On 2026-06-27, the previous command from
`/home/angerman/cardano-bean-050f5f311` reached only `250,000/13,587,204` blocks (`1.8%`) at about
`33 blk/s`, with an ETA around `6,736m`. That attempt was interrupted before any ClickHouse write and
the partial raw/filter directories were removed.

Do not rerun the first sparse Box B export from
`/home/angerman/cardano-bean-17b2dd472` either. That 2026-06-27 run was stopped after about 2.5 h:
it emitted 480,783 historical pool rows and then decoded spends from too broad a pool-spend
candidate set. Use a source revision that exports current unspent pool rows and selects candidate
blocks from spent decoded order UTxOs.

Do not rerun the second sparse Box B export from
`/home/angerman/cardano-bean-4960b5f49`, run id `20260627T060429Z`, without the spend-point block
lookup fix. That run was stopped after about 68 minutes: the current-pool phase stayed bounded at 640
rows, but order-candidate collection spent its time resolving `TxRecord`s through random off-heap tx
lookups. Use a source revision that maps `Match.Spend.point().hash()` through `ImmutableDb.get(hash)`
before falling back to the tx index.

Do not rerun the third sparse Box B export from
`/home/angerman/cardano-bean-933c9f127`, run id `20260627T071841Z`, without the in-memory block-number
lookup. That run was stopped after about 33 minutes: it reached the same bounded 640 current pool
rows, but `ImmutableDb.get(hash)` still read full block bytes for every spent order candidate. Use a
source revision with `ImmutableDb.blockNo(hash)` for candidate grouping.

Do not rerun the fourth sparse Box B export from `/home/angerman/cardano-bean-5f7d48bea`, run id
`20260627T080248Z`, without the candidate-input lookup fix. That run was stopped after `3h55m16s`:
it used `ImmutableDb.blockNo(hash)`, kept the pool phase bounded at 640 current rows, and reached
10,196 swap temp rows, but the Java stack still showed `OffHeapIndex.getMatch` inside the generic
context decoder for candidate transaction inputs. Use a source revision at or after `9b9f9441a`,
where the fast exporter carries consumed order datums and previous pool states from the sparse scans
and avoids those random reads.

Do not rerun the fifth sparse Box B export from `/home/angerman/cardano-bean-cf801170f`, run id
`20260627T120000Z`, without the pool-spend order prefilter. That run was stopped after `9m23s` before
raw files were written: it avoided candidate-input lookups, but the stack showed datum hash reads
while scanning every Sundae order match before checking whether the scoop tx also spent a Sundae
pool. Use a source revision at or after `39d67a50a`, where order datum reads are narrowed to order
spends whose tx id is present in the Sundae pool-spend set.

Do not rerun the sixth sparse Box B export from `/home/angerman/cardano-bean-5eaafafde`, run id
`20260627T121300Z`, without the spent-order streaming fix. That run was stopped after `42m41s`: it
completed the first pool-policy pass at 640 rows, but the order pass still walked full order matches
through the generic payment-credential streamer. Use a source revision at or after `5b182af30`,
where the off-heap order stream checks the spend-side store and pool-spend tx filter before reading
the full create record.

Do not rerun the seventh sparse Box B export from `/home/angerman/cardano-bean-0dbf111ff`, run id
`20260627T130100Z`, without the spending-tx order lookup. That run was stopped after `42m20s`: it
completed the first pool-policy pass at 640 rows and used the spent-order stream, but still walked
the whole historical order credential. Use a source revision at or after `43cf0cef7`, where order
candidates are found through `spentBy(spendingTx)` for txs that spent a Sundae pool.

Do not rerun the eighth sparse Box B export from `/home/angerman/cardano-bean-466c26825`, run id
`20260627T134900Z`, without spent pool validation during the first pool pass. That run was stopped
after `43m36s`: it completed the pool pass at 640 rows and used the spending-tx index, but the tx set
was still built from broad pool-policy matches before validating the spent pool datum. Use a source
revision at or after `c88d4297e`, where only decoded Sundae pool-spend txs feed order lookup.

Do not rerun the ninth sparse Box B export from `/home/angerman/cardano-bean-2d9c5c265`, run id
`20260627T144000Z`, without streamed off-heap spent-by lookups and pool-spend progress counters. That
run was stopped after `44m04s`: it reached 640 current pool rows, then remained in
`OffHeapIndex.spentBy` / `resolve` for decoded pool-spend txs without writing swap rows. Use a source
revision at or after `fd842755e`, where `SundaeV3FastBackfill` streams `OffHeapIndex.forEachSpentBy`
and logs `pool_scan_done`, `pool_spend_scan_progress`, and `pool_spend_scan_done`.

Do not rerun the tenth sparse Box B export from `/home/angerman/cardano-bean-82cabc2dc`, run id
`20260627T153100Z`, without block-grouping decoded pool-spend txs. That run showed
`pool_candidates=556613`, `pool_rows=665`, `pool_spending_txs=480135`, then spent about 11 minutes in
the streamed per-tx lookup loop without reaching the first 24k progress checkpoint. Use a source
revision at or after `61d73e1d0`, where decoded pool-spend txs are grouped by block number and the
order phase inspects matching scoop tx inputs from block-ordered reads instead of issuing one
secondary-index lookup per decoded pool-spend tx.

Do not rerun the eleventh sparse Box B export from `/home/angerman/cardano-bean-1159d229f`, run id
`20260627T161900Z`, without redeemer-filtered scoop input lookup. That run reached
`pool_spending_txs=480135` and `pool_spend_blocks=396803`, then stayed in `OffHeapIndex.getMatch`
while resolving every input of matching scoop txs. Use a source revision at or after `9ca2aaf51`,
where only SPEND redeemer-indexed inputs are considered and known previous pool input refs are skipped
before reading candidate order matches.

The helper runs `cntDexExport` with:

```text
--dex-only --dex=SUNDAESWAP_V3 --experimental-sundae-v3-context-trades --sundae-v3-fast-backfill
```

It then validates the JSONL artifact with `jq`. Review
`sundae-v3-backfill.properties`; it must record non-zero `filtered_swap_rows`, zero non-Sundae rows,
the expected `network`, non-empty `order_ref` values, and copied fast-path counters:

- `fast_pool_candidates`
- `fast_pool_rows`
- `fast_pool_spending_txs`
- `fast_order_candidates`
- `fast_swap_order_rows`
- `fast_spent_order_rows`
- `fast_candidate_txs`
- `fast_candidate_blocks`
- `fast_decoded_blocks`
- `fast_swap_rows`

The helper cross-checks `fast_pool_rows == filtered_pool_rows` and
`fast_swap_rows == filtered_swap_rows`; do not promote a raw export that lacks the summary file or has
counter mismatches.

## 3. Promote Through Staging Tables

Promote only after the audit gate and manual filtered-artifact review pass:

```sh
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/sundae-v3-backfill-load.sh \
  --network=mainnet \
  --export-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-raw-<run> \
  --filtered-dir=/home/angerman/cardano-bean/sentry-dex-mainnet-sundae-v3-only-<run> \
  --apply-schema
```

The helper loads staging tables, rejects duplicate staged swap keys, and inserts into canonical
ClickHouse via anti-join on `(network,dex,pool_id,tx_id,slot_no,order_ref)`.
In HTTP mode, the helper sends schema/staging statements one at a time and only uses
`input_format_defaults_for_omitted_fields=1` for JSONEachRow inserts.

## 4. Archive Public Evidence

Record these in the production lode note after promotion:

- pool-audit artifact path and summary counts
- raw export directory and filtered directory
- `fast_*` phase counters from `sundae-v3-backfill.properties`
- `filtered_pool_rows` and `filtered_swap_rows`
- pre/post Minswap `dex_swap` counts
- Sundae staged/promoted counts
- duplicate-swap verification
- Worker version
- public `/v1/dex/trades` row with populated `order_ref`
- public `/v1/dex/coverage`
- public DEX pair-label evidence

Capture the public/ClickHouse evidence bundle with the deployed Worker version:

```sh
RUN_ID=$(date -u +%Y%m%dT%H%M%SZ)
CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
scripts/dex-cnt-operational-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out-dir="lode/reports/dex-cnt-operational-mainnet-${RUN_ID}" \
  --run-id="$RUN_ID" \
  --worker-version=<cloudflare-worker-version> \
  --require-dex-order-detail
```

The helper writes `evidence.properties`, ClickHouse row/protocol counts including `cnt_cip26_rows`,
public route samples, the `scripts/cip26-public-evidence.sh` transcript, the generic
`scripts/dex-pair-label-audit.sh` JSON/text output for pools, pairs, volume, and sampled trades, and
the `scripts/cnt-label-audit.sh` JSON/text output for `/v1/cnt/tokens` plus sampled `/v1/cnt/token`
detail rows. For a future protocol-specific backfill, run
`scripts/dex-pair-label-audit.sh --require-dex=<DEX>` against the deployed API and archive that
output beside the evidence bundle. If public `/v1/dex/*` is empty, inspect the ClickHouse counts and
Worker version recorded there before treating the decoder/backfill as the cause.

The public coverage route must not claim Sundae support until rows are loaded, labels are audited,
and the route/UI regression fixtures name the included protocol set.
