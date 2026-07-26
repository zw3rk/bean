#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

require_file() {
  [[ -f "$1" ]] || fail "missing required file: $1"
}

reject_path() {
  [[ ! -e "$1" ]] || fail "retired split path remains: $1"
}

grep -Fq '"node-ops-forge"' settings.gradle.kts \
  || fail "settings omit node-ops-forge"
grep -Fq 'mainClass.set("com.zw3rk.bean.node.forge.ForgeOpsMain")' \
  node-ops-forge/build.gradle.kts \
  || fail "forge operations distribution has the wrong main"

for task in forgeAdoptionAuthoritative forgeAdoptionSentry forgeAdoptionN2n; do
  grep -Fq "tasks.register<JavaExec>(\"$task\")" node-ops-forge/build.gradle.kts \
    || fail "node-ops-forge lacks $task"
  if grep -Fq "tasks.register<JavaExec>(\"$task\")" node-app/build.gradle.kts; then
    fail "node-app still owns $task"
  fi
done

for retained in \
  ForgeAdoptionLedger.java ForgeAdoptionTracker.java ProducerWiring.java \
  forge/BlockProducer.java forge/ForgeServeMain.java forge/ForgeService.java \
  forge/LeadershipSchedule.java forge/LeadershipScheduleProvider.java \
  forge/LeiosVotingKey.java forge/PoolKeys.java forge/ProducerService.java; do
  require_file "node-app/src/main/java/com/zw3rk/bean/node/$retained"
done

for moved in \
  forge/AdoptionStatus.java forge/AuthoritativeVerdictCsv.java \
  forge/ForgeAdoptionAuthoritative.java forge/ForgeAdoptionAuthoritativeMain.java \
  forge/ForgeAdoptionOracle.java forge/ForgeMetricsCsv.java forge/ForgeOutcomesCsv.java \
  forge/ForgeWinRateSummary.java forge/HttpAdoptionOracle.java forge/JsonLite.java \
  forge/KleioScanAdoptionOracle.java forge/KoiosAdoptionOracle.java \
  forge/N2NAdoptionMain.java forge/N2NAdoptionOracle.java \
  forge/SentryAdoptionMain.java forge/SentryAdoptionOracle.java \
  pooltool/PoolToolReporter.java; do
  require_file "node-ops-forge/src/main/java/com/zw3rk/bean/node/$moved"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/$moved"
done

require_file node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventV1.java
require_file node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkV1.java
require_file node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkContextV1.java
require_file node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java
require_file node-ops-forge/src/main/resources/META-INF/services/com.zw3rk.bean.observability.tip.TipEventSinkProviderV1
require_file node-ops-forge/src/main/java/com/zw3rk/bean/node/pooltool/PoolToolProviderClasspathSmokeMain.java
require_file scripts/test/lean05-provider-classpath-smoke.sh

for file in \
  node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
  node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java; do
  if grep -nE \
    'bean[.]node[.](pooltool|forkoracle)|bean[.]node[.]forge[.](ForgeAdoption|N2NAdoption|SentryAdoption|.*Csv|.*Summary|.*Oracle)' \
    "$file"; then
    fail "$file imports moved forge/PoolTool code"
  fi
done

if grep -Fq 'project(":node-ops-forge")' node-app/build.gradle.kts; then
  fail "node-app must have no declared dependency on moved Bitgong application code"
fi
if grep -R -nH -E '^import ' node-observability-api/src/main/java \
  | grep -v -E ':import (static )?java[.]'; then
  fail "node-observability-api tip seam is not pure JDK"
fi

grep -Fq ':node-ops-forge:forgeAdoptionAuthoritative' scripts/forge-winrate.sh \
  || fail "forge-winrate alias still targets node-app"
grep -Fq ':node-ops-forge:forgeAdoptionAuthoritative' scripts/regen-forge-pdfs.sh \
  || fail "forge PDF authoritative alias still targets node-app"
grep -Fq ':node-ops-forge:forgeAdoptionSentry' scripts/regen-forge-pdfs.sh \
  || fail "forge PDF sentry alias still targets node-app"
grep -Fq ':node-ops-forge:forgeAdoptionN2n' scripts/regen-forge-pdfs.sh \
  || fail "forge PDF N2N alias still targets node-app"

echo "PASS: LEAN-05 forge/PoolTool split contract"
