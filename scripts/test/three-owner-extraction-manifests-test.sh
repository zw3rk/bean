#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-three-owner-extraction-manifests.sh"
TEMPLATE="$ROOT/config/architecture/bitgongjakso-root-template"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-three-owner-manifest-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

HEADER=$'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline'

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

required_coordinator_paths=(
  lode/handoff/2026-07-27-owner-proof-generation-package.md
  scripts/architecture/build-r12-census-classes.sh
  scripts/architecture/generate-owner-cold-proof-candidate.sh
  scripts/architecture/local-split-machine-proof-policy.pl
  scripts/architecture/package-local-split-acceptance-bundle.sh
  scripts/architecture/package-owner-cold-proof-bundle.sh
  scripts/architecture/run-two-build-artifact-proof.sh
  scripts/architecture/verify-local-split-acceptance-bundle.sh
  scripts/architecture/verify-owner-cold-proof-bundle.sh
  scripts/test/generate-owner-cold-proof-candidate-test.sh
  scripts/test/local-split-acceptance-bundle-test.sh
  scripts/test/local-split-machine-proof-policy-test.sh
  scripts/test/owner-cold-proof-bundle-test.sh
  scripts/test/package-owner-cold-proof-bundle-test.sh
  scripts/test/r12-census-classes-build-test.sh
  scripts/test/two-build-artifact-proof-test.sh
)
for path in "${required_coordinator_paths[@]}"; do
  grep -Fqxe \
    $'classify\tgenerated/shared-contract\tliteral\t'"$path"$'\t-\tsplit-coordinator\t-\t-\t-' \
    "$ROOT/config/architecture/kalxas-extraction.paths" \
    || fail "missing generated/shared-contract classification for $path"
done
grep -Fqxe \
  $'classify\tkalxas-moved\tliteral\t.github/workflows/bean-sentry-release.yml\tops/workflows/bean-sentry-release.yml.disabled\tkalxas\t-\t-\t-' \
  "$ROOT/config/architecture/kalxas-extraction.paths" \
  || fail "Kalxas release workflow must remain owned but inactive before cut authority"
grep -Fqxe \
  $'current\tliteral\t.github/workflows/bean-sentry-release.yml\tops/workflows/bean-sentry-release.yml.disabled\t.github/workflows/bean-sentry-release.yml\tmanifest' \
  "$ROOT/config/architecture/kalxas-history-filter.paths" \
  || fail "Kalxas release workflow history must target the inactive owner path"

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

write_sorted_manifest() {
  local manifest=$1
  local rows=$2
  printf '%s\n' "$HEADER" >"$manifest"
  LC_ALL=C sort -u "$rows" >>"$manifest"
}

resort_manifest() {
  local manifest=$1
  local sorted="$manifest.sorted"
  {
    head -n 1 "$manifest"
    tail -n +2 "$manifest" | LC_ALL=C sort -u
  } >"$sorted"
  mv "$sorted" "$manifest"
}

commit_fixture_change() {
  local repository=$1
  local message=$2
  git -C "$repository" add -f -A
  git -C "$repository" commit -qm "$message"
}

