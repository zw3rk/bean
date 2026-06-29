#!/usr/bin/env bash
# Live Koios<->Kalxas parity smoke.
#
# The OFFLINE source of truth for "can Kalxas serve the same surface as Koios?" is the conformance
# suite cloud/sentry-api-cf/test/koios-parity.test.ts (run with `make koios-parity`). This script is the
# DEPLOYED counterpart: it walks the exact set of routes that suite marks as served (covered/partial) --
# read straight from cloud/sentry-api-cf/test/koios-parity-manifest.ts so the two can never drift -- and
# proves the live Worker at $KALXAS_BASE actually answers each one (HTTP 200 + parseable JSON).
#
# Sample requests use placeholder hashes/policies, so a 200 means "the route is wired and responds",
# not "this entity exists". That is the right assertion for a coverage smoke. Field-level shape
# comparison against Koios is asserted offline (shapes differ deliberately, e.g. /tip vs /v1/chain); set
# KOIOS_BASE to additionally confirm the comparison oracle is reachable and print its tip as an anchor.
#
# Usage:
#   scripts/koios-parity-live.sh
#   KALXAS_BASE=https://sentry-api.kalxas.com KOIOS_BASE=https://api.koios.rest/api/v1 \
#     scripts/koios-parity-live.sh
#
# Env:
#   KALXAS_BASE  deployed Kalxas API base (default: https://sentry-api.kalxas.com)
#   KOIOS_BASE   optional Koios oracle base; when set, its /tip is pinged as a reachability anchor
#   TIMEOUT      curl timeout per route in seconds (default: 30)
set -euo pipefail

KALXAS_BASE="${KALXAS_BASE:-https://sentry-api.kalxas.com}"
KOIOS_BASE="${KOIOS_BASE:-}"
TIMEOUT="${TIMEOUT:-30}"

# Resolve repo paths relative to this script so it runs from anywhere.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
API_DIR="$SCRIPT_DIR/../cloud/sentry-api-cf"

fail() { echo "error: $*" >&2; exit 1; }

command -v node >/dev/null 2>&1 || fail "node not on PATH (run via 'make koios-parity-live' for the nix devShell)"
command -v jq   >/dev/null 2>&1 || fail "jq not on PATH (run via 'make koios-parity-live' for the nix devShell)"

echo "Koios<->Kalxas live parity smoke"
echo "  kalxas base : $KALXAS_BASE"
echo "  koios base  : ${KOIOS_BASE:-<not set>}"
echo

# Pull the served (covered/partial) routes from the manifest as TSV: koios<TAB>kalxas<TAB>sample.
# --experimental-transform-types lets node import the .ts manifest directly; its warning goes to stderr.
mapfile -t ROWS < <(
  cd "$API_DIR" && node --experimental-transform-types -e '
    import("./test/koios-parity-manifest.ts").then((m) => {
      for (const e of m.KOIOS_ENDPOINTS) {
        if (e.sample) process.stdout.write([e.koios, e.kalxas, e.sample].join("\t") + "\n");
      }
    }).catch((err) => { console.error(err); process.exit(1); });
  ' 2>/dev/null
)

[ "${#ROWS[@]}" -gt 0 ] || fail "no served routes enumerated from the manifest"

pass=0
failures=0
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

for row in "${ROWS[@]}"; do
  koios="${row%%$'\t'*}"
  rest="${row#*$'\t'}"
  kalxas="${rest%%$'\t'*}"
  sample="${rest#*$'\t'}"
  url="$KALXAS_BASE$sample"

  code="$(curl -s -o "$tmp" -w '%{http_code}' --max-time "$TIMEOUT" "$url" || echo 000)"
  if [ "$code" = "200" ] && jq -e . "$tmp" >/dev/null 2>&1; then
    printf '  \033[0;32mok\033[0m   %-26s -> %-22s (%s)\n' "$koios" "$kalxas" "$sample"
    pass=$((pass + 1))
  else
    printf '  \033[0;31mFAIL\033[0m %-26s -> %-22s http=%s (%s)\n' "$koios" "$kalxas" "$code" "$sample"
    failures=$((failures + 1))
  fi
done

echo
echo "served routes: $pass ok, $failures failed (of $((pass + failures)))"

# Optional: confirm the Koios oracle is reachable (anchor for the offline shape comparison).
if [ -n "$KOIOS_BASE" ]; then
  echo
  echo "koios oracle anchor:"
  if curl -fsS --max-time "$TIMEOUT" "$KOIOS_BASE/tip" -o "$tmp" 2>/dev/null && jq -e . "$tmp" >/dev/null 2>&1; then
    tip="$(jq -c '.[0] // .' "$tmp" 2>/dev/null || echo '?')"
    echo "  ok   $KOIOS_BASE/tip -> $tip"
  else
    echo "  warn $KOIOS_BASE/tip unreachable (offline shape parity is asserted by 'make koios-parity')"
  fi
fi

[ "$failures" -eq 0 ] || fail "$failures served route(s) did not answer on $KALXAS_BASE"
echo
echo "PASS: deployed Kalxas serves all $pass Koios-parity routes the conformance suite asserts."
