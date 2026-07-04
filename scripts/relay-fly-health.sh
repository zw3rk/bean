#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Fleet-wide relay health collector (relay-metrics plan §C). For EACH started bean-relay machine it
# runs the bundled RelayFleetHealthMain probe ON THAT MACHINE against its own localhost ports — the
# only correct way, since the relay's anycast dedicated IP routes to the nearest machine, so probing
# the public IP from here is misleading. Each per-machine probe emits `ROW`-tagged TSV lines on
# stdout; this script just streams them all. The caller (`make relay-fly-health`) pipes the collected
# rows into `RelayFleetHealthMain --aggregate`, which computes each machine's lag against the fleet-
# leading tip and renders the one-screen table. Run from cloud/relay-fly so fly resolves the app from
# fly.toml. Progress goes to stderr; only the TSV rows go to stdout.
set -euo pipefail

# Per-network localhost targets to probe on each machine: <net>:<host>:<port>:<magic>. Defaults match
# the canonical relay fan-out port map (preview 3001/magic 2, preprod 3002/magic 1); override with
# RELAY_HEALTH_TARGETS (e.g. add "leios:localhost:3003:164" on a leios-serving fleet).
TARGETS="${RELAY_HEALTH_TARGETS:-preview:localhost:3001:2 preprod:localhost:3002:1}"
TIMEOUT="${RELAY_HEALTH_TIMEOUT:-8}"
TIP="${RELAY_HEALTH_TIP:-}"
# The relay image lays the bundle down at /opt/node-app (Dockerfile COPY node-app /opt/node-app), so
# the classpath wildcard is /opt/node-app/lib/* — Java expands it itself (no shell to glob it under
# `fly ssh -C`, which is execve). Kept overridable for a relocated bundle.
CLASSPATH="${RELAY_HEALTH_CLASSPATH:-/opt/node-app/lib/*}"
MAIN="com.zw3rk.bean.node.relay.RelayFleetHealthMain"

if [ -n "$TIP" ] && ! [[ "$TIP" =~ ^[0-9]+:[0-9A-Fa-f]{64}$ ]]; then
  echo "✗ RELAY_HEALTH_TIP must be slot:64-hex-hash, got: $TIP" >&2
  exit 2
fi

probe_command() {
  local region="$1"
  if [ -n "$TIP" ]; then
    printf 'java -cp %s %s --region %s --timeout %s --tip %s %s' \
      "$CLASSPATH" "$MAIN" "$region" "$TIMEOUT" "$TIP" "$TARGETS"
  else
    printf 'java -cp %s %s --region %s --timeout %s %s' \
      "$CLASSPATH" "$MAIN" "$region" "$TIMEOUT" "$TARGETS"
  fi
}

if [ "${RELAY_HEALTH_DRY_RUN:-0}" = "1" ]; then
  probe_command "${RELAY_HEALTH_DRY_RUN_REGION:-dry-run}"
  printf '\n'
  exit 0
fi

machines="$(fly machines list --json)"
count="$(printf '%s' "$machines" | jq 'length')"
if [ "$count" -eq 0 ]; then
  echo "✗ no relay machines — run 'make relay-fly-deploy' first" >&2
  exit 1
fi

# One started machine per line as "<id>\t<region>". Probe each over `fly ssh -C`; the java stdout
# (TSV ROW lines) flows straight to this script's stdout for the aggregator to consume.
printf '%s' "$machines" \
  | jq -r '.[] | select(.state == "started") | "\(.id)\t\(.region)"' \
  | while IFS="$(printf '\t')" read -r id region; do
      [ -n "$id" ] || continue
      echo "→ probing $region ($id) …" >&2
      if ! fly ssh console --machine "$id" -C \
          "$(probe_command "$region")" 2>/dev/null; then
        echo "  ✗ $region ($id): fly ssh probe failed — skipped (machine down or unreachable)." >&2
      fi
    done
