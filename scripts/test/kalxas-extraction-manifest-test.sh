#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-kalxas-extraction-manifest.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-kalxas-manifest-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local haystack=$2
  local needle=$3
  if [[ "$haystack" != *"$needle"* ]]; then
    printf 'FAIL: %s\nexpected output containing: %s\nactual output:\n%s\n' \
      "$label" "$needle" "$haystack" >&2
    exit 1
  fi
}

expect_failure() {
  local label=$1
  local repository=$2
  local expected=$3
  shift 3
  local output
  if output=$("$CHECKER" "$@" "$repository" 2>&1); then
    printf 'FAIL: %s unexpectedly passed\noutput:\n%s\n' "$label" "$output" >&2
    exit 1
  fi
  assert_contains "$label" "$output" "$expected"
}

add_row() {
  local rows=$1
  shift
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$@" >>"$rows"
}

write_positive_manifest() {
  local repository=$1
  local manifest="$repository/config/architecture/kalxas-extraction.paths"
  local rows="$repository/manifest.rows"
  : >"$rows"

  add_row "$rows" classify kalxas-moved literal kalxas.txt kalxas.txt kalxas - - -
  add_row "$rows" classify kalxas-moved tree kalxas-tree kalxas-tree kalxas - - -
  add_row "$rows" classify zw3rk-retained literal zw3rk.txt - zw3rk - - -
  add_row "$rows" classify bitgongjakso-moved literal bitgong.txt - bitgongjakso - - -
  add_row "$rows" classify generated/shared-contract literal \
    config/architecture/kalxas-extraction.paths - split-coordinator - - -
  add_row "$rows" classify generated/shared-contract literal dir/only.txt - split-coordinator - - -
  add_row "$rows" classify conditional literal conditional.txt - split-coordinator \
    PKG-99 owner-records-final-disposition before-PKG-20K
  add_row "$rows" classify repository-global-replacement literal root-template.txt - \
    split-coordinator - - -
  add_row "$rows" classify excluded literal excluded.txt - split-coordinator - - -
  add_row "$rows" classify zw3rk-retained literal 'space name.txt' - zw3rk - - -
  add_row "$rows" classify zw3rk-retained literal 'line%0Abreak.txt' - zw3rk - - -
  add_row "$rows" classify zw3rk-retained literal 'percent%25name.txt' - zw3rk - - -
  add_row "$rows" classify zw3rk-retained literal 'tab%09name.txt' - zw3rk - - -
  add_row "$rows" classify zw3rk-retained literal 'carriage%0Dreturn.txt' - zw3rk - - -
  add_row "$rows" deny kalxas-moved literal zw3rk.txt - split-coordinator - - -
  add_row "$rows" require kalxas-moved literal kalxas.txt - split-coordinator - - -

  printf '%s\n' \
    $'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline' \
    >"$manifest"
  LC_ALL=C sort "$rows" >>"$manifest"
  rm "$rows"
}

new_repository() {
  local name=$1
  local repository="$TMP/$name"
  mkdir -p "$repository/config/architecture" "$repository/dir" "$repository/kalxas-tree"
  printf 'kalxas\n' >"$repository/kalxas.txt"
  printf 'zw3rk\n' >"$repository/zw3rk.txt"
  printf 'bitgong\n' >"$repository/bitgong.txt"
  printf 'conditional\n' >"$repository/conditional.txt"
  printf 'replacement\n' >"$repository/root-template.txt"
  printf 'excluded\n' >"$repository/excluded.txt"
  printf 'nested\n' >"$repository/dir/only.txt"
  printf 'space\n' >"$repository/space name.txt"
  printf 'newline\n' >"$repository/"$'line\nbreak.txt'
  printf 'percent\n' >"$repository/percent%name.txt"
  printf 'tab\n' >"$repository/"$'tab\tname.txt'
  printf 'carriage-return\n' >"$repository/"$'carriage\rreturn.txt'
  printf 'nested Kalxas\n' >"$repository/kalxas-tree/keep.txt"
  write_positive_manifest "$repository"
  git -C "$repository" init -q
  git -C "$repository" config user.name "PKG-06 fixture"
  git -C "$repository" config user.email "pkg06@example.invalid"
  git -C "$repository" add -A
  git -C "$repository" commit -qm "fixture"
  printf '%s\n' "$repository"
}

commit_fixture_change() {
  local repository=$1
  local message=$2
  git -C "$repository" add -f -A
  git -C "$repository" commit -qm "$message"
}

copy_repository() {
  local source=$1
  local name=$2
  local destination="$TMP/$name"
  cp -R "$source" "$destination"
  printf '%s\n' "$destination"
}

resort_manifest() {
  local repository=$1
  local manifest="$repository/config/architecture/kalxas-extraction.paths"
  local sorted="$repository/manifest.sorted"
  {
    head -n 1 "$manifest"
    tail -n +2 "$manifest" | LC_ALL=C sort
  } >"$sorted"
  mv "$sorted" "$manifest"
}

