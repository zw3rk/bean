#!/usr/bin/env bash
# Safe operator helper for a WingRiders V2 DEX backfill.
#
# This never loads a mixed cntDexExport directory directly. It first filters the export down to
# WINGRIDERS_V2 rows, validates the filtered files, then inserts through staging tables with duplicate
# guards.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEX="WINGRIDERS_V2"

usage() {
  cat >&2 <<'EOF'
usage: scripts/wingriders-v2-backfill-load.sh [options] [-- clickhouse-client args...]

Source selection (ADR-0039 / Track B4, #97): WingRiders V2 pool outputs carry datum hashes, so the
export needs a pre-built context index to resolve them. It reads the live serving node's RocksDB
store by DEFAULT (--rocksdb-index=/srv/bean-index/rocksdb/<net>/current --rocksdb-read-mode=secondary,
block cache capped at 256 MB — no 487 GB LSM, no writer-lock contention). The LSM (--off-heap-index)
stays as the explicit, reversible FALLBACK + byte-identical oracle. Revert to it with one signal:
BEAN_EXPORT_SOURCE=lsm, --source=lsm, or simply passing --off-heap-index=<dir>.

Options:
  --network=<net>              Network to backfill (default: $NETWORK or mainnet)
  --export-dir=<dir>           Existing raw cntDexExport output to filter
  --raw-out-dir=<dir>          Raw export dir when this script runs cntDexExport
  --filtered-dir=<dir>         Filtered WingRiders-only output dir (default: <export-dir>-wingriders-v2)
  --immutabledb=<dir>          ImmutableDB path for running cntDexExport when --export-dir is absent
  --source=<rocksdb|lsm>       Context index source (default: rocksdb; ADR-0039 B4). lsm = fallback.
  --rocksdb-index=<dir>        Live node RocksDB store (default: /srv/bean-index/rocksdb/<net>/current)
  --rocksdb-read-mode=<mode>   secondary (default; no writer-lock contention) | readonly | checkpoint
  --rocksdb-secondary-dir=<d>  Secondary info-log scratch (default: /srv/bean-index/scratch/rocks-secondary-<net>)
  --off-heap-index=<dir>       LSM fallback/oracle index for datum-hash pool outputs;
                               passing it selects the LSM source
  --run-id=<id>                SQL-safe run id (default: UTC timestamp)
  --filter-only                Stop after writing and validating the filtered files
  --apply-schema               Apply config/sentry-clickhouse/schema.sql before staging
  --public-route-evidence=<file>
                              Public evidence transcript from cip26-public-evidence.sh
                              --require-dex=WINGRIDERS_V2. Required for public coverage claims.
  --claim-public-coverage      Fail unless the load and WingRiders public route evidence both pass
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
  OFF_HEAP_INDEX               Optional default for --off-heap-index (selects the LSM source).
  CLICKHOUSE_CLIENT_BIN        Optional clickhouse-client path (default: clickhouse-client).
  CLICKHOUSE_HTTP_URL          Optional ClickHouse HTTP endpoint. When set, curl is used instead of
                               clickhouse-client and clickhouse-client args after -- are rejected.
  CLICKHOUSE_HTTP_TIMEOUT      HTTP request timeout seconds (default: 600).
  CURL_BIN                     Optional curl path for CLICKHOUSE_HTTP_URL mode (default: curl).
  PUBLIC_ROUTE_EVIDENCE_FILE   Optional default for --public-route-evidence.

When this script runs cntDexExport, it uses --dex-only --dex=WINGRIDERS_V2 with a pre-built context
index (RocksDB by default, LSM fallback) because live WingRiders pool outputs carry datum hashes. The
filtered export must contain at least one pool-state row and one swap row. Public coverage is only
marked ready when the guarded ClickHouse load succeeds, Worker/static deployment evidence exists, and
--public-route-evidence proves WINGRIDERS_V2 in public_row_dexes plus filtered WingRiders route rows,
required DEX/CNT label evidence, and dashboard evidence.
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
PUBLIC_ROUTE_EVIDENCE_FILE="${PUBLIC_ROUTE_EVIDENCE_FILE:-}"
FILTER_ONLY=0
APPLY_SCHEMA=0
CLAIM_PUBLIC_COVERAGE=0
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
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --filter-only) FILTER_ONLY=1 ;;
    --apply-schema) APPLY_SCHEMA=1 ;;
    --public-route-evidence=*) PUBLIC_ROUTE_EVIDENCE_FILE="${1#--public-route-evidence=}" ;;
    --claim-public-coverage) CLAIM_PUBLIC_COVERAGE=1 ;;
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
    RAW_OUT_DIR="sentry-dex-${NETWORK}-wingriders-v2-raw-${RUN_ID}"
  fi
  EXPORT_DIR="$RAW_OUT_DIR"
