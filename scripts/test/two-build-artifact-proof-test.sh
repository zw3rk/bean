#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
COORDINATOR_SOURCE="$ROOT/scripts/architecture/run-two-build-artifact-proof.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-two-build-artifact-proof-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
trap 'rm -rf "$TMP"' EXIT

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
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

[[ -x "$COORDINATOR_SOURCE" ]] || fail "missing executable coordinator: $COORDINATOR_SOURCE"

fixture="$TMP/coordinator-root"
mkdir -p "$fixture/scripts/architecture" "$fixture/scripts"
cp "$COORDINATOR_SOURCE" "$fixture/scripts/architecture/run-two-build-artifact-proof.sh"

cat >"$fixture/scripts/stage-local-artifact-repository.sh" <<'FAKE_STAGER'
#!/usr/bin/env bash
set -euo pipefail

source_sha=
output=
gradle=
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
while (($#)); do
  case "$1" in
    --source-sha) shift; source_sha=${1-} ;;
    --output) shift; output=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    *) printf 'fake stager: unexpected argument: %s\n' "$1" >&2; exit 2 ;;
  esac
  shift
done

[[ "$source_sha" == "$(git -C "$root" rev-parse HEAD)" ]] || {
  printf 'fake stager: source SHA mismatch\n' >&2
  exit 1
}
[[ -n "$output" && ! -e "$output" && ! -L "$output" ]] || {
  printf 'fake stager: output was not absent\n' >&2
  exit 1
}
[[ -n "${GRADLE_USER_HOME-}" && ! -e "$GRADLE_USER_HOME" && ! -L "$GRADLE_USER_HOME" ]] || {
  printf 'fake stager: Gradle cache was not cold\n' >&2
  exit 1
}
"$gradle" synthetic-publish
mkdir -p "$GRADLE_USER_HOME" "$output"
printf 'byte-identical synthetic artifact\n' >"$output/artifact.bin"
printf '%s\t%s\t%s\t%s\n' "$root" "$source_sha" "$output" "$GRADLE_USER_HOME" \
  >>"$BEAN_TEST_STAGER_CAPTURE"
FAKE_STAGER
chmod 0755 "$fixture/scripts/stage-local-artifact-repository.sh"

cat >"$fixture/scripts/verify-local-artifact-repository.sh" <<'FAKE_VERIFIER'
#!/usr/bin/env bash
set -euo pipefail

source_repository=
source_sha=
compare_repository=
tuple_output=
repository=
while (($#)); do
  case "$1" in
    --source-repository) shift; source_repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --compare-repository) shift; compare_repository=${1-} ;;
    --tuple-output) shift; tuple_output=${1-} ;;
    -*) printf 'fake verifier: unexpected argument: %s\n' "$1" >&2; exit 2 ;;
    *)
      [[ -z "$repository" ]] || {
        printf 'fake verifier: repeated repository\n' >&2
        exit 2
      }
      repository=$1
      ;;
  esac
  shift
done

