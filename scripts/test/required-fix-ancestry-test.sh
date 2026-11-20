#!/usr/bin/env bash
# Fixture coverage for the deploy-time required-fix ancestry guard.
#
# 2026-08-30 incident (process failure): the closure fixes existed on an unmerged branch and were
# absent from at least five staged bundles across four days. The guard must FAIL the distribution
# build — not warn — when the --source-sha does not contain every commit in the checked-in
# required-fix list, and the only bypass must be an explicit, loud, per-invocation flag.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
CHECKER="$ROOT/scripts/check-required-fix-ancestry.sh"
LIST="$ROOT/scripts/required-fix-commits.txt"
STAGER="$ROOT/scripts/stage-local-node-distribution.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-required-fix-ancestry.XXXXXX")

cleanup() {
  rm -rf "$TMP"
}
trap cleanup EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local output=$2
  local expected=$3
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected' in output: $output"
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed: $output"
  fi
  assert_contains "$label" "$output" "$expected"
}

git_fixture() {
  local dir=$1
  git init -q -b master "$dir"
  git -C "$dir" config user.name fixture
  git -C "$dir" config user.email fixture@example.invalid
  git -C "$dir" config commit.gpgsign false
}

commit_in() {
  local dir=$1
  local name=$2
  printf '%s\n' "$name" >>"$dir/history.txt"
  git -C "$dir" add history.txt
  git -C "$dir" commit -q -m "$name"
  git -C "$dir" rev-parse HEAD
}

# --------------------------------------------------------------------------------------------
# The committed guard artifacts exist and the committed list is well-formed
# --------------------------------------------------------------------------------------------
[[ -x "$CHECKER" ]] || fail "missing or non-executable ancestry checker: $CHECKER"
[[ -f "$LIST" ]] || fail "missing required-fix commit list: $LIST"

