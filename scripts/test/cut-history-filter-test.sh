#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# shellcheck source=scripts/test/cut-materializer-fixture.sh
source "$ROOT/scripts/test/cut-materializer-fixture.sh"

MAP_GENERATOR="$ROOT/scripts/architecture/generate-cut-history-map.sh"
MAP_CHECKER="$ROOT/scripts/architecture/check-cut-history-maps.sh"
FILTER="$ROOT/scripts/architecture/filter-three-owner-history.sh"
KALXAS_FILTER="$ROOT/scripts/architecture/filter-kalxas-history.sh"
BITGONG_FILTER="$ROOT/scripts/architecture/filter-bitgongjakso-history.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-cut-history-test.XXXXXX")
if [[ "${KEEP_CUT_TEST_TMP:-0}" == 1 ]]; then
  trap 'printf "kept fixture: %s\\n" "$TMP" >&2' EXIT
else
  trap 'rm -rf "$TMP"' EXIT
fi

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected', got: $output"
}

for command in \
  "$MAP_GENERATOR" "$MAP_CHECKER" "$FILTER" "$KALXAS_FILTER" "$BITGONG_FILTER"; do
  [[ -x "$command" ]] || fail "missing executable $command"
done
command -v git-filter-repo >/dev/null 2>&1 \
  || fail "git-filter-repo is absent from the pinned development shell"
command -v gitleaks >/dev/null 2>&1 \
  || fail "gitleaks is absent from the pinned development shell"

fixture="$TMP/source"
cut_fixture_new_repository "$fixture"
cut_sha=$(git -C "$fixture" rev-parse HEAD)
map="$fixture/config/architecture/kalxas-history-filter.paths"
bitgong_map="$fixture/config/architecture/bitgongjakso-history-filter.paths"

"$MAP_GENERATOR" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner kalxas \
  --output "$map"
"$MAP_GENERATOR" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner bitgongjakso \
  --output "$bitgong_map"
grep -F $'history\tliteral\told/name.txt\tkalxas-product/current.txt\towned/current.txt\trename-detected' \
  "$map" >/dev/null || fail "history map omitted the pre-rename source"
cut_fixture_commit "$fixture" "fixture: add checked Kalxas history map"
cut_sha=$(git -C "$fixture" rev-parse HEAD)
"$MAP_GENERATOR" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner kalxas \
  --check "$map"
"$MAP_GENERATOR" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --owner bitgongjakso \
  --check "$bitgong_map"
"$MAP_CHECKER" --repository "$fixture"

"$KALXAS_FILTER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/history-a" \
  --evidence "$TMP/history-a.evidence"
"$KALXAS_FILTER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/history-b" \
  --evidence "$TMP/history-b.evidence"

cmp "$TMP/history-a.evidence/tree.tsv" "$TMP/history-b.evidence/tree.tsv" \
  || fail "filtered tree ledgers differ"
cmp "$TMP/history-a.evidence/commit-map" "$TMP/history-b.evidence/commit-map" \
  || fail "filter-repo commit maps differ"
cmp "$TMP/history-a.evidence/ref-map" "$TMP/history-b.evidence/ref-map" \
  || fail "filter-repo ref maps differ"
if ! cmp "$TMP/history-a.evidence/tuple.properties" \
  "$TMP/history-b.evidence/tuple.properties"; then
  diff -u "$TMP/history-a.evidence/tuple.properties" \
    "$TMP/history-b.evidence/tuple.properties" >&2 || true
  fail "filtered history tuples differ"
fi

[[ $(<"$TMP/history-a/README.md") == "kalxas root" ]] \
  || fail "history filter did not add the root overlay"
[[ $(git -C "$TMP/history-a" log -1 --format=%s) == \
  "cut: apply kalxas root overlay at $cut_sha" ]] \
  || fail "root overlay was not a separate deterministic commit"
[[ $(git -C "$TMP/history-a" log --format=%s -- kalxas-product/current.txt | tail -1) == \
  "fixture: add historical source" ]] \
  || fail "pre-rename file history was not preserved"
[[ $(git -C "$TMP/history-a" log --format=%an -- kalxas-product/current.txt | tail -1) == \
  "Cut materializer fixture" ]] \
  || fail "historical author metadata changed"
git -C "$TMP/history-a" rev-parse refs/tags/fixture-old >/dev/null \
  || fail "reachable historical tag was not retained"
[[ -z $(git -C "$TMP/history-a" remote) ]] \
  || fail "filtered rehearsal retained a source remote"
[[ $(git -C "$TMP/history-a" branch --show-current) == master ]] \
  || fail "filtered rehearsal did not normalize the local branch to master"
[[ -f "$TMP/history-a/kalxas-product/current.txt" ]] \
  || fail "Kalxas history filter omitted an exact owner path"
owner_dependencies=buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
git -C "$TMP/history-a" check-ignore -q --no-index "$owner_dependencies" \
  || fail "fixture owner helper is not covered by the build-directory ignore rule"
git -C "$TMP/history-a" ls-files --error-unmatch "$owner_dependencies" >/dev/null 2>&1 \
  || fail "Kalxas history filter left the ignored owner helper untracked"