write_manifests() {
  local repository=$1
  local architecture="$repository/config/architecture"
  local universal_rows="$repository/universal.rows"
  local bitgong_rows="$repository/bitgong.rows"
  local zw3rk_rows="$repository/zw3rk.rows"
  : >"$universal_rows"
  : >"$bitgong_rows"
  : >"$zw3rk_rows"

  add_row "$universal_rows" classify kalxas-moved tree kalxas kalxas kalxas - - -
  add_row "$universal_rows" classify bitgongjakso-moved literal \
    bean-wallet/tool.txt - bitgongjakso - - -
  add_row "$universal_rows" classify bitgongjakso-moved literal \
    bean-wallet/ToolTwo.txt - bitgongjakso - - -
  add_row "$universal_rows" classify bitgongjakso-moved tree tx-fuzzer - bitgongjakso - - -
  add_row "$universal_rows" classify bitgongjakso-moved tree \
    cloud/relay-fly - bitgongjakso - - -
  add_row "$universal_rows" classify bitgongjakso-moved tree \
    ops/darwin-2 - bitgongjakso - - -
  add_row "$universal_rows" classify bitgongjakso-moved tree \
    node-app/src/main/java/com/zw3rk/bean/node/forkoracle - bitgongjakso - - -
  add_row "$universal_rows" classify bitgongjakso-moved literal \
    node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java \
    - bitgongjakso - - -

  for path in \
    zw3rk/core.txt \
    executable.sh \
    regular.txt \
    link.txt \
    'space name.txt' \
    'line%0Abreak.txt' \
    'tab%09name.txt' \
    'carriage%0Dreturn.txt' \
    'percent%25name.txt' \
    node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
    node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java \
    node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java \
    node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionLedger.java \
    node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionTracker.java \
    node-app/src/main/java/com/zw3rk/bean/node/follow/FollowPolicy.java \
    consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java \
    ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java \
    storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java; do
    add_row "$universal_rows" classify zw3rk-retained literal \
      "$path" - zw3rk - - -
  done

  add_row "$universal_rows" classify conditional literal conditional.txt - \
    split-coordinator LEAN-99 producer-seam-landed before-PKG-20B
  add_row "$universal_rows" classify generated/shared-contract tree \
    config/architecture - split-coordinator - - -
  add_row "$universal_rows" classify generated/shared-contract literal \
    generated.txt - split-coordinator - - -
  add_row "$universal_rows" classify repository-global-replacement literal \
    replaced.txt - split-coordinator - - -
  add_row "$universal_rows" classify excluded literal \
    excluded.txt - split-coordinator - - -
  add_row "$universal_rows" require kalxas-moved tree \
    kalxas - split-coordinator - - -
  add_row "$universal_rows" deny bitgongjakso-moved literal \
    node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
    - split-coordinator - - -

  for path in bean-wallet/tool.txt bean-wallet/ToolTwo.txt; do
    add_row "$bitgong_rows" classify bitgongjakso-moved literal \
      "$path" "$path" bitgongjakso - - -
  done
  for path in tx-fuzzer cloud/relay-fly ops/darwin-2 \
    node-app/src/main/java/com/zw3rk/bean/node/forkoracle; do
    add_row "$bitgong_rows" classify bitgongjakso-moved tree \
      "$path" "$path" bitgongjakso - - -
  done
  add_row "$bitgong_rows" classify bitgongjakso-moved literal \
    node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java \
    node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java \
    bitgongjakso - - -
  add_row "$bitgong_rows" require bitgongjakso-moved tree \
    bean-wallet - bitgongjakso - - -
  add_row "$bitgong_rows" deny bitgongjakso-moved literal \
    node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
    - bitgongjakso - - -

  for path in \
    zw3rk/core.txt \
    executable.sh \
    regular.txt \
    link.txt \
    'space name.txt' \
    'line%0Abreak.txt' \
    'tab%09name.txt' \
    'carriage%0Dreturn.txt' \
    'percent%25name.txt' \
    node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
    node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java \
    node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java \
    node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionLedger.java \
    node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionTracker.java \
    node-app/src/main/java/com/zw3rk/bean/node/follow/FollowPolicy.java \
    consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java \
    ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java \
    storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java; do
    add_row "$zw3rk_rows" classify zw3rk-retained literal \
      "$path" "$path" zw3rk - - -
  done
  add_row "$zw3rk_rows" require zw3rk-retained literal \
    node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
    - zw3rk - - -
  add_row "$zw3rk_rows" deny zw3rk-retained tree \
    bean-wallet - zw3rk - - -

  write_sorted_manifest "$architecture/kalxas-extraction.paths" "$universal_rows"
  write_sorted_manifest "$architecture/bitgongjakso-extraction.paths" "$bitgong_rows"
  write_sorted_manifest "$architecture/zw3rk-bean-retained.paths" "$zw3rk_rows"
  rm "$universal_rows" "$bitgong_rows" "$zw3rk_rows"
}

