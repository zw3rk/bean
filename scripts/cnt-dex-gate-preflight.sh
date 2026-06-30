#!/usr/bin/env bash
# Read-only preflight for the remaining CNT/DEX operator-gated lanes.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/cnt-dex-gate-preflight.sh [options]

Options:
  --out=<file>             Write properties to this file instead of stdout
  --require-lane=<lane>    Fail unless this lane can start; repeatable
                           lanes: wingriders,cnt-cip26,worker-deploy,mempool,full-index,
                                  splash-authority,vyfinance-authority,minswap-v2-package,
                                  minswap-v2-runtime
  -h, --help               Show this help

Environment probes:
  MAINNET_OFF_HEAP_INDEX   Complete mainnet off-heap/LSM index path
  MAINNET_LSM_DIR          Fallback complete mainnet off-heap/LSM index path
  MAINNET_IMMUTABLEDB      Mainnet ImmutableDB path for raw exports
  WINGRIDERS_RAW_EXPORT_DIR
                           Existing raw cntDexExport output for WingRiders filtering/loading
  CIP26_REGISTRY_MIRROR    Token-registry mirror root or mappings directory
  CLICKHOUSE_HTTP_URL      ClickHouse HTTP endpoint; alternative to clickhouse-client
  WORKER_VERSION           Concrete deployed Worker version for evidence capture
  CLOUDFLARE_API_TOKEN     Wrangler credential indicator for deploy readiness
  SENTRY_COLLECTOR_R2_EVIDENCE
                           Redacted production Cloudflare collector/R2 mempool evidence path
                           (aliases: SENTRY_MEMPOOL_FLEET_EVIDENCE,
                           SENTRY_FLEET_MEMPOOL_EVIDENCE)
  CONTROLLED_NODE_TOPOLOGY Sanitized controlled-node topology/proof path
  CARDANO_NODE_SOCKET_PATH Local cardano-node socket indicator
  SPLASH_SOURCE_AUTHORITY_MANIFEST
                           Primary Splash/Spectrum deployed-source/hash manifest path
  VYFINANCE_SOURCE_AUTHORITY_MANIFEST
                           Primary VyFinance deployed-source/hash manifest path
  SENTRY_RELEASE_TARBALL   Built bean-sentry release tarball from `make sentry-release`
  SENTRY_RELEASE_HASH      SRI sha256 printed by `make sentry-release`
  MINSWAP_V2_POOL_PAIRS_URL
                           Production sentry-ingest pool-pair snapshot URL for decoded V2 intents

This command never contacts production services and never validates secrets. It only turns local
paths, tools, and explicit environment markers into machine-readable start/blocked status.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

OUT=""
REQUIRED_LANES=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --out=*) OUT="${1#--out=}" ;;
    --require-lane=*) REQUIRED_LANES+=("${1#--require-lane=}") ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$OUT" in
  *$'\n'*|*$'\r'*) fail "output path must not contain newlines" ;;
esac

bool() {
  if [ "$1" = "1" ]; then
    printf 'true'
  else
    printf 'false'
  fi
}

exists_dir() {
  [ -n "$1" ] && [ -d "$1" ]
}

exists_file() {
  [ -n "$1" ] && [ -f "$1" ]
}

command_present() {
  command -v "$1" >/dev/null 2>&1
}

index_path="${MAINNET_OFF_HEAP_INDEX:-${MAINNET_LSM_DIR:-}}"
if [ -z "$index_path" ]; then
  for candidate in \
    /srv/bean-index/fg/mainnet-lsm-idx \
    /srv/bean-index/lsm/mainnet/current \
    /srv/bean-index/lsm/mainnet
  do
    if [ -d "$candidate" ]; then
      index_path="$candidate"
      break
    fi
  done
fi

index_required_dirs=(matches spentAt byPaymentCred byPolicy byCreatingTx bySpendingTx txById datumByHash)
index_ready=0
if [ -n "$index_path" ] && [ -d "$index_path" ] && [ -f "$index_path/tip" ]; then
  index_ready=1
  for dir in "${index_required_dirs[@]}"; do
    if [ ! -d "$index_path/$dir" ]; then
      index_ready=0
      break
    fi
  done
fi

immutabledb_path="${MAINNET_IMMUTABLEDB:-/srv/bean-index/fg/mainnet-fg.db}"
immutabledb_ready=0
exists_dir "$immutabledb_path" && immutabledb_ready=1

