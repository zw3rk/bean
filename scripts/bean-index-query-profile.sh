#!/usr/bin/env bash
#
# Sequential read/query profiler for bean-index backends.
#
# Output is tidy TSV so R can load it directly with readr::read_tsv().
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

ts_utc() { date -u +"%Y%m%dT%H%M%SZ"; }
log() { printf '[bean-index-query-profile] %s\n' "$*" >&2; }
die() { printf '[bean-index-query-profile] ERROR: %s\n' "$*" >&2; exit 1; }

NETWORK="${NETWORK:-preview}"
RUN_ID="${RUN_ID:-$(ts_utc)}"
REPORT_ROOT="${REPORT_ROOT:-$ROOT/lode/reports/bean-index-query-profile}"
OUT_DIR="${OUT_DIR:-$REPORT_ROOT/$RUN_ID}"
IMMUTABLEDB="${IMMUTABLEDB:-/srv/bean-index/fg/$NETWORK-fg.db}"
LSM_DIR="${LSM_DIR:-/srv/bean-index/lsm/$NETWORK/current}"
ROCKSDB_DIR="${ROCKSDB_DIR:-/srv/bean-index/rocksdb/$NETWORK/20260629T125424Z}"
BEAN_INDEX_BIN="${BEAN_INDEX_BIN:-$ROOT/bean-index/build/install/bean-index/bin/bean-index}"
BIND_HOST="${BIND_HOST:-127.0.0.1}"
TARGET_HOST="${TARGET_HOST:-127.0.0.1}"
JAVA_OPTS="${JAVA_OPTS:-}"
BEAN_JAVA_OPTS="${BEAN_JAVA_OPTS:-}"
LD_LIBRARY_PATH_VALUE="${LD_LIBRARY_PATH:-}"

SAMPLES="${SAMPLES:-10}"
WARMUP_SAMPLES="${WARMUP_SAMPLES:-2}"
SLOW_MS="${SLOW_MS:-10}"
CURL_CONNECT_TIMEOUT="${CURL_CONNECT_TIMEOUT:-2}"
CURL_TIMEOUT="${CURL_TIMEOUT:-10}"
DISCOVERY_CURL_TIMEOUT="${DISCOVERY_CURL_TIMEOUT:-60}"
HEALTH_TIMEOUT_SECONDS="${HEALTH_TIMEOUT_SECONDS:-300}"
SUMMARIZE_ONLY="${SUMMARIZE_ONLY:-0}"
ROUTE_INCLUDE_REGEX="${ROUTE_INCLUDE_REGEX:-}"
ROUTE_EXCLUDE_REGEX="${ROUTE_EXCLUDE_REGEX:-}"
CATEGORY_INCLUDE_REGEX="${CATEGORY_INCLUDE_REGEX:-}"
CATEGORY_EXCLUDE_REGEX="${CATEGORY_EXCLUDE_REGEX:-}"

LSM_KUPO_PORT="${LSM_KUPO_PORT:-1642}"
LSM_OGMIOS_PORT="${LSM_OGMIOS_PORT:-1637}"
LSM_OGMIOS_WS_PORT="${LSM_OGMIOS_WS_PORT:-1638}"
LSM_UTXORPC_PORT="${LSM_UTXORPC_PORT:-50161}"
LSM_RICH_PORT="${LSM_RICH_PORT:-1643}"
LSM_CARDANOSCAN_PORT="${LSM_CARDANOSCAN_PORT:-1644}"

ROCKSDB_KUPO_PORT="${ROCKSDB_KUPO_PORT:-1842}"
ROCKSDB_OGMIOS_PORT="${ROCKSDB_OGMIOS_PORT:-1837}"
ROCKSDB_OGMIOS_WS_PORT="${ROCKSDB_OGMIOS_WS_PORT:-1838}"
ROCKSDB_UTXORPC_PORT="${ROCKSDB_UTXORPC_PORT:-50181}"
ROCKSDB_RICH_PORT="${ROCKSDB_RICH_PORT:-1843}"
ROCKSDB_CARDANOSCAN_PORT="${ROCKSDB_CARDANOSCAN_PORT:-1844}"

mkdir -p "$OUT_DIR/runtime" "$OUT_DIR/discovery"

need_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "missing command: $1"
}

need_cmd curl
need_cmd awk

case "$HEALTH_TIMEOUT_SECONDS" in
  ''|*[!0-9]*) die "HEALTH_TIMEOUT_SECONDS must be a positive integer: $HEALTH_TIMEOUT_SECONDS" ;;
  0) die "HEALTH_TIMEOUT_SECONDS must be a positive integer: $HEALTH_TIMEOUT_SECONDS" ;;
esac

