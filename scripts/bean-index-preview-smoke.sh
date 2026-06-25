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
TODO_FILE="${TODO_FILE:-$ROOT/lode/plan/configurable-backend-bean-index-todos.md}"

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
PROBE_METRICS="${PROBE_METRICS:-0}"

MATCHES_PATH="${MATCHES_PATH:-/matches}"
TOKENS_PATH="${TOKENS_PATH:-/cnt/tokens?limit=0}"
DEX_POOLS_PATH="${DEX_POOLS_PATH:-/dex/pools}"
PUBLIC_MATCHES_PATH="${PUBLIC_MATCHES_PATH:-$MATCHES_PATH}"
PUBLIC_TOKENS_PATH="${PUBLIC_TOKENS_PATH:-/rich$TOKENS_PATH}"
PUBLIC_DEX_POOLS_PATH="${PUBLIC_DEX_POOLS_PATH:-/rich$DEX_POOLS_PATH}"

PUBLIC_BASE_URL="${PUBLIC_BASE_URL:-}"
CADDY_HOST="${CADDY_HOST:-}"
BUILD_SERVICE="${BUILD_SERVICE:-bean-index-lsm-build-$NETWORK.service}"
PUBLIC_CUTOVER_COMMAND="${PUBLIC_CUTOVER_COMMAND:-}"
PUBLIC_CUTOVER_REVISION="${PUBLIC_CUTOVER_REVISION:-}"
PUBLIC_CUTOVER_SERVICE_STATE="${PUBLIC_CUTOVER_SERVICE_STATE:-}"
PUBLIC_CUTOVER_OPERATOR="${PUBLIC_CUTOVER_OPERATOR:-}"
PUBLIC_CUTOVER_NOTES="${PUBLIC_CUTOVER_NOTES:-}"
REPORT_FILE="${REPORT_FILE:-$ROOT/lode/reports/$(date -u +%Y-%m-%d)-preview-lsm-smoke.md}"
ALLOW_OUTSIDE_LODE_REPORT="${ALLOW_OUTSIDE_LODE_REPORT:-0}"
FETCH_BLOCK_DRY_RUN="${FETCH_BLOCK_DRY_RUN:-0}"
PREFLIGHT_REQUIRE_GENERATION="${PREFLIGHT_REQUIRE_GENERATION:-1}"
PREFLIGHT_REQUIRE_SNAPSHOT="${PREFLIGHT_REQUIRE_SNAPSHOT:-1}"
PREFLIGHT_REQUIRE_PUBLIC="${PREFLIGHT_REQUIRE_PUBLIC:-1}"
PREFLIGHT_REQUIRE_RELAY="${PREFLIGHT_REQUIRE_RELAY:-0}"
PREFLIGHT_REQUIRE_FREE_PORTS="${PREFLIGHT_REQUIRE_FREE_PORTS:-1}"