[[ "$source_repository" == "$BEAN_TEST_EXPECTED_SOURCE" ]] || {
  printf 'fake verifier: wrong source repository\n' >&2
  exit 1
}
[[ "$source_sha" == "$BEAN_TEST_EXPECTED_SHA" ]] || {
  printf 'fake verifier: wrong source SHA\n' >&2
  exit 1
}
[[ "$repository" == "$BEAN_TEST_EXPECTED_FIRST_REPOSITORY" ]] || {
  printf 'fake verifier: wrong first repository\n' >&2
  exit 1
}
[[ "$compare_repository" == "$BEAN_TEST_EXPECTED_SECOND_REPOSITORY" ]] || {
  printf 'fake verifier: wrong comparison repository\n' >&2
  exit 1
}
[[ "$tuple_output" == "$BEAN_TEST_EXPECTED_TUPLE" ]] || {
  printf 'fake verifier: wrong tuple output\n' >&2
  exit 1
}
cmp -s "$repository/artifact.bin" "$compare_repository/artifact.bin" || {
  printf 'fake verifier: repositories differ\n' >&2
  exit 1
}
tree_sha=$(
  (
    cd "$repository"
    find . -type f -print0 \
      | LC_ALL=C sort -z \
      | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
)
{
  printf 'format=bean-local-split-artifact-tuple-v1\n'
  printf 'cut_sha=%s\n' "$source_sha"
  printf 'version=0.1.0-cut.%s\n' "${source_sha:0:12}"
  printf 'ledger_sha256=%064d\n' 0
  printf 'repository_tree_sha256=%s\n' "$tree_sha"
} >"$tuple_output"
chmod 0400 "$tuple_output"
printf '%s\t%s\t%s\t%s\t%s\n' \
  "$source_repository" "$source_sha" "$repository" "$compare_repository" "$tuple_output" \
  >>"$BEAN_TEST_VERIFIER_CAPTURE"
FAKE_VERIFIER
chmod 0755 "$fixture/scripts/verify-local-artifact-repository.sh"

git init -q "$fixture"
git -C "$fixture" config user.name "Two-build artifact fixture"
git -C "$fixture" config user.email "two-build-artifact@example.invalid"
git -C "$fixture" add scripts
git -C "$fixture" -c commit.gpgsign=false commit -qm "fixture: add proof doubles"

source_repository="$TMP/source-repository"
git clone -q --shared "$fixture" "$source_repository"
source_sha=$(git -C "$source_repository" rev-parse HEAD)
coordinator="$fixture/scripts/architecture/run-two-build-artifact-proof.sh"

fake_gradle="$TMP/fake-gradle"
cat >"$fake_gradle" <<'FAKE_GRADLE'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1-}" == --version ]]; then
  printf '%s\n' "$GRADLE_USER_HOME" >"$BEAN_TEST_GRADLE_VERSION_CAPTURE"
  [[ -d "$GRADLE_USER_HOME" && ! -L "$GRADLE_USER_HOME" ]] || exit 1
  printf 'Gradle 9.4.1\n'
  exit 0
fi
printf '%s\t%s\n' "$GRADLE_USER_HOME" "$*" >>"$BEAN_TEST_GRADLE_CAPTURE"
FAKE_GRADLE
chmod 0755 "$fake_gradle"

mkdir "$TMP/checkouts" "$TMP/outputs" "$TMP/caches" "$TMP/tuples" \
  "$TMP/noncanonical-parent"
first_source_checkout="$TMP/checkouts/first"
second_source_checkout="$TMP/checkouts/second"
first_repository="$TMP/outputs/first"
second_repository="$TMP/outputs/second"
first_cache="$TMP/caches/first"
second_cache="$TMP/caches/second"
version_cache="$TMP/caches/version"
tuple_output="$TMP/tuples/exact.properties"
proof_output="$TMP/tuples/two-build-proof.properties"
stager_capture="$TMP/stager.capture"
verifier_capture="$TMP/verifier.capture"
gradle_capture="$TMP/gradle.capture"
gradle_version_capture="$TMP/gradle-version.capture"

export BEAN_TEST_STAGER_CAPTURE="$stager_capture"
export BEAN_TEST_VERIFIER_CAPTURE="$verifier_capture"
export BEAN_TEST_GRADLE_CAPTURE="$gradle_capture"
export BEAN_TEST_GRADLE_VERSION_CAPTURE="$gradle_version_capture"
export BEAN_TEST_EXPECTED_SOURCE="$first_source_checkout"
export BEAN_TEST_EXPECTED_SHA="$source_sha"
export BEAN_TEST_EXPECTED_FIRST_REPOSITORY="$first_repository"
export BEAN_TEST_EXPECTED_SECOND_REPOSITORY="$second_repository"
export BEAN_TEST_EXPECTED_TUPLE="$tuple_output"

common=(
  --source-repository "$source_repository"
  --source-sha "$source_sha"
  --first-source-checkout "$first_source_checkout"
  --second-source-checkout "$second_source_checkout"
  --first-repository "$first_repository"
  --second-repository "$second_repository"
  --first-gradle-cache "$first_cache"
  --second-gradle-cache "$second_cache"
  --gradle-version-cache "$version_cache"
  --tuple-output "$tuple_output"
  --proof-output "$proof_output"
  --gradle "$fake_gradle"
)

"$coordinator" "${common[@]}" >"$TMP/positive.out"
assert_contains "positive run" "$(cat "$TMP/positive.out")" \
  "PASS: two cold artifact builds are byte-identical"
