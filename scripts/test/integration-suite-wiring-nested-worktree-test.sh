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
# Fixtures for scripts/check-integration-suite-wiring.sh: nested git checkouts are not the tree.
#
# A git worktree (or clone) placed inside the repository — `.worktrees/<name>/`, or an agent's
# `.claude/worktrees/<name>/` — is a separate checkout with its own copy of every project. The gate
# used to walk into `.worktrees/` and report each copied project as an integrationTest source set
# that no target runs, so `make policy-check` failed whenever such a worktree existed. A nested
# checkout is recognised by its own `.git` (a file for a worktree, a directory for a clone), at any
# depth and under any name. Real projects never carry one, so the check on them is unchanged.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-integration-suite-wiring.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

add_project() {
  mkdir -p "$1/src/integrationTest/java"
  printf 'final class SomethingIT {}\n' >"$1/src/integrationTest/java/SomethingIT.java"
}

# A worktree's .git is a one-line pointer file.
worktree_marker() {
  printf 'gitdir: %s\n' "$WORK/elsewhere" >"$1/.git"
}

cat >"$WORK/ok.mk" <<'MK'
integration-check:
	gradle :alpha:integrationTest --rerun-tasks
	scripts/test/junit-evidence-check.sh alpha/build/test-results/integrationTest
MK

run() {
  BEAN_INTEGRATION_ROOT="$1" BEAN_INTEGRATION_MAKEFILE="$WORK/ok.mk" "$GATE" alpha 2>&1
}

# The tree itself is a checkout: its own top-level .git must not hide it.
tree="$WORK/tree"
mkdir -p "$tree"
worktree_marker "$tree"
add_project "$tree/alpha"

# 1) A git worktree under .worktrees/ (a .git FILE), holding a copy of alpha plus a project the
#    real tree does not have. Neither may be reported.
mkdir -p "$tree/.worktrees/lcert"
worktree_marker "$tree/.worktrees/lcert"
add_project "$tree/.worktrees/lcert/alpha"
add_project "$tree/.worktrees/lcert/zeta"
if out=$(run "$tree"); then
  note_pass "a nested git worktree is not part of the tree ($out)"
else
  note_fail "a nested git worktree must be ignored: $out"
fi

# 2) A nested clone (a .git DIRECTORY) under an arbitrary name is ignored the same way.
mkdir -p "$tree/scratch/clone/.git"
add_project "$tree/scratch/clone/omega"
if out=$(run "$tree"); then
  note_pass "a nested git clone is not part of the tree"
else
  note_fail "a nested git clone must be ignored: $out"
fi

# 3) The check on real tree content is not weakened: an unattached project that is NOT inside a
#    nested checkout — even one sitting right next to it under .worktrees/ — is still rejected,
#    and the nested checkouts are still not reported alongside it.
add_project "$tree/beta"
add_project "$tree/.worktrees/stray"
if out=$(run "$tree"); then
  note_fail "an unattached project in the tree itself must still be rejected: $out"
else
  case "$out" in
    *zeta* | *omega* | *lcert/alpha*)
      note_fail "rejected, but it also reported a nested checkout: $out"
      ;;
    *"no target runs"*beta*stray* | *"no target runs"*stray*beta*)
      note_pass "an unattached project outside any nested checkout is still rejected"
      ;;
    *) note_fail "rejected, but not for the unattached projects: $out" ;;
  esac
fi

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "INTEGRATION_WIRING_NESTED_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: integrationTest wiring ignores nested git checkouts'
