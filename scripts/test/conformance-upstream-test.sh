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
# Fixtures for scripts/conformance-upstream.sh — the drift arithmetic only, via --drift-only, so
# these run offline and without Gradle.
#
# Case 4 is a REGRESSION. The first draft capped long file lists with `head -n 25`; head closes the
# pipe, the feeding `printf` takes SIGPIPE, and under `set -o pipefail` that 141 killed the script
# mid-report — after the first bucket and before the re-vendor instructions, exit 141, with a
# partial drift report that looked plausible. A drift detector that silently truncates its own
# answer is the failure mode this whole script exists to prevent, so it is pinned here.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/conformance-upstream.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

[ -x "$GATE" ] || { printf 'FAIL: missing gate %s\n' "$GATE" >&2; exit 1; }

failures=0
note_pass() { printf '  ✓ %s\n' "$1"; }
note_fail() { printf '  ✗ %s\n' "$1" >&2; failures=$((failures + 1)); }

# A corpus case is <name>.uplc + <name>.uplc.expected, each in its own directory, as upstream lays
# them out. The body argument makes the program bytes differ so "content differs" can be provoked.
write_case() {
  local root=$1 name=$2 body=${3:-program}
  mkdir -p "$root/term/$name"
  printf '%s\n' "$body" >"$root/term/$name/$name.uplc"
  printf 'expected\n' >"$root/term/$name/$name.uplc.expected"
}

# $DEST is a clone root; the corpus sits at the upstream sparse-checkout path inside it.
upstream_dir() { printf '%s/plutus-conformance/test-cases/uplc/evaluation' "$1"; }

run_drift() {
  local vendored=$1 dest=$2
  shift 2
  BEAN_VENDORED_CORPUS="$vendored" "$GATE" --drift-only --dest="$dest" "$@" 2>&1
}

# -- 1. identical corpora: no drift, and --fail-on-drift still passes.
V="$WORK/v1"; D="$WORK/d1"; U=$(upstream_dir "$D")
write_case "$V" alpha; write_case "$V" beta
write_case "$U" alpha; write_case "$U" beta
out=$(run_drift "$V" "$D" --fail-on-drift) && rc=0 || rc=$?
if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -qxF 'DRIFT added=0 removed=0 changed=0'; then
  note_pass 'identical corpora report no drift and pass --fail-on-drift'
else
  note_fail "identical corpora: rc=$rc, output: $out"
fi

# -- 2. added / removed / content-changed are counted separately.
V="$WORK/v2"; D="$WORK/d2"; U=$(upstream_dir "$D")
write_case "$V" alpha 'old'      # content differs (2 files: only the .uplc body changes)
write_case "$V" gone             # removed upstream (2 files)
write_case "$U" alpha 'new'
write_case "$U" fresh            # added upstream (2 files)
out=$(run_drift "$V" "$D") && rc=0 || rc=$?
if [ "$rc" -eq 0 ] \
  && printf '%s\n' "$out" | grep -qxF 'DRIFT added=2 removed=2 changed=1'; then
  note_pass 'added / removed / changed are counted separately'
else
  note_fail "drift counts wrong: rc=$rc, output: $out"
fi

# -- 3. --fail-on-drift turns a difference into a non-zero exit; without it the report is advisory.
out=$(run_drift "$V" "$D" --fail-on-drift) && rc=0 || rc=$?
if [ "$rc" -eq 1 ]; then
  note_pass '--fail-on-drift exits non-zero on a drifted corpus'
else
  note_fail "--fail-on-drift returned $rc on a drifted corpus"
fi

# -- 4. REGRESSION: a bucket longer than the list cap must truncate the LIST, not the REPORT.
V="$WORK/v4"; D="$WORK/d4"; U=$(upstream_dir "$D")
write_case "$V" keeper
write_case "$U" keeper
i=0
while [ "$i" -lt 40 ]; do write_case "$U" "extra$i"; i=$((i + 1)); done
out=$(run_drift "$V" "$D") && rc=0 || rc=$?
if [ "$rc" -eq 0 ] \
  && printf '%s\n' "$out" | grep -qF '… and ' \
  && printf '%s\n' "$out" | grep -qF 'To re-vendor:'; then
  note_pass 'an over-cap bucket truncates the list but still prints the whole report (no SIGPIPE)'
else
  note_fail "over-cap bucket truncated the report: rc=$rc, output: $out"
fi

# -- 5. a missing upstream corpus fails loudly and by name, rather than reporting "no drift".
out=$(run_drift "$WORK/v1" "$WORK/absent") && rc=0 || rc=$?
if [ "$rc" -eq 1 ] && printf '%s\n' "$out" | grep -qF 'CONFORMANCE_UPSTREAM_UNAVAILABLE'; then
  note_pass 'a missing upstream corpus is a named failure, not a silent "no drift"'
else
  note_fail "missing upstream corpus: rc=$rc, output: $out"
fi

# -- 6. a missing VENDORED corpus is likewise a named failure.
out=$(run_drift "$WORK/no-such-vendored" "$WORK/d1") && rc=0 || rc=$?
if [ "$rc" -eq 1 ] && printf '%s\n' "$out" | grep -qF 'vendored corpus missing'; then
  note_pass 'a missing vendored corpus is a named failure'
else
  note_fail "missing vendored corpus: rc=$rc, output: $out"
fi

if [ "$failures" -ne 0 ]; then
  printf 'FAIL: conformance-upstream fixtures (%s)\n' "$failures" >&2
  exit 1
fi
printf 'PASS: conformance-upstream fixtures\n'
