#!/usr/bin/env bash
# Prove the retained node distribution discovers PoolTool from exactly one optional provider JAR.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
NODE_LIB="$ROOT/node-app/build/install/node-app/lib"
PROVIDER_JAR=${1-}

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

if [[ -z "$PROVIDER_JAR" ]]; then
  source_sha=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}")
  PROVIDER_JAR="$ROOT/node-ops-forge/build/libs/node-ops-forge-0.1.0-cut.${source_sha:0:12}.jar"
fi

[[ -d "$NODE_LIB" ]] || fail "node-app installDist is missing: $NODE_LIB"
[[ -f "$PROVIDER_JAR" ]] || fail "provider JAR is missing: $PROVIDER_JAR"
if find "$NODE_LIB" -maxdepth 1 -type f -name 'node-ops-forge-*.jar' -print -quit | grep -q .; then
  fail "node-app distribution must not bundle node-ops-forge"
fi
find "$NODE_LIB" -maxdepth 1 -type f -name 'node-observability-api-*.jar' -print -quit \
  | grep -q . || fail "node-app distribution lacks the neutral observability API"

service=META-INF/services/com.zw3rk.bean.observability.tip.TipEventSinkProviderV1
jar tf "$PROVIDER_JAR" | grep -Fxq "$service" \
  || fail "provider JAR lacks $service"

output=$(
  java -cp "$NODE_LIB/*:$PROVIDER_JAR" \
    com.zw3rk.bean.node.pooltool.PoolToolProviderClasspathSmokeMain
)
[[ "$output" == "POOLTOOL_PROVIDER_CLASSPATH_OK" ]] \
  || fail "unexpected provider classpath smoke output: $output"

printf 'PASS: node-app runtime plus one optional provider JAR discovers PoolTool\n'
