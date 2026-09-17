#!/usr/bin/env bash
# Fixtures for scripts/check-config-key-docs.sh. A ratchet is only worth committing if it actually
# ratchets, so this proves on throwaway fixture repos that the gate: rejects an increase and names
# the offending key, accepts equality and a decrease, rewrites the baseline on --update while
# keeping the file's comments, fails CLOSED on a missing/garbage baseline, a missing audit document,
# a broken git, a tree with no tracked main sources and a scan that finds no keys at all (each of
# which would otherwise read as a count of zero, i.e. a clean pass), and counts exactly what its
# header claims — distinct KEYS, not sites, from main sources only, minus the ones the audit
# tabulates.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER_SRC="$ROOT/scripts/check-config-key-docs.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-config-key-docs-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
fails=0

note_pass() { printf '  \xe2\x9c\x93 %s\n' "$1"; }
note_fail() { printf '  \xe2\x9c\x97 %s\n' "$1"; fails=$((fails + 1)); }

[ -x "$CHECKER_SRC" ] || { printf 'FAIL: missing checker %s\n' "$CHECKER_SRC" >&2; exit 1; }

# The audit document the gate reads "documented" from. `cardano.bean.phase2.enforce` is the only
# key it tabulates, so every other key a fixture reads is undocumented by construction.
write_audit() {
  mkdir -p "$1/lode/research/multi-network"
  cat >"$1/lode/research/multi-network/system-properties.md" <<'EOF'
# System-property audit (fixture)

| key | read site | class |
| --- | --- | --- |
| `cardano.bean.phase2.enforce` | `pkg.Keys` | (i) documented |
EOF
}

# A throwaway git repo carrying its own copy of the checker under scripts/, so the checker's
# `cd "$(dirname "$0")/.."` lands on the FIXTURE repo and `git ls-files` sees only its files.
new_fixture_repo() {
  local dir=$1
  rm -rf "$dir"
  mkdir -p "$dir/scripts" "$dir/config" "$dir/mod/src/main/java/pkg" "$dir/mod/src/test/java/pkg"
  cp "$CHECKER_SRC" "$dir/scripts/check-config-key-docs.sh"
  chmod +x "$dir/scripts/check-config-key-docs.sh"
  write_audit "$dir"
  git -C "$dir" init -q
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config user.name fixture
}

# One main source reading two keys: one undocumented, one the audit tabulates. Undocumented = 1.
write_one_undocumented() {
  cat >"$1/mod/src/main/java/pkg/Keys.java" <<'EOF'
package pkg;
final class Keys {
  static void go() {
    System.getProperty("cardano.bean.leios.alpha");
    Boolean.getBoolean("cardano.bean.phase2.enforce");
  }
}
EOF
}

# A second main source adding one more undocumented key — the drift the ratchet exists to reject.
write_extra_undocumented() {
  cat >"$1/mod/src/main/java/pkg/More.java" <<'EOF'
package pkg;
final class More {
  static void go() { System.getProperty("cardano.bean.leios.beta"); }
}
EOF
}

set_baseline() { printf '# a comment the gate must preserve\n\n%s\n' "$2" >"$1/config/config-key-docs-baseline.txt"; }

commit_all() { git -C "$1" add -A; git -C "$1" commit -q -m fixture >/dev/null; }

# 1) POSITIVE: the undocumented count equals the baseline -> PASS.
repo="$TMP/at-baseline"; new_fixture_repo "$repo"; write_one_undocumented "$repo"; set_baseline "$repo" 1
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-config-key-docs.sh 2>&1) && [[ "$out" == *"1 (at baseline)"* ]]; then
  note_pass "count at the baseline passes"
else
  note_fail "count at the baseline should pass with '1 (at baseline)' but got: $out"
fi

# 2) NEGATIVE: the count EXCEEDS the baseline -> REJECTED, and the message NAMES the new key. A
#    ratchet that only reports a number leaves the reader grepping for what they added.
repo="$TMP/over-baseline"; new_fixture_repo "$repo"; write_one_undocumented "$repo"
write_extra_undocumented "$repo"; set_baseline "$repo" 1
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-config-key-docs.sh 2>&1); then
  note_fail "a count above the baseline should be REJECTED but passed"
