#!/usr/bin/env bash
# Fixtures for scripts/check-native-access.sh (A-MED-03): ADR-0008's native-access boundary
# claims to be "mechanically enforced, not just documented" — this proves the checker actually
# does what it claims, on a throwaway fixture repo, and regression-guards its two internal
# bugs:
#   (1) an unquoted, unmatched `*.gradle.kts` glob used to be swallowed by `2>/dev/null`,
#       silently no-opping the buildSrc blanket-grant scan instead of asserting it ran.
#   (2) the allow-list scan piped `git ls-files` into a `while ... done < <(...)` process
#       substitution, whose exit status `set -e` never inspects — a failing `git ls-files`
#       fed the loop nothing and the checker reported a silent clean pass.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER_SRC="$ROOT/scripts/check-native-access.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-native-access-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
fails=0

note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

[ -x "$CHECKER_SRC" ] || { printf 'FAIL: missing checker %s\n' "$CHECKER_SRC" >&2; exit 1; }

# Build a throwaway git repo carrying its own copy of the checker under scripts/, so the
# checker's `cd "$(dirname "$0")/.."` lands on the FIXTURE repo (never the real one), and
# `git ls-files` sees only the fixture's own committed files.
new_fixture_repo() {
  local dir=$1
  rm -rf "$dir"
  mkdir -p "$dir/scripts" "$dir/buildSrc/src/main/kotlin"
  cp "$CHECKER_SRC" "$dir/scripts/check-native-access.sh"
  chmod +x "$dir/scripts/check-native-access.sh"
  git -C "$dir" init -q
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config user.name fixture
}

commit_all() {
  local dir=$1
  git -C "$dir" add -A
  git -C "$dir" commit -q -m fixture >/dev/null
}

# 1) POSITIVE: an allow-list module (storage) carries the flag -> PASS.
repo="$TMP/allowlisted"
new_fixture_repo "$repo"
mkdir -p "$repo/storage"
cat >"$repo/storage/build.gradle.kts" <<'EOF'
tasks.test { jvmArgs("--enable-native-access=ALL-UNNAMED") }
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_pass "allow-listed module (storage) with the flag passes"
else
  note_fail "allow-listed module (storage) with the flag should pass but failed: $out"
fi

# 2) NEGATIVE: an unsanctioned module carries the flag -> REJECTED.
repo="$TMP/unsanctioned"
new_fixture_repo "$repo"
mkdir -p "$repo/node-app-web"
cat >"$repo/node-app-web/build.gradle.kts" <<'EOF'
tasks.test { jvmArgs("--enable-native-access=ALL-UNNAMED") }
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_fail "unsanctioned module (node-app-web) with the flag should be REJECTED but passed"
elif [[ "$out" == *"node-app-web"* ]]; then
  note_pass "unsanctioned module (node-app-web) with the flag is rejected"
else
  note_fail "rejected but without naming the offending module: $out"
fi

# 3) NEGATIVE: a blanket grant in the buildSrc convention plugin -> REJECTED. Regression for
#    the unquoted-glob bug: this depends on the (1) scan actually running, not silently
#    no-opping.
repo="$TMP/blanket-grant"
new_fixture_repo "$repo"
cat >"$repo/buildSrc/src/main/kotlin/cardano-bean.convention.gradle.kts" <<'EOF'
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_fail "blanket buildSrc grant should be REJECTED but passed"
elif [[ "$out" == *"blanket grant"* ]]; then
  note_pass "blanket buildSrc grant is rejected"
else
  note_fail "rejected but without the expected 'blanket grant' message: $out"
fi

# 4) POSITIVE: nothing anywhere carries the flag -> PASS. Together with (3), proves the
#    buildSrc scan distinguishes "genuinely clean" from "silently didn't scan".
repo="$TMP/clean"
new_fixture_repo "$repo"
mkdir -p "$repo/storage"
printf 'tasks.test { }\n' >"$repo/storage/build.gradle.kts"
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_pass "clean tree with no flag anywhere passes"
else
  note_fail "clean tree should pass but failed: $out"
fi

# 5) REGRESSION: a `git ls-files` failure must fail the gate CLOSED, not report a silent clean
#    pass. A `.git` that is a plain file with an invalid gitfile pointer makes every git
#    command in that directory fail hard (exit 128) instead of just returning nothing.
repo="$TMP/broken-git"
rm -rf "$repo"
mkdir -p "$repo/scripts" "$repo/buildSrc/src/main/kotlin" "$repo/storage"
cp "$CHECKER_SRC" "$repo/scripts/check-native-access.sh"
chmod +x "$repo/scripts/check-native-access.sh"
printf 'not a real git repo\n' >"$repo/.git"
cat >"$repo/storage/build.gradle.kts" <<'EOF'
tasks.test { jvmArgs("--enable-native-access=ALL-UNNAMED") }
EOF
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_fail "a broken git repo should fail the gate but silently passed (fail-open regression)"
else
  note_pass "a broken git repo fails the gate (fail-closed)"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: native-access-check self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: check-native-access.sh fail-closed and allow-list fixtures\n'
