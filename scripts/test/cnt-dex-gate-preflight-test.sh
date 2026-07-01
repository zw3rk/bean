#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

run_clean_env() {
  env -i \
    PATH="$PATH" \
    HOME="${HOME:-$TMP}" \
    "$@"
}

if run_clean_env \
  OUT_DIR="$TMP/missing" \
  RUN_ID=test_missing \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=worker \
    >"$TMP/missing.out" 2>"$TMP/missing.err"; then
  echo "expected worker preflight to fail without operator inputs" >&2
  exit 1
fi
grep -F 'WORKER_VERSION' "$TMP/missing/missing-input-matrix.tsv" >/dev/null
grep -F $'worker\tWORKER_VERSION\tBLOCKED' "$TMP/missing/missing-input-matrix.tsv" >/dev/null
grep -F 'verdict=blocked' "$TMP/missing/preflight-summary.properties" >/dev/null

bundle="$TMP/bundle"
mkdir -p "$bundle/worker" "$bundle/collector-r2" "$bundle/source" "$bundle/wingriders"
tx_a="$(printf 'a%.0s' {1..64})"
tx_b="$(printf 'b%.0s' {1..64})"
cat >"$bundle/global.properties" <<'EOF'
worker_version=0.1.0+test
public_api_base=https://sentry-api.kalxas.com
clickhouse_http_url=http://10.0.40.1:8123/
minswap_v2_pool_pairs_url=https://example.invalid/minswap-v2/pool-pairs.json
EOF
cat >"$bundle/clickhouse-row-counts.tsv" <<'EOF'
dex_pool_state	10
dex_swap	20
cnt_asset	30
cnt_cip26	12
wingriders_v2_dex_pool_state	3
wingriders_v2_dex_swap	4
EOF
cat >"$bundle/clickhouse-command-transcript.txt" <<'EOF'
clickhouse-client --query '<redacted row-count queries>'
EOF
cat >"$bundle/index-proof.properties" <<'EOF'
mainnet_lsm_idx_exists=true
mainnet_fg_db_exists=true
EOF
cat >"$bundle/worker/deploy-evidence.txt" <<'EOF'
deployed_at=2026-06-30T22:00:00Z
git_commit=0123456789abcdef
EOF
printf 'png\n' >"$bundle/worker/observatory-screenshot.png"
cat >"$bundle/collector-r2/sentry-fleet-config.txt" <<'EOF'
redacted sentry fleet config
EOF
cat >"$bundle/collector-r2/collector-logs.txt" <<'EOF'
tx_body_seen uploaded raw/mainnet/tx/aaaaaaaa
EOF
cat >"$bundle/collector-r2/coordinator-r2-proof.txt" <<'EOF'
GET /v1/bodies/mainnet/tx/aaaaaaaa 200
EOF
cat >"$bundle/collector-r2/clickhouse-mempool-counts.tsv" <<'EOF'
tx_id_seen	2
tx_body_seen	2
EOF
cat >"$bundle/collector-r2/public-mempool-evidence.json" <<EOF
[{"network":"mainnet","tx_id":"$tx_a","have_body":true},{"network":"mainnet","tx_id":"$tx_b","have_body":1}]
EOF
cat >"$bundle/collector-r2/tx-body-samples.tsv" <<EOF
method	path	status	body_bytes	body_sha256	fetched_at	tx_id
GET	/v1/bodies/mainnet/tx/$tx_a	200	128	$(printf 'a%.0s' {1..64})	2026-07-01T00:00:00Z	$tx_a
GET	/v1/bodies/mainnet/tx/$tx_b	200	256	$(printf 'b%.0s' {1..64})	2026-07-01T00:00:01Z	$tx_b
EOF
cat >"$bundle/collector-r2/feed-mode.properties" <<'EOF'
mempool_feed_mode=sentry_collector_r2
EOF
cat >"$bundle/source/splash-inferred.properties" <<'EOF'
protocol=splash_spectrum
verdict=inferred
authority_kind=chain_pattern_and_public_source
source_url=https://github.com/splashprotocol/protocol-sdk
validator_hash=0123456789abcdef0123456789abcdef0123456789abcdef01234567
deployed_hash_count=1
EOF
cat >"$bundle/source/vyfinance-inferred.properties" <<'EOF'
protocol=vyfinance
verdict=inferred
authority_kind=chain_pattern_and_public_api
source_url=https://docs.vyfi.io/
validator_hash=abcdef0123456789abcdef0123456789abcdef0123456789abcdef01
deployed_hash_count=1
EOF
cat >"$bundle/wingriders/export-manifest.properties" <<'EOF'
network=mainnet
dex=WINGRIDERS_V2
filtered_pool_rows=3
filtered_swap_rows=4
EOF
cat >"$bundle/wingriders/public-route-evidence.txt" <<'EOF'
public CNT evidence: network=mainnet rows=100 cip26_rows=80
public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2 public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2
public required DEX evidence: dex=WINGRIDERS_V2 pools=3 pairs=2 volume=1
EOF
mkdir -p "$bundle/realtime"
cat >"$bundle/realtime/stream-frames.txt" <<'EOF'
event: heartbeat
data: {"network":"mainnet"}
EOF
mkdir -p "$bundle/full-index-audits"
for audit_json in \
  muesli-orderbook.json \
  muesli-amm-one-side-deposit.json \
  geniusyield-orderbook.json \
  splash-spectrum-consumed-order.json; do
  cat >"$bundle/full-index-audits/$audit_json" <<'EOF'
{"status":"complete","credential_matches":1}
EOF
done
for audit_status in \
  muesli-orderbook-discovery.status \
  muesli-amm-one-side-discovery.status \
  geniusyield-orderbook-discovery.status \
  splash-spectrum-consumed-order-discovery.status; do
  printf '0\n' >"$bundle/full-index-audits/$audit_status"
