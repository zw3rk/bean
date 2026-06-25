#!/usr/bin/env bash
#
# Preview LSM/snapshot smoke harness for bean-index.
#
# Safe by default: captures evidence from existing direct ports and LSM generation files; it does
# not cut over public routes, mutate LSM data, or run sudo except for the explicit
# start-build-service subcommand.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

ts_utc() { date -u +"%Y%m%dT%H%M%SZ"; }

NETWORK="${NETWORK:-preview}"
case "$NETWORK" in
  preview) DEFAULT_MAGIC=2 ;;
  preprod) DEFAULT_MAGIC=1 ;;
  mainnet) DEFAULT_MAGIC=764824073 ;;
  *) DEFAULT_MAGIC="${MAGIC:-2}" ;;
esac

MAGIC="${MAGIC:-$DEFAULT_MAGIC}"
TIMESTAMP="${TIMESTAMP:-$(ts_utc)}"
OUT_DIR="${OUT_DIR:-$ROOT/lode/reports/preview-lsm-smoke/$TIMESTAMP}"

LSM_DIR="${LSM_DIR:-/srv/bean-index/lsm/$NETWORK/current}"
IMMUTABLEDB="${IMMUTABLEDB:-/srv/bean-index/fg/$NETWORK-fg.db}"
SNAPSHOT_DIR="${SNAPSHOT_DIR:-}"

LSM_KUPO_PORT="${LSM_KUPO_PORT:-1542}"
LSM_OGMIOS_PORT="${LSM_OGMIOS_PORT:-1537}"
LSM_OGMIOS_WS_PORT="${LSM_OGMIOS_WS_PORT:-1538}"
LSM_UTXORPC_PORT="${LSM_UTXORPC_PORT:-50151}"
LSM_RICH_PORT="${LSM_RICH_PORT:-1543}"

SNAPSHOT_ENABLED="${SNAPSHOT_ENABLED:-0}"
SNAPSHOT_KUPO_PORT="${SNAPSHOT_KUPO_PORT:-1642}"
SNAPSHOT_OGMIOS_PORT="${SNAPSHOT_OGMIOS_PORT:-1637}"
SNAPSHOT_OGMIOS_WS_PORT="${SNAPSHOT_OGMIOS_WS_PORT:-1638}"
SNAPSHOT_UTXORPC_PORT="${SNAPSHOT_UTXORPC_PORT:-50161}"
SNAPSHOT_RICH_PORT="${SNAPSHOT_RICH_PORT:-1643}"

RELAY_HOST="${RELAY_HOST:-}"
RELAY_PORT="${RELAY_PORT:-3001}"
RELAY_MAGIC="${RELAY_MAGIC:-$MAGIC}"
ALLOW_MISSING_PROJECTIONS="${ALLOW_MISSING_PROJECTIONS:-0}"

BEAN_INDEX_BIN="${BEAN_INDEX_BIN:-$ROOT/bean-index/build/install/bean-index/bin/bean-index}"
BEAN_JAVA_OPTS="${BEAN_JAVA_OPTS:-}"
LSM_EXTRA_ARGS="${LSM_EXTRA_ARGS:-}"
SNAPSHOT_EXTRA_ARGS="${SNAPSHOT_EXTRA_ARGS:-}"

CURL_CONNECT_TIMEOUT="${CURL_CONNECT_TIMEOUT:-3}"
CURL_TIMEOUT="${CURL_TIMEOUT:-30}"
WAIT_TIMEOUT="${WAIT_TIMEOUT:-90}"
WAIT_INTERVAL="${WAIT_INTERVAL:-2}"

MATCHES_PATH="${MATCHES_PATH:-/matches}"
TOKENS_PATH="${TOKENS_PATH:-/cnt/tokens?limit=0}"
DEX_POOLS_PATH="${DEX_POOLS_PATH:-/dex/pools}"

PUBLIC_BASE_URL="${PUBLIC_BASE_URL:-}"
CADDY_HOST="${CADDY_HOST:-}"
BUILD_SERVICE="${BUILD_SERVICE:-bean-index-lsm-build-$NETWORK.service}"

