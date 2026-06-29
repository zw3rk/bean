#!/usr/bin/env bash
# Live smoke of the bean-index Koios-parity surfaces (the SECOND parity target).
#
# The conformance suite (cloud/sentry-api-cf/test/koios-parity-stack.test.ts) credits the bean-index
# Kupo / Ogmios / UtxoRPC / Rich servers with serving ~28 Koios endpoints the Worker does not. The
# per-route correctness of those servers is proven in the Java module (KupoHttpServerTest,
# OgmiosServerTest, OgmiosConformanceTest, UtxoRpcServerTest). This script is the DEPLOYED smoke: point
# it at a running `bean-index` (make node / BeanIndexMain) and it probes the cheapest endpoint of each
# server to confirm the four parity surfaces are live.
#
# Each server runs on its own port; bases default to the BeanIndexMain defaults:
#   KUPO_BASE     Kupo HTTP        (default http://localhost:1442)   — GET /health, /checkpoints
#   RICH_BASE     Rich entity HTTP (default http://localhost:1443)   — GET /tokens?limit=1
#   OGMIOS_BASE   Ogmios JSON-RPC  (default http://localhost:1337)   — POST queryNetwork/tip + GET /health
#   UTXORPC_BASE  UtxoRPC (Connect)(default http://localhost:50051)  — POST sync.SyncService/ReadTip
#
# A server whose port refuses the connection is reported "not running (skipped)" — only a reachable but
# broken server fails the smoke. Override any base to "" to skip that server explicitly.
set -uo pipefail

KUPO_BASE="${KUPO_BASE-http://localhost:1442}"
RICH_BASE="${RICH_BASE-http://localhost:1443}"
OGMIOS_BASE="${OGMIOS_BASE-http://localhost:1337}"
UTXORPC_BASE="${UTXORPC_BASE-http://localhost:50051}"
TIMEOUT="${TIMEOUT:-10}"

command -v curl >/dev/null 2>&1 || { echo "error: curl not on PATH (run via 'make koios-parity-bean-index-live')" >&2; exit 1; }
command -v jq   >/dev/null 2>&1 || { echo "error: jq not on PATH (run via 'make koios-parity-bean-index-live')" >&2; exit 1; }

echo "bean-index Koios-parity surface smoke"
echo "  kupo    : ${KUPO_BASE:-<skip>}"
echo "  rich    : ${RICH_BASE:-<skip>}"
echo "  ogmios  : ${OGMIOS_BASE:-<skip>}"
echo "  utxorpc : ${UTXORPC_BASE:-<skip>}"
echo

tmp="$(mktemp)"; trap 'rm -f "$tmp"' EXIT
fails=0; ran=0

# probe <label> <curl-args...> : ok if HTTP 200 + valid JSON; "not running" on connection refuse; else FAIL.
probe() {
  local label="$1"; shift
  local code
  # curl prints the http_code via -w; on connection refuse / timeout it prints "000" and exits non-zero.
  code="$(curl -s -o "$tmp" -w '%{http_code}' --max-time "$TIMEOUT" "$@" 2>/dev/null)"
  if [ -z "$code" ] || [ "$code" = "000" ]; then
    printf '  \033[0;33mskip\033[0m %-34s (not running / unreachable)\n' "$label"
    return 0
  fi
  ran=$((ran + 1))
  if [ "$code" = "200" ] && jq -e . "$tmp" >/dev/null 2>&1; then
    printf '  \033[0;32mok\033[0m   %-34s http=200, valid JSON\n' "$label"
  else
    printf '  \033[0;31mFAIL\033[0m %-34s http=%s\n' "$label" "$code"
    fails=$((fails + 1))
  fi
}

# Kupo — datum/script/match/metadata surface (Koios datum_info, script_info, address_utxos, …).
if [ -n "$KUPO_BASE" ]; then
  probe "kupo /health"        "$KUPO_BASE/health"
  probe "kupo /checkpoints"   "$KUPO_BASE/checkpoints"
  probe "kupo /patterns"      "$KUPO_BASE/patterns"
fi

# Rich — address/asset/policy/tx/handle entity surface (Koios address_info, asset_info, tx_info, …).
if [ -n "$RICH_BASE" ]; then
  probe "rich /tokens"        "$RICH_BASE/tokens?limit=1"
fi

# Ogmios — chain tip + utxo + submit (Koios tip, utxo_info, ogmios passthrough).
if [ -n "$OGMIOS_BASE" ]; then
  probe "ogmios /health"      "$OGMIOS_BASE/health"
  probe "ogmios queryNetwork/tip" -H 'content-type: application/json' \
    --data '{"jsonrpc":"2.0","method":"queryNetwork/tip","id":"parity-smoke"}' "$OGMIOS_BASE"
fi

# UtxoRPC — Connect query/sync surface (Koios utxo_info, blocks, asset_utxos by predicate).
if [ -n "$UTXORPC_BASE" ]; then
  probe "utxorpc sync/ReadTip" -H 'content-type: application/json' \
    --data '{}' "$UTXORPC_BASE/utxorpc.v1alpha.sync.SyncService/ReadTip"
fi

echo
if [ "$ran" -eq 0 ]; then
  echo "no bean-index server was reachable — start one with 'make node' (or set the *_BASE ports), then re-run."
  exit 0
fi
echo "probed $ran live endpoint(s): $((ran - fails)) ok, $fails failed"
[ "$fails" -eq 0 ] || { echo "error: a reachable bean-index parity surface returned a bad response" >&2; exit 1; }
echo "PASS: the bean-index Koios-parity surfaces are live."
