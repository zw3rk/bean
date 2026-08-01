#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
RUNNER="$ROOT/scripts/architecture/run-local-three-owner-split.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-idempotent-split-test.XXXXXX")
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT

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

assert_clean_repository_identity() {
  local repository=$1
  local expected_head=$2
  local expected_tree=$3
  local label=$4
  local actual_head actual_tree status
  actual_head=$(git -C "$repository" rev-parse HEAD)
  [[ "$actual_head" == "$expected_head" ]] \
    || fail "$label changed source HEAD"
  actual_tree=$(git -C "$repository" rev-parse 'HEAD^{tree}')
  [[ "$actual_tree" == "$expected_tree" ]] \
    || fail "$label changed source HEAD tree"
  status=$(git -C "$repository" status --porcelain=v1 --untracked-files=all)
  [[ -z "$status" ]] || fail "$label left the source repository dirty"
}

assert_no_rejected_runner_state() {
  local candidate
  for candidate in \
    "$TMP/coordinator/transaction" \
    "$TMP/zw3rk-prune-rehearsal" \
    "$TMP/kalxas.evidence/plan.properties" \
    "$TMP/kalxas.evidence/state.properties" \
    "$TMP/bitgongjakso.evidence/plan.properties" \
    "$TMP/bitgongjakso.evidence/state.properties"; do
    [[ ! -e "$candidate" && ! -L "$candidate" ]] \
      || fail "runner created rejected transaction/finalization state: $candidate"
  done
}

commit_all() {
  local repository=$1
  local message=$2
  git -C "$repository" add -A
  GIT_AUTHOR_DATE=2026-07-30T00:00:00Z \
  GIT_COMMITTER_DATE=2026-07-30T00:00:00Z \
    git -C "$repository" -c commit.gpgsign=false commit -qm "$message"
}

write_gate() {
  local path=$1
  mkdir -p "$(dirname "$path")"
  cat >"$path" <<'GATE'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\t%s\n' "${0##*/}" "$*" >>"${BEAN_SPLIT_TEST_GATE_LOG:?}"
GATE
  chmod +x "$path"
}

write_supported_api_gate() {
  local path=$1
  mkdir -p "$(dirname "$path")"
  cat >"$path" <<'GATE'
#!/usr/bin/env bash
set -euo pipefail
[[ "$#" -eq 4 && "$1" == --epoch && "$2" == R12 \
  && "$3" == --require-source-closed && -d "$4" ]] || {
  printf 'fixture supported API gate requires source-closed R12\n' >&2
  exit 1
}
printf '%s\t%s\n' "${0##*/}" "$*" >>"${BEAN_SPLIT_TEST_GATE_LOG:?}"
GATE
  chmod +x "$path"
}

owner_projects() {
  case "$1" in
    bitgongjakso)
      printf '%s\n' \
        bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools \
        relay-app relay-runtime tx-fuzzer
      ;;
    kalxas)
      printf '%s\n' \
        bean-index dex-pending kalxas-chain-adapter kalxas-chain-model \
        sentry-agent sentry-coordinator sentry-domain sentry-enricher \
        sentry-event sentry-forktracker sentry-ingest sentry-protocol \
        sentry-spool sentry-validator
      ;;
    *) fail "unknown owner: $1" ;;
  esac
}

freeze_bundle() {
  local bundle=$1
  find "$bundle" -type f -exec chmod 0444 {} +
  find "$bundle" -type d -exec chmod 0555 {} +
}

