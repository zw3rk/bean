#!/usr/bin/env bash
# Run two cold artifact builds and bind their byte-identical repositories into one exact tuple.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
SOURCE_REPOSITORY=
SOURCE_SHA=
FIRST_REPOSITORY=
SECOND_REPOSITORY=
FIRST_GRADLE_CACHE=
SECOND_GRADLE_CACHE=
TUPLE_OUTPUT=
GRADLE=

usage() {
  printf '%s\n' \
    'usage: scripts/architecture/run-two-build-artifact-proof.sh' \
    '       --source-repository ABSOLUTE_CLEAN_GIT_TOP_LEVEL --source-sha COMMIT' \
    '       --first-repository ABSOLUTE_ABSENT_DIRECTORY' \
    '       --second-repository ABSOLUTE_ABSENT_DIRECTORY' \
    '       --first-gradle-cache ABSOLUTE_ABSENT_DIRECTORY' \
    '       --second-gradle-cache ABSOLUTE_ABSENT_DIRECTORY' \
    '       --tuple-output ABSOLUTE_ABSENT_FILE --gradle ABSOLUTE_EXECUTABLE'
}

while (($#)); do
  case "$1" in
    --source-repository)
      shift
      SOURCE_REPOSITORY=${1-}
      ;;
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --first-repository)
      shift
      FIRST_REPOSITORY=${1-}
      ;;
    --second-repository)
      shift
      SECOND_REPOSITORY=${1-}
      ;;
    --first-gradle-cache)
      shift
      FIRST_GRADLE_CACHE=${1-}
      ;;
    --second-gradle-cache)
      shift
      SECOND_GRADLE_CACHE=${1-}
      ;;
    --tuple-output)
      shift
      TUPLE_OUTPUT=${1-}
      ;;
    --gradle)
      shift
      GRADLE=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