usage() {
  cat <<'EOF'
Usage:
  scripts/bean-index-preview-smoke.sh [command]

Commands:
  all                  Inspect LSM generation, probe LSM direct ports, optionally compare snapshot.
  preflight            Check local operator prerequisites before preview smoke/cutover evidence.
  inspect-generation   Capture manifest, projection, file shape, and hash evidence for LSM_DIR.
  smoke-direct         Probe configured LSM ports and write route bodies/statuses/shapes.
  compare-snapshot     Probe LSM and snapshot ports, then compare statuses, JSON shapes, and counts.
  start-lsm            Start a local LSM runtime on configured LSM_* ports and capture command/env.
  start-snapshot       Start a local snapshot runtime on configured SNAPSHOT_* ports.
  start-side-by-side   Start LSM and snapshot runtimes on alternate ports, then compare probes.
  stop-started-runtimes
                       Stop runtimes whose pid files were captured under OUT_DIR/runtime.
  restart-lsm          Start LSM, smoke it, stop it, start it again, and compare manifest hashes/tips.
  wait-live-follow     Poll the LSM Ogmios direct port until the served tip advances.
  fetch-tip-block      Fetch the current LSM Ogmios tip block through UtxoRPC FetchBlock.
  rollback-template    Write a rollback evidence template for operator-completed rollback proof.
  public-smoke         Probe public Caddy routes and write route bodies/statuses/shapes.
  public-baseline      Probe public Caddy routes before cutover.
  public-after         Probe public Caddy routes after cutover and compare with baseline.
  record-public-cutover
                       Record the exact public cutover command, revision, or service state change.
  snapshot-after       Probe snapshot comparison ports after cutover and compare with baseline.
  finalize-post-cutover
                       Copy post-cutover restart/live/rollback artifacts into a distinct namespace.
  caddy-commands       Write public-route Caddy smoke commands for operator execution.
  validate-evidence    Validate OUT_DIR artifacts against the remaining preview todo evidence needs.
  write-lode-report    Validate evidence and write an OKF report under lode/reports.
  complete-validated-todos
                       Validate evidence, then mark the mapped preview smoke todos complete.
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
  PUBLIC_*_PATH        Override public matches/CNT/DEX paths. Defaults mirror direct paths with
                       /rich prefixed for CNT and DEX.
  PREFLIGHT_REQUIRE_*  Toggle strict preflight checks. Generation/snapshot/public/free-ports default 1.
  CADDY_HOST           Optional SSH host for generated caddy validate/reload smoke commands.
  PUBLIC_CUTOVER_*     Non-mutating cutover evidence fields consumed by record-public-cutover.
  PROBE_METRICS        Set to 1 to include Kupo /metrics in direct probes. Default: 0.

Notes:
  - This script does not modify the todo list and does not perform public cutover.
  - GET /matches can be large because bean-index has no limit parameter for that route. Override
    MATCHES_PATH or PUBLIC_MATCHES_PATH to target a narrower Kupo pattern when needed.
  - Kupo /metrics can be expensive on full generations and is not part of the required cutover
    route set, so direct probes skip it unless PROBE_METRICS=1.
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

PREFLIGHT_FAILS=0
PREFLIGHT_WARNINGS=0

preflight_row() {
  local status="$1" item="$2" evidence="$3" note="$4"
  printf '%s\t%s\t%s\t%s\n' "$status" "$item" "$evidence" "$note" >>"$OUT_DIR/preflight/preflight.tsv"
}

preflight_pass() {
  preflight_row PASS "$1" "$2" "$3"
}

preflight_warn() {
  PREFLIGHT_WARNINGS=$((PREFLIGHT_WARNINGS + 1))
  preflight_row WARN "$1" "$2" "$3"
}

preflight_fail() {
  PREFLIGHT_FAILS=$((PREFLIGHT_FAILS + 1))
  preflight_row FAIL "$1" "$2" "$3"
}

preflight_require_cmd() {
  local cmd="$1"
  if has_cmd "$cmd"; then
    preflight_pass "Required command: $cmd" "$(command -v "$cmd")" "available"
  else
    preflight_fail "Required command: $cmd" "$cmd" "not found on PATH"
  fi
}

preflight_optional_cmd() {
  local cmd="$1" reason="$2"
  if has_cmd "$cmd"; then
    preflight_pass "Optional command: $cmd" "$(command -v "$cmd")" "$reason"
  else
    preflight_warn "Optional command: $cmd" "$cmd" "$reason; check skipped"
  fi
}

preflight_existing_dir() {
  local item="$1" dir="$2"
  if [ -d "$dir" ]; then
    preflight_pass "$item" "$dir" "directory exists"
  else
    preflight_fail "$item" "$dir" "missing directory"
  fi
}

preflight_existing_file() {
  local item="$1" file="$2"
  if [ -s "$file" ]; then
    preflight_pass "$item" "$file" "file exists and is non-empty"
  else
    preflight_fail "$item" "$file" "missing or empty"
  fi
}

preflight_bean_immutabledb_dir() {
  local dir="$1"
  if [ ! -d "$dir" ]; then
    preflight_fail "ImmutableDB path" "$dir" "missing directory"
    return
  fi
  if find "$dir" -maxdepth 1 -type f -name 'seg-*.dat' -print -quit | grep -q . \
      || [ -s "$dir/index" ]; then
    preflight_pass "ImmutableDB path" "$dir" "bean ImmutableDb segment store"
    return
  fi
  if find "$dir" -maxdepth 1 -type f -name '*.chunk' -print -quit | grep -q .; then
    preflight_fail \
      "ImmutableDB path" \
      "$dir" \
      "looks like cardano-node ImmutableDB (*.chunk); expected bean ImmutableDb seg-*.dat store"
    return
  fi
  preflight_fail "ImmutableDB path" "$dir" "missing bean ImmutableDb segment files (seg-*.dat)"
}

preflight_port_value() {
  local item="$1" value="$2"
  if [[ "$value" =~ ^[0-9]+$ ]] && [ "$value" -gt 0 ] && [ "$value" -le 65535 ]; then
    preflight_pass "$item" "$value" "valid TCP port"
  else
    preflight_fail "$item" "$value" "expected integer 1..65535"
  fi
}

preflight_check_ports() {
  local ports=(
    "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_OGMIOS_WS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
    "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_OGMIOS_WS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  )
  local names=(
    LSM_KUPO_PORT LSM_OGMIOS_PORT LSM_OGMIOS_WS_PORT LSM_UTXORPC_PORT LSM_RICH_PORT
    SNAPSHOT_KUPO_PORT SNAPSHOT_OGMIOS_PORT SNAPSHOT_OGMIOS_WS_PORT SNAPSHOT_UTXORPC_PORT SNAPSHOT_RICH_PORT
  )
  local i j
  for ((i = 0; i < ${#ports[@]}; i++)); do
    preflight_port_value "${names[$i]}" "${ports[$i]}"
    for ((j = i + 1; j < ${#ports[@]}; j++)); do
      if [ "${ports[$i]}" = "${ports[$j]}" ]; then
        preflight_fail "Distinct LSM/snapshot ports" "${ports[$i]}" "${names[$i]} overlaps ${names[$j]}"
      fi
    done
  done

  if [ "$PREFLIGHT_REQUIRE_FREE_PORTS" = "1" ]; then
    if has_cmd nc; then
      for ((i = 0; i < ${#ports[@]}; i++)); do
        if nc -z 127.0.0.1 "${ports[$i]}" >/dev/null 2>&1; then
          preflight_fail "Free alternate runtime port: ${names[$i]}" "${ports[$i]}" "port is already listening"
        else
          preflight_pass "Free alternate runtime port: ${names[$i]}" "${ports[$i]}" "port is free"
        fi
      done
    else
      preflight_warn "Free alternate runtime ports" "nc" "nc unavailable"
    fi
  else
    preflight_warn "Free alternate runtime ports" "PREFLIGHT_REQUIRE_FREE_PORTS=0" "free-port checks disabled"
  fi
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
    printf 'todo_file=%s\n' "$TODO_FILE"
    printf 'lsm_dir=%s\n' "$LSM_DIR"
    printf 'immutabledb=%s\n' "$IMMUTABLEDB"
    printf 'snapshot_dir=%s\n' "$SNAPSHOT_DIR"
    printf 'bean_index_bin=%s\n' "$BEAN_INDEX_BIN"
    printf 'bean_java_opts=%s\n' "$BEAN_JAVA_OPTS"
    printf 'relay_host=%s\n' "$RELAY_HOST"
    printf 'relay_port=%s\n' "$RELAY_PORT"
    printf 'relay_magic=%s\n' "$RELAY_MAGIC"
    printf 'allow_missing_projections=%s\n' "$ALLOW_MISSING_PROJECTIONS"
    printf 'lsm_extra_args=%s\n' "$LSM_EXTRA_ARGS"
    printf 'snapshot_extra_args=%s\n' "$SNAPSHOT_EXTRA_ARGS"
    printf 'curl_connect_timeout=%s\n' "$CURL_CONNECT_TIMEOUT"
    printf 'curl_timeout=%s\n' "$CURL_TIMEOUT"
    printf 'wait_timeout=%s\n' "$WAIT_TIMEOUT"
    printf 'wait_interval=%s\n' "$WAIT_INTERVAL"
    printf 'probe_metrics=%s\n' "$PROBE_METRICS"
    printf 'matches_path=%s\n' "$MATCHES_PATH"
    printf 'tokens_path=%s\n' "$TOKENS_PATH"
    printf 'dex_pools_path=%s\n' "$DEX_POOLS_PATH"
    printf 'public_matches_path=%s\n' "$PUBLIC_MATCHES_PATH"
    printf 'public_tokens_path=%s\n' "$PUBLIC_TOKENS_PATH"
    printf 'public_dex_pools_path=%s\n' "$PUBLIC_DEX_POOLS_PATH"
    printf 'public_base_url=%s\n' "$PUBLIC_BASE_URL"
    printf 'caddy_host=%s\n' "$CADDY_HOST"
    printf 'build_service=%s\n' "$BUILD_SERVICE"
    printf 'public_cutover_command=%s\n' "$PUBLIC_CUTOVER_COMMAND"
    printf 'public_cutover_revision=%s\n' "$PUBLIC_CUTOVER_REVISION"
    printf 'public_cutover_service_state=%s\n' "$PUBLIC_CUTOVER_SERVICE_STATE"
    printf 'public_cutover_operator=%s\n' "$PUBLIC_CUTOVER_OPERATOR"
    printf 'report_file=%s\n' "$REPORT_FILE"
    printf 'allow_outside_lode_report=%s\n' "$ALLOW_OUTSIDE_LODE_REPORT"
    printf 'fetch_block_dry_run=%s\n' "$FETCH_BLOCK_DRY_RUN"
    printf 'preflight_require_generation=%s\n' "$PREFLIGHT_REQUIRE_GENERATION"
    printf 'preflight_require_snapshot=%s\n' "$PREFLIGHT_REQUIRE_SNAPSHOT"
    printf 'preflight_require_public=%s\n' "$PREFLIGHT_REQUIRE_PUBLIC"
    printf 'preflight_require_relay=%s\n' "$PREFLIGHT_REQUIRE_RELAY"
    printf 'preflight_require_free_ports=%s\n' "$PREFLIGHT_REQUIRE_FREE_PORTS"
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

check_port_overlap() {
  local out="$OUT_DIR/port-overlap.properties"
  local ports=(
    "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_OGMIOS_WS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
    "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_OGMIOS_WS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  )
  local i j verdict="pass" reason=""
  for ((i = 0; i < ${#ports[@]}; i++)); do
    for ((j = i + 1; j < ${#ports[@]}; j++)); do
      if [ "${ports[$i]}" = "${ports[$j]}" ]; then
        verdict="fail"
        reason="duplicate-port-${ports[$i]}"
      fi
    done
  done
  {
    printf 'verdict=%s\n' "$verdict"
    printf 'reason=%s\n' "$reason"
    printf 'lsm_ports=%s,%s,%s,%s,%s\n' \
      "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_OGMIOS_WS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
    printf 'snapshot_ports=%s,%s,%s,%s,%s\n' \
      "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_OGMIOS_WS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  } >"$out"
  [ "$verdict" = "pass" ] || die "LSM and snapshot port sets overlap: $reason"
}

prop_value() {
  local file="$1" key="$2"
  awk -F= -v k="$key" '$1 == k {print substr($0, index($0, "=") + 1)}' "$file" | tail -n 1
}

verify_projection_bundle() {
  local dir="$1" manifest="$2"
  local report_prefix="${3:-projection-consistency}"
  local out="$dir/$report_prefix.tsv"
  local props="$dir/$report_prefix.properties"
  local projection_dir="$LSM_DIR/projections"
  local fail=0 count base_slot base_hash i entry_prefix name path expected_hash actual_hash tip_slot tip_hash file display_path
  : >"$out"

  if [ ! -f "$manifest" ]; then
    printf 'verdict=fail\nreason=missing-manifest\n' >"$props"
    return 0
  fi

  count="$(prop_value "$manifest" projection.count)"
  base_slot="$(prop_value "$manifest" tipSlot)"
  base_hash="$(prop_value "$manifest" tipHash)"
  if ! [[ "$count" =~ ^[0-9]+$ ]] || [ "$count" -le 0 ]; then
    printf 'projection.count\t%s\tfail\tmust be a positive integer\n' "${count:-missing}" >>"$out"
    printf 'verdict=fail\nreason=invalid-projection-count\nprojection.count=%s\n' "${count:-}" >"$props"
    return 0
  fi

  for ((i = 0; i < count; i++)); do
    entry_prefix="projection.$i."
    name="$(prop_value "$manifest" "${entry_prefix}name")"
    path="$(prop_value "$manifest" "${entry_prefix}path")"
    expected_hash="$(prop_value "$manifest" "${entry_prefix}sha256")"
    tip_slot="$(prop_value "$manifest" "${entry_prefix}tipSlot")"
    tip_hash="$(prop_value "$manifest" "${entry_prefix}tipHash")"

    if [ -z "$name" ] || [ -z "$path" ] || [ -z "$expected_hash" ]; then
      printf '%s\t%s\tfail\tmissing manifest fields\n' "$i" "${name:-unknown}" >>"$out"
      fail=1
      continue
    fi
    if [[ "$path" = /* || "$path" = *".."* || "$path" = *"//"* ]]; then
      printf '%s\t%s\tfail\tunsafe projection path %s\n' "$i" "$name" "$path" >>"$out"
      fail=1
      continue
    fi
    file="$projection_dir/$path"
    display_path="projections/$path"
    if [ ! -s "$file" ]; then
      printf '%s\t%s\tfail\tmissing-or-empty %s\n' "$i" "$name" "$display_path" >>"$out"
      fail=1
      continue
    fi
    actual_hash="$(sha256_file "$file")"
    if [ "$actual_hash" != "$expected_hash" ]; then
      printf '%s\t%s\tfail\thash expected=%s actual=%s path=%s\n' \
        "$i" "$name" "$expected_hash" "$actual_hash" "$display_path" >>"$out"
      fail=1
      continue
    fi
    if [ "$tip_slot" != "$base_slot" ] || [ "$tip_hash" != "$base_hash" ]; then
      printf '%s\t%s\tfail\ttip expected=%s/%s actual=%s/%s\n' \
        "$i" "$name" "$base_slot" "$base_hash" "$tip_slot" "$tip_hash" >>"$out"
      fail=1
      continue
    fi
    printf '%s\t%s\tpass\t%s\n' "$i" "$name" "$display_path" >>"$out"
  done

  {
    if [ "$fail" -eq 0 ]; then
      printf 'verdict=pass\n'
    else
      printf 'verdict=fail\n'
    fi
    printf 'projection.count=%s\n' "$count"
    printf 'base.tipSlot=%s\n' "$base_slot"
    printf 'base.tipHash=%s\n' "$base_hash"
  } >"$props"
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

  verify_projection_bundle "$dir" "$manifest" projection-consistency
  if [ -f "$projection_manifest" ]; then
    verify_projection_bundle "$dir" "$projection_manifest" projection-manifest-consistency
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
  if [ "$PROBE_METRICS" = "1" ]; then
    curl_capture "$name-kupo-metrics" GET "http://127.0.0.1:$kupo/metrics" "" "$dir"
  fi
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
  local tip_file="$OUT_DIR/lsm/tip-evidence.properties"
  local base_slot kupo_slot ogmios_slot utxorpc_slot served_slot verdict checked failed
  base_slot=""
  kupo_slot=""
  ogmios_slot=""
  utxorpc_slot=""
  checked=0
  failed=0
  [ -f "$manifest" ] && base_slot="$(prop_value "$manifest" tipSlot)"
  if [ -f "$tip_file" ]; then
    kupo_slot="$(prop_from_file "$tip_file" kupo.most_recent_checkpoint)"
    ogmios_slot="$(prop_from_file "$tip_file" ogmios.tip.slot)"
    utxorpc_slot="$(prop_from_file "$tip_file" utxorpc.tip.slot)"
  fi
  if [[ "$base_slot" =~ ^[0-9]+$ ]]; then
    for served_slot in "$kupo_slot" "$ogmios_slot" "$utxorpc_slot"; do
      if [[ "$served_slot" =~ ^[0-9]+$ ]]; then
        checked=$((checked + 1))
        [ "$served_slot" -ge "$base_slot" ] || failed=1
      fi
    done
  fi
  verdict="unknown"
  if [ "$checked" -gt 0 ]; then
    if [ "$failed" -eq 0 ]; then verdict="pass"; else verdict="fail"; fi
  fi
  {
    printf 'manifest.tipSlot=%s\n' "$base_slot"
    printf 'served.kupo.most_recent_checkpoint=%s\n' "$kupo_slot"
    printf 'served.ogmios.tip.slot=%s\n' "$ogmios_slot"
    printf 'served.utxorpc.tip.slot=%s\n' "$utxorpc_slot"
    printf 'served.tip_sources_checked=%s\n' "$checked"
    printf 'verdict=%s\n' "$verdict"
  } >"$evidence"
}

verify_dex_available() {
  local statuses="$1" out="$2"
  local status verdict body body_status
  status="$(awk '$1 ~ /rich-dex-pools$/ {print $3}' "$statuses" | tail -n 1)"
  verdict="unknown"
  if [ "$status" = "200" ]; then
    verdict="pass"
  elif [ "$status" = "404" ]; then
    verdict="fail-404"
  elif [ -n "$status" ]; then
    verdict="fail-status-$status"
  fi
  body="$(dirname "$statuses")/$(capture_safe_label "$(basename "$(dirname "$statuses")")-rich-dex-pools").body"
  body_status="not-checked"
  if [ -s "$body" ]; then
    if grep -Eiq 'disabled|not[ _-]?available|use --immutabledb|use .*from-genesis|run .*cntDexExport|404' "$body"; then
      body_status="disabled-or-error"
      verdict="fail-disabled"
    else
      body_status="available"
    fi
  elif [ "$status" = "200" ]; then
    body_status="missing"
    verdict="fail-missing-body"
  fi
  {
    printf 'route=%s\n' "$DEX_POOLS_PATH"
    printf 'status=%s\n' "$status"
    printf 'body=%s\n' "$body"
    printf 'body_status=%s\n' "$body_status"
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
  local status_fail=0 shape_fail=0 count_fail=0 compared_counts=0
  mkdir -p "$out"
  : >"$out/status-comparison.tsv"
  : >"$out/shape-comparison.tsv"
  : >"$out/count-comparison.tsv"

  while IFS=$'\t' read -r label _ left_status _; do
    right_label="${label/lsm-/snapshot-}"
    right_status="$(awk -F'\t' -v l="$right_label" '$1 == l {print $3}' "$right/statuses.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "$left_status" "$right_label" "${right_status:-missing}" \
      >>"$out/status-comparison.tsv"
    if [ -z "$right_status" ] || [ "$left_status" != "$right_status" ]; then
      status_fail=1
    fi

    left_shape="$left/$(printf '%s' "$label" | tr '/:?&= ' '_______').shape.json"
    right_shape="$right/$(printf '%s' "$right_label" | tr '/:?&= ' '_______').shape.json"
    if [ -f "$left_shape" ] && [ -f "$right_shape" ] && diff -u "$left_shape" "$right_shape" >"$out/$label.shape.diff"; then
      printf '%s\tshape-match\n' "$label" >>"$out/shape-comparison.tsv"
      rm -f "$out/$label.shape.diff"
    else
      printf '%s\tshape-diff\t%s\n' "$label" "$out/$label.shape.diff" >>"$out/shape-comparison.tsv"
      shape_fail=1
    fi

    left_count="$(awk -F'\t' -v l="$label" '$1 == l {print $2}' "$left/counts.tsv" | tail -n 1)"
    right_count="$(awk -F'\t' -v l="$right_label" '$1 == l {print $2}' "$right/counts.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "${left_count:-n/a}" "$right_label" "${right_count:-n/a}" \
      >>"$out/count-comparison.tsv"
    if [[ "${left_count:-n/a}" =~ ^[0-9]+$ ]] && [[ "${right_count:-n/a}" =~ ^[0-9]+$ ]]; then
      compared_counts=$((compared_counts + 1))
      if [ "$left_count" != "$right_count" ]; then
        count_fail=1
      fi
    fi
  done <"$left/statuses.tsv"

  {
    if [ "$status_fail" -eq 0 ]; then printf 'status.verdict=pass\n'; else printf 'status.verdict=fail\n'; fi
    if [ "$shape_fail" -eq 0 ]; then printf 'shape.verdict=pass\n'; else printf 'shape.verdict=fail\n'; fi
    if [ "$count_fail" -eq 0 ]; then printf 'count.verdict=pass\n'; else printf 'count.verdict=fail\n'; fi
    printf 'count.compared=%s\n' "$compared_counts"
  } >"$out/comparison-verdict.properties"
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
  nohup env "BEAN_JAVA_OPTS=$BEAN_JAVA_OPTS" "${RUNTIME_CMD[@]}" >"$log_file" 2>&1 < /dev/null &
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

start_side_by_side() {
  mkdir_out
  local lsm_pid snapshot_pid lsm_alive snapshot_alive verdict
  check_port_overlap
  build_index_args_lsm
  build_runtime_command
  start_runtime lsm "$LSM_KUPO_PORT"
  build_index_args_snapshot
  build_runtime_command
  start_runtime snapshot "$SNAPSHOT_KUPO_PORT"
  probe_target lsm "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  verify_lsm_tip
  verify_dex_available "$OUT_DIR/lsm/statuses.tsv" "$OUT_DIR/lsm/dex-route-evidence.txt"
  probe_target snapshot "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  compare_probe_dirs "$OUT_DIR/lsm" "$OUT_DIR/snapshot" "$OUT_DIR/comparison"
  lsm_pid="$(cat "$OUT_DIR/runtime/lsm.pid")"
  snapshot_pid="$(cat "$OUT_DIR/runtime/snapshot.pid")"
  lsm_alive=fail
  snapshot_alive=fail
  kill -0 "$lsm_pid" >/dev/null 2>&1 && lsm_alive=pass
  kill -0 "$snapshot_pid" >/dev/null 2>&1 && snapshot_alive=pass
  verdict=pass
  if [ "$lsm_alive" != "pass" ] || [ "$snapshot_alive" != "pass" ]; then
    verdict=fail
  fi
  {
    printf 'verdict=%s\n' "$verdict"
    printf 'lsm_pid=%s\n' "$lsm_pid"
    printf 'snapshot_pid=%s\n' "$snapshot_pid"
    printf 'lsm_pid_alive_after_probe=%s\n' "$lsm_alive"
    printf 'snapshot_pid_alive_after_probe=%s\n' "$snapshot_alive"
    printf 'keep_started=true\n'
  } >"$OUT_DIR/side-by-side.properties"
  [ "$verdict" = "pass" ] || die "side-by-side runtimes did not remain alive after probes"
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

stop_started_runtimes() {
  mkdir_out
  local runtime_dir="$OUT_DIR/runtime"
  local pid_file count=0
  [ -d "$runtime_dir" ] || die "no runtime pid directory found: $runtime_dir"
  shopt -s nullglob
  for pid_file in "$runtime_dir"/*.pid; do
    stop_pid_file "$pid_file"
    count=$((count + 1))
  done
  shopt -u nullglob
  [ "$count" -gt 0 ] || die "no runtime pid files found under $runtime_dir"
  printf 'verdict=pass\nstopped_pid_files=%s\n' "$count" >"$OUT_DIR/runtime/stop-evidence.properties"
  write_report_index
}

restart_lsm() {
  mkdir_out
  inspect_generation
  record_restart_point before
  build_index_args_lsm
  build_runtime_command
  start_runtime lsm-before "$LSM_KUPO_PORT"
  probe_target lsm-before "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  stop_pid_file "$OUT_DIR/runtime/lsm-before.pid"
  build_index_args_lsm
  build_runtime_command
  start_runtime lsm-after "$LSM_KUPO_PORT"
  probe_target lsm-after "$LSM_KUPO_PORT" "$LSM_OGMIOS_PORT" "$LSM_UTXORPC_PORT" "$LSM_RICH_PORT"
  record_restart_point after
  restart_evidence
  if [ "${KEEP_STARTED:-0}" != "1" ]; then
    stop_pid_file "$OUT_DIR/runtime/lsm-after.pid"
  fi
  write_report_index
}

record_restart_point() {
  local label="$1"
  local out="$OUT_DIR/restart-$label.properties"
  local projection_hashes="$OUT_DIR/restart-$label-projection-files.tsv"
  local manifest="$LSM_DIR/bean-index-lsm.properties"
  local projection_manifest="$LSM_DIR/projections/bean-index-projections.properties"
  if [ -d "$LSM_DIR/projections" ]; then
    find "$LSM_DIR/projections" -maxdepth 1 -type f -print | sort | while IFS= read -r file; do
      printf '%s\t%s\n' "$(sha256_file "$file")" "${file#"$LSM_DIR"/}"
    done >"$projection_hashes"
  fi
  {
    printf 'timestamp=%s\n' "$(date -u +%FT%TZ)"
    if [ -f "$manifest" ]; then
      printf 'manifest.sha256=%s\n' "$(sha256_file "$manifest")"
      printf 'manifest.tipSlot=%s\n' "$(prop_value "$manifest" tipSlot)"
      printf 'manifest.tipHash=%s\n' "$(prop_value "$manifest" tipHash)"
    fi
    if [ -f "$projection_manifest" ]; then
      printf 'projection_manifest.sha256=%s\n' "$(sha256_file "$projection_manifest")"
    fi
    if [ -f "$projection_hashes" ]; then
      sha256_file "$projection_hashes" \
        | awk '{print "projection_file_sha256_tsv.sha256=" $1}'
    fi
  } >"$out"
}

restart_evidence() {
  local out="$OUT_DIR/restart-evidence.properties"
  local before="$OUT_DIR/restart-before.properties"
  local after="$OUT_DIR/restart-after.properties"
  local manifest_before manifest_after projection_before projection_after files_before files_after
  manifest_before="$(prop_from_file "$before" manifest.sha256)"
  manifest_after="$(prop_from_file "$after" manifest.sha256)"
  projection_before="$(prop_from_file "$before" projection_manifest.sha256)"
  projection_after="$(prop_from_file "$after" projection_manifest.sha256)"
  files_before="$(prop_from_file "$before" projection_file_sha256_tsv.sha256)"
  files_after="$(prop_from_file "$after" projection_file_sha256_tsv.sha256)"
  {
    printf 'manifest.sha256.before_restart=%s\n' "$manifest_before"
    printf 'manifest.sha256.after_restart=%s\n' "$manifest_after"
    printf 'projection_manifest.sha256.before_restart=%s\n' "$projection_before"
    printf 'projection_manifest.sha256.after_restart=%s\n' "$projection_after"
    printf 'projection_files.sha256.before_restart=%s\n' "$files_before"
    printf 'projection_files.sha256.after_restart=%s\n' "$files_after"
    if [ -n "$manifest_before" ] && [ "$manifest_before" = "$manifest_after" ]; then
      printf 'manifest_same_after_restart=pass\n'
    else
      printf 'manifest_same_after_restart=fail\n'
    fi
    if [ -n "$projection_before" ] && [ "$projection_before" = "$projection_after" ] \
        && [ -n "$files_before" ] && [ "$files_before" = "$files_after" ]; then
      printf 'projection_bundle_same_after_restart=pass\n'
    else
      printf 'projection_bundle_same_after_restart=fail\n'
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
      fetch_tip_block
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

tip_hash_for_fetch() {
  local source="${1:-}"
  if [ -n "$source" ] && [ -f "$source" ]; then
    jq -r '.result.id // .result.hash // .tip.hash // empty' "$source"
    return
  fi
  curl -fsS -H 'Content-Type: application/json' \
    -d '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"preview-lsm-fetch-tip"}' \
    "http://127.0.0.1:$LSM_OGMIOS_PORT/" \
    | jq -r '.result.id // .result.hash // empty'
}

fetch_tip_block() {
  mkdir_out
  require_jq_for_compare
  local hash source request_hex request_file status
  source="$OUT_DIR/live-follow-after.json"
  [ -f "$source" ] || source=""
  hash="$(tip_hash_for_fetch "$source")"
  if ! [[ "$hash" =~ ^[0-9a-fA-F]{64}$ ]]; then
    printf 'verdict=fail\nreason=invalid-tip-hash\nhash=%s\n' "$hash" \
      >"$OUT_DIR/lsm-utxorpc-fetchblock.properties"
    die "cannot fetch tip block: invalid 32-byte hex tip hash: ${hash:-missing}"
  fi

  request_hex="0a221220${hash}"
  request_file="$OUT_DIR/lsm-utxorpc-fetchblock.request.bin"
  printf '%s\n' "$request_hex" >"$OUT_DIR/lsm-utxorpc-fetchblock.request.hex"
  printf '%s' "$request_hex" | xxd -r -p >"$request_file"

  if [ "$FETCH_BLOCK_DRY_RUN" = "1" ]; then
    printf 'dry-run\n' >"$OUT_DIR/lsm-utxorpc-fetchblock.body"
    printf '200\n' >"$OUT_DIR/lsm-utxorpc-fetchblock.status"
    printf 'verdict=pass\nhash=%s\nrequest_hex=%s\nmode=dry-run\n' "$hash" "$request_hex" \
      >"$OUT_DIR/lsm-utxorpc-fetchblock.properties"
    write_report_index
    return 0
  fi

  status="$(curl -sS --connect-timeout "$CURL_CONNECT_TIMEOUT" --max-time "$CURL_TIMEOUT" \
    -w '%{http_code}' \
    -H 'Content-Type: application/proto' \
    -o "$OUT_DIR/lsm-utxorpc-fetchblock.body" \
    --data-binary "@$request_file" \
    "http://127.0.0.1:$LSM_UTXORPC_PORT/utxorpc.v1alpha.sync.SyncService/FetchBlock")"
  printf '%s\n' "$status" >"$OUT_DIR/lsm-utxorpc-fetchblock.status"
  if [ "$status" = "200" ] && [ -s "$OUT_DIR/lsm-utxorpc-fetchblock.body" ]; then
    printf 'verdict=pass\nhash=%s\nrequest_hex=%s\nmode=live\n' "$hash" "$request_hex" \
      >"$OUT_DIR/lsm-utxorpc-fetchblock.properties"
  else
    printf 'verdict=fail\nhash=%s\nrequest_hex=%s\nstatus=%s\nmode=live\n' "$hash" "$request_hex" "$status" \
      >"$OUT_DIR/lsm-utxorpc-fetchblock.properties"
    die "FetchBlock failed or returned an empty body; status=$status"
  fi
  write_report_index
}

rollback_template() {
  mkdir_out
  cat >"$OUT_DIR/rollback-evidence.md" <<'EOF'
# Preview LSM Rollback Evidence

Date:
Operator:
Runtime command:

After completing this template, also create rollback-evidence.properties with:

```properties
rollback_observed=pass
overlay_reverted=pass
projection_reverted=pass
rollback_source=synthetic|observed
rollback_from_slot=<positive integer>
rollback_to_slot=<positive integer>
```

Also capture these non-empty files under rollback/:

- before-tip.json
- after-tip.json
- before-overlay.json
- after-overlay.json
- before-projection.json
- after-projection.json
- event.log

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

status_for() {
  local file="$1" label="$2"
  [ -f "$file" ] || return 0
  awk -F'\t' -v l="$label" '$1 == l {print $3}' "$file" | tail -n 1
}

capture_safe_label() {
  printf '%s' "$1" | tr '/:?&= ' '_______'
}

prop_from_file() {
  local file="$1" key="$2"
  [ -f "$file" ] || return 0
  awk -F= -v k="$key" '$1 == k {print substr($0, index($0, "=") + 1)}' "$file" | tail -n 1
}

validation_row() {
  local verdict="$1" item="$2" evidence="$3" note="$4"
  printf '%s\t%s\t%s\t%s\n' "$verdict" "$item" "$evidence" "$note" >>"$OUT_DIR/todo-evidence.tsv"
  printf "| %s | %s | \`%s\` | %s |\n" "$verdict" "$item" "$evidence" "$note" >>"$OUT_DIR/todo-evidence.md"
}

validate_status_200() {
  local item="$1" file="$2" label="$3"
  local status dir safe body shape
  status="$(status_for "$file" "$label")"
  if [ "$status" != "200" ]; then
    validation_row FAIL "$item" "$file" "$label status=${status:-missing}"
    return 1
  fi
  validation_row PASS "$item" "$file" "$label returned 200"

  dir="$(dirname "$file")"
  safe="$(capture_safe_label "$label")"
  body="$dir/$safe.body"
  shape="$dir/$safe.shape.json"
  if [ ! -s "$body" ]; then
    validation_row FAIL "Require captured JSON route bodies and shapes in final evidence validation." \
      "$body" "$label body missing or empty"
    return 1
  fi
  if ! jq -e . "$body" >/dev/null 2>&1; then
    validation_row FAIL "Require captured JSON route bodies and shapes in final evidence validation." \
      "$body" "$label body is not valid JSON"
    return 1
  fi
  if [ ! -s "$shape" ]; then
    validation_row FAIL "Require captured JSON route bodies and shapes in final evidence validation." \
      "$shape" "$label shape missing or empty"
    return 1
  fi
  if grep -Fx 'non-json-or-jq-unavailable' "$shape" >/dev/null 2>&1; then
    validation_row FAIL "Require captured JSON route bodies and shapes in final evidence validation." \
      "$shape" "$label shape was not generated from JSON"
    return 1
  fi
  validation_row PASS "Require captured JSON route bodies and shapes in final evidence validation." \
    "$body" "$label body and shape are valid JSON evidence"
}

validate_file_exists() {
  local item="$1" file="$2"
  if [ -s "$file" ]; then
    validation_row PASS "$item" "$file" "file exists and is non-empty"
    return 0
  fi
  validation_row FAIL "$item" "$file" "missing or empty"
  return 1
}

validate_property_pass() {
  local item="$1" file="$2" key="$3"
  local value
  value="$(prop_from_file "$file" "$key")"
  if [ "$value" = "pass" ]; then
    validation_row PASS "$item" "$file" "$key=pass"
    return 0
  fi
  validation_row FAIL "$item" "$file" "$key=${value:-missing}"
  return 1
}

validate_property_equals() {
  local item="$1" file="$2" key="$3" expected="$4"
  local value
  value="$(prop_from_file "$file" "$key")"
  if [ "$value" = "$expected" ]; then
    validation_row PASS "$item" "$file" "$key=$expected"
    return 0
  fi
  validation_row FAIL "$item" "$file" "$key=${value:-missing}, expected=$expected"
  return 1
}

validate_property_positive_int() {
  local item="$1" file="$2" key="$3"
  local value
  value="$(prop_from_file "$file" "$key")"
  if [[ "$value" =~ ^[0-9]+$ ]] && [ "$value" -gt 0 ]; then
    validation_row PASS "$item" "$file" "$key=$value"
    return 0
  fi
  validation_row FAIL "$item" "$file" "$key=${value:-missing}, expected positive integer"
  return 1
}

validate_property_nonempty() {
  local item="$1" file="$2" key="$3"
  local value
  value="$(prop_from_file "$file" "$key")"
  if [ -n "$value" ] && [ "$value" != "null" ]; then
    validation_row PASS "$item" "$file" "$key=$value"
    return 0
  fi
  validation_row FAIL "$item" "$file" "$key=${value:-missing}"
  return 1
}

validate_file_contains() {
  local item="$1" file="$2" text="$3"
  if [ -f "$file" ] && grep -F -- "$text" "$file" >/dev/null; then
    validation_row PASS "$item" "$file" "contains $text"
    return 0
  fi
  validation_row FAIL "$item" "$file" "missing $text"
  return 1
}

validate_rollback_bundle() {
  local item="$1" root="$2"
  local props="$root/rollback-evidence.properties"
  local dir="$root/rollback"
  local fail=0 source from_slot to_slot
  validate_property_pass "$item" "$props" rollback_observed || fail=1
  validate_property_pass "$item" "$props" overlay_reverted || fail=1
  validate_property_pass "$item" "$props" projection_reverted || fail=1
  validate_property_nonempty "$item" "$props" rollback_source || fail=1
  validate_property_positive_int "$item" "$props" rollback_from_slot || fail=1
  validate_property_positive_int "$item" "$props" rollback_to_slot || fail=1
  source="$(prop_from_file "$props" rollback_source)"
  case "$source" in
    synthetic|observed)
      validation_row PASS "$item" "$props" "rollback_source=$source"
      ;;
    *)
      validation_row FAIL "$item" "$props" "rollback_source=${source:-missing}, expected synthetic|observed"
      fail=1
      ;;
  esac
  from_slot="$(prop_from_file "$props" rollback_from_slot)"
  to_slot="$(prop_from_file "$props" rollback_to_slot)"
  if [[ "$from_slot" =~ ^[0-9]+$ ]] && [[ "$to_slot" =~ ^[0-9]+$ ]] && [ "$to_slot" -lt "$from_slot" ]; then
    validation_row PASS "$item" "$props" "rollback slot direction $from_slot -> $to_slot"
  else
    validation_row FAIL "$item" "$props" "rollback_from_slot=${from_slot:-missing}, rollback_to_slot=${to_slot:-missing}, expected to < from"
    fail=1
  fi
  validate_file_exists "$item" "$dir/before-tip.json" || fail=1
  validate_file_exists "$item" "$dir/after-tip.json" || fail=1
  validate_file_exists "$item" "$dir/before-overlay.json" || fail=1
  validate_file_exists "$item" "$dir/after-overlay.json" || fail=1
  validate_file_exists "$item" "$dir/before-projection.json" || fail=1
  validate_file_exists "$item" "$dir/after-projection.json" || fail=1
  validate_file_exists "$item" "$dir/event.log" || fail=1
  return "$fail"
}

validate_status_label_present() {
  local item="$1" file="$2" label="$3"
  if [ -f "$file" ] && awk -F'\t' -v l="$label" '$1 == l {found=1} END {exit found ? 0 : 1}' "$file"; then
    validation_row PASS "$item" "$file" "$label present"
    return 0
  fi
  validation_row FAIL "$item" "$file" "$label missing"
  return 1
}

validate_comparison_label_present() {
  local item="$1" file="$2" label="$3"
  if [ -f "$file" ] && awk -F'\t' -v l="$label" '$1 == l {found=1} END {exit found ? 0 : 1}' "$file"; then
    validation_row PASS "$item" "$file" "$label compared"
    return 0
  fi
  validation_row FAIL "$item" "$file" "$label comparison missing"
  return 1
}

validate_fetchblock_live() {
  local item="Verify a followed block is available through volatile block store reads."
  local props="${1:-$OUT_DIR/lsm-utxorpc-fetchblock.properties}"
  local after="${2:-$OUT_DIR/live-follow-after.json}"
  local body="${3:-$OUT_DIR/lsm-utxorpc-fetchblock.body}"
  local item_override="${4:-}"
  local hash expected_hash
  [ -n "$item_override" ] && item="$item_override"
  validate_file_exists "$item" "$body" || return 1
  validate_property_pass "$item" "$props" verdict || return 1
  validate_property_equals "$item" "$props" mode live || return 1
  hash="$(prop_from_file "$props" hash)"
  expected_hash=""
  if [ -f "$after" ]; then
    expected_hash="$(jq -r '.result.id // .result.hash // .tip.hash // empty' "$after")"
  fi
  if [ -n "$expected_hash" ] && [ "$hash" = "$expected_hash" ]; then
    validation_row PASS "$item" "$props" "hash matches live-follow-after.json"
    return 0
  fi
  validation_row FAIL "$item" "$props" "hash=${hash:-missing}, expected=${expected_hash:-missing}"
  return 1
}

validate_report_location() {
  local item="$1"
  case "$OUT_DIR" in
    "$ROOT"/lode/reports/preview-lsm-smoke/*)
      validation_row PASS "$item" "$OUT_DIR" "evidence bundle is under lode/reports/preview-lsm-smoke"
      return 0
      ;;
    *)
      if [ "$ALLOW_OUTSIDE_LODE_REPORT" = "1" ]; then
        validation_row PASS "$item" "$OUT_DIR" "outside lode allowed by ALLOW_OUTSIDE_LODE_REPORT=1"
        return 0
      fi
      validation_row FAIL "$item" "$OUT_DIR" "evidence bundle is not under lode/reports/preview-lsm-smoke"
      return 1
      ;;
  esac
}

require_lode_report_artifact() {
  local item="Require final OKF lode report artifact before marking the report todo complete."
  if [ ! -s "$REPORT_FILE" ]; then
    validation_row FAIL "$item" "$REPORT_FILE" "missing or empty final report"
    write_todo_finalization
    die "final lode report is required before completing validated todos: $REPORT_FILE"
  fi
  case "$REPORT_FILE" in
    "$ROOT"/lode/reports/*)
      ;;
    *)
      if [ "$ALLOW_OUTSIDE_LODE_REPORT" != "1" ]; then
        validation_row FAIL "$item" "$REPORT_FILE" "report is not under lode/reports"
        write_todo_finalization
        die "final lode report must be under lode/reports unless ALLOW_OUTSIDE_LODE_REPORT=1"
      fi
      ;;
  esac
  if ! head -1 "$REPORT_FILE" | grep -Fx -- '---' >/dev/null; then
    validation_row FAIL "$item" "$REPORT_FILE" "missing OKF front matter"
    write_todo_finalization
    die "final lode report does not start with OKF front matter: $REPORT_FILE"
  fi
  if ! grep -Fx 'type: Report' "$REPORT_FILE" >/dev/null; then
    validation_row FAIL "$item" "$REPORT_FILE" "missing type: Report"
    write_todo_finalization
    die "final lode report is missing type: Report: $REPORT_FILE"
  fi
  validation_row PASS "$item" "$REPORT_FILE" "final OKF report exists"
}

write_todo_finalization() {
  local out="$OUT_DIR/todo-finalization.md"
  local pass fail
  pass="$(awk -F'\t' '$1 == "PASS" {count++} END {print count + 0}' "$OUT_DIR/todo-evidence.tsv" 2>/dev/null || printf 0)"
  fail="$(awk -F'\t' '$1 == "FAIL" {count++} END {print count + 0}' "$OUT_DIR/todo-evidence.tsv" 2>/dev/null || printf 0)"
  {
    printf '# Preview LSM Todo Finalization\n\n'
    printf -- "- PASS evidence rows: \`%s\`\n" "$pass"
    printf -- "- FAIL evidence rows: \`%s\`\n\n" "$fail"
    printf '## Evidence Table\n\n'
    printf "%s\n\n" "See [\`todo-evidence.md\`](todo-evidence.md)."
    printf '## Current Open Todo Lines\n\n'
    grep -nE '\[ \]' "$TODO_FILE" \
      | sed 's/^/- /' || true
  } >"$out"
}

preview_smoke_todo_items() {
  cat <<'EOF'
Verify preview can run LSM and snapshot services side by side on alternate ports.
Verify public cutover does not change public ports or domains.
Choose one preview smoke `OUT_DIR` under `lode/reports/preview-lsm-smoke/<timestamp>`.
Export the shared smoke environment: `NETWORK`, `OUT_DIR`, `LSM_DIR`, `IMMUTABLEDB`, and `PUBLIC_BASE_URL`.
Run `scripts/bean-index-preview-smoke.sh preflight` with the final smoke environment.
Resolve every failed strict preflight check before starting preview runtime evidence capture.
Build or identify the preview LSM generation that `LSM_DIR` will point at.
Run `scripts/bean-index-preview-smoke.sh inspect-generation` against that exact `LSM_DIR`.
Save generation manifest, projection manifest, projection hash, schema, network, and tip evidence in the shared `OUT_DIR`.
Start the LSM runtime through `scripts/bean-index-preview-smoke.sh start-side-by-side`.
Start the snapshot comparison runtime through `scripts/bean-index-preview-smoke.sh start-side-by-side`.
Confirm both alternate-port runtimes stay alive after direct route probes.
Capture direct LSM route bodies, statuses, JSON shapes, Ogmios tip, and UtxoRPC tip with `smoke-direct`.
Capture snapshot comparison route bodies, statuses, JSON shapes, and counts with `compare-snapshot`.
Verify DEX direct route evidence says the route is available and not disabled or 404.
Verify served Kupo, Ogmios, and UtxoRPC tips are at or newer than the LSM manifest tip.
Run `scripts/bean-index-preview-smoke.sh restart-lsm` against the same generation.
Confirm restart evidence reports unchanged LSM manifest and projection bundle hashes.
Run `scripts/bean-index-preview-smoke.sh wait-live-follow` and capture one advanced live tip.
Run `scripts/bean-index-preview-smoke.sh fetch-tip-block` and capture live `FetchBlock` evidence for the followed block.
Fill in rollback evidence from a safe synthetic or observed rollback inside the live window.
Run `scripts/bean-index-preview-smoke.sh public-baseline` before preview public cutover.
Record the exact public cutover command, revision, or service state with `record-public-cutover`.
Switch preview public service to the LSM backend without deleting snapshot service data.
Run fresh direct LSM smoke after cutover so public-after can compare against current LSM evidence.
Run `scripts/bean-index-preview-smoke.sh public-after` after preview public cutover.
Run `scripts/bean-index-preview-smoke.sh public-smoke` against the post-cutover public routes.
Run `scripts/bean-index-preview-smoke.sh snapshot-after` to prove snapshot comparison service/data stayed intact.
Repeat restart, live-follow, `FetchBlock`, and rollback checks after public cutover.
Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` to copy post-cutover evidence into `post-cutover/`.
Stop harness-started alternate-port runtimes with `scripts/bean-index-preview-smoke.sh stop-started-runtimes`.
Run `scripts/bean-index-preview-smoke.sh validate-evidence` and fix every failed evidence item.
Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` with the same `OUT_DIR` and `REPORT_FILE`.
Build a complete preview LSM generation.
Confirm preview LSM generation includes a projection bundle.
Record preview LSM manifest tip and projection manifest hashes before runtime start.
Start LSM runtime on alternate local ports.
Start or keep snapshot runtime on comparison ports.
Capture exact LSM runtime command and environment variables.
Capture exact snapshot comparison command and environment variables.
Capture `GET /health` output from LSM runtime.
Capture `GET /matches` output from LSM runtime.
Capture `GET /rich/cnt/tokens?limit=0` output from LSM runtime.
Capture `GET /rich/dex/pools` output from LSM runtime.
Capture UtxoRPC `ReadTip` output from LSM runtime.
Capture Ogmios `queryNetwork/tip` or existing equivalent from LSM runtime.
Compare LSM and snapshot route response statuses.
Compare LSM and snapshot JSON shapes.
Compare selected route counts where they are expected to match.
Verify LSM tip is at or newer than the base LSM tip.
Verify DEX routes are available and not disabled or 404.
Restart LSM runtime.
Repeat smoke checks after restart.
Confirm restart reuses the same LSM manifest and projection bundle without rebuild.
Exercise live follow for at least one block.
Verify a followed block advances the served tip.
Verify a followed block is available through volatile block store reads.
Exercise rollback inside the live window if a safe synthetic or observed rollback path is available.
Verify rollback reverts live overlay state.
Verify rollback reverts projection state.
Switch preview public service to LSM.
Keep snapshot service and data intact after cutover.
Repeat restart, live-follow, and rollback-window checks after cutover.
Record preview smoke results in `lode/reports/`.
EOF
}

mark_todo_done() {
  local item="$1" tmp rc
  [ -f "$TODO_FILE" ] || die "TODO_FILE does not exist: $TODO_FILE"
  tmp="$TODO_FILE.tmp.$$"
  set +e
  awk -v item="$item" '
    $0 == "- [ ] " item { $0 = "- [x] " item; changed = 1; found = 1 }
    $0 == "- [x] " item { found = 1 }
    { print }
    END {
      if (!found) exit 2
      if (changed) exit 0
      exit 3
    }
  ' "$TODO_FILE" >"$tmp"
  rc=$?
  set -e
  case "$rc" in
    0)
      mv "$tmp" "$TODO_FILE"
      ;;
    3)
      rm -f "$tmp"
      ;;
    *)
      rm -f "$tmp"
      die "todo item not found in $TODO_FILE: $item"
      ;;
  esac
}

complete_validated_todos() {
  validate_evidence
  require_lode_report_artifact
  local item
  while IFS= read -r item; do
    [ -n "$item" ] || continue
    mark_todo_done "$item"
  done < <(preview_smoke_todo_items)
  write_todo_finalization
  write_report_index
  log "Marked validated preview smoke todos complete in $TODO_FILE"
}

validate_evidence() {
  mkdir_out
  local fail=0
  : >"$OUT_DIR/todo-evidence.tsv"
  {
    printf '# Preview LSM Todo Evidence\n\n'
    printf '| Verdict | Todo item | Evidence | Note |\n'
    printf '|---|---|---|---|\n'
  } >"$OUT_DIR/todo-evidence.md"

  validate_property_pass "Run preview smoke preflight before generation, runtime, and cutover evidence capture." \
    "$OUT_DIR/preflight.properties" verdict || fail=1
  validate_file_exists "Run preview smoke preflight before generation, runtime, and cutover evidence capture." \
    "$OUT_DIR/preflight/preflight.tsv" || fail=1

  validate_file_exists "Build a complete preview LSM generation." \
    "$OUT_DIR/generation/manifest-evidence.properties" || fail=1
  validate_property_nonempty "Validate generation manifest schema/network/tip fields in final evidence validation." \
    "$OUT_DIR/generation/manifest-evidence.properties" schemaVersion || fail=1
  validate_property_equals "Validate generation manifest schema/network/tip fields in final evidence validation." \
    "$OUT_DIR/generation/manifest-evidence.properties" network "$NETWORK" || fail=1
  validate_property_positive_int "Validate generation manifest schema/network/tip fields in final evidence validation." \
    "$OUT_DIR/generation/manifest-evidence.properties" tipSlot || fail=1
  validate_property_nonempty "Validate generation manifest schema/network/tip fields in final evidence validation." \
    "$OUT_DIR/generation/manifest-evidence.properties" tipHash || fail=1
  validate_file_exists "Confirm preview LSM generation includes a projection bundle." \
    "$OUT_DIR/generation/projection-file-sha256.tsv" || fail=1
  validate_property_pass "Confirm preview LSM generation includes a projection bundle." \
    "$OUT_DIR/generation/projection-consistency.properties" verdict || fail=1
  validate_property_pass "Validate projection manifest paths, hashes, and tips, not just main manifest entries." \
    "$OUT_DIR/generation/projection-manifest-consistency.properties" verdict || fail=1
  validate_file_exists "Record preview LSM manifest tip and projection manifest hashes before runtime start." \
    "$OUT_DIR/generation/manifest-evidence.properties" || fail=1
  validate_file_exists "Record preview LSM manifest tip and projection manifest hashes before runtime start." \
    "$OUT_DIR/generation/projection-manifest-evidence.properties" || fail=1

  validate_file_exists "Start LSM runtime on alternate local ports." \
    "$OUT_DIR/lsm/statuses.tsv" || fail=1
  validate_file_exists "Start or keep snapshot runtime on comparison ports." \
    "$OUT_DIR/snapshot/statuses.tsv" || fail=1
  validate_property_pass "Verify preview can run LSM and snapshot services side by side on alternate ports." \
    "$OUT_DIR/port-overlap.properties" verdict || fail=1
  validate_property_pass "Verify preview can run LSM and snapshot services side by side on alternate ports." \
    "$OUT_DIR/side-by-side.properties" verdict || fail=1
  validate_property_positive_int "Require side-by-side PID/keep-started evidence, not just verdict pass." \
    "$OUT_DIR/side-by-side.properties" lsm_pid || fail=1
  validate_property_positive_int "Require side-by-side PID/keep-started evidence, not just verdict pass." \
    "$OUT_DIR/side-by-side.properties" snapshot_pid || fail=1
  validate_property_pass "Record side-by-side runtime liveness after probes and validate it." \
    "$OUT_DIR/side-by-side.properties" lsm_pid_alive_after_probe || fail=1
  validate_property_pass "Record side-by-side runtime liveness after probes and validate it." \
    "$OUT_DIR/side-by-side.properties" snapshot_pid_alive_after_probe || fail=1
  validate_property_equals "Require side-by-side PID/keep-started evidence, not just verdict pass." \
    "$OUT_DIR/side-by-side.properties" keep_started true || fail=1
  validate_file_exists "Capture exact LSM runtime command and environment variables." \
    "$OUT_DIR/runtime/lsm.command" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/lsm.command" "--backend=lsm" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/lsm.command" "--lsm-dir=" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/lsm.command" "--immutabledb=" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/lsm.command" "--network=$NETWORK" || fail=1
  validate_file_exists "Capture exact LSM runtime command and environment variables." \
    "$OUT_DIR/runtime/lsm.environment.properties" || fail=1
  validate_file_exists "Capture exact snapshot comparison command and environment variables." \
    "$OUT_DIR/runtime/snapshot.command" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/snapshot.command" "--backend=snapshot" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/snapshot.command" "--snapshot=" || fail=1
  validate_file_contains "Validate captured runtime commands contain required backend flags." \
    "$OUT_DIR/runtime/snapshot.command" "--network=$NETWORK" || fail=1
  validate_file_exists "Capture exact snapshot comparison command and environment variables." \
    "$OUT_DIR/runtime/snapshot.environment.properties" || fail=1

  validate_status_200 "Capture GET /health output from LSM runtime." \
    "$OUT_DIR/lsm/statuses.tsv" lsm-kupo-health || fail=1
  validate_status_200 "Capture GET /matches output from LSM runtime." \
    "$OUT_DIR/lsm/statuses.tsv" lsm-kupo-matches || fail=1
  validate_status_200 "Capture GET /rich/cnt/tokens?limit=0 output from LSM runtime." \
    "$OUT_DIR/lsm/statuses.tsv" lsm-rich-cnt-tokens || fail=1
  validate_status_200 "Capture GET /rich/dex/pools output from LSM runtime." \
    "$OUT_DIR/lsm/statuses.tsv" lsm-rich-dex-pools || fail=1
  validate_status_200 "Capture UtxoRPC ReadTip output from LSM runtime." \
    "$OUT_DIR/lsm/statuses.tsv" lsm-utxorpc-readtip || fail=1
  validate_status_200 "Capture Ogmios queryNetwork/tip output from LSM runtime." \
    "$OUT_DIR/lsm/statuses.tsv" lsm-ogmios-tip || fail=1

  validate_file_exists "Compare LSM and snapshot route response statuses." \
    "$OUT_DIR/comparison/status-comparison.tsv" || fail=1
  validate_comparison_label_present "Require expected route coverage in LSM-vs-snapshot comparison validation." \
    "$OUT_DIR/comparison/status-comparison.tsv" lsm-kupo-health || fail=1
  validate_comparison_label_present "Require expected route coverage in LSM-vs-snapshot comparison validation." \
    "$OUT_DIR/comparison/status-comparison.tsv" lsm-kupo-matches || fail=1
  validate_comparison_label_present "Require expected route coverage in LSM-vs-snapshot comparison validation." \
    "$OUT_DIR/comparison/status-comparison.tsv" lsm-rich-cnt-tokens || fail=1
  validate_comparison_label_present "Require expected route coverage in LSM-vs-snapshot comparison validation." \
    "$OUT_DIR/comparison/status-comparison.tsv" lsm-rich-dex-pools || fail=1
  validate_comparison_label_present "Require expected route coverage in LSM-vs-snapshot comparison validation." \
    "$OUT_DIR/comparison/status-comparison.tsv" lsm-ogmios-tip || fail=1
  validate_comparison_label_present "Require expected route coverage in LSM-vs-snapshot comparison validation." \
    "$OUT_DIR/comparison/status-comparison.tsv" lsm-utxorpc-readtip || fail=1
  validate_property_pass "Compare LSM and snapshot route response statuses." \
    "$OUT_DIR/comparison/comparison-verdict.properties" status.verdict || fail=1
  validate_file_exists "Compare LSM and snapshot JSON shapes." \
    "$OUT_DIR/comparison/shape-comparison.tsv" || fail=1
  validate_property_pass "Compare LSM and snapshot JSON shapes." \
    "$OUT_DIR/comparison/comparison-verdict.properties" shape.verdict || fail=1
  if [ -f "$OUT_DIR/comparison/shape-comparison.tsv" ] \
      && grep -q $'\tshape-diff' "$OUT_DIR/comparison/shape-comparison.tsv"; then
    validation_row FAIL "Compare LSM and snapshot JSON shapes." \
      "$OUT_DIR/comparison/shape-comparison.tsv" "shape-diff present"
    fail=1
  elif [ -f "$OUT_DIR/comparison/shape-comparison.tsv" ]; then
    validation_row PASS "Compare LSM and snapshot JSON shapes." \
      "$OUT_DIR/comparison/shape-comparison.tsv" "no shape-diff entries"
  fi
  validate_file_exists "Compare selected route counts where they are expected to match." \
    "$OUT_DIR/comparison/count-comparison.tsv" || fail=1
  validate_property_pass "Compare selected route counts where they are expected to match." \
    "$OUT_DIR/comparison/comparison-verdict.properties" count.verdict || fail=1
  validate_property_positive_int "Require non-zero selected count comparison coverage in LSM-vs-snapshot validation." \
    "$OUT_DIR/comparison/comparison-verdict.properties" count.compared || fail=1
  validate_property_pass "Verify LSM tip is at or newer than the base LSM tip." \
    "$OUT_DIR/lsm/tip-vs-manifest.properties" verdict || fail=1
  validate_property_pass "Verify DEX routes are available and not disabled or 404." \
    "$OUT_DIR/lsm/dex-route-evidence.txt" verdict || fail=1

  validate_file_exists "Restart LSM runtime." \
    "$OUT_DIR/restart-evidence.properties" || fail=1
  validate_file_exists "Repeat smoke checks after restart." \
    "$OUT_DIR/lsm-after/statuses.tsv" || fail=1
  validate_status_200 "Require after-restart smoke statuses for every expected LSM route." \
    "$OUT_DIR/lsm-after/statuses.tsv" lsm-after-kupo-health || fail=1
  validate_status_200 "Require after-restart smoke statuses for every expected LSM route." \
    "$OUT_DIR/lsm-after/statuses.tsv" lsm-after-kupo-matches || fail=1
  validate_status_200 "Require after-restart smoke statuses for every expected LSM route." \
    "$OUT_DIR/lsm-after/statuses.tsv" lsm-after-rich-cnt-tokens || fail=1
  validate_status_200 "Require after-restart smoke statuses for every expected LSM route." \
    "$OUT_DIR/lsm-after/statuses.tsv" lsm-after-rich-dex-pools || fail=1
  validate_status_200 "Require after-restart smoke statuses for every expected LSM route." \
    "$OUT_DIR/lsm-after/statuses.tsv" lsm-after-ogmios-tip || fail=1
  validate_status_200 "Require after-restart smoke statuses for every expected LSM route." \
    "$OUT_DIR/lsm-after/statuses.tsv" lsm-after-utxorpc-readtip || fail=1
  if [ "$(prop_from_file "$OUT_DIR/restart-evidence.properties" rebuild_requested)" = "false" ]; then
    validation_row PASS "Confirm restart reuses the same LSM manifest and projection bundle without rebuild." \
      "$OUT_DIR/restart-evidence.properties" "rebuild_requested=false"
  else
    validation_row FAIL "Confirm restart reuses the same LSM manifest and projection bundle without rebuild." \
      "$OUT_DIR/restart-evidence.properties" "rebuild_requested is not false"
    fail=1
  fi
  validate_property_pass "Confirm restart reuses the same LSM manifest and projection bundle without rebuild." \
    "$OUT_DIR/restart-evidence.properties" manifest_same_after_restart || fail=1
  validate_property_pass "Confirm restart reuses the same LSM manifest and projection bundle without rebuild." \
    "$OUT_DIR/restart-evidence.properties" projection_bundle_same_after_restart || fail=1

  validate_property_pass "Exercise live follow for at least one block." \
    "$OUT_DIR/live-follow-evidence.properties" verdict || fail=1
  validate_property_pass "Verify a followed block advances the served tip." \
    "$OUT_DIR/live-follow-evidence.properties" verdict || fail=1
  validate_fetchblock_live || fail=1

  validate_rollback_bundle "Exercise rollback inside the live window if a safe synthetic or observed rollback path is available." \
    "$OUT_DIR" || fail=1
  validate_property_pass "Verify rollback reverts live overlay state." \
    "$OUT_DIR/rollback-evidence.properties" overlay_reverted || fail=1
  validate_file_exists "Verify rollback reverts live overlay state." \
    "$OUT_DIR/rollback/before-overlay.json" || fail=1
  validate_file_exists "Verify rollback reverts live overlay state." \
    "$OUT_DIR/rollback/after-overlay.json" || fail=1
  validate_property_pass "Verify rollback reverts projection state." \
    "$OUT_DIR/rollback-evidence.properties" projection_reverted || fail=1
  validate_file_exists "Verify rollback reverts projection state." \
    "$OUT_DIR/rollback/before-projection.json" || fail=1
  validate_file_exists "Verify rollback reverts projection state." \
    "$OUT_DIR/rollback/after-projection.json" || fail=1

  validate_property_pass "Verify public cutover does not change public ports or domains." \
    "$OUT_DIR/public-comparison/public-verdict.properties" status.verdict || fail=1
  validate_property_pass "Verify public cutover does not change public ports or domains." \
    "$OUT_DIR/public-comparison/public-verdict.properties" shape.verdict || fail=1
  validate_property_pass "Verify public cutover does not change public ports or domains." \
    "$OUT_DIR/public-comparison/public-verdict.properties" url.verdict || fail=1
  validate_file_exists "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" || fail=1
  validate_file_exists "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" public-before-kupo-health || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" public-before-kupo-matches || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" public-before-rich-cnt-tokens || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" public-before-rich-dex-pools || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" public-before-ogmios-tip || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-before/statuses.tsv" public-before-utxorpc-readtip || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" public-after-kupo-health || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" public-after-kupo-matches || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" public-after-rich-cnt-tokens || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" public-after-rich-dex-pools || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" public-after-ogmios-tip || fail=1
  validate_status_200 "Require public before/after artifacts for cutover validation." \
    "$OUT_DIR/public-after/statuses.tsv" public-after-utxorpc-readtip || fail=1
  validate_status_200 "Verify public cutover does not change public ports or domains." \
    "$OUT_DIR/public/statuses.tsv" public-kupo-health || fail=1
  validate_status_200 "Require all public smoke routes in final public cutover validation." \
    "$OUT_DIR/public/statuses.tsv" public-kupo-matches || fail=1
  validate_status_200 "Verify public cutover does not change public ports or domains." \
    "$OUT_DIR/public/statuses.tsv" public-rich-cnt-tokens || fail=1
  validate_status_200 "Verify public cutover does not change public ports or domains." \
    "$OUT_DIR/public/statuses.tsv" public-rich-dex-pools || fail=1
  validate_status_200 "Switch preview public service to LSM." \
    "$OUT_DIR/public/statuses.tsv" public-ogmios-tip || fail=1
  validate_status_200 "Require all public smoke routes in final public cutover validation." \
    "$OUT_DIR/public/statuses.tsv" public-utxorpc-readtip || fail=1
  validate_property_pass "Capture exact public cutover command, revision, or service state before public-after validation." \
    "$OUT_DIR/public-cutover.properties" verdict || fail=1
  validate_property_nonempty "Capture exact public cutover command, revision, or service state before public-after validation." \
    "$OUT_DIR/public-cutover.properties" cutover_evidence || fail=1
  validate_property_pass "Switch preview public service to LSM." \
    "$OUT_DIR/public-lsm-comparison/public-lsm-verdict.properties" status.verdict || fail=1
  validate_property_pass "Switch preview public service to LSM." \
    "$OUT_DIR/public-lsm-comparison/public-lsm-verdict.properties" shape.verdict || fail=1
  validate_property_pass "Switch preview public service to LSM." \
    "$OUT_DIR/public-lsm-comparison/public-lsm-verdict.properties" tip.verdict || fail=1
  validate_file_exists "Keep snapshot service and data intact after cutover." \
    "$OUT_DIR/snapshot/statuses.tsv" || fail=1
  validate_file_exists "Keep snapshot service and data intact after cutover." \
    "$OUT_DIR/snapshot-after/statuses.tsv" || fail=1
  validate_property_pass "Keep snapshot service and data intact after cutover." \
    "$OUT_DIR/snapshot-intact/snapshot-intact.properties" status.verdict || fail=1
  validate_property_pass "Keep snapshot service and data intact after cutover." \
    "$OUT_DIR/snapshot-intact/snapshot-intact.properties" shape.verdict || fail=1
  validate_property_pass "Require snapshot-after count verdict in snapshot intact validation." \
    "$OUT_DIR/snapshot-intact/snapshot-intact.properties" count.verdict || fail=1
  validate_property_pass "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/evidence.properties" verdict || fail=1
  validate_property_pass "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/restart-evidence.properties" manifest_same_after_restart || fail=1
  validate_property_pass "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/restart-evidence.properties" projection_bundle_same_after_restart || fail=1
  validate_property_pass "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/live-follow-evidence.properties" verdict || fail=1
  validate_file_exists "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/lsm-utxorpc-fetchblock.body" || fail=1
  validate_property_pass "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/lsm-utxorpc-fetchblock.properties" verdict || fail=1
  validate_property_equals "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover/lsm-utxorpc-fetchblock.properties" mode live || fail=1
  validate_fetchblock_live \
    "$OUT_DIR/post-cutover/lsm-utxorpc-fetchblock.properties" \
    "$OUT_DIR/post-cutover/live-follow-after.json" \
    "$OUT_DIR/post-cutover/lsm-utxorpc-fetchblock.body" \
    "Require post-cutover FetchBlock hash to match post-cutover live-follow tip." || fail=1
  validate_rollback_bundle "Repeat restart, live-follow, and rollback-window checks after cutover." \
    "$OUT_DIR/post-cutover" || fail=1
  validate_property_pass "Stop harness-started alternate-port runtimes with scripts/bean-index-preview-smoke.sh stop-started-runtimes." \
    "$OUT_DIR/runtime/stop-evidence.properties" verdict || fail=1
  validate_file_exists "Record preview smoke results in lode/reports/." \
    "$OUT_DIR/README.md" || fail=1
  validate_report_location "Record preview smoke results in lode/reports/." || fail=1

  write_todo_finalization
  write_report_index
  if [ "$fail" -eq 0 ]; then
    log "Evidence validation passed: $OUT_DIR/todo-evidence.md"
  else
    warn "Evidence validation failed: $OUT_DIR/todo-evidence.md"
  fi
  return "$fail"
}

public_probe() {
  local name="$1"
  [ -n "$PUBLIC_BASE_URL" ] || die "PUBLIC_BASE_URL is required for public-smoke"
  mkdir_out
  local dir="$OUT_DIR/$name"
  mkdir -p "$dir"
  : >"$dir/statuses.tsv"
  : >"$dir/counts.tsv"
  append_env_report "$dir/environment.properties"
  curl_capture "$name-kupo-health" GET "$PUBLIC_BASE_URL/health" "" "$dir"
  curl_capture "$name-kupo-matches" GET "$PUBLIC_BASE_URL$PUBLIC_MATCHES_PATH" "" "$dir"
  curl_capture "$name-rich-cnt-tokens" GET "$PUBLIC_BASE_URL$PUBLIC_TOKENS_PATH" "" "$dir"
  curl_capture "$name-rich-dex-pools" GET "$PUBLIC_BASE_URL$PUBLIC_DEX_POOLS_PATH" "" "$dir"
  curl_capture "$name-ogmios-tip" POST "$PUBLIC_BASE_URL/ogmios" \
    '{"jsonrpc":"2.0","method":"queryNetwork/tip","params":{},"id":"preview-lsm-public-smoke"}' "$dir"
  curl_capture "$name-utxorpc-readtip" POST \
    "$PUBLIC_BASE_URL/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip" '{}' "$dir"
  extract_tip "$dir" "$name"
  log "Captured public smoke to $dir"
}

compare_public_probe_dirs() {
  local before="$OUT_DIR/public-before" after="$OUT_DIR/public-after" out="$OUT_DIR/public-comparison"
  local label after_label before_status after_status before_url after_url before_shape after_shape before_count after_count
  local status_fail=0 shape_fail=0 count_fail=0 url_fail=0
  mkdir -p "$out"
  : >"$out/status-comparison.tsv"
  : >"$out/url-comparison.tsv"
  : >"$out/shape-comparison.tsv"
  : >"$out/count-comparison.tsv"

  while IFS=$'\t' read -r label _ before_status before_url; do
    after_label="${label/public-before-/public-after-}"
    after_status="$(awk -F'\t' -v l="$after_label" '$1 == l {print $3}' "$after/statuses.tsv" | tail -n 1)"
    after_url="$(awk -F'\t' -v l="$after_label" '$1 == l {print $4}' "$after/statuses.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "$before_status" "$after_label" "${after_status:-missing}" \
      >>"$out/status-comparison.tsv"
    if [ -z "$after_status" ] || [ "$before_status" != "$after_status" ]; then
      status_fail=1
    fi
    printf '%s\t%s\t%s\t%s\n' "$label" "$before_url" "$after_label" "${after_url:-missing}" \
      >>"$out/url-comparison.tsv"
    if [ -z "$after_url" ] || [ "$before_url" != "$after_url" ]; then
      url_fail=1
    fi

    before_shape="$before/$(printf '%s' "$label" | tr '/:?&= ' '_______').shape.json"
    after_shape="$after/$(printf '%s' "$after_label" | tr '/:?&= ' '_______').shape.json"
    if [ -f "$before_shape" ] && [ -f "$after_shape" ] && diff -u "$before_shape" "$after_shape" >"$out/$label.shape.diff"; then
      printf '%s\tshape-match\n' "$label" >>"$out/shape-comparison.tsv"
      rm -f "$out/$label.shape.diff"
    else
      printf '%s\tshape-diff\t%s\n' "$label" "$out/$label.shape.diff" >>"$out/shape-comparison.tsv"
      shape_fail=1
    fi

    before_count="$(awk -F'\t' -v l="$label" '$1 == l {print $2}' "$before/counts.tsv" | tail -n 1)"
    after_count="$(awk -F'\t' -v l="$after_label" '$1 == l {print $2}' "$after/counts.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "${before_count:-n/a}" "$after_label" "${after_count:-n/a}" \
      >>"$out/count-comparison.tsv"
    if [[ "${before_count:-n/a}" =~ ^[0-9]+$ ]] && [[ "${after_count:-n/a}" =~ ^[0-9]+$ ]] \
        && [ "$before_count" != "$after_count" ]; then
      count_fail=1
    fi
  done <"$before/statuses.tsv"

  {
    if [ "$status_fail" -eq 0 ]; then printf 'status.verdict=pass\n'; else printf 'status.verdict=fail\n'; fi
    if [ "$shape_fail" -eq 0 ]; then printf 'shape.verdict=pass\n'; else printf 'shape.verdict=fail\n'; fi
    if [ "$count_fail" -eq 0 ]; then printf 'count.verdict=pass\n'; else printf 'count.verdict=fail\n'; fi
    if [ "$url_fail" -eq 0 ]; then printf 'url.verdict=pass\n'; else printf 'url.verdict=fail\n'; fi
    printf 'public_base_url=%s\n' "$PUBLIC_BASE_URL"
  } >"$out/public-verdict.properties"
}

compare_public_to_lsm() {
  local public_dir="$OUT_DIR/public-after" lsm_dir="$OUT_DIR/lsm-after" out="$OUT_DIR/public-lsm-comparison"
  local label lsm_label public_status lsm_status public_shape lsm_shape public_tip lsm_tip
  local status_fail=0 shape_fail=0 tip_fail=0 lsm_prefix="lsm-after"
  [ -f "$public_dir/statuses.tsv" ] || die "public-after evidence is required before public-vs-LSM comparison"
  if [ ! -f "$lsm_dir/statuses.tsv" ]; then
    lsm_dir="$OUT_DIR/lsm"
    lsm_prefix="lsm"
  fi
  [ -f "$lsm_dir/statuses.tsv" ] || die "direct LSM evidence is required before public-vs-LSM comparison"
  mkdir -p "$out"
  : >"$out/status-comparison.tsv"
  : >"$out/shape-comparison.tsv"

  while IFS=$'\t' read -r label _ public_status _; do
    lsm_label="${label/public-after-/$lsm_prefix-}"
    lsm_status="$(awk -F'\t' -v l="$lsm_label" '$1 == l {print $3}' "$lsm_dir/statuses.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "$public_status" "$lsm_label" "${lsm_status:-missing}" \
      >>"$out/status-comparison.tsv"
    if [ -z "$lsm_status" ] || [ "$public_status" != "$lsm_status" ]; then
      status_fail=1
    fi

    public_shape="$public_dir/$(printf '%s' "$label" | tr '/:?&= ' '_______').shape.json"
    lsm_shape="$lsm_dir/$(printf '%s' "$lsm_label" | tr '/:?&= ' '_______').shape.json"
    if [ -f "$public_shape" ] && [ -f "$lsm_shape" ] && diff -u "$public_shape" "$lsm_shape" >"$out/$label.shape.diff"; then
      printf '%s\tshape-match\n' "$label" >>"$out/shape-comparison.tsv"
      rm -f "$out/$label.shape.diff"
    else
      printf '%s\tshape-diff\t%s\n' "$label" "$out/$label.shape.diff" >>"$out/shape-comparison.tsv"
      shape_fail=1
    fi
  done <"$public_dir/statuses.tsv"

  public_tip="$(prop_from_file "$public_dir/tip-evidence.properties" ogmios.tip.slot)"
  lsm_tip="$(prop_from_file "$lsm_dir/tip-evidence.properties" ogmios.tip.slot)"
  if [[ "$public_tip" =~ ^[0-9]+$ ]] && [[ "$lsm_tip" =~ ^[0-9]+$ ]] && [ "$public_tip" -ge "$lsm_tip" ]; then
    tip_fail=0
  else
    tip_fail=1
  fi

  {
    if [ "$status_fail" -eq 0 ]; then printf 'status.verdict=pass\n'; else printf 'status.verdict=fail\n'; fi
    if [ "$shape_fail" -eq 0 ]; then printf 'shape.verdict=pass\n'; else printf 'shape.verdict=fail\n'; fi
    if [ "$tip_fail" -eq 0 ]; then printf 'tip.verdict=pass\n'; else printf 'tip.verdict=fail\n'; fi
    printf 'public.ogmios.tip.slot=%s\n' "$public_tip"
    printf 'lsm.ogmios.tip.slot=%s\n' "$lsm_tip"
    printf 'lsm_evidence_dir=%s\n' "$lsm_dir"
  } >"$out/public-lsm-verdict.properties"
}

compare_snapshot_intact() {
  local before="$OUT_DIR/snapshot" after="$OUT_DIR/snapshot-after" out="$OUT_DIR/snapshot-intact"
  local label after_label before_status after_status before_shape after_shape before_count after_count
  local status_fail=0 shape_fail=0 count_fail=0
  [ -f "$before/statuses.tsv" ] || die "snapshot baseline is required before snapshot-after"
  [ -f "$after/statuses.tsv" ] || die "snapshot-after statuses are missing"
  mkdir -p "$out"
  : >"$out/status-comparison.tsv"
  : >"$out/shape-comparison.tsv"
  : >"$out/count-comparison.tsv"

  while IFS=$'\t' read -r label _ before_status _; do
    after_label="${label/snapshot-/snapshot-after-}"
    after_status="$(awk -F'\t' -v l="$after_label" '$1 == l {print $3}' "$after/statuses.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "$before_status" "$after_label" "${after_status:-missing}" \
      >>"$out/status-comparison.tsv"
    if [ -z "$after_status" ] || [ "$before_status" != "$after_status" ]; then
      status_fail=1
    fi

    before_shape="$before/$(printf '%s' "$label" | tr '/:?&= ' '_______').shape.json"
    after_shape="$after/$(printf '%s' "$after_label" | tr '/:?&= ' '_______').shape.json"
    if [ -f "$before_shape" ] && [ -f "$after_shape" ] && diff -u "$before_shape" "$after_shape" >"$out/$label.shape.diff"; then
      printf '%s\tshape-match\n' "$label" >>"$out/shape-comparison.tsv"
      rm -f "$out/$label.shape.diff"
    else
      printf '%s\tshape-diff\t%s\n' "$label" "$out/$label.shape.diff" >>"$out/shape-comparison.tsv"
      shape_fail=1
    fi

    before_count="$(awk -F'\t' -v l="$label" '$1 == l {print $2}' "$before/counts.tsv" | tail -n 1)"
    after_count="$(awk -F'\t' -v l="$after_label" '$1 == l {print $2}' "$after/counts.tsv" | tail -n 1)"
    printf '%s\t%s\t%s\t%s\n' "$label" "${before_count:-n/a}" "$after_label" "${after_count:-n/a}" \
      >>"$out/count-comparison.tsv"
    if [[ "${before_count:-n/a}" =~ ^[0-9]+$ ]] && [[ "${after_count:-n/a}" =~ ^[0-9]+$ ]] \
        && [ "$before_count" != "$after_count" ]; then
      count_fail=1
    fi
  done <"$before/statuses.tsv"

  {
    if [ "$status_fail" -eq 0 ]; then printf 'status.verdict=pass\n'; else printf 'status.verdict=fail\n'; fi
    if [ "$shape_fail" -eq 0 ]; then printf 'shape.verdict=pass\n'; else printf 'shape.verdict=fail\n'; fi
    if [ "$count_fail" -eq 0 ]; then printf 'count.verdict=pass\n'; else printf 'count.verdict=fail\n'; fi
  } >"$out/snapshot-intact.properties"
}

snapshot_after() {
  probe_target snapshot-after "$SNAPSHOT_KUPO_PORT" "$SNAPSHOT_OGMIOS_PORT" "$SNAPSHOT_UTXORPC_PORT" "$SNAPSHOT_RICH_PORT"
  compare_snapshot_intact
  write_report_index
}

record_public_cutover() {
  mkdir_out
  local evidence="$PUBLIC_CUTOVER_COMMAND"
  [ -n "$evidence" ] || evidence="$PUBLIC_CUTOVER_REVISION"
  [ -n "$evidence" ] || evidence="$PUBLIC_CUTOVER_SERVICE_STATE"
  [ -n "$evidence" ] || die "set PUBLIC_CUTOVER_COMMAND, PUBLIC_CUTOVER_REVISION, or PUBLIC_CUTOVER_SERVICE_STATE"
  {
    printf 'verdict=pass\n'
    printf 'timestamp=%s\n' "$(date -u +%FT%TZ)"
    printf 'public_base_url=%s\n' "$PUBLIC_BASE_URL"
    printf 'cutover_evidence=%s\n' "$evidence"
    printf 'command=%s\n' "$PUBLIC_CUTOVER_COMMAND"
    printf 'revision=%s\n' "$PUBLIC_CUTOVER_REVISION"
    printf 'service_state=%s\n' "$PUBLIC_CUTOVER_SERVICE_STATE"
    printf 'operator=%s\n' "$PUBLIC_CUTOVER_OPERATOR"
    printf 'notes=%s\n' "$PUBLIC_CUTOVER_NOTES"
  } >"$OUT_DIR/public-cutover.properties"
  write_report_index
}

finalize_post_cutover() {
  mkdir_out
  local dir="$OUT_DIR/post-cutover"
  mkdir -p "$dir"
  [ -f "$OUT_DIR/public-after/statuses.tsv" ] || die "public-after evidence is required before finalize-post-cutover"
  [ -f "$OUT_DIR/restart-evidence.properties" ] || die "post-cutover restart-evidence.properties is required"
  [ -f "$OUT_DIR/live-follow-evidence.properties" ] || die "post-cutover live-follow-evidence.properties is required"
  [ -f "$OUT_DIR/live-follow-after.json" ] || die "post-cutover live-follow-after.json is required"
  [ -f "$OUT_DIR/lsm-utxorpc-fetchblock.properties" ] || die "post-cutover FetchBlock properties are required"
  [ -s "$OUT_DIR/lsm-utxorpc-fetchblock.body" ] || die "post-cutover FetchBlock body is required"
  [ -f "$OUT_DIR/rollback-evidence.properties" ] || die "post-cutover rollback-evidence.properties is required"
  [ -d "$OUT_DIR/rollback" ] || die "post-cutover rollback artifact directory is required"
  cp "$OUT_DIR/restart-evidence.properties" "$dir/restart-evidence.properties"
  cp "$OUT_DIR/live-follow-evidence.properties" "$dir/live-follow-evidence.properties"
  cp "$OUT_DIR/live-follow-after.json" "$dir/live-follow-after.json"
  cp "$OUT_DIR/lsm-utxorpc-fetchblock.properties" "$dir/lsm-utxorpc-fetchblock.properties"
  cp "$OUT_DIR/lsm-utxorpc-fetchblock.body" "$dir/lsm-utxorpc-fetchblock.body"
  cp "$OUT_DIR/rollback-evidence.properties" "$dir/rollback-evidence.properties"
  rm -rf "$dir/rollback"
  cp -R "$OUT_DIR/rollback" "$dir/rollback"
  cp "$OUT_DIR/public-after/statuses.tsv" "$dir/public-after.statuses.tsv"
  {
    printf 'verdict=pass\n'
    printf 'timestamp=%s\n' "$(date -u +%FT%TZ)"
    printf 'source=finalize-post-cutover\n'
  } >"$dir/evidence.properties"
  write_report_index
}

public_smoke() {
  public_probe public
  write_report_index
}

public_baseline() {
  public_probe public-before
  write_report_index
}

public_after() {
  public_probe public-after
  compare_public_probe_dirs
  compare_public_to_lsm
  write_report_index
}

write_lode_report() {
  if ! validate_evidence; then
    die "refusing to write final lode report because evidence validation failed"
  fi
  mkdir -p "$(dirname "$REPORT_FILE")"
  {
    printf '%s\n' '---'
    printf '%s\n' 'type: Report'
    printf '%s\n' 'title: "Preview bean-index LSM smoke"'
    printf '%s\n' '---'
    printf '\n# Preview bean-index LSM Smoke\n\n'
    printf 'Date: %s\n\n' "$(date -u +%Y-%m-%d)"
    printf "Evidence directory: \`%s\`\n\n" "$OUT_DIR"
    printf "Network: \`%s\`\n\n" "$NETWORK"
    printf "LSM directory: \`%s\`\n\n" "$LSM_DIR"
    printf "ImmutableDB: \`%s\`\n\n" "$IMMUTABLEDB"
    printf '## Validation\n\n'
    printf 'The evidence validator passed for every mapped preview smoke todo item.\n\n'
    if [ -f "$OUT_DIR/todo-evidence.md" ]; then
      sed -n '1,240p' "$OUT_DIR/todo-evidence.md"
      printf '\n'
    fi
    printf '## Finalization\n\n'
    if [ -f "$OUT_DIR/todo-finalization.md" ]; then
      sed -n '1,160p' "$OUT_DIR/todo-finalization.md"
      printf '\n'
    fi
    printf '## Key Artifacts\n\n'
    printf -- "- Preflight: \`%s\`\n" "$OUT_DIR/preflight.properties"
    printf -- "- Manifest evidence: \`%s\`\n" "$OUT_DIR/generation/manifest-evidence.properties"
    printf -- "- Projection consistency: \`%s\`\n" "$OUT_DIR/generation/projection-consistency.properties"
    printf -- "- LSM route captures: \`%s\`\n" "$OUT_DIR/lsm/statuses.tsv"
    printf -- "- Snapshot route captures: \`%s\`\n" "$OUT_DIR/snapshot/statuses.tsv"
    printf -- "- Snapshot after-cutover captures: \`%s\`\n" "$OUT_DIR/snapshot-after/statuses.tsv"
    printf -- "- Snapshot intact verdicts: \`%s\`\n" "$OUT_DIR/snapshot-intact/snapshot-intact.properties"
    printf -- "- Comparison verdicts: \`%s\`\n" "$OUT_DIR/comparison/comparison-verdict.properties"
    printf -- "- Restart evidence: \`%s\`\n" "$OUT_DIR/restart-evidence.properties"
    printf -- "- Live-follow evidence: \`%s\`\n" "$OUT_DIR/live-follow-evidence.properties"
    printf -- "- Rollback evidence: \`%s\`\n" "$OUT_DIR/rollback-evidence.properties"
    printf -- "- Public baseline comparison: \`%s\`\n" "$OUT_DIR/public-comparison/public-verdict.properties"
    printf -- "- Public vs direct LSM comparison: \`%s\`\n" "$OUT_DIR/public-lsm-comparison/public-lsm-verdict.properties"
    printf -- "- Public route captures: \`%s\`\n" "$OUT_DIR/public/statuses.tsv"
    printf -- "- Post-cutover evidence: \`%s\`\n" "$OUT_DIR/post-cutover/evidence.properties"
    printf -- "- Todo finalization: \`%s\`\n" "$OUT_DIR/todo-finalization.md"
  } >"$REPORT_FILE"
  log "Wrote lode report to $REPORT_FILE"
}

caddy_commands() {
  mkdir_out
  local out="$OUT_DIR/caddy-smoke-commands.sh"
  append_env_report "$OUT_DIR/caddy-environment.properties"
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
      printf 'curl -fsS %q | tee public-matches.json\n' "$PUBLIC_BASE_URL$PUBLIC_MATCHES_PATH"
      printf 'curl -fsS %q | tee public-rich-cnt-tokens.json\n' "$PUBLIC_BASE_URL$PUBLIC_TOKENS_PATH"
      printf 'curl -fsS %q | tee public-rich-dex-pools.json\n' "$PUBLIC_BASE_URL$PUBLIC_DEX_POOLS_PATH"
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

preflight() {
  mkdir_out
  local dir="$OUT_DIR/preflight"
  mkdir -p "$dir"
  : >"$dir/preflight.tsv"
  PREFLIGHT_FAILS=0
  PREFLIGHT_WARNINGS=0
  append_env_report "$dir/environment.properties"

  preflight_require_cmd curl
  preflight_require_cmd jq
  preflight_require_cmd awk
  preflight_require_cmd sed
  preflight_require_cmd find
  preflight_require_cmd xxd
  if has_cmd sha256sum || has_cmd shasum; then
    preflight_pass "Required SHA-256 command" "sha256sum|shasum" "available"
  else
    preflight_fail "Required SHA-256 command" "sha256sum|shasum" "not found on PATH"
  fi
  preflight_optional_cmd nc "used to verify alternate runtime ports are free"

  if [ -x "$BEAN_INDEX_BIN" ]; then
    preflight_pass "bean-index launcher" "$BEAN_INDEX_BIN" "executable"
    if has_cmd java; then
      preflight_pass "Java runtime for bean-index launcher" "$(command -v java)" "available"
    else
      preflight_fail "Java runtime for bean-index launcher" "java" "not found on PATH"
    fi
  elif has_cmd gradle; then
    preflight_warn "bean-index launcher" "$BEAN_INDEX_BIN" "not executable; gradle fallback is available"
  else
    preflight_fail "bean-index launcher" "$BEAN_INDEX_BIN" "not executable and gradle fallback is unavailable"
  fi

  preflight_existing_file "Todo file" "$TODO_FILE"
  if mkdir -p "$OUT_DIR/preflight-write-test" 2>/dev/null; then
    rmdir "$OUT_DIR/preflight-write-test" 2>/dev/null || true
    preflight_pass "Writable OUT_DIR" "$OUT_DIR" "can create files"
  else
    preflight_fail "Writable OUT_DIR" "$OUT_DIR" "cannot create files"
  fi

  if [ "$PREFLIGHT_REQUIRE_GENERATION" = "1" ]; then
    preflight_existing_dir "LSM generation directory" "$LSM_DIR"
    preflight_existing_file "LSM manifest" "$LSM_DIR/bean-index-lsm.properties"
    preflight_existing_file "LSM projection manifest" "$LSM_DIR/projections/bean-index-projections.properties"
    preflight_bean_immutabledb_dir "$IMMUTABLEDB"
  else
    preflight_warn "LSM generation prerequisites" "PREFLIGHT_REQUIRE_GENERATION=0" "generation path checks disabled"
  fi

  if [ "$PREFLIGHT_REQUIRE_SNAPSHOT" = "1" ]; then
    if [ -n "$SNAPSHOT_DIR" ]; then
      preflight_existing_dir "Snapshot comparison directory" "$SNAPSHOT_DIR"
    else
      preflight_fail "Snapshot comparison directory" "SNAPSHOT_DIR" "required but unset"
    fi
  else
    preflight_warn "Snapshot comparison directory" "PREFLIGHT_REQUIRE_SNAPSHOT=0" "snapshot path check disabled"
  fi

  if [ "$PREFLIGHT_REQUIRE_PUBLIC" = "1" ]; then
    if [[ "$PUBLIC_BASE_URL" =~ ^https?:// ]]; then
      preflight_pass "Public base URL" "$PUBLIC_BASE_URL" "configured"
    else
      preflight_fail "Public base URL" "${PUBLIC_BASE_URL:-unset}" "expected http(s) URL"
    fi
    if [ "$PUBLIC_MATCHES_PATH" = "/matches" ]; then
      preflight_warn "Public matches path" "$PUBLIC_MATCHES_PATH" "full matches route can be large; consider PUBLIC_MATCHES_PATH=/matches/<pattern>"
    else
      preflight_pass "Public matches path" "$PUBLIC_MATCHES_PATH" "customized"
    fi
  else
    preflight_warn "Public base URL" "PREFLIGHT_REQUIRE_PUBLIC=0" "public URL check disabled"
  fi

  if [ "$PREFLIGHT_REQUIRE_RELAY" = "1" ]; then
    if [ -n "$RELAY_HOST" ]; then
      preflight_pass "Relay host" "$RELAY_HOST:$RELAY_PORT" "configured"
    else
      preflight_fail "Relay host" "RELAY_HOST" "required but unset"
    fi
  else
    preflight_warn "Relay host" "PREFLIGHT_REQUIRE_RELAY=0" "relay host check disabled"
  fi

  preflight_check_ports

  if has_cmd systemctl; then
    preflight_pass "Optional build service manager" "$(command -v systemctl)" "available"
  else
    preflight_warn "Optional build service manager" "systemctl" "needed only for start-build-service"
  fi
  if has_cmd sudo; then
    preflight_pass "Optional privilege command" "$(command -v sudo)" "available"
  else
    preflight_warn "Optional privilege command" "sudo" "needed only for start-build-service"
  fi

  {
    if [ "$PREFLIGHT_FAILS" -eq 0 ]; then
      printf 'verdict=pass\n'
    else
      printf 'verdict=fail\n'
    fi
    printf 'failures=%s\n' "$PREFLIGHT_FAILS"
    printf 'warnings=%s\n' "$PREFLIGHT_WARNINGS"
    printf 'rows=%s\n' "$(wc -l <"$dir/preflight.tsv" | tr -d ' ')"
  } >"$OUT_DIR/preflight.properties"
  write_report_index
  if [ "$PREFLIGHT_FAILS" -eq 0 ]; then
    log "Preflight passed with $PREFLIGHT_WARNINGS warning(s)"
    return 0
  fi
  warn "Preflight failed with $PREFLIGHT_FAILS failure(s); see $dir/preflight.tsv"
  return 1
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
    printf '%s\n' '---'
    printf '%s\n' 'type: Report'
    printf '%s\n' 'title: "Preview LSM smoke evidence bundle"'
    printf '%s\n' '---'
    printf '\n'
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
  preflight) preflight ;;
  inspect-generation) inspect_generation; write_report_index ;;
  smoke-direct) smoke_direct ;;
  compare-snapshot) compare_snapshot ;;
  start-lsm) start_lsm ;;
  start-snapshot) start_snapshot ;;
  start-side-by-side) start_side_by_side ;;
  stop-started-runtimes) stop_started_runtimes ;;
  restart-lsm) restart_lsm ;;
  wait-live-follow) wait_live_follow ;;
  fetch-tip-block) fetch_tip_block ;;
  rollback-template) rollback_template ;;
  public-smoke) public_smoke ;;
  public-baseline) public_baseline ;;
  public-after) public_after ;;
  record-public-cutover) record_public_cutover ;;
  snapshot-after) snapshot_after ;;
  finalize-post-cutover) finalize_post_cutover ;;
  caddy-commands) caddy_commands; write_report_index ;;
  validate-evidence) validate_evidence ;;
  write-lode-report) write_lode_report ;;
  complete-validated-todos) complete_validated_todos ;;
  start-build-service) start_build_service; write_report_index ;;
  help|-h|--help) usage ;;
  *) usage >&2; die "unknown command: $cmd" ;;
esac