if [ "$SUMMARIZE_ONLY" != "1" ]; then
  need_cmd jq
  need_cmd sed
  need_cmd base64
  need_cmd xxd

  [ -x "$BEAN_INDEX_BIN" ] || die "missing bean-index binary: $BEAN_INDEX_BIN"
  [ -d "$IMMUTABLEDB" ] || die "missing ImmutableDB: $IMMUTABLEDB"
  [ -d "$LSM_DIR" ] || die "missing LSM dir: $LSM_DIR"
  [ -d "$ROCKSDB_DIR" ] || die "missing RocksDB dir: $ROCKSDB_DIR"
fi

urlencode() {
  jq -nr --arg v "$1" '$v|@uri'
}

hex_to_b64() {
  if base64 --help 2>/dev/null | grep -q -- '-w'; then
    printf '%s' "$1" | xxd -r -p | base64 -w0
  else
    printf '%s' "$1" | xxd -r -p | base64 | tr -d '\n'
  fi
}

backend_ports() {
  case "$1" in
    lsm)
      KUPO_PORT="$LSM_KUPO_PORT"
      OGMIOS_PORT="$LSM_OGMIOS_PORT"
      OGMIOS_WS_PORT="$LSM_OGMIOS_WS_PORT"
      UTXORPC_PORT="$LSM_UTXORPC_PORT"
      RICH_PORT="$LSM_RICH_PORT"
      CARDANOSCAN_PORT="$LSM_CARDANOSCAN_PORT"
      ;;
    rocksdb)
      KUPO_PORT="$ROCKSDB_KUPO_PORT"
      OGMIOS_PORT="$ROCKSDB_OGMIOS_PORT"
      OGMIOS_WS_PORT="$ROCKSDB_OGMIOS_WS_PORT"
      UTXORPC_PORT="$ROCKSDB_UTXORPC_PORT"
      RICH_PORT="$ROCKSDB_RICH_PORT"
      CARDANOSCAN_PORT="$ROCKSDB_CARDANOSCAN_PORT"
      ;;
    *) die "unknown backend: $1" ;;
  esac
}

start_backend() {
  local backend="$1" runtime_dir log_file pid_file
  runtime_dir="$OUT_DIR/runtime/$backend"
  mkdir -p "$runtime_dir"
  log_file="$runtime_dir/$backend.log"
  pid_file="$runtime_dir/$backend.pid"
  backend_ports "$backend"
  local args=(
    "--backend=$backend"
    "--network=$NETWORK"
    "--bind-host=$BIND_HOST"
    "--kupo-port=$KUPO_PORT"
    "--ogmios-port=$OGMIOS_PORT"
    "--ogmios-ws-port=$OGMIOS_WS_PORT"
    "--utxorpc-port=$UTXORPC_PORT"
    "--rich-port=$RICH_PORT"
    "--cardanoscan-port=$CARDANOSCAN_PORT"
    "--immutabledb=$IMMUTABLEDB"
  )
  if [ "$backend" = "lsm" ]; then
    args+=("--lsm-dir=$LSM_DIR")
  else
    args+=("--rocksdb-dir=$ROCKSDB_DIR")
  fi
  {
    printf 'backend=%s\n' "$backend"
    printf 'command='
    printf '%q ' "$BEAN_INDEX_BIN" "${args[@]}"
    printf '\n'
  } >"$runtime_dir/$backend.command"
  log "starting $backend"
  nohup env "JAVA_OPTS=$JAVA_OPTS" "BEAN_JAVA_OPTS=$BEAN_JAVA_OPTS" \
    "LD_LIBRARY_PATH=$LD_LIBRARY_PATH_VALUE" "$BEAN_INDEX_BIN" "${args[@]}" \
    >"$log_file" 2>&1 < /dev/null &
  printf '%s\n' "$!" >"$pid_file"
}

stop_backend() {
  local backend="$1" pid_file pid
  pid_file="$OUT_DIR/runtime/$backend/$backend.pid"
  [ -f "$pid_file" ] || return 0
  pid="$(cat "$pid_file")"
  if kill -0 "$pid" >/dev/null 2>&1; then
    kill "$pid" >/dev/null 2>&1 || true
    for _ in $(seq 1 30); do
      kill -0 "$pid" >/dev/null 2>&1 || break
      sleep 1
    done
    kill -0 "$pid" >/dev/null 2>&1 && kill -9 "$pid" >/dev/null 2>&1 || true
  fi
}

cleanup() {
  stop_backend lsm
  stop_backend rocksdb
}
trap cleanup EXIT

wait_health() {
  local backend="$1" deadline status
  backend_ports "$backend"
  deadline=$((SECONDS + HEALTH_TIMEOUT_SECONDS))
  while [ "$SECONDS" -lt "$deadline" ]; do
    status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time 3 \
      -o /dev/null -w '%{http_code}' "http://$TARGET_HOST:$KUPO_PORT/health" 2>/dev/null || true)"
    if [ "$status" = "200" ]; then
      log "$backend health ready"
      return 0
    fi
    sleep 2
  done
  die "$backend did not reach health"
}