wingriders_raw_export="${WINGRIDERS_RAW_EXPORT_DIR:-}"
wingriders_raw_ready=0
if [ -n "$wingriders_raw_export" ] \
  && [ -f "$wingriders_raw_export/dex_pool_state.jsonl" ] \
  && [ -f "$wingriders_raw_export/dex_swap.jsonl" ]; then
  wingriders_raw_ready=1
fi

registry_mirror="${CIP26_REGISTRY_MIRROR:-/srv/bean-index/cip26-registry}"
registry_mappings="$registry_mirror"
case "$registry_mirror" in
  */mappings) ;;
  *) registry_mappings="$registry_mirror/mappings" ;;
esac
registry_ready=0
exists_dir "$registry_mappings" && registry_ready=1

clickhouse_http_ready=0
[ -n "${CLICKHOUSE_HTTP_URL:-}" ] && clickhouse_http_ready=1

clickhouse_client_ready=0
command_present clickhouse-client && clickhouse_client_ready=1

clickhouse_ready=0
if [ "$clickhouse_http_ready" = "1" ] || [ "$clickhouse_client_ready" = "1" ]; then
  clickhouse_ready=1
fi

wrangler_ready=0
if command_present wrangler || command_present npx; then
  wrangler_ready=1
fi

cloudflare_token_ready=0
[ -n "${CLOUDFLARE_API_TOKEN:-}" ] && cloudflare_token_ready=1

worker_version_ready=0
[ -n "${WORKER_VERSION:-}" ] && worker_version_ready=1

controlled_topology="${CONTROLLED_NODE_TOPOLOGY:-}"
controlled_topology_ready=0
if exists_file "$controlled_topology" || exists_dir "$controlled_topology"; then
  controlled_topology_ready=1
fi

cardano_node_ready=0
command_present cardano-node && cardano_node_ready=1

cardano_socket_ready=0
[ -n "${CARDANO_NODE_SOCKET_PATH:-}" ] && [ -S "${CARDANO_NODE_SOCKET_PATH:-}" ] && cardano_socket_ready=1

sentry_collector_r2_evidence="${SENTRY_COLLECTOR_R2_EVIDENCE:-${SENTRY_MEMPOOL_FLEET_EVIDENCE:-${SENTRY_FLEET_MEMPOOL_EVIDENCE:-}}}"
sentry_collector_r2_ready=0
if exists_file "$sentry_collector_r2_evidence" || exists_dir "$sentry_collector_r2_evidence"; then
  sentry_collector_r2_ready=1
fi
sentry_mempool_fleet_evidence="$sentry_collector_r2_evidence"
sentry_mempool_fleet_ready="$sentry_collector_r2_ready"

mempool_feed_ready=0
mempool_feed_mode="none"
if [ "$sentry_collector_r2_ready" = "1" ]; then
  mempool_feed_ready=1
  mempool_feed_mode="sentry_collector_r2"
elif [ "$controlled_topology_ready" = "1" ] \
  && [ "$cardano_node_ready" = "1" ] \
  && [ "$cardano_socket_ready" = "1" ]; then
  mempool_feed_ready=1
  mempool_feed_mode="controlled_node"
fi

splash_manifest="${SPLASH_SOURCE_AUTHORITY_MANIFEST:-}"
splash_authority_ready=0
exists_file "$splash_manifest" && splash_authority_ready=1

vyfinance_manifest="${VYFINANCE_SOURCE_AUTHORITY_MANIFEST:-}"
vyfinance_authority_ready=0
exists_file "$vyfinance_manifest" && vyfinance_authority_ready=1

sentry_release_tarball="${SENTRY_RELEASE_TARBALL:-}"
sentry_release_tarball_ready=0
exists_file "$sentry_release_tarball" && sentry_release_tarball_ready=1

sentry_release_hash="${SENTRY_RELEASE_HASH:-}"
sentry_release_hash_ready=0
[ -n "$sentry_release_hash" ] && sentry_release_hash_ready=1

sentry_release_hash_tool_ready=0
command_present nix && sentry_release_hash_tool_ready=1

sentry_release_hash_actual=""
sentry_release_hash_matches=0
if [ "$sentry_release_tarball_ready" = "1" ] && [ "$sentry_release_hash_ready" = "1" ] \
  && [ "$sentry_release_hash_tool_ready" = "1" ]; then
  if sentry_release_hash_actual="$(nix hash file --sri --type sha256 "$sentry_release_tarball" 2>/dev/null)"; then
    [ "$sentry_release_hash_actual" = "$sentry_release_hash" ] && sentry_release_hash_matches=1
  else
    sentry_release_hash_actual=""
  fi
fi