elif [[ "$out" == *"went UP"* && "$out" == *"cardano.bean.leios.beta"* ]]; then
  note_pass "a count above the baseline is rejected, naming the undocumented key"
else
  note_fail "rejected but without the expected message: $out"
fi

# 3) POSITIVE: below the baseline passes without --update (documenting keys is always allowed) and
#    reports the delta plus how to ratchet it in.
repo="$TMP/under-baseline"; new_fixture_repo "$repo"; write_one_undocumented "$repo"; set_baseline "$repo" 4
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-config-key-docs.sh 2>&1) && [[ "$out" == *"-3"* && "$out" == *"--update"* ]]; then
  note_pass "below the baseline passes, reports the delta and points at --update"
else
  note_fail "below the baseline should pass reporting '-3' and --update: $out"
fi

# 4) --update rewrites the number and KEEPS the file's explanatory comments. A ratchet that ate its
#    own documentation would be silently rewritten to a bare integer on first use.
repo="$TMP/update"; new_fixture_repo "$repo"; write_one_undocumented "$repo"; set_baseline "$repo" 4
commit_all "$repo"
if (cd "$repo" && ./scripts/check-config-key-docs.sh --update >/dev/null 2>&1); then
  got=$(grep -v -E '^[[:space:]]*(#|$)' "$repo/config/config-key-docs-baseline.txt" | tr -d '[:space:]')
  if [ "$got" = "1" ] && grep -q '^# a comment the gate must preserve$' "$repo/config/config-key-docs-baseline.txt"; then
    note_pass "--update ratchets the number down and preserves the comments"
  else
    note_fail "--update wrote '$got' and/or dropped the comment header"
  fi
else
  note_fail "--update should succeed below the baseline"
fi

# 5) SCOPE: distinct KEYS, main sources only, audit rows count as documented. All three claims in
#    one fixture — the same key read twice, a documented key, and a key only a test source reads.
#    Any one of them counted wrongly makes this 2 against a baseline of 1 and the gate fails.
repo="$TMP/scope"; new_fixture_repo "$repo"
cat >"$repo/mod/src/main/java/pkg/Scope.java" <<'EOF'
package pkg;
final class Scope {
  static void go() {
    System.getProperty("cardano.bean.leios.alpha");
    System.getProperty("cardano.bean.leios.alpha");
    Boolean.getBoolean("cardano.bean.phase2.enforce");
  }
}
EOF
cat >"$repo/mod/src/test/java/pkg/ScopeTest.java" <<'EOF'
package pkg;
final class ScopeTest {
  void t() { System.getProperty("cardano.bean.fixture.testonly"); }
}
EOF
set_baseline "$repo" 1
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-config-key-docs.sh 2>&1) && [[ "$out" == *"1 (at baseline)"* ]]; then
  note_pass "one key read twice counts once, an audited key counts as documented, a test source is out of scope"
else
  note_fail "scope fixture should count exactly 1 undocumented key but got: $out"
fi

# 6) NEGATIVE: a missing baseline fails CLOSED rather than defaulting to some permissive number.
repo="$TMP/no-baseline"; new_fixture_repo "$repo"; write_one_undocumented "$repo"
commit_all "$repo"
if (cd "$repo" && ./scripts/check-config-key-docs.sh >/dev/null 2>&1); then
  note_fail "a missing baseline should fail the gate but passed"
else
  note_pass "a missing baseline fails the gate (fail-closed)"
fi

# 7) NEGATIVE: a garbage baseline fails CLOSED. A truncated or conflict-marked file must not be
#    read as zero (which would fail confusingly) or skipped (which would pass silently).
repo="$TMP/garbage-baseline"; new_fixture_repo "$repo"; write_one_undocumented "$repo"
printf '# header\nnot-a-number\n' >"$repo/config/config-key-docs-baseline.txt"
commit_all "$repo"
if (cd "$repo" && ./scripts/check-config-key-docs.sh >/dev/null 2>&1); then
  note_fail "a non-numeric baseline should fail the gate but passed"
else
  note_pass "a non-numeric baseline fails the gate (fail-closed)"
fi

