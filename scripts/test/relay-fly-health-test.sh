#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

hash="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

run_health() {
  env RELAY_HEALTH_DRY_RUN=1 RELAY_HEALTH_DRY_RUN_REGION=nrt "$@" \
    bash "$repo_root/scripts/relay-fly-health.sh"
}

default_out="$tmp/default.out"
run_health >"$default_out"
grep -q -- '--region nrt --timeout 8 preview:localhost:3001:2 preprod:localhost:3002:1' \
  "$default_out"
if grep -q -- '--tip' "$default_out"; then
  echo "default relay health command unexpectedly passed --tip" >&2
  exit 1
fi

leios_out="$tmp/leios.out"
run_health \
  RELAY_HEALTH_TARGETS=leios:localhost:3003:164 \
  RELAY_HEALTH_TIP="1234:$hash" \
  >"$leios_out"
grep -q -- "--region nrt --timeout 8 --tip 1234:$hash leios:localhost:3003:164" \
  "$leios_out"

if run_health RELAY_HEALTH_TIP=not-a-tip >"$tmp/bad-tip.out" 2>&1; then
  echo "expected malformed RELAY_HEALTH_TIP to fail" >&2
  exit 1
fi
grep -q 'RELAY_HEALTH_TIP must be slot:64-hex-hash' "$tmp/bad-tip.out"

echo "relay-fly-health-test: PASS"