entries=0
while IFS= read -r line; do
  [[ -z "$line" || "$line" == \#* ]] && continue
  [[ "$line" =~ ^[0-9a-f]{40}[[:space:]]+[^[:space:]] ]] \
    || fail "malformed required-fix entry (need '<40-hex-sha> <one-line reason>'): $line"
  entries=$((entries + 1))
done <"$LIST"
((entries >= 4)) || fail "the committed list lost its seed entries (found $entries, expected >= 4)"
for seed in \
  4f8cec4919a2361ebb279c44789b39b406ee48f4 \
  837b0af751bd1a8a4912bd17750b46ec60bae4b5 \
  5e45d1e909f5cb8e45204d8e923dad66bf3ff893 \
  6d4a1a18fcf929deba21a58db62cca4a302213df; do
  grep -q "^${seed}[[:space:]]" "$LIST" \
    || fail "the committed list is missing the seeded closure fix $seed"
done

# --------------------------------------------------------------------------------------------
# Checker semantics over a fixture repository
# --------------------------------------------------------------------------------------------
FIXTURE="$TMP/fixture"
git_fixture "$FIXTURE"
base=$(commit_in "$FIXTURE" base)
fix=$(commit_in "$FIXTURE" "the live-critical fix")
tip=$(commit_in "$FIXTURE" "tip containing the fix")

# A commit that exists but is NOT an ancestor of the tip (a side branch off base).
git -C "$FIXTURE" checkout -q -b side "$base"
side=$(commit_in "$FIXTURE" "side branch work")
git -C "$FIXTURE" checkout -q master

good_list="$TMP/good-list.txt"
printf '# fixture list\n%s the closure fix everyone must ship\n' "$fix" >"$good_list"

# (+) pass path: the fix is an ancestor of the tip.
out=$("$CHECKER" --repo "$FIXTURE" --source-sha "$tip" --list "$good_list") \
  || fail "checker failed although the required fix IS an ancestor: $out"
assert_contains "pass path" "$out" "PASS"

# (-) fail path: a tip that does NOT contain the fix (the incident shape) must fail and NAME it.
expect_failure "missing-fix path" "$fix" \
  "$CHECKER" --repo "$FIXTURE" --source-sha "$base" --list "$good_list"
out=$("$CHECKER" --repo "$FIXTURE" --source-sha "$base" --list "$good_list" 2>&1) || true
assert_contains "missing-fix reason" "$out" "the closure fix everyone must ship"

# (-) a commit that exists on a side branch only is still missing from the tip.
side_list="$TMP/side-list.txt"
printf '%s side-branch-only fix\n' "$side" >"$side_list"
expect_failure "side-branch path" "$side" \
  "$CHECKER" --repo "$FIXTURE" --source-sha "$tip" --list "$side_list"

# (-) an unknown commit object fails closed (never treated as satisfied).
unknown_list="$TMP/unknown-list.txt"
printf '%s a commit this repository has never seen\n' \
  "0000000000000000000000000000000000000000" >"$unknown_list"
expect_failure "unknown-object path" "0000000000000000000000000000000000000000" \
  "$CHECKER" --repo "$FIXTURE" --source-sha "$tip" --list "$unknown_list"

# (-) a malformed entry (no reason) fails closed — every entry must be justifiable.
bad_list="$TMP/bad-list.txt"
printf '%s\n' "$fix" >"$bad_list"
expect_failure "malformed-entry path" "reason" \
  "$CHECKER" --repo "$FIXTURE" --source-sha "$tip" --list "$bad_list"

# (-) an EMPTY list fails closed: emptying the file must not silently disable the guard.
empty_list="$TMP/empty-list.txt"
printf '# nothing here\n' >"$empty_list"
expect_failure "empty-list path" "empty" \
  "$CHECKER" --repo "$FIXTURE" --source-sha "$tip" --list "$empty_list"

# (+) the explicit bypass passes BUT stays loud, naming every missing commit.
out=$("$CHECKER" --repo "$FIXTURE" --source-sha "$base" --list "$good_list" --allow-missing 2>&1) \
  || fail "the explicit bypass must not fail the build: $out"
assert_contains "bypass names the missing fix" "$out" "$fix"
assert_contains "bypass is loud" "$out" "BYPASSED"

# --------------------------------------------------------------------------------------------
# The distribution stager actually runs the guard, before any build work
# --------------------------------------------------------------------------------------------
grep -Fq 'check-required-fix-ancestry.sh' "$STAGER" \
  || fail "stage-local-node-distribution.sh does not invoke the ancestry guard"
grep -Fq 'required-fix-commits.txt' "$STAGER" \
  || fail "stage-local-node-distribution.sh does not read the committed required-fix list"
guard_line=$(grep -n 'check-required-fix-ancestry.sh' "$STAGER" | head -n 1 | cut -d: -f1)
build_line=$(grep -n 'installDist' "$STAGER" | head -n 1 | cut -d: -f1)
[[ -n "$guard_line" && -n "$build_line" && "$guard_line" -lt "$build_line" ]] \
  || fail "the ancestry guard must run BEFORE the distribution build (guard:$guard_line build:$build_line)"

# End-to-end: a fixture clone of the stager whose source SHA misses a required fix must FAIL the
# staging run before it ever reaches for Gradle (--gradle names a binary that does not exist, so
# reaching the Gradle probe would produce ITS error instead of the guard's).
STAGE_FIXTURE="$TMP/stage-fixture"
git_fixture "$STAGE_FIXTURE"
mkdir -p "$STAGE_FIXTURE/scripts"
cp "$STAGER" "$STAGE_FIXTURE/scripts/stage-local-node-distribution.sh"
cp "$CHECKER" "$STAGE_FIXTURE/scripts/check-required-fix-ancestry.sh"
commit_in "$STAGE_FIXTURE" "old revision without the fix" >/dev/null
# The required fix exists in the fixture history but NOT below the staged tip: stage an ancestor.
git -C "$STAGE_FIXTURE" checkout -q -b fixline
stage_fix=$(commit_in "$STAGE_FIXTURE" "the required fix")
git -C "$STAGE_FIXTURE" checkout -q master
printf '%s a fix the staged revision must contain\n' "$stage_fix" \
  >"$STAGE_FIXTURE/scripts/required-fix-commits.txt"
git -C "$STAGE_FIXTURE" add scripts
git -C "$STAGE_FIXTURE" commit -q -m "install the guard"
stage_head=$(git -C "$STAGE_FIXTURE" rev-parse HEAD)

mkdir -p "$TMP/outparent"
if out=$(cd "$STAGE_FIXTURE" && bash scripts/stage-local-node-distribution.sh \
  --source-sha "$stage_head" --output "$TMP/outparent/dist" --gradle /nonexistent/gradle 2>&1); then
  fail "staging without the required fix unexpectedly passed the guard: $out"
fi
assert_contains "staging without the fix fails the build" "$out" "$stage_fix"
[[ "$out" != *"Gradle is unavailable"* && "$out" != *"--natives must name"* ]] \
  || fail "the guard must fail BEFORE the build checks: $out"

# End-to-end pass-through: with the required fix an ancestor, staging proceeds PAST the guard
# (and then fails at the first build check, the missing --natives — proving the guard let it through).
git -C "$STAGE_FIXTURE" merge -q --no-ff -m "ship the fix" fixline
stage_head2=$(git -C "$STAGE_FIXTURE" rev-parse HEAD)
out=$(cd "$STAGE_FIXTURE" && bash scripts/stage-local-node-distribution.sh \
  --source-sha "$stage_head2" --output "$TMP/outparent/dist2" --gradle /nonexistent/gradle 2>&1) || true
assert_contains "guard passes a tip containing the fix" "$out" "--natives must name"

# The stager's bypass flag reaches the checker: same missing-fix tip, explicit flag, and the run
# proceeds to the build checks with the loud bypass warning emitted.
git -C "$STAGE_FIXTURE" checkout -q "$stage_head"
out=$(cd "$STAGE_FIXTURE" && bash scripts/stage-local-node-distribution.sh \
  --source-sha "$stage_head" --output "$TMP/outparent/dist3" --gradle /nonexistent/gradle \
  --allow-missing-live-fixes 2>&1) || true
assert_contains "stager bypass is loud" "$out" "BYPASSED"
assert_contains "stager bypass proceeds to the build checks" "$out" "--natives must name"

printf 'PASS: required-fix ancestry guard fixture coverage\n'