minswap_v2_pool_pairs_url="${MINSWAP_V2_POOL_PAIRS_URL:-${DEX_MINSWAP_V2_POOL_PAIRS_URL:-}}"
minswap_v2_pool_pairs_url_ready=0
[ -n "$minswap_v2_pool_pairs_url" ] && minswap_v2_pool_pairs_url_ready=1

wingriders_ready=0
if { [ "$immutabledb_ready" = "1" ] || [ "$wingriders_raw_ready" = "1" ]; } \
  && [ "$clickhouse_ready" = "1" ] \
  && [ "$worker_version_ready" = "1" ]; then
  wingriders_ready=1
fi

cnt_cip26_ready=0
if [ "$registry_ready" = "1" ] && [ "$index_ready" = "1" ] && [ "$clickhouse_ready" = "1" ]; then
  cnt_cip26_ready=1
fi

worker_deploy_ready=0
if [ "$wrangler_ready" = "1" ] && [ "$cloudflare_token_ready" = "1" ] && [ "$worker_version_ready" = "1" ]; then
  worker_deploy_ready=1
fi

mempool_ready=0
if [ "$mempool_feed_ready" = "1" ] \
  && [ "$clickhouse_ready" = "1" ] \
  && [ "$worker_version_ready" = "1" ]; then
  mempool_ready=1
fi

full_index_ready="$index_ready"

minswap_v2_package_ready=0
if [ "$sentry_release_tarball_ready" = "1" ] \
  && [ "$sentry_release_hash_ready" = "1" ] \
  && [ "$sentry_release_hash_matches" = "1" ]; then
  minswap_v2_package_ready=1
fi

minswap_v2_runtime_ready=0
if [ "$minswap_v2_pool_pairs_url_ready" = "1" ] \
  && [ "$mempool_feed_ready" = "1" ] \
  && [ "$clickhouse_ready" = "1" ] \
  && [ "$worker_version_ready" = "1" ]; then
  minswap_v2_runtime_ready=1
fi

lane_value() {
  case "$1" in
    wingriders) printf '%s' "$wingriders_ready" ;;
    cnt-cip26) printf '%s' "$cnt_cip26_ready" ;;
    worker-deploy) printf '%s' "$worker_deploy_ready" ;;
    mempool) printf '%s' "$mempool_ready" ;;
    full-index) printf '%s' "$full_index_ready" ;;
    splash-authority) printf '%s' "$splash_authority_ready" ;;
    vyfinance-authority) printf '%s' "$vyfinance_authority_ready" ;;
    minswap-v2-package) printf '%s' "$minswap_v2_package_ready" ;;
    minswap-v2-runtime) printf '%s' "$minswap_v2_runtime_ready" ;;
    *) fail "unknown lane: $1" ;;
  esac
}

lane_blockers() {
  case "$1" in
    wingriders)
      [ "$immutabledb_ready" = "1" ] || [ "$wingriders_raw_ready" = "1" ] || printf ' immutabledb_or_raw_export'
      [ "$clickhouse_ready" = "1" ] || printf ' clickhouse'
      [ "$worker_version_ready" = "1" ] || printf ' worker_version'
      ;;
    cnt-cip26)
      [ "$registry_ready" = "1" ] || printf ' registry_mirror'
      [ "$index_ready" = "1" ] || printf ' mainnet_index'
      [ "$clickhouse_ready" = "1" ] || printf ' clickhouse'
      ;;
    worker-deploy)
      [ "$wrangler_ready" = "1" ] || printf ' wrangler_or_npx'
      [ "$cloudflare_token_ready" = "1" ] || printf ' cloudflare_token'
      [ "$worker_version_ready" = "1" ] || printf ' worker_version'
      ;;
    mempool)
      [ "$mempool_feed_ready" = "1" ] || printf ' mempool_feed'
      [ "$clickhouse_ready" = "1" ] || printf ' clickhouse'
      [ "$worker_version_ready" = "1" ] || printf ' worker_version'
      ;;
    full-index)
      [ "$index_ready" = "1" ] || printf ' mainnet_index'
      ;;
    splash-authority)
      [ "$splash_authority_ready" = "1" ] || printf ' splash_manifest'
      ;;
    vyfinance-authority)
      [ "$vyfinance_authority_ready" = "1" ] || printf ' vyfinance_manifest'
      ;;
    minswap-v2-package)
      [ "$sentry_release_tarball_ready" = "1" ] || printf ' sentry_release_tarball'
      [ "$sentry_release_hash_ready" = "1" ] || printf ' sentry_release_hash'
      if [ "$sentry_release_tarball_ready" = "1" ] && [ "$sentry_release_hash_ready" = "1" ]; then
        [ "$sentry_release_hash_tool_ready" = "1" ] || printf ' sentry_release_hash_tool'
        [ "$sentry_release_hash_tool_ready" != "1" ] || [ "$sentry_release_hash_matches" = "1" ] \
          || printf ' sentry_release_hash_mismatch'
      fi
      ;;
    minswap-v2-runtime)
      [ "$minswap_v2_pool_pairs_url_ready" = "1" ] || printf ' minswap_v2_pool_pairs_url'
      [ "$mempool_feed_ready" = "1" ] || printf ' mempool_feed'
      [ "$clickhouse_ready" = "1" ] || printf ' clickhouse'
      [ "$worker_version_ready" = "1" ] || printf ' worker_version'
      ;;
    *) fail "unknown lane: $1" ;;
  esac
}

