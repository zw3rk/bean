#!/usr/bin/env bash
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
# `make check` deletes stale JUnit XML before it runs, so that "the tests passed" is a statement
# about THIS run. That delete silently did nothing for as long as it existed.
#
# The expression was `find . -name .claude -prune -o -path … -delete`. GNU findutils — which is what
# the `nix develop` shell provides, and therefore what every `make check` actually used — refuses it
# outright:
#
#   find: The -delete action automatically turns on -depth, but -prune does nothing when -depth is
#   in effect.  If you want to carry on anyway, just explicitly use the -depth option.
#
# It exits 1 having deleted NOTHING, and `2>/dev/null || true` swallowed both the message and the
# status. So the evidence gate counted whatever XML happened to be lying around from earlier runs —
# the same class of defect as the recorded incident where `make check` reported SUCCESS having
# executed 13 of 90 tasks. BSD find (a bare macOS shell) accepts the same expression and deletes,
# which is why this never showed up in ad-hoc testing.
#
# This test runs the Makefile's OWN find line — extracted from the Makefile, never a copy — against
# a fixture tree, so it cannot drift from the command that actually runs.
set -uo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
makefile="$root/Makefile"
failures=0

ok() { printf '  ✓ %s\n' "$1"; }
bad() {
  printf '  ✗ %s\n' "$1" >&2
  failures=$((failures + 1))
}

# The `check:` recipe's find, verbatim from the Makefile: the line carrying `-delete` plus any
# backslash continuations, with the leading tab/@ stripped and the trailing `2>/dev/null || true`
# removed so this test can SEE a failure instead of inheriting the suppression that hid it.
extract_find() {
  awk '
    /^check:/ { in_check = 1; next }
    in_check && /^[a-zA-Z0-9_.-]+:/ { in_check = 0 }
    in_check && /find / && !collecting { collecting = 1 }
    collecting {
      line = $0
      sub(/^\t@?#?[ \t]*/, "", line)
      # A trailing backslash is make/shell line continuation: join with a SPACE, so the recipe
      # reaches `eval` as the single command make would run, not as two broken halves.
      if (line ~ /\\$/) { sub(/\\$/, "", line); printf "%s ", line; next }
      printf "%s", line
      exit
    }
  ' "$makefile" |
    sed -e 's#2>/dev/null##' -e 's/|| true//'
}

find_expr=$(extract_find)
if [[ -z $find_expr ]]; then
  bad "could not extract the check: recipe's find from $makefile"
  printf 'FAIL: stale-junit-prune\n' >&2
  exit 1
fi
if [[ $find_expr != *-delete* ]]; then
  bad "the extracted line is not the deleting find: $find_expr"
  printf 'FAIL: stale-junit-prune\n' >&2
  exit 1
fi

fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT

mkdir -p \
  "$fixture/mod/build/test-results/test" \
  "$fixture/mod/build/test-results/propertyTest" \
  "$fixture/mod/build/test-results/integrationTest" \
  "$fixture/.claude/worktree/mod/build/test-results/test"
touch \
  "$fixture/mod/build/test-results/test/TEST-Unit.xml" \
  "$fixture/mod/build/test-results/propertyTest/TEST-Property.xml" \
  "$fixture/mod/build/test-results/integrationTest/TEST-Integration.xml" \
  "$fixture/.claude/worktree/mod/build/test-results/test/TEST-OtherAgent.xml"

stderr_file="$fixture/.find-stderr"
(cd "$fixture" && eval "$find_expr") 2>"$stderr_file"
status=$?

# (−) the failure that hid for as long as this line existed: GNU find refuses -prune with -delete,
# deletes nothing, and exits non-zero. Assert on BOTH, because the suppression hid each of them.
if ((status != 0)); then
  bad "the find must succeed; it exited $status: $(tr -d '\n' <"$stderr_file")"
else
  ok "the prune expression is accepted by this find (exit 0)"
fi
if [[ -s $stderr_file ]]; then
  bad "the find must not warn: $(tr -d '\n' <"$stderr_file")"
else
  ok "it produces no diagnostic"
fi

# (+) stale evidence from a previous run is actually gone — the whole point of the line.
for stale in \
  "mod/build/test-results/test/TEST-Unit.xml" \
  "mod/build/test-results/propertyTest/TEST-Property.xml" \
  "mod/build/test-results/integrationTest/TEST-Integration.xml"; do
  if [[ -e "$fixture/$stale" ]]; then
    bad "stale evidence survived the prune: $stale"
  else
    ok "stale $stale is deleted"
  fi
done

# (−) the over-deletion direction: another agent's worktree evidence is NOT this run's to destroy
# (BEAN-ADR-20260817-24). The pruning form claimed to protect it and did not; assert the protection
# rather than the intent.
if [[ -e "$fixture/.claude/worktree/mod/build/test-results/test/TEST-OtherAgent.xml" ]]; then
  ok ".claude worktree evidence is preserved"
else
  bad ".claude worktree evidence was deleted — that is someone else's proof"
fi

if ((failures > 0)); then
  printf 'FAIL: stale-junit-prune (%d)\n' "$failures" >&2
  exit 1
fi
printf 'PASS: make check prunes stale JUnit XML and spares .claude worktrees\n'
