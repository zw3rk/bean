#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
entrypoint="$repo_root/cloud/relay-fly/entrypoint-leios.sh"
active_entrypoint="$repo_root/cloud/relay-fly/entrypoint-leios-relay.sh"
multi_entrypoint="$repo_root/cloud/relay-fly/entrypoint.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

run_entrypoint() {
  env LEIOS_DRY_RUN=1 "$@" sh "$entrypoint"
}

run_active_entrypoint() {
  env LEIOS_DRY_RUN=1 LEIOS_POOL_COLD_VKEY=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff "$@" sh "$active_entrypoint"
}

run_multi_entrypoint() {
  env RELAY_DRY_RUN=1 \
    RELAY_NETWORKS=preview,preprod \
    PUBLIC_IP=203.0.113.20 \
    PREVIEW_LISTEN=3001 \
    PREVIEW_UPSTREAM_LISTEN=4001 \
    PREVIEW_POOL_COLD_VKEY=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff \
    PREVIEW_PROXY_PROTO=1 \
    PREPROD_LISTEN=3002 \
    PREPROD_UPSTREAM=bean.example:3002 \
    PREPROD_POOL_COLD_VKEY=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff \
    "$@" sh "$multi_entrypoint"
}

default_out="$tmp/default.out"
run_entrypoint >"$default_out"
grep -q '^LEIOS_MODE=public-upstream$' "$default_out"
grep -q '^LEIOS_UPSTREAM=leios-node.play.dev.cardano.org:3001$' "$default_out"
grep -q -- '--host leios-node.play.dev.cardano.org --port 3001' "$default_out"

producer_out="$tmp/producer.out"
run_entrypoint \
  LEIOS_MODE=producer-fanout \
  LEIOS_UPSTREAM_HOST=bean-producer.internal \
  LEIOS_UPSTREAM_PORT=4003 \
  >"$producer_out"
grep -q '^LEIOS_MODE=producer-fanout$' "$producer_out"
grep -q '^LEIOS_UPSTREAM=bean-producer.internal:4003$' "$producer_out"
grep -q -- '--host bean-producer.internal --port 4003' "$producer_out"

if run_entrypoint LEIOS_MODE=producer-fanout >"$tmp/bad-producer.out" 2>&1; then
  echo "expected producer-fanout with public default upstream to fail" >&2
  exit 1
fi
grep -q 'producer-fanout requires LEIOS_UPSTREAM_HOST/PORT' "$tmp/bad-producer.out"

if run_entrypoint LEIOS_MODE=bogus >"$tmp/bad-mode.out" 2>&1; then
  echo "expected invalid LEIOS_MODE to fail" >&2
  exit 1
fi
grep -q 'LEIOS_MODE must be public-upstream or producer-fanout' "$tmp/bad-mode.out"

active_out="$tmp/active-producer-dial-in.out"
run_active_entrypoint PUBLIC_IP=203.0.113.10 LEIOS_BOOTSTRAP=boot.example:3001 >"$active_out"
grep -q '^LEIOS_MODE=producer-dial-in$' "$active_out"
grep -q '^LEIOS_LISTEN=3003$' "$active_out"
grep -q '^LEIOS_UPSTREAM_LISTEN=4003$' "$active_out"
grep -q '^LEIOS_MAGIC=164$' "$active_out"
grep -q 'leios:listen=3003,upstream-listen=4003' "$active_out"
grep -q 'pool-cold-vkey=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff' "$active_out"
grep -q 'magic=164' "$active_out"
grep -q 'tx-buffer-max-bytes=8388608' "$active_out"
grep -q 'advertise=203.0.113.10:3003' "$active_out"
grep -q 'bootstrap=boot.example:3001' "$active_out"

active_override="$tmp/active-tx-budget-override.out"
run_active_entrypoint LEIOS_TX_BUFFER_MAX_BYTES=1048576 >"$active_override"
grep -q 'tx-buffer-max-bytes=1048576' "$active_override"

if env LEIOS_DRY_RUN=1 sh "$active_entrypoint" >"$tmp/active-missing-vkey.out" 2>&1; then
  echo "expected active producer-dial-in entrypoint without LEIOS_POOL_COLD_VKEY to fail" >&2
  exit 1
fi
grep -q 'LEIOS_POOL_COLD_VKEY is required' "$tmp/active-missing-vkey.out"

multi_out="$tmp/multi-relay.out"
run_multi_entrypoint >"$multi_out"
grep -q '^RELAY_MODE=multi-network$' "$multi_out"
grep -q 'preview:listen=3001,upstream-listen=4001' "$multi_out"
grep -q 'preprod:listen=3002,upstream=bean.example:3002' "$multi_out"
grep -q 'tx-buffer-max-bytes=8388608' "$multi_out"
grep -q 'proxy-proto' "$multi_out"

multi_override="$tmp/multi-relay-override.out"
run_multi_entrypoint RELAY_TX_BUFFER_MAX_BYTES=1048576 >"$multi_override"
grep -q 'tx-buffer-max-bytes=1048576' "$multi_override"

echo "leios-relay-topology-test: PASS"