[[ -d "$first_repository" && -d "$second_repository" ]] \
  || fail "positive run did not create both repositories"
[[ -d "$first_source_checkout/.git" && -d "$second_source_checkout/.git" ]] \
  || fail "positive run did not create both independent source checkouts"
[[ ! -e "$first_source_checkout/.git/objects/info/alternates" \
  && ! -e "$second_source_checkout/.git/objects/info/alternates" ]] \
  || fail "source checkouts use forbidden object alternates"
[[ -d "$first_cache" && -d "$second_cache" ]] \
  || fail "positive run did not use both cold Gradle caches"
[[ -d "$version_cache" ]] \
  || fail "positive run did not use the dedicated Gradle version cache"
[[ -f "$tuple_output" ]] || fail "positive run did not create the exact tuple"
[[ -f "$proof_output" ]] || fail "positive run did not create the two-build proof"
expected_tuple_sha=$(shasum -a 256 "$tuple_output" | awk '{print $1}')
expected_tree_sha=$(awk -F= '$1 == "repository_tree_sha256" { print $2 }' "$tuple_output")
first_repository_identity=$(
  if stat -c '%d:%i' "$first_repository" >/dev/null 2>&1; then
    stat -c '%d:%i' "$first_repository"
  else
    stat -f '%d:%i' "$first_repository"
  fi
)
second_repository_identity=$(
  if stat -c '%d:%i' "$second_repository" >/dev/null 2>&1; then
    stat -c '%d:%i' "$second_repository"
  else
    stat -f '%d:%i' "$second_repository"
  fi
)
first_cache_identity=$(
  if stat -c '%d:%i' "$first_cache" >/dev/null 2>&1; then
    stat -c '%d:%i' "$first_cache"
  else
    stat -f '%d:%i' "$first_cache"
  fi
)
second_cache_identity=$(
  if stat -c '%d:%i' "$second_cache" >/dev/null 2>&1; then
    stat -c '%d:%i' "$second_cache"
  else
    stat -f '%d:%i' "$second_cache"
  fi
)
version_cache_identity=$(
  if stat -c '%d:%i' "$version_cache" >/dev/null 2>&1; then
    stat -c '%d:%i' "$version_cache"
  else
    stat -f '%d:%i' "$version_cache"
  fi
)
first_source_identity=$(
  if stat -c '%d:%i' "$first_source_checkout" >/dev/null 2>&1; then
    stat -c '%d:%i' "$first_source_checkout"
  else
    stat -f '%d:%i' "$first_source_checkout"
  fi
)
second_source_identity=$(
  if stat -c '%d:%i' "$second_source_checkout" >/dev/null 2>&1; then
    stat -c '%d:%i' "$second_source_checkout"
  else
    stat -f '%d:%i' "$second_source_checkout"
  fi
)
source_tree=$(git -C "$source_repository" rev-parse "$source_sha^{tree}")
stager_sha=$(shasum -a 256 \
  "$source_repository/scripts/stage-local-artifact-repository.sh" | awk '{print $1}')
verifier_sha=$(shasum -a 256 \
  "$fixture/scripts/verify-local-artifact-repository.sh" | awk '{print $1}')
