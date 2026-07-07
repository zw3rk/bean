#!/usr/bin/env bash
# Safe operator helper for the experimental SundaeSwap V3 DEX backfill.
#
# This intentionally never points config/sentry-clickhouse/load.sh at a full cntDexExport directory.
# It first filters the export down to SUNDAESWAP_V3 DEX rows, validates the filtered files, then
# inserts those rows through staging tables with duplicate guards.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEX="SUNDAESWAP_V3"
FAST_SUMMARY_FILE="sundae-v3-fast-backfill.properties"

usage() {
  cat >&2 <<'EOF'
usage: scripts/sundae-v3-backfill-load.sh [options] [-- clickhouse-client args...]

Source selection (ADR-0039 / Track B4, #97): the fast backfill reads the live serving node's RocksDB
store by DEFAULT (a by-policy candidate scan over its BY_POLICY column family, secondary mode — no
487 GB LSM, no writer-lock contention). The LSM (--off-heap-index) stays as the explicit, reversible
FALLBACK + byte-identical oracle. Revert to it with one signal: BEAN_EXPORT_SOURCE=lsm, --source=lsm,
or simply passing --off-heap-index=<dir>.

Options:
  --network=<net>              Network to backfill (default: $NETWORK or mainnet)
  --export-dir=<dir>           Existing raw cntDexExport output to filter
  --raw-out-dir=<dir>          Raw export dir when this script runs cntDexExport
  --filtered-dir=<dir>         Filtered Sundae-only output dir (default: <export-dir>-sundae-v3)
  --immutabledb=<dir>          ImmutableDB path for running cntDexExport when --export-dir is absent
  --source=<rocksdb|lsm>       Candidate index source (default: rocksdb; ADR-0039 B4). lsm = fallback.
  --rocksdb-index=<dir>        Live node RocksDB store (default: /srv/bean-index/rocksdb/<net>/current)
  --rocksdb-read-mode=<mode>   secondary (default; no writer-lock contention) | readonly | checkpoint
  --rocksdb-secondary-dir=<d>  Secondary info-log scratch (default: /srv/bean-index/scratch/rocks-secondary-<net>)
  --off-heap-index=<dir>       LSM fallback/oracle context index for spent pool/order lookup;
                               passing it selects the LSM source
  --cip26-dir=<dir>            Optional CIP-26 mappings dir passed through to cntDexExport
  --run-id=<id>                SQL-safe run id (default: UTC timestamp)
  --filter-only                Stop after writing and validating the filtered files
  --allow-empty-pools          Permit zero Sundae pool-state rows; swaps are still required
  --apply-schema               Apply config/sentry-clickhouse/schema.sql before staging
  --dry-run                    Print the planned operation and exit
  -h, --help                   Show this help

Environment:
  BEAN_INDEX_BIN               Optional installed bean-index launcher. When unset, uses Gradle.
  BEAN_EXPORT_SOURCE           rocksdb (default) | lsm. The one-env fallback to the LSM oracle.
  ROCKSDB_INDEX                Override the RocksDB primary dir (default /srv/bean-index/rocksdb/<net>/current).
  ROCKSDB_READ_MODE            Override the RocksDB read mode (default secondary).
  ROCKSDB_SECONDARY_DIR        Override the secondary scratch dir.
  BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB  Secondary block cache cap in MB (default: 256; keeps the export
                               from pressuring the live node's heap on the shared box).
  CLICKHOUSE_CLIENT_BIN        Optional clickhouse-client path (default: clickhouse-client).
  CLICKHOUSE_HTTP_URL          Optional ClickHouse HTTP endpoint. When set, curl is used instead of
                               clickhouse-client and clickhouse-client args after -- are rejected.
  CLICKHOUSE_HTTP_TIMEOUT      HTTP request timeout seconds (default: 600).
  CURL_BIN                     Optional curl path for CLICKHOUSE_HTTP_URL mode (default: curl).

When this script runs cntDexExport, it uses --dex-only --dex=SUNDAESWAP_V3 and
--experimental-sundae-v3-context-trades with --sundae-v3-fast-backfill. Existing raw exports are
still filtered and validated, but they must include the experimental context rows. This script
rejects filtered swap rows without order_ref, because public Sundae rows must be exact order-context
rows, not aggregate reserve-delta fallback rows. The raw export must also include
sundae-v3-fast-backfill.properties so promoted artifacts preserve phase counters.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
RUN_ID="${RUN_ID:-$(date -u +%Y%m%d_%H%M%S)}"
EXPORT_DIR="${EXPORT_DIR:-}"
RAW_OUT_DIR="${RAW_OUT_DIR:-}"
FILTERED_DIR="${FILTERED_DIR:-}"
IMMUTABLEDB="${IMMUTABLEDB:-}"
OFF_HEAP_INDEX="${OFF_HEAP_INDEX:-}"
EXPORT_SOURCE="${BEAN_EXPORT_SOURCE:-}"
ROCKSDB_INDEX="${ROCKSDB_INDEX:-}"
ROCKSDB_READ_MODE="${ROCKSDB_READ_MODE:-}"
ROCKSDB_SECONDARY_DIR="${ROCKSDB_SECONDARY_DIR:-}"
ROCKSDB_BLOCK_CACHE_MB="${BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB:-256}"
CIP26_DIR="${CIP26_DIR:-}"
FILTER_ONLY=0
ALLOW_EMPTY_POOLS=0
APPLY_SCHEMA=0
DRY_RUN=0
CH_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --export-dir=*) EXPORT_DIR="${1#--export-dir=}" ;;
    --raw-out-dir=*) RAW_OUT_DIR="${1#--raw-out-dir=}" ;;
    --filtered-dir=*) FILTERED_DIR="${1#--filtered-dir=}" ;;
    --immutabledb=*) IMMUTABLEDB="${1#--immutabledb=}" ;;
    --source=*) EXPORT_SOURCE="${1#--source=}" ;;
    --rocksdb-index=*) ROCKSDB_INDEX="${1#--rocksdb-index=}" ;;
    --rocksdb-read-mode=*) ROCKSDB_READ_MODE="${1#--rocksdb-read-mode=}" ;;
    --rocksdb-secondary-dir=*) ROCKSDB_SECONDARY_DIR="${1#--rocksdb-secondary-dir=}" ;;
    --off-heap-index=*) OFF_HEAP_INDEX="${1#--off-heap-index=}" ;;
    --cip26-dir=*) CIP26_DIR="${1#--cip26-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --filter-only) FILTER_ONLY=1 ;;
    --allow-empty-pools) ALLOW_EMPTY_POOLS=1 ;;
    --apply-schema) APPLY_SCHEMA=1 ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      CH_ARGS=("$@")
      break
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$NETWORK" in
  ""|*[!a-z0-9_-]*) fail "NETWORK must contain only lowercase letters, digits, underscores, or hyphens" ;;
