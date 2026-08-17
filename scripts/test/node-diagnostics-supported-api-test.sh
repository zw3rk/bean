#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER="$ROOT/scripts/check-node-diagnostics-supported-api.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-diagnostics-api-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

fresh_fixture() {
  local name=$1
  local fixture="$TMP/$name"
  mkdir -p \
    "$fixture/config/architecture" \
    "$fixture/node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics" \
    "$fixture/architecture-tests"
  cp "$ROOT/config/architecture/node-diagnostics-supported-api.txt" \
    "$fixture/config/architecture/"
  cp -R "$ROOT/node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/." \
    "$fixture/node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/"
  cp -R "$ROOT/architecture-tests/external-consumer-node-diagnostics" \
    "$fixture/architecture-tests/"
  printf '%s\n' "$fixture"
}

expect_failure() {
  local label=$1
  local fixture=$2
  local expected=$3
  local output
  if output=$("$CHECKER" "$fixture" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected' in output: $output"
}

[[ -x "$CHECKER" ]] || fail "missing executable checker: $CHECKER"
"$CHECKER" "$ROOT" >/dev/null
expected_symbol_closure='com.zw3rk.bean.diagnostics.BlockDiagnostics
com.zw3rk.bean.diagnostics.CheckpointDiagnostics
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.ByteDiff
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.FoldCompleted
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.ImmutableFrontier
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakEvent
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakObserver
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakRequest
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakResult
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakStatus
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SettledWriter
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.Snapshot
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SnapshotLoaded
com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SoakConfiguration
com.zw3rk.bean.diagnostics.EtaDiagnostics
com.zw3rk.bean.diagnostics.EtaDiagnostics.Checkpoint
com.zw3rk.bean.diagnostics.EtaDiagnostics.HeaderContribution
com.zw3rk.bean.diagnostics.EtaDiagnostics.ImmutableTip
com.zw3rk.bean.diagnostics.EtaDiagnostics.NonceState
com.zw3rk.bean.diagnostics.EtaDiagnostics.PeerHeaderSink
com.zw3rk.bean.diagnostics.EtaDiagnostics.PeerHeaderStream
com.zw3rk.bean.diagnostics.EtaDiagnostics.RefoldObserver
com.zw3rk.bean.diagnostics.EtaDiagnostics.RefoldRequest
com.zw3rk.bean.diagnostics.EtaDiagnostics.RefoldResult
com.zw3rk.bean.diagnostics.EtaDiagnostics.Transition
com.zw3rk.bean.diagnostics.EtaDiagnostics.TransitionSource
com.zw3rk.bean.diagnostics.Phase2Diagnostics
com.zw3rk.bean.diagnostics.Phase2Diagnostics.CaptureReport
com.zw3rk.bean.diagnostics.Phase2Diagnostics.CaptureRequest
com.zw3rk.bean.diagnostics.Phase2Diagnostics.CostVector
com.zw3rk.bean.diagnostics.Phase2Diagnostics.DataArguments
com.zw3rk.bean.diagnostics.Phase2Diagnostics.ExactCostModels
com.zw3rk.bean.diagnostics.Phase2Diagnostics.Language
com.zw3rk.bean.diagnostics.Phase2Diagnostics.NamedArtifact
com.zw3rk.bean.diagnostics.Phase2Diagnostics.RcaArtifacts
com.zw3rk.bean.diagnostics.Phase2Diagnostics.RcaReport
com.zw3rk.bean.diagnostics.Phase2Diagnostics.RcaRequest
com.zw3rk.bean.diagnostics.Phase2Diagnostics.Semantics
com.zw3rk.bean.diagnostics.Phase2Diagnostics.TransactionArtifact
com.zw3rk.bean.diagnostics.UtxoDiagnostics
com.zw3rk.bean.diagnostics.UtxoDiagnostics.Verdict'
actual_symbol_closure=$("$CHECKER" --emit-symbol-closure "$ROOT")
[[ "$actual_symbol_closure" == "$expected_symbol_closure" ]] \
  || fail "supported symbol closure differs from the facade public nested-type closure"

unsupported_import=$(fresh_fixture unsupported-import)
consumer=$(
  find "$unsupported_import/architecture-tests/external-consumer-node-diagnostics/src/main/java" \
    -type f -name '*.java' -print -quit
)
sed -i.bak \
  's/import com.zw3rk.bean.diagnostics.UtxoDiagnostics;/import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;/' \
  "$consumer"
rm "$consumer.bak"
expect_failure "unsupported package import" "$unsupported_import" \
  "external consumer imports a type outside the supported API allowlist"

extra_dependency=$(fresh_fixture extra-dependency)
# shellcheck disable=SC2016
sed -i.bak \
  '/implementation("$cutGroup:node-diagnostics:$cutVersion")/a\
    implementation("$cutGroup:consensus:$cutVersion")' \
  "$extra_dependency/architecture-tests/external-consumer-node-diagnostics/build.gradle.kts"
rm "$extra_dependency/architecture-tests/external-consumer-node-diagnostics/build.gradle.kts.bak"
expect_failure "extra direct dependency" "$extra_dependency" \
  "external consumer must declare exactly one direct dependency"

internal_allowlist=$(fresh_fixture internal-allowlist)
printf '%s\n' \
  'com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader' \
  >>"$internal_allowlist/config/architecture/node-diagnostics-supported-api.txt"
expect_failure "internal allowlist entry" "$internal_allowlist" \
  "allowlist may contain only direct diagnostics facade types"

# A fully-qualified reach into a subpackage leaves the import list untouched, so the import-equality
# assertion above cannot see it. The subpackage guard must, and it must do so for a package added after
# the guard was written — enumerating (checkpoint|internal|mithril) would have let json, phase2, and
# snapshot through unremarked.
qualified_subpackage=$(fresh_fixture qualified-subpackage)
consumer=$(
  find "$qualified_subpackage/architecture-tests/external-consumer-node-diagnostics/src/main/java" \
    -type f -name '*.java' -print -quit
)
sed -i.bak \
  's|private NodeDiagnosticsConsumer() {}|private NodeDiagnosticsConsumer() {}\
\
  static final Class<?> REACHED =\
      com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader.class;|' \
  "$consumer"
rm "$consumer.bak"
expect_failure "qualified subpackage reach" "$qualified_subpackage" \
  "external consumer reaches a diagnostics subpackage"

printf 'PASS: node-diagnostics supported API policy fixtures\n'