positive=$(new_repository positive)
positive_output=$("$CHECKER" "$positive" 2>&1) \
  || fail "positive fixture failed: $positive_output"
positive_output_again=$("$CHECKER" "$positive" 2>&1) \
  || fail "positive fixture repeat failed: $positive_output_again"
[[ "$positive_output" == "$positive_output_again" ]] \
  || fail "checker output changed between identical runs"
assert_contains "positive result" "$positive_output" \
  $'PASS\tKalxas extraction manifest is deterministic and complete (provisional)'
assert_contains "all seven dispositions" "$positive_output" \
  $'DISPOSITION\trepository-global-replacement\tcount=1'
assert_contains "byte-safe inventory" "$positive_output" $'\ttracked=14\tconditionals=1'

expect_failure "final mode" "$positive" \
  "--require-final rejects 1 unresolved conditional paths" --require-final

final=$(copy_repository "$positive" final)
perl -pi -e \
  's/classify\tconditional\tliteral\tconditional[.]txt\t-\tsplit-coordinator\tPKG-99\towner-records-final-disposition\tbefore-PKG-20K/classify\tzw3rk-retained\tliteral\tconditional.txt\t-\tzw3rk\t-\t-\t-/' \
  "$final/config/architecture/kalxas-extraction.paths"
resort_manifest "$final"
commit_fixture_change "$final" "resolve conditional"
final_head=$(git -C "$final" rev-parse HEAD)
final_output=$("$CHECKER" --require-final "$final" 2>&1) \
  || fail "clean final fixture failed: $final_output"
assert_contains "clean final result" "$final_output" \
  $'PASS\tKalxas extraction manifest is deterministic and complete (final)'
assert_contains "clean final base" "$final_output" $'BASE\t'"$final_head"

real_git=$(command -v git)
git_wrapper_bin="$TMP/git-wrapper-bin"
git_log="$TMP/git-wrapper.log"
mkdir -p "$git_wrapper_bin"
cat >"$git_wrapper_bin/git" <<'EOF'
#!/usr/bin/env bash
printf '%q ' "$@" >>"${PKG06_GIT_LOG:?}"
printf '\n' >>"${PKG06_GIT_LOG:?}"
exec "${PKG06_REAL_GIT:?}" "$@"
EOF
chmod +x "$git_wrapper_bin/git"
PKG06_REAL_GIT="$real_git" PKG06_GIT_LOG="$git_log" PATH="$git_wrapper_bin:$PATH" \
  "$CHECKER" --require-final "$final" >/dev/null \
  || fail "final fixture failed under Git invocation logger"
[[ $(grep -o 'HEAD' "$git_log" | wc -l | tr -d ' ') == 1 ]] \
  || fail "final mode must resolve symbolic HEAD exactly once; log: $(<"$git_log")"
grep -F "ls-tree -rz --name-only $final_head" "$git_log" >/dev/null \
  || fail "final inventory did not use the resolved literal SHA: $(<"$git_log")"

dirty_final=$(copy_repository "$final" dirty-final)
perl -pi -e \
  's/\tkalxas[.]txt\tkalxas\t/\trenamed\/kalxas.txt\tkalxas\t/' \
  "$dirty_final/config/architecture/kalxas-extraction.paths"
dirty_provisional_output=$("$CHECKER" "$dirty_final" 2>&1) \
  || fail "dirty provisional manifest should remain checkable: $dirty_provisional_output"
assert_contains "dirty provisional result" "$dirty_provisional_output" \
  $'PASS\tKalxas extraction manifest is deterministic and complete (provisional)'
expect_failure "dirty final manifest" "$dirty_final" \
  "worktree manifest differs from committed manifest at HEAD" --require-final

collision=$(copy_repository "$positive" destination-collision)
perl -pi -e \
  's/classify\tzw3rk-retained\tliteral\tspace name[.]txt\t-\tzw3rk\t-\t-\t-/classify\tkalxas-moved\tliteral\tspace name.txt\tkalxas.txt\tkalxas\t-\t-\t-/' \
  "$collision/config/architecture/kalxas-extraction.paths"
resort_manifest "$collision"
expect_failure "duplicate destination" "$collision" \
  "duplicate resolved Kalxas destination kalxas.txt"

casefold_collision=$(copy_repository "$positive" casefold-destination-collision)
perl -pi -e \
  's/\tkalxas[.]txt\tkalxas\t/\tDest\/File\tkalxas\t/;
   s/classify\tzw3rk-retained\tliteral\tspace name[.]txt\t-\tzw3rk\t-\t-\t-/classify\tkalxas-moved\tliteral\tspace name.txt\tdest\/file\tkalxas\t-\t-\t-/' \
  "$casefold_collision/config/architecture/kalxas-extraction.paths"
resort_manifest "$casefold_collision"
expect_failure "case-fold destination collision" "$casefold_collision" \
  "case-fold-equivalent resolved Kalxas destinations Dest/File and dest/file"

