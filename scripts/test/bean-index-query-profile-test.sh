#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

report="$TMP/report"
mkdir -p "$report"
cat >"$report/query-results.tsv" <<'TSV'
run_id	backend	sample	phase	route_id	category	surface	method	status	elapsed_ms	bytes	slow_gt_10ms	url
script-test	lsm	1	measure	kupo_health	fast	kupo	GET	200	1.000	2	0	http://127.0.0.1:1642/health
script-test	rocksdb	1	measure	kupo_health	fast	kupo	GET	200	1.500	2	0	http://127.0.0.1:1842/health
TSV

SUMMARIZE_ONLY=1 \
  OUT_DIR="$report" \
  RUN_ID=script-test \
  HEALTH_TIMEOUT_SECONDS=17 \
  LSM_CARDANOSCAN_PORT=1644 \
  ROCKSDB_CARDANOSCAN_PORT=1844 \
  "$ROOT/scripts/bean-index-query-profile.sh" >/dev/null

[ -s "$report/query-summary.tsv" ]
[ -s "$report/query-comparison.tsv" ]
grep -F 'health_timeout_seconds=17' "$report/environment.properties" >/dev/null
grep -F 'lsm_cardanoscan_port=1644' "$report/environment.properties" >/dev/null
grep -F 'rocksdb_cardanoscan_port=1844' "$report/environment.properties" >/dev/null
grep -F $'rocksdb	kupo_health' "$report/query-summary.tsv" >/dev/null

set +e
SUMMARIZE_ONLY=1 OUT_DIR="$report" HEALTH_TIMEOUT_SECONDS=0 \
  "$ROOT/scripts/bean-index-query-profile.sh" >/dev/null 2>&1
zero_status=$?
SUMMARIZE_ONLY=1 OUT_DIR="$report" HEALTH_TIMEOUT_SECONDS=abc \
  "$ROOT/scripts/bean-index-query-profile.sh" >/dev/null 2>&1
alpha_status=$?
set -e

[ "$zero_status" -ne 0 ] || { echo "expected HEALTH_TIMEOUT_SECONDS=0 to fail" >&2; exit 1; }
[ "$alpha_status" -ne 0 ] || { echo "expected non-numeric HEALTH_TIMEOUT_SECONDS to fail" >&2; exit 1; }

echo "bean-index query profile script test ok"