esac
case "$RUN_ID" in
  ""|*[!A-Za-z0-9_]*) fail "run id must contain only letters, digits, and underscores" ;;
esac

# Source selection (ADR-0039 / Track B4, #97). RocksDB is the DEFAULT; the LSM is the reversible
# fallback + byte-identical oracle. Precedence: (1) --source / BEAN_EXPORT_SOURCE (explicit) wins;
# (2) otherwise an LSM signal (--off-heap-index or OFF_HEAP_INDEX) => lsm; (3) otherwise => rocksdb.
# Passing both index flags without --source is ambiguous and rejected.
if [ -z "$EXPORT_SOURCE" ]; then
  if [ -n "$OFF_HEAP_INDEX" ] && [ -n "$ROCKSDB_INDEX" ]; then
    fail "ambiguous source: set only one of --off-heap-index / --rocksdb-index, or pass --source=<rocksdb|lsm>"
  elif [ -n "$OFF_HEAP_INDEX" ]; then
    EXPORT_SOURCE="lsm"
  else
    EXPORT_SOURCE="rocksdb"
  fi
fi
case "$EXPORT_SOURCE" in
  rocksdb|lsm) ;;
  *) fail "source must be 'rocksdb' or 'lsm', got: $EXPORT_SOURCE" ;;
