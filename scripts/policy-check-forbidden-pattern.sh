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
# Forbidden-pattern gate for `make policy-check` (A-MED-02).
#
# `grep -R -E PATTERN file1 file2 ...` exits 2 — not 1 — the moment ANY listed input is
# missing or unreadable, even when every OTHER input scanned cleanly and even when one of
# them actually contains the forbidden pattern. The recipe this replaced used `@! grep ...`,
# and `!` collapses ANY nonzero exit into "pass" — so a single missing/unreadable input
# silently masked a real forbidden-token match sitting in a file that WAS readable. That is
# the primary publication-authority gate (it is what prints READY_ZW3RK_NODE_ONLY), so it must
# fail closed, not open.
#
# This wrapper keeps grep's three real outcomes distinct instead of collapsing them behind a
# boolean negation:
#   exit 1  no match anywhere              -> PASS  (exit 0)
#   exit 0  pattern matched somewhere      -> FAIL  (exit 1, offending lines printed)
#   exit >1 grep could not do its job      -> FAIL  (exit 1, error printed) — fail CLOSED
#             (missing file, unreadable file, bad regex, ...)
set -uo pipefail
# Deliberately not `set -e`: the whole point of this script is to inspect grep's exact exit
# status rather than let the shell short-circuit on it.

if [ "$#" -lt 2 ]; then
  printf 'usage: %s <extended-regex-pattern> <path>...\n' "$0" >&2
  exit 1
fi

pattern=$1
shift

output=$(grep -R -E -n -- "$pattern" "$@" 2>&1)
status=$?

case "$status" in
  1)
    exit 0
    ;;
  0)
    printf 'FORBIDDEN_PATTERN_MATCH: %s\n' "$pattern" >&2
    printf '%s\n' "$output" >&2
    exit 1
    ;;
  *)
    printf 'POLICY_CHECK_GREP_ERROR (grep exit=%s scanning for: %s)\n' "$status" "$pattern" >&2
    printf '%s\n' "$output" >&2
    exit 1
    ;;
esac