write_owner_proof_bundle() {
  local owner=$1
  local bundle=$2
  local cut_sha=$3
  local version=$4
  local project first_project='' path
  mkdir -p "$bundle/buildSrc" "$bundle/gradle"
  while IFS= read -r project; do
    mkdir -p "$bundle/$project"
    printf 'empty=compileClasspath\n' >"$bundle/$project/gradle.lockfile"
    [[ -n "$first_project" ]] || first_project=$project
  done < <(owner_projects "$owner")
  printf 'org.example:reviewed-library:1.0=compileClasspath\n' \
    >"$bundle/$first_project/gradle.lockfile"
  printf 'org.example:reviewed-plugin:2.0=classpath\n' \
    >"$bundle/buildSrc/gradle.lockfile"
  cat >"$bundle/gradle/verification-metadata.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification">
  <configuration>
    <verify-metadata>true</verify-metadata>
    <verify-signatures>false</verify-signatures>
    <trusted-artifacts>
      <!-- ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER -->
      <trust group="com.zw3rk.bean"
        reason="Exclusive local repository; exact version and every ledger-bound byte are verified during settings evaluation."/>
    </trusted-artifacts>
  </configuration>
  <components>
    <component group="org.example" name="reviewed-library" version="1.0">
      <artifact name="reviewed-library-1.0.jar">
        <sha256 value="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          origin="Reviewed owner cold proof fixture"/>
      </artifact>
    </component>
    <component group="org.example" name="reviewed-plugin" version="2.0">
      <artifact name="reviewed-plugin-2.0.jar">
        <sha256 value="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
          origin="Reviewed owner cold proof fixture"/>
      </artifact>
    </component>
  </components>
</verification-metadata>
XML
  {
    printf 'format=bean-owner-cold-proof-bundle-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$cut_sha"
    printf 'version=%s\n' "$version"
    printf 'path\tsha256\n'
    (
      cd "$bundle"
      find . -type f ! -name manifest.tsv -print \
        | sed 's#^\./##' \
        | LC_ALL=C sort \
        | while IFS= read -r path; do
            printf '%s\t%s\n' "$path" \
              "$(shasum -a 256 "$path" | awk '{print $1}')"
          done
    )
  } >"$bundle/manifest.tsv"
  freeze_bundle "$bundle"
}

snapshot_repository() {
  local repository=$1
  local destination=$2
  {
    printf 'head\t%s\n' "$(git -C "$repository" rev-parse HEAD)"
    printf 'head_tree\t%s\n' "$(git -C "$repository" rev-parse 'HEAD^{tree}')"
    git -C "$repository" for-each-ref \
      --format='ref	%(refname)	%(objectname)	%(objecttype)' \
      | LC_ALL=C sort
    git -C "$repository" ls-tree -r --full-tree HEAD \
      | sed $'s/^/tree\t/'
  } >"$destination"
}

snapshot_evidence() {
  local evidence=$1
  local destination=$2
  (
    cd "$evidence"
    find . -type f -print0 \
      | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
          printf '%s\t%s\n' "${path#./}" \
            "$(shasum -a 256 "$path" | awk '{print $1}')"
        done
  ) >"$destination"
}

write_history_filter() {
  local path=$1
  local owner=$2
  mkdir -p "$(dirname "$path")"
  cat >"$path" <<'FILTER'
#!/usr/bin/env bash
set -euo pipefail
repository=
cut_sha=
output=
evidence=
while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --cut-sha) shift; cut_sha=${1-} ;;
    --output) shift; output=${1-} ;;
    --evidence) shift; evidence=${1-} ;;
    *) printf 'fixture filter: unknown option: %s\n' "$1" >&2; exit 1 ;;
  esac
  shift
done
owner=OWNER_TOKEN
[[ "$(git -C "$repository" rev-parse HEAD)" == "$cut_sha" ]] || exit 1
[[ ! -e "$output" && ! -L "$output" && ! -e "$evidence" && ! -L "$evidence" ]] \
  || exit 1
mkdir -p "$output" "$evidence"
git -C "$output" init -q
git -C "$output" checkout -qb master
printf '%s product\n' "$owner" >"$output/product.txt"
cp "$repository/config/architecture/$owner-root-template/NOTICE" "$output/NOTICE"
case "$owner" in
  kalxas)
    projects='bean-index dex-pending kalxas-chain-adapter kalxas-chain-model sentry-agent sentry-coordinator sentry-domain sentry-enricher sentry-event sentry-forktracker sentry-ingest sentry-protocol sentry-spool sentry-validator'
    ;;
  bitgongjakso)
    projects='bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools relay-app relay-runtime tx-fuzzer'
    ;;