fi
if [ -z "$FILTERED_DIR" ]; then
  FILTERED_DIR="${EXPORT_DIR%/}-wingriders-v2"
fi
if [ "$CLAIM_PUBLIC_COVERAGE" = "1" ] && [ -z "$PUBLIC_ROUTE_EVIDENCE_FILE" ]; then
  fail "missing --public-route-evidence for --claim-public-coverage"
fi
if [ -n "$PUBLIC_ROUTE_EVIDENCE_FILE" ] && [ "$FILTER_ONLY" = "1" ]; then
  fail "--public-route-evidence requires a ClickHouse load; remove --filter-only"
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
filter_only=$FILTER_ONLY
apply_schema=$APPLY_SCHEMA
public_route_evidence_file=$PUBLIC_ROUTE_EVIDENCE_FILE
claim_public_coverage=$CLAIM_PUBLIC_COVERAGE
bean_index_bin=${BEAN_INDEX_BIN:-}
clickhouse_client_bin=${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}
clickhouse_http_url=${CLICKHOUSE_HTTP_URL:-}
clickhouse_args=${CH_ARGS[*]:-}
public_row_dexes_required=$DEX
required_public_evidence=scripts/dex-cnt-operational-evidence.sh --require-dex=$DEX
required_label_evidence=dex-pair-label-audit,cnt-label-audit
EOF
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
  exit 0
fi

run_export_if_needed() {
  local -a export_args
  if [ -f "$EXPORT_DIR/dex_swap.jsonl" ] || [ -f "$EXPORT_DIR/dex_pool_state.jsonl" ]; then
    return
  fi
  [ -n "$IMMUTABLEDB" ] || fail "missing --immutabledb for raw export"
  [ -d "$IMMUTABLEDB" ] || fail "missing ImmutableDB dir: $IMMUTABLEDB"

  export_args=(
    "--network=$NETWORK"
    "--dex-only"
    "--dex=$DEX"
    "--immutabledb=$IMMUTABLEDB"
    "--out-dir=$EXPORT_DIR"
  )
  if [ "$EXPORT_SOURCE" = "rocksdb" ]; then
    # RocksDB primary (ADR-0039 B4, #97): resolve datum-hash pool outputs from the live node's store
    # as a secondary follower — no writer-lock contention. Cap the block cache so the export never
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

filter_dex_file() {
  local in="$1"
  local out="$2"
  [ -f "$in" ] || fail "missing raw export file: $in"
  jq -c --arg dex "$DEX" 'select(.dex == $dex)' "$in" > "$out"
}

validate_filtered_files() {
  local pool_file="$FILTERED_DIR/dex_pool_state.jsonl"
  local swap_file="$FILTERED_DIR/dex_swap.jsonl"
  local pool_rows swap_rows pool_leaks swap_leaks wrong_network_rows duplicate_pools duplicate_swaps orphan_swaps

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
  orphan_swaps="$(
    jq -n --slurpfile pools "$pool_file" --slurpfile swaps "$swap_file" '
      def match_key: [.network, .dex, .pool_id, (.slot_no | tostring), .tx_id] | @tsv;
      ($pools | map(match_key) | INDEX(.)) as $pool_keys
      | ($swaps | map(match_key) | map(select($pool_keys[.] == null)) | length)
    '
  )"

  [ "$pool_rows" != "0" ] || fail "filtered export has zero WingRiders pool rows"
  [ "$swap_rows" != "0" ] || fail "filtered export has zero WingRiders swap rows"
  [ "$pool_leaks" = "0" ] || fail "filtered pool file contains non-$DEX rows"
  [ "$swap_leaks" = "0" ] || fail "filtered swap file contains non-$DEX rows"
  [ "$wrong_network_rows" = "0" ] || fail "filtered files contain rows outside network=$NETWORK: $wrong_network_rows"
  [ "$duplicate_pools" = "0" ] || fail "filtered WingRiders duplicate pool keys detected: $duplicate_pools"
  [ "$duplicate_swaps" = "0" ] || fail "filtered WingRiders duplicate swap keys detected: $duplicate_swaps"
  [ "$orphan_swaps" = "0" ] || fail "filtered WingRiders dex_swap rows missing matching dex_pool_state rows: $orphan_swaps"

  cat >"$FILTERED_DIR/wingriders-v2-backfill.properties" <<EOF
network=$NETWORK
run_id=$RUN_ID
dex=$DEX
raw_export_dir=$EXPORT_DIR
filtered_dir=$FILTERED_DIR
filtered_pool_rows=$pool_rows
filtered_swap_rows=$swap_rows
public_row_dexes_required=$DEX
required_public_evidence=scripts/dex-cnt-operational-evidence.sh --require-dex=$DEX
required_label_evidence=dex-pair-label-audit,cnt-label-audit
EOF

  echo "OK filtered WingRiders rows: pools=$pool_rows swaps=$swap_rows filtered_dir=$FILTERED_DIR"
}