new_repository() {
  local name=$1
  local repository="$TMP/$name"
  mkdir -p \
    "$repository/config/architecture" \
    "$repository/kalxas" \
    "$repository/bean-wallet" \
    "$repository/tx-fuzzer" \
    "$repository/cloud/relay-fly" \
    "$repository/ops/darwin-2" \
    "$repository/zw3rk" \
    "$repository/node-app/src/main/java/com/zw3rk/bean/node/forkoracle" \
    "$repository/node-app/src/main/java/com/zw3rk/bean/node/relay" \
    "$repository/node-app/src/main/java/com/zw3rk/bean/node/follow" \
    "$repository/consensus/src/main/java/com/zw3rk/bean/consensus" \
    "$repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway" \
    "$repository/storage/src/main/java/com/zw3rk/bean/storage"
  cp -R "$TEMPLATE" "$repository/config/architecture/bitgongjakso-root-template"

  for path in \
    kalxas/keep.txt bean-wallet/tool.txt bean-wallet/ToolTwo.txt tx-fuzzer/fuzz.txt \
    cloud/relay-fly/fly.toml ops/darwin-2/README.md zw3rk/core.txt \
    conditional.txt generated.txt replaced.txt excluded.txt regular.txt \
    node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java \
    node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java \
    node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java \
    node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionLedger.java \
    node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionTracker.java \
    node-app/src/main/java/com/zw3rk/bean/node/forkoracle/ChainDag.java \
    node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java \
    node-app/src/main/java/com/zw3rk/bean/node/follow/FollowPolicy.java \
    consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java \
    ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java \
    storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java; do
    printf 'fixture\n' >"$repository/$path"
  done
  printf '#!/usr/bin/env bash\nexit 0\n' >"$repository/executable.sh"
  chmod +x "$repository/executable.sh"
  ln -s zw3rk/core.txt "$repository/link.txt"
  printf 'space\n' >"$repository/space name.txt"
  printf 'newline\n' >"$repository/"$'line\nbreak.txt'
  printf 'tab\n' >"$repository/"$'tab\tname.txt'
  printf 'carriage\n' >"$repository/"$'carriage\rreturn.txt'
  printf 'percent\n' >"$repository/percent%name.txt"

  write_manifests "$repository"
  git -C "$repository" init -q
  git -C "$repository" config user.name "PKG-06C fixture"
  git -C "$repository" config user.email "pkg06c@example.invalid"
  git -C "$repository" config commit.gpgSign false
  commit_fixture_change "$repository" "positive fixture"
  printf '%s\n' "$repository"
}

copy_repository() {
  local source=$1
  local name=$2
  local destination="$TMP/$name"
  cp -R "$source" "$destination"
  printf '%s\n' "$destination"
}

positive=$(new_repository positive)
positive_output=$("$CHECKER" "$positive" 2>&1) \
  || fail "positive fixture failed: $positive_output"
positive_output_again=$("$CHECKER" "$positive" 2>&1) \
  || fail "positive repeat failed: $positive_output_again"
[[ "$positive_output" == "$positive_output_again" ]] \
  || fail "checker output changed between identical runs"
assert_contains "provisional status" "$positive_output" $'STATUS\tprovisional'
assert_contains "no-cut marker" "$positive_output" \
  $'AUTHORITY\tNOT_D01B_NOT_CUT_AUTHORITY'
assert_contains "mode-aware sets" "$positive_output" $'SET\tzw3rk\tsha256='
assert_contains "explicit unresolved row" "$positive_output" \
  $'UNRESOLVED\tconditional.txt\tsplit-coordinator\tLEAN-99\tproducer-seam-landed\tbefore-PKG-20B'