esac
mkdir -p "$output/buildSrc" "$output/gradle"
for project in $projects; do
  mkdir -p "$output/$project"
done
printf '%s\n' '<!-- THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF -->' \
  >"$output/gradle/verification-metadata.xml"
cat >"$output/Makefile" <<'MAKE'
.PHONY: policy-check cut-cold-check
policy-check:
	@test -f LICENSE
	@test -f NOTICE
	@test -f config/license-header.txt
cut-cold-check: policy-check
	@! grep -q THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF \
	  gradle/verification-metadata.xml
	@test -n "$$ZW3RK_ARTIFACT_REPOSITORY_URI"
	@test -n "$$ZW3RK_ARTIFACT_VERSION"
	@test -n "$$ZW3RK_ARTIFACT_LEDGER_SHA256"
	@test -n "$$GRADLE_USER_HOME"
	@test ! -e "$$GRADLE_USER_HOME"
	@printf '%s\t%s\n' "$(CURDIR)" "$$GRADLE_USER_HOME" \
	  >>"$$BEAN_SPLIT_TEST_COLD_LOG"
	@mkdir "$$GRADLE_USER_HOME"
	@if [ "$${BEAN_SPLIT_TEST_DIRTY_AFTER_COLD:-}" = \
	  "$$(awk 'NR == 1 { print $$1 }' product.txt)" ]; then \
	  printf 'dirty after cold check\n' >>product.txt; \
	fi
MAKE
git -C "$output" add -A
GIT_AUTHOR_NAME='Split fixture' \
GIT_AUTHOR_EMAIL='split-fixture@example.invalid' \
GIT_AUTHOR_DATE=2026-07-30T00:00:00Z \
GIT_COMMITTER_NAME='Split fixture' \
GIT_COMMITTER_EMAIL='split-fixture@example.invalid' \
GIT_COMMITTER_DATE=2026-07-30T00:00:00Z \
  git -C "$output" -c commit.gpgsign=false commit -qm "fixture: filter $owner"
git -C "$output" tag --no-sign "fixture-$owner"
if [[ "$owner" == kalxas && -n ${BEAN_SPLIT_TEST_MUTATE_PROOF:-} ]]; then
  manifest="$BEAN_SPLIT_TEST_MUTATE_PROOF/manifest.tsv"
  payload="$BEAN_SPLIT_TEST_MUTATE_PROOF/../www/index.html"
  chmod u+w "$manifest"
  printf '../www/index.html\t%s\n' \
    "$(shasum -a 256 "$payload" | awk '{print $1}')" >>"$manifest"
  chmod a-w "$manifest"
fi
printf 'format=fixture-history-v1\nowner=%s\ncut_sha=%s\n' \
  "$owner" "$cut_sha" >"$evidence/tuple.properties"
FILTER
  perl -pi -e "s/OWNER_TOKEN/$owner/g" "$path"
  chmod +x "$path"
}

source_repository="$TMP/source"
mkdir -p "$source_repository"
git -C "$source_repository" init -q
git -C "$source_repository" checkout -qb master
git -C "$source_repository" config user.name "Idempotent split fixture"
git -C "$source_repository" config user.email "split-fixture@example.invalid"
printf 'Apache License fixture\n' >"$source_repository/LICENSE"
mkdir -p "$source_repository/config/license-header.txt.dummy"
rmdir "$source_repository/config/license-header.txt.dummy"
printf 'Copyright fixture\n' >"$source_repository/config/license-header.txt"
for owner in kalxas bitgongjakso; do
  mkdir -p "$source_repository/config/architecture/$owner-root-template"
  printf '%s owner notice\n' "$owner" \
    >"$source_repository/config/architecture/$owner-root-template/NOTICE"
