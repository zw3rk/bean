#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
RUNNER="$ROOT/scripts/architecture/run-local-three-owner-split.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-idempotent-split-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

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
  && "$3" == --require-remediated && -d "$4" ]] || {
  printf 'fixture supported API gate requires strict R12 with no waiver\n' >&2
  exit 1
}
printf '%s\t%s\n' "${0##*/}" "$*" >>"${BEAN_SPLIT_TEST_GATE_LOG:?}"
GATE
  chmod +x "$path"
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
cat >"$output/Makefile" <<'MAKE'
.PHONY: policy-check cut-cold-check
policy-check:
	@test -f LICENSE
	@test -f NOTICE
	@test -f config/license-header.txt
cut-cold-check: policy-check
	@test -n "$$ZW3RK_ARTIFACT_REPOSITORY_URI"
	@test -n "$$ZW3RK_ARTIFACT_VERSION"
	@test -n "$$ZW3RK_ARTIFACT_LEDGER_SHA256"
	@test -n "$$GRADLE_USER_HOME"
	@test ! -e "$$GRADLE_USER_HOME"
	@printf '%s\t%s\n' "$(CURDIR)" "$$GRADLE_USER_HOME" \
	  >>"$$BEAN_SPLIT_TEST_COLD_LOG"
	@mkdir "$$GRADLE_USER_HOME"
MAKE
git -C "$output" add -A
GIT_AUTHOR_NAME='Split fixture' \
GIT_AUTHOR_EMAIL='split-fixture@example.invalid' \
GIT_AUTHOR_DATE=2026-07-30T00:00:00Z \
GIT_COMMITTER_NAME='Split fixture' \
GIT_COMMITTER_EMAIL='split-fixture@example.invalid' \
GIT_COMMITTER_DATE=2026-07-30T00:00:00Z \
  git -C "$output" -c commit.gpgsign=false commit -qm "fixture: filter $owner"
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
commit_all "$source_repository" "fixture: complete source closure"
cut_sha=$(git -C "$source_repository" rev-parse HEAD)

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
  printf 'version=0.1.0-cut.%s\n' "${cut_sha:0:12}"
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

"$RUNNER" "${common_args[@]}"
[[ $(wc -l <"$gate_log" | tr -d ' ') == 8 ]] \
  || fail "runner did not execute all eight strict source gates"
physical_source=$(cd "$source_repository" && pwd -P)
grep -Fxq $'check-bean-supported-api.sh\t--epoch R12 --require-remediated '"$physical_source" \
  "$gate_log" || fail "supported API gate was not strict and waiver-free"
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
  [[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$owner output is dirty"
  [[ -z $(git -C "$repository" remote) ]] \
    || fail "$owner output retained a remote"
done

first_kalxas_head=$(git -C "$TMP/kalxas" rev-parse HEAD)
first_bitgong_head=$(git -C "$TMP/bitgongjakso" rev-parse HEAD)
cp "$TMP/kalxas.evidence/tuple.properties" "$TMP/kalxas.tuple.first"
cp "$TMP/bitgongjakso.evidence/tuple.properties" "$TMP/bitgong.tuple.first"

expect_failure "existing output" "output already exists" \
  "$RUNNER" "${common_args[@]}"

rm -rf \
  "$TMP/kalxas" "$TMP/kalxas.evidence" \
  "$TMP/bitgongjakso" "$TMP/bitgongjakso.evidence"
: >"$gate_log"
: >"$cold_log"
"$RUNNER" "${common_args[@]}"
[[ $(git -C "$TMP/kalxas" rev-parse HEAD) == "$first_kalxas_head" ]] \
  || fail "Kalxas delete-and-rerun HEAD differs"
[[ $(git -C "$TMP/bitgongjakso" rev-parse HEAD) == "$first_bitgong_head" ]] \
  || fail "Bitgongjakso delete-and-rerun HEAD differs"
cmp "$TMP/kalxas.tuple.first" "$TMP/kalxas.evidence/tuple.properties" \
  || fail "Kalxas delete-and-rerun evidence differs"
cmp "$TMP/bitgong.tuple.first" \
  "$TMP/bitgongjakso.evidence/tuple.properties" \
  || fail "Bitgongjakso delete-and-rerun evidence differs"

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
[[ ! -e "$TMP/kalxas" && ! -e "$TMP/bitgongjakso" ]] \
  || fail "artifact rejection created output"

inside_args=("${common_args[@]}")
for index in "${!inside_args[@]}"; do
  [[ "${inside_args[$index]}" != "$TMP/kalxas" ]] \
    || inside_args[index]="$source_repository/output"
done
expect_failure "output inside source" "Kalxas output path is inside" \
  "$RUNNER" "${inside_args[@]}"

printf 'dirty\n' >"$source_repository/untracked"
expect_failure "dirty source" "source repository is not clean at CUT_SHA" \
  "$RUNNER" "${common_args[@]}"
rm "$source_repository/untracked"

[[ $(git -C "$protected_www" rev-parse HEAD) == "$www_head" \
  && -z $(git -C "$protected_www" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "protected www changed"
[[ -z $(find "$TMP" \( -name state.properties -o -name plan.properties \
  -o -iname '*archive*' -o -iname '*prune*' \) -print -quit) ]] \
  || fail "runner created rejected transaction/finalization state"

printf 'PASS: fresh-output idempotent local split runner\n'