expect_failure "final rejects conditionals" "$positive" \
  "--require-final rejects 1 unresolved conditional paths" --require-final

final=$(copy_repository "$positive" final)
perl -pi -e \
  's/classify\tconditional\tliteral\tconditional[.]txt\t-\tsplit-coordinator\tLEAN-99\tproducer-seam-landed\tbefore-PKG-20B/classify\tzw3rk-retained\tliteral\tconditional.txt\t-\tzw3rk\t-\t-\t-/' \
  "$final/config/architecture/kalxas-extraction.paths"
add_row "$final/final.row" classify zw3rk-retained literal \
  conditional.txt conditional.txt zw3rk - - -
cat "$final/final.row" >>"$final/config/architecture/zw3rk-bean-retained.paths"
rm "$final/final.row"
resort_manifest "$final/config/architecture/kalxas-extraction.paths"
resort_manifest "$final/config/architecture/zw3rk-bean-retained.paths"
commit_fixture_change "$final" "resolve conditional"
final_output=$("$CHECKER" --require-final "$final" 2>&1) \
  || fail "clean final fixture failed: $final_output"
assert_contains "final still provisional" "$final_output" $'STATUS\tprovisional'
assert_contains "final no-cut marker" "$final_output" \
  $'AUTHORITY\tNOT_D01B_NOT_CUT_AUTHORITY'
assert_contains "final check banner" "$final_output" \
  "final checks only; no cut authority"

dirty_final=$(copy_repository "$final" dirty-final)
printf '\n' >>"$dirty_final/config/architecture/zw3rk-bean-retained.paths"
expect_failure "dirty final snapshot" "$dirty_final" \
  "differs from committed manifest at HEAD" --require-final

unclassified=$(copy_repository "$positive" unclassified)
printf 'future\n' >"$unclassified/future.txt"
commit_fixture_change "$unclassified" "add unclassified path"
expect_failure "unclassified path" "$unclassified" \
  "unclassified tracked path: future.txt"

overlap=$(copy_repository "$positive" overlap)
add_row "$overlap/overlap.row" classify zw3rk-retained tree \
  zw3rk - zw3rk - - -
cat "$overlap/overlap.row" >>"$overlap/config/architecture/kalxas-extraction.paths"
rm "$overlap/overlap.row"
resort_manifest "$overlap/config/architecture/kalxas-extraction.paths"
expect_failure "universal overlap" "$overlap" \
  "overlapping classifications for zw3rk/core.txt"

stale=$(copy_repository "$positive" stale-view)
perl -ni -e 'print unless /classify\tbitgongjakso-moved\tliteral\tbean-wallet\/tool[.]txt/' \
  "$stale/config/architecture/bitgongjakso-extraction.paths"
expect_failure "stale view" "$stale" \
  "bitgongjakso view is missing definite bitgongjakso-moved path: bean-wallet/tool.txt"

missing=$(copy_repository "$positive" missing-require)
add_row "$missing/missing.row" require bitgongjakso-moved literal \
  absent.txt - bitgongjakso - - -
cat "$missing/missing.row" >>"$missing/config/architecture/bitgongjakso-extraction.paths"
rm "$missing/missing.row"
resort_manifest "$missing/config/architecture/bitgongjakso-extraction.paths"
expect_failure "missing require" "$missing" \
  "required path is absent: absent.txt"

wrong_authority=$(copy_repository "$positive" wrong-authority)
perl -pi -e \
  's/\tbean-wallet\/tool[.]txt\t-\tbitgongjakso\t/\tbean-wallet\/tool.txt\t-\tzw3rk\t/' \
  "$wrong_authority/config/architecture/kalxas-extraction.paths"
expect_failure "wrong authority" "$wrong_authority" \
  "authority 'zw3rk' does not match disposition 'bitgongjakso-moved'"

