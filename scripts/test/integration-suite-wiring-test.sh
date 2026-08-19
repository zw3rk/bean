#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Fixtures for scripts/check-integration-suite-wiring.sh (BEAN-AR2-30).
#
# Case 2 is the finding itself, reproduced: a project whose integrationTest sources exist and that
# no target names. It must be rejected — that is the whole point, and it is how the repository
# arrived at 68 integration sources nothing executed.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-integration-suite-wiring.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

# A synthetic tree: each named project gets one integrationTest source.
make_tree() {
  local dir="$WORK/$1"
  shift
  rm -rf "$dir"
  for p in "$@"; do
    mkdir -p "$dir/$p/src/integrationTest/java"
    printf 'final class SomethingIT {}\n' >"$dir/$p/src/integrationTest/java/SomethingIT.java"
  done
  printf '%s' "$dir"
}

good_makefile() {
  local path="$WORK/$1.mk"
  cat >"$path" <<'MK'
check:
	gradle check

integration-check:
	gradle :alpha:integrationTest --rerun-tasks
	scripts/test/junit-evidence-check.sh alpha/build/test-results/integrationTest

other:
	true
MK
  printf '%s' "$path"
}

run() {
  local tree=$1 mk=$2
  shift 2
  BEAN_INTEGRATION_ROOT="$tree" BEAN_INTEGRATION_MAKEFILE="$mk" "$GATE" "$@" 2>&1
}

# 1) Declared list matches the tree, and the target runs both the task and the evidence gate.
tree=$(make_tree matching alpha beta)
mk=$(good_makefile ok)
if out=$(run "$tree" "$mk" alpha beta); then
  note_pass "a matching declaration passes ($out)"
else
  note_fail "a matching declaration must pass: $out"
fi

# 2) THE FINDING: an integrationTest source set that no target names.
if out=$(run "$tree" "$mk" alpha); then
  note_fail "an unattached integrationTest source set must be REJECTED: $out"
else
  case "$out" in
    *"no target runs"*beta*) note_pass "an unattached integrationTest source set is rejected" ;;
    *) note_fail "rejected, but not for the unattached source set: $out" ;;
  esac
fi

# 3) The other drift direction: a declared project that has no such source set. The evidence gate
#    would then look for results that cannot exist, and count zero of them as the closure.
if out=$(run "$tree" "$mk" alpha beta gamma); then
  note_fail "a declared project with no integrationTest source set must be rejected: $out"
else
  case "$out" in
    *gamma*) note_pass "a stale declaration is rejected" ;;
    *) note_fail "rejected, but not for the stale declaration: $out" ;;
  esac
fi

# 4) No integration-check target at all — the state the finding describes.
cat >"$WORK/no-target.mk" <<'MK'
check:
	gradle check
MK
if run "$tree" "$WORK/no-target.mk" alpha beta >/dev/null 2>&1; then
  note_fail "a Makefile with no integration-check target must be rejected"
else
  note_pass "a Makefile with no integration-check target is rejected"
fi

# 5) A target that runs the suites but never proves it. `check` reported SUCCESS having executed 13
#    of 90 tasks once already in this repository; running the task is not evidence that it ran.
cat >"$WORK/no-gate.mk" <<'MK'
integration-check:
	gradle :alpha:integrationTest --rerun-tasks
MK
if run "$tree" "$WORK/no-gate.mk" alpha beta >/dev/null 2>&1; then
  note_fail "an integration-check with no JUnit evidence gate must be rejected"
else
  note_pass "an integration-check with no evidence gate is rejected"
fi

# 6) A target that runs the gate but never the task — the mirror image, and it would pass on
#    whatever XML happened to be on disk.
cat >"$WORK/no-task.mk" <<'MK'
integration-check:
	scripts/test/junit-evidence-check.sh alpha/build/test-results/integrationTest
MK
if run "$tree" "$WORK/no-task.mk" alpha beta >/dev/null 2>&1; then
  note_fail "an integration-check that never runs the task must be rejected"
else
  note_pass "an integration-check that never runs the task is rejected"
fi

# 7) The REAL tree and the REAL Makefile agree.
if out=$("$GATE" ledger-conway network-protocols node-app 2>&1); then
  note_pass "the committed tree and Makefile agree ($out)"
else
  note_fail "the committed tree and Makefile disagree: $out"
fi

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "INTEGRATION_WIRING_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: integrationTest wiring fixtures'
