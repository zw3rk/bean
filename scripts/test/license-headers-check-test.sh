#!/usr/bin/env bash
# Fixtures for scripts/check-license-headers.sh, now wired into `make policy-check` (governance
# tooling audit, 2026-08-17): Apache-2.0 header compliance was previously checked by nothing.
# Proves a header-bearing .java passes and a header-less one is rejected, on a throwaway fixture
# repo (never the real tree).
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER_SRC="$ROOT/scripts/check-license-headers.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-license-headers-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
fails=0

note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

[ -x "$CHECKER_SRC" ] || { printf 'FAIL: missing checker %s\n' "$CHECKER_SRC" >&2; exit 1; }

new_fixture_repo() {
  local dir=$1
  rm -rf "$dir"
  mkdir -p "$dir/scripts" "$dir/src"
  cp "$CHECKER_SRC" "$dir/scripts/check-license-headers.sh"
  chmod +x "$dir/scripts/check-license-headers.sh"
  git -C "$dir" init -q
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config user.name fixture
}

commit_all() {
  git -C "$1" add -A
  git -C "$1" commit -q -m fixture >/dev/null
}

# 1) POSITIVE: every tracked .java carries the Apache-2.0 header -> PASS.
repo="$TMP/clean"
new_fixture_repo "$repo"
cat >"$repo/src/Clean.java" <<'EOF'
/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package example;
class Clean {}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-license-headers.sh 2>&1); then
  note_pass "header-bearing .java passes"
else
  note_fail "header-bearing .java should pass but failed: $out"
fi

# 2) NEGATIVE: a tracked .java with no header -> REJECTED, naming the offending file.
repo="$TMP/missing-header"
new_fixture_repo "$repo"
cat >"$repo/src/NoHeader.java" <<'EOF'
package example;
class NoHeader {}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-license-headers.sh 2>&1); then
  note_fail "header-less .java should be REJECTED but passed"
elif [[ "$out" == *"NoHeader.java"* ]]; then
  note_pass "header-less .java is rejected, naming the offending file"
else
  note_fail "rejected but without naming the offending file: $out"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: license-headers-check self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: check-license-headers.sh fixtures\n'