filter_export() {
  local tmp_left raw_pool_wingriders raw_swap_wingriders raw_pool_other raw_swap_other
  command -v jq >/dev/null 2>&1 || fail "missing jq"
  [ -d "$EXPORT_DIR" ] || fail "missing export dir: $EXPORT_DIR"
  [ "$EXPORT_DIR" != "$FILTERED_DIR" ] || fail "filtered dir must differ from export dir"
  tmp_left="$(find "$EXPORT_DIR" -type f -name '*.tmp' -print -quit)"
  [ -z "$tmp_left" ] || fail "partial tmp export left behind: $tmp_left"
  rm -rf "$FILTERED_DIR"
  mkdir -p "$FILTERED_DIR"
  filter_dex_file "$EXPORT_DIR/dex_pool_state.jsonl" "$FILTERED_DIR/dex_pool_state.jsonl"
  filter_dex_file "$EXPORT_DIR/dex_swap.jsonl" "$FILTERED_DIR/dex_swap.jsonl"
  validate_filtered_files

  raw_pool_wingriders="$(count_dex_rows "$EXPORT_DIR/dex_pool_state.jsonl" "$DEX")"
  raw_swap_wingriders="$(count_dex_rows "$EXPORT_DIR/dex_swap.jsonl" "$DEX")"
  raw_pool_other="$(count_non_dex_rows "$EXPORT_DIR/dex_pool_state.jsonl" "$DEX")"
  raw_swap_other="$(count_non_dex_rows "$EXPORT_DIR/dex_swap.jsonl" "$DEX")"
  cat >>"$FILTERED_DIR/wingriders-v2-backfill.properties" <<EOF
raw_pool_wingriders_rows=$raw_pool_wingriders
raw_swap_wingriders_rows=$raw_swap_wingriders
raw_pool_other_dex_rows=$raw_pool_other
raw_swap_other_dex_rows=$raw_swap_other
EOF
}