done

run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$bundle" \
  OUT_DIR="$TMP/pass" \
  RUN_ID=test_pass \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=worker \
    --require-lane=mempool \
    --require-lane=wingriders \
    --require-lane=source-authority \
    >"$TMP/pass.out"
grep -F 'verdict=pass' "$TMP/pass/preflight-summary.properties" >/dev/null
grep -F $'worker\tREADY' "$TMP/pass/lane-summary.tsv" >/dev/null
grep -F $'mempool\tREADY' "$TMP/pass/lane-summary.tsv" >/dev/null
grep -F $'wingriders\tREADY' "$TMP/pass/lane-summary.tsv" >/dev/null
grep -F $'source-inference\tREADY' "$TMP/pass/lane-summary.tsv" >/dev/null

cp -R "$bundle" "$TMP/bad-wingriders"
cat >"$TMP/bad-wingriders/clickhouse-row-counts.tsv" <<'EOF'
dex_pool_state	10
dex_swap	20
cnt_asset	30
cnt_cip26	12
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/bad-wingriders" \
  OUT_DIR="$TMP/bad-wingriders-out" \
  RUN_ID=test_bad_wingriders \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=wingriders \
    >"$TMP/bad-wingriders.out" 2>"$TMP/bad-wingriders.err"; then
  echo "expected WingRiders preflight to fail without explicit WingRiders ClickHouse counts" >&2
  exit 1
fi
grep -F $'wingriders\tClickHouse WINGRIDERS_V2 pool rows\tBLOCKED' \
  "$TMP/bad-wingriders-out/missing-input-matrix.tsv" >/dev/null
grep -F $'wingriders\tClickHouse WINGRIDERS_V2 swap rows\tBLOCKED' \
  "$TMP/bad-wingriders-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/bad-feed"
cat >"$TMP/bad-feed/collector-r2/feed-mode.properties" <<'EOF'
mempool_feed_mode=legacy_poll
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/bad-feed" \
  OUT_DIR="$TMP/bad-feed-out" \
  RUN_ID=test_bad_feed \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=mempool \
    >"$TMP/bad-feed.out" 2>"$TMP/bad-feed.err"; then
  echo "expected mempool preflight to fail with non-R2 feed mode" >&2
  exit 1
fi
grep -F 'expected mempool_feed_mode=sentry_collector_r2' \
  "$TMP/bad-feed-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/bad-mempool-metric"
cat >"$TMP/bad-mempool-metric/collector-r2/clickhouse-mempool-counts.tsv" <<'EOF'
some_other_metric	99
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/bad-mempool-metric" \
  OUT_DIR="$TMP/bad-mempool-metric-out" \
  RUN_ID=test_bad_mempool_metric \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=mempool \
    >"$TMP/bad-mempool-metric.out" 2>"$TMP/bad-mempool-metric.err"; then
  echo "expected mempool preflight to fail without exact tx_id_seen/tx_body_seen metrics" >&2
  exit 1
fi
grep -F $'mempool\tClickHouse tx_id_seen rows\tBLOCKED' \
  "$TMP/bad-mempool-metric-out/missing-input-matrix.tsv" >/dev/null
grep -F $'mempool\tClickHouse tx_body_seen rows\tBLOCKED' \
  "$TMP/bad-mempool-metric-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/empty-public-mempool"
printf '[]\n' >"$TMP/empty-public-mempool/collector-r2/public-mempool-evidence.json"
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/empty-public-mempool" \
  OUT_DIR="$TMP/empty-public-mempool-out" \
  RUN_ID=test_empty_public_mempool \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=mempool \
    >"$TMP/empty-public-mempool.out" 2>"$TMP/empty-public-mempool.err"; then
  echo "expected mempool preflight to fail with empty public mempool JSON" >&2
  exit 1
fi
grep -F $'mempool\tpublic mempool evidence\tBLOCKED' \
  "$TMP/empty-public-mempool-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/short-public-mempool"
cat >"$TMP/short-public-mempool/collector-r2/public-mempool-evidence.json" <<'EOF'
[{"network":"mainnet","tx_id":"aa","have_body":true},{"network":"mainnet","tx_id":"bb","have_body":1}]
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/short-public-mempool" \
  OUT_DIR="$TMP/short-public-mempool-out" \
  RUN_ID=test_short_public_mempool \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=mempool \
    >"$TMP/short-public-mempool.out" 2>"$TMP/short-public-mempool.err"; then
  echo "expected mempool preflight to fail with short public mempool tx ids" >&2
  exit 1
