#!/usr/bin/env bash
# LEAN-05 / R11c: Bitgongjakso owns the complete node operator tool surface.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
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

require_file node-ops-tools/build.gradle.kts
grep -Fq '"node-ops-tools"' settings.gradle.kts \
  || fail "settings omit node-ops-tools"
grep -Fqx \
  $'node-ops-tools\t6\tbitgongjakso\tnode-operations-application\tmove\t-\t-\t-\t-' \
  config/architecture/module-layers.tsv \
  || fail "node-ops-tools architecture row is absent or stale"
grep -Fq \
  'applicationDefaultJvmArgs = listOf("-Xmx2g", "--enable-native-access=ALL-UNNAMED")' \
  node-ops-tools/build.gradle.kts \
  || fail "installed node-ops-tools distribution must retain the historical 2 GiB heap ceiling"

if grep -Eq \
  '(implementation|api|compileOnly|runtimeOnly|testImplementation|testFixtures)[^(]*[(]project[(]":(node-app|testkit)"[)]' \
  node-ops-tools/build.gradle.kts; then
  fail "node-ops-tools must not depend on node-app or the retained zw3rk testkit"
fi

moved_main=(
  FollowStallProbeMain.java
  LedgerCheckpointRealDbSoak.java
  UtxoHealthMain.java
  leios/BlockCaptureMain.java
  leios/LeiosKeyGenMain.java
  leios/VoteMissReport.java
  localclient/StakingQueryCaptureMain.java
  replay/EtaRefoldMain.java
  replay/EtaScheduleProbeMain.java
  replay/GenesisRatifyCompareMain.java
  replay/PParamsCompare.java
  replay/V2CtxRcaMain.java
  sync/GenesisSyncProbe.java
  sync/PeerDiscoveryMain.java
  replay/EtaContinueMain.java
)
for path in "${moved_main[@]}"; do
  require_file "node-ops-tools/src/main/java/com/zw3rk/bean/node/$path"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/$path"
done

for path in \
  leios/VoteMissReportTest.java \
  replay/PParamsCompareTest.java; do
  require_file "node-ops-tools/src/test/java/com/zw3rk/bean/node/$path"
  reject_path "node-app/src/test/java/com/zw3rk/bean/node/$path"
done

require_file \
  node-ops-tools/src/integrationTest/java/com/zw3rk/bean/node/Regression_157_realdb_verify_soak.java
reject_path \
  node-app/src/integrationTest/java/com/zw3rk/bean/node/Regression_157_realdb_verify_soak.java

for task in \
  utxoHealth followStallProbe captureStakingQueries blockCapture leiosKeyGen \
  voteMisses etaScheduleProbe etaContinue genesisRatifyCompare discoverPeers \
  ledgerCheckpointRealDbSoak etaRefold v2CtxRca genesisSyncProbe; do
  grep -Fq "tasks.register<JavaExec>(\"$task\")" node-ops-tools/build.gradle.kts \
    || fail "node-ops-tools lacks preserved task $task"
  if grep -Fq "tasks.register<JavaExec>(\"$task\")" node-app/build.gradle.kts; then
    fail "node-app still owns moved task $task"
  fi
done

for route in \
  ':node-ops-tools:utxoHealth' \
  ':node-ops-tools:genesisRatifyCompare' \
  ':node-ops-tools:leiosKeyGen' \
  ':node-ops-tools:captureStakingQueries'; do
  grep -Fq "$route" Makefile || fail "Makefile lacks moved route $route"
done

dispatcher=node-ops-tools/src/main/java/com/zw3rk/bean/node/tools/NodeOpsToolsMain.java
require_file "$dispatcher"
grep -Fq 'mainClass.set("com.zw3rk.bean.node.tools.NodeOpsToolsMain")' \
  node-ops-tools/build.gradle.kts \
  || fail "node-ops-tools installed distribution has the wrong main"
dispatcher_commands=(
  follow-stall utxo-health block-capture leios-keygen vote-misses \
  staking-capture eta-schedule genesis-ratify-compare discover-peers eta-continue \
  checkpoint-soak eta-refold v2ctx-rca genesis-sync-probe
)
actual_command_count=$(
  sed -n 's/^[[:space:]]*commands\.put("\([^"]*\)",.*$/\1/p' "$dispatcher" | wc -l | tr -d ' '
)
if [[ "$actual_command_count" -ne "${#dispatcher_commands[@]}" ]]; then
  fail "dispatcher command cardinality is $actual_command_count, expected ${#dispatcher_commands[@]}"
fi
for command in "${dispatcher_commands[@]}"; do
  grep -Fq "commands.put(\"$command\"," "$dispatcher" \
    || fail "dispatcher omits moved command $command"
done

for forbidden in \
  'com.zw3rk.bean.node.genesis' \
  'com.zw3rk.bean.diagnostics.internal' \
  'com.zw3rk.bean.diagnostics.checkpoint' \
  'com.zw3rk.bean.consensus.runtime' \
  'com.zw3rk.bean.storage' \
  'com.zw3rk.bean.ledger.conway.Nonce' \
  'com.zw3rk.bean.ledger.conway.PraosNonces'; do
  if grep -R -nH -F "$forbidden" node-ops-tools/src/main/java 2>/dev/null; then
    fail "node-ops-tools imports forbidden implementation surface $forbidden"
  fi
done

grep -Fq 'BoundedJson.parse' \
  node-ops-tools/src/main/java/com/zw3rk/bean/node/replay/GenesisRatifyCompareMain.java \
  || fail "genesis compare does not use Bitgong-owned BoundedJson"

if grep -Fq 'node-ops-tools/src/main' \
  node-diffusion/src/test/java/com/zw3rk/bean/node/n2n/N2nSplitBoundaryTest.java; then
  fail "retained node-diffusion tests must not inspect Bitgong-owned node-ops-tools sources"
fi
require_file \
  node-ops-tools/src/test/java/com/zw3rk/bean/node/tools/NodeOpsSplitBoundaryTest.java

for stale_task in \
  ':node-app:captureStakingQueries' \
  ':node-app:voteMisses'; do
  if grep -Fq "$stale_task" USAGE.md lode/runbooks/staking-crosscheck.md; then
    fail "live documentation retains deleted task $stale_task"
  fi
done
if grep -Fq ':node-app:followStallProbe' \
  lode/research/consensus/follow-stall-all-peers-wedge.md; then
  fail "active follow-stall RCA retains the deleted node-app task"
fi
if grep -Fq ':node-app:blockCapture' \
  lode/research/dijkstra/nonsegregated-bodyhash.md; then
  fail "active Dijkstra capture procedure retains the deleted node-app task"
fi
grep -Fq 'caller working directory' USAGE.md \
  || fail "USAGE omits installed relative-path semantics"
grep -Fq 'rootProject.projectDir' USAGE.md \
  || fail "USAGE omits preserved Gradle alias working-directory semantics"

echo "PASS: LEAN-05 R11c final node-ops-tools split contract"