esac
if [ "$EXPORT_SOURCE" = "rocksdb" ]; then
  if [ -z "$ROCKSDB_INDEX" ]; then
    ROCKSDB_INDEX="/srv/bean-index/rocksdb/${NETWORK}/current"
  fi
  if [ -z "$ROCKSDB_READ_MODE" ]; then
    ROCKSDB_READ_MODE="secondary"
  fi
  if [ -z "$ROCKSDB_SECONDARY_DIR" ]; then
    ROCKSDB_SECONDARY_DIR="/srv/bean-index/scratch/rocks-secondary-${NETWORK}"
  fi
else
  if [ -z "$OFF_HEAP_INDEX" ]; then
    OFF_HEAP_INDEX="/srv/bean-index/fg/${NETWORK}-lsm-idx"
  fi
fi

if [ -n "$EXPORT_DIR" ] && [ -n "$RAW_OUT_DIR" ]; then
  fail "set only one of --export-dir or --raw-out-dir"
fi
if [ -z "$EXPORT_DIR" ]; then
  if [ -z "$RAW_OUT_DIR" ]; then
    RAW_OUT_DIR="sentry-dex-${NETWORK}-sundae-v3-raw-${RUN_ID}"
  fi
  EXPORT_DIR="$RAW_OUT_DIR"
fi
if [ -z "$FILTERED_DIR" ]; then
  FILTERED_DIR="${EXPORT_DIR%/}-sundae-v3"
fi

print_plan() {
  cat <<EOF
network=$NETWORK
run_id=$RUN_ID
dex=$DEX
export_dir=$EXPORT_DIR
filtered_dir=$FILTERED_DIR
immutabledb=$IMMUTABLEDB
export_source=$EXPORT_SOURCE
rocksdb_index=$ROCKSDB_INDEX
rocksdb_read_mode=$ROCKSDB_READ_MODE
rocksdb_secondary_dir=$ROCKSDB_SECONDARY_DIR
rocksdb_block_cache_mb=$ROCKSDB_BLOCK_CACHE_MB
off_heap_index=$OFF_HEAP_INDEX
cip26_dir=$CIP26_DIR
filter_only=$FILTER_ONLY
allow_empty_pools=$ALLOW_EMPTY_POOLS
apply_schema=$APPLY_SCHEMA
bean_index_bin=${BEAN_INDEX_BIN:-}
clickhouse_client_bin=${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}
clickhouse_http_url=${CLICKHOUSE_HTTP_URL:-}
clickhouse_args=${CH_ARGS[*]:-}
EOF
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
  exit 0
fi

run_export_if_needed() {
  if [ -f "$EXPORT_DIR/dex_swap.jsonl" ] || [ -f "$EXPORT_DIR/dex_pool_state.jsonl" ]; then
    return
  fi
  [ -n "$IMMUTABLEDB" ] || fail "missing --immutabledb for raw export"
  [ -d "$IMMUTABLEDB" ] || fail "missing ImmutableDB dir: $IMMUTABLEDB"
  if [ -n "$CIP26_DIR" ]; then
    [ -d "$CIP26_DIR" ] || fail "missing CIP-26 dir: $CIP26_DIR"
  fi

  export_args=(
    "--network=$NETWORK"
    "--dex-only"
    "--dex=$DEX"
    "--immutabledb=$IMMUTABLEDB"
    "--out-dir=$EXPORT_DIR"
    "--experimental-sundae-v3-context-trades"
    "--sundae-v3-fast-backfill"
  )
  if [ "$EXPORT_SOURCE" = "rocksdb" ]; then
    # RocksDB primary (ADR-0039 B4, #97): a by-policy candidate scan over the live node's store as a
    # secondary follower — no writer-lock contention. Cap the block cache so the export never
    # pressures the node's heap on the shared indexer box.
    [ -d "$ROCKSDB_INDEX" ] || fail "missing rocksdb index dir: $ROCKSDB_INDEX"
    export BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB="$ROCKSDB_BLOCK_CACHE_MB"
    export_args+=(
      "--rocksdb-index=$ROCKSDB_INDEX"
      "--rocksdb-read-mode=$ROCKSDB_READ_MODE"
      "--rocksdb-secondary-dir=$ROCKSDB_SECONDARY_DIR"
    )
  else
    # LSM fallback/oracle (ADR-0030): the 487 GB from-genesis off-heap index.
    [ -d "$OFF_HEAP_INDEX" ] || fail "missing off-heap index dir: $OFF_HEAP_INDEX"
    export_args+=("--off-heap-index=$OFF_HEAP_INDEX")
  fi
  if [ -n "$CIP26_DIR" ]; then
    export_args+=("--cip26-dir=$CIP26_DIR")
  fi

  if [ -n "${BEAN_INDEX_BIN:-}" ]; then
    BEAN_MAIN=com.zw3rk.bean.index.CntDexExportMain "$BEAN_INDEX_BIN" "${export_args[@]}"
  else
    for arg in "${export_args[@]}"; do
      case "$arg" in
        *[[:space:]]*)
          fail "Gradle cntDexExport args cannot contain whitespace; set BEAN_INDEX_BIN for this path: $arg"
          ;;
      esac
    done
    nix develop -c gradle :bean-index:cntDexExport -PcntDexExportArgs="${export_args[*]}"
  fi
}

