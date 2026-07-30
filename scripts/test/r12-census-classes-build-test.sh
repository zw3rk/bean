#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
HELPER_SOURCE="$ROOT/scripts/architecture/build-r12-census-classes.sh"
REFRESH_SOURCE="$ROOT/scripts/refresh-bean-supported-api.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-r12-classes-build-test.XXXXXX")
TMP=$(cd "$TMP" && pwd -P)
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

[[ -x "$HELPER_SOURCE" ]] \
  || fail "missing executable R12 census class helper: $HELPER_SOURCE"
[[ -x "$REFRESH_SOURCE" ]] \
  || fail "missing executable R12 census refresh: $REFRESH_SOURCE"
grep -Fq 'build-r12-census-classes.sh' "$REFRESH_SOURCE" \
  || fail "R12 refresh does not consume the validated census task domain"
grep -Fq -- '--emit-tasks' "$REFRESH_SOURCE" \
  || fail "R12 refresh does not request the validated census task list"
# The refresh source must expand this array at runtime; this assertion is intentionally literal.
# shellcheck disable=SC2016
grep -Fq '"${R12_CENSUS_TASKS[@]}"' "$REFRESH_SOURCE" \
  || fail "R12 refresh does not pass the validated census task list to Gradle"

repository="$TMP/repository"
mkdir -p "$repository/scripts/architecture" "$repository/config/architecture"
cp "$HELPER_SOURCE" "$repository/scripts/architecture/build-r12-census-classes.sh"
cp "$ROOT/config/architecture/r12-census-class-tasks.txt" \
  "$repository/config/architecture/r12-census-class-tasks.txt"
printf 'build/\n.gradle/\n' >"$repository/.gitignore"
git init -q "$repository"
git -C "$repository" config user.name "R12 classes fixture"
git -C "$repository" config user.email "r12-classes@example.invalid"
git -C "$repository" add .
git -C "$repository" -c commit.gpgsign=false commit -qm "fixture: add class helper"
source_sha=$(git -C "$repository" rev-parse HEAD)
helper="$repository/scripts/architecture/build-r12-census-classes.sh"

fake_gradle="$TMP/fake-gradle"
cat >"$fake_gradle" <<'GRADLE'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1-}" == --version ]]; then
  printf '%s\n' "$GRADLE_USER_HOME" >"$BEAN_TEST_VERSION_CACHE_CAPTURE"
  printf '%s\n' 'Gradle 9.4.1'
  exit 0
fi
printf '%s\t%s\n' "$GRADLE_USER_HOME" "$*" >>"$BEAN_TEST_GRADLE_CAPTURE"
mkdir -p "$GRADLE_USER_HOME"
project_dir=
previous=
for argument in "$@"; do
  if [[ "$previous" == --project-dir ]]; then
    project_dir=$argument
    break
  fi
  previous=$argument
done
[[ -n "$project_dir" ]] || exit 1
mkdir -p "$project_dir/build"
printf 'compiled before checker\n' >"$project_dir/build/r12-classes.marker"
GRADLE
chmod 0755 "$fake_gradle"

cache_parent="$TMP/caches"
mkdir "$cache_parent"
cache="$cache_parent/positive"
capture="$TMP/gradle.capture"
version_capture="$TMP/version-cache.capture"
export BEAN_TEST_GRADLE_CAPTURE="$capture"
export BEAN_TEST_VERSION_CACHE_CAPTURE="$version_capture"

"$helper" \
  --repository "$repository" \
  --source-sha "$source_sha" \
  --gradle-user-home "$cache" \
  --gradle "$fake_gradle" >"$TMP/positive.out"
grep -Fq 'PASS: built exact R12 census classes' "$TMP/positive.out" \
  || fail "class helper did not report success"
[[ -f "$repository/build/r12-classes.marker" ]] \
  || fail "class helper did not run Gradle"
[[ "$(wc -l <"$capture" | tr -d ' ')" == 1 ]] \
  || fail "class helper did not invoke Gradle exactly once"
expected_tasks=':bean-commons:classes :bean-index:classes :bean-wallet:classes :dex-pending:classes :kalxas-chain-adapter:classes :kalxas-chain-model:classes :node-app:classes :node-diagnostics:classes :node-ops-forge:classes :node-ops-perf:classes :node-ops-tools:classes :relay-app:classes :relay-runtime:classes :sentry-agent:classes :sentry-coordinator:classes :sentry-domain:classes :sentry-enricher:classes :sentry-event:classes :sentry-forktracker:classes :sentry-ingest:classes :sentry-protocol:classes :sentry-spool:classes :sentry-validator:classes :tx-fuzzer:classes'
expected_args="--project-dir $repository --no-daemon --no-build-cache --rerun-tasks --refresh-dependencies --dependency-verification strict --max-workers=1 --console=plain $expected_tasks"
[[ "$(<"$capture")" == "$cache"$'\t'"$expected_args" ]] \
  || fail "class helper Gradle invocation differs from the exact task/flag list"
