#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

OUT_DIR="$TMP/report" \
PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" caddy-commands >/dev/null

cmd="$TMP/report/caddy-smoke-commands.sh"
[ -f "$cmd" ] || { echo "missing generated Caddy smoke command script" >&2; exit 1; }

grep -F 'https://preview.idx.kalxas.com/health' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/matches' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/rich/cnt/tokens' "$cmd" >/dev/null
grep -F 'limit=0' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/rich/dex/pools' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/ogmios' "$cmd" >/dev/null

if grep -F 'https://preview.idx.kalxas.com/cnt/tokens' "$cmd" >/dev/null; then
  echo "public CNT route must include /rich prefix" >&2
  exit 1
fi

if grep -F 'https://preview.idx.kalxas.com/dex/pools' "$cmd" >/dev/null; then
  echo "public DEX route must include /rich prefix" >&2
  exit 1
fi

echo "bean-index-preview-smoke public route generation ok"