count_rows() {
  if [ -f "$1" ]; then
    wc -l < "$1" | tr -d ' '
  else
    printf '0'
  fi
}

count_dex_rows() {
  local file="$1"
  local dex="$2"
  if [ ! -f "$file" ]; then
    printf '0'
    return
  fi
  jq -r --arg dex "$dex" 'select(.dex == $dex) | 1' "$file" | wc -l | tr -d ' '
}

count_non_dex_rows() {
  local file="$1"
  local dex="$2"
  if [ ! -f "$file" ]; then
    printf '0'
    return
  fi
  jq -r --arg dex "$dex" 'select(has("dex") and .dex != $dex) | 1' "$file" | wc -l | tr -d ' '
}

fast_summary_value() {
  local key="$1"
  local file="$2"
  local line value
  line="$(grep -E "^${key}=" "$file" | tail -n 1 || true)"
  [ -n "$line" ] || fail "missing fast backfill summary key: $key"
  value="${line#*=}"
  case "$value" in
    ''|*[!0-9]*) fail "fast backfill summary key $key must be a non-negative integer, got: $value" ;;
  esac
  printf '%s' "$value"
}

append_fast_summary() {
  local filtered_pool_rows="$1"
  local filtered_swap_rows="$2"
  local file="$EXPORT_DIR/$FAST_SUMMARY_FILE"
  local key value fast_pool_rows fast_swap_rows
  local -a keys=(
    pool_candidates
    pool_rows
    pool_spending_txs
    order_candidates
    swap_order_rows
    spent_order_rows
    candidate_txs
    candidate_blocks
    decoded_blocks
    swap_rows
  )

  [ -f "$file" ] || fail "missing fast backfill summary: $file"

  fast_pool_rows="$(fast_summary_value pool_rows "$file")"
  fast_swap_rows="$(fast_summary_value swap_rows "$file")"
  [ "$fast_pool_rows" = "$filtered_pool_rows" ] \
    || fail "fast summary pool_rows=$fast_pool_rows does not match filtered_pool_rows=$filtered_pool_rows"
  [ "$fast_swap_rows" = "$filtered_swap_rows" ] \
    || fail "fast summary swap_rows=$fast_swap_rows does not match filtered_swap_rows=$filtered_swap_rows"

  for key in "${keys[@]}"; do
    value="$(fast_summary_value "$key" "$file")"
    printf 'fast_%s=%s\n' "$key" "$value"
  done >>"$FILTERED_DIR/sundae-v3-backfill.properties"
}