[[ "$(<"$version_capture")" == "$cache" ]] \
  || fail "Gradle version check escaped the exact dedicated user home"
"$helper" \
  --repository "$repository" \
  --source-sha "$source_sha" \
  --emit-tasks >"$TMP/emitted-tasks"
cmp -s "$repository/config/architecture/r12-census-class-tasks.txt" \
  "$TMP/emitted-tasks" \
  || fail "class helper did not emit the exact committed task domain"
for kalxas_task in \
  :kalxas-chain-adapter:classes \
  :kalxas-chain-model:classes; do
  grep -Fxq -- "$kalxas_task" "$TMP/emitted-tasks" \
    || fail "emitted census task domain omitted $kalxas_task"
done

cp "$ROOT/config/architecture/r12-census-class-tasks.txt" \
  "$repository/config/architecture/r12-census-class-tasks.txt"
grep -v '^:kalxas-chain-model:classes$' \
  "$repository/config/architecture/r12-census-class-tasks.txt" \
  >"$TMP/short-task-manifest"
mv "$TMP/short-task-manifest" \
  "$repository/config/architecture/r12-census-class-tasks.txt"
git -C "$repository" add config/architecture/r12-census-class-tasks.txt
git -C "$repository" -c commit.gpgsign=false commit -qm \
  "fixture: shorten census task domain"
short_source_sha=$(git -C "$repository" rev-parse HEAD)
expect_failure "short task domain" \
  "task manifest must contain exactly 24 tasks" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$short_source_sha" \
  --emit-tasks

cp "$ROOT/config/architecture/r12-census-class-tasks.txt" \
  "$repository/config/architecture/r12-census-class-tasks.txt"
perl -0pi -e \
  's/^:kalxas-chain-model:classes$/:kalxas-chain-replacement:classes/m' \
  "$repository/config/architecture/r12-census-class-tasks.txt"
git -C "$repository" add config/architecture/r12-census-class-tasks.txt
git -C "$repository" -c commit.gpgsign=false commit -qm \
  "fixture: replace one required census task"
omitted_source_sha=$(git -C "$repository" rev-parse HEAD)
expect_failure "omitted required task" \
  "task manifest differs from the exact 24-project census domain" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$omitted_source_sha" \
  --emit-tasks

cp "$ROOT/config/architecture/r12-census-class-tasks.txt" \
  "$repository/config/architecture/r12-census-class-tasks.txt"
perl -0pi -e \
  's/^:kalxas-chain-model:classes$/:kalxas-chain-adapter:classes/m' \
  "$repository/config/architecture/r12-census-class-tasks.txt"
git -C "$repository" add config/architecture/r12-census-class-tasks.txt
git -C "$repository" -c commit.gpgsign=false commit -qm \
  "fixture: repeat one census task"
duplicate_source_sha=$(git -C "$repository" rev-parse HEAD)
expect_failure "duplicate task" "task manifest repeats a task" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$duplicate_source_sha" \
  --emit-tasks

cp "$ROOT/config/architecture/r12-census-class-tasks.txt" \
  "$repository/config/architecture/r12-census-class-tasks.txt"
git -C "$repository" add config/architecture/r12-census-class-tasks.txt
git -C "$repository" -c commit.gpgsign=false commit -qm \
  "fixture: restore exact census task domain"
source_sha=$(git -C "$repository" rev-parse HEAD)

existing_cache="$cache_parent/existing"
mkdir "$existing_cache"
expect_failure "existing cache" "Gradle user home must be absent" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$source_sha" \
  --gradle-user-home "$existing_cache" \
  --gradle "$fake_gradle"

wrong_gradle="$TMP/wrong-gradle"
sed 's/Gradle 9[.]4[.]1/Gradle 9.4.0/' "$fake_gradle" >"$wrong_gradle"
chmod 0755 "$wrong_gradle"
expect_failure "wrong Gradle" "Gradle version must be exactly 9.4.1" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$source_sha" \
  --gradle-user-home "$cache_parent/wrong-version" \
  --gradle "$wrong_gradle"

printf 'dirty\n' >"$repository/untracked"
expect_failure "dirty source" "repository must be clean" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$source_sha" \
  --gradle-user-home "$cache_parent/dirty" \
  --gradle "$fake_gradle"
rm "$repository/untracked"

expect_failure "cache under source" "Gradle user home must be outside the repository" \
  "$helper" \
  --repository "$repository" \
  --source-sha "$source_sha" \
  --gradle-user-home "$repository/cache" \
  --gradle "$fake_gradle"

printf 'PASS: R12 census class build helper fixtures\n'
