#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

write_summary() {
  local dir="$1" fast_p50="$2" fast_p95="$3" slow_p50="$4" slow_p95="$5"
  mkdir -p "$dir"
  cat >"$dir/query-summary.tsv" <<EOF
backend	route_id	category	surface	method	samples	errors	slow_gt_10ms	p50_ms	p90_ms	p95_ms	p99_ms	max_ms	avg_ms	avg_bytes	statuses
rocksdb	ogmios_tip	fast	ogmios	POST	5	0	0	$fast_p50	$fast_p95	$fast_p95	$fast_p95	$fast_p95	$fast_p50	100	200:5
rocksdb	rich_heavy	known_heavy	rich	GET	5	0	0	$slow_p50	$slow_p95	$slow_p95	$slow_p95	$slow_p95	100	100	200:5
rocksdb	bad_route	fast	rich	GET	5	1	0	1	1	1	1	1	1	100	500:1
EOF
}

write_env() {
  local dir="$1" leios_enabled="$2" rocksdb_dir="${3:-/same/rocksdb}"
  cat >"$dir/environment.properties" <<EOF
network=preview
immutabledb=/same/immutabledb
lsm_dir=/same/lsm
rocksdb_dir=$rocksdb_dir
route_include_regex=
route_exclude_regex=
category_include_regex=
category_exclude_regex=
leios_enabled=$leios_enabled
EOF
}

baseline="$TMP/baseline"
baseline_leios="$TMP/baseline-leios"
baseline_command_leios="$TMP/baseline-command-leios"
candidate_ok="$TMP/candidate-ok"
candidate_bad="$TMP/candidate-bad"
candidate_leios="$TMP/candidate-leios"
candidate_mismatch="$TMP/candidate-mismatch"
candidate_bad_header="$TMP/candidate-bad-header"
candidate_missing="$TMP/candidate-missing"
write_summary "$baseline" 10 12 100 120
write_summary "$baseline_leios" 10 12 100 120
write_summary "$baseline_command_leios" 10 12 100 120
write_summary "$candidate_ok" 11 13 500 700
write_summary "$candidate_bad" 20 25 100 120
write_summary "$candidate_leios" 11 13 100 120
write_summary "$candidate_mismatch" 11 13 100 120
mkdir -p "$candidate_bad_header" "$candidate_missing"
printf 'wrong\n' >"$candidate_bad_header/query-summary.tsv"
write_env "$baseline" false
write_env "$baseline_leios" true
write_env "$baseline_command_leios" false
write_env "$candidate_ok" false
write_env "$candidate_bad" false
write_env "$candidate_leios" true
write_env "$candidate_mismatch" false /different/rocksdb
write_env "$candidate_bad_header" false
write_env "$candidate_missing" false
mkdir -p "$baseline_command_leios/runtime/lsm"
printf 'command=bean-index --leios --backend=lsm\n' >"$baseline_command_leios/runtime/lsm/lsm.command"

"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_ok" "$TMP/out-ok" >/dev/null
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_ok" "$TMP/out-ok" >/dev/null
grep -F 'regressions=0' "$TMP/out-ok/summary.properties" >/dev/null
test "$(grep -c '^compared_routes=' "$TMP/out-ok/summary.properties")" -eq 1
grep -F 'require_no_leios=1' "$TMP/out-ok/inputs.properties" >/dev/null
grep -F $'ogmios_tip\tfast' "$TMP/out-ok/comparison.tsv" >/dev/null
if grep -F 'rich_heavy' "$TMP/out-ok/comparison.tsv" >/dev/null; then
  echo "known_heavy routes must be excluded" >&2
  exit 1
fi

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_bad" "$TMP/out-bad" >/dev/null 2>&1
status=$?
set -e
[ "$status" -eq 2 ] || { echo "expected regression exit 2, got $status" >&2; exit 1; }
grep -F 'regressions=1' "$TMP/out-bad/summary.properties" >/dev/null
grep -F 'regression' "$TMP/out-bad/comparison.tsv" >/dev/null

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_leios" "$TMP/out-leios" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected Leios-enabled candidate to fail" >&2; exit 1; }

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline_leios" "$candidate_ok" "$TMP/out-baseline-leios" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected Leios-enabled baseline to fail" >&2; exit 1; }

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline_command_leios" "$candidate_ok" "$TMP/out-baseline-command-leios" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected baseline runtime command with --leios to fail" >&2; exit 1; }

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_mismatch" "$TMP/out-mismatch" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected mismatched environment to fail" >&2; exit 1; }

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_missing" "$TMP/out-missing" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected missing query summary to fail" >&2; exit 1; }

set +e
"$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_bad_header" "$TMP/out-bad-header" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected malformed query summary to fail" >&2; exit 1; }

set +e
P50_FACTOR=abc "$ROOT/scripts/bean-index-query-profile-compare.sh" "$baseline" "$candidate_ok" "$TMP/out-bad-factor" >/dev/null 2>&1
status=$?
set -e
[ "$status" -ne 0 ] || { echo "expected invalid P50_FACTOR to fail" >&2; exit 1; }

echo "bean-index query profile compare script test ok"
