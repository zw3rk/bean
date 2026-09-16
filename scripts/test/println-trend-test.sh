#!/usr/bin/env bash
# Fixtures for scripts/check-println-trend.sh. A ratchet is only worth committing if it actually
# ratchets, so this proves on throwaway fixture repos that the gate: rejects an increase, accepts
# equality and a decrease, rewrites the baseline on --update while keeping the file's comments,
# fails CLOSED on a missing/garbage baseline and on a git failure (rather than reporting a count of
# zero, which would read as a clean pass), and counts exactly the spellings its header claims — no
# test sources, no method references, no javadoc prose.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER_SRC="$ROOT/scripts/check-println-trend.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-println-trend-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
fails=0

note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

[ -x "$CHECKER_SRC" ] || { printf 'FAIL: missing checker %s\n' "$CHECKER_SRC" >&2; exit 1; }

# A throwaway git repo carrying its own copy of the checker under scripts/, so the checker's
# `cd "$(dirname "$0")/.."` lands on the FIXTURE repo and `git ls-files` sees only its files.
new_fixture_repo() {
  local dir=$1
  rm -rf "$dir"
  mkdir -p "$dir/scripts" "$dir/config" "$dir/mod/src/main/java/pkg" "$dir/mod/src/test/java/pkg"
  cp "$CHECKER_SRC" "$dir/scripts/check-println-trend.sh"
  chmod +x "$dir/scripts/check-println-trend.sh"
  git -C "$dir" init -q
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config user.name fixture
}

# Three main-source call sites: println, printf, flush. Exactly the member-access form.
write_three_sites() {
  cat >"$1/mod/src/main/java/pkg/Three.java" <<'EOF'
package pkg;
final class Three {
  static void go() {
    System.out.println("one");
    System.err.printf("%s%n", "two");
    System.out.flush();
  }
}
EOF
}

set_baseline() { printf '# a comment the gate must preserve\n\n%s\n' "$2" >"$1/config/stdio-println-baseline.txt"; }

commit_all() { git -C "$1" add -A; git -C "$1" commit -q -m fixture >/dev/null; }

# 1) POSITIVE: count equals the baseline -> PASS.
repo="$TMP/at-baseline"; new_fixture_repo "$repo"; write_three_sites "$repo"; set_baseline "$repo" 3
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-println-trend.sh 2>&1); then
  note_pass "count at the baseline passes"
else
  note_fail "count at the baseline should pass but failed: $out"
fi

# 2) NEGATIVE: the count EXCEEDS the baseline -> REJECTED. The whole point of the gate.
repo="$TMP/over-baseline"; new_fixture_repo "$repo"; write_three_sites "$repo"; set_baseline "$repo" 2
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-println-trend.sh 2>&1); then
  note_fail "a count above the baseline should be REJECTED but passed"
elif [[ "$out" == *"went UP"* && "$out" == *"3"* ]]; then
  note_pass "a count above the baseline is rejected, with the live count reported"
else
  note_fail "rejected but without the expected message: $out"
fi

# 3) POSITIVE: below the baseline passes (removing sites is always allowed) and nudges the ratchet.
repo="$TMP/under-baseline"; new_fixture_repo "$repo"; write_three_sites "$repo"; set_baseline "$repo" 9
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-println-trend.sh 2>&1) && [[ "$out" == *"--update"* ]]; then
  note_pass "below the baseline passes and points at --update"
else
  note_fail "below the baseline should pass and mention --update: $out"
fi

# 4) --update rewrites the number and KEEPS the file's explanatory comments. A ratchet that ate its
#    own documentation would be silently rewritten to a bare integer on first use.
repo="$TMP/update"; new_fixture_repo "$repo"; write_three_sites "$repo"; set_baseline "$repo" 9
commit_all "$repo"
if (cd "$repo" && ./scripts/check-println-trend.sh --update >/dev/null 2>&1); then
  got=$(grep -v -E '^[[:space:]]*(#|$)' "$repo/config/stdio-println-baseline.txt" | tr -d '[:space:]')
  if [ "$got" = "3" ] && grep -q '^# a comment the gate must preserve$' "$repo/config/stdio-println-baseline.txt"; then
    note_pass "--update ratchets the number down and preserves the comments"
  else
    note_fail "--update wrote '$got' and/or dropped the comment header"
  fi
else
  note_fail "--update should succeed below the baseline"
fi

