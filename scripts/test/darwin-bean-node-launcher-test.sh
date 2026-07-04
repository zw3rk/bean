#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

base="$tmp/bean"
home="$tmp/home"
mkdir -p "$base/preprod" "$base/leios" "$home"

run_launcher() {
  local net="$1"
  shift
  env \
    BEAN_DARWIN_BASE="$base" \
    BEAN_PREPROD_CWD="$home" \
    BEAN_NODE_DRY_RUN=1 \
    "$@" bash "$repo_root/ops/darwin-2/bean-node.sh" "$net"
}

assert_absent() {
  local pattern="$1"
  local file="$2"
  if grep -q -- "$pattern" "$file"; then
    echo "unexpected launcher argument '$pattern' in $file" >&2
    cat "$file" >&2
    exit 1
  fi
}

preview_default="$tmp/preview-default.out"
run_launcher preview >"$preview_default"
grep -q -- "--peer-rank tip-delivery" "$preview_default"
grep -q -- "--forge-veto monitor" "$preview_default"
grep -q -- "--forge-max-slots-behind 45" "$preview_default"
grep -q -- "--forge-late-spin-ms 2000" "$preview_default"
assert_absent "--protocol-major" "$preview_default"

preview_override="$tmp/preview-override.out"
run_launcher preview \
  BEAN_PREVIEW_PEER_RANK=adoption \
  BEAN_PREVIEW_FORGE_VETO=enforce \
  BEAN_PREVIEW_FORGE_MAX_SLOTS_BEHIND=80 \
  BEAN_PREVIEW_FORGE_LATE_SPIN_MS=1500 \
  >"$preview_override"
grep -q -- "--peer-rank adoption" "$preview_override"
grep -q -- "--forge-veto enforce" "$preview_override"
grep -q -- "--forge-max-slots-behind 80" "$preview_override"
grep -q -- "--forge-late-spin-ms 1500" "$preview_override"
assert_absent "--protocol-major" "$preview_override"

preprod_default="$tmp/preprod-default.out"
run_launcher preprod >"$preprod_default"
grep -q -- "--peer-rank adoption" "$preprod_default"
grep -q -- "--forge-veto monitor" "$preprod_default"
grep -q -- "--forge-max-slots-behind 45" "$preprod_default"
grep -q -- "--forge-late-spin-ms 2000" "$preprod_default"
assert_absent "--protocol-major" "$preprod_default"

preprod_override="$tmp/preprod-override.out"
run_launcher preprod \
  BEAN_PREPROD_PEER_RANK=tip-delivery \
  BEAN_PREPROD_FORGE_VETO=off \
  BEAN_PREPROD_FORGE_MAX_SLOTS_BEHIND=90 \
  BEAN_PREPROD_FORGE_LATE_SPIN_MS=2500 \
  >"$preprod_override"
grep -q -- "--peer-rank tip-delivery" "$preprod_override"
grep -q -- "--forge-veto off" "$preprod_override"
grep -q -- "--forge-max-slots-behind 90" "$preprod_override"
grep -q -- "--forge-late-spin-ms 2500" "$preprod_override"
assert_absent "--protocol-major" "$preprod_override"

leios_default="$tmp/leios-default.out"
run_launcher leios >"$leios_default"
grep -q -- "--protocol-major 12" "$leios_default"
grep -q -- "--relay 149.248.207.219:4003" "$leios_default"
grep -q -- "--relay-auth-skey $base/relay-creds/leios/relay-auth.skey" "$leios_default"
grep -q -- "--relay-auth-cert $base/relay-creds/leios/relay-auth.cert" "$leios_default"
grep -q -- "--relay-health 149.248.207.219:3003" "$leios_default"
grep -q -- "--relay-health-timeout-seconds 90" "$leios_default"

leios_health_override="$tmp/leios-health-override.out"
run_launcher leios BEAN_LEIOS_RELAY_HEALTH_TIMEOUT_SECONDS=12 >"$leios_health_override"
grep -q -- "--relay-health-timeout-seconds 12" "$leios_health_override"

echo "darwin-bean-node-launcher-test: PASS"
