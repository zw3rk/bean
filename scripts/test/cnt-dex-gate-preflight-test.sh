#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

SCRIPT="$ROOT/scripts/cnt-dex-gate-preflight.sh"

run_clean() {
  env -i PATH="$PATH" HOME="$HOME" bash "$SCRIPT" "$@"
}

missing="$TMP/missing.properties"
run_clean --out="$missing"
grep -F 'index_ready=false' "$missing" >/dev/null
grep -F 'clickhouse_ready=false' "$missing" >/dev/null
grep -F 'worker_version_ready=false' "$missing" >/dev/null
grep -F 'lane_wingriders_ready=false' "$missing" >/dev/null
grep -F 'lane_wingriders_blockers=immutabledb_or_raw_export clickhouse worker_version' "$missing" >/dev/null
grep -F 'lane_full_index_blockers=mainnet_index' "$missing" >/dev/null

if run_clean --require-lane=full-index >/dev/null 2>"$TMP/full-index.err"; then
  echo "expected missing full-index lane to fail" >&2
  exit 1
fi
grep -F 'lane full-index is not ready: mainnet_index' "$TMP/full-index.err" >/dev/null

if run_clean --require-lane=unknown >/dev/null 2>"$TMP/unknown.err"; then
  echo "expected unknown lane to fail" >&2
  exit 1
fi
grep -F 'unknown lane: unknown' "$TMP/unknown.err" >/dev/null

if run_clean --bad >/dev/null 2>"$TMP/bad-arg.err"; then
  echo "expected unknown argument to fail" >&2
  exit 1
fi
grep -F 'unknown argument: --bad' "$TMP/bad-arg.err" >/dev/null

fake_bin="$TMP/bin"
mkdir -p "$fake_bin"
for tool in clickhouse-client npx cardano-node; do
  cat >"$fake_bin/$tool" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF
  chmod +x "$fake_bin/$tool"
done

idx="$TMP/index"
mkdir -p "$idx"
touch "$idx/tip"
for dir in matches spentAt byPaymentCred byPolicy byCreatingTx bySpendingTx txById datumByHash; do
  mkdir -p "$idx/$dir"
done

immutable="$TMP/immutable"
mkdir -p "$immutable"

registry="$TMP/registry"
mkdir -p "$registry/mappings"

raw="$TMP/raw"
mkdir -p "$raw"
: >"$raw/dex_pool_state.jsonl"
: >"$raw/dex_swap.jsonl"

topology="$TMP/topology.json"
touch "$topology"
splash="$TMP/splash-manifest.json"
vyfi="$TMP/vyfi-manifest.json"
touch "$splash" "$vyfi"

positive="$TMP/positive.properties"
env -i \
  PATH="$fake_bin:$PATH" \
  HOME="$HOME" \
  MAINNET_OFF_HEAP_INDEX="$idx" \
  MAINNET_IMMUTABLEDB="$immutable" \
  WINGRIDERS_RAW_EXPORT_DIR="$raw" \
  CIP26_REGISTRY_MIRROR="$registry" \
  WORKER_VERSION="0.1.0+test" \
  CLOUDFLARE_API_TOKEN="redacted-test-token" \
  CONTROLLED_NODE_TOPOLOGY="$topology" \
  SPLASH_SOURCE_AUTHORITY_MANIFEST="$splash" \
  VYFINANCE_SOURCE_AUTHORITY_MANIFEST="$vyfi" \
  bash "$SCRIPT" \
    --out="$positive" \
    --require-lane=wingriders \
    --require-lane=cnt-cip26 \
    --require-lane=worker-deploy \
    --require-lane=mempool \
    --require-lane=full-index \
    --require-lane=splash-authority \
    --require-lane=vyfinance-authority

for expected in \
  'index_ready=true' \
  'immutabledb_ready=true' \
  'wingriders_raw_export_ready=true' \
  'registry_ready=true' \
  'clickhouse_client_ready=true' \
  'clickhouse_ready=true' \
  'worker_version_ready=true' \
  'wrangler_or_npx_ready=true' \
  'cloudflare_token_ready=true' \
  'controlled_topology_ready=true' \
  'cardano_node_ready=true' \
  'splash_authority_ready=true' \
  'vyfinance_authority_ready=true' \
  'lane_wingriders_ready=true' \
  'lane_cnt_cip26_ready=true' \
  'lane_worker_deploy_ready=true' \
  'lane_mempool_ready=true' \
  'lane_full_index_ready=true' \
  'lane_splash_authority_ready=true' \
  'lane_vyfinance_authority_ready=true'
do
  grep -F "$expected" "$positive" >/dev/null
done
grep -F 'lane_wingriders_blockers=none' "$positive" >/dev/null

partial="$TMP/partial.properties"
env -i \
  PATH="$PATH" \
  HOME="$HOME" \
  MAINNET_OFF_HEAP_INDEX="$idx" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  bash "$SCRIPT" --out="$partial"
grep -F 'index_ready=true' "$partial" >/dev/null
grep -F 'clickhouse_http_ready=true' "$partial" >/dev/null
grep -F 'clickhouse_ready=true' "$partial" >/dev/null
grep -F 'lane_full_index_ready=true' "$partial" >/dev/null
grep -F 'lane_cnt_cip26_blockers=registry_mirror' "$partial" >/dev/null
grep -F 'lane_wingriders_blockers=immutabledb_or_raw_export worker_version' "$partial" >/dev/null

echo "cnt-dex-gate-preflight-test: ok"