canonical_existing_directory() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ -d "$path" ]] || fail "$label must be an existing directory"
  [[ ! -L "$path" ]] || fail "$label must not be a symlink"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_git_top_level() {
  local path=$1
  local label=$2
  path=$(canonical_existing_directory "$path" "$label")
  local top_level
  top_level=$(git -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
  top_level=$(cd "$top_level" && pwd -P)
  [[ "$path" == "$top_level" ]] || fail "$label must name its Git top-level"
  printf '%s\n' "$path"
}

canonical_absent_path() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ ! -e "$path" && ! -L "$path" ]] || fail "$label must be absent"
  local name parent physical_parent canonical
  name=${path##*/}
  parent=${path%/*}
  [[ "$parent" != "$path" && -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "$label has an unsafe leaf name"
  [[ -d "$parent" ]] || fail "$label parent must exist"
  [[ ! -L "$parent" ]] || fail "$label parent must not be a symlink"
  physical_parent=$(cd "$parent" && pwd -P)
  canonical="$physical_parent/$name"
  [[ "$path" == "$canonical" ]] || fail "$label must be canonical"
  printf '%s\n' "$canonical"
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

assert_clean_exact_source() {
  local repository=$1
  local label=$2
  local head
  head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || fail "$label has no readable HEAD"
  [[ "$head" == "$SOURCE_SHA" ]] || fail "$label HEAD does not equal source SHA"
  [[ -z "$(git -C "$repository" status --porcelain=v1 --untracked-files=all)" ]] \
    || fail "$label must be clean"
}

assert_existing_canonical_directory() {
  local path=$1
  local label=$2
  [[ -d "$path" && ! -L "$path" ]] || fail "$label was not created as a regular directory"
  [[ "$(cd "$path" && pwd -P)" == "$path" ]] || fail "$label is not canonical after creation"
}

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"

ROOT=$(canonical_git_top_level "$ROOT" "script root")
assert_clean_exact_source "$ROOT" "script root"
SOURCE_REPOSITORY=$(canonical_git_top_level "$SOURCE_REPOSITORY" "source repository")
assert_clean_exact_source "$SOURCE_REPOSITORY" "source repository"

FIRST_REPOSITORY=$(canonical_absent_path "$FIRST_REPOSITORY" "first repository")
SECOND_REPOSITORY=$(canonical_absent_path "$SECOND_REPOSITORY" "second repository")
FIRST_GRADLE_CACHE=$(canonical_absent_path "$FIRST_GRADLE_CACHE" "first Gradle cache")
SECOND_GRADLE_CACHE=$(canonical_absent_path "$SECOND_GRADLE_CACHE" "second Gradle cache")
TUPLE_OUTPUT=$(canonical_absent_path "$TUPLE_OUTPUT" "tuple output")
GRADLE=$(canonical_executable "$GRADLE" "Gradle executable")

proof_paths=(
  "$FIRST_REPOSITORY"
  "$SECOND_REPOSITORY"
  "$FIRST_GRADLE_CACHE"
  "$SECOND_GRADLE_CACHE"
  "$TUPLE_OUTPUT"
)
for proof_path in "${proof_paths[@]}"; do
  case "$proof_path" in
    "$ROOT"|"$ROOT"/*|"$SOURCE_REPOSITORY"|"$SOURCE_REPOSITORY"/*)
      fail "proof paths must be outside source repositories"
      ;;
  esac
done
for ((left = 0; left < ${#proof_paths[@]}; left++)); do
  for ((right = left + 1; right < ${#proof_paths[@]}; right++)); do
    left_path=${proof_paths[$left]}
    right_path=${proof_paths[$right]}
    if [[ "$left_path" == "$right_path" \
      || "$left_path" == "$right_path"/* \
      || "$right_path" == "$left_path"/* ]]; then
      fail "proof paths must be pairwise disjoint"
    fi
  done
done

STAGER="$SOURCE_REPOSITORY/scripts/stage-local-artifact-repository.sh"
[[ -f "$STAGER" && -x "$STAGER" && ! -L "$STAGER" ]] \
  || fail "source repository lacks the executable source-bound artifact stager"
[[ -f "$VERIFIER" && -x "$VERIFIER" && ! -L "$VERIFIER" ]] \
  || fail "script root lacks the executable two-tree artifact verifier"

BEAN_TWO_BUILD_GRADLE_EXECUTABLE=$GRADLE
export BEAN_TWO_BUILD_GRADLE_EXECUTABLE
bean_two_build_gradle() {
  command "$BEAN_TWO_BUILD_GRADLE_EXECUTABLE" --no-build-cache "$@"
}
export -f bean_two_build_gradle

GRADLE_USER_HOME="$FIRST_GRADLE_CACHE" \
  "$STAGER" \
  --source-sha "$SOURCE_SHA" \
  --output "$FIRST_REPOSITORY" \
  --gradle bean_two_build_gradle
assert_existing_canonical_directory "$FIRST_REPOSITORY" "first repository"
assert_existing_canonical_directory "$FIRST_GRADLE_CACHE" "first Gradle cache"

GRADLE_USER_HOME="$SECOND_GRADLE_CACHE" \
  "$STAGER" \
  --source-sha "$SOURCE_SHA" \
  --output "$SECOND_REPOSITORY" \
  --gradle bean_two_build_gradle
assert_existing_canonical_directory "$SECOND_REPOSITORY" "second repository"
assert_existing_canonical_directory "$SECOND_GRADLE_CACHE" "second Gradle cache"

"$VERIFIER" \
  --source-repository "$SOURCE_REPOSITORY" \
  --source-sha "$SOURCE_SHA" \
  --compare-repository "$SECOND_REPOSITORY" \
  --tuple-output "$TUPLE_OUTPUT" \
  "$FIRST_REPOSITORY"
[[ -f "$TUPLE_OUTPUT" && ! -L "$TUPLE_OUTPUT" ]] \
  || fail "two-tree verifier did not create one regular tuple"

printf 'PASS: two cold artifact builds are byte-identical; tuple: %s\n' "$TUPLE_OUTPUT"
