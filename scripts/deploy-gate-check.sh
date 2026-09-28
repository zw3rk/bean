#!/bin/sh
# Read-only deploy gate for a snapshot-booted bean node.
# Does not submit, does not re-seed, and does not write to the node.
# Build the classpath once: nix develop -c gradle :node-app:leiosClasspath
set -eu
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
CP="$ROOT/node-app/build/leios-classpath.txt"
if [ ! -f "$CP" ]; then
  echo "missing $CP — run: nix develop -c gradle :node-app:leiosClasspath" >&2
  exit 2
fi
exec java --enable-native-access=ALL-UNNAMED -cp "$(cat "$CP")" \
  com.zw3rk.bean.node.deploy.DeployGateCheckMain "$@"