usage() {
  cat <<'EOF'
Usage:
  scripts/bean-index-preview-smoke.sh [command]

Commands:
  all                  Inspect LSM generation, probe LSM direct ports, optionally compare snapshot.
  inspect-generation   Capture manifest, projection, file shape, and hash evidence for LSM_DIR.
  smoke-direct         Probe configured LSM ports and write route bodies/statuses/shapes.
  compare-snapshot     Probe LSM and snapshot ports, then compare statuses, JSON shapes, and counts.
  start-lsm            Start a local LSM runtime on configured LSM_* ports and capture command/env.
  start-snapshot       Start a local snapshot runtime on configured SNAPSHOT_* ports.
  restart-lsm          Start LSM, smoke it, stop it, start it again, and compare manifest hashes/tips.
  wait-live-follow     Poll the LSM Ogmios direct port until the served tip advances.
  rollback-template    Write a rollback evidence template for operator-completed rollback proof.
  caddy-commands       Write public-route Caddy smoke commands for operator execution.
  start-build-service  Explicitly start the systemd LSM build service with sudo systemctl start.
  help                 Show this help.

Important environment:
  OUT_DIR              Report directory. Default: lode/reports/preview-lsm-smoke/<utc timestamp>
  NETWORK              preview|preprod|mainnet. Default: preview
  LSM_DIR              LSM generation/current dir. Default: /srv/bean-index/lsm/$NETWORK/current
  IMMUTABLEDB          Settled ImmutableDB path for LSM runtime.
  SNAPSHOT_DIR         Snapshot backend dir, required for start-snapshot.
  BEAN_INDEX_BIN       Installed bean-index launcher. Default: bean-index/build/install/.../bean-index
  BEAN_JAVA_OPTS       JVM options exported to started runtimes.
  LSM_*_PORT           Direct LSM ports. Defaults: kupo 1542, ogmios 1537, ws 1538, utxorpc 50151, rich 1543
  SNAPSHOT_*_PORT      Comparison snapshot ports. Defaults: kupo 1642, ogmios 1637, ws 1638, utxorpc 50161, rich 1643
  SNAPSHOT_ENABLED     Set to 1 for all/smoke-direct to also compare snapshot.
  PUBLIC_BASE_URL      Public URL used by caddy-commands, for example https://preview.example/v1
  CADDY_HOST           Optional SSH host for generated caddy validate/reload smoke commands.

Notes:
  - This script does not modify the todo list and does not perform public cutover.
  - GET /matches can be large because bean-index has no limit parameter for that route. Override
    MATCHES_PATH to target a narrower Kupo pattern when needed.
EOF
}

log() { printf '[%s] %s\n' "$(date -u +%H:%M:%SZ)" "$*"; }
warn() { printf '[%s] WARN: %s\n' "$(date -u +%H:%M:%SZ)" "$*" >&2; }
die() { printf '[%s] ERROR: %s\n' "$(date -u +%H:%M:%SZ)" "$*" >&2; exit 1; }

mkdir_out() {
  mkdir -p "$OUT_DIR"
}

has_cmd() {
  command -v "$1" >/dev/null 2>&1
}