filter_dex_file() {
  local in="$1"
  local out="$2"
  [ -f "$in" ] || fail "missing raw export file: $in"
  jq -c --arg dex "$DEX" 'select(.dex == $dex)' "$in" > "$out"
}

validate_filtered_files() {
  local pool_file="$FILTERED_DIR/dex_pool_state.jsonl"
  local swap_file="$FILTERED_DIR/dex_swap.jsonl"
  local pool_rows swap_rows pool_leaks swap_leaks wrong_network_rows empty_order_ref duplicate_pools duplicate_swaps

  pool_rows="$(count_rows "$pool_file")"
  swap_rows="$(count_rows "$swap_file")"
  pool_leaks="$(count_non_dex_rows "$pool_file" "$DEX")"
  swap_leaks="$(count_non_dex_rows "$swap_file" "$DEX")"
  wrong_network_rows="$(
    {
      jq -r --arg network "$NETWORK" 'select(.network != $network) | 1' "$pool_file"
      jq -r --arg network "$NETWORK" 'select(.network != $network) | 1' "$swap_file"
    } | wc -l | tr -d ' '
  )"
  empty_order_ref="$(
    jq -r --arg dex "$DEX" 'select(.dex == $dex and ((.order_ref // "") == "")) | 1' "$swap_file" \
      | wc -l \
      | tr -d ' '
  )"
  duplicate_pools="$(
    jq -r '[.network, .dex, .pool_id, (.slot_no | tostring), .tx_id] | @tsv' "$pool_file" \
      | sort \
      | uniq -d \
      | wc -l \
      | tr -d ' '
  )"
  duplicate_swaps="$(
    jq -r '[.network, .dex, .pool_id, .tx_id, (.slot_no | tostring), (.order_ref // "")] | @tsv' "$swap_file" \
      | sort \
      | uniq -d \
      | wc -l \
      | tr -d ' '
  )"

  if [ "$ALLOW_EMPTY_POOLS" = "0" ] && [ "$pool_rows" = "0" ]; then
    fail "filtered export has zero Sundae pool rows; pass --allow-empty-pools only for context-trade-only pre-registration exports"
  fi
  [ "$swap_rows" != "0" ] || fail "filtered export has zero Sundae swap rows"
  [ "$pool_leaks" = "0" ] || fail "filtered pool file contains non-$DEX rows"
  [ "$swap_leaks" = "0" ] || fail "filtered swap file contains non-$DEX rows"
  [ "$wrong_network_rows" = "0" ] || fail "filtered files contain rows outside network=$NETWORK: $wrong_network_rows"
  [ "$empty_order_ref" = "0" ] || fail "filtered Sundae swap rows without order_ref detected: $empty_order_ref"
  [ "$duplicate_pools" = "0" ] || fail "filtered Sundae duplicate pool keys detected: $duplicate_pools"
  [ "$duplicate_swaps" = "0" ] || fail "filtered Sundae duplicate swap keys detected: $duplicate_swaps"

  cat >"$FILTERED_DIR/sundae-v3-backfill.properties" <<EOF
network=$NETWORK
run_id=$RUN_ID
dex=$DEX
raw_export_dir=$EXPORT_DIR
filtered_dir=$FILTERED_DIR
filtered_pool_rows=$pool_rows
filtered_swap_rows=$swap_rows
EOF
  append_fast_summary "$pool_rows" "$swap_rows"

  echo "OK filtered Sundae rows: pools=$pool_rows swaps=$swap_rows filtered_dir=$FILTERED_DIR"
}