emit() {
  local lane blockers
  cat <<EOF
worktree=$ROOT
index_path=$index_path
index_ready=$(bool "$index_ready")
immutabledb_path=$immutabledb_path
immutabledb_ready=$(bool "$immutabledb_ready")
wingriders_raw_export=$wingriders_raw_export
wingriders_raw_export_ready=$(bool "$wingriders_raw_ready")
registry_mirror=$registry_mirror
registry_mappings=$registry_mappings
registry_ready=$(bool "$registry_ready")
clickhouse_http_ready=$(bool "$clickhouse_http_ready")
clickhouse_client_ready=$(bool "$clickhouse_client_ready")
clickhouse_ready=$(bool "$clickhouse_ready")
wrangler_or_npx_ready=$(bool "$wrangler_ready")
cloudflare_token_ready=$(bool "$cloudflare_token_ready")
worker_version_ready=$(bool "$worker_version_ready")
controlled_topology=$controlled_topology
controlled_topology_ready=$(bool "$controlled_topology_ready")
cardano_node_ready=$(bool "$cardano_node_ready")
cardano_socket_ready=$(bool "$cardano_socket_ready")
sentry_collector_r2_evidence=$sentry_collector_r2_evidence
sentry_collector_r2_ready=$(bool "$sentry_collector_r2_ready")
sentry_mempool_fleet_evidence=$sentry_mempool_fleet_evidence
sentry_mempool_fleet_ready=$(bool "$sentry_mempool_fleet_ready")
mempool_feed_ready=$(bool "$mempool_feed_ready")
mempool_feed_mode=$mempool_feed_mode
splash_authority_manifest=$splash_manifest
splash_authority_ready=$(bool "$splash_authority_ready")
vyfinance_authority_manifest=$vyfinance_manifest
vyfinance_authority_ready=$(bool "$vyfinance_authority_ready")
sentry_release_tarball=$sentry_release_tarball
sentry_release_tarball_ready=$(bool "$sentry_release_tarball_ready")
sentry_release_hash_ready=$(bool "$sentry_release_hash_ready")
sentry_release_hash_tool_ready=$(bool "$sentry_release_hash_tool_ready")
sentry_release_hash_actual=$sentry_release_hash_actual
sentry_release_hash_matches=$(bool "$sentry_release_hash_matches")
minswap_v2_pool_pairs_url=$minswap_v2_pool_pairs_url
minswap_v2_pool_pairs_url_ready=$(bool "$minswap_v2_pool_pairs_url_ready")
EOF
  for lane in \
    wingriders \
    cnt-cip26 \
    worker-deploy \
    mempool \
    full-index \
    splash-authority \
    vyfinance-authority \
    minswap-v2-package \
    minswap-v2-runtime
  do
    blockers="$(lane_blockers "$lane" | sed 's/^ //')"
    [ -n "$blockers" ] || blockers="none"
    printf 'lane_%s_ready=%s\n' "$(printf '%s' "$lane" | tr '-' '_')" "$(bool "$(lane_value "$lane")")"
    printf 'lane_%s_blockers=%s\n' "$(printf '%s' "$lane" | tr '-' '_')" "$blockers"
  done
}

if [ -n "$OUT" ]; then
  mkdir -p "$(dirname "$OUT")"
  emit >"$OUT"
else
  emit
fi

for lane in "${REQUIRED_LANES[@]}"; do
  if [ "$(lane_value "$lane")" != "1" ]; then
    blockers="$(lane_blockers "$lane" | sed 's/^ //')"
    fail "lane $lane is not ready: ${blockers:-unknown}"
  fi
done