curl_json() {
  local method="$1" url="$2" body="${3:-}" out="$4"
  if [ "$method" = "POST" ]; then
    curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$DISCOVERY_CURL_TIMEOUT" \
      -H 'Content-Type: application/json' -d "$body" "$url" >"$out"
  else
    curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$DISCOVERY_CURL_TIMEOUT" "$url" >"$out"
  fi
}

discover_samples() {
  local base="http://$TARGET_HOST:$ROCKSDB_RICH_PORT" kupo="http://$TARGET_HOST:$ROCKSDB_KUPO_PORT"
  local tokens="$OUT_DIR/discovery/tokens-newest.json" matches="$OUT_DIR/discovery/matches-asset.json"
  local lsm_rich="http://$TARGET_HOST:$LSM_RICH_PORT"
  local dex_pools="$OUT_DIR/discovery/dex-pools.json" dex_volume="$OUT_DIR/discovery/dex-volume.json"
  local candidates="$OUT_DIR/discovery/token-candidates.tsv" policy asset asset_path
  log "discovering representative sample values"
  curl_json GET "$base/cnt/tokens?ranking=NEWEST&limit=50" "" "$tokens" || true
  if ! jq -e 'type == "array" and length > 0' "$tokens" >/dev/null 2>&1; then
    curl_json GET "$lsm_rich/cnt/tokens?ranking=NEWEST&limit=50" "" "$tokens" || true
  fi
  if ! jq -e 'type == "array" and length > 0' "$tokens" >/dev/null 2>&1; then
    curl_json GET "$base/cnt/tokens?limit=50" "" "$tokens" || true
  fi
  if ! jq -e 'type == "array" and length > 0' "$tokens" >/dev/null 2>&1; then
    curl_json GET "$lsm_rich/cnt/tokens?limit=50" "" "$tokens" || true
  fi
  jq -r '.[]? | [.policy_id, .asset_name] | @tsv' "$tokens" >"$candidates"
  : >"$matches"
  while IFS=$'\t' read -r policy asset; do
    [ -n "${policy:-}" ] || continue
    asset_path="$policy.${asset:-}"
    if curl_json GET "$kupo/matches/$asset_path?unspent" "" "$matches" \
      && jq -e 'type == "array" and length > 0' "$matches" >/dev/null 2>&1; then
      break
    fi
  done <"$candidates"

  if ! jq -e 'type == "array" and length > 0' "$matches" >/dev/null 2>&1; then
    die "could not discover a representative asset match"
  fi

  SAMPLE_POLICY="$policy"
  SAMPLE_ASSET="${asset:-}"
  SAMPLE_ASSET_PATH="$asset_path"
  SAMPLE_TXID="$(jq -r '.[0].transaction_id' "$matches")"
  SAMPLE_OUTPUT_INDEX="$(jq -r '.[0].output_index' "$matches")"
  SAMPLE_OUTPUT_REF="$SAMPLE_OUTPUT_INDEX@$SAMPLE_TXID"
  SAMPLE_ADDRESS="$(jq -r '.[0].address' "$matches")"
  SAMPLE_SLOT="$(jq -r '.[0].created_at.slot_no' "$matches")"
  SAMPLE_DATUM_HASH="$(jq -r '.[0].datum_hash // empty' "$matches")"
  SAMPLE_SCRIPT_HASH="$(jq -r '.[0].script_hash // empty' "$matches")"
  SAMPLE_TXID_B64="$(hex_to_b64 "$SAMPLE_TXID")"
  SAMPLE_POLICY_B64="$(hex_to_b64 "$SAMPLE_POLICY")"
  SAMPLE_ASSET_B64="$([ -n "$SAMPLE_ASSET" ] && hex_to_b64 "$SAMPLE_ASSET" || true)"
  SAMPLE_DEX_POOL_ID=""
  SAMPLE_DEX_PAIR=""
  curl_json GET "$lsm_rich/dex/pools" "" "$dex_pools" || true
  if jq -e 'type == "array" and length > 0' "$dex_pools" >/dev/null 2>&1; then
    SAMPLE_DEX_POOL_ID="$(jq -r '.[0].pool_id // empty' "$dex_pools")"
  fi
  curl_json GET "$lsm_rich/dex/volume" "" "$dex_volume" || true
  if jq -e 'type == "array" and length > 0' "$dex_volume" >/dev/null 2>&1; then
    SAMPLE_DEX_PAIR="$(jq -r '.[0].pair // empty' "$dex_volume")"
  fi

  {
    printf 'sample_policy=%s\n' "$SAMPLE_POLICY"
    printf 'sample_asset=%s\n' "$SAMPLE_ASSET"
    printf 'sample_asset_path=%s\n' "$SAMPLE_ASSET_PATH"
    printf 'sample_txid=%s\n' "$SAMPLE_TXID"
    printf 'sample_output_index=%s\n' "$SAMPLE_OUTPUT_INDEX"
    printf 'sample_output_ref=%s\n' "$SAMPLE_OUTPUT_REF"
    printf 'sample_address=%s\n' "$SAMPLE_ADDRESS"
    printf 'sample_slot=%s\n' "$SAMPLE_SLOT"
    printf 'sample_datum_hash=%s\n' "$SAMPLE_DATUM_HASH"
    printf 'sample_script_hash=%s\n' "$SAMPLE_SCRIPT_HASH"
    printf 'sample_dex_pool_id=%s\n' "$SAMPLE_DEX_POOL_ID"
    printf 'sample_dex_pair=%s\n' "$SAMPLE_DEX_PAIR"
  } >"$OUT_DIR/discovery/samples.properties"
}