filter_export() {
  command -v jq >/dev/null 2>&1 || fail "missing jq"
  [ -d "$EXPORT_DIR" ] || fail "missing export dir: $EXPORT_DIR"
  [ "$EXPORT_DIR" != "$FILTERED_DIR" ] || fail "filtered dir must differ from export dir"
  tmp_left="$(find "$EXPORT_DIR" -type f -name '*.tmp' -print -quit)"
  [ -z "$tmp_left" ] || fail "partial tmp export left behind: $tmp_left"
  rm -rf "$FILTERED_DIR"
  mkdir -p "$FILTERED_DIR"
  if [ -f "$EXPORT_DIR/dex_pool_state.jsonl" ]; then
    filter_dex_file "$EXPORT_DIR/dex_pool_state.jsonl" "$FILTERED_DIR/dex_pool_state.jsonl"
  else
    : >"$FILTERED_DIR/dex_pool_state.jsonl"
  fi
  filter_dex_file "$EXPORT_DIR/dex_swap.jsonl" "$FILTERED_DIR/dex_swap.jsonl"
  validate_filtered_files

  raw_pool_sundae="$(count_dex_rows "$EXPORT_DIR/dex_pool_state.jsonl" "$DEX")"
  raw_swap_sundae="$(count_dex_rows "$EXPORT_DIR/dex_swap.jsonl" "$DEX")"
  raw_pool_other="$(count_non_dex_rows "$EXPORT_DIR/dex_pool_state.jsonl" "$DEX")"
  raw_swap_other="$(count_non_dex_rows "$EXPORT_DIR/dex_swap.jsonl" "$DEX")"
  cat >>"$FILTERED_DIR/sundae-v3-backfill.properties" <<EOF
raw_pool_sundae_rows=$raw_pool_sundae
raw_swap_sundae_rows=$raw_swap_sundae
raw_pool_other_dex_rows=$raw_pool_other
raw_swap_other_dex_rows=$raw_swap_other
EOF
}