done
for gate in \
  scripts/check-three-owner-extraction-manifests.sh \
  scripts/check-owner-coordinate-conversion.sh \
  scripts/check-shared-path-placement.sh \
  scripts/check-repository-boundary-contracts.sh \
  scripts/check-local-artifact-publication.sh \
  scripts/check-owner-root-templates.sh \
  scripts/architecture/check-cut-history-maps.sh \
  scripts/verify-local-artifact-repository.sh; do
  write_gate "$source_repository/$gate"
done
write_supported_api_gate "$source_repository/scripts/check-bean-supported-api.sh"
write_history_filter \
  "$source_repository/scripts/architecture/filter-kalxas-history.sh" kalxas
write_history_filter \
  "$source_repository/scripts/architecture/filter-bitgongjakso-history.sh" \
  bitgongjakso
mkdir -p "$source_repository/scripts/architecture"
cp "$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh" \
  "$source_repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
chmod +x "$source_repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
commit_all "$source_repository" "fixture: complete source closure"
cut_sha=$(git -C "$source_repository" rev-parse HEAD)
source_head_before=$(git -C "$source_repository" rev-parse HEAD)
source_tree_before=$(git -C "$source_repository" rev-parse 'HEAD^{tree}')
source_status_before=$(
  git -C "$source_repository" status --porcelain=v1 --untracked-files=all
)
[[ "$source_head_before" == "$cut_sha" ]] \
  || fail "source fixture HEAD does not equal CUT_SHA before the runner"
[[ -n "$source_tree_before" ]] \
  || fail "source fixture has no readable HEAD tree before the runner"
[[ -z "$source_status_before" ]] \
  || fail "source fixture is dirty before the runner"
version="0.1.0-cut.${cut_sha:0:12}"

kalxas_owner_proof_bundle="$TMP/kalxas-owner-proof"
bitgongjakso_owner_proof_bundle="$TMP/bitgongjakso-owner-proof"
write_owner_proof_bundle \
  kalxas "$kalxas_owner_proof_bundle" "$cut_sha" "$version"
write_owner_proof_bundle \
  bitgongjakso "$bitgongjakso_owner_proof_bundle" "$cut_sha" "$version"

artifact_repository="$TMP/artifacts"
mkdir -p "$artifact_repository/.bean-evidence"
printf 'path\tsha256\n' \
  >"$artifact_repository/.bean-evidence/sha256sums.tsv"