add_route() {
  local route_id="$1" category="$2" surface="$3" method="$4" path="$5" body="${6:-}"
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$route_id" "$category" "$surface" "$method" "$path" "$body" >>"$OUT_DIR/query-catalog.tsv"
}

write_catalog() {
  : >"$OUT_DIR/query-catalog.tsv"
  printf 'route_id\tcategory\tsurface\tmethod\tpath\tbody\n' >"$OUT_DIR/query-catalog.tsv"
  local zero_tx="0000000000000000000000000000000000000000000000000000000000000000"
  local zero_policy="00000000000000000000000000000000000000000000000000000000"
  local sample_asset_json recent_after recent_before
  sample_asset_json="$(jq -nc --arg p "$SAMPLE_POLICY_B64" --arg n "$SAMPLE_ASSET_B64" \
    '{predicate:{asset:{policyId:$p,name:$n}}}')"
  recent_after=$((SAMPLE_SLOT > 1000 ? SAMPLE_SLOT - 1000 : 0))
  recent_before=$((SAMPLE_SLOT + 1))

  add_route kupo_health fast kupo GET /health
  add_route kupo_checkpoints fast kupo GET /checkpoints
  add_route kupo_patterns fast kupo GET /patterns
  add_route kupo_metrics suspect kupo GET /metrics
  add_route kupo_match_output_existing point_lookup kupo GET "/matches/$SAMPLE_OUTPUT_REF"
  add_route kupo_match_output_missing point_lookup kupo GET "/matches/0@$zero_tx"
  add_route kupo_match_asset_existing secondary_lookup kupo GET "/matches/$SAMPLE_ASSET_PATH"
  add_route kupo_match_asset_unspent secondary_lookup kupo GET "/matches/$SAMPLE_ASSET_PATH?unspent"
  add_route kupo_match_asset_spent secondary_lookup kupo GET "/matches/$SAMPLE_ASSET_PATH?spent"
  add_route kupo_match_asset_recent secondary_lookup kupo GET "/matches/$SAMPLE_ASSET_PATH?created_after=$recent_after"
  add_route kupo_match_asset_recent_desc secondary_lookup kupo GET "/matches/$SAMPLE_ASSET_PATH?created_after=$recent_after&order=most_recent_first"
  add_route kupo_match_policy_unspent secondary_lookup kupo GET "/matches/$SAMPLE_POLICY.*?unspent"
  add_route kupo_match_policy_spent secondary_lookup kupo GET "/matches/$SAMPLE_POLICY.*?spent"
  add_route kupo_match_policy_recent secondary_lookup kupo GET "/matches/$SAMPLE_POLICY.*?created_after=$recent_after"
  add_route kupo_match_address_unspent secondary_lookup kupo GET "/matches/$(urlencode "$SAMPLE_ADDRESS")?unspent"
  add_route kupo_match_address_spent secondary_lookup kupo GET "/matches/$(urlencode "$SAMPLE_ADDRESS")?spent"
  add_route kupo_match_address_recent secondary_lookup kupo GET "/matches/$(urlencode "$SAMPLE_ADDRESS")?created_after=$recent_after"
  add_route kupo_match_any_recent bounded_scan kupo GET "/matches/*?created_after=$recent_after"
  add_route kupo_match_any_recent_desc bounded_scan kupo GET "/matches/*?created_after=$recent_after&order=most_recent_first"
  add_route kupo_match_any_single_slot bounded_scan kupo GET "/matches/*?created_after=$recent_after&created_before=$recent_before"
  add_route kupo_match_any_empty_filter suspect kupo GET "/matches/*?created_before=1"
  add_route kupo_metadata_sample point_lookup kupo GET "/metadata/$SAMPLE_SLOT"
  add_route kupo_datum_missing point_lookup kupo GET "/datums/$zero_tx"
  [ -n "$SAMPLE_DATUM_HASH" ] && add_route kupo_datum_existing point_lookup kupo GET "/datums/$SAMPLE_DATUM_HASH"
  [ -n "$SAMPLE_SCRIPT_HASH" ] && add_route kupo_script_existing point_lookup kupo GET "/scripts/$SAMPLE_SCRIPT_HASH"
  add_route kupo_script_missing point_lookup kupo GET "/scripts/$zero_tx"

  add_route ogmios_health fast ogmios GET /health
  add_route ogmios_tip fast ogmios POST / '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"query-profile"}'

  add_route utxorpc_readtip fast utxorpc POST /utxorpc.v1alpha.sync.SyncService/ReadTip '{}'
  add_route utxorpc_readutxos_existing point_lookup utxorpc POST /utxorpc.v1alpha.query.QueryService/ReadUtxos \
    "$(jq -nc --arg h "$SAMPLE_TXID_B64" --argjson ix "$SAMPLE_OUTPUT_INDEX" '{keys:[{hash:$h,index:$ix}]}')"
  add_route utxorpc_readutxos_missing point_lookup utxorpc POST /utxorpc.v1alpha.query.QueryService/ReadUtxos \
    "$(jq -nc --arg h "$(hex_to_b64 "$zero_tx")" '{keys:[{hash:$h,index:0}]}')"
  add_route utxorpc_search_asset secondary_lookup utxorpc POST /utxorpc.v1alpha.query.QueryService/SearchUtxos "$sample_asset_json"
  add_route utxorpc_search_policy secondary_lookup utxorpc POST /utxorpc.v1alpha.query.QueryService/SearchUtxos \
    "$(jq -nc --arg p "$SAMPLE_POLICY_B64" '{predicate:{policyId:$p}}')"
  [ -n "$SAMPLE_DATUM_HASH" ] && add_route utxorpc_readdata_existing point_lookup utxorpc POST /utxorpc.v1alpha.query.QueryService/ReadData \
    "$(jq -nc --arg h "$(hex_to_b64 "$SAMPLE_DATUM_HASH")" '{keys:[$h]}')"

  add_route rich_tokens_limit0 suspect rich GET /cnt/tokens?limit=0
  add_route rich_tokens_top_supply_1 suspect rich GET /cnt/tokens?limit=1
  add_route rich_tokens_top_supply_10 suspect rich GET /cnt/tokens?limit=10
  add_route rich_tokens_alias_top_supply_10 suspect rich GET /tokens?limit=10
  add_route rich_tokens_newest_1 suspect rich GET /cnt/tokens?ranking=NEWEST\&limit=1
  add_route rich_tokens_newest_10 suspect rich GET /cnt/tokens?ranking=NEWEST\&limit=10
  add_route rich_tokens_alias_newest_10 suspect rich GET /tokens?ranking=NEWEST\&limit=10
  add_route rich_tokens_most_holders_1 known_heavy rich GET /cnt/tokens?ranking=MOST_HOLDERS\&limit=1
  add_route rich_asset_existing secondary_lookup rich GET "/asset/$SAMPLE_ASSET_PATH"
  add_route rich_asset_missing secondary_lookup rich GET "/asset/$zero_policy"
  add_route rich_policy_existing secondary_lookup rich GET "/policy/$SAMPLE_POLICY"
  add_route rich_policy_missing secondary_lookup rich GET "/policy/$zero_policy"
  add_route rich_address_existing secondary_lookup rich GET "/address/$(urlencode "$SAMPLE_ADDRESS")"
  add_route rich_transaction_existing point_lookup rich GET "/transaction/$SAMPLE_TXID"
  add_route rich_transaction_missing point_lookup rich GET "/transaction/$zero_tx"
  add_route rich_output_existing point_lookup rich GET "/output/$SAMPLE_OUTPUT_REF"
  add_route rich_output_missing point_lookup rich GET "/output/0@$zero_tx"
  add_route rich_handle_missing point_lookup rich GET /handle/not-a-real-handle-for-query-profile
  add_route rich_handle_missing_at_slot point_lookup rich GET "/handle/not-a-real-handle-for-query-profile?at_slot=$SAMPLE_SLOT"
  add_route rich_dex_pools projection rich GET /dex/pools
  [ -n "$SAMPLE_DEX_POOL_ID" ] && add_route rich_dex_pool_existing projection rich GET "/dex/pool/$SAMPLE_DEX_POOL_ID"
  add_route rich_dex_pool_missing projection rich GET /dex/pool/not-a-real-pool-for-query-profile
  add_route rich_dex_pairs projection rich GET /dex/pairs
  add_route rich_dex_volume projection rich GET /dex/volume
  [ -n "$SAMPLE_DEX_PAIR" ] && add_route rich_dex_trades_existing projection rich GET "/dex/trades/$(urlencode "$SAMPLE_DEX_PAIR")"
  add_route rich_dex_trades_missing projection rich GET /dex/trades/not-a-real-pair-for-query-profile
  [ -n "$SAMPLE_DEX_PAIR" ] && add_route rich_dex_ohlc_existing projection rich GET "/dex/ohlc/$(urlencode "$SAMPLE_DEX_PAIR")?interval_slots=3600"
  add_route rich_dex_ohlc_missing projection rich GET /dex/ohlc/not-a-real-pair-for-query-profile?interval_slots=3600
}