load_clickhouse() {
  local ch_bin="${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}"
  local pool_file="$FILTERED_DIR/dex_pool_state.jsonl"
  local swap_file="$FILTERED_DIR/dex_swap.jsonl"
  local pool_stage="sentry.dex_pool_state_sundae_v3_${RUN_ID}"
  local swap_stage="sentry.dex_swap_sundae_v3_${RUN_ID}"
  local pool_rows swap_rows leak_rows duplicate_swaps
  local target_missing_pools target_missing_swaps target_duplicate_pools target_duplicate_swaps

  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    [ "${#CH_ARGS[@]}" = "0" ] || fail "clickhouse-client args after -- are not supported with CLICKHOUSE_HTTP_URL"
    command -v "${CURL_BIN:-curl}" >/dev/null 2>&1 || fail "missing curl: ${CURL_BIN:-curl}"
  else
    command -v "$ch_bin" >/dev/null 2>&1 || fail "missing clickhouse client: $ch_bin"
    CH=("$ch_bin" "${CH_ARGS[@]}")
  fi

  if [ "$APPLY_SCHEMA" = "1" ]; then
    ch_multiquery_file "$ROOT/config/sentry-clickhouse/schema.sql"
  fi

  ch_multiquery "
DROP TABLE IF EXISTS ${pool_stage};
DROP TABLE IF EXISTS ${swap_stage};
CREATE TABLE ${pool_stage} AS sentry.dex_pool_state ENGINE = MergeTree ORDER BY (network, dex, pool_id, slot_no, tx_id);
CREATE TABLE ${swap_stage} AS sentry.dex_swap ENGINE = MergeTree ORDER BY (network, dex, pool_id, tx_id, slot_no, order_ref);
"

  if [ -s "$pool_file" ]; then
    ch_insert_json_each_row "INSERT INTO ${pool_stage} FORMAT JSONEachRow" "$pool_file"
  fi
  ch_insert_json_each_row "INSERT INTO ${swap_stage} FORMAT JSONEachRow" "$swap_file"

  read -r pool_rows swap_rows leak_rows duplicate_swaps < <(
    ch_query "
SELECT
  (SELECT count() FROM ${pool_stage}),
  (SELECT count() FROM ${swap_stage}),
  (SELECT count() FROM ${swap_stage} WHERE network != '${NETWORK}' OR dex != '${DEX}' OR order_ref = ''),
  (SELECT count()
   FROM
   (
     SELECT network, dex, pool_id, tx_id, slot_no, order_ref
     FROM ${swap_stage}
     GROUP BY network, dex, pool_id, tx_id, slot_no, order_ref
     HAVING count() > 1
   ))
FORMAT TSV"
  )

  [ "$swap_rows" != "0" ] || fail "stage has zero Sundae swap rows"
  [ "$leak_rows" = "0" ] || fail "stage has non-Sundae, wrong-network, or empty-order rows: $leak_rows"
  [ "$duplicate_swaps" = "0" ] || fail "stage has duplicate Sundae swap groups: $duplicate_swaps"

  ch_query "
INSERT INTO sentry.dex_pool_state
  (network, dex, pool_id, asset_a, reserve_a, asset_b, reserve_b, fee_numerator, fee_denominator,
   bid_fee_numerator, bid_fee_denominator, ask_fee_numerator, ask_fee_denominator,
   slot_no, block_no, tx_id)
SELECT s.network, s.dex, s.pool_id, s.asset_a, s.reserve_a, s.asset_b, s.reserve_b,
       s.fee_numerator, s.fee_denominator,
       s.bid_fee_numerator, s.bid_fee_denominator, s.ask_fee_numerator, s.ask_fee_denominator,
       s.slot_no, s.block_no, s.tx_id
FROM ${pool_stage} AS s
LEFT JOIN
(
  SELECT network, dex, pool_id, slot_no, tx_id
  FROM sentry.dex_pool_state
  WHERE network = '${NETWORK}' AND dex = '${DEX}'
) AS c
ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
   AND s.slot_no = c.slot_no AND s.tx_id = c.tx_id
WHERE c.tx_id = '' OR c.tx_id IS NULL
"

  ch_query "
INSERT INTO sentry.dex_swap
  (network, dex, pool_id, pair, asset_in, amount_in, asset_out, amount_out, ada_volume, slot_no,
   block_no, tx_id, order_ref, order_gross_input, order_gross_output, order_min_output,
   order_payout, order_fee_side)
SELECT s.network, s.dex, s.pool_id, s.pair, s.asset_in, s.amount_in, s.asset_out, s.amount_out,
       s.ada_volume, s.slot_no, s.block_no, s.tx_id, s.order_ref, s.order_gross_input,
       s.order_gross_output, s.order_min_output, s.order_payout, s.order_fee_side
FROM ${swap_stage} AS s
LEFT JOIN
(
  SELECT network, dex, pool_id, tx_id, slot_no, order_ref
  FROM sentry.dex_swap
  WHERE network = '${NETWORK}' AND dex = '${DEX}'
) AS c
ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
   AND s.tx_id = c.tx_id AND s.slot_no = c.slot_no AND s.order_ref = c.order_ref
WHERE c.tx_id = '' OR c.tx_id IS NULL
"

  read -r target_missing_pools target_missing_swaps target_duplicate_pools target_duplicate_swaps < <(
    ch_query "
SELECT
  (SELECT count()
   FROM ${pool_stage} AS s
   LEFT JOIN sentry.dex_pool_state AS c
   ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
      AND s.slot_no = c.slot_no AND s.tx_id = c.tx_id
   WHERE c.tx_id = '' OR c.tx_id IS NULL),
  (SELECT count()
   FROM ${swap_stage} AS s
   LEFT JOIN sentry.dex_swap AS c
   ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
      AND s.tx_id = c.tx_id AND s.slot_no = c.slot_no AND s.order_ref = c.order_ref
   WHERE c.tx_id = '' OR c.tx_id IS NULL),
  (SELECT count()
   FROM
   (
     SELECT s.network, s.dex, s.pool_id, s.slot_no, s.tx_id
     FROM ${pool_stage} AS s
     INNER JOIN sentry.dex_pool_state AS c
     ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
        AND s.slot_no = c.slot_no AND s.tx_id = c.tx_id
     GROUP BY s.network, s.dex, s.pool_id, s.slot_no, s.tx_id
     HAVING count() > 1
   )),
  (SELECT count()
   FROM
   (
     SELECT s.network, s.dex, s.pool_id, s.tx_id, s.slot_no, s.order_ref
     FROM ${swap_stage} AS s
     INNER JOIN sentry.dex_swap AS c
     ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
        AND s.tx_id = c.tx_id AND s.slot_no = c.slot_no AND s.order_ref = c.order_ref
     GROUP BY s.network, s.dex, s.pool_id, s.tx_id, s.slot_no, s.order_ref
     HAVING count() > 1
   ))
FORMAT TSV"
  )

  [ "$target_missing_pools" = "0" ] \
    || fail "canonical dex_pool_state missing staged Sundae keys: $target_missing_pools"
  [ "$target_missing_swaps" = "0" ] \
    || fail "canonical dex_swap missing staged Sundae keys: $target_missing_swaps"
  [ "$target_duplicate_pools" = "0" ] \
    || fail "canonical dex_pool_state has duplicate staged Sundae keys: $target_duplicate_pools"
  [ "$target_duplicate_swaps" = "0" ] \
    || fail "canonical dex_swap has duplicate staged Sundae keys: $target_duplicate_swaps"

  echo "OK staged Sundae load complete: pool_stage=$pool_stage swap_stage=$swap_stage pools=$pool_rows swaps=$swap_rows target_missing=0 target_duplicates=0"
}

