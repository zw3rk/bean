#!/usr/bin/env bash
# Fixtures for scripts/policy-check-forbidden-pattern.sh (A-MED-02): make policy-check's
# forbidden-pattern gate must fail CLOSED, never open, when it can't read one of its inputs.
#
# The bug this replaces: `@! grep -R -E PATTERN file1 ... fileN` — a missing/unreadable
# listed file makes grep exit 2, and `!` flips ANY nonzero exit into "pass", masking a real
# forbidden-token match sitting in one of the OTHER, readable files. This is the primary
# publication-authority gate (it's what prints READY_ZW3RK_NODE_ONLY), so the fail-open case
# below is the one that matters most: a missing file *and* a present match must still FAIL.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECK="$ROOT/scripts/policy-check-forbidden-pattern.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-policy-forbidden-pattern.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
fails=0

note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

[ -x "$CHECK" ] || { printf 'FAIL: missing or non-executable %s\n' "$CHECK" >&2; exit 1; }

printf 'clean content, nothing forbidden here\n' >"$TMP/clean-a.txt"
printf 'also clean\n' >"$TMP/clean-b.txt"
printf 'this one has a SNAPSHOT dependency\n' >"$TMP/dirty.txt"

# 1) All inputs present, none match -> PASS.
if "$CHECK" 'SNAPSHOT' "$TMP/clean-a.txt" "$TMP/clean-b.txt" >/dev/null 2>&1; then
  note_pass "all-present, no-match: gate passes"
else
  note_fail "all-present, no-match: gate should pass but failed"
fi

# 2) All inputs present, one matches -> FAIL.
if "$CHECK" 'SNAPSHOT' "$TMP/clean-a.txt" "$TMP/dirty.txt" >/dev/null 2>&1; then
  note_fail "all-present, one-match: gate should fail but passed"
else
  note_pass "all-present, one-match: gate fails"
fi

# 3) THE REGRESSION CASE. One listed input is missing, and a DIFFERENT, present input
#    contains a real forbidden-pattern match. The old `! grep` idiom passed this (grep exits
#    2 for the missing file, `!` flips 2 to 0). The gate must FAIL here.
if "$CHECK" 'SNAPSHOT' "$TMP/clean-a.txt" "$TMP/does-not-exist.txt" "$TMP/dirty.txt" \
    >/dev/null 2>&1; then
  note_fail "missing-file + present-match: gate should fail but PASSED (fail-open regression)"
else
  note_pass "missing-file + present-match: gate fails (fail-closed)"
fi

# 4) A missing input with otherwise-clean present inputs must ALSO fail — a grep error is
#    never a substitute for "no match", since we can no longer prove the missing file was
#    clean.
if "$CHECK" 'SNAPSHOT' "$TMP/clean-a.txt" "$TMP/does-not-exist.txt" "$TMP/clean-b.txt" \
    >/dev/null 2>&1; then
  note_fail "missing-file + all-present-clean: gate should fail but passed"
else
  note_pass "missing-file + all-present-clean: gate fails (can't prove the missing input clean)"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: policy-check-forbidden-pattern self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: policy-check-forbidden-pattern fail-closed fixtures\n'
