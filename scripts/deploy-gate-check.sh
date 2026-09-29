#!/bin/sh
# Read-only deploy gate for a snapshot-booted bean node.
# Accepts only check. Does not submit, does not re-seed, does not bind a socket,
# and does not write a store. serve, scan, and rebuild are the bench harness.
# Build the classpath once: nix develop -c gradle :node-app:leiosClasspath
set -eu
if [ "${1:-}" != "check" ]; then
  echo "deploy-gate-check.sh accepts only check" >&2
  exit 2
fi
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
CP="$ROOT/node-app/build/leios-classpath.txt"
if [ ! -f "$CP" ]; then
  echo "missing $CP — run: nix develop -c gradle :node-app:leiosClasspath" >&2
  exit 2
fi
exec java --enable-native-access=ALL-UNNAMED -cp "$(cat "$CP")" \
  com.zw3rk.bean.node.deploy.DeployGateCheckMain "$@"