fi
grep -F $'mempool\tpublic mempool evidence\tBLOCKED' \
  "$TMP/short-public-mempool-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/bad-body-samples"
cat >"$TMP/bad-body-samples/collector-r2/tx-body-samples.tsv" <<EOF
method	path	status	body_bytes	body_sha256	fetched_at	tx_id
GET	/v1/bodies/mainnet/tx/$tx_a	200	128		2026-07-01T00:00:00Z	$tx_a
GET	/v1/bodies/mainnet/tx/$tx_b	200	256		2026-07-01T00:00:01Z	$tx_b
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/bad-body-samples" \
  OUT_DIR="$TMP/bad-body-samples-out" \
  RUN_ID=test_bad_body_samples \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=mempool \
    >"$TMP/bad-body-samples.out" 2>"$TMP/bad-body-samples.err"; then
  echo "expected mempool preflight to fail with empty body_sha256 values" >&2
  exit 1
fi
grep -F $'mempool\ttx body sample fetches\tBLOCKED' \
  "$TMP/bad-body-samples-out/missing-input-matrix.tsv" >/dev/null

run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$bundle" \
  OUT_DIR="$TMP/realtime-best-effort" \
  RUN_ID=test_realtime_best_effort \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=realtime \
    >"$TMP/realtime-best-effort.out"
grep -F 'verdict=pass' "$TMP/realtime-best-effort/preflight-summary.properties" >/dev/null
grep -F $'realtime\tWARN' "$TMP/realtime-best-effort/lane-summary.tsv" >/dev/null
grep -F $'realtime\tpending_order event\tWARN' \
  "$TMP/realtime-best-effort/missing-input-matrix.tsv" >/dev/null
grep -F 'required_warnings=4' "$TMP/realtime-best-effort/preflight-summary.properties" >/dev/null

run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$bundle" \
  OUT_DIR="$TMP/full-index-pass" \
  RUN_ID=test_full_index_pass \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=full-index \
    >"$TMP/full-index-pass.out"
grep -F 'verdict=pass' "$TMP/full-index-pass/preflight-summary.properties" >/dev/null
grep -F $'full-index\tREADY' "$TMP/full-index-pass/lane-summary.tsv" >/dev/null

cp -R "$bundle" "$TMP/running-full-index"
cat >"$TMP/running-full-index/full-index-audits/muesli-orderbook.json" <<'EOF'
{"status":"running","audit":"muesli-orderbook"}
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/running-full-index" \
  OUT_DIR="$TMP/running-full-index-out" \
  RUN_ID=test_running_full_index \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=full-index \
    >"$TMP/running-full-index.out" 2>"$TMP/running-full-index.err"; then
  echo "expected full-index preflight to fail with running audit JSON" >&2
  exit 1
fi
grep -F 'running_json=1' "$TMP/running-full-index-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/failed-status-full-index"
printf '124\n' >"$TMP/failed-status-full-index/full-index-audits/splash-spectrum-consumed-order-discovery.status"
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/failed-status-full-index" \
  OUT_DIR="$TMP/failed-status-full-index-out" \
  RUN_ID=test_failed_status_full_index \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=full-index \
    >"$TMP/failed-status-full-index.out" 2>"$TMP/failed-status-full-index.err"; then
  echo "expected full-index preflight to fail with non-zero audit status" >&2
  exit 1
fi
grep -F 'failed_status=1' "$TMP/failed-status-full-index-out/missing-input-matrix.tsv" >/dev/null

cp -R "$bundle" "$TMP/bad-source"
cat >"$TMP/bad-source/source/vyfinance-inferred.properties" <<'EOF'
protocol=vyfinance
verdict=blocked
authority_kind=missing
source_url=https://docs.vyfi.io/
EOF
if run_clean_env \
  CNT_DEX_OPERATOR_BUNDLE="$TMP/bad-source" \
  OUT_DIR="$TMP/bad-source-out" \
  RUN_ID=test_bad_source \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=source-authority \
    >"$TMP/bad-source.out" 2>"$TMP/bad-source.err"; then
  echo "expected source-inference preflight to fail without inferred manifest" >&2
  exit 1
fi
grep -F 'VyFinance inferred source manifest' \
  "$TMP/bad-source-out/missing-input-matrix.tsv" >/dev/null
grep -F 'verdict=blocked' "$TMP/bad-source-out/preflight-summary.properties" >/dev/null

run_clean_env \
  OUT_DIR="$TMP/report-only" \
  RUN_ID=test_report_only \
  "$ROOT/scripts/cnt-dex-gate-preflight.sh" \
    --require-lane=worker \
    --report-only \
    >"$TMP/report-only.out" 2>"$TMP/report-only.err"
grep -F 'verdict=blocked' "$TMP/report-only/preflight-summary.properties" >/dev/null

echo "cnt-dex-gate-preflight test ok"