coordinator_sha=$(shasum -a 256 "$coordinator" | awk '{print $1}')
gradle_sha=$(shasum -a 256 "$fake_gradle" | awk '{print $1}')
expected_proof=$(
  printf '%s\n' \
    'format=bean-two-build-artifact-proof-v1' \
    "cut_sha=$source_sha" \
    "version=0.1.0-cut.${source_sha:0:12}" \
    "artifact_tuple_sha256=$expected_tuple_sha" \
    "ledger_sha256=$(printf '%064d' 0)" \
    "repository_tree_sha256=$expected_tree_sha" \
    "source_git_tree_sha=$source_tree" \
    "artifact_stager_sha256=$stager_sha" \
    "artifact_verifier_sha256=$verifier_sha" \
    "coordinator_sha256=$coordinator_sha" \
    "gradle_executable=$fake_gradle" \
    "gradle_executable_sha256=$gradle_sha" \
    'gradle_version=9.4.1' \
    "gradle_version_cache=$version_cache" \
    "gradle_version_cache_identity=$version_cache_identity" \
    "first_source_checkout=$first_source_checkout" \
    "first_source_checkout_identity=$first_source_identity" \
    "first_source_checkout_head=$source_sha" \
    "first_source_checkout_tree=$source_tree" \
    "second_source_checkout=$second_source_checkout" \
    "second_source_checkout_identity=$second_source_identity" \
    "second_source_checkout_head=$source_sha" \
    "second_source_checkout_tree=$source_tree" \
    "first_repository=$first_repository" \
    "first_repository_identity=$first_repository_identity" \
    "first_repository_tree_sha256=$expected_tree_sha" \
    "second_repository=$second_repository" \
    "second_repository_identity=$second_repository_identity" \
    "second_repository_tree_sha256=$expected_tree_sha" \
    "first_gradle_cache=$first_cache" \
    "first_gradle_cache_identity=$first_cache_identity" \
    "second_gradle_cache=$second_cache" \
    "second_gradle_cache_identity=$second_cache_identity" \
    'build_count=2' \
    'source_checkout_mode=independent-no-local' \
    'gradle_cache_mode=distinct-absent' \
    'build_cache=disabled' \
    'rerun_tasks=required'
)
[[ "$(<"$proof_output")" == "$expected_proof" ]] \
  || fail "two-build proof differs from the exact schema"
[[ "$(wc -l <"$stager_capture" | tr -d ' ')" == 2 ]] \
  || fail "positive run did not invoke the stager exactly twice"
[[ "$(wc -l <"$verifier_capture" | tr -d ' ')" == 1 ]] \
  || fail "positive run did not invoke the verifier exactly once"
[[ "$(wc -l <"$gradle_capture" | tr -d ' ')" == 2 ]] \
  || fail "positive run did not invoke Gradle exactly twice"
[[ "$(<"$gradle_version_capture")" == "$version_cache" ]] \
  || fail "Gradle version check escaped its dedicated cache"
[[ "$(grep -Fc -- '--no-build-cache --rerun-tasks synthetic-publish' \
  "$gradle_capture")" == 2 ]] \
  || fail "both Gradle invocations did not enforce no-cache task reruns"
grep -Fq "$first_source_checkout"$'\t'"$source_sha"$'\t' "$stager_capture" \
  || fail "first build did not run from its independent source checkout"
grep -Fq "$second_source_checkout"$'\t'"$source_sha"$'\t' "$stager_capture" \
  || fail "second build did not run from its independent source checkout"
grep -Fq "$first_cache"$'\t' "$gradle_capture" \
  || fail "first build did not use the first cold cache"
grep -Fq "$second_cache"$'\t' "$gradle_capture" \
  || fail "second build did not use the second cold cache"
