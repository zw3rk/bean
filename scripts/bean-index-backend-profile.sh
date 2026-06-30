#!/usr/bin/env bash
#
# Compare bean-index LSM and RocksDB backends on the same settled chain store.
#
# Safe defaults:
# - report artifacts stay under lode/reports
# - runtime surfaces bind to 127.0.0.1
# - no public URL is probed
# - load is bounded and /matches is skipped unless MATCHES_PATH is explicitly set
# shellcheck disable=SC2016,SC2129
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

ts_utc() { date -u +"%Y%m%dT%H%M%SZ"; }
date_utc() { date -u +"%Y-%m-%dT%H:%M:%SZ"; }

NETWORK="${NETWORK:-preview}"
RUN_ID="${RUN_ID:-$(ts_utc)}"
REPORT_ROOT="${REPORT_ROOT:-$ROOT/lode/reports/bean-index-backend-profile}"
OUT_DIR="${OUT_DIR:-$REPORT_ROOT/$RUN_ID}"
REPORT_FILE="${REPORT_FILE:-$ROOT/lode/reports/$(date -u +%Y-%m-%d)-bean-index-rocksdb-lsm-profile.md}"
ALLOW_OUTSIDE_LODE_REPORT="${ALLOW_OUTSIDE_LODE_REPORT:-0}"
SOURCE_BRANCH="${SOURCE_BRANCH:-}"
SOURCE_COMMIT="${SOURCE_COMMIT:-}"

IMMUTABLEDB="${IMMUTABLEDB:-/srv/bean-index/fg/$NETWORK-fg.db}"
LSM_DIR="${LSM_DIR:-/srv/bean-index/lsm/$NETWORK/current}"
ROCKSDB_DIR="${ROCKSDB_DIR:-/srv/bean-index/rocksdb/$NETWORK/$RUN_ID}"
COLD_LSM_DIR="${COLD_LSM_DIR:-$OUT_DIR/cold/lsm-build}"

LSM_KUPO_PORT="${LSM_KUPO_PORT:-1542}"
LSM_OGMIOS_PORT="${LSM_OGMIOS_PORT:-1537}"
LSM_OGMIOS_WS_PORT="${LSM_OGMIOS_WS_PORT:-1538}"
LSM_UTXORPC_PORT="${LSM_UTXORPC_PORT:-50151}"
LSM_RICH_PORT="${LSM_RICH_PORT:-1543}"

ROCKSDB_KUPO_PORT="${ROCKSDB_KUPO_PORT:-1742}"
ROCKSDB_OGMIOS_PORT="${ROCKSDB_OGMIOS_PORT:-1737}"
ROCKSDB_OGMIOS_WS_PORT="${ROCKSDB_OGMIOS_WS_PORT:-1738}"
ROCKSDB_UTXORPC_PORT="${ROCKSDB_UTXORPC_PORT:-50171}"
ROCKSDB_RICH_PORT="${ROCKSDB_RICH_PORT:-1743}"

BIND_HOST="${BIND_HOST:-127.0.0.1}"
TARGET_HOST="${TARGET_HOST:-127.0.0.1}"
RELAY_HOST="${RELAY_HOST:-}"
RELAY_PORT="${RELAY_PORT:-3001}"
case "$NETWORK" in
  preview) DEFAULT_RELAY_MAGIC=2 ;;
  preprod) DEFAULT_RELAY_MAGIC=1 ;;
  mainnet) DEFAULT_RELAY_MAGIC=764824073 ;;
  *) DEFAULT_RELAY_MAGIC="${RELAY_MAGIC:-2}" ;;
esac
RELAY_MAGIC="${RELAY_MAGIC:-$DEFAULT_RELAY_MAGIC}"

BEAN_INDEX_BIN="${BEAN_INDEX_BIN:-$ROOT/bean-index/build/install/bean-index/bin/bean-index}"
if [ -z "${GRADLE_BIN:-}" ]; then
  if [ -x "$ROOT/gradlew" ]; then
    GRADLE_BIN="$ROOT/gradlew"
  else
    GRADLE_BIN="gradle"
  fi
fi
BEAN_JAVA_OPTS="${BEAN_JAVA_OPTS:-}"
JAVA_OPTS="${JAVA_OPTS:-}"
PROFILE_JAVA_OPTS_EXTRA="${PROFILE_JAVA_OPTS_EXTRA:-}"
ALLOW_GRADLE_FALLBACK="${ALLOW_GRADLE_FALLBACK:-0}"
SKIP_BUILD="${SKIP_BUILD:-0}"

SKIP_COLD="${SKIP_COLD:-0}"
SKIP_LSM_COLD="${SKIP_LSM_COLD:-0}"
RUN_OPEN_PREFLIGHT="${RUN_OPEN_PREFLIGHT:-1}"
PREFLIGHT_REQUIRE_DATA="${PREFLIGHT_REQUIRE_DATA:-1}"
PREFLIGHT_REQUIRE_FREE_PORTS="${PREFLIGHT_REQUIRE_FREE_PORTS:-1}"
ALLOW_EXISTING_ROCKSDB_DIR="${ALLOW_EXISTING_ROCKSDB_DIR:-0}"
TIME_BIN="${TIME_BIN:-}"

WAIT_TIMEOUT="${WAIT_TIMEOUT:-180}"
WAIT_INTERVAL="${WAIT_INTERVAL:-2}"
SHUTDOWN_TIMEOUT="${SHUTDOWN_TIMEOUT:-30}"
PORT_DRAIN_TIMEOUT="${PORT_DRAIN_TIMEOUT:-30}"
RSS_INTERVAL="${RSS_INTERVAL:-5}"
CURL_CONNECT_TIMEOUT="${CURL_CONNECT_TIMEOUT:-3}"
CURL_TIMEOUT="${CURL_TIMEOUT:-30}"
WARMUP_SECONDS="${WARMUP_SECONDS:-60}"
LOAD_DURATION="${LOAD_DURATION:-120}"
LOAD_CONCURRENCY_LEVELS="${LOAD_CONCURRENCY_LEVELS:-1 4 8 16 32}"
PROFILE_ORDER="${PROFILE_ORDER:-lsm rocksdb rocksdb lsm}"
MATCHES_PATH="${MATCHES_PATH:-}"
LOAD_MAX_REQUESTS_PER_WORKER="${LOAD_MAX_REQUESTS_PER_WORKER:-0}"

PUBLIC_BASE_URL="${PUBLIC_BASE_URL:-}"
ALLOW_PUBLIC_URL_LOAD="${ALLOW_PUBLIC_URL_LOAD:-0}"

LSM_EXTRA_ARGS="${LSM_EXTRA_ARGS:-}"
ROCKSDB_EXTRA_ARGS="${ROCKSDB_EXTRA_ARGS:-}"

usage() {
  cat <<'EOF'
Usage:
  scripts/bean-index-backend-profile.sh [command]

Commands:
  profile              Build, preflight, run cold/reopen/load profile, and write the audit report.
  plan                 Write planned LSM/RocksDB runtime commands, route set, and env evidence only.
  preflight            Check local prerequisites and LSM manifest/projection bundle shape.
  build                Run :bean-index:installDist.
  write-report         Write the Markdown report from an existing OUT_DIR.
  stop-started-runtimes
                       Stop runtime PIDs captured under OUT_DIR/runtime.
  help                 Show this help.

Important environment:
  NETWORK              Default: preview.
  IMMUTABLEDB          Default: /srv/bean-index/fg/$NETWORK-fg.db.
  LSM_DIR              Default: /srv/bean-index/lsm/$NETWORK/current.
  ROCKSDB_DIR          Default: /srv/bean-index/rocksdb/$NETWORK/$RUN_ID.
  OUT_DIR              Default: lode/reports/bean-index-backend-profile/$RUN_ID.
  BIND_HOST            Runtime bind host. Default: 127.0.0.1.
  MATCHES_PATH         Optional bounded /matches path. Empty by default; full /matches is not loaded.
  LOAD_DURATION        Seconds per concurrency profile. Default: 120.
  LOAD_CONCURRENCY_LEVELS
                       Space-separated concurrency levels. Default: "1 4 8 16 32".
  PROFILE_ORDER        Reopen order. Default: "lsm rocksdb rocksdb lsm".
  SKIP_BUILD=1         Reuse an existing BEAN_INDEX_BIN.
  SKIP_COLD=1          Skip cold construction passes.
  PORT_DRAIN_TIMEOUT   Seconds to wait for backend ports to close between passes. Default: 30.
EOF
}

log() { printf '[bean-index-backend-profile] %s\n' "$*" >&2; }
warn() { printf '[bean-index-backend-profile] WARN: %s\n' "$*" >&2; }
die() { printf '[bean-index-backend-profile] ERROR: %s\n' "$*" >&2; exit 1; }
has_cmd() { command -v "$1" >/dev/null 2>&1; }