load_clickhouse() {
  local ch_bin="${CLICKHOUSE_CLIENT_BIN:-clickhouse-client}"
  local pool_file="$FILTERED_DIR/dex_pool_state.jsonl"
  local swap_file="$FILTERED_DIR/dex_swap.jsonl"
  local pool_stage="sentry.dex_pool_state_wingriders_v2_${RUN_ID}"
  local swap_stage="sentry.dex_swap_wingriders_v2_${RUN_ID}"
  local pool_rows swap_rows leak_rows duplicate_pools duplicate_swaps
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

  ch_insert_json_each_row "INSERT INTO ${pool_stage} FORMAT JSONEachRow" "$pool_file"
  ch_insert_json_each_row "INSERT INTO ${swap_stage} FORMAT JSONEachRow" "$swap_file"

  read -r pool_rows swap_rows leak_rows duplicate_pools duplicate_swaps < <(
    ch_query "
SELECT
  (SELECT count() FROM ${pool_stage}),
  (SELECT count() FROM ${swap_stage}),
  (SELECT
     (SELECT count() FROM ${pool_stage} WHERE network != '${NETWORK}' OR dex != '${DEX}')
     +
     (SELECT count() FROM ${swap_stage} WHERE network != '${NETWORK}' OR dex != '${DEX}')),
  (SELECT count()
   FROM
   (
     SELECT network, dex, pool_id, slot_no, tx_id
     FROM ${pool_stage}
     GROUP BY network, dex, pool_id, slot_no, tx_id
     HAVING count() > 1
   )),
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

  [ "$pool_rows" != "0" ] || fail "stage has zero WingRiders pool rows"
  [ "$swap_rows" != "0" ] || fail "stage has zero WingRiders swap rows"
  [ "$leak_rows" = "0" ] || fail "stage has non-WingRiders or wrong-network rows: $leak_rows"
  [ "$duplicate_pools" = "0" ] || fail "stage has duplicate WingRiders pool groups: $duplicate_pools"
  [ "$duplicate_swaps" = "0" ] || fail "stage has duplicate WingRiders swap groups: $duplicate_swaps"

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
INNER JOIN
(
  SELECT network, dex, pool_id, max(slot_no) AS slot_no
  FROM ${pool_stage}
  GROUP BY network, dex, pool_id
) AS latest
ON s.network = latest.network AND s.dex = latest.dex AND s.pool_id = latest.pool_id
   AND s.slot_no = latest.slot_no
LEFT JOIN
(
  SELECT network, dex, pool_id, slot_no
  FROM sentry.dex_pool_state FINAL
  WHERE network = '${NETWORK}' AND dex = '${DEX}'
) AS c
ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
WHERE c.pool_id = '' OR c.pool_id IS NULL OR c.slot_no < s.slot_no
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
   FROM
   (
     SELECT s.network, s.dex, s.pool_id, max(s.slot_no) AS slot_no
     FROM ${pool_stage} AS s
     GROUP BY s.network, s.dex, s.pool_id
   ) AS latest
   LEFT JOIN
   (
     SELECT network, dex, pool_id, slot_no
     FROM sentry.dex_pool_state FINAL
     WHERE network = '${NETWORK}' AND dex = '${DEX}'
   ) AS c
   ON latest.network = c.network AND latest.dex = c.dex AND latest.pool_id = c.pool_id
      AND latest.slot_no = c.slot_no
   WHERE c.pool_id = ''),
  (SELECT count()
   FROM ${swap_stage} AS s
   LEFT JOIN sentry.dex_swap AS c
   ON s.network = c.network AND s.dex = c.dex AND s.pool_id = c.pool_id
      AND s.tx_id = c.tx_id AND s.slot_no = c.slot_no AND s.order_ref = c.order_ref
   WHERE c.tx_id = '' OR c.tx_id IS NULL),
  (SELECT count()
   FROM
   (
     SELECT network, dex, pool_id
     FROM sentry.dex_pool_state FINAL
     WHERE network = '${NETWORK}' AND dex = '${DEX}'
     GROUP BY network, dex, pool_id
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
    || fail "canonical dex_pool_state FINAL missing latest staged WingRiders pools: $target_missing_pools"
  [ "$target_missing_swaps" = "0" ] \
    || fail "canonical dex_swap missing staged WingRiders keys: $target_missing_swaps"
  [ "$target_duplicate_pools" = "0" ] \
    || fail "canonical dex_pool_state FINAL has duplicate WingRiders pools: $target_duplicate_pools"
  [ "$target_duplicate_swaps" = "0" ] \
    || fail "canonical dex_swap has duplicate staged WingRiders keys: $target_duplicate_swaps"

  echo "OK staged WingRiders load complete: pool_stage=$pool_stage swap_stage=$swap_stage pools=$pool_rows swaps=$swap_rows target_missing=0 target_duplicates=0"
}

coverage_csv_contains() {
  local csv="$1"
  local value="$2"
  csv="$(printf '%s' "$csv" | tr -d '[:space:]')"
  case ",$csv," in
    *",$value,"*) return 0 ;;
    *) return 1 ;;
  esac
}