broad=$(copy_repository "$positive" broad-node-app)
add_row "$broad/broad.row" classify zw3rk-retained tree \
  node-app - zw3rk - - -
cat "$broad/broad.row" >>"$broad/config/architecture/kalxas-extraction.paths"
rm "$broad/broad.row"
resort_manifest "$broad/config/architecture/kalxas-extraction.paths"
expect_failure "broad mixed root" "$broad" \
  "broad mixed-root tree classification is forbidden: node-app"

conditional_metadata=$(copy_repository "$positive" conditional-metadata)
perl -pi -e \
  's/\tconditional[.]txt\t-\tsplit-coordinator\tLEAN-99\tproducer-seam-landed\t/\tconditional.txt\t-\tsplit-coordinator\t-\tproducer-seam-landed\t/' \
  "$conditional_metadata/config/architecture/kalxas-extraction.paths"
expect_failure "conditional metadata" "$conditional_metadata" \
  "conditional record lacks resolver/producing-package, predicate, or deadline"

core_to_bitgong=$(copy_repository "$positive" core-to-bitgong)
perl -pi -e \
  's/classify\tzw3rk-retained\tliteral\tnode-app\/src\/main\/java\/io\/zw3rk\/cardano\/bean\/node\/FullNodeMain[.]java\t-\tzw3rk/classify\tbitgongjakso-moved\tliteral\tnode-app\/src\/main\/java\/io\/zw3rk\/cardano\/bean\/node\/FullNodeMain.java\t-\tbitgongjakso/' \
  "$core_to_bitgong/config/architecture/kalxas-extraction.paths"
perl -ni -e \
  'print unless /deny\tbitgongjakso-moved\tliteral\tnode-app\/src\/main\/java\/io\/zw3rk\/cardano\/bean\/node\/FullNodeMain[.]java/' \
  "$core_to_bitgong/config/architecture/kalxas-extraction.paths"
resort_manifest "$core_to_bitgong/config/architecture/kalxas-extraction.paths"
expect_failure "core cannot enter Bitgongjakso" "$core_to_bitgong" \
  "required zw3rk core path has disposition 'bitgongjakso-moved'"

passive_to_zw3rk=$(copy_repository "$positive" passive-to-zw3rk)
perl -pi -e \
  's/classify\tbitgongjakso-moved\ttree\tnode-app\/src\/main\/java\/io\/zw3rk\/cardano\/bean\/node\/forkoracle\t-\tbitgongjakso/classify\tzw3rk-retained\ttree\tnode-app\/src\/main\/java\/io\/zw3rk\/cardano\/bean\/node\/forkoracle\t-\tzw3rk/' \
  "$passive_to_zw3rk/config/architecture/kalxas-extraction.paths"
resort_manifest "$passive_to_zw3rk/config/architecture/kalxas-extraction.paths"
expect_failure "passive analysis cannot enter zw3rk" "$passive_to_zw3rk" \
  "Bitgongjakso/passive-analysis path cannot be zw3rk-retained"

exact_collision=$(copy_repository "$positive" exact-collision)
perl -pi -e \
  's/\tbean-wallet\/tool[.]txt\tbitgongjakso\t/\tkalxas\/keep.txt\tbitgongjakso\t/' \
  "$exact_collision/config/architecture/bitgongjakso-extraction.paths"
expect_failure "cross-view destination collision" "$exact_collision" \
  "duplicate resolved destination kalxas/keep.txt"

casefold_collision=$(copy_repository "$positive" casefold-collision)
perl -pi -e \
  's/\tbean-wallet\/ToolTwo[.]txt\tbitgongjakso\t/\tBEAN-WALLET\/TOOL.TXT\tbitgongjakso\t/' \
  "$casefold_collision/config/architecture/bitgongjakso-extraction.paths"
expect_failure "case-fold destination collision" "$casefold_collision" \
  "case-fold-equivalent resolved destinations"

