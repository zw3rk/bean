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
#
# Fixtures 6-10 cover the SOURCE-side scan (scan (3)). Scans (1) and (2) read build files only,
# so a module could write a native downcall and simply never ask for --enable-native-access and
# trip nothing — the "`:crypto` is pure-JVM" claim was convention, not a check. These fixtures
# prove the source scan rejects the call, does NOT false-positive on the memory-only half of FFM,
# and keeps $ALLOW_SOURCE and $ALLOW distinct rather than collapsing into one wider set.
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

# 6) NEGATIVE (scan 3): a non-sanctioned module opens a native downcall from Java source, with
#    NO --enable-native-access anywhere -> REJECTED. This is the blind spot scans (1)/(2) had.
repo="$TMP/source-downcall"
new_fixture_repo "$repo"
mkdir -p "$repo/crypto/src/main/java"
printf 'tasks.test { }\n' >"$repo/crypto/build.gradle.kts"
cat >"$repo/crypto/src/main/java/Sneaky.java" <<'EOF'
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;

final class Sneaky {
  static final Linker LINKER = Linker.nativeLinker();
  static final SymbolLookup LOOKUP = LINKER.defaultLookup();
}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_fail "unsanctioned module doing a Linker downcall should be REJECTED but passed"
elif [[ "$out" == *"crypto"* && "$out" == *"native calls from Java source"* ]]; then
  note_pass "unsanctioned module doing a Linker downcall is rejected"
else
  note_fail "rejected but without naming the module / the source-scan reason: $out"
fi

# 7) NEGATIVE (scan 3): System.load / System.loadLibrary is the other way out of the JVM.
repo="$TMP/source-systemload"
new_fixture_repo "$repo"
mkdir -p "$repo/cbor/src/main/java"
printf 'tasks.test { }\n' >"$repo/cbor/build.gradle.kts"
cat >"$repo/cbor/src/main/java/Loader.java" <<'EOF'
final class Loader {
  static { System.loadLibrary("whatever"); }
}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_fail "unsanctioned module calling System.loadLibrary should be REJECTED but passed"
elif [[ "$out" == *"cbor"* ]]; then
  note_pass "unsanctioned module calling System.loadLibrary is rejected"
else
  note_fail "rejected but without naming the module: $out"
fi

# 8) POSITIVE (scan 3): the memory-only half of FFM is NOT a native call and must not be flagged.
#    storage's mmap'd UTxO and testkit's fixture readers use MemorySegment/Arena/ValueLayout with
#    no --enable-native-access; a scan that matched the whole `java.lang.foreign` package would
#    make the gate unusable noise. Guards against over-broadening the pattern.
repo="$TMP/source-memory-only"
new_fixture_repo "$repo"
mkdir -p "$repo/testkit/src/main/java"
printf 'tasks.test { }\n' >"$repo/testkit/build.gradle.kts"
cat >"$repo/testkit/src/main/java/Mapped.java" <<'EOF'
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

final class Mapped {
  static long first(MemorySegment s) {
    try (Arena a = Arena.ofConfined()) {
      return s.get(ValueLayout.JAVA_LONG, 0);
    }
  }
}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_pass "memory-only FFM (MemorySegment/Arena/ValueLayout) is not flagged as a native call"
else
  note_fail "memory-only FFM should pass but was flagged: $out"
fi

# 9) POSITIVE (scan 3): node-diffusion is in \$ALLOW_SOURCE (ProcessMemory's macOS proc_pid_rusage
#    downcall, NATIVE-NODE.DIFFUSION in config/architecture/bean-provider-api.tsv), so the SOURCE
#    is sanctioned.
repo="$TMP/source-allowlisted"
new_fixture_repo "$repo"
mkdir -p "$repo/node-diffusion/src/main/java"
printf 'tasks.test { }\n' >"$repo/node-diffusion/build.gradle.kts"
cat >"$repo/node-diffusion/src/main/java/Rusage.java" <<'EOF'
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;

final class Rusage {
  static final SymbolLookup LOOKUP = Linker.nativeLinker().defaultLookup();
}
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_pass "source-sanctioned module (node-diffusion) doing a Linker downcall passes"
else
  note_fail "node-diffusion is in ALLOW_SOURCE and should pass but failed: $out"
fi

# 10) NEGATIVE: \$ALLOW_SOURCE must NOT widen \$ALLOW. node-diffusion may make the call, but it may
#     not grant itself --enable-native-access in its own build file — the grant comes from the
#     runner that loads it (node-app). If the two sets were ever collapsed into one, this passes
#     and the build-file gate has been silently weakened.
repo="$TMP/source-allow-does-not-widen-flag-allow"
new_fixture_repo "$repo"
mkdir -p "$repo/node-diffusion"
cat >"$repo/node-diffusion/build.gradle.kts" <<'EOF'
tasks.test { jvmArgs("--enable-native-access=ALL-UNNAMED") }
EOF
commit_all "$repo"
if out=$(cd "$repo" && ./scripts/check-native-access.sh 2>&1); then
  note_fail "node-diffusion carrying --enable-native-access should be REJECTED (ALLOW_SOURCE must not widen ALLOW) but passed"
elif [[ "$out" == *"node-diffusion"* && "$out" == *"allow-list"* ]]; then
  note_pass "ALLOW_SOURCE does not widen ALLOW: node-diffusion with the flag is still rejected"
else
  note_fail "rejected but not for the build-file allow-list reason: $out"
fi

if [ "$fails" -ne 0 ]; then
  printf 'FAIL: native-access-check self-test: %d failure(s)\n' "$fails" >&2
  exit 1
fi
printf 'PASS: check-native-access.sh fail-closed and allow-list fixtures\n'
