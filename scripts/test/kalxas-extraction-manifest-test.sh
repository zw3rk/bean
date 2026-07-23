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
  mkdir -p "$repository/config/architecture" "$repository/dir"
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
  write_positive_manifest "$repository"
  git -C "$repository" init -q
  git -C "$repository" config user.name "PKG-06 fixture"
  git -C "$repository" config user.email "pkg06@example.invalid"
  git -C "$repository" add -A
  git -C "$repository" commit -qm "fixture"
  printf '%s\n' "$repository"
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
assert_contains "newline-safe inventory" "$positive_output" $'\ttracked=11\tconditionals=1'

expect_failure "final mode" "$positive" \
  "--require-final rejects 1 unresolved conditional paths" --require-final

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
