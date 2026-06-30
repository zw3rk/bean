#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
socket_pid=""

cleanup() {
  if [ -n "${socket_pid:-}" ]; then
    kill "$socket_pid" >/dev/null 2>&1 || true
  fi
  rm -rf "$TMP"
}
trap cleanup EXIT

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
grep -F 'lane_minswap_v2_package_blockers=sentry_release_tarball sentry_release_hash' "$missing" >/dev/null
grep -F 'lane_mempool_blockers=mempool_feed clickhouse worker_version' "$missing" >/dev/null
grep -F 'lane_minswap_v2_runtime_blockers=minswap_v2_pool_pairs_url mempool_feed clickhouse worker_version' "$missing" >/dev/null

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
tarball="$TMP/bean-sentry-dist-test.tar.gz"
touch "$tarball"
tarball_hash="$(nix hash file --sri --type sha256 "$tarball")"
socket_path="$TMP/cardano-node.socket"
node - "$socket_path" <<'JS' &
const fs = require("fs");
const net = require("net");

const path = process.argv[2];
try {
  fs.unlinkSync(path);
} catch (error) {
  if (error.code !== "ENOENT") {
    throw error;
  }
}

const server = net.createServer();
server.listen(path);
setInterval(() => {}, 60000);
JS
socket_pid="$!"
for _ in 1 2 3 4 5 6 7 8 9 10; do
  [ -S "$socket_path" ] && break
  sleep 0.1
done
[ -S "$socket_path" ] || {
  echo "test failed to create cardano-node unix socket" >&2
  exit 1
}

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
  CARDANO_NODE_SOCKET_PATH="$socket_path" \
  SPLASH_SOURCE_AUTHORITY_MANIFEST="$splash" \
  VYFINANCE_SOURCE_AUTHORITY_MANIFEST="$vyfi" \
  SENTRY_RELEASE_TARBALL="$tarball" \
  SENTRY_RELEASE_HASH="$tarball_hash" \
  MINSWAP_V2_POOL_PAIRS_URL="http://bean-index:8080/dex/minswap-v2/pool-pairs" \
  bash "$SCRIPT" \
    --out="$positive" \
    --require-lane=wingriders \
    --require-lane=cnt-cip26 \
    --require-lane=worker-deploy \
    --require-lane=mempool \
    --require-lane=full-index \
    --require-lane=splash-authority \
    --require-lane=vyfinance-authority \
    --require-lane=minswap-v2-package \
    --require-lane=minswap-v2-runtime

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
  'cardano_socket_ready=true' \
  'sentry_collector_r2_ready=false' \
  'sentry_mempool_fleet_ready=false' \
  'mempool_feed_ready=true' \
  'mempool_feed_mode=controlled_node' \
  'splash_authority_ready=true' \
  'vyfinance_authority_ready=true' \
  'sentry_release_tarball_ready=true' \
  'sentry_release_hash_ready=true' \
  'sentry_release_hash_tool_ready=true' \
  "sentry_release_hash_actual=$tarball_hash" \
  'sentry_release_hash_matches=true' \
  'minswap_v2_pool_pairs_url_ready=true' \
  'lane_wingriders_ready=true' \
  'lane_cnt_cip26_ready=true' \
  'lane_worker_deploy_ready=true' \
  'lane_mempool_ready=true' \
  'lane_full_index_ready=true' \
  'lane_splash_authority_ready=true' \
  'lane_vyfinance_authority_ready=true' \
  'lane_minswap_v2_package_ready=true' \
  'lane_minswap_v2_runtime_ready=true'
do
  grep -F "$expected" "$positive" >/dev/null
done
grep -F 'lane_wingriders_blockers=none' "$positive" >/dev/null

fleet="$TMP/sentry-collector-r2-evidence"
mkdir -p "$fleet"
fleet_positive="$TMP/fleet-positive.properties"
env -i \
  PATH="$fake_bin:$PATH" \
  HOME="$HOME" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  WORKER_VERSION="0.1.0+test" \
  SENTRY_COLLECTOR_R2_EVIDENCE="$fleet" \
  MINSWAP_V2_POOL_PAIRS_URL="http://bean-index:8080/dex/minswap-v2/pool-pairs" \
  bash "$SCRIPT" \
    --out="$fleet_positive" \
    --require-lane=mempool \
    --require-lane=minswap-v2-runtime
grep -F "sentry_collector_r2_evidence=$fleet" "$fleet_positive" >/dev/null
grep -F 'sentry_collector_r2_ready=true' "$fleet_positive" >/dev/null
grep -F "sentry_mempool_fleet_evidence=$fleet" "$fleet_positive" >/dev/null
grep -F 'sentry_mempool_fleet_ready=true' "$fleet_positive" >/dev/null
grep -F 'mempool_feed_ready=true' "$fleet_positive" >/dev/null
grep -F 'mempool_feed_mode=sentry_collector_r2' "$fleet_positive" >/dev/null
grep -F 'lane_mempool_ready=true' "$fleet_positive" >/dev/null
grep -F 'lane_minswap_v2_runtime_ready=true' "$fleet_positive" >/dev/null

if env -i \
  PATH="$PATH" \
  HOME="$HOME" \
  SENTRY_RELEASE_TARBALL="$tarball" \
  SENTRY_RELEASE_HASH="sha256-mismatch" \
  bash "$SCRIPT" --require-lane=minswap-v2-package >/dev/null 2>"$TMP/minswap-package-hash.err"; then
  echo "expected mismatched minswap-v2-package hash to fail" >&2
  exit 1
fi
grep -F 'lane minswap-v2-package is not ready: sentry_release_hash_mismatch' \
  "$TMP/minswap-package-hash.err" >/dev/null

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

minswap_partial="$TMP/minswap-partial.properties"
env -i \
  PATH="$PATH" \
  HOME="$HOME" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  DEX_MINSWAP_V2_POOL_PAIRS_URL="http://bean-index:8080/dex/minswap-v2/pool-pairs" \
  bash "$SCRIPT" --out="$minswap_partial"
grep -F 'minswap_v2_pool_pairs_url=http://bean-index:8080/dex/minswap-v2/pool-pairs' "$minswap_partial" >/dev/null
grep -F 'minswap_v2_pool_pairs_url_ready=true' "$minswap_partial" >/dev/null
grep -F 'lane_minswap_v2_runtime_blockers=mempool_feed worker_version' "$minswap_partial" >/dev/null

if run_clean --require-lane=minswap-v2-runtime >/dev/null 2>"$TMP/minswap-runtime.err"; then
  echo "expected missing minswap-v2-runtime lane to fail" >&2
  exit 1
fi
grep -F 'lane minswap-v2-runtime is not ready: minswap_v2_pool_pairs_url mempool_feed clickhouse worker_version' "$TMP/minswap-runtime.err" >/dev/null

echo "cnt-dex-gate-preflight-test: ok"
