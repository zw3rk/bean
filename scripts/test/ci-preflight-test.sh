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
# Fixtures for scripts/ci-preflight.sh (BEAN-AR2-28).
#
# The preflight's only job is to turn "this runner cannot run this gate" into a loud, named failure
# instead of either a silent skip or an unrelated error 5 minutes later. So both directions are
# pinned: a satisfied contract must PASS (a preflight that always fails gets deleted, taking the
# diagnosis with it), and every way of not knowing must FAIL.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/ci-preflight.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

manifest() {
  local path="$WORK/$1.txt"
  shift
  : >"$path"
  printf '%s\n' "$@" >>"$path"
  printf '%s' "$path"
}

TAB=$(printf '\t')

# 1) A satisfied contract passes. `sh` is present anywhere this script can run at all.
m=$(manifest satisfied \
  "# comment line, ignored" \
  "" \
  "alpha${TAB}sh${TAB}every runner has a shell")
if out=$(BEAN_CI_RUNNER_MANIFEST="$m" "$GATE" alpha 2>&1); then
  case "$out" in
    *"PASS: ci preflight"*) note_pass "a satisfied contract passes" ;;
    *) note_fail "satisfied contract passed without saying so: $out" ;;
  esac
else
  note_fail "a satisfied contract must pass, else the preflight is a permanent block: $out"
fi

# 2) THE CASE THIS GATE EXISTS FOR: a missing tool fails, names the tool, and gives the reason.
m=$(manifest missing \
  "alpha${TAB}sh${TAB}every runner has a shell" \
  "alpha${TAB}bean-tool-that-does-not-exist${TAB}the scan cannot run without it")
if out=$(BEAN_CI_RUNNER_MANIFEST="$m" "$GATE" alpha 2>&1); then
  note_fail "a missing declared tool must FAIL the job, not pass it: $out"
else
  named=0
  case "$out" in *CI_GATE_UNAVAILABLE*) named=$((named + 1)) ;; esac
  case "$out" in *bean-tool-that-does-not-exist*) named=$((named + 1)) ;; esac
  case "$out" in *"the scan cannot run without it"*) named=$((named + 1)) ;; esac
  if [ "$named" -eq 3 ]; then
    note_pass "a missing tool fails loudly, by name, with its reason"
  else
    note_fail "the failure did not carry the sentinel, the tool and its reason: $out"
  fi
fi

# 3) Fail-closed: a job nobody declared is unreviewed, not requirement-free.
m=$(manifest undeclared "alpha${TAB}sh${TAB}every runner has a shell")
if BEAN_CI_RUNNER_MANIFEST="$m" "$GATE" beta >/dev/null 2>&1; then
  note_fail "an undeclared job must fail, not pass as needing nothing"
else
  note_pass "an undeclared job fails closed"
fi

# 4) Fail-closed: no contract at all cannot read as "this runner is fine".
if BEAN_CI_RUNNER_MANIFEST="$WORK/absent.txt" "$GATE" alpha >/dev/null 2>&1; then
  note_fail "a missing manifest must abort the preflight, not pass it"
else
  note_pass "a missing manifest fails closed"
fi

# 5) Fail-closed: a row missing its reason is a requirement nobody can review, so it is not silently
#    dropped (which would quietly shrink the contract).
m=$(manifest malformed "alpha${TAB}sh")
if BEAN_CI_RUNNER_MANIFEST="$m" "$GATE" alpha >/dev/null 2>&1; then
  note_fail "a malformed row must fail, not be dropped from the contract"
else
  note_pass "a malformed row fails closed"
fi

# 6) The real manifest declares every job the real workflow has. (The tools themselves are checked
#    on the runner, not here — this asserts the rows exist and parse.)
for job in policy tests integration; do
  if awk -F'\t' -v j="$job" '$1 == j { found = 1 } END { exit !found }' \
    "$ROOT/config/architecture/ci-runner-requirements.txt"; then
    note_pass "the real contract declares job \"$job\""
  else
    note_fail "the real contract has no rows for job \"$job\""
  fi
done

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "CI_PREFLIGHT_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: ci preflight fixtures'