printf 'immutable artifact\n' >"$artifact_repository/payload"
ledger_sha=$(
  shasum -a 256 "$artifact_repository/.bean-evidence/sha256sums.tsv" \
    | awk '{print $1}'
)
tree_sha=$(
  (
    cd "$artifact_repository"
    find . -type f -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
artifact_tuple="$TMP/artifact-tuple.properties"
{
  printf 'format=bean-local-split-artifact-tuple-v1\n'
  printf 'cut_sha=%s\n' "$cut_sha"
  printf 'version=%s\n' "$version"
  printf 'ledger_sha256=%s\n' "$ledger_sha"
  printf 'repository_tree_sha256=%s\n' "$tree_sha"
} >"$artifact_tuple"

protected_www="$TMP/www"
mkdir "$protected_www"
git -C "$protected_www" init -q
git -C "$protected_www" checkout -qb master
git -C "$protected_www" config user.name "Protected www fixture"
git -C "$protected_www" config user.email "www-fixture@example.invalid"
printf 'protected\n' >"$protected_www/index.html"
commit_all "$protected_www" "fixture: protected www"
www_head=$(git -C "$protected_www" rev-parse HEAD)

gate_log="$TMP/gates.log"
cold_log="$TMP/cold.log"
export BEAN_SPLIT_TEST_GATE_LOG=$gate_log
export BEAN_SPLIT_TEST_COLD_LOG=$cold_log

common_args=(
  materialize
  --repository "$source_repository"
  --cut-sha "$cut_sha"
  --artifact-repository "$artifact_repository"
  --artifact-tuple "$artifact_tuple"
  --kalxas-owner-proof-bundle "$kalxas_owner_proof_bundle"
  --bitgongjakso-owner-proof-bundle "$bitgongjakso_owner_proof_bundle"
  --kalxas-output "$TMP/kalxas"
  --kalxas-evidence "$TMP/kalxas.evidence"
  --bitgongjakso-output "$TMP/bitgongjakso"
  --bitgongjakso-evidence "$TMP/bitgongjakso.evidence"
  --protected-bitgongjakso-www "$protected_www"
  --protected-bitgongjakso-www-head "$www_head"
)

help=$("$RUNNER" --help)
for rejected_word in prepare publish recover rollback resume sealed archive finalizer; do
  [[ "$help" != *"$rejected_word"* ]] \
    || fail "help retains rejected transaction concept: $rejected_word"
done
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "runner help"

"$RUNNER" "${common_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "successful materialization"
assert_no_rejected_runner_state
[[ $(wc -l <"$gate_log" | tr -d ' ') == 9 ]] \
  || fail "runner did not execute all nine strict source-closure gates"
physical_source=$(cd "$source_repository" && pwd -P)
grep -Fxq $'check-bean-supported-api.sh\t--epoch R12 --require-source-closed '"$physical_source" \
  "$gate_log" || fail "supported API gate did not require source closure"
[[ $(sed -n '2p' "$gate_log") == \
  $'check-owner-coordinate-conversion.sh\t'"$physical_source" ]] \
  || fail "coordinate contract gate did not run before shared placement"
[[ $(sed -n '3p' "$gate_log") == \
  $'check-shared-path-placement.sh\t--require-cut-ready '"$physical_source" ]] \
  || fail "shared placement did not run immediately after the coordinate contract gate"
[[ $(wc -l <"$cold_log" | tr -d ' ') == 2 ]] \
  || fail "runner did not run both cold owner checks"

for owner in kalxas bitgongjakso; do
  repository="$TMP/$owner"
  [[ -f "$repository/LICENSE" && -f "$repository/NOTICE" \
    && -f "$repository/config/license-header.txt" ]] \
    || fail "$owner lacks assembled legal root"
  cmp "$source_repository/LICENSE" "$repository/LICENSE" \
    || fail "$owner LICENSE changed"
  cmp "$source_repository/config/license-header.txt" \
    "$repository/config/license-header.txt" \
    || fail "$owner license header changed"
  cmp "$source_repository/config/architecture/$owner-root-template/NOTICE" \
    "$repository/NOTICE" || fail "$owner NOTICE changed"
  proof_bundle_var="${owner}_owner_proof_bundle"
  proof_bundle=${!proof_bundle_var}
  cmp "$proof_bundle/gradle/verification-metadata.xml" \
    "$repository/gradle/verification-metadata.xml" \
    || fail "$owner reviewed verification metadata was not installed"
  cmp "$proof_bundle/buildSrc/gradle.lockfile" \
    "$repository/buildSrc/gradle.lockfile" \
    || fail "$owner reviewed buildSrc lock was not installed"
  while IFS= read -r project; do
    cmp "$proof_bundle/$project/gradle.lockfile" \
      "$repository/$project/gradle.lockfile" \
      || fail "$owner $project reviewed lock was not installed"
  done < <(owner_projects "$owner")
  proof_sha=$(shasum -a 256 "$proof_bundle/manifest.tsv" | awk '{print $1}')
  grep -Fxq "owner_proof_bundle_sha256=$proof_sha" \
    "$TMP/$owner.evidence/final.properties" \
    || fail "$owner evidence does not bind the reviewed proof manifest"
  ! grep -q THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF \
    "$repository/gradle/verification-metadata.xml" \
    || fail "$owner retained the cold-proof pending marker"
  [[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$owner output is dirty"
  [[ -z $(git -C "$repository" remote) ]] \
    || fail "$owner output retained a remote"
done

snapshot_repository "$TMP/kalxas" "$TMP/kalxas.repository.first"
snapshot_repository "$TMP/bitgongjakso" "$TMP/bitgong.repository.first"
snapshot_evidence "$TMP/kalxas.evidence" "$TMP/kalxas.evidence.first"
snapshot_evidence "$TMP/bitgongjakso.evidence" "$TMP/bitgong.evidence.first"

expect_failure "existing output" "output already exists" \
  "$RUNNER" "${common_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "existing-output rejection"

rm -rf \
  "$TMP/kalxas" "$TMP/kalxas.evidence" \
  "$TMP/bitgongjakso" "$TMP/bitgongjakso.evidence"
: >"$gate_log"
: >"$cold_log"
"$RUNNER" "${common_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "delete-and-rerun materialization"
assert_no_rejected_runner_state
snapshot_repository "$TMP/kalxas" "$TMP/kalxas.repository.second"
snapshot_repository "$TMP/bitgongjakso" "$TMP/bitgong.repository.second"
snapshot_evidence "$TMP/kalxas.evidence" "$TMP/kalxas.evidence.second"
snapshot_evidence "$TMP/bitgongjakso.evidence" "$TMP/bitgong.evidence.second"
cmp "$TMP/kalxas.repository.first" "$TMP/kalxas.repository.second" \
  || fail "Kalxas delete-and-rerun refs or complete tree differ"
cmp "$TMP/bitgong.repository.first" "$TMP/bitgong.repository.second" \
  || fail "Bitgongjakso delete-and-rerun refs or complete tree differ"
cmp "$TMP/kalxas.evidence.first" "$TMP/kalxas.evidence.second" \
  || fail "Kalxas delete-and-rerun complete evidence tree differs"
cmp "$TMP/bitgong.evidence.first" "$TMP/bitgong.evidence.second" \
  || fail "Bitgongjakso delete-and-rerun complete evidence tree differs"

rm -rf \
  "$TMP/kalxas" "$TMP/kalxas.evidence" \
  "$TMP/bitgongjakso" "$TMP/bitgongjakso.evidence"
missing_proof_args=()
skip_next=0
for argument in "${common_args[@]}"; do
  if ((skip_next)); then
    skip_next=0
  elif [[ "$argument" == --kalxas-owner-proof-bundle ]]; then
    skip_next=1
  else
    missing_proof_args+=("$argument")
  fi
done
expect_failure "missing owner proof" \
  "missing required option for kalxas_owner_proof_bundle" \
  "$RUNNER" "${missing_proof_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "missing-owner-proof rejection"
[[ ! -e "$TMP/kalxas" && ! -e "$TMP/bitgongjakso" ]] \
  || fail "missing owner proof rejection created output"

tampered_proof="$TMP/tampered-kalxas-owner-proof"
cp -R "$kalxas_owner_proof_bundle" "$tampered_proof"
chmod u+w "$tampered_proof" "$tampered_proof/bean-index" \
  "$tampered_proof/bean-index/gradle.lockfile"
printf 'org.example:tampered:9.9=compileClasspath\n' \
  >>"$tampered_proof/bean-index/gradle.lockfile"
freeze_bundle "$tampered_proof"
tampered_args=("${common_args[@]}")
for index in "${!tampered_args[@]}"; do
  [[ "${tampered_args[$index]}" != "$kalxas_owner_proof_bundle" ]] \
    || tampered_args[index]=$tampered_proof
done
expect_failure "tampered owner proof" "bundle payload SHA-256 mismatch" \
  "$RUNNER" "${tampered_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "tampered-owner-proof rejection"
[[ ! -e "$TMP/kalxas" && ! -e "$TMP/bitgongjakso" ]] \
  || fail "tampered owner proof rejection created output"

mutable_proof_parent="$TMP/mutable-proof"
mkdir -p "$mutable_proof_parent"
cp -R "$kalxas_owner_proof_bundle" "$mutable_proof_parent/kalxas"
mkdir -p "$mutable_proof_parent/www"
printf 'malicious replacement\n' >"$mutable_proof_parent/www/index.html"
mutable_proof="$mutable_proof_parent/kalxas"
mutable_args=("${common_args[@]}")
for index in "${!mutable_args[@]}"; do
  [[ "${mutable_args[$index]}" != "$kalxas_owner_proof_bundle" ]] \
    || mutable_args[index]=$mutable_proof
done
expect_failure "post-verification proof mutation" \
  "Kalxas owner proof manifest changed after initial verification" \
  env BEAN_SPLIT_TEST_MUTATE_PROOF="$mutable_proof" \
    "$RUNNER" "${mutable_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "post-verification-proof-mutation rejection"
[[ $(<"$protected_www/index.html") == protected ]] \
  || fail "post-verification proof mutation escaped the disposable owner output"
rm -rf \
  "$TMP/kalxas" "$TMP/kalxas.evidence" \
  "$TMP/bitgongjakso" "$TMP/bitgongjakso.evidence"

expect_failure "cold target dirties owner" \
  "kalxas materialized repository is dirty after cold check" \
  env BEAN_SPLIT_TEST_DIRTY_AFTER_COLD=kalxas \
    "$RUNNER" "${common_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "dirty-owner-output rejection"
[[ -n $(git -C "$TMP/kalxas" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "cold dirtying fixture did not modify the Kalxas output"

bad_tuple="$TMP/bad-artifact-tuple.properties"
sed 's/^cut_sha=.*/cut_sha=0000000000000000000000000000000000000000/' \
  "$artifact_tuple" >"$bad_tuple"
rm -rf \
  "$TMP/kalxas" "$TMP/kalxas.evidence" \
  "$TMP/bitgongjakso" "$TMP/bitgongjakso.evidence"
bad_args=("${common_args[@]}")
for index in "${!bad_args[@]}"; do
  [[ "${bad_args[$index]}" != "$artifact_tuple" ]] || bad_args[index]=$bad_tuple
done
expect_failure "artifact tuple cut" "artifact tuple CUT_SHA mismatch" \
  "$RUNNER" "${bad_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "artifact-tuple rejection"
[[ ! -e "$TMP/kalxas" && ! -e "$TMP/bitgongjakso" ]] \
  || fail "artifact rejection created output"

inside_args=("${common_args[@]}")
for index in "${!inside_args[@]}"; do
  [[ "${inside_args[$index]}" != "$TMP/kalxas" ]] \
    || inside_args[index]="$source_repository/output"
done
expect_failure "output inside source" "Kalxas output path is inside" \
  "$RUNNER" "${inside_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "source-contained-output rejection"

inside_artifact_args=("${common_args[@]}")
for index in "${!inside_artifact_args[@]}"; do
  [[ "${inside_artifact_args[$index]}" != "$TMP/kalxas" ]] \
    || inside_artifact_args[index]="$artifact_repository/output"
done
expect_failure "output inside artifact repository" \
  "Kalxas output path is inside the" \
  "$RUNNER" "${inside_artifact_args[@]}"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "artifact-contained-output rejection"

printf 'dirty\n' >"$source_repository/untracked"
expect_failure "dirty source" "source repository is not clean at CUT_SHA" \
  "$RUNNER" "${common_args[@]}"
rm "$source_repository/untracked"
assert_clean_repository_identity \
  "$source_repository" "$source_head_before" "$source_tree_before" \
  "dirty-source rejection"

[[ $(git -C "$protected_www" rev-parse HEAD) == "$www_head" \
  && -z $(git -C "$protected_www" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "protected www changed"
assert_no_rejected_runner_state
[[ -z $(find "$TMP" \( -name state.properties -o -name plan.properties \
  -o -iname '*archive*' -o -iname '*prune*' \) -print -quit) ]] \
  || fail "runner created rejected transaction/finalization state"

printf 'PASS: fresh-output idempotent local split runner\n'
