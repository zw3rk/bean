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
# Is every integrationTest source set attached to something that runs it? (BEAN-AR2-30)
#
# The convention plugin registers an `integrationTest` JVM test suite in every project, and
# `tasks.named("check")` depends on `propertyTest` only. So 68 integration sources — including the
# devnet end-to-end harnesses, the strict-decode differentials and the Leios production paths — were
# reachable only by someone typing the Gradle task name. Nothing in `make check`, and nothing in CI,
# ever executed them. That is the same defect BEAN-AR-20260818-10 was raised to fix (a suite nothing
# runs is indistinguishable from a suite that passes), one suite over.
#
# `make integration-check` now runs them and proves it from the JUnit XML. This check keeps that
# wiring honest in both directions:
#
#   1. every project on disk with an integrationTest source set is in the target's declared list —
#      otherwise a NEW module's integration suites would silently be outside the closure again, and
#      the evidence gate would happily count zero of them;
#   2. every declared project still has that source set — so the list cannot rot into naming
#      directories that no longer exist, which would make the target's evidence look broader than
#      it is;
#   3. the Makefile really does have an `integration-check` target that invokes the Gradle task and
#      the evidence gate — the property whose absence was the finding.
#
# Usage: scripts/check-integration-suite-wiring.sh <declared-project>...
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
SRC_ROOT=${BEAN_INTEGRATION_ROOT:-$ROOT}
MAKEFILE=${BEAN_INTEGRATION_MAKEFILE:-$ROOT/Makefile}

fail() {
  printf 'INTEGRATION_WIRING_VIOLATION: %s\n' "$1" >&2
  exit 1
}

if [ "$#" -eq 0 ]; then
  printf 'usage: %s <declared-project>...\n' "$0" >&2
  exit 2
fi

declared=$(printf '%s\n' "$@" | sort -u)

# A nested git checkout — a worktree under `.worktrees/` or `.claude/worktrees/`, or a clone — is a
# separate copy of this repository, not part of the tree. Sweeping it would report every project
# again under a different path (the same mistake the JUnit evidence gate had to fix), and failed
# `make policy-check` whenever such a worktree existed. A nested checkout is recognised by its own
# `.git` (a file for a worktree, a directory for a clone) below the root, whatever it is named; a
# real project never has one. `.claude` is still pruned by name so the walk stays cheap.
found=$(
  cd "$SRC_ROOT" && find . -name .claude -prune -o \
    -path './*/.git' -prune -print -o \
    -type d -path './*/src/integrationTest' -print 2>/dev/null \
    | awk '/\/\.git$/ { nested[++n] = substr($0, 1, length($0) - 4); next }
           { sets[++m] = $0 }
           END {
             for (i = 1; i <= m; i++) {
               inside = 0
               for (j = 1; j <= n; j++) {
                 if (index(sets[i], nested[j]) == 1) { inside = 1; break }
               }
               if (!inside) print sets[i]
             }
           }' \
    | sed -e 's|^\./||' -e 's|/src/integrationTest$||' | sort -u
)

[ -n "$found" ] || fail "no */src/integrationTest source sets found under $SRC_ROOT — \
either the layout changed or the search is wrong, and either way this check proves nothing"

missing=$(comm -13 <(printf '%s\n' "$declared") <(printf '%s\n' "$found") || true)
if [ -n "$missing" ]; then
  printf 'INTEGRATION_WIRING_VIOLATION: integrationTest source set(s) that no target runs:\n' >&2
  printf '  %s\n' $missing >&2
  printf '%s\n' \
    'Add them to INTEGRATION_PROJECTS in the Makefile. A suite nothing executes is' \
    'indistinguishable from a suite that passes (BEAN-AR2-30).' >&2
  exit 1
fi

stale=$(comm -23 <(printf '%s\n' "$declared") <(printf '%s\n' "$found") || true)
if [ -n "$stale" ]; then
  printf 'INTEGRATION_WIRING_VIOLATION: declared project(s) with no integrationTest source set:\n' >&2
  printf '  %s\n' $stale >&2
  printf '%s\n' \
    'The evidence gate would look for results that cannot exist. Prune the list.' >&2
  exit 1
fi

[ -f "$MAKEFILE" ] || fail "missing $MAKEFILE"
grep -q '^integration-check:' "$MAKEFILE" \
  || fail "$MAKEFILE has no integration-check target — the suites are attached to nothing (AR2-30)"
# The evidence-gate invocation names the integrationTest RESULT directory, so a naive
# /integrationTest/ match would see the gate line and call it the task. The two roles are separated
# explicitly: a task line mentions the suite (directly or through INTEGRATION_TASKS) and is not the
# gate call; the gate line is the gate call.
awk '/^integration-check:/ { inside = 1; next }
     /^[A-Za-z0-9_.-]+:/ { inside = 0 }
     inside && /junit-evidence-check\.sh/ { found_gate = 1; next }
     inside && /integrationTest|INTEGRATION_TASKS/ { found_task = 1 }
     END { exit !(found_task && found_gate) }' "$MAKEFILE" \
  || fail "the integration-check recipe must run the integrationTest task AND the JUnit evidence \
gate — without the gate, a run that executed nothing still reports success"

total=$(cd "$SRC_ROOT" && find $declared -path '*/src/integrationTest/*' -name '*IT.java' 2>/dev/null | wc -l | tr -d ' ')
[ "$total" -gt 0 ] || fail "the declared projects hold no *IT.java sources at all"

printf '✓ integrationTest wiring: %s project(s), %s IT source(s), run by `make integration-check`\n' \
  "$(printf '%s\n' "$declared" | wc -l | tr -d ' ')" "$total"