[[ -z "$(git -C "$fixture" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "coordinator mutated its script root"
[[ -z "$(git -C "$source_repository" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "coordinator mutated the source repository"

negative_output_one="$TMP/outputs/negative-one"
negative_output_two="$TMP/outputs/negative-two"
negative_cache_one="$TMP/caches/negative-one"
negative_cache_two="$TMP/caches/negative-two"
negative_version_cache="$TMP/caches/negative-version"
negative_tuple="$TMP/tuples/negative.properties"
negative_proof="$TMP/tuples/negative-proof.properties"
negative_first_checkout="$TMP/checkouts/negative-first"
negative_second_checkout="$TMP/checkouts/negative-second"
negative_common=(
  --source-repository "$source_repository"
  --source-sha "$source_sha"
  --first-source-checkout "$negative_first_checkout"
  --second-source-checkout "$negative_second_checkout"
  --first-repository "$negative_output_one"
  --second-repository "$negative_output_two"
  --first-gradle-cache "$negative_cache_one"
  --second-gradle-cache "$negative_cache_two"
  --gradle-version-cache "$negative_version_cache"
  --tuple-output "$negative_tuple"
  --proof-output "$negative_proof"
  --gradle "$fake_gradle"
)

expect_failure "source subdirectory" "source repository must name its Git top-level" \
  "$coordinator" "${negative_common[@]/$source_repository/$source_repository/scripts}"

printf 'dirty\n' >"$source_repository/untracked"
expect_failure "dirty source" "source repository must be clean" \
  "$coordinator" "${negative_common[@]}"
rm "$source_repository/untracked"

expect_failure "wrong source SHA" "script root HEAD does not equal source SHA" \
  "$coordinator" "${negative_common[@]/$source_sha/0000000000000000000000000000000000000000}"

expect_failure "relative repository" "first repository must be absolute" \
  "$coordinator" "${negative_common[@]/$negative_output_one/relative-repository}"

expect_failure "repository below source" "proof paths must be outside source repositories" \
  "$coordinator" "${negative_common[@]/$negative_output_one/$source_repository/forbidden}"

expect_failure "same repository" "proof paths must be pairwise disjoint" \
  "$coordinator" "${negative_common[@]/$negative_output_two/$negative_output_one}"

expect_failure "checkout/repository collision" "proof paths must be pairwise disjoint" \
  "$coordinator" "${negative_common[@]/$negative_first_checkout/$negative_output_one}"

expect_failure "repository/cache collision" "proof paths must be pairwise disjoint" \
  "$coordinator" "${negative_common[@]/$negative_cache_one/$negative_output_one}"

expect_failure "version/build cache collision" "proof paths must be pairwise disjoint" \
  "$coordinator" "${negative_common[@]/$negative_version_cache/$negative_cache_one}"

expect_failure "repository/tuple collision" "proof paths must be pairwise disjoint" \
  "$coordinator" "${negative_common[@]/$negative_tuple/$negative_output_one}"

expect_failure "tuple/proof collision" "proof paths must be pairwise disjoint" \
  "$coordinator" "${negative_common[@]/$negative_proof/$negative_tuple}"

mkdir "$negative_cache_one"
expect_failure "existing cache" "first Gradle cache must be absent" \
  "$coordinator" "${negative_common[@]}"
rmdir "$negative_cache_one"

mkdir "$negative_version_cache"
expect_failure "existing version cache" "Gradle version cache must be absent" \
  "$coordinator" "${negative_common[@]}"
rmdir "$negative_version_cache"

wrong_gradle="$TMP/wrong-gradle"
sed 's/Gradle 9[.]4[.]1/Gradle 9.4.0/' "$fake_gradle" >"$wrong_gradle"
chmod 0755 "$wrong_gradle"
expect_failure "wrong Gradle version" "Gradle version must be exactly 9.4.1" \
  "$coordinator" "${negative_common[@]/$fake_gradle/$wrong_gradle}"
rmdir "$negative_version_cache"

existing_checkout="$TMP/checkouts/existing"
mkdir "$existing_checkout"
expect_failure "existing checkout" "first source checkout must be absent" \
  "$coordinator" "${negative_common[@]/$negative_first_checkout/$existing_checkout}"

mkdir "$negative_output_one"
expect_failure "existing repository" "first repository must be absent" \
  "$coordinator" "${negative_common[@]}"
rmdir "$negative_output_one"

printf 'existing\n' >"$negative_tuple"
expect_failure "existing tuple" "tuple output must be absent" \
  "$coordinator" "${negative_common[@]}"
rm "$negative_tuple"

expect_failure "missing parent" "first repository parent must exist" \
  "$coordinator" \
  "${negative_common[@]/$negative_output_one/$TMP/missing-parent/repository}"

expect_failure "noncanonical path" "first repository must be canonical" \
  "$coordinator" \
  "${negative_common[@]/$negative_output_one/$TMP/noncanonical-parent/../noncanonical}"

ln -s "$TMP/outputs" "$TMP/symlink-parent"
expect_failure "symlink parent" "first repository parent must not be a symlink" \
  "$coordinator" "${negative_common[@]/$negative_output_one/$TMP/symlink-parent/output}"

[[ ! -e "$negative_output_one" && ! -e "$negative_output_two" ]] \
  || fail "preflight negatives created an output repository"
[[ ! -e "$negative_cache_one" && ! -e "$negative_cache_two" \
  && ! -e "$negative_version_cache" ]] \
  || fail "preflight negatives created a Gradle cache"
[[ ! -e "$negative_tuple" ]] || fail "preflight negatives created a tuple"

printf 'PASS: two-build artifact proof coordinator fixtures\n'
