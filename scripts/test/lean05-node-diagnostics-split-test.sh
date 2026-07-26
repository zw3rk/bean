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
if grep -Fq 'project(":bean-commons")' node-diagnostics/build.gradle.kts; then
  fail "zw3rk node-diagnostics must not depend on Bitgong-owned bean-commons"
fi
grep -Fq -- '--enable-native-access=ALL-UNNAMED' node-diagnostics/build.gradle.kts \
  || fail "node-diagnostics tests do not grant native access for Mithril BLS verification"
for project in consensus node-diagnostics; do
  if grep -Eq \
    '^[[:space:]]*(api|implementation|compileOnly|runtimeOnly)[[:space:]]*[(][[:space:]]*project[(]":testkit"[)]' \
    "$project/build.gradle.kts"; then
    fail "$project production must not depend on testkit"
  fi
done

for type in \
  BlockSink CompositeBlockSink ConwayShapedBody PreDecodedBlock EpochSchedule \
  GovernanceTracker LedgerStateTracker; do
  require_file \
    "consensus/src/main/java/com/zw3rk/bean/consensus/runtime/$type.java"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/$type.java"
done
require_file \
  consensus/src/main/java/com/zw3rk/bean/consensus/praos/PraosNonceCheckpoint.java
reject_path node-app/src/main/java/com/zw3rk/bean/node/PraosNonceCheckpoint.java
reject_path \
  consensus/src/main/java/com/zw3rk/bean/consensus/runtime/PraosNonceCheckpoint.java

for type in LiveUtxo SnapshotUtxoView SnapshotUtxoLsm UtxoBlockDiff; do
  require_file \
    "consensus/src/main/java/com/zw3rk/bean/consensus/utxo/$type.java"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/localclient/$type.java"
done

require_file \
  consensus/src/main/java/com/zw3rk/bean/consensus/runtime/ImmutableChunk.java
reject_path node-app/src/main/java/com/zw3rk/bean/node/replay/ImmutableChunk.java

for type in \
  BlockDiagnostics UtxoDiagnostics CheckpointDiagnostics EtaDiagnostics Phase2Diagnostics; do
  require_file \
    "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/$type.java"
done
bash scripts/check-node-diagnostics-supported-api.sh >/dev/null

for type in \
  SnapshotBundleLoader SnapshotUtxoStores SnapshotLedgerStateFactory; do
  require_file \
    "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/$type.java"
done

require_file \
  node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/checkpoint/LedgerCheckpoint.java
reject_path \
  node-app/src/main/java/com/zw3rk/bean/node/checkpoint/LedgerCheckpoint.java
for type in AlonzoGenesisCostModels AuthoritativeCostModels EpochCostModelTable; do
  require_file \
    "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/phase2/$type.java"
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/replay/$type.java"
done
require_file \
  node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/json/DiagnosticsJson.java
reject_path node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilJson.java
for resource in \
  preprod-epoch-cost-models.json preview-epoch-cost-models.json \
  genesis/preprod-alonzo-genesis.json genesis/preprod-conway-genesis.json \
  genesis/preview-alonzo-genesis.json genesis/preview-conway-genesis.json; do
  require_file "node-diagnostics/src/main/resources/cost-model/$resource"
  reject_path "node-app/src/main/resources/cost-model/$resource"
done

require_file \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayProtocolParams.java
reject_path \
  node-app/src/main/java/com/zw3rk/bean/node/localclient/ConwayDefaults.java
grep -Fq 'public byte[] encodeCbor()' \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CostModels.java \
  || fail "CostModels does not own canonical cost-model CBOR encoding"
for type in \
  MithrilBlsVerifier MithrilCertificate MithrilCertificateChain MithrilLottery \
  MithrilMerkle MithrilStmVerifier ProtocolMessage; do
  require_file \
    "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/$type.java"
done
for type in \
  MithrilCertificate MithrilCertificateChain MithrilStmVerifier ProtocolMessage; do
  reject_path "node-app/src/main/java/com/zw3rk/bean/node/mithril/$type.java"
done

upward_import=$(
  grep -R -nH -E \
    '^import com[.]zw3rk[.]bean[.]node([.]|;)' \
    consensus/src/main/java node-diagnostics/src/main/java 2>/dev/null || true
)
[[ -z "$upward_import" ]] \
  || fail "retained libraries import node-app implementation types: $upward_import"
if grep -R -nH -E \
  '^import com[.]zw3rk[.]bean[.](commons|wallet)([.]|;)' \
  node-diagnostics/src/main/java 2>/dev/null; then
  fail "zw3rk node-diagnostics imports a Bitgong-owned package"
fi

expected_diagnostics=$'node-diagnostics\t5\tzw3rk\tnode-diagnostics-library\tretain\t-\t-\t-\t-'
grep -Fqx "$expected_diagnostics" config/architecture/module-layers.tsv \
  || fail "node-diagnostics architecture row is absent or stale"

echo "PASS: LEAN-05 node diagnostics split contract"