route_url() {
  local backend="$1" surface="$2" path="$3"
  backend_ports "$backend"
  case "$surface" in
    kupo) printf 'http://%s:%s%s' "$TARGET_HOST" "$KUPO_PORT" "$path" ;;
    ogmios) printf 'http://%s:%s%s' "$TARGET_HOST" "$OGMIOS_PORT" "$path" ;;
    utxorpc) printf 'http://%s:%s%s' "$TARGET_HOST" "$UTXORPC_PORT" "$path" ;;
    rich) printf 'http://%s:%s%s' "$TARGET_HOST" "$RICH_PORT" "$path" ;;
    *) die "unknown surface: $surface" ;;
  esac
}

route_stream() {
  awk -F'\t' -v OFS='\t' \
    -v route_include="$ROUTE_INCLUDE_REGEX" \
    -v route_exclude="$ROUTE_EXCLUDE_REGEX" \
    -v category_include="$CATEGORY_INCLUDE_REGEX" \
    -v category_exclude="$CATEGORY_EXCLUDE_REGEX" '
    NR == 1 {next}
    route_include != "" && $1 !~ route_include {next}
    route_exclude != "" && $1 ~ route_exclude {next}
    category_include != "" && $2 !~ category_include {next}
    category_exclude != "" && $2 ~ category_exclude {next}
    {
      priority = 50
      if ($2 == "fast") priority = 10
      else if ($2 == "point_lookup") priority = 20
      else if ($2 == "secondary_lookup") priority = 30
      else if ($2 == "bounded_scan") priority = 40
      else if ($2 == "projection") priority = 60
      else if ($2 == "suspect") priority = 90
      else if ($2 == "known_heavy") priority = 95
      print priority, NR, $0
    }
  ' "$OUT_DIR/query-catalog.tsv" | sort -t$'\t' -k1,1n -k2,2n | cut -f3-
}