template_collision=$(copy_repository "$positive" template-collision)
perl -pi -e \
  's/\tbean-wallet\/tool[.]txt\tbitgongjakso\t/\tREADME.md\tbitgongjakso\t/' \
  "$template_collision/config/architecture/bitgongjakso-extraction.paths"
expect_failure "view/template destination collision" "$template_collision" \
  "duplicate resolved destination README.md"

forbidden=$(copy_repository "$positive" forbidden-nested)
mkdir -p "$forbidden/danger/build"
printf 'forbidden\n' >"$forbidden/danger/build/output.bin"
add_row "$forbidden/universal.row" classify bitgongjakso-moved tree \
  danger - bitgongjakso - - -
add_row "$forbidden/bitgong.row" classify bitgongjakso-moved tree \
  danger danger bitgongjakso - - -
cat "$forbidden/universal.row" >>"$forbidden/config/architecture/kalxas-extraction.paths"
cat "$forbidden/bitgong.row" >>"$forbidden/config/architecture/bitgongjakso-extraction.paths"
rm "$forbidden/universal.row" "$forbidden/bitgong.row"
resort_manifest "$forbidden/config/architecture/kalxas-extraction.paths"
resort_manifest "$forbidden/config/architecture/bitgongjakso-extraction.paths"
commit_fixture_change "$forbidden" "add nested forbidden artifact"
expect_failure "nested forbidden artifact" "$forbidden" \
  "forbidden bitgongjakso-moved source path: danger/build/output.bin"

control=$(copy_repository "$positive" control-byte)
printf 'control\n' >"$control/"$'escape\econtrol.txt'
commit_fixture_change "$control" "add control-byte path"
expect_failure "control-safe diagnostic" "$control" \
  "unclassified tracked path: escape%1Bcontrol.txt"

mode_changed=$(copy_repository "$positive" mode-change)
git -C "$mode_changed" update-index --chmod=+x regular.txt
git -C "$mode_changed" commit -qm "change regular mode"
mode_output=$("$CHECKER" "$mode_changed" 2>&1) \
  || fail "mode-changed fixture failed: $mode_output"
positive_zw3rk_hash=$(printf '%s\n' "$positive_output" \
  | awk -F '\t' '$1 == "SET" && $2 == "zw3rk" { sub(/^sha256=/, "", $3); print $3 }')
changed_zw3rk_hash=$(printf '%s\n' "$mode_output" \
  | awk -F '\t' '$1 == "SET" && $2 == "zw3rk" { sub(/^sha256=/, "", $3); print $3 }')
[[ -n "$positive_zw3rk_hash" && -n "$changed_zw3rk_hash" \
  && "$positive_zw3rk_hash" != "$changed_zw3rk_hash" ]] \
  || fail "Git executable mode did not affect zw3rk set hash"

template_missing=$(copy_repository "$positive" template-missing)
rm "$template_missing/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "template missing path" "$template_missing" \
  "root template path set differs"

template_extra=$(copy_repository "$positive" template-extra)
printf 'extra\n' >"$template_extra/config/architecture/bitgongjakso-root-template/EXTRA"
expect_failure "template extra path" "$template_extra" \
  "root template path set differs"

template_blank_eof=$(copy_repository "$positive" template-blank-eof)
printf '\n' >>"$template_blank_eof/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "template blank line at EOF" "$template_blank_eof" \
  "root template path has a blank line at EOF"

template_mode=$(copy_repository "$positive" template-mode)
chmod +x "$template_mode/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "template executable mode" "$template_mode" \
  "root template path must be a regular non-executable file"

template_symlink=$(copy_repository "$positive" template-symlink)
rm "$template_symlink/config/architecture/bitgongjakso-root-template/README.md"
ln -s CLAUDE.md "$template_symlink/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "template symlink" "$template_symlink" \
  "root template path must be a regular non-executable file"

printf 'PASS: three-owner extraction manifest fixtures\n'