has_executable() {
  local cmd="$1"
  if [[ "$cmd" = */* ]]; then
    [ -x "$cmd" ]
  else
    has_cmd "$cmd"
  fi
}

mkdir_out() {
  mkdir -p "$OUT_DIR"
}

quote_words() {
  local first=1 word
  for word in "$@"; do
    if [ "$first" -eq 0 ]; then
      printf ' '
    fi
    printf '%q' "$word"
    first=0
  done
  printf '\n'
}

sha256_file() {
  if has_cmd sha256sum; then
    sha256sum "$1" | awk '{print $1}'
  elif has_cmd shasum; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    printf 'unavailable'
  fi
}

du_bytes() {
  local path="$1"
  if [ ! -e "$path" ]; then
    printf '0'
    return
  fi
  if du -sk "$path" >/dev/null 2>&1; then
    du -sk "$path" | awk '{print $1 * 1024}'
  else
    printf '0'
  fi
}

du_human() {
  local path="$1"
  if [ -e "$path" ]; then
    du -sh "$path" 2>/dev/null | awk '{print $1}'
  else
    printf 'missing'
  fi
}

file_bytes() {
  local path="$1"
  if [ -f "$path" ]; then
    wc -c <"$path" | tr -d ' '
  else
    printf '0'
  fi
}

prop_value() {
  local file="$1" key="$2"
  awk -F= -v k="$key" '$1 == k {print substr($0, index($0, "=") + 1)}' "$file" | tail -n 1
}

ensure_lode_report_path() {
  local path="$1"
  case "$path" in
    "$ROOT/lode/reports"/*) return 0 ;;
  esac
  [ "$ALLOW_OUTSIDE_LODE_REPORT" = "1" ] || die "$path is outside $ROOT/lode/reports"
}

check_no_public_load() {
  if [ -n "$PUBLIC_BASE_URL" ] && [ "$ALLOW_PUBLIC_URL_LOAD" != "1" ]; then
    die "PUBLIC_BASE_URL is set, but this harness does not load public URLs by default"
  fi
}

rocksdb_version() {
  awk -F: '/org\.rocksdb:rocksdbjni/ {gsub(/[")]/, "", $3); print $3; found=1} END {if (!found) print "unknown"}' \
    bean-index/build.gradle.kts
}

write_environment() {
  mkdir_out
  local out="$OUT_DIR/environment.properties"
  {
    printf 'run_id=%s\n' "$RUN_ID"
    printf 'captured_at_utc=%s\n' "$(date_utc)"
    printf 'root=%s\n' "$ROOT"
    printf 'out_dir=%s\n' "$OUT_DIR"
    printf 'report_file=%s\n' "$REPORT_FILE"
    printf 'branch=%s\n' "${SOURCE_BRANCH:-$(git rev-parse --abbrev-ref HEAD 2>/dev/null || printf unknown)}"
    printf 'commit=%s\n' "${SOURCE_COMMIT:-$(git rev-parse HEAD 2>/dev/null || printf unknown)}"
    printf 'network=%s\n' "$NETWORK"
    printf 'immutabledb=%s\n' "$IMMUTABLEDB"
    printf 'lsm_dir=%s\n' "$LSM_DIR"
    printf 'rocksdb_dir=%s\n' "$ROCKSDB_DIR"
    printf 'cold_lsm_dir=%s\n' "$COLD_LSM_DIR"
    printf 'bind_host=%s\n' "$BIND_HOST"
    printf 'target_host=%s\n' "$TARGET_HOST"
    printf 'bean_index_bin=%s\n' "$BEAN_INDEX_BIN"
    printf 'rocksdbjni.version=%s\n' "$(rocksdb_version)"
    printf 'os=%s\n' "$(uname -a)"
    if has_cmd sysctl; then
      printf 'cpu=%s\n' "$(sysctl -n machdep.cpu.brand_string 2>/dev/null || sysctl -n hw.model 2>/dev/null || printf unknown)"
      printf 'ram_bytes=%s\n' "$(sysctl -n hw.memsize 2>/dev/null || printf unknown)"
    elif [ -r /proc/cpuinfo ]; then
      printf 'cpu=%s\n' "$(awk -F: '/model name/ {gsub(/^ /, "", $2); print $2; exit}' /proc/cpuinfo)"
      printf 'ram_bytes=%s\n' "$(awk '/MemTotal/ {print $2 * 1024}' /proc/meminfo 2>/dev/null || printf unknown)"
    else
      printf 'cpu=unknown\nram_bytes=unknown\n'
    fi
    printf 'disk_root=%s\n' "$(df -h "$ROOT" 2>/dev/null | tail -n 1 | tr -s ' ')"
    printf 'java_version<<EOF\n'
    java -version 2>&1 || true
    printf 'EOF\n'
    printf 'load_duration=%s\n' "$LOAD_DURATION"
    printf 'load_concurrency_levels=%s\n' "$LOAD_CONCURRENCY_LEVELS"
    printf 'warmup_seconds=%s\n' "$WARMUP_SECONDS"
    printf 'matches_path=%s\n' "$MATCHES_PATH"
    printf 'profile_order=%s\n' "$PROFILE_ORDER"
    printf 'skip_build=%s\n' "$SKIP_BUILD"
    printf 'skip_cold=%s\n' "$SKIP_COLD"
    printf 'skip_lsm_cold=%s\n' "$SKIP_LSM_COLD"
  } >"$out"
}

append_disk_snapshot() {
  mkdir_out
  local stage="$1" out="$OUT_DIR/disk-footprint.tsv"
  if [ ! -f "$out" ]; then
    printf 'stage\tpath\tbytes\thuman\n' >"$out"
  fi
  printf '%s\t%s\t%s\t%s\n' "$stage" "$LSM_DIR" "$(du_bytes "$LSM_DIR")" "$(du_human "$LSM_DIR")" >>"$out"
  printf '%s\t%s\t%s\t%s\n' "$stage" "$ROCKSDB_DIR" "$(du_bytes "$ROCKSDB_DIR")" "$(du_human "$ROCKSDB_DIR")" >>"$out"
  printf '%s\t%s\t%s\t%s\n' "$stage" "$COLD_LSM_DIR" "$(du_bytes "$COLD_LSM_DIR")" "$(du_human "$COLD_LSM_DIR")" >>"$out"
}

build_dist() {
  if [ "$SKIP_BUILD" = "1" ]; then
    log "Skipping Gradle build because SKIP_BUILD=1"
    return 0
  fi
  has_executable "$GRADLE_BIN" || die "missing Gradle executable: $GRADLE_BIN"
  log "Building bean-index installDist"
  "$GRADLE_BIN" --no-daemon :bean-index:installDist
}

preflight_require_cmd() {
  local cmd="$1" out="$2"
  if has_cmd "$cmd"; then
    printf 'PASS\tcommand\t%s\t%s\n' "$cmd" "$(command -v "$cmd")" >>"$out"
  else
    printf 'FAIL\tcommand\t%s\tnot-found\n' "$cmd" >>"$out"
    PREFLIGHT_FAIL=1
  fi
}

check_port_free() {
  local port="$1" out="$2"
  if [ "$port" = "0" ]; then
    return 0
  fi
  if port_is_open "$port"; then
    printf 'FAIL\tport\t%s\talready-listening\n' "$port" >>"$out"
    PREFLIGHT_FAIL=1
  else
    printf 'PASS\tport\t%s\tfree-or-unchecked\n' "$port" >>"$out"
  fi
}

verify_projection_bundle() {
  local manifest="$1" projection_dir="$2" out="$3" props="$4"
  local fail=0 count base_slot base_hash i prefix name path expected actual tip_slot tip_hash file
  : >"$out"
  if [ ! -f "$manifest" ]; then
    printf 'verdict=fail\nreason=missing-manifest\nmanifest=%s\n' "$manifest" >"$props"
    return 1
  fi
  count="$(prop_value "$manifest" projection.count)"
  base_slot="$(prop_value "$manifest" tipSlot)"
  base_hash="$(prop_value "$manifest" tipHash)"
  if ! [[ "$count" =~ ^[0-9]+$ ]] || [ "$count" -le 0 ]; then
    printf 'projection.count\t%s\tfail\tmust-be-positive\n' "${count:-missing}" >>"$out"
    printf 'verdict=fail\nreason=invalid-projection-count\nprojection.count=%s\n' "${count:-}" >"$props"
    return 1
  fi
  for ((i = 0; i < count; i++)); do
    prefix="projection.$i."
    name="$(prop_value "$manifest" "${prefix}name")"
    path="$(prop_value "$manifest" "${prefix}path")"
    expected="$(prop_value "$manifest" "${prefix}sha256")"
    tip_slot="$(prop_value "$manifest" "${prefix}tipSlot")"
    tip_hash="$(prop_value "$manifest" "${prefix}tipHash")"
    if [ -z "$name" ] || [ -z "$path" ] || [ -z "$expected" ]; then
      printf '%s\t%s\tfail\tmissing-fields\n' "$i" "${name:-unknown}" >>"$out"
      fail=1
      continue
    fi
    if [[ "$path" = /* || "$path" = *".."* ]]; then
      printf '%s\t%s\tfail\tunsafe-path:%s\n' "$i" "$name" "$path" >>"$out"
      fail=1
      continue
    fi
    file="$projection_dir/$path"
    if [ ! -s "$file" ]; then
      printf '%s\t%s\tfail\tmissing-or-empty:%s\n' "$i" "$name" "$file" >>"$out"
      fail=1
      continue
    fi
    actual="$(sha256_file "$file")"
    if [ "$actual" != "$expected" ]; then
      printf '%s\t%s\tfail\thash expected=%s actual=%s\n' "$i" "$name" "$expected" "$actual" >>"$out"
      fail=1
      continue
    fi
    if [ "$tip_slot" != "$base_slot" ] || [ "$tip_hash" != "$base_hash" ]; then
      printf '%s\t%s\tfail\ttip expected=%s/%s actual=%s/%s\n' \
        "$i" "$name" "$base_slot" "$base_hash" "$tip_slot" "$tip_hash" >>"$out"
      fail=1
      continue
    fi
    printf '%s\t%s\tpass\t%s\n' "$i" "$name" "$path" >>"$out"
  done
  {
    if [ "$fail" -eq 0 ]; then printf 'verdict=pass\n'; else printf 'verdict=fail\n'; fi
    printf 'projection.count=%s\n' "$count"
    printf 'tipSlot=%s\n' "$base_slot"
    printf 'tipHash=%s\n' "$base_hash"
  } >"$props"
  [ "$fail" -eq 0 ]
}

inspect_lsm_manifest() {
  mkdir_out
  local dir="$OUT_DIR/preflight/lsm"
  local manifest="$LSM_DIR/bean-index-lsm.properties"
  local projection_manifest="$LSM_DIR/projections/bean-index-projections.properties"
  mkdir -p "$dir"
  {
    printf 'lsm_dir=%s\n' "$LSM_DIR"
    printf 'manifest=%s\n' "$manifest"
    printf 'manifest_exists=%s\n' "$([ -f "$manifest" ] && printf true || printf false)"
    printf 'projection_manifest=%s\n' "$projection_manifest"
    printf 'projection_manifest_exists=%s\n' "$([ -f "$projection_manifest" ] && printf true || printf false)"
  } >"$dir/summary.properties"
  if [ -f "$manifest" ]; then
    cp "$manifest" "$dir/bean-index-lsm.properties"
    verify_projection_bundle \
      "$manifest" "$LSM_DIR/projections" "$dir/projection-consistency.tsv" \
      "$dir/projection-consistency.properties" || return 1
  else
    return 1
  fi
  if [ -f "$projection_manifest" ]; then
    cp "$projection_manifest" "$dir/bean-index-projections.properties"
    verify_projection_bundle \
      "$projection_manifest" "$LSM_DIR/projections" "$dir/projection-manifest-consistency.tsv" \
      "$dir/projection-manifest-consistency.properties" || return 1
  else
    return 1
  fi
}

all_profile_ports() {
  printf '%s\n' \
    "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_OGMIOS_WS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT" \
    "$ROCKSDB_KUPO_PORT" "$ROCKSDB_OGMIOS_PORT" "$ROCKSDB_OGMIOS_WS_PORT" "$ROCKSDB_UTXORPC_PORT" "$ROCKSDB_RICH_PORT"
}

port_is_open() {
  local port="$1"
  if [ "$port" = "0" ]; then
    return 1
  fi
  if has_cmd nc; then
    nc -z "$TARGET_HOST" "$port" >/dev/null 2>&1
  else
    ( : >"/dev/tcp/$TARGET_HOST/$port" ) >/dev/null 2>&1
  fi
}

wait_for_backend_ports_free() {
  local label="$1" backend="$2" props="$3" stage="$4"
  local deadline open_ports port
  backend_ports "$backend"
  deadline=$((SECONDS + PORT_DRAIN_TIMEOUT))
  while :; do
    open_ports=""
    for port in "$KUPO_PORT" "$OGMIOS_PORT" "$OGMIOS_WS_PORT" "$UTXORPC_PORT" "$RICH_PORT"; do
      if port_is_open "$port"; then
        open_ports="${open_ports}${open_ports:+,}$port"
      fi
    done
    if [ -z "$open_ports" ]; then
      printf '%s_ports_drained=true\n%s_ports_drained_epoch=%s\n' "$stage" "$stage" "$(date +%s)" >>"$props"
      return 0
    fi
    if [ "$SECONDS" -ge "$deadline" ]; then
      printf '%s_ports_drained=false\n%s_ports_open=%s\n' "$stage" "$stage" "$open_ports" >>"$props"
      warn "$label $stage ports still listening after ${PORT_DRAIN_TIMEOUT}s: $open_ports"
      return 1
    fi
    sleep "$WAIT_INTERVAL"
  done
}

preflight() {
  mkdir_out
  ensure_lode_report_path "$OUT_DIR"
  ensure_lode_report_path "$REPORT_FILE"
  check_no_public_load
  write_environment
  local out="$OUT_DIR/preflight/preflight.tsv"
  mkdir -p "$OUT_DIR/preflight"
  : >"$out"
  PREFLIGHT_FAIL=0
  for cmd in awk sed sort curl ps du git java; do
    preflight_require_cmd "$cmd" "$out"
  done
  if has_cmd jq; then
    printf 'PASS\tcommand\tjq\t%s\n' "$(command -v jq)" >>"$out"
  else
    printf 'WARN\tcommand\tjq\tmissing-json-shapes-will-be-coarse\n' >>"$out"
  fi
  if has_cmd jcmd; then
    printf 'PASS\tcommand\tjcmd\t%s\n' "$(command -v jcmd)" >>"$out"
  else
    printf 'WARN\tcommand\tjcmd\tmissing-native-memory-snapshots\n' >>"$out"
  fi
  if has_cmd jfr; then
    printf 'PASS\tcommand\tjfr\t%s\n' "$(command -v jfr)" >>"$out"
  else
    printf 'WARN\tcommand\tjfr\tmissing-jfr-summary-extraction\n' >>"$out"
  fi
  if [ -x "$BEAN_INDEX_BIN" ]; then
    printf 'PASS\tbean-index-bin\t%s\texecutable\n' "$BEAN_INDEX_BIN" >>"$out"
  elif [ "$ALLOW_GRADLE_FALLBACK" = "1" ] && has_executable "$GRADLE_BIN"; then
    printf 'WARN\tbean-index-bin\t%s\tmissing-using-gradle-fallback\n' "$BEAN_INDEX_BIN" >>"$out"
  else
    printf 'FAIL\tbean-index-bin\t%s\tnot-executable\n' "$BEAN_INDEX_BIN" >>"$out"
    PREFLIGHT_FAIL=1
  fi
  if [ "$PREFLIGHT_REQUIRE_DATA" = "1" ]; then
    if [ -d "$IMMUTABLEDB" ]; then
      printf 'PASS\timmutabledb\t%s\texists\n' "$IMMUTABLEDB" >>"$out"
    else
      printf 'FAIL\timmutabledb\t%s\tmissing\n' "$IMMUTABLEDB" >>"$out"
      PREFLIGHT_FAIL=1
    fi
    if inspect_lsm_manifest; then
      printf 'PASS\tlsm-manifest\t%s\tvalid\n' "$LSM_DIR" >>"$out"
    else
      printf 'FAIL\tlsm-manifest\t%s\tinvalid\n' "$LSM_DIR" >>"$out"
      PREFLIGHT_FAIL=1
    fi
  else
    printf 'WARN\tdata-prerequisites\tPREFLIGHT_REQUIRE_DATA=0\tskipped\n' >>"$out"
  fi
  if [ "$PREFLIGHT_REQUIRE_FREE_PORTS" = "1" ]; then
    while IFS= read -r port; do
      check_port_free "$port" "$out"
    done <<EOF
$(all_profile_ports)
EOF
  fi
  append_disk_snapshot preflight
  if [ "$PREFLIGHT_FAIL" -ne 0 ]; then
    die "preflight failed; see $out"
  fi
  run_open_preflight
  log "Preflight passed"
}

backend_ports() {
  local backend="$1"
  case "$backend" in
    lsm)
      KUPO_PORT="$LSM_KUPO_PORT"
      OGMIOS_PORT="$LSM_OGMIOS_PORT"
      OGMIOS_WS_PORT="$LSM_OGMIOS_WS_PORT"
      UTXORPC_PORT="$LSM_UTXORPC_PORT"
      RICH_PORT="$LSM_RICH_PORT"
      ;;
    rocksdb)
      KUPO_PORT="$ROCKSDB_KUPO_PORT"
      OGMIOS_PORT="$ROCKSDB_OGMIOS_PORT"
      OGMIOS_WS_PORT="$ROCKSDB_OGMIOS_WS_PORT"
      UTXORPC_PORT="$ROCKSDB_UTXORPC_PORT"
      RICH_PORT="$ROCKSDB_RICH_PORT"
      ;;
    *) die "unknown backend: $backend" ;;
  esac
}

split_extra_args() {
  local extra="$1"
  EXTRA_WORDS=()
  if [ -n "$extra" ]; then
    # shellcheck disable=SC2206
    EXTRA_WORDS=($extra)
  fi
}

build_index_args() {
  local backend="$1" include_immutable="$2" lsm_dir="$3" rocksdb_dir="$4"
  backend_ports "$backend"
  INDEX_ARGS=(
    "--backend=$backend"
    "--network=$NETWORK"
    "--bind-host=$BIND_HOST"
    "--kupo-port=$KUPO_PORT"
    "--ogmios-port=$OGMIOS_PORT"
    "--ogmios-ws-port=$OGMIOS_WS_PORT"
    "--utxorpc-port=$UTXORPC_PORT"
    "--rich-port=$RICH_PORT"
  )
  if [ "$backend" = "lsm" ]; then
    INDEX_ARGS+=("--lsm-dir=$lsm_dir")
    split_extra_args "$LSM_EXTRA_ARGS"
    INDEX_ARGS+=("${EXTRA_WORDS[@]}")
  else
    INDEX_ARGS+=("--rocksdb-dir=$rocksdb_dir")
    split_extra_args "$ROCKSDB_EXTRA_ARGS"
    INDEX_ARGS+=("${EXTRA_WORDS[@]}")
  fi
  if [ "$include_immutable" = "1" ]; then
    INDEX_ARGS+=("--immutabledb=$IMMUTABLEDB")
  fi
  if [ -n "$RELAY_HOST" ]; then
    INDEX_ARGS+=("--relay-host=$RELAY_HOST" "--relay-port=$RELAY_PORT" "--relay-magic=$RELAY_MAGIC")
  fi
}

build_lsm_build_args() {
  INDEX_ARGS=(
    "--backend=lsm"
    "--build"
    "--lsm-dir=$COLD_LSM_DIR"
    "--immutabledb=$IMMUTABLEDB"
    "--network=$NETWORK"
  )
}

build_runtime_command() {
  RUNTIME_CMD=()
  if [ -x "$BEAN_INDEX_BIN" ]; then
    RUNTIME_CMD=("$BEAN_INDEX_BIN" "${INDEX_ARGS[@]}")
  elif [ "$ALLOW_GRADLE_FALLBACK" = "1" ] && has_executable "$GRADLE_BIN"; then
    RUNTIME_CMD=("$GRADLE_BIN" --no-daemon :bean-index:indexServe "-PindexArgs=${INDEX_ARGS[*]}")
  else
    die "no executable BEAN_INDEX_BIN at $BEAN_INDEX_BIN"
  fi
}

profile_java_opts() {
  local label="$1" runtime_dir="$2"
  printf '%s' "-XX:NativeMemoryTracking=summary -XX:StartFlightRecording=settings=profile,filename=$runtime_dir/$label.jfr,dumponexit=true,name=bean-index,maxsize=1024m -Xlog:gc*:file=$runtime_dir/$label-gc.log"
  if [ -n "$PROFILE_JAVA_OPTS_EXTRA" ]; then
    printf ' %s' "$PROFILE_JAVA_OPTS_EXTRA"
  fi
}

write_command_evidence() {
  local label="$1" runtime_dir="$2" command_file="$3" env_file="$4"
  local opts bean_opts java_opts
  opts="$(profile_java_opts "$label" "$runtime_dir")"
  bean_opts="${BEAN_JAVA_OPTS}${BEAN_JAVA_OPTS:+ }$opts"
  java_opts="${JAVA_OPTS}${JAVA_OPTS:+ }$opts"
  {
    printf 'label=%s\n' "$label"
    printf 'bean_java_opts=%s\n' "$bean_opts"
    printf 'java_opts=%s\n' "$java_opts"
    printf 'ld_library_path=%s\n' "${LD_LIBRARY_PATH:-}"
    printf 'bind_host=%s\n' "$BIND_HOST"
    printf 'target_host=%s\n' "$TARGET_HOST"
  } >"$env_file"
  quote_words env "BEAN_JAVA_OPTS=$bean_opts" "JAVA_OPTS=$java_opts" \
    "LD_LIBRARY_PATH=${LD_LIBRARY_PATH:-}" "${RUNTIME_CMD[@]}" >"$command_file"
}

write_plan() {
  mkdir_out
  write_environment
  local runtime_dir="$OUT_DIR/runtime"
  mkdir -p "$runtime_dir"
  build_index_args lsm 1 "$LSM_DIR" "$ROCKSDB_DIR"
  build_runtime_command
  write_command_evidence planned-lsm "$runtime_dir" "$runtime_dir/planned-lsm.command" "$runtime_dir/planned-lsm.environment.properties"
  build_index_args rocksdb 1 "$LSM_DIR" "$ROCKSDB_DIR"
  build_runtime_command
  write_command_evidence planned-rocksdb "$runtime_dir" "$runtime_dir/planned-rocksdb.command" "$runtime_dir/planned-rocksdb.environment.properties"
  write_routes lsm "$OUT_DIR/load/planned-lsm-routes.tsv"
  write_routes rocksdb "$OUT_DIR/load/planned-rocksdb-routes.tsv"
  log "Wrote planned commands under $runtime_dir"
}

wait_for_health() {
  local label="$1" port="$2" start="$3" out="$4"
  local deadline status
  deadline=$((SECONDS + WAIT_TIMEOUT))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if ! kill -0 "$RUNTIME_PID" >/dev/null 2>&1; then
      printf 'health_verdict=fail\nhealth_reason=process-exited\n' >>"$out"
      return 1
    fi
    set +e
    status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time 5 \
      -o /dev/null -w '%{http_code}' "http://$TARGET_HOST:$port/health" 2>/dev/null)"
    set -e
    if [ "$status" = "200" ]; then
      printf 'health_verdict=pass\nhealth_epoch=%s\nhealth_seconds=%s\n' \
        "$(date +%s)" "$(( $(date +%s) - start ))" >>"$out"
      log "$label health is ready on port $port"
      return 0
    fi
    sleep "$WAIT_INTERVAL"
  done
  printf 'health_verdict=fail\nhealth_reason=timeout\n' >>"$out"
  return 1
}

wait_for_log_pattern() {
  local label="$1" log_file="$2" pattern="$3" start="$4" out="$5" timeout="$6"
  local deadline
  deadline=$((SECONDS + timeout))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if grep -E "$pattern" "$log_file" >/dev/null 2>&1; then
      printf '%s_epoch=%s\n%s_seconds=%s\n' "$label" "$(date +%s)" "$label" "$(( $(date +%s) - start ))" >>"$out"
      return 0
    fi
    if [ -n "${RUNTIME_PID:-}" ] && ! kill -0 "$RUNTIME_PID" >/dev/null 2>&1; then
      return 1
    fi
    sleep "$WAIT_INTERVAL"
  done
  return 1
}

sample_rss() {
  local pid="$1" out="$2" start="$3"
  printf 'epoch\telapsed_sec\trss_kb\tpcpu\n' >"$out"
  while kill -0 "$pid" >/dev/null 2>&1; do
    local now rss pcpu
    now="$(date +%s)"
    rss="$(ps -o rss= -p "$pid" 2>/dev/null | awk '{print $1}')"
    pcpu="$(ps -o %cpu= -p "$pid" 2>/dev/null | awk '{print $1}')"
    printf '%s\t%s\t%s\t%s\n' "$now" "$((now - start))" "${rss:-0}" "${pcpu:-0}" >>"$out"
    sleep "$RSS_INTERVAL" || true
  done
}

start_sampler() {
  local pid="$1" label="$2" runtime_dir="$3" start="$4"
  sample_rss "$pid" "$runtime_dir/$label-rss.tsv" "$start" &
  printf '%s\n' "$!" >"$runtime_dir/$label-rss-sampler.pid"
}

capture_jcmd() {
  local pid="$1" label="$2" runtime_dir="$3" stage="$4"
  if has_cmd jcmd && kill -0 "$pid" >/dev/null 2>&1; then
    jcmd "$pid" VM.native_memory summary >"$runtime_dir/$label-$stage-native-memory.txt" 2>&1 || true
  fi
}

dump_jfr() {
  local pid="$1" label="$2" runtime_dir="$3"
  if has_cmd jcmd && kill -0 "$pid" >/dev/null 2>&1; then
    jcmd "$pid" JFR.dump name=bean-index filename="$runtime_dir/$label.jfr" >/dev/null 2>&1 || true
  fi
}

extract_jfr() {
  local label="$1" runtime_dir="$2" file
  file="$runtime_dir/$label.jfr"
  if [ -s "$file" ] && has_cmd jfr; then
    jfr summary "$file" >"$runtime_dir/$label-jfr-summary.txt" 2>&1 || true
    jfr view hot-methods "$file" >"$runtime_dir/$label-jfr-hot-methods.txt" 2>&1 || true
    jfr view allocation-by-class "$file" >"$runtime_dir/$label-jfr-allocation-by-class.txt" 2>&1 || true
  fi
}

start_backend_runtime() {
  local label="$1" backend="$2" phase="$3" include_immutable="$4" lsm_dir="$5" rocksdb_dir="$6"
  local runtime_dir="$OUT_DIR/runtime/$label" log_file pid_file cmd_file env_file props start
  backend_ports "$backend"
  mkdir -p "$runtime_dir"
  log_file="$runtime_dir/$label.log"
  pid_file="$runtime_dir/$label.pid"
  cmd_file="$runtime_dir/$label.command"
  env_file="$runtime_dir/$label.environment.properties"
  props="$runtime_dir/$label.properties"
  build_index_args "$backend" "$include_immutable" "$lsm_dir" "$rocksdb_dir"
  build_runtime_command
  write_command_evidence "$label" "$runtime_dir" "$cmd_file" "$env_file"
  start="$(date +%s)"
  {
    printf 'label=%s\nbackend=%s\nphase=%s\nstart_epoch=%s\n' "$label" "$backend" "$phase" "$start"
    printf 'kupo_port=%s\nogmios_port=%s\nogmios_ws_port=%s\nutxorpc_port=%s\nrich_port=%s\n' \
      "$KUPO_PORT" "$OGMIOS_PORT" "$OGMIOS_WS_PORT" "$UTXORPC_PORT" "$RICH_PORT"
  } >"$props"
  wait_for_backend_ports_free "$label" "$backend" "$props" prestart
  local opts bean_opts java_opts
  opts="$(profile_java_opts "$label" "$runtime_dir")"
  bean_opts="${BEAN_JAVA_OPTS}${BEAN_JAVA_OPTS:+ }$opts"
  java_opts="${JAVA_OPTS}${JAVA_OPTS:+ }$opts"
  log "Starting $label ($backend); log: $log_file"
  nohup env "BEAN_JAVA_OPTS=$bean_opts" "JAVA_OPTS=$java_opts" \
    "LD_LIBRARY_PATH=${LD_LIBRARY_PATH:-}" "${RUNTIME_CMD[@]}" \
    >"$log_file" 2>&1 < /dev/null &
  RUNTIME_PID="$!"
  printf '%s\n' "$RUNTIME_PID" >"$pid_file"
  printf 'pid=%s\n' "$RUNTIME_PID" >>"$props"
  start_sampler "$RUNTIME_PID" "$label" "$runtime_dir" "$start"
  wait_for_health "$label" "$KUPO_PORT" "$start" "$props"
  capture_jcmd "$RUNTIME_PID" "$label" "$runtime_dir" startup
}

stop_runtime() {
  local label="$1" runtime_dir="$OUT_DIR/runtime/$1" pid_file pid sampler deadline props backend
  pid_file="$runtime_dir/$label.pid"
  [ -f "$pid_file" ] || return 0
  props="$runtime_dir/$label.properties"
  backend="$(prop_value "$props" backend || true)"
  pid="$(cat "$pid_file")"
  if kill -0 "$pid" >/dev/null 2>&1; then
    capture_jcmd "$pid" "$label" "$runtime_dir" shutdown
    dump_jfr "$pid" "$label" "$runtime_dir"
    kill "$pid" >/dev/null 2>&1 || true
    deadline=$((SECONDS + SHUTDOWN_TIMEOUT))
    while kill -0 "$pid" >/dev/null 2>&1 && [ "$SECONDS" -lt "$deadline" ]; do
      sleep 1
    done
    if kill -0 "$pid" >/dev/null 2>&1; then
      kill -9 "$pid" >/dev/null 2>&1 || true
    fi
  fi
  if [ -f "$runtime_dir/$label-rss-sampler.pid" ]; then
    sampler="$(cat "$runtime_dir/$label-rss-sampler.pid")"
    kill "$sampler" >/dev/null 2>&1 || true
    wait "$sampler" 2>/dev/null || true
  fi
  extract_jfr "$label" "$runtime_dir"
  if [ -n "$backend" ]; then
    wait_for_backend_ports_free "$label" "$backend" "$props" poststop || true
  fi
}

stop_started_runtimes() {
  local file label
  find "$OUT_DIR/runtime" -name '*.pid' -type f 2>/dev/null | while IFS= read -r file; do
    label="$(basename "$file" .pid)"
    stop_runtime "$label"
  done
}

fresh_dir_guard() {
  local dir="$1" name="$2"
  if [ -e "$dir" ] && [ "$(find "$dir" -mindepth 1 -maxdepth 1 2>/dev/null | wc -l | tr -d ' ')" != "0" ]; then
    if [ "$ALLOW_EXISTING_ROCKSDB_DIR" = "1" ]; then
      warn "$name directory is not empty: $dir"
    else
      die "$name directory must be empty for a fresh profile: $dir"
    fi
  fi
  mkdir -p "$dir"
}

parse_time_max_rss_kb() {
  local file="$1"
  awk '
    /maximum resident set size/ {print $1; found=1}
    /Maximum resident set size/ {print $6; found=1}
    END {if (!found) print "unknown"}
  ' "$file" | tail -n 1
}

run_lsm_cold_build() {
  local dir="$OUT_DIR/cold/lsm" log_file time_file cmd_file env_file start end rc opts bean_opts java_opts
  local resolved_time_bin
  mkdir -p "$dir"
  fresh_dir_guard "$COLD_LSM_DIR" "cold LSM"
  build_lsm_build_args
  build_runtime_command
  cmd_file="$dir/cold-lsm.command"
  env_file="$dir/cold-lsm.environment.properties"
  write_command_evidence cold-lsm "$dir" "$cmd_file" "$env_file"
  log_file="$dir/cold-lsm.log"
  time_file="$dir/cold-lsm.time.txt"
  opts="$(profile_java_opts cold-lsm "$dir")"
  bean_opts="${BEAN_JAVA_OPTS}${BEAN_JAVA_OPTS:+ }$opts"
  java_opts="${JAVA_OPTS}${JAVA_OPTS:+ }$opts"
  log "Running cold LSM build into $COLD_LSM_DIR"
  if [ -n "$TIME_BIN" ]; then
    resolved_time_bin="$TIME_BIN"
  elif [ "$(uname -s)" = "Darwin" ]; then
    resolved_time_bin="/usr/bin/time"
  else
    resolved_time_bin="$(type -P time || true)"
    [ -n "$resolved_time_bin" ] || resolved_time_bin="/usr/bin/time"
  fi
  [ -x "$resolved_time_bin" ] || die "time executable not found; set TIME_BIN=<path>"
  start="$(date +%s)"
  set +e
  if [ "$(uname -s)" = "Darwin" ]; then
    "$resolved_time_bin" -l env "BEAN_JAVA_OPTS=$bean_opts" "JAVA_OPTS=$java_opts" \
      "LD_LIBRARY_PATH=${LD_LIBRARY_PATH:-}" "${RUNTIME_CMD[@]}" \
      >"$log_file" 2>"$time_file"
  else
    "$resolved_time_bin" -v env "BEAN_JAVA_OPTS=$bean_opts" "JAVA_OPTS=$java_opts" \
      "LD_LIBRARY_PATH=${LD_LIBRARY_PATH:-}" "${RUNTIME_CMD[@]}" \
      >"$log_file" 2>"$time_file"
  fi
  rc="$?"
  set -e
  end="$(date +%s)"
  extract_jfr cold-lsm "$dir"
  {
    printf 'phase\tbackend\tresult\tseconds\tmax_rss_kb\tdisk_bytes\tdisk_human\ttip\n'
    printf 'cold-build\tlsm\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$rc" "$((end - start))" "$(parse_time_max_rss_kb "$time_file")" \
      "$(du_bytes "$COLD_LSM_DIR")" "$(du_human "$COLD_LSM_DIR")" \
      "$(grep -Eo 'tip=Optional\[[^]]+\]|tip=[^ ]+' "$log_file" | tail -n 1 || true)"
  } >"$dir/cold-lsm-summary.tsv"
  append_cold_summary "$dir/cold-lsm-summary.tsv"
  [ "$rc" -eq 0 ] || die "cold LSM build failed; see $log_file"
}

append_cold_summary() {
  local file="$1" out="$OUT_DIR/cold/cold-summary.tsv"
  mkdir -p "$OUT_DIR/cold"
  if [ ! -f "$out" ]; then
    head -n 1 "$file" >"$out"
  fi
  tail -n +2 "$file" >>"$out"
}

run_rocksdb_cold_operational() {
  local label="cold-rocksdb" dir="$OUT_DIR/cold/rocksdb" props log_file start backfill_seconds
  mkdir -p "$dir"
  fresh_dir_guard "$ROCKSDB_DIR" "RocksDB"
  start_backend_runtime "$label" rocksdb cold-operational 1 "$LSM_DIR" "$ROCKSDB_DIR"
  props="$OUT_DIR/runtime/$label/$label.properties"
  log_file="$OUT_DIR/runtime/$label/$label.log"
  start="$(prop_value "$props" start_epoch)"
  if wait_for_log_pattern backfill "$log_file" '\[bean-index\] backfilled ' "$start" "$props" "$WAIT_TIMEOUT"; then
    backfill_seconds="$(prop_value "$props" backfill_seconds)"
  else
    backfill_seconds="timeout"
  fi
  probe_target "$label" rocksdb "$ROCKSDB_KUPO_PORT" "$ROCKSDB_OGMIOS_PORT" "$ROCKSDB_UTXORPC_PORT" "$ROCKSDB_RICH_PORT"
  stop_runtime "$label"
  {
    printf 'phase\tbackend\tresult\tseconds\tmax_rss_kb\tdisk_bytes\tdisk_human\ttip\n'
    printf 'cold-operational\trocksdb\t0\t%s\t%s\t%s\t%s\t%s\n' \
      "$backfill_seconds" "$(rss_max "$OUT_DIR/runtime/$label/$label-rss.tsv")" \
      "$(du_bytes "$ROCKSDB_DIR")" "$(du_human "$ROCKSDB_DIR")" \
      "$(grep -Eo 'tip=Optional\[[^]]+\]|tip=[^ ]+' "$log_file" | tail -n 1 || true)"
  } >"$dir/cold-rocksdb-summary.tsv"
  append_cold_summary "$dir/cold-rocksdb-summary.tsv"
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

safe_label() {
  printf '%s' "$1" | tr '/:?&= ' '_______'
}

write_routes() {
  local backend="$1" file="$2"
  backend_ports "$backend"
  mkdir -p "$(dirname "$file")"
  : >"$file"
  printf 'kupo-health\tGET\thttp://%s:%s/health\t\n' "$TARGET_HOST" "$KUPO_PORT" >>"$file"
  printf 'kupo-checkpoints\tGET\thttp://%s:%s/checkpoints\t\n' "$TARGET_HOST" "$KUPO_PORT" >>"$file"
  printf 'kupo-patterns\tGET\thttp://%s:%s/patterns\t\n' "$TARGET_HOST" "$KUPO_PORT" >>"$file"
  printf 'kupo-metrics\tGET\thttp://%s:%s/metrics\t\n' "$TARGET_HOST" "$KUPO_PORT" >>"$file"
  if [ -n "$MATCHES_PATH" ]; then
    printf 'kupo-matches\tGET\thttp://%s:%s%s\t\n' "$TARGET_HOST" "$KUPO_PORT" "$MATCHES_PATH" >>"$file"
  fi
  printf 'ogmios-health\tGET\thttp://%s:%s/health\t\n' "$TARGET_HOST" "$OGMIOS_PORT" >>"$file"
  printf 'ogmios-tip\tPOST\thttp://%s:%s/\t%s\n' \
    "$TARGET_HOST" "$OGMIOS_PORT" \
    '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"bean-index-backend-profile"}' >>"$file"
  printf 'utxorpc-readtip\tPOST\thttp://%s:%s/utxorpc.v1alpha.sync.SyncService/ReadTip\t{}\n' \
    "$TARGET_HOST" "$UTXORPC_PORT" >>"$file"
  printf 'rich-cnt-tokens-limit-0\tGET\thttp://%s:%s/cnt/tokens?limit=0\t\n' "$TARGET_HOST" "$RICH_PORT" >>"$file"
  printf 'rich-cnt-tokens-limit-50\tGET\thttp://%s:%s/cnt/tokens?limit=50\t\n' "$TARGET_HOST" "$RICH_PORT" >>"$file"
}

curl_capture() {
  local label="$1" method="$2" url="$3" body="$4" dir="$5"
  local safe body_file status bytes
  safe="$(safe_label "$label")"
  body_file="$dir/$safe.body"
  : >"$body_file"
  if [ "$method" = "POST" ]; then
    status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -H 'Content-Type: application/json' -d "$body" -o "$body_file" -w '%{http_code}' "$url" 2>"$dir/$safe.curl.err" || printf '000')"
  else
    status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -o "$body_file" -w '%{http_code}' "$url" 2>"$dir/$safe.curl.err" || printf '000')"
  fi
  bytes="$(wc -c <"$body_file" 2>/dev/null | tr -d ' ' || printf '0')"
  json_shape "$body_file" "$dir/$safe.shape.json"
  printf '%s\t%s\t%s\t%s\t%s\n' "$label" "$method" "$status" "$bytes" "$url" >>"$dir/statuses.tsv"
  printf '%s\t%s\n' "$label" "$(json_count "$body_file")" >>"$dir/counts.tsv"
}

probe_fetch_block() {
  local dir="$1" utxorpc_port="$2" readtip_body="$3" req body
  local hash_b64 status bytes
  req="$dir/utxorpc-fetchblock.request.bin"
  body="$dir/utxorpc-fetchblock.body"
  if ! has_cmd node || ! has_cmd jq || ! jq -e . "$readtip_body" >/dev/null 2>&1; then
    printf 'utxorpc-fetchblock\tPOST\tskipped\t0\tnode-or-jq-unavailable\n' >>"$dir/statuses.tsv"
    printf 'utxorpc-fetchblock\tn/a\n' >>"$dir/counts.tsv"
    return 0
  fi
  hash_b64="$(jq -r '.tip.hash // empty' "$readtip_body")"
  if [ -z "$hash_b64" ]; then
    printf 'utxorpc-fetchblock\tPOST\tskipped\t0\tno-tip-hash\n' >>"$dir/statuses.tsv"
    printf 'utxorpc-fetchblock\tn/a\n' >>"$dir/counts.tsv"
    return 0
  fi
  node - "$hash_b64" >"$req" <<'JS'
const hash = Buffer.from(process.argv[2], "base64");
function varint(n) {
  const out = [];
  let x = BigInt(n);
  while (x >= 0x80n) {
    out.push(Number((x & 0x7fn) | 0x80n));
    x >>= 7n;
  }
  out.push(Number(x));
  return Buffer.from(out);
}
function bytesField(field, bytes) {
  return Buffer.concat([varint((field << 3) | 2), varint(bytes.length), bytes]);
}
const blockRef = bytesField(2, hash);
process.stdout.write(bytesField(1, blockRef));
JS
  status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
    -H 'Content-Type: application/proto' --data-binary "@$req" \
    -o "$body" -w '%{http_code}' \
    "http://$TARGET_HOST:$utxorpc_port/utxorpc.v1alpha.sync.SyncService/FetchBlock" \
    2>"$dir/utxorpc-fetchblock.curl.err" || printf '000')"
  bytes="$(wc -c <"$body" 2>/dev/null | tr -d ' ' || printf '0')"
  printf 'utxorpc-fetchblock\tPOST\t%s\t%s\t%s\n' "$status" "$bytes" \
    "http://$TARGET_HOST:$utxorpc_port/utxorpc.v1alpha.sync.SyncService/FetchBlock" >>"$dir/statuses.tsv"
  printf 'utxorpc-fetchblock\tn/a\n' >>"$dir/counts.tsv"
  printf 'binary\n' >"$dir/utxorpc-fetchblock.shape.json"
}

probe_target() {
  local label="$1" backend="$2" kupo="$3" ogmios="$4" utxorpc="$5" rich="$6"
  local dir="$OUT_DIR/parity/$label" routes safe_readtip
  mkdir -p "$dir"
  : >"$dir/statuses.tsv"
  : >"$dir/counts.tsv"
  KUPO_PORT="$kupo"
  OGMIOS_PORT="$ogmios"
  UTXORPC_PORT="$utxorpc"
  RICH_PORT="$rich"
  OGMIOS_WS_PORT=0
  routes="$dir/routes.tsv"
  write_routes "$backend" "$routes"
  while IFS=$'\t' read -r route_label method url body; do
    [ -n "$route_label" ] || continue
    curl_capture "$route_label" "$method" "$url" "$body" "$dir"
  done <"$routes"
  safe_readtip="$dir/$(safe_label utxorpc-readtip).body"
  probe_fetch_block "$dir" "$utxorpc" "$safe_readtip"
}

compare_parity() {
  local left="$1" right="$2" out_dir="$3" label status_left status_right count_left count_right left_shape right_shape
  mkdir -p "$out_dir"
  printf 'route\tstatus_left\tstatus_right\tstatus_verdict\tshape_verdict\tcount_left\tcount_right\tcount_verdict\n' \
    >"$out_dir/comparison.tsv"
  while IFS=$'\t' read -r label _method status_left _bytes _url; do
    status_right="$(awk -F'\t' -v l="$label" '$1 == l {print $3}' "$right/statuses.tsv" | tail -n 1)"
    count_left="$(awk -F'\t' -v l="$label" '$1 == l {print $2}' "$left/counts.tsv" | tail -n 1)"
    count_right="$(awk -F'\t' -v l="$label" '$1 == l {print $2}' "$right/counts.tsv" | tail -n 1)"
    left_shape="$left/$(safe_label "$label").shape.json"
    right_shape="$right/$(safe_label "$label").shape.json"
    local status_verdict shape_verdict count_verdict
    [ "$status_left" = "$status_right" ] && status_verdict=pass || status_verdict=fail
    if [ -f "$left_shape" ] && [ -f "$right_shape" ] && diff -q "$left_shape" "$right_shape" >/dev/null 2>&1; then
      shape_verdict=pass
    else
      shape_verdict=fail
    fi
    if [[ "${count_left:-n/a}" =~ ^[0-9]+$ ]] && [[ "${count_right:-n/a}" =~ ^[0-9]+$ ]]; then
      [ "$count_left" = "$count_right" ] && count_verdict=pass || count_verdict=fail
    else
      count_verdict=skip
    fi
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$label" "$status_left" "${status_right:-missing}" "$status_verdict" "$shape_verdict" \
      "${count_left:-n/a}" "${count_right:-n/a}" "$count_verdict" >>"$out_dir/comparison.tsv"
  done <"$left/statuses.tsv"
}

curl_timed() {
  local label="$1" method="$2" url="$3" body="$4" raw="$5" tmp_body="$6"
  local line status seconds bytes
  if [ "$method" = "POST" ]; then
    line="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -H 'Content-Type: application/json' -d "$body" -o "$tmp_body" \
      -w '%{http_code}\t%{time_total}\t%{size_download}' "$url" 2>/dev/null || printf '000\t0\t0')"
  else
    line="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
      -o "$tmp_body" -w '%{http_code}\t%{time_total}\t%{size_download}' "$url" 2>/dev/null || printf '000\t0\t0')"
  fi
  status="$(printf '%s' "$line" | awk -F'\t' '{print $1}')"
  seconds="$(printf '%s' "$line" | awk -F'\t' '{print $2}')"
  bytes="$(printf '%s' "$line" | awk -F'\t' '{print $3}')"
  printf '%s\t%s\t%s\t%s\n' "$label" "${status:-000}" "${seconds:-0}" "${bytes:-0}" >>"$raw"
}

load_worker() {
  local routes="$1" raw="$2" end_epoch="$3" worker="$4" count=0
  local label method url body tmp_body now
  tmp_body="$OUT_DIR/load/worker-$worker.body"
  while :; do
    now="$(date +%s)"
    [ "$now" -lt "$end_epoch" ] || break
    while IFS=$'\t' read -r label method url body; do
      [ -n "$label" ] || continue
      curl_timed "$label" "$method" "$url" "$body" "$raw" "$tmp_body"
      count=$((count + 1))
      if [ "$LOAD_MAX_REQUESTS_PER_WORKER" -gt 0 ] && [ "$count" -ge "$LOAD_MAX_REQUESTS_PER_WORKER" ]; then
        rm -f "$tmp_body"
        return 0
      fi
      [ "$(date +%s)" -lt "$end_epoch" ] || break
    done <"$routes"
  done
  rm -f "$tmp_body"
}

percentile_from_sorted() {
  local file="$1" p="$2"
  local n
  n="$(wc -l <"$file" | tr -d ' ')"
  if [ "$n" -eq 0 ]; then
    printf '0'
    return
  fi
  awk -v n="$n" -v p="$p" '{
    v[NR]=$1
  } END {
    idx = int((n * p) + 0.999999)
    if (idx < 1) idx = 1
    if (idx > n) idx = n
    printf "%.3f", v[idx] * 1000
  }' "$file"
}

summarize_load_raw() {
  local routes="$1" raw="$2" out="$3" tmp="$OUT_DIR/load/.summary-tmp"
  local label count errors bytes max p50 p95 p99 statuses
  mkdir -p "$(dirname "$out")" "$tmp"
  printf 'route\trequests\terrors\tp50_ms\tp95_ms\tp99_ms\tmax_ms\tbytes\tstatuses\n' >"$out"
  cut -f1 "$routes" | sort -u | while IFS= read -r label; do
    [ -n "$label" ] || continue
    awk -F'\t' -v l="$label" '$1 == l {print $0}' "$raw" >"$tmp/$label.tsv"
    count="$(wc -l <"$tmp/$label.tsv" | tr -d ' ')"
    if [ "$count" -eq 0 ]; then
      printf '%s\t0\t0\t0\t0\t0\t0\t0\t\n' "$label" >>"$out"
      continue
    fi
    errors="$(awk -F'\t' '$2 == "000" || $2 >= 400 {c++} END {print c + 0}' "$tmp/$label.tsv")"
    bytes="$(awk -F'\t' '{s += $4} END {print s + 0}' "$tmp/$label.tsv")"
    statuses="$(awk -F'\t' '{c[$2]++} END {for (s in c) printf "%s:%s,", s, c[s]}' "$tmp/$label.tsv" | sed 's/,$//')"
    awk -F'\t' '{print $3}' "$tmp/$label.tsv" | sort -n >"$tmp/$label-times.txt"
    max="$(tail -n 1 "$tmp/$label-times.txt" | awk '{printf "%.3f", $1 * 1000}')"
    p50="$(percentile_from_sorted "$tmp/$label-times.txt" 0.50)"
    p95="$(percentile_from_sorted "$tmp/$label-times.txt" 0.95)"
    p99="$(percentile_from_sorted "$tmp/$label-times.txt" 0.99)"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$label" "$count" "$errors" "$p50" "$p95" "$p99" "${max:-0}" "$bytes" "$statuses" >>"$out"
  done
}

run_warmup() {
  local label="$1" backend="$2" routes end
  routes="$OUT_DIR/load/$label/routes.tsv"
  [ "$WARMUP_SECONDS" -gt 0 ] || return 0
  log "Warming up $label for ${WARMUP_SECONDS}s"
  mkdir -p "$(dirname "$routes")"
  write_routes "$backend" "$routes"
  end=$(( $(date +%s) + WARMUP_SECONDS ))
  load_worker "$routes" "$OUT_DIR/load/$label/warmup-raw.tsv" "$end" "warmup-$label"
}

run_load_suite() {
  local label="$1" backend="$2" routes c raw summary end worker pids
  routes="$OUT_DIR/load/$label/routes.tsv"
  mkdir -p "$OUT_DIR/load/$label"
  write_routes "$backend" "$routes"
  for c in $LOAD_CONCURRENCY_LEVELS; do
    raw="$OUT_DIR/load/$label/concurrency-$c-raw.tsv"
    summary="$OUT_DIR/load/$label/concurrency-$c-summary.tsv"
    : >"$raw"
    log "Running load for $label at concurrency $c for ${LOAD_DURATION}s"
    end=$(( $(date +%s) + LOAD_DURATION ))
    pids=""
    for ((worker = 1; worker <= c; worker++)); do
      load_worker "$routes" "$raw" "$end" "$label-$c-$worker" &
      pids="$pids $!"
    done
    for worker_pid in $pids; do
      wait "$worker_pid"
    done
    summarize_load_raw "$routes" "$raw" "$summary"
    append_load_summary "$label" "$backend" "$c" "$summary"
  done
}

append_load_summary() {
  local label="$1" backend="$2" concurrency="$3" summary="$4" out="$OUT_DIR/load/load-summary.tsv"
  if [ ! -f "$out" ]; then
    printf 'label\tbackend\tconcurrency\troute\trequests\terrors\tp50_ms\tp95_ms\tp99_ms\tmax_ms\tbytes\tstatuses\n' >"$out"
  fi
  tail -n +2 "$summary" | awk -F'\t' -v label="$label" -v backend="$backend" -v c="$concurrency" \
    'BEGIN {OFS="\t"} {print label, backend, c, $0}' >>"$out"
}

rss_max() {
  local file="$1"
  if [ -f "$file" ]; then
    awk -F'\t' 'NR > 1 && $3 + 0 > max {max = $3 + 0} END {print max + 0}' "$file"
  else
    printf '0'
  fi
}

cpu_avg() {
  local file="$1"
  if [ -f "$file" ]; then
    awk -F'\t' 'NR > 1 {sum += $4; n++} END {if (n) printf "%.2f", sum / n; else print "0"}' "$file"
  else
    printf '0'
  fi
}

log_ms_after() {
  local file="$1" marker="$2"
  [ -f "$file" ] || return 0
  awk -v marker="$marker" '
    index($0, marker) {
      s = substr($0, index($0, marker) + length(marker))
      if (match(s, /^[0-9.]+/)) value = substr(s, RSTART, RLENGTH)
    }
    END {print value}
  ' "$file"
}

log_ms_key() {
  local file="$1" key="$2"
  [ -f "$file" ] || return 0
  awk -v key="$key" '
    index($0, key "=") {
      s = $0
      sub(".*" key "=", "", s)
      if (match(s, /^[0-9.]+ms/)) value = substr(s, RSTART, RLENGTH - 2)
    }
    END {print value}
  ' "$file"
}

log_rebuilt_key() {
  local file="$1" key="$2"
  [ -f "$file" ] || return 0
  awk -v key="$key" '
    index($0, key "=") {
      s = $0
      sub(".*" key "=[0-9.]+ms\\(rebuilt=", "", s)
      sub("\\).*", "", s)
      value = s
    }
    END {print value}
  ' "$file"
}

append_startup_summary() {
  local label="$1" backend="$2" props="$OUT_DIR/runtime/$1/$1.properties" log_file="$OUT_DIR/runtime/$1/$1.log" out="$OUT_DIR/runtime/startup-summary.tsv"
  if [ ! -f "$out" ]; then
    printf 'label\tbackend\tphase\thealth_seconds\tbackfill_seconds\tbackend_open_ms\tprojection_assembly_ms\tapi_ready_ms\tstartup_total_ms\trocksdb_open_ms\trocksdb_metadata_ms\trocksdb_match_count_ms\trocksdb_supply_projection_ms\trocksdb_supply_rebuilt\trocksdb_holder_projection_ms\trocksdb_holder_rebuilt\trocksdb_leaderboard_warm_ms\trocksdb_total_open_ms\trocksdb_projection_load_ms\tdisk_bytes\tdisk_human\n' >"$out"
  fi
  local disk_path
  [ "$backend" = "lsm" ] && disk_path="$LSM_DIR" || disk_path="$ROCKSDB_DIR"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$label" "$backend" "$(prop_value "$props" phase)" \
    "$(prop_value "$props" health_seconds)" "$(prop_value "$props" backfill_seconds)" \
    "$(log_ms_after "$log_file" 'backend open complete in ')" \
    "$(log_ms_after "$log_file" 'runtime projection assembly complete in ')" \
    "$(log_ms_after "$log_file" 'API serving ready in ')" \
    "$(log_ms_after "$log_file" 'startup total ')" \
    "$(log_ms_key "$log_file" rocksdbOpen)" \
    "$(log_ms_key "$log_file" metadata)" \
    "$(log_ms_key "$log_file" matchCount)" \
    "$(log_ms_key "$log_file" supplyProjection)" \
    "$(log_rebuilt_key "$log_file" supplyProjection)" \
    "$(log_ms_key "$log_file" holderProjection)" \
    "$(log_rebuilt_key "$log_file" holderProjection)" \
    "$(log_ms_key "$log_file" leaderboardWarm)" \
    "$(log_ms_key "$log_file" total)" \
    "$(log_ms_after "$log_file" 'RocksDB projection load: ')" \
    "$(du_bytes "$disk_path")" "$(du_human "$disk_path")" >>"$out"
}

append_resource_summary() {
  local label="$1" backend="$2" rss_file="$OUT_DIR/runtime/$1/$1-rss.tsv" out="$OUT_DIR/runtime/resource-summary.tsv"
  if [ ! -f "$out" ]; then
    printf 'label\tbackend\tmax_rss_kb\tavg_cpu_percent\tjfr_bytes\tgc_log_bytes\n' >"$out"
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$label" "$backend" "$(rss_max "$rss_file")" "$(cpu_avg "$rss_file")" \
    "$(file_bytes "$OUT_DIR/runtime/$label/$label.jfr")" \
    "$(file_bytes "$OUT_DIR/runtime/$label/$label-gc.log")" >>"$out"
}

run_reopen_sequence() {
  local idx=0 backend label first_lsm="" first_rocksdb="" dir props
  for backend in $PROFILE_ORDER; do
    idx=$((idx + 1))
    label="$(printf 'serve-%02d-%s' "$idx" "$backend")"
    start_backend_runtime "$label" "$backend" reopen 1 "$LSM_DIR" "$ROCKSDB_DIR"
    props="$OUT_DIR/runtime/$label/$label.properties"
    append_startup_summary "$label" "$backend"
    backend_ports "$backend"
    probe_target "$label" "$backend" "$KUPO_PORT" "$OGMIOS_PORT" "$UTXORPC_PORT" "$RICH_PORT"
    if [ "$backend" = "lsm" ] && [ -z "$first_lsm" ]; then first_lsm="$label"; fi
    if [ "$backend" = "rocksdb" ] && [ -z "$first_rocksdb" ]; then first_rocksdb="$label"; fi
    run_warmup "$label" "$backend"
    run_load_suite "$label" "$backend"
    stop_runtime "$label"
    append_resource_summary "$label" "$backend"
    append_disk_snapshot "$label"
    if [ "$backend" = "rocksdb" ]; then
      dir="$OUT_DIR/runtime/$label"
      if grep -F 'projections=empty/degraded' "$dir/$label.log" >/dev/null 2>&1; then
        printf 'label=%s\nprojection_persistence_gap=present\nreason=rocksdb-reopen-projection-seed-empty\n' "$label" \
          >"$dir/projection-persistence-gap.properties"
      fi
    fi
  done
  if [ -n "$first_lsm" ] && [ -n "$first_rocksdb" ]; then
    compare_parity "$OUT_DIR/parity/$first_lsm" "$OUT_DIR/parity/$first_rocksdb" \
      "$OUT_DIR/parity/comparison-$first_lsm-vs-$first_rocksdb"
    cp "$OUT_DIR/parity/comparison-$first_lsm-vs-$first_rocksdb/comparison.tsv" "$OUT_DIR/parity/parity-summary.tsv"
  fi
}

run_open_preflight() {
  [ "$RUN_OPEN_PREFLIGHT" = "1" ] || return 0
  local label
  label="preflight-lsm-open"
  start_backend_runtime "$label" lsm preflight-open 1 "$LSM_DIR" "$ROCKSDB_DIR"
  stop_runtime "$label"
  label="preflight-rocksdb-empty-open"
  start_backend_runtime "$label" rocksdb preflight-open-empty 0 "$LSM_DIR" "$OUT_DIR/preflight/empty-rocksdb"
  stop_runtime "$label"
}

run_profile() {
  trap 'stop_started_runtimes' EXIT
  mkdir_out
  build_dist
  preflight
  append_disk_snapshot before-cold
  if [ "$SKIP_COLD" != "1" ]; then
    if [ "$SKIP_LSM_COLD" = "1" ]; then
      warn "Skipping cold LSM build because SKIP_LSM_COLD=1"
    else
      run_lsm_cold_build
    fi
    run_rocksdb_cold_operational
  else
    warn "Skipping cold construction because SKIP_COLD=1"
  fi
  append_disk_snapshot before-reopen
  run_reopen_sequence
  write_report
  trap - EXIT
}

tsv_to_md() {
  local file="$1" limit="${2:-40}"
  if [ ! -s "$file" ]; then
    printf '_No data captured._\n'
    return
  fi
  awk -F'\t' -v limit="$limit" '
    NR == 1 {
      printf "|"
      for (i = 1; i <= NF; i++) printf " %s |", $i
      printf "\n|"
      for (i = 1; i <= NF; i++) printf " --- |"
      printf "\n"
      next
    }
    NR <= limit + 1 {
      printf "|"
      for (i = 1; i <= NF; i++) {
        gsub(/\|/, "\\|", $i)
        printf " %s |", $i
      }
      printf "\n"
    }
  ' "$file"
}

write_report() {
  mkdir_out
  ensure_lode_report_path "$REPORT_FILE"
  local env="$OUT_DIR/environment.properties"
  [ -f "$env" ] || write_environment
  local branch commit java_line
  branch="$(prop_value "$env" branch)"
  commit="$(prop_value "$env" commit)"
  java_line="$(awk '/java_version<<EOF/ {getline; print; exit}' "$env")"
  {
    printf '# bean-index RocksDB vs LSM profile\n\n'
    printf -- '- Run ID: `%s`\n' "$RUN_ID"
    printf -- '- Run directory: `%s`\n' "$OUT_DIR"
    printf -- '- Branch/commit: `%s` / `%s`\n' "$branch" "$commit"
    printf -- '- Network: `%s`\n' "$NETWORK"
    printf -- '- ImmutableDB: `%s`\n' "$IMMUTABLEDB"
    printf -- '- LSM dir: `%s`\n' "$LSM_DIR"
    printf -- '- RocksDB dir: `%s`\n' "$ROCKSDB_DIR"
    printf -- '- Java: `%s`\n' "$java_line"
    printf -- '- rocksdbjni: `%s`\n\n' "$(prop_value "$env" rocksdbjni.version)"
    printf '## Safety\n\n'
    printf 'The harness binds runtimes to `%s`, targets `%s`, does not probe public URLs, and excludes `/matches` unless `MATCHES_PATH` is set.\n\n' "$BIND_HOST" "$TARGET_HOST"
    printf '## Cold Construction\n\n'
    printf 'RocksDB cold construction is recorded as current operational behavior: it backfills while starting the serving runtime because there is no RocksDB build-only projection bundle mode yet.\n\n'
    tsv_to_md "$OUT_DIR/cold/cold-summary.tsv" 20
    printf '\n## Reopen Startup\n\n'
    tsv_to_md "$OUT_DIR/runtime/startup-summary.tsv" 40
    printf '\n## Route Parity\n\n'
    tsv_to_md "$OUT_DIR/parity/parity-summary.tsv" 80
    printf '\n## Load Latency\n\n'
    tsv_to_md "$OUT_DIR/load/load-summary.tsv" 240
    printf '\n## Resources\n\n'
    tsv_to_md "$OUT_DIR/runtime/resource-summary.tsv" 40
    printf '\n## Disk Footprint\n\n'
    tsv_to_md "$OUT_DIR/disk-footprint.tsv" 80
    printf '\n## JFR And Native Memory\n\n'
    printf 'Raw `.jfr`, GC logs, RSS samples, `jcmd VM.native_memory` snapshots, command lines, and route bodies are under `%s/runtime/`.\n\n' "$OUT_DIR"
    if find "$OUT_DIR/runtime" -name '*projection-persistence-gap.properties' -type f 2>/dev/null | grep . >/dev/null; then
      printf '## Projection Persistence Gap\n\n'
      printf 'RocksDB reopen evidence shows `projections=empty/degraded`; DEX, handle, and ledger projection route parity after reopen is a readiness gap, not a fair performance verdict.\n\n'
    fi
    printf '## Recommendation\n\n'
    printf 'Use RocksDB as a production-supported backend when `--rocksdb-dir` points at the intended persistent store; keep staged rollout controls in deployment config until parity and projection-persistence gates are explicitly signed off.\n'
  } >"$REPORT_FILE"
  {
    printf 'report_file=%s\n' "$REPORT_FILE"
    printf 'run_dir=%s\n' "$OUT_DIR"
  } >"$OUT_DIR/report.properties"
  log "Wrote report: $REPORT_FILE"
}

case "${1:-profile}" in
  profile) run_profile ;;
  plan) write_plan ;;
  preflight) preflight ;;
  build) build_dist ;;
  write-report) write_report ;;
  stop-started-runtimes) stop_started_runtimes ;;
  help|-h|--help) usage ;;
  *) usage >&2; die "unknown command: $1" ;;
esac