cmp "$fixture/config/architecture/kalxas-root-template/$owner_dependencies" \
  <(git -C "$TMP/history-a" show "HEAD:$owner_dependencies") \
  || fail "Kalxas history filter changed the ignored owner helper"
literal_overlay='literal%[overlay].txt'
GIT_LITERAL_PATHSPECS=1 git -C "$TMP/history-a" \
  ls-files --error-unmatch -- "$literal_overlay" >/dev/null 2>&1 \
  || fail "Kalxas history filter omitted the literal overlay path"
cmp "$fixture/config/architecture/kalxas-root-template/$literal_overlay" \
  <(git -C "$TMP/history-a" show "HEAD:$literal_overlay") \
  || fail "Kalxas history filter changed the literal overlay path"
[[ ! -e "$TMP/history-a/bitgong/app.txt" ]] \
  || fail "Kalxas history filter retained Bitgongjakso-owned source"
[[ ! -e "$TMP/history-a/zw3rk/node.txt" ]] \
  || fail "Kalxas history filter retained unrelated zw3rk source"

"$BITGONG_FILTER" \
  --repository "$fixture" \
  --cut-sha "$cut_sha" \
  --output "$TMP/bitgong-history" \
  --evidence "$TMP/bitgong-history.evidence"
[[ $(<"$TMP/bitgong-history/bitgong-product/app.txt") == "bitgong source" ]] \
  || fail "Bitgongjakso history wrapper selected the wrong source"
git -C "$TMP/bitgong-history" check-ignore -q --no-index "$owner_dependencies" \
  || fail "fixture owner helper is not covered by the build-directory ignore rule"
git -C "$TMP/bitgong-history" ls-files --error-unmatch "$owner_dependencies" >/dev/null 2>&1 \
  || fail "Bitgongjakso history filter left the ignored owner helper untracked"
cmp "$fixture/config/architecture/bitgongjakso-root-template/$owner_dependencies" \
  <(git -C "$TMP/bitgong-history" show "HEAD:$owner_dependencies") \
  || fail "Bitgongjakso history filter changed the ignored owner helper"
GIT_LITERAL_PATHSPECS=1 git -C "$TMP/bitgong-history" \
  ls-files --error-unmatch -- "$literal_overlay" >/dev/null 2>&1 \
  || fail "Bitgongjakso history filter omitted the literal overlay path"
cmp "$fixture/config/architecture/bitgongjakso-root-template/$literal_overlay" \
  <(git -C "$TMP/bitgong-history" show "HEAD:$literal_overlay") \
  || fail "Bitgongjakso history filter changed the literal overlay path"
[[ ! -e "$TMP/bitgong-history/owned/current.txt" ]] \
  || fail "Bitgongjakso history filter retained Kalxas-owned source"
[[ ! -e "$TMP/bitgong-history/zw3rk/node.txt" ]] \
  || fail "Bitgongjakso history filter retained unrelated zw3rk source"

expect_failure "existing history output" "output already exists" \
  "$KALXAS_FILTER" --repository "$fixture" --cut-sha "$cut_sha" \
  --output "$TMP/history-a" --evidence "$TMP/new-history-evidence"

secret="$TMP/secret-source"
git clone -q "$fixture" "$secret"
git -C "$secret" config user.name "Historical secret fixture"
git -C "$secret" config user.email "historical-secret@example.invalid"
printf 'api_key = "Z5D31YJ7r1Qn8VgT2pL9mK4xC6bH0sWa"\n' \
  >"$secret/owned/current.txt"
cut_fixture_commit "$secret" "fixture: add historical detected secret"
printf 'clean final revision\n' >"$secret/owned/current.txt"
cut_fixture_commit "$secret" "fixture: remove historical detected secret"
secret_sha=$(git -C "$secret" rev-parse HEAD)
expect_failure "full history secret scan" "leaks found" \
  "$KALXAS_FILTER" --repository "$secret" --cut-sha "$secret_sha" \
  --output "$TMP/secret" --evidence "$TMP/secret.evidence"
[[ ! -e "$TMP/secret" && ! -e "$TMP/secret.evidence" ]] \
  || fail "history secret rejection left partial outputs"

reviewed_history="$TMP/reviewed-history-source"
git clone -q "$fixture" "$reviewed_history"
git -C "$reviewed_history" config user.name "Reviewed history fixture"
git -C "$reviewed_history" config user.email \
  "reviewed-history@example.invalid"
printf '%s\n' \
  'api_key = "Z5D31YJ7r1Qn8VgT2pL9mK4xC6bH0sWa"' \
  >"$reviewed_history/owned/current.txt"
cut_fixture_commit "$reviewed_history" \
  "fixture: add historical reviewed credential"
printf '%s\n' \
  'api_key = "Q8mC2vN6xR4kP7sT9wL3bH5jF1dG0aYe"' \
  >"$reviewed_history/owned/current.txt"
current_history_digest=$(shasum -a 256 \
  "$reviewed_history/owned/current.txt" | awk '{print $1}')