curl_timed() {
  local backend="$1" sample="$2" route_id="$3" category="$4" surface="$5" method="$6" path="$7" body="$8" phase="$9"
  local url tmp err line status seconds bytes elapsed_ms slow
  url="$(route_url "$backend" "$surface" "$path")"
  tmp="$OUT_DIR/bodies/$backend-$route_id-$phase-$sample.body"
  err="$OUT_DIR/bodies/$backend-$route_id-$phase-$sample.err"
  mkdir -p "$OUT_DIR/bodies"
  if [ "$method" = "POST" ]; then
    line="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -H 'Content-Type: application/json' -d "$body" -o "$tmp" \
      -w '%{http_code}\t%{time_total}\t%{size_download}' "$url" 2>"$err" || printf '000\t0\t0')"
  else
    line="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -o "$tmp" -w '%{http_code}\t%{time_total}\t%{size_download}' "$url" 2>"$err" || printf '000\t0\t0')"
  fi
  status="$(printf '%s' "$line" | awk -F'\t' '{print $1}')"
  seconds="$(printf '%s' "$line" | awk -F'\t' '{print $2}')"
  bytes="$(printf '%s' "$line" | awk -F'\t' '{print $3}')"
  elapsed_ms="$(awk -v s="${seconds:-0}" 'BEGIN {printf "%.3f", s * 1000.0}')"
  slow="$(awk -v ms="$elapsed_ms" -v slow="$SLOW_MS" 'BEGIN {print (ms > slow ? 1 : 0)}')"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$RUN_ID" "$backend" "$sample" "$phase" "$route_id" "$category" "$surface" "$method" \
    "$status" "$elapsed_ms" "${bytes:-0}" "$slow" "$url" >>"$OUT_DIR/query-results.tsv"
}

route_backend_timed_out() {
  local backend="$1" route_id="$2"
  awk -F'\t' -v b="$backend" -v r="$route_id" '
    $2 == b && $4 == "measure" && $5 == r && $9 == "000" {found = 1}
    END {exit(found ? 0 : 1)}
  ' "$OUT_DIR/query-results.tsv"
}

restart_backend() {
  local backend="$1" route_id="$2"
  log "restarting $backend after timeout on $route_id"
  stop_backend "$backend"
  start_backend "$backend"
  wait_health "$backend"
}