# 8) NEGATIVE: a missing audit document fails CLOSED. Without it every key looks undocumented, so
#    the count would SPIKE rather than pass — but a moved or renamed audit is a wiring bug, and the
#    gate must say so instead of reporting a number nobody can act on.
repo="$TMP/no-audit"; new_fixture_repo "$repo"; write_one_undocumented "$repo"; set_baseline "$repo" 1
rm -f "$repo/lode/research/multi-network/system-properties.md"
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-config-key-docs.sh 2>&1); then
  note_fail "a missing audit document should fail the gate but passed"
elif [[ "$out" == *"missing audit"* ]]; then
  note_pass "a missing audit document fails the gate (fail-closed), naming the path"
else
  note_fail "failed on a missing audit but without naming it: $out"
fi

# 9) REGRESSION: a tree with NO tracked main sources fails CLOSED. "Nothing matched" and "nothing
#    was scanned" are indistinguishable from a count of zero, so the gate refuses both.
repo="$TMP/no-sources"; new_fixture_repo "$repo"; set_baseline "$repo" 1
printf 'x\n' >"$repo/README"
commit_all "$repo"
if (cd "$repo" && ./scripts/check-config-key-docs.sh >/dev/null 2>&1); then
  note_fail "a tree with no tracked main sources should fail the gate but passed"
else
  note_pass "a tree with no tracked main sources fails the gate (fail-closed)"
fi

# 10) REGRESSION: main sources that yield NO keys at all fail CLOSED too — a broken pattern or an
#     unreadable file list must not be reported as a clean zero.
repo="$TMP/no-keys"; new_fixture_repo "$repo"; set_baseline "$repo" 1
cat >"$repo/mod/src/main/java/pkg/Quiet.java" <<'EOF'
package pkg;
final class Quiet { static void go() { System.getProperty("user.dir"); } }
EOF
commit_all "$repo"
if (cd "$repo" && ./scripts/check-config-key-docs.sh >/dev/null 2>&1); then
  note_fail "a scan that finds no cardano.bean.* keys at all should fail the gate but passed"
else
  note_pass "a scan that finds no keys at all fails the gate (fail-closed)"
fi

# 11) REGRESSION: a `git ls-files` failure must fail the gate CLOSED. A `.git` that is a plain file
#     with an invalid gitfile pointer makes every git command there exit 128 instead of returning
#     nothing — without the explicit check the scan would count zero and report a clean pass.
repo="$TMP/broken-git"
rm -rf "$repo"; mkdir -p "$repo/scripts" "$repo/config" "$repo/mod/src/main/java/pkg"
cp "$CHECKER_SRC" "$repo/scripts/check-config-key-docs.sh"; chmod +x "$repo/scripts/check-config-key-docs.sh"
write_audit "$repo"; write_one_undocumented "$repo"; set_baseline "$repo" 1
printf 'not a real git repo\n' >"$repo/.git"
if (cd "$repo" && ./scripts/check-config-key-docs.sh >/dev/null 2>&1); then
  note_fail "a broken git repo should fail the gate but silently passed (fail-open regression)"
else
  note_pass "a broken git repo fails the gate (fail-closed)"
fi

# 12) SCOPE: a main source in the DEFAULT package is counted. The `*/src/main/java/**/*.java`
#     spelling would skip it — git's `**/` needs at least one intervening directory — so this pins
#     the `*` pathspec the checker uses. The packaged source keeps the scan non-empty, so a skipped
#     default-package key shows up as a PASS at the baseline rather than as a fail-closed abort.
repo="$TMP/default-package"; new_fixture_repo "$repo"; write_one_undocumented "$repo"
cat >"$repo/mod/src/main/java/Rootless.java" <<'EOF'
final class Rootless { static void go() { System.getProperty("cardano.bean.rootless.flag"); } }
EOF
set_baseline "$repo" 1
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-config-key-docs.sh 2>&1); then
  note_fail "a default-package main source must be counted but was skipped by the pathspec: $out"
elif [[ "$out" == *"cardano.bean.rootless.flag"* ]]; then
  note_pass "a default-package main source is counted (pathspec uses '*', not '**/')"
else
  note_fail "rejected but without naming the default-package key: $out"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: config-key-docs-check self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: check-config-key-docs.sh ratchets, fails closed, and counts distinct undocumented keys\n'