http_url_with_setting() {
  local setting="$1"
  case "${CLICKHOUSE_HTTP_URL:-}" in
    *\?*) printf '%s&%s' "$CLICKHOUSE_HTTP_URL" "$setting" ;;
    *) printf '%s?%s' "$CLICKHOUSE_HTTP_URL" "$setting" ;;
  esac
}

ch_http_post() {
  local url="$1"
  "${CURL_BIN:-curl}" -fsS --max-time "${CLICKHOUSE_HTTP_TIMEOUT:-600}" --data-binary @- "$url"
}

ch_query() {
  local query="$1"
  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    printf '%s' "$query" | ch_http_post "$CLICKHOUSE_HTTP_URL"
  else
    "${CH[@]}" --query "$query"
  fi
}

ch_multiquery() {
  local query="$1"
  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    printf '%s\n' "$query" | sql_split_stream | ch_http_statement_batch
  else
    "${CH[@]}" --multiquery --query "$query"
  fi
}

ch_multiquery_file() {
  local file="$1"
  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    sql_split_stream < "$file" | ch_http_statement_batch
  else
    "${CH[@]}" --multiquery < "$file"
  fi
}

sql_split_stream() {
  awk '
    {
      stmt = stmt $0 "\n"
      if ($0 ~ /;[[:space:]]*$/) {
        printf "%s\036", stmt
        stmt = ""
      }
    }
    END {
      if (stmt ~ /[^[:space:]]/) {
        printf "%s\036", stmt
      }
    }
  '
}

ch_http_statement_batch() {
  local statement
  while IFS= read -r -d $'\036' statement; do
    if printf '%s' "$statement" | grep -q '[^[:space:]]'; then
      printf '%s' "$statement" | ch_http_post "$CLICKHOUSE_HTTP_URL"
    fi
  done
}

ch_insert_json_each_row() {
  local query="$1"
  local file="$2"
  if [ -n "${CLICKHOUSE_HTTP_URL:-}" ]; then
    {
      printf '%s\n' "$query"
      cat "$file"
    } | ch_http_post "$(http_url_with_setting 'input_format_defaults_for_omitted_fields=1')"
  else
    "${CH[@]}" --input_format_defaults_for_omitted_fields=1 --query "$query" < "$file"
  fi
}

run_export_if_needed
filter_export

if [ "$FILTER_ONLY" = "1" ]; then
  exit 0
fi

load_clickhouse