profile_routes() {
  local ordered_catalog last_route_id
  ordered_catalog="$OUT_DIR/query-catalog.ordered.tsv"
  route_stream >"$ordered_catalog"
  last_route_id="$(tail -n 1 "$ordered_catalog" | awk -F'\t' '{print $1}')"
  printf 'run_id\tbackend\tsample\tphase\troute_id\tcategory\tsurface\tmethod\tstatus\telapsed_ms\tbytes\tslow_gt_10ms\turl\n' \
    >"$OUT_DIR/query-results.tsv"
  while IFS=$'\t' read -r route_id category surface method path body; do
    log "profiling $route_id [$category]"
    for backend in lsm rocksdb; do
      for sample in $(seq 1 "$WARMUP_SAMPLES"); do
        curl_timed "$backend" "$sample" "$route_id" "$category" "$surface" "$method" "$path" "$body" warmup
      done
    done
    for sample in $(seq 1 "$SAMPLES"); do
      curl_timed lsm "$sample" "$route_id" "$category" "$surface" "$method" "$path" "$body" measure
      curl_timed rocksdb "$sample" "$route_id" "$category" "$surface" "$method" "$path" "$body" measure
    done
    if [ "$route_id" != "$last_route_id" ]; then
      for backend in lsm rocksdb; do
        if route_backend_timed_out "$backend" "$route_id"; then
          restart_backend "$backend" "$route_id"
        fi
      done
    fi
  done <"$ordered_catalog"
}

summarize() {
  local summary_tmp comparison_tmp
  summary_tmp="$OUT_DIR/query-summary.unsorted.tsv"
  comparison_tmp="$OUT_DIR/query-comparison.unsorted.tsv"
  awk -F'\t' -v OFS='\t' '
    NR == 1 {next}
    $4 == "measure" {
      key = $2 OFS $5 OFS $6 OFS $7 OFS $8
      n[key]++
      statusKey = key SUBSEP $9
      if (!(statusKey in seenStatus)) {
        seenStatus[statusKey] = 1
        statusList[key] = statusList[key] (statusList[key] == "" ? "" : ",") $9
      }
      statusCount[statusKey]++
      ms[key,n[key]] = $10 + 0
      sum[key] += $10 + 0
      bytes[key] += $11 + 0
      if ($9 !~ /^2/) errors[key]++
      if ($12 == 1) slow[key]++
    }
    function percentile(key, p,    i, j, tmp, count, rank) {
      count = n[key]
      for (i = 1; i <= count; i++) tmp[i] = ms[key,i]
      for (i = 1; i <= count; i++) for (j = i + 1; j <= count; j++) if (tmp[j] < tmp[i]) {t = tmp[i]; tmp[i] = tmp[j]; tmp[j] = t}
      rank = int((p * count) + 0.999999)
      if (rank < 1) rank = 1
      if (rank > count) rank = count
      return tmp[rank]
    }
    END {
      print "backend","route_id","category","surface","method","samples","errors","slow_gt_10ms","p50_ms","p90_ms","p95_ms","p99_ms","max_ms","avg_ms","avg_bytes","statuses"
      for (key in n) {
        split(key, parts, OFS)
        max = percentile(key, 1.0)
        avg = sum[key] / n[key]
        avg_b = bytes[key] / n[key]
        statuses = ""
        split(statusList[key], sts, ",")
        for (i in sts) statuses = statuses (statuses == "" ? "" : ",") sts[i] ":" statusCount[key SUBSEP sts[i]]
        print parts[1],parts[2],parts[3],parts[4],parts[5],n[key],errors[key]+0,slow[key]+0, \
          percentile(key, 0.50), percentile(key, 0.90), percentile(key, 0.95), percentile(key, 0.99), \
          max, sprintf("%.3f", avg), sprintf("%.1f", avg_b), statuses
      }
    }
  ' "$OUT_DIR/query-results.tsv" >"$summary_tmp"
  {
    IFS= read -r header
    printf '%s\n' "$header"
    sort -t$'\t' -k2,2 -k1,1
  } <"$summary_tmp" >"$OUT_DIR/query-summary.tsv"

  awk -F'\t' -v OFS='\t' '
    NR == 1 {next}
    {
      key = $2
      category[key] = $3
      surface[key] = $4
      method[key] = $5
      p50[key,$1] = $9
      p95[key,$1] = $11
      max[key,$1] = $13
      slow[key,$1] = $8
      errors[key,$1] = $7
      samples[key,$1] = $6
      keys[key] = 1
    }
    END {
      print "route_id","category","surface","method","lsm_p50_ms","rocksdb_p50_ms","rocksdb_minus_lsm_p50_ms","rocksdb_over_lsm_p50_ratio","lsm_p95_ms","rocksdb_p95_ms","lsm_max_ms","rocksdb_max_ms","lsm_slow_gt_10ms","rocksdb_slow_gt_10ms","lsm_errors","rocksdb_errors","samples_per_backend"
      for (key in keys) {
        l = p50[key,"lsm"] + 0
        r = p50[key,"rocksdb"] + 0
        ratio = l > 0 ? r / l : 0
        print key,category[key],surface[key],method[key],l,r,r-l,sprintf("%.4f", ratio), \
          p95[key,"lsm"],p95[key,"rocksdb"],max[key,"lsm"],max[key,"rocksdb"], \
          slow[key,"lsm"]+0,slow[key,"rocksdb"]+0,errors[key,"lsm"]+0,errors[key,"rocksdb"]+0, \
          samples[key,"lsm"] "/" samples[key,"rocksdb"]
      }
    }
  ' "$OUT_DIR/query-summary.tsv" >"$comparison_tmp"
  {
    IFS= read -r header
    printf '%s\n' "$header"
    sort -t$'\t' -k1,1
  } <"$comparison_tmp" >"$OUT_DIR/query-comparison.tsv"

  awk -F'\t' -v OFS='\t' -v slow="$SLOW_MS" '
    NR == 1 || ($4 == "measure" && ($12 == 1 || $9 !~ /^2/ || ($10 + 0) > slow))
  ' "$OUT_DIR/query-results.tsv" >"$OUT_DIR/slow-samples.tsv"
  awk -F'\t' -v OFS='\t' -v slow="$SLOW_MS" '
    NR == 1 || (($7 + 0) > 0 || ($8 + 0) > 0 || ($13 + 0) > slow)
  ' "$OUT_DIR/query-summary.tsv" >"$OUT_DIR/slow-routes.tsv"
  rm -f "$summary_tmp" "$comparison_tmp"
}

