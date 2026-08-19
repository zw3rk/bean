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
# Fixtures for scripts/check-ci-runner-contract.sh (BEAN-AR2-27 / BEAN-AR2-28).
#
# Case 1 is the workflow EXACTLY as it stood at 43fa6139d, trimmed to the shape the checker reads:
# `workflow_dispatch` + `pull_request`, no push trigger, no preflight on the policy job. It must be
# rejected. That is the regression: the two defects the review found are now failing inputs, so the
# workflow cannot silently return to them.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-ci-runner-contract.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

TAB=$(printf '\t')

# A manifest declaring exactly the jobs named, one tool each.
write_manifest() {
  local path="$WORK/$1.txt"
  shift
  : >"$path"
  for job in "$@"; do
    printf '%s%ssh%severy runner has a shell\n' "$job" "$TAB" "$TAB" >>"$path"
  done
  printf '%s' "$path"
}

# --- 1) The pre-fix workflow: PR-only triggers, no preflight. Both defects, one input. ---------
cat >"$WORK/prefix.yml" <<'YAML'
name: retained-node-static-policy
on:
  workflow_dispatch:
  pull_request:
permissions:
  contents: read
jobs:
  policy:
    runs-on: ubuntu-latest
    steps:
      - name: Check retained node policy
        run: make policy-check
YAML
if out=$("$GATE" "$WORK/prefix.yml" "$(write_manifest m1 policy)" 2>&1); then
  note_fail "the pre-fix workflow (no push trigger, no preflight) must be REJECTED: $out"
else
  case "$out" in
    *"no push trigger"*) note_pass "a workflow with no push trigger is rejected (AR2-27)" ;;
    *) note_fail "rejected, but not for the missing push trigger: $out" ;;
  esac
fi

# --- 2) A push trigger that names some other branch does not cover master. ---------------------
cat >"$WORK/otherbranch.yml" <<'YAML'
on:
  pull_request:
  push:
    branches: [release]
jobs:
  policy:
    steps:
      - run: scripts/ci-preflight.sh policy
YAML
if "$GATE" "$WORK/otherbranch.yml" "$(write_manifest m2 policy)" >/dev/null 2>&1; then
  note_fail "a push trigger that never names master must be rejected"
else
  note_pass "a push trigger that never names master is rejected"
fi

# --- 3) The multi-line branch list form is accepted (the checker must not pin one YAML style). --
cat >"$WORK/multiline.yml" <<'YAML'
on:
  pull_request:
  push:
    branches:
      - master
jobs:
  policy:
    steps:
      - run: scripts/ci-preflight.sh policy
YAML
if "$GATE" "$WORK/multiline.yml" "$(write_manifest m3 policy)" >/dev/null 2>&1; then
  note_pass "the multi-line branches form is accepted"
else
  note_fail "the multi-line branches form must be accepted"
fi

# --- 4) A job with no preflight is rejected (AR2-28). ------------------------------------------
cat >"$WORK/nopreflight.yml" <<'YAML'
on:
  pull_request:
  push:
    branches: [master]
jobs:
  policy:
    steps:
      - run: scripts/ci-preflight.sh policy
  tests:
    steps:
      - run: make check
YAML
if out=$("$GATE" "$WORK/nopreflight.yml" "$(write_manifest m4 policy tests)" 2>&1); then
  note_fail "a job with no preflight must be rejected: $out"
else
  case "$out" in
    *'"tests" never runs'*) note_pass "a job with no preflight is rejected (AR2-28)" ;;
    *) note_fail "rejected, but not for the missing preflight: $out" ;;
  esac
fi

# --- 5) Preflighting under ANOTHER job's name checks the wrong requirements. --------------------
cat >"$WORK/wrongname.yml" <<'YAML'
on:
  pull_request:
  push:
    branches: [master]
jobs:
  policy:
    steps:
      - run: scripts/ci-preflight.sh policy
  tests:
    steps:
      - run: scripts/ci-preflight.sh policy
YAML
if "$GATE" "$WORK/wrongname.yml" "$(write_manifest m5 policy tests)" >/dev/null 2>&1; then
  note_fail "a job preflighting under another job's name must be rejected"
else
  note_pass "a job preflighting under another job's name is rejected"
fi

# --- 6) Both drift directions between workflow and contract. -----------------------------------
cat >"$WORK/twojobs.yml" <<'YAML'
on:
  pull_request:
  push:
    branches: [master]
jobs:
  policy:
    steps:
      - run: scripts/ci-preflight.sh policy
  tests:
    steps:
      - run: scripts/ci-preflight.sh tests
YAML
if "$GATE" "$WORK/twojobs.yml" "$(write_manifest m6 policy)" >/dev/null 2>&1; then
  note_fail "a job absent from the contract must be rejected"
else
  note_pass "a job absent from the contract is rejected"
fi
if "$GATE" "$WORK/twojobs.yml" "$(write_manifest m7 policy tests ghost)" >/dev/null 2>&1; then
  note_fail "a contract row for a job the workflow no longer has must be rejected"
else
  note_pass "a stale contract row is rejected"
fi

# --- 7) A malformed contract row is not silently dropped. --------------------------------------
printf 'policy%ssh\n' "$TAB" >"$WORK/m8.txt"
if "$GATE" "$WORK/twojobs.yml" "$WORK/m8.txt" >/dev/null 2>&1; then
  note_fail "a malformed contract row must be rejected, not dropped"
else
  note_pass "a malformed contract row is rejected"
fi

# --- 8) The REAL workflow and the REAL contract agree. A gate that only ever fails gets removed.
if out=$("$GATE" 2>&1); then
  note_pass "the committed workflow and contract agree ($out)"
else
  note_fail "the committed workflow and contract disagree: $out"
fi

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "CI_RUNNER_CONTRACT_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: CI runner contract fixtures'
