#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
entrypoint="$repo_root/cloud/relay-fly/entrypoint-leios.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

run_entrypoint() {
  env LEIOS_DRY_RUN=1 "$@" sh "$entrypoint"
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

echo "leios-relay-topology-test: PASS"