sha256_file() {
  if has_cmd sha256sum; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

quote_words() {
  local word
  for word in "$@"; do
    printf '%q ' "$word"
  done
  printf '\n'
}

append_env_report() {
  local file="$1"
  {
    printf 'timestamp=%s\n' "$TIMESTAMP"
    printf 'network=%s\n' "$NETWORK"
    printf 'magic=%s\n' "$MAGIC"
    printf 'out_dir=%s\n' "$OUT_DIR"
    printf 'lsm_dir=%s\n' "$LSM_DIR"
    printf 'immutabledb=%s\n' "$IMMUTABLEDB"
    printf 'snapshot_dir=%s\n' "$SNAPSHOT_DIR"
    printf 'bean_index_bin=%s\n' "$BEAN_INDEX_BIN"
    printf 'bean_java_opts=%s\n' "$BEAN_JAVA_OPTS"
    printf 'relay_host=%s\n' "$RELAY_HOST"
    printf 'relay_port=%s\n' "$RELAY_PORT"
    printf 'relay_magic=%s\n' "$RELAY_MAGIC"
    printf 'lsm_ports=kupo:%s ogmios:%s ogmios_ws:%s utxorpc:%s rich:%s\n' \
      "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_OGMIOS_WS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
    printf 'snapshot_ports=kupo:%s ogmios:%s ogmios_ws:%s utxorpc:%s rich:%s\n' \
      "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_OGMIOS_WS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  } >"$file"
}

require_jq_for_compare() {
  has_cmd jq || die "jq is required for JSON shape/count comparison"
}

json_shape() {
  local in="$1" out="$2"
  if has_cmd jq && jq -e . "$in" >/dev/null 2>&1; then
    jq '
      def shape:
        if type == "object" then with_entries(.value |= shape)
        elif type == "array" then {"array": ((.[0]? // null) | shape)}
        else type
        end;
      shape
    ' "$in" >"$out"
  else
    printf 'non-json-or-jq-unavailable\n' >"$out"
  fi
}

json_count() {
  local in="$1"
  if has_cmd jq && jq -e . "$in" >/dev/null 2>&1; then
    jq -r '
      if type == "array" then length
      elif type == "object" and has("items") and (.items | type) == "array" then .items | length
      elif type == "object" and has("result") and (.result | type) == "array" then .result | length
      else "n/a"
      end
    ' "$in"
  else
    printf 'n/a\n'
  fi
}

prop_value() {
  local file="$1" key="$2"
  awk -F= -v k="$key" '$1 == k {print substr($0, index($0, "=") + 1)}' "$file" | tail -n 1
}

inspect_generation() {
  mkdir_out
  local dir="$OUT_DIR/generation"
  local manifest="$LSM_DIR/bean-index-lsm.properties"
  local projection_manifest="$LSM_DIR/projections/bean-index-projections.properties"
  mkdir -p "$dir"
  append_env_report "$dir/environment.properties"

  log "Inspecting LSM generation at $LSM_DIR"
  {
    printf 'lsm_dir=%s\n' "$LSM_DIR"
    printf 'exists=%s\n' "$([ -d "$LSM_DIR" ] && printf true || printf false)"
    printf 'manifest=%s\n' "$manifest"
    printf 'manifest_exists=%s\n' "$([ -f "$manifest" ] && printf true || printf false)"
    printf 'projection_manifest=%s\n' "$projection_manifest"
    printf 'projection_manifest_exists=%s\n' "$([ -f "$projection_manifest" ] && printf true || printf false)"
  } >"$dir/summary.properties"

  if [ -f "$manifest" ]; then
    cp "$manifest" "$dir/bean-index-lsm.properties"
    {
      printf 'manifest.sha256=%s\n' "$(sha256_file "$manifest")"
      printf 'schemaVersion=%s\n' "$(prop_value "$manifest" schemaVersion)"
      printf 'network=%s\n' "$(prop_value "$manifest" network)"
      printf 'tipSlot=%s\n' "$(prop_value "$manifest" tipSlot)"
      printf 'tipHash=%s\n' "$(prop_value "$manifest" tipHash)"
      printf 'projection.count=%s\n' "$(prop_value "$manifest" projection.count)"
    } >"$dir/manifest-evidence.properties"
  else
    warn "LSM manifest not found: $manifest"
  fi

  if [ -f "$projection_manifest" ]; then
    cp "$projection_manifest" "$dir/bean-index-projections.properties"
    printf 'projection_manifest.sha256=%s\n' "$(sha256_file "$projection_manifest")" \
      >"$dir/projection-manifest-evidence.properties"
  else
    warn "projection manifest not found: $projection_manifest"
  fi

  if [ -d "$LSM_DIR" ]; then
    find "$LSM_DIR" -maxdepth 3 -type f -print | sort >"$dir/files.txt"
    while IFS= read -r file; do
      [ -f "$file" ] || continue
      rel="${file#"$LSM_DIR"/}"
      size="$(wc -c <"$file" | tr -d ' ')"
      hash="$(sha256_file "$file")"
      printf '%s\t%s\t%s\n' "$hash" "$size" "$rel"
    done <"$dir/files.txt" >"$dir/file-sha256.tsv"
  fi

  if [ -d "$LSM_DIR/projections" ]; then
    find "$LSM_DIR/projections" -maxdepth 1 -type f ! -name 'bean-index-projections.properties' -print \
      | sort >"$dir/projection-files.txt"
    while IFS= read -r file; do
      [ -f "$file" ] || continue
      size="$(wc -c <"$file" | tr -d ' ')"
      status="ok"
      [ "$size" -gt 0 ] || status="empty"
      printf '%s\t%s\t%s\t%s\n' "$(sha256_file "$file")" "$size" "$status" "${file#"$LSM_DIR"/}"
    done <"$dir/projection-files.txt" >"$dir/projection-file-sha256.tsv"
  fi

  log "Wrote generation evidence to $dir"
}

curl_capture() {
  local label="$1" method="$2" url="$3" body="$4" dir="$5"
  local safe status rc meta
  safe="$(printf '%s' "$label" | tr '/:?&= ' '_______')"
  mkdir -p "$dir"
  printf '%s %s\n' "$method" "$url" >"$dir/$safe.request.txt"
  if [ -n "$body" ]; then
    printf '%s\n' "$body" >"$dir/$safe.request.json"
  fi

  set +e
  if [ "$method" = "POST" ]; then
    meta="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -w $'\n%{http_code}\t%{size_download}\t%{time_total}\n' \
      -H 'Content-Type: application/json' -D "$dir/$safe.headers" -o "$dir/$safe.body" \
      -X POST --data "$body" "$url" 2>"$dir/$safe.stderr")"
    rc=$?
  else
    meta="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -w $'\n%{http_code}\t%{size_download}\t%{time_total}\n' \
      -D "$dir/$safe.headers" -o "$dir/$safe.body" \
      "$url" 2>"$dir/$safe.stderr")"
    rc=$?
  fi
  set -e

  if [ "$rc" -eq 0 ]; then
    status="$(printf '%s\n' "$meta" | tail -n 1 | awk '{print $1}')"
    printf '%s\n' "$meta" | tail -n 1 >"$dir/$safe.meta.tsv"
  else
    status="curl_error_$rc"
    printf '%s\t0\t0\n' "$status" >"$dir/$safe.meta.tsv"
  fi
  json_shape "$dir/$safe.body" "$dir/$safe.shape.json"
  printf '%s\t%s\t%s\t%s\n' "$label" "$method" "$status" "$url" >>"$dir/statuses.tsv"
  printf '%s\t%s\n' "$label" "$(json_count "$dir/$safe.body")" >>"$dir/counts.tsv"
}

probe_target() {
  local name="$1" kupo="$2" ogmios="$3" utxorpc="$4" rich="$5"
  local dir="$OUT_DIR/$name"
  mkdir -p "$dir"
  : >"$dir/statuses.tsv"
  : >"$dir/counts.tsv"
  append_env_report "$dir/environment.properties"

  log "Probing $name direct ports"
  curl_capture "$name-kupo-health" GET "http://127.0.0.1:$kupo/health" "" "$dir"
  curl_capture "$name-kupo-matches" GET "http://127.0.0.1:$kupo$MATCHES_PATH" "" "$dir"
  curl_capture "$name-kupo-metrics" GET "http://127.0.0.1:$kupo/metrics" "" "$dir"
  curl_capture "$name-rich-cnt-tokens" GET "http://127.0.0.1:$rich$TOKENS_PATH" "" "$dir"
  curl_capture "$name-rich-dex-pools" GET "http://127.0.0.1:$rich$DEX_POOLS_PATH" "" "$dir"
  curl_capture "$name-ogmios-health" GET "http://127.0.0.1:$ogmios/health" "" "$dir"
  curl_capture "$name-ogmios-tip" POST "http://127.0.0.1:$ogmios/" \
    '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"preview-lsm-smoke"}' "$dir"
  curl_capture "$name-utxorpc-readtip" POST \
    "http://127.0.0.1:$utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip" '{}' "$dir"

  extract_tip "$dir" "$name"
}

extract_tip() {
  local dir="$1" name="$2"
  local health="$dir/${name}-kupo-health.body"
  local ogmios="$dir/${name}-ogmios-tip.body"
  local utxorpc="$dir/${name}-utxorpc-readtip.body"
  {
    if has_cmd jq && [ -s "$health" ] && jq -e . "$health" >/dev/null 2>&1; then
      printf 'kupo.most_recent_checkpoint=%s\n' "$(jq -r '.most_recent_checkpoint // "null"' "$health")"
    fi
    if has_cmd jq && [ -s "$ogmios" ] && jq -e . "$ogmios" >/dev/null 2>&1; then
      printf 'ogmios.tip.slot=%s\n' "$(jq -r '.result.slot // "null"' "$ogmios")"
      printf 'ogmios.tip.id=%s\n' "$(jq -r '.result.id // "null"' "$ogmios")"
    fi
    if has_cmd jq && [ -s "$utxorpc" ] && jq -e . "$utxorpc" >/dev/null 2>&1; then
      printf 'utxorpc.tip.slot=%s\n' "$(jq -r '.tip.slot // "null"' "$utxorpc")"
      printf 'utxorpc.tip.hash=%s\n' "$(jq -r '.tip.hash // "null"' "$utxorpc")"
    fi
  } >"$dir/tip-evidence.properties"
}

smoke_direct() {
  mkdir_out
  append_env_report "$OUT_DIR/environment.properties"
  probe_target lsm "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  verify_lsm_tip
  verify_dex_available "$OUT_DIR/lsm/statuses.tsv" "$OUT_DIR/lsm/dex-route-evidence.txt"
  if [ "$SNAPSHOT_ENABLED" = "1" ]; then
    compare_snapshot
  fi
  write_report_index
}

verify_lsm_tip() {
  local manifest="$LSM_DIR/bean-index-lsm.properties"
  local evidence="$OUT_DIR/lsm/tip-vs-manifest.properties"
  local base_slot served_slot verdict
  base_slot=""
  served_slot=""
  verdict="unknown"
  [ -f "$manifest" ] && base_slot="$(prop_value "$manifest" tipSlot)"
  if [ -f "$OUT_DIR/lsm/tip-evidence.properties" ]; then
    served_slot="$(awk -F= '$1 == "kupo.most_recent_checkpoint" {print $2}' "$OUT_DIR/lsm/tip-evidence.properties" | tail -n 1)"
  fi
  if [ -n "$base_slot" ] && [ -n "$served_slot" ] && [ "$served_slot" != "null" ]; then
    if [ "$served_slot" -ge "$base_slot" ]; then verdict="pass"; else verdict="fail"; fi
  fi
  {
    printf 'manifest.tipSlot=%s\n' "$base_slot"
    printf 'served.kupo.most_recent_checkpoint=%s\n' "$served_slot"
    printf 'verdict=%s\n' "$verdict"
  } >"$evidence"
}

verify_dex_available() {
  local statuses="$1" out="$2"
  local status verdict
  status="$(awk '$1 ~ /rich-dex-pools$/ {print $3}' "$statuses" | tail -n 1)"
  verdict="unknown"
  if [ "$status" = "200" ]; then
    verdict="pass"
  elif [ "$status" = "404" ]; then
    verdict="fail-404"
  elif [ -n "$status" ]; then
    verdict="fail-status-$status"
  fi
  {
    printf 'route=%s\n' "$DEX_POOLS_PATH"
    printf 'status=%s\n' "$status"
    printf 'verdict=%s\n' "$verdict"
  } >"$out"
}

compare_snapshot() {
  mkdir_out
  require_jq_for_compare
  probe_target lsm "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  probe_target snapshot "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  compare_probe_dirs "$OUT_DIR/lsm" "$OUT_DIR/snapshot" "$OUT_DIR/comparison"
  write_report_index
}

compare_probe_dirs() {
  local left="$1" right="$2" out="$3"
  local label right_label left_status right_status left_shape right_shape left_count right_count
  mkdir -p "$out"
  : >"$out/status-comparison.tsv"
  : >"$out/shape-comparison.tsv"
  : >"$out/count-comparison.tsv"

  while IFS=$'\t' read -r label _ left_status _; do
    right_label="${label/lsm-/snapshot-}"
    right_status="$(awk -F'\t' -v l="$right_label" '$1 == l {print $3}' "$right/statuses.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "$left_status" "$right_label" "${right_status:-missing}" \
      >>"$out/status-comparison.tsv"

    left_shape="$left/$(printf '%s' "$label" | tr '/:?&= ' '_______').shape.json"
    right_shape="$right/$(printf '%s' "$right_label" | tr '/:?&= ' '_______').shape.json"
    if [ -f "$left_shape" ] && [ -f "$right_shape" ] && diff -u "$left_shape" "$right_shape" >"$out/$label.shape.diff"; then
      printf '%s\tshape-match\n' "$label" >>"$out/shape-comparison.tsv"
      rm -f "$out/$label.shape.diff"
    else
      printf '%s\tshape-diff\t%s\n' "$label" "$out/$label.shape.diff" >>"$out/shape-comparison.tsv"
    fi

    left_count="$(awk -F'\t' -v l="$label" '$1 == l {print $2}' "$left/counts.tsv" | tail -n 1)"
    right_count="$(awk -F'\t' -v l="$right_label" '$1 == l {print $2}' "$right/counts.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "${left_count:-n/a}" "$right_label" "${right_count:-n/a}" \
      >>"$out/count-comparison.tsv"
  done <"$left/statuses.tsv"
}

build_index_args_lsm() {
  INDEX_ARGS=(
    "--backend=lsm"
    "--lsm-dir=$LSM_DIR"
    "--immutabledb=$IMMUTABLEDB"
    "--network=$NETWORK"
    "--kupo-port=$LSM_KUPO_PORT"
    "--ogmios-port=$LSM_OGMIOS_PORT"
    "--ogmios-ws-port=$LSM_OGMIOS_WS_PORT"
    "--utxorpc-port=$LSM_UTXORPC_PORT"
    "--rich-port=$LSM_RICH_PORT"
  )
  if [ -n "$RELAY_HOST" ]; then
    INDEX_ARGS+=("--relay-host=$RELAY_HOST" "--relay-port=$RELAY_PORT" "--relay-magic=$RELAY_MAGIC")
  fi
  if [ "$ALLOW_MISSING_PROJECTIONS" = "1" ]; then
    INDEX_ARGS+=("--allow-missing-projections")
  fi
  if [ -n "$LSM_EXTRA_ARGS" ]; then
    # shellcheck disable=SC2206
    EXTRA_WORDS=($LSM_EXTRA_ARGS)
    INDEX_ARGS+=("${EXTRA_WORDS[@]}")
  fi
}

build_index_args_snapshot() {
  [ -n "$SNAPSHOT_DIR" ] || die "SNAPSHOT_DIR is required for start-snapshot"
  INDEX_ARGS=(
    "--backend=snapshot"
    "--snapshot=$SNAPSHOT_DIR"
    "--network=$NETWORK"
    "--kupo-port=$SNAPSHOT_KUPO_PORT"
    "--ogmios-port=$SNAPSHOT_OGMIOS_PORT"
    "--ogmios-ws-port=$SNAPSHOT_OGMIOS_WS_PORT"
    "--utxorpc-port=$SNAPSHOT_UTXORPC_PORT"
    "--rich-port=$SNAPSHOT_RICH_PORT"
  )
  if [ -n "$RELAY_HOST" ]; then
    INDEX_ARGS+=("--relay-host=$RELAY_HOST" "--relay-port=$RELAY_PORT" "--relay-magic=$RELAY_MAGIC")
  fi
  if [ -n "$SNAPSHOT_EXTRA_ARGS" ]; then
    # shellcheck disable=SC2206
    EXTRA_WORDS=($SNAPSHOT_EXTRA_ARGS)
    INDEX_ARGS+=("${EXTRA_WORDS[@]}")
  fi
}

build_runtime_command() {
  RUNTIME_CMD=()
  if [ -x "$BEAN_INDEX_BIN" ]; then
    RUNTIME_CMD=("$BEAN_INDEX_BIN" "${INDEX_ARGS[@]}")
  else
    has_cmd gradle || die "no executable BEAN_INDEX_BIN at $BEAN_INDEX_BIN and gradle is not on PATH"
    RUNTIME_CMD=(gradle --no-daemon :bean-index:indexServe "-PindexArgs=${INDEX_ARGS[*]}")
  fi
}

start_runtime() {
  local name="$1" log_file pid_file cmd_file env_file health_port
  health_port="$2"
  mkdir_out
  mkdir -p "$OUT_DIR/runtime"
  log_file="$OUT_DIR/runtime/$name.log"
  pid_file="$OUT_DIR/runtime/$name.pid"
  cmd_file="$OUT_DIR/runtime/$name.command"
  env_file="$OUT_DIR/runtime/$name.environment.properties"

  append_env_report "$env_file"
  quote_words env "BEAN_JAVA_OPTS=$BEAN_JAVA_OPTS" "${RUNTIME_CMD[@]}" >"$cmd_file"
  log "Starting $name runtime; log: $log_file"
  (
    export BEAN_JAVA_OPTS
    exec "${RUNTIME_CMD[@]}"
  ) >"$log_file" 2>&1 &
  printf '%s\n' "$!" >"$pid_file"
  wait_for_health "$name" "$health_port"
}

wait_for_health() {
  local name="$1" port="$2" deadline status
  deadline=$((SECONDS + WAIT_TIMEOUT))
  while [ "$SECONDS" -lt "$deadline" ]; do
    set +e
    status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time 5 \
      -o /dev/null -w '%{http_code}' "http://127.0.0.1:$port/health" 2>/dev/null)"
    set -e
    if [ "$status" = "200" ]; then
      log "$name health is ready on port $port"
      return 0
    fi
    sleep "$WAIT_INTERVAL"
  done
  warn "$name did not become healthy on port $port within ${WAIT_TIMEOUT}s"
  return 1
}

start_lsm() {
  build_index_args_lsm
  build_runtime_command
  start_runtime lsm "$LSM_KUPO_PORT"
  write_report_index
}

start_snapshot() {
  build_index_args_snapshot
  build_runtime_command
  start_runtime snapshot "$SNAPSHOT_KUPO_PORT"
  write_report_index
}

stop_pid_file() {
  local pid_file="$1" pid
  [ -f "$pid_file" ] || return 0
  pid="$(cat "$pid_file")"
  if kill -0 "$pid" >/dev/null 2>&1; then
    kill "$pid" >/dev/null 2>&1 || true
    sleep 2
    if kill -0 "$pid" >/dev/null 2>&1; then
      kill -TERM "$pid" >/dev/null 2>&1 || true
    fi
  fi
}

restart_lsm() {
  mkdir_out
  inspect_generation
  build_index_args_lsm
  build_runtime_command
  start_runtime lsm-before "$LSM_KUPO_PORT"
  probe_target lsm-before "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  stop_pid_file "$OUT_DIR/runtime/lsm-before.pid"
  inspect_generation
  build_index_args_lsm
  build_runtime_command
  start_runtime lsm-after "$LSM_KUPO_PORT"
  probe_target lsm-after "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  restart_evidence
  if [ "${KEEP_STARTED:-0}" != "1" ]; then
    stop_pid_file "$OUT_DIR/runtime/lsm-after.pid"
  fi
  write_report_index
}

restart_evidence() {
  local out="$OUT_DIR/restart-evidence.properties"
  local manifest="$LSM_DIR/bean-index-lsm.properties"
  local projection_manifest="$LSM_DIR/projections/bean-index-projections.properties"
  {
    if [ -f "$manifest" ]; then
      printf 'manifest.sha256.after_restart=%s\n' "$(sha256_file "$manifest")"
      printf 'manifest.tipSlot.after_restart=%s\n' "$(prop_value "$manifest" tipSlot)"
      printf 'manifest.tipHash.after_restart=%s\n' "$(prop_value "$manifest" tipHash)"
    fi
    if [ -f "$projection_manifest" ]; then
      printf 'projection_manifest.sha256.after_restart=%s\n' "$(sha256_file "$projection_manifest")"
    fi
    if [ -f "$OUT_DIR/lsm-before/tip-evidence.properties" ]; then
      awk -F= '{print "before." $1 "=" $2}' "$OUT_DIR/lsm-before/tip-evidence.properties"
    fi
    if [ -f "$OUT_DIR/lsm-after/tip-evidence.properties" ]; then
      awk -F= '{print "after." $1 "=" $2}' "$OUT_DIR/lsm-after/tip-evidence.properties"
    fi
    printf 'rebuild_requested=false\n'
  } >"$out"
}

wait_live_follow() {
  mkdir_out
  require_jq_for_compare
  local before after started now body
  started="$(date +%s)"
  body="$(curl -fsS -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"preview-lsm-live-before"}' \
    "http://127.0.0.1:$LSM_OGMIOS_PORT/")"
  printf '%s\n' "$body" >"$OUT_DIR/live-follow-before.json"
  before="$(printf '%s\n' "$body" | jq -r '.result.slot // empty')"
  [ -n "$before" ] || die "could not read starting Ogmios slot from LSM port $LSM_OGMIOS_PORT"

  while :; do
    sleep "$WAIT_INTERVAL"
    body="$(curl -fsS -H 'Content-Type: application/json' \
      -d '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"preview-lsm-live-after"}' \
      "http://127.0.0.1:$LSM_OGMIOS_PORT/")"
    printf '%s\n' "$body" >"$OUT_DIR/live-follow-latest.json"
    after="$(printf '%s\n' "$body" | jq -r '.result.slot // empty')"
    if [ -n "$after" ] && [ "$after" -gt "$before" ]; then
      cp "$OUT_DIR/live-follow-latest.json" "$OUT_DIR/live-follow-after.json"
      printf 'before_slot=%s\nafter_slot=%s\nverdict=pass\n' "$before" "$after" \
        >"$OUT_DIR/live-follow-evidence.properties"
      log "LSM served tip advanced from $before to $after"
      write_report_index
      return 0
    fi
    now="$(date +%s)"
    if [ $((now - started)) -ge "$WAIT_TIMEOUT" ]; then
      printf 'before_slot=%s\nafter_slot=%s\nverdict=timeout\n' "$before" "${after:-}" \
        >"$OUT_DIR/live-follow-evidence.properties"
      die "LSM served tip did not advance within ${WAIT_TIMEOUT}s"
    fi
  done
}

rollback_template() {
  mkdir_out
  cat >"$OUT_DIR/rollback-evidence.md" <<EOF
# Preview LSM Rollback Evidence

Date:
Operator:
Runtime command:

## Before rollback

- Tip:
- Representative overlay query:
- Projection state sample:

## Rollback event

- Source:
- From point:
- To point:
- Log excerpt:

## After rollback

- Tip:
- Overlay query reverted:
- Projection state reverted:
- Notes:
EOF
  log "Wrote rollback evidence template to $OUT_DIR/rollback-evidence.md"
  write_report_index
}

caddy_commands() {
  mkdir_out
  local out="$OUT_DIR/caddy-smoke-commands.sh"
  {
    printf '#!/usr/bin/env bash\n'
    printf 'set -euo pipefail\n\n'
    printf '# Generated public-route smoke commands only. Review before running; no cutover is performed here.\n'
    if [ -n "$CADDY_HOST" ]; then
      printf 'ssh %q %q\n' "$CADDY_HOST" 'caddy validate --config /etc/caddy/Caddyfile'
      printf 'ssh %q %q\n' "$CADDY_HOST" 'systemctl status caddy --no-pager'
    else
      printf '# Set CADDY_HOST to include SSH caddy validate/status commands.\n'
    fi
    if [ -n "$PUBLIC_BASE_URL" ]; then
      printf 'curl -fsS %q | tee public-health.json\n' "$PUBLIC_BASE_URL/health"
      printf 'curl -fsS %q | tee public-matches.json\n' "$PUBLIC_BASE_URL/matches"
      printf 'curl -fsS %q | tee public-rich-cnt-tokens.json\n' "$PUBLIC_BASE_URL/rich/cnt/tokens?limit=0"
      printf 'curl -fsS %q | tee public-rich-dex-pools.json\n' "$PUBLIC_BASE_URL/rich/dex/pools"
      printf 'curl -fsS -H %q -d %q %q | tee public-utxorpc-readtip.json\n' \
        'Content-Type: application/json' \
        '{}' \
        "$PUBLIC_BASE_URL/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip"
      printf 'curl -fsS -H %q -d %q %q | tee public-ogmios-tip.json\n' \
        'Content-Type: application/json' \
        '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"preview-lsm-smoke"}' \
        "$PUBLIC_BASE_URL/ogmios"
    else
      printf '# Set PUBLIC_BASE_URL to include public curl smoke commands.\n'
    fi
  } >"$out"
  chmod +x "$out"
  log "Wrote public-route Caddy smoke commands to $out"
}

start_build_service() {
  mkdir_out
  local out="$OUT_DIR/build-service-start.txt"
  {
    printf 'service=%s\n' "$BUILD_SERVICE"
    printf 'command=sudo systemctl start %s\n' "$BUILD_SERVICE"
    printf 'timestamp=%s\n' "$(date -u +%FT%TZ)"
  } >"$out"
  log "Starting explicit build service with sudo: $BUILD_SERVICE"
  sudo systemctl start "$BUILD_SERVICE"
}

write_report_index() {
  mkdir_out
  local index="$OUT_DIR/README.md"
  {
    printf '# Preview LSM Smoke Report\n\n'
    printf "%s\n" "- timestamp: \`$TIMESTAMP\`"
    printf "%s\n" "- network: \`$NETWORK\`"
    printf "%s\n" "- LSM dir: \`$LSM_DIR\`"
    printf "%s\n" "- ImmutableDB: \`$IMMUTABLEDB\`"
    printf "%s\n\n" "- report dir: \`$OUT_DIR\`"
    printf '## Artifacts\n\n'
    find "$OUT_DIR" -maxdepth 2 -type f | sort | sed "s#^$OUT_DIR/#- #"
  } >"$index"
}

run_all() {
  inspect_generation
  smoke_direct
  if [ "$SNAPSHOT_ENABLED" = "1" ]; then
    compare_snapshot
  fi
  caddy_commands
  write_report_index
}

cmd="${1:-all}"
case "$cmd" in
  all) run_all ;;
  inspect-generation) inspect_generation; write_report_index ;;
  smoke-direct) smoke_direct ;;
  compare-snapshot) compare_snapshot ;;
  start-lsm) start_lsm ;;
  start-snapshot) start_snapshot ;;
  restart-lsm) restart_lsm ;;
  wait-live-follow) wait_live_follow ;;
  rollback-template) rollback_template ;;
  caddy-commands) caddy_commands; write_report_index ;;
  start-build-service) start_build_service; write_report_index ;;
  help|-h|--help) usage ;;
  *) usage >&2; die "unknown command: $cmd" ;;
esac
