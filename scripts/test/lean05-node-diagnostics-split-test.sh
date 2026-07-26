#!/usr/bin/env bash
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

grep -Fq '"node-diagnostics"' settings.gradle.kts \
  || fail "settings omit node-diagnostics"
require_file node-diagnostics/build.gradle.kts

grep -Fq 'implementation(project(":node-diagnostics"))' node-app/build.gradle.kts \
  || fail "node-app does not consume node-diagnostics"
if grep -Fq 'project(":node-app")' node-diagnostics/build.gradle.kts; then
  fail "node-diagnostics must not depend on node-app"
fi

for type in \
  BlockSink CompositeBlockSink ConwayShapedBody PreDecodedBlock EpochSchedule \
  GovernanceTracker LedgerStateTracker PraosNonceCheckpoint; do
  require_file \
    "consensus/src/main/java/com/zw3rk/bean/consensus/runtime/$type.java"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/$type.java"
done

for type in LiveUtxo SnapshotUtxoView SnapshotUtxoLsm UtxoBlockDiff; do
  require_file \
    "consensus/src/main/java/com/zw3rk/bean/consensus/utxo/$type.java"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/localclient/$type.java"
done

require_file \
  consensus/src/main/java/com/zw3rk/bean/consensus/runtime/ImmutableChunk.java
reject_path node-app/src/main/java/com/zw3rk/bean/node/replay/ImmutableChunk.java

for type in \
  UtxoDiagnostics CheckpointDiagnostics EtaDiagnostics Phase2Diagnostics; do
  require_file \
    "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/$type.java"
done

for type in \
  SnapshotBundleLoader SnapshotUtxoStores SnapshotLedgerStateFactory; do
  require_file \
    "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/$type.java"
done

require_file \
  node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/checkpoint/LedgerCheckpoint.java
reject_path \
  node-app/src/main/java/com/zw3rk/bean/node/checkpoint/LedgerCheckpoint.java
require_file \
  node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java
reject_path \
  node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilCertificateChain.java

upward_import=$(
  grep -R -nH -E \
    '^import com[.]zw3rk[.]bean[.]node([.]|;)' \
    consensus/src/main/java node-diagnostics/src/main/java 2>/dev/null || true
)
[[ -z "$upward_import" ]] \
  || fail "retained libraries import node-app implementation types: $upward_import"

expected_diagnostics=$'node-diagnostics\t5\tzw3rk\tnode-diagnostics-library\tretain\t-\t-\t-\t-'
grep -Fqx "$expected_diagnostics" config/architecture/module-layers.tsv \
  || fail "node-diagnostics architecture row is absent or stale"

echo "PASS: LEAN-05 node diagnostics split contract"
