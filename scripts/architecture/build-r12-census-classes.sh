#!/usr/bin/env bash
# Build the exact class set consumed by the normal, non-refresh R12 census checker.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
source_sha=
gradle_user_home=
gradle=
emit_tasks=0

usage() {
  cat <<'USAGE'
Usage: build-r12-census-classes.sh \
  --repository CLEAN_GIT_TOP \
  --source-sha FULL_SHA \
  --gradle-user-home ABSENT_ABSOLUTE_DIRECTORY \
  --gradle ABSOLUTE_GRADLE_EXECUTABLE

       build-r12-census-classes.sh \
  --repository CLEAN_GIT_TOP \
  --source-sha FULL_SHA \
  --emit-tasks
USAGE
}

fail() {
  printf 'build-r12-census-classes: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --gradle-user-home) shift; gradle_user_home=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    --emit-tasks) emit_tasks=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      fail "unknown option: $1"
      ;;
  esac
  shift
done

[[ "$source_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "source SHA must be one full lowercase commit"

canonical_existing_directory() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_git_top_level() {
  local path=$1
  local label=$2
  path=$(canonical_existing_directory "$path" "$label")
  local top
  top=$(git -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label must be a readable Git worktree"
  top=$(cd "$top" && pwd -P)
  [[ "$path" == "$top" ]] || fail "$label must name its true Git top-level"
  printf '%s\n' "$path"
}

canonical_absent_directory() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ ! -e "$path" && ! -L "$path" ]] || fail "$label must be absent"
  local name parent physical_parent
  name=${path##*/}
  parent=${path%/*}
  [[ -n "$name" && "$name" != "." && "$name" != ".." && "$parent" != "$path" ]] \
    || fail "$label has an unsafe leaf name"
  [[ -d "$parent" && ! -L "$parent" ]] \
    || fail "$label parent must be an existing non-symlink directory"
  physical_parent=$(cd "$parent" && pwd -P)
  [[ "$path" == "$physical_parent/$name" ]] || fail "$label must be canonical"
  printf '%s\n' "$path"
}

canonical_executable() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ -f "$path" && -x "$path" && ! -L "$path" ]] \
    || fail "$label must be one executable non-symlink regular file"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  parent=$(cd "$parent" && pwd -P)
  physical="$parent/$name"
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

assert_exact_clean_source() {
  local source=$1
  local label=$2
  [[ "$(git -C "$source" rev-parse --verify "HEAD^{commit}" 2>/dev/null)" == \
    "$source_sha" ]] || fail "$label HEAD differs from source SHA"
  [[ -z $(git -C "$source" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "$label must be clean"
}

ROOT=$(canonical_git_top_level "$ROOT" "helper script root")
repository=$(canonical_git_top_level "$repository" "repository")
[[ "$ROOT" == "$repository" ]] \
  || fail "helper must execute from the exact repository being compiled"
assert_exact_clean_source "$ROOT" "repository"

task_manifest="$repository/config/architecture/r12-census-class-tasks.txt"
[[ -f "$task_manifest" && ! -L "$task_manifest" ]] \
  || fail "committed R12 census task manifest is unavailable"
LC_ALL=C perl -0777 -e '
  my $bytes = <>;
  exit 1
    if !defined($bytes)
      || $bytes !~ /\n\z/
      || $bytes =~ /\n\n\z/
      || $bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/;
' "$task_manifest" || fail "committed R12 census task manifest is malformed"
tasks=()
while IFS= read -r task; do
  [[ "$task" =~ ^:[a-z0-9][a-z0-9-]*:classes$ ]] \
    || fail "committed R12 census task manifest contains an invalid task"
  tasks+=("$task")
done <"$task_manifest"
expected_tasks=(
  :bean-commons:classes
  :bean-index:classes
  :bean-wallet:classes
  :dex-pending:classes
  :kalxas-chain-adapter:classes
  :kalxas-chain-model:classes
  :node-app:classes
  :node-diagnostics:classes
  :node-ops-forge:classes
  :node-ops-perf:classes
  :node-ops-tools:classes
  :relay-app:classes
  :relay-runtime:classes
  :sentry-agent:classes
  :sentry-coordinator:classes
  :sentry-domain:classes
  :sentry-enricher:classes
  :sentry-event:classes
  :sentry-forktracker:classes
  :sentry-ingest:classes
  :sentry-protocol:classes
  :sentry-spool:classes
  :sentry-validator:classes
  :tx-fuzzer:classes
)
[[ "${#tasks[@]}" -eq 24 ]] \
  || fail "committed R12 census task manifest must contain exactly 24 tasks"
[[ "$(printf '%s\n' "${tasks[@]}" | LC_ALL=C sort -u | wc -l | tr -d ' ')" \
  -eq 24 ]] || fail "committed R12 census task manifest repeats a task"
for ((task_index = 0; task_index < 24; ++task_index)); do
  [[ "${tasks[$task_index]}" == "${expected_tasks[$task_index]}" ]] \
    || fail "committed R12 census task manifest differs from the exact 24-project census domain"
done

if ((emit_tasks)); then
  [[ -z "$gradle_user_home$gradle" ]] \
    || fail "--emit-tasks cannot be combined with Gradle build options"
  printf '%s\n' "${tasks[@]}"
  exit 0
fi

gradle_user_home=$(
  canonical_absent_directory "$gradle_user_home" "Gradle user home"
)
case "$gradle_user_home" in
  "$repository"|"$repository"/*)
    fail "Gradle user home must be outside the repository"
    ;;
esac
gradle=$(canonical_executable "$gradle" "Gradle executable")

version_count=$(
  GRADLE_USER_HOME="$gradle_user_home" "$gradle" --version \
    | grep -c '^Gradle 9[.]4[.]1$' || true
)
[[ "$version_count" -eq 1 ]] || fail "Gradle version must be exactly 9.4.1"

GRADLE_USER_HOME="$gradle_user_home" \
  "$gradle" \
    --project-dir "$repository" \
    --no-daemon \
    --no-build-cache \
    --rerun-tasks \
    --refresh-dependencies \
    --dependency-verification strict \
    --max-workers=1 \
    --console=plain \
    "${tasks[@]}"

[[ -d "$gradle_user_home" && ! -L "$gradle_user_home" \
  && "$(cd "$gradle_user_home" && pwd -P)" == "$gradle_user_home" ]] \
  || fail "Gradle did not use the exact absent user home"
assert_exact_clean_source "$repository" "repository"
printf 'PASS: built exact R12 census classes at %s\n' "$source_sha"