# 5) SCOPE: test sources, method references and javadoc prose are NOT counted. This pins the
#    documented pattern in both directions — broadening it would flag the injected-sink form the
#    gate is trying to encourage, narrowing it would let real call sites through.
repo="$TMP/scope"; new_fixture_repo "$repo"
cat >"$repo/mod/src/main/java/pkg/Seams.java" <<'EOF'
package pkg;
import java.util.function.Consumer;
/** Mentions {@code System.out} and {@code System.err} in prose. */
final class Seams {
  static final Consumer<String> SINK = System.out::println;
  static final Consumer<String> ESINK = System.err::println;
  static void go() { SINK.accept("x"); }
}
EOF
cat >"$repo/mod/src/test/java/pkg/LoudTest.java" <<'EOF'
package pkg;
final class LoudTest {
  void t() { System.out.println("a"); System.err.println("b"); System.out.println("c"); }
}
EOF
set_baseline "$repo" 0
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-println-trend.sh 2>&1); then
  note_pass "method references, javadoc prose and test sources are not counted (baseline 0 holds)"
else
  note_fail "scope fixture should count 0 but did not: $out"
fi

# 6) NEGATIVE: a missing baseline fails CLOSED rather than defaulting to some permissive number.
repo="$TMP/no-baseline"; new_fixture_repo "$repo"; write_three_sites "$repo"
rm -f "$repo/config/stdio-println-baseline.txt"
commit_all "$repo"
if (cd "$repo" && ./scripts/check-println-trend.sh >/dev/null 2>&1); then
  note_fail "a missing baseline should fail the gate but passed"
else
  note_pass "a missing baseline fails the gate (fail-closed)"
fi

# 7) NEGATIVE: a garbage baseline fails CLOSED. A truncated or conflict-marked file must not be
#    read as zero (which would fail confusingly) or skipped (which would pass silently).
repo="$TMP/garbage-baseline"; new_fixture_repo "$repo"; write_three_sites "$repo"
printf '# header\nnot-a-number\n' >"$repo/config/stdio-println-baseline.txt"
commit_all "$repo"
if (cd "$repo" && ./scripts/check-println-trend.sh >/dev/null 2>&1); then
  note_fail "a non-numeric baseline should fail the gate but passed"
else
  note_pass "a non-numeric baseline fails the gate (fail-closed)"
fi

# 8) REGRESSION: a `git ls-files` failure must fail the gate CLOSED. A `.git` that is a plain file
#    with an invalid gitfile pointer makes every git command there exit 128 instead of returning
#    nothing — without the explicit check the scan would count zero and report a clean pass.
repo="$TMP/broken-git"
rm -rf "$repo"; mkdir -p "$repo/scripts" "$repo/config" "$repo/mod/src/main/java/pkg"
cp "$CHECKER_SRC" "$repo/scripts/check-println-trend.sh"; chmod +x "$repo/scripts/check-println-trend.sh"
write_three_sites "$repo"; set_baseline "$repo" 3
printf 'not a real git repo\n' >"$repo/.git"
if (cd "$repo" && ./scripts/check-println-trend.sh >/dev/null 2>&1); then
  note_fail "a broken git repo should fail the gate but silently passed (fail-open regression)"
else
  note_pass "a broken git repo fails the gate (fail-closed)"
fi

# 9) REGRESSION: a tree with NO tracked main sources fails CLOSED too. "Nothing matched" and
#    "nothing was scanned" are indistinguishable from a count of zero, so the gate refuses both.
repo="$TMP/no-sources"; new_fixture_repo "$repo"; set_baseline "$repo" 3
printf 'x\n' >"$repo/README"
commit_all "$repo"
if (cd "$repo" && ./scripts/check-println-trend.sh >/dev/null 2>&1); then
  note_fail "a tree with no tracked main sources should fail the gate but passed"
else
  note_pass "a tree with no tracked main sources fails the gate (fail-closed)"
fi

# 10) SCOPE: a main source in the DEFAULT package is counted. The `*/src/main/java/**/*.java`
#     spelling would skip it — git's `**/` needs at least one intervening directory — so this pins
#     the `*` pathspec the checker uses.
repo="$TMP/default-package"; new_fixture_repo "$repo"
cat >"$repo/mod/src/main/java/Rootless.java" <<'EOF'
final class Rootless { static void go() { System.out.println("counted"); } }
EOF
set_baseline "$repo" 0
commit_all "$repo"
if (cd "$repo" && ./scripts/check-println-trend.sh >/dev/null 2>&1); then
  note_fail "a default-package main source must be counted but was skipped by the pathspec"
else
  note_pass "a default-package main source is counted (pathspec uses '*', not '**/')"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: println-trend-check self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: check-println-trend.sh ratchets, fails closed, and counts the documented scope\n'