evidence_count() {
  local key="$1"
  local line="$2"
  local value
  value="$(printf '%s\n' "$line" | sed -nE "s/.*(^|[[:space:]])${key}=([0-9]+)([[:space:]]|$).*/\2/p")"
  case "$value" in
    ""|*[!0-9]*) fail "public route evidence is missing numeric ${key}= count for $DEX" ;;
    0) fail "public route evidence ${key}=0 for $DEX" ;;
  esac
  printf '%s' "$value"
}

append_public_coverage_blocked() {
  local blocker="$1"
  local clickhouse_loaded="$2"
  cat >>"$FILTERED_DIR/wingriders-v2-backfill.properties" <<EOF
clickhouse_load_verified=$clickhouse_loaded
public_coverage_ready=false
public_coverage_blocker=$blocker
EOF
}

validate_public_route_evidence() {
  local file="$PUBLIC_ROUTE_EVIDENCE_FILE"
  local network_line coverage_line route_line evidence_network implemented_dexes public_row_dexes
  local pools pairs volume

  [ -f "$file" ] || fail "missing public route evidence file: $file"
  [ -s "$file" ] || fail "empty public route evidence file: $file"

  network_line="$(grep -F 'public CNT evidence:' "$file" | tail -n 1 || true)"
  [ -n "$network_line" ] || fail "public route evidence is missing public CNT evidence network line"
  evidence_network="$(printf '%s\n' "$network_line" | sed -nE 's/.*network=([a-z0-9_-]+).*/\1/p')"
  [ "$evidence_network" = "$NETWORK" ] \
    || fail "public route evidence network=$evidence_network does not match network=$NETWORK"

  coverage_line="$(grep -F 'public DEX coverage:' "$file" | tail -n 1 || true)"
  [ -n "$coverage_line" ] || fail "public route evidence is missing DEX coverage line"
  implemented_dexes="$(printf '%s\n' "$coverage_line" | sed -nE 's/.*implemented_dexes=([^[:space:]]+) public_row_dexes=.*/\1/p')"
  public_row_dexes="$(printf '%s\n' "$coverage_line" | sed -nE 's/.*public_row_dexes=([^[:space:]]+).*/\1/p')"
  [ -n "$implemented_dexes" ] || fail "public route evidence is missing implemented_dexes coverage proof"
  [ -n "$public_row_dexes" ] || fail "public route evidence is missing public_row_dexes coverage proof"
  coverage_csv_contains "$implemented_dexes" "$DEX" \
    || fail "public route evidence does not list $DEX in implemented_dexes"
  coverage_csv_contains "$public_row_dexes" "$DEX" \
    || fail "public route evidence does not list $DEX in public_row_dexes"

  route_line="$(grep -F "public required DEX evidence: dex=$DEX " "$file" | tail -n 1 || true)"
  [ -n "$route_line" ] || fail "public route evidence is missing filtered $DEX route proof"
  pools="$(evidence_count pools "$route_line")"
  pairs="$(evidence_count pairs "$route_line")"
  volume="$(evidence_count volume "$route_line")"

  cat >>"$FILTERED_DIR/wingriders-v2-backfill.properties" <<EOF
clickhouse_load_verified=true
public_coverage_ready=true
public_route_evidence_file=$file
public_evidence_network=$evidence_network
public_evidence_implemented_dexes=$implemented_dexes
public_evidence_public_row_dexes=$public_row_dexes
public_evidence_filtered_pools=$pools
public_evidence_filtered_pairs=$pairs
public_evidence_filtered_volume=$volume
EOF

  echo "OK WingRiders public coverage evidence: file=$file pools=$pools pairs=$pairs volume=$volume"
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

command -v jq >/dev/null 2>&1 || fail "missing jq"
run_export_if_needed
filter_export

if [ "$FILTER_ONLY" = "1" ]; then
  append_public_coverage_blocked "clickhouse_load_not_run" "false"
  exit 0
fi

load_clickhouse
if [ -n "$PUBLIC_ROUTE_EVIDENCE_FILE" ]; then
  validate_public_route_evidence
else
  append_public_coverage_blocked "missing_public_route_evidence" "true"
  echo "WingRiders public coverage not claimed: missing --public-route-evidence"
fi