unsafe_destination=$(copy_repository "$positive" unsafe-destination)
perl -pi -e \
  's/\tkalxas[.]txt\tkalxas\t/\tdist\/application.zip\tkalxas\t/' \
  "$unsafe_destination/config/architecture/kalxas-extraction.paths"
expect_failure "unsafe resolved destination" "$unsafe_destination" \
  "forbidden resolved Kalxas destination dist/application.zip"

git_destination=$(copy_repository "$positive" git-destination)
perl -pi -e \
  's/\tkalxas[.]txt\tkalxas\t/\t.GiT\/objects\/payload\tkalxas\t/' \
  "$git_destination/config/architecture/kalxas-extraction.paths"
expect_failure "case-insensitive .git destination" "$git_destination" \
  "forbidden .git component in destination"

nul_destination=$(copy_repository "$positive" nul-destination)
perl -0777 -pi -e \
  's/\tkalxas[.]txt\tkalxas\t/\tbad\0name\tkalxas\t/' \
  "$nul_destination/config/architecture/kalxas-extraction.paths"
expect_failure "NUL destination" "$nul_destination" \
  "NUL byte in destination"

wrong_authority=$(copy_repository "$positive" wrong-authority)
perl -pi -e \
  's/\tkalxas[.]txt\tkalxas\t/\tkalxas.txt\tzw3rk\t/' \
  "$wrong_authority/config/architecture/kalxas-extraction.paths"
expect_failure "disposition authority mismatch" "$wrong_authority" \
  "authority 'zw3rk' does not match disposition 'kalxas-moved'"

forbidden_paths=(
  "build/generated.class"
  "dist/application.zip"
  ".gradle/cache.bin"
  ".terraform/providers.lock"
  "keys/operator.skey"
  "wallets/main.wallet"
  "raw/capture.bin"
  "captures/packet.bin"
  "snapshots/index.db"
  "state/terraform.tfstate.backup"
  "state/.env.production"
  "state/credentials.json"
  "state/secret.key"
)
forbidden_index=0
for forbidden_path in "${forbidden_paths[@]}"; do
  forbidden_index=$((forbidden_index + 1))
  forbidden=$(copy_repository "$positive" "nested-forbidden-$forbidden_index")
  mkdir -p "$(dirname "$forbidden/kalxas-tree/$forbidden_path")"
  printf 'must not move\n' >"$forbidden/kalxas-tree/$forbidden_path"
  commit_fixture_change "$forbidden" "add nested forbidden path"
  expect_failure "nested forbidden path $forbidden_path" "$forbidden" \
    "forbidden Kalxas-moved path: kalxas-tree/$forbidden_path"
done

control=$(copy_repository "$positive" control-diagnostic)
printf 'control\n' >"$control/"$'escape\econtrol.txt'
commit_fixture_change "$control" "add control-byte path"
expect_failure "control-safe diagnostic" "$control" \
  "unclassified tracked path: escape%1Bcontrol.txt"

overlap=$(copy_repository "$positive" overlap)
add_row "$overlap/extra.rows" classify excluded tree dir - split-coordinator - - -
cat "$overlap/extra.rows" >>"$overlap/config/architecture/kalxas-extraction.paths"
rm "$overlap/extra.rows"
resort_manifest "$overlap"
expect_failure "overlap" "$overlap" \
  "overlapping classifications for dir/only.txt"

unclassified=$(copy_repository "$positive" unclassified)
printf 'future\n' >"$unclassified/future path.txt"
git -C "$unclassified" add "future path.txt"
git -C "$unclassified" commit -qm "add unclassified path"
expect_failure "unclassified path" "$unclassified" \
  "unclassified tracked path: future path.txt"

missing=$(copy_repository "$positive" missing)
add_row "$missing/extra.rows" require kalxas-moved literal missing.txt - split-coordinator - - -
cat "$missing/extra.rows" >>"$missing/config/architecture/kalxas-extraction.paths"
rm "$missing/extra.rows"
resort_manifest "$missing"
expect_failure "missing requirement" "$missing" \
  "required path is absent: missing.txt"

denied=$(copy_repository "$positive" denied)
perl -pi -e \
  's/classify\tzw3rk-retained\tliteral\tzw3rk[.]txt\t-\tzw3rk\t-\t-\t-/classify\tkalxas-moved\tliteral\tzw3rk.txt\tzw3rk.txt\tkalxas\t-\t-\t-/' \
  "$denied/config/architecture/kalxas-extraction.paths"
resort_manifest "$denied"
expect_failure "denied path" "$denied" \
  "denied disposition kalxas-moved for zw3rk.txt"

broad=$(copy_repository "$positive" broad)
add_row "$broad/extra.rows" deny kalxas-moved tree scripts - split-coordinator - - -
cat "$broad/extra.rows" >>"$broad/config/architecture/kalxas-extraction.paths"
rm "$broad/extra.rows"
resort_manifest "$broad"
expect_failure "broad scripts rule" "$broad" \
  "scripts/lode records must use literal matching"

printf 'PASS: Kalxas extraction manifest fixtures\n'
