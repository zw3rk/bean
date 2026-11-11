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

# The previous holder's strings, built from parts so this test's own text never names them.
OLD_HOLDER='Input Output'' Group'
OLD_MAIL='someone@iohk''.io'

# 3) NEGATIVE: a header (any tracked text file) that still names the previous holder -> REJECTED.
repo="$TMP/old-holder"
new_fixture_repo "$repo"
cat >"$repo/src/OldHolder.java" <<EOF
/*
 * Copyright 2026 $OLD_HOLDER
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package example;
class OldHolder {}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-license-headers.sh 2>&1); then
  note_fail "a header naming the previous holder should be REJECTED but passed"
elif [[ "$out" == *"OldHolder.java"* ]]; then
  note_pass "a header naming the previous holder is rejected, naming the file"
else
  note_fail "rejected but without naming the offending file: $out"
fi

# 4) NEGATIVE: a non-Java header (a shell script) with the previous e-mail domain -> REJECTED.
repo="$TMP/old-mail"
new_fixture_repo "$repo"
printf '#!/bin/sh\n# Copyright 2026 Moritz Angermann <%s>\necho hi\n' "$OLD_MAIL" >"$repo/src/run.sh"
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-license-headers.sh 2>&1); then
  note_fail "a header with the previous e-mail domain should be REJECTED but passed"
elif [[ "$out" == *"run.sh"* ]]; then
  note_pass "a header with the previous e-mail domain is rejected, naming the file"
else
  note_fail "rejected but without naming the offending file: $out"
fi

# 5) POSITIVE: the same strings below line 20 (a quoted notice in a document body) pass, and the
#    successor header passes.
repo="$TMP/body-quote"
new_fixture_repo "$repo"
{
  printf '# Notes\n'
  for _ in $(seq 1 25); do printf 'filler\n'; done
  printf 'Upstream notice: Copyright 2019 %s, contact %s\n' "$OLD_HOLDER" "$OLD_MAIL"
} >"$repo/src/NOTES.md"
cat >"$repo/src/New.java" <<'EOF'
/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package example;
class New {}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-license-headers.sh 2>&1); then
  note_pass "a body quotation below the header and the successor header pass"
else
  note_fail "a body quotation or the successor header was rejected: $out"
fi

# 6) NEGATIVE: a Kotlin script without the Apache header -> REJECTED (headers now cover *.kt/*.kts).
repo="$TMP/kts"
new_fixture_repo "$repo"
printf 'plugins { java }\n' >"$repo/src/build.gradle.kts"
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-license-headers.sh 2>&1); then
  note_fail "a header-less .kts should be REJECTED but passed"
elif [[ "$out" == *"build.gradle.kts"* ]]; then
  note_pass "a header-less .kts is rejected, naming the file"
else
  note_fail "rejected but without naming the offending file: $out"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: license-headers-check self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: check-license-headers.sh fixtures\n'