current_history_fingerprint=kalxas-product/current.txt:generic-api-key:1
printf '%s\n' \
  'fixture-identifiers.properties:generic-api-key:1' \
  "$current_history_fingerprint" \
  >"$reviewed_history/config/architecture/kalxas-root-template/.gitleaksignore"
printf '%s\n' \
  $'fingerprint\tsha256' \
  $'fixture-identifiers.properties:generic-api-key:1\t01b427e57c78224871d910739929f92ccc2ad86e99eaf8ac590fb904564d2add' \
  "$current_history_fingerprint"$'\t'"$current_history_digest" \
  >"$reviewed_history/config/architecture/kalxas-root-template/.gitleaksignore.sha256"
cut_fixture_commit "$reviewed_history" \
  "fixture: review only the changed current credential"
reviewed_history_sha=$(git -C "$reviewed_history" rev-parse HEAD)
history_poison="$TMP/history-poisoned-gitleaks.toml"
printf '%s\n' \
  '[[rules]]' \
  'id = "poisoned-no-match"' \
  'description = "ambient config must not suppress history policy"' \
  "regex = '''THIS_LITERAL_MUST_NEVER_APPEAR_762fc8431d864e94'''" \
  >"$history_poison"

if reviewed_history_output=$(
  env \
    GITLEAKS_CONFIG="$history_poison" \
    GITLEAKS_CONFIG_TOML="$(<"$history_poison")" \
    "$KALXAS_FILTER" \
      --repository "$reviewed_history" \
      --cut-sha "$reviewed_history_sha" \
      --output "$TMP/reviewed-history" \
      --evidence "$TMP/reviewed-history.evidence" 2>&1
); then
  fail "changed historical credential with only current review unexpectedly passed"
fi
[[ "$reviewed_history_output" == \
  *"historical Gitleaks finding differs from reviewed current bytes"* ]] \
  || fail "changed historical credential did not reach the history verifier"
[[ ! -e "$TMP/reviewed-history" \
  && ! -e "$TMP/reviewed-history.evidence" ]] \
  || fail "changed historical credential rejection left partial outputs"

history_candidate=
while IFS=$'\t' read -r fingerprint blob digest extra; do
  if [[ -z "${extra:-}" \
    && "$fingerprint" =~ ^[0-9a-f]{40}:kalxas-product/current\.txt:generic-api-key:1$ \
    && "$blob" =~ ^[0-9a-f]{40}$ \
    && "$digest" =~ ^[0-9a-f]{64}$ ]]; then
    [[ -z "$history_candidate" ]] \
      || fail "changed historical credential emitted multiple candidate rows"
    history_candidate="$fingerprint"$'\t'"$blob"$'\t'"$digest"
  fi
done <<<"$reviewed_history_output"
[[ -n "$history_candidate" ]] \
  || fail "changed historical credential emitted no exact candidate row"
printf '%s\n' \
  $'fingerprint\tblob\tsha256' \
  "$history_candidate" \
  >"$reviewed_history/config/architecture/kalxas-root-template/.gitleaks-history.sha256"
cut_fixture_commit "$reviewed_history" \
  "fixture: approve the exact historical credential blob"
reviewed_history_sha=$(git -C "$reviewed_history" rev-parse HEAD)
env \
  GITLEAKS_CONFIG="$history_poison" \
  GITLEAKS_CONFIG_TOML="$(<"$history_poison")" \
  "$KALXAS_FILTER" \
    --repository "$reviewed_history" \
    --cut-sha "$reviewed_history_sha" \
    --output "$TMP/reviewed-history" \
    --evidence "$TMP/reviewed-history.evidence"
[[ -d "$TMP/reviewed-history" \
  && -d "$TMP/reviewed-history.evidence" ]] \
  || fail "exact historical candidate row did not produce complete outputs"

printf '# stale\n' >>"$map"
cut_fixture_commit "$fixture" "fixture: stale checked map"
stale_sha=$(git -C "$fixture" rev-parse HEAD)
expect_failure "stale history map" "history path map is stale" \
  "$KALXAS_FILTER" --repository "$fixture" --cut-sha "$stale_sha" \
  --output "$TMP/stale" --evidence "$TMP/stale.evidence"
expect_failure "combined history-map gate" "history path map is stale" \
  "$MAP_CHECKER" --repository "$fixture"

conditional="$TMP/conditional-source"
git clone -q "$fixture" "$conditional"
git -C "$conditional" config user.name "Conditional fixture"
git -C "$conditional" config user.email "conditional@example.invalid"
sed -i.bak '$d' "$conditional/config/architecture/kalxas-history-filter.paths"
rm "$conditional/config/architecture/kalxas-history-filter.paths.bak"
cut_fixture_write_manifests "$conditional" 1
cut_fixture_commit "$conditional" "fixture: unresolved history input"
conditional_sha=$(git -C "$conditional" rev-parse HEAD)
expect_failure "conditional history filter" "unresolved conditional paths" \
  "$KALXAS_FILTER" --repository "$conditional" --cut-sha "$conditional_sha" \
  --output "$TMP/conditional" --evidence "$TMP/conditional.evidence"

printf 'PASS: deterministic history-filter wrappers\n'