write_readme() {
  cat >"$OUT_DIR/README.md" <<EOF
# bean-index query profile $RUN_ID

Raw tidy samples:

\`\`\`r
library(readr)
library(dplyr)
library(ggplot2)

samples <- read_tsv("query-results.tsv")
summary <- read_tsv("query-summary.tsv")
comparison <- read_tsv("query-comparison.tsv")

ggplot(samples |> filter(phase == "measure"),
       aes(x = backend, y = elapsed_ms, color = backend)) +
  geom_boxplot(outlier.alpha = 0.25) +
  facet_wrap(~ route_id, scales = "free_y") +
  geom_hline(yintercept = $SLOW_MS, linetype = "dashed") +
  coord_cartesian(ylim = c(0, NA))
\`\`\`

Useful files:

- \`query-results.tsv\`: one row per backend/route/sample.
- \`query-summary.tsv\`: per backend/route percentile summary.
- \`query-comparison.tsv\`: LSM vs RocksDB side-by-side p50/p95/max/slow/error fields.
- \`slow-samples.tsv\`: measured requests exceeding ${SLOW_MS} ms or returning non-2xx.
- \`slow-routes.tsv\`: route/backend summaries with at least one slow request or error.

Routes are measured from cheap categories to expensive categories. If a backend times out on a
route, it is restarted before the next route so one long synchronized handler does not contaminate
later measurements.
EOF
}

{
  printf 'run_id=%s\n' "$RUN_ID"
  printf 'network=%s\n' "$NETWORK"
  printf 'samples=%s\n' "$SAMPLES"
  printf 'warmup_samples=%s\n' "$WARMUP_SAMPLES"
  printf 'slow_ms=%s\n' "$SLOW_MS"
  printf 'curl_timeout=%s\n' "$CURL_TIMEOUT"
  printf 'discovery_curl_timeout=%s\n' "$DISCOVERY_CURL_TIMEOUT"
  printf 'health_timeout_seconds=%s\n' "$HEALTH_TIMEOUT_SECONDS"
  printf 'route_include_regex=%s\n' "$ROUTE_INCLUDE_REGEX"
  printf 'route_exclude_regex=%s\n' "$ROUTE_EXCLUDE_REGEX"
  printf 'category_include_regex=%s\n' "$CATEGORY_INCLUDE_REGEX"
  printf 'category_exclude_regex=%s\n' "$CATEGORY_EXCLUDE_REGEX"
  printf 'immutabledb=%s\n' "$IMMUTABLEDB"
  printf 'lsm_dir=%s\n' "$LSM_DIR"
  printf 'rocksdb_dir=%s\n' "$ROCKSDB_DIR"
  printf 'lsm_cardanoscan_port=%s\n' "$LSM_CARDANOSCAN_PORT"
  printf 'rocksdb_cardanoscan_port=%s\n' "$ROCKSDB_CARDANOSCAN_PORT"
  printf 'leios_enabled=false\n'
  printf 'bean_index_bin=%s\n' "$BEAN_INDEX_BIN"
} >"$OUT_DIR/environment.properties"

if [ "$SUMMARIZE_ONLY" = "1" ]; then
  [ -f "$OUT_DIR/query-results.tsv" ] || die "missing query-results.tsv in $OUT_DIR"
  summarize
  write_readme
  log "wrote query profile summaries under $OUT_DIR"
  exit 0
fi

start_backend lsm
start_backend rocksdb
wait_health lsm
wait_health rocksdb
discover_samples
write_catalog
profile_routes
summarize
write_readme
log "wrote query profile under $OUT_DIR"
