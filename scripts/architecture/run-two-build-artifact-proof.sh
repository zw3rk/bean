#!/usr/bin/env bash
# Run two cold artifact builds and bind their byte-identical repositories into one exact tuple.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
SOURCE_REPOSITORY=
SOURCE_SHA=
FIRST_SOURCE_CHECKOUT=
SECOND_SOURCE_CHECKOUT=
FIRST_REPOSITORY=
SECOND_REPOSITORY=
FIRST_GRADLE_CACHE=
SECOND_GRADLE_CACHE=
GRADLE_VERSION_CACHE=
TUPLE_OUTPUT=
PROOF_OUTPUT=
GRADLE=

usage() {
  printf '%s\n' \
    'usage: scripts/architecture/run-two-build-artifact-proof.sh' \
    '       --source-repository ABSOLUTE_CLEAN_GIT_TOP_LEVEL --source-sha COMMIT' \
    '       --first-source-checkout ABSOLUTE_ABSENT_DIRECTORY' \
    '       --second-source-checkout ABSOLUTE_ABSENT_DIRECTORY' \
    '       --first-repository ABSOLUTE_ABSENT_DIRECTORY' \
    '       --second-repository ABSOLUTE_ABSENT_DIRECTORY' \
    '       --first-gradle-cache ABSOLUTE_ABSENT_DIRECTORY' \
    '       --second-gradle-cache ABSOLUTE_ABSENT_DIRECTORY' \
    '       --gradle-version-cache ABSOLUTE_ABSENT_DIRECTORY' \
    '       --tuple-output ABSOLUTE_ABSENT_FILE' \
    '       --proof-output ABSOLUTE_ABSENT_FILE --gradle ABSOLUTE_EXECUTABLE'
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
    --first-source-checkout)
      shift
      FIRST_SOURCE_CHECKOUT=${1-}
      ;;
    --second-source-checkout)
      shift
      SECOND_SOURCE_CHECKOUT=${1-}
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
    --gradle-version-cache)
      shift
      GRADLE_VERSION_CACHE=${1-}
      ;;
    --tuple-output)
      shift
      TUPLE_OUTPUT=${1-}
      ;;
    --proof-output)
      shift
      PROOF_OUTPUT=${1-}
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

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

artifact_tree_sha256() {
  local repository=$1
  (
    cd "$repository"
    find . -type f -print0 \
      | LC_ALL=C sort -z \
      | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
}

path_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
  fi
}

assert_independent_regular_files() {
  local first=$1
  local second=$2
  local label=$3
  local error
  if ! error=$(LC_ALL=C perl -MFile::Find - "$first" "$second" <<'PERL' 2>&1
use strict;
use warnings;
use File::Find;

my ($first, $second) = @ARGV;
my %first_identity;
sub collect {
  my ($root, $target) = @_;
  find(
    {
      no_chdir => 1,
      follow => 0,
      wanted => sub {
        my $path = $File::Find::name;
        return unless -f $path;
        my @stat = lstat($path);
        die "cannot inspect regular file: $path\n" unless @stat;
        die "regular file is hardlinked: $path\n" unless $stat[3] == 1;
        $target->{"$stat[0]:$stat[1]"} = $path;
      },
    },
    $root,
  );
}
collect($first, \%first_identity);
my %second_identity;
collect($second, \%second_identity);
for my $identity (keys %first_identity) {
  die "regular file identity is shared across roots: "
    . "$first_identity{$identity} and $second_identity{$identity}\n"
    if exists $second_identity{$identity};
}
PERL
  ); then
    fail "$label do not have independent regular files: $error"
  fi
}

assert_safe_property_value() {
  local value=$1
  local label=$2
  [[ -n "$value" && "$value" != *"="* ]] \
    || fail "$label is unsafe for an exact property"
  if ! LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f]/ ? 1 : 0)' "$value"; then
    fail "$label contains a control byte"
  fi
}

write_two_build_proof() {
  local tuple=$1
  local first_tree=$2
  local second_tree=$3
  local tuple_values
  if ! tuple_values=$(LC_ALL=C perl - "$tuple" <<'PERL'
use strict;
use warnings;

my ($path) = @ARGV;
open my $fh, "<:raw", $path or die "cannot read artifact tuple: $!\n";
local $/;
my $bytes = <$fh>;
close $fh or die "cannot close artifact tuple: $!\n";
die "artifact tuple must have one final newline\n"
  unless defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/;
die "artifact tuple contains a forbidden control byte\n"
  if $bytes =~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/ || index($bytes, "\r") >= 0;
my @line = split /\n/, $bytes;
my @key = qw(format cut_sha version ledger_sha256 repository_tree_sha256);
die "artifact tuple must contain exactly five canonical properties\n"
  unless @line == @key;
my @value;
for my $index (0 .. $#key) {
  my ($actual_key, $actual_value) = split /=/, $line[$index], 2;
  die "artifact tuple property order or key differs\n"
    unless defined($actual_value)
      && $actual_key eq $key[$index]
      && $actual_value ne ""
      && index($actual_value, "=") < 0;
  push @value, $actual_value;
}
print join("\n", @value), "\n";
PERL
  ); then
    fail "two-tree verifier created a malformed artifact tuple"
  fi

  local tuple_format tuple_cut tuple_version tuple_ledger tuple_tree extra
  {
    IFS= read -r tuple_format
    IFS= read -r tuple_cut
    IFS= read -r tuple_version
    IFS= read -r tuple_ledger
    IFS= read -r tuple_tree
    IFS= read -r extra || true
  } <<<"$tuple_values"
  [[ -z "$extra" ]] || fail "two-tree verifier created a malformed artifact tuple"
  [[ "$tuple_format" == bean-local-split-artifact-tuple-v1 ]] \
    || fail "artifact tuple format mismatch"
  [[ "$tuple_cut" == "$SOURCE_SHA" ]] || fail "artifact tuple CUT_SHA mismatch"
  [[ "$tuple_version" == "0.1.0-cut.${SOURCE_SHA:0:12}" ]] \
    || fail "artifact tuple version mismatch"
  [[ "$tuple_ledger" =~ ^[0-9a-f]{64}$ && "$tuple_tree" =~ ^[0-9a-f]{64}$ ]] \
    || fail "artifact tuple contains a malformed SHA-256"
  [[ "$first_tree" == "$second_tree" && "$first_tree" == "$tuple_tree" ]] \
    || fail "artifact repositories do not match the exact tuple tree"

  local source_tree stager_sha verifier_sha coordinator_sha
  local gradle_sha
  source_tree=$(git -C "$SOURCE_REPOSITORY" rev-parse "$SOURCE_SHA^{tree}")
  stager_sha=$(sha256_file \
    "$SOURCE_REPOSITORY/scripts/stage-local-artifact-repository.sh")
  verifier_sha=$(sha256_file "$VERIFIER")
  coordinator_sha=$(sha256_file \
    "$ROOT/scripts/architecture/run-two-build-artifact-proof.sh")
  gradle_sha=$(sha256_file "$GRADLE")
  local first_source_identity second_source_identity
  local first_repository_identity second_repository_identity
  local first_cache_identity second_cache_identity version_cache_identity
  first_source_identity=$(path_identity "$FIRST_SOURCE_CHECKOUT")
  second_source_identity=$(path_identity "$SECOND_SOURCE_CHECKOUT")
  first_repository_identity=$(path_identity "$FIRST_REPOSITORY")
  second_repository_identity=$(path_identity "$SECOND_REPOSITORY")
  first_cache_identity=$(path_identity "$FIRST_GRADLE_CACHE")
  second_cache_identity=$(path_identity "$SECOND_GRADLE_CACHE")
  version_cache_identity=$(path_identity "$GRADLE_VERSION_CACHE")
  local identities=(
    "$first_source_identity"
    "$second_source_identity"
    "$first_repository_identity"
    "$second_repository_identity"
    "$first_cache_identity"
    "$second_cache_identity"
    "$version_cache_identity"
  )
  local left right
  for ((left = 0; left < ${#identities[@]}; left++)); do
    for ((right = left + 1; right < ${#identities[@]}; right++)); do
      [[ "${identities[$left]}" != "${identities[$right]}" ]] \
        || fail "artifact repositories and Gradle caches must have distinct identities"
    done
  done

  local property
  for property in \
    "$FIRST_SOURCE_CHECKOUT" "$first_source_identity" \
    "$SECOND_SOURCE_CHECKOUT" "$second_source_identity" \
    "$FIRST_REPOSITORY" "$first_repository_identity" \
    "$SECOND_REPOSITORY" "$second_repository_identity" \
    "$FIRST_GRADLE_CACHE" "$first_cache_identity" \
    "$SECOND_GRADLE_CACHE" "$second_cache_identity" \
    "$GRADLE" "$GRADLE_VERSION_CACHE" "$version_cache_identity"; do
    assert_safe_property_value "$property" "two-build proof path or identity"
  done

  local tuple_sha stage name parent
  tuple_sha=$(sha256_file "$tuple")
  name=${PROOF_OUTPUT##*/}
  parent=${PROOF_OUTPUT%/*}
  stage=$(mktemp "$parent/.$name.staging.XXXXXX")
  if ! {
    {
      printf 'format=bean-two-build-artifact-proof-v1\n'
      printf 'cut_sha=%s\n' "$SOURCE_SHA"
      printf 'version=%s\n' "$tuple_version"
      printf 'artifact_tuple_sha256=%s\n' "$tuple_sha"
      printf 'ledger_sha256=%s\n' "$tuple_ledger"
      printf 'repository_tree_sha256=%s\n' "$tuple_tree"
      printf 'source_git_tree_sha=%s\n' "$source_tree"
      printf 'artifact_stager_sha256=%s\n' "$stager_sha"
      printf 'artifact_verifier_sha256=%s\n' "$verifier_sha"
      printf 'coordinator_sha256=%s\n' "$coordinator_sha"
      printf 'gradle_executable=%s\n' "$GRADLE"
      printf 'gradle_executable_sha256=%s\n' "$gradle_sha"
      printf 'gradle_version=9.4.1\n'
      printf 'gradle_version_cache=%s\n' "$GRADLE_VERSION_CACHE"
      printf 'gradle_version_cache_identity=%s\n' "$version_cache_identity"
      printf 'first_source_checkout=%s\n' "$FIRST_SOURCE_CHECKOUT"
      printf 'first_source_checkout_identity=%s\n' "$first_source_identity"
      printf 'first_source_checkout_head=%s\n' "$SOURCE_SHA"
      printf 'first_source_checkout_tree=%s\n' "$source_tree"
      printf 'second_source_checkout=%s\n' "$SECOND_SOURCE_CHECKOUT"
      printf 'second_source_checkout_identity=%s\n' "$second_source_identity"
      printf 'second_source_checkout_head=%s\n' "$SOURCE_SHA"
      printf 'second_source_checkout_tree=%s\n' "$source_tree"
      printf 'first_repository=%s\n' "$FIRST_REPOSITORY"
      printf 'first_repository_identity=%s\n' "$first_repository_identity"
      printf 'first_repository_tree_sha256=%s\n' "$first_tree"
      printf 'second_repository=%s\n' "$SECOND_REPOSITORY"
      printf 'second_repository_identity=%s\n' "$second_repository_identity"
      printf 'second_repository_tree_sha256=%s\n' "$second_tree"
      printf 'first_gradle_cache=%s\n' "$FIRST_GRADLE_CACHE"
      printf 'first_gradle_cache_identity=%s\n' "$first_cache_identity"
      printf 'second_gradle_cache=%s\n' "$SECOND_GRADLE_CACHE"
      printf 'second_gradle_cache_identity=%s\n' "$second_cache_identity"
      printf 'build_count=2\n'
      printf 'source_checkout_mode=independent-no-local\n'
      printf 'gradle_cache_mode=distinct-absent\n'
      printf 'build_cache=disabled\n'
      printf 'rerun_tasks=required\n'
    } >"$stage"
    chmod 0400 "$stage"
    ln "$stage" "$PROOF_OUTPUT"
    rm "$stage"
  }; then
    rm -f "$stage"
    fail "could not atomically write the two-build proof"
  fi
}

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"

ROOT=$(canonical_git_top_level "$ROOT" "script root")
assert_clean_exact_source "$ROOT" "script root"
SOURCE_REPOSITORY=$(canonical_git_top_level "$SOURCE_REPOSITORY" "source repository")
assert_clean_exact_source "$SOURCE_REPOSITORY" "source repository"

FIRST_SOURCE_CHECKOUT=$(
  canonical_absent_path "$FIRST_SOURCE_CHECKOUT" "first source checkout"
)
SECOND_SOURCE_CHECKOUT=$(
  canonical_absent_path "$SECOND_SOURCE_CHECKOUT" "second source checkout"
)
FIRST_REPOSITORY=$(canonical_absent_path "$FIRST_REPOSITORY" "first repository")
SECOND_REPOSITORY=$(canonical_absent_path "$SECOND_REPOSITORY" "second repository")
FIRST_GRADLE_CACHE=$(canonical_absent_path "$FIRST_GRADLE_CACHE" "first Gradle cache")
SECOND_GRADLE_CACHE=$(canonical_absent_path "$SECOND_GRADLE_CACHE" "second Gradle cache")
GRADLE_VERSION_CACHE=$(
  canonical_absent_path "$GRADLE_VERSION_CACHE" "Gradle version cache"
)
TUPLE_OUTPUT=$(canonical_absent_path "$TUPLE_OUTPUT" "tuple output")
PROOF_OUTPUT=$(canonical_absent_path "$PROOF_OUTPUT" "proof output")
GRADLE=$(canonical_executable "$GRADLE" "Gradle executable")

proof_paths=(
  "$FIRST_SOURCE_CHECKOUT"
  "$SECOND_SOURCE_CHECKOUT"
  "$FIRST_REPOSITORY"
  "$SECOND_REPOSITORY"
  "$FIRST_GRADLE_CACHE"
  "$SECOND_GRADLE_CACHE"
  "$GRADLE_VERSION_CACHE"
  "$TUPLE_OUTPUT"
  "$PROOF_OUTPUT"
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
SOURCE_VERIFIER="$SOURCE_REPOSITORY/scripts/verify-local-artifact-repository.sh"
[[ -f "$SOURCE_VERIFIER" && -x "$SOURCE_VERIFIER" && ! -L "$SOURCE_VERIFIER" ]] \
  || fail "source repository lacks the executable artifact verifier"
[[ "$(sha256_file "$VERIFIER")" == "$(sha256_file "$SOURCE_VERIFIER")" ]] \
  || fail "source artifact verifier differs from the executing verifier"

mkdir "$GRADLE_VERSION_CACHE"
gradle_version_output=$(
  GRADLE_USER_HOME="$GRADLE_VERSION_CACHE" "$GRADLE" --version
) || fail "Gradle version probe failed"
[[ "$(printf '%s\n' "$gradle_version_output" \
    | grep -c '^Gradle 9[.]4[.]1$')" -eq 1 ]] \
  || fail "Gradle version must be exactly 9.4.1"
assert_existing_canonical_directory "$GRADLE_VERSION_CACHE" "Gradle version cache"

git clone --quiet --no-local --no-checkout -- \
  "$SOURCE_REPOSITORY" "$FIRST_SOURCE_CHECKOUT"
git -C "$FIRST_SOURCE_CHECKOUT" checkout --quiet --detach "$SOURCE_SHA"
git clone --quiet --no-local --no-checkout -- \
  "$SOURCE_REPOSITORY" "$SECOND_SOURCE_CHECKOUT"
git -C "$SECOND_SOURCE_CHECKOUT" checkout --quiet --detach "$SOURCE_SHA"
for checkout in "$FIRST_SOURCE_CHECKOUT" "$SECOND_SOURCE_CHECKOUT"; do
  assert_existing_canonical_directory "$checkout" "independent source checkout"
  assert_clean_exact_source "$checkout" "independent source checkout"
  [[ ! -e "$checkout/.git/objects/info/alternates" ]] \
    || fail "independent source checkout must not use object alternates"
  [[ "$(git -C "$checkout" rev-parse "$SOURCE_SHA^{tree}")" == \
    "$(git -C "$SOURCE_REPOSITORY" rev-parse "$SOURCE_SHA^{tree}")" ]] \
    || fail "independent source checkout tree differs from source"
  [[ "$(sha256_file "$checkout/scripts/stage-local-artifact-repository.sh")" == \
    "$(sha256_file "$SOURCE_REPOSITORY/scripts/stage-local-artifact-repository.sh")" ]] \
    || fail "independent source checkout artifact stager differs from source"
done
assert_independent_regular_files \
  "$FIRST_SOURCE_CHECKOUT" "$SECOND_SOURCE_CHECKOUT" "source checkouts"

FIRST_STAGER="$FIRST_SOURCE_CHECKOUT/scripts/stage-local-artifact-repository.sh"
SECOND_STAGER="$SECOND_SOURCE_CHECKOUT/scripts/stage-local-artifact-repository.sh"

BEAN_TWO_BUILD_GRADLE_EXECUTABLE=$GRADLE
export BEAN_TWO_BUILD_GRADLE_EXECUTABLE
bean_two_build_gradle() {
  command "$BEAN_TWO_BUILD_GRADLE_EXECUTABLE" --no-build-cache --rerun-tasks "$@"
}
export -f bean_two_build_gradle

GRADLE_USER_HOME="$FIRST_GRADLE_CACHE" \
  "$FIRST_STAGER" \
  --source-sha "$SOURCE_SHA" \
  --output "$FIRST_REPOSITORY" \
  --gradle bean_two_build_gradle
assert_existing_canonical_directory "$FIRST_REPOSITORY" "first repository"
assert_existing_canonical_directory "$FIRST_GRADLE_CACHE" "first Gradle cache"

GRADLE_USER_HOME="$SECOND_GRADLE_CACHE" \
  "$SECOND_STAGER" \
  --source-sha "$SOURCE_SHA" \
  --output "$SECOND_REPOSITORY" \
  --gradle bean_two_build_gradle
assert_existing_canonical_directory "$SECOND_REPOSITORY" "second repository"
assert_existing_canonical_directory "$SECOND_GRADLE_CACHE" "second Gradle cache"

"$VERIFIER" \
  --source-repository "$FIRST_SOURCE_CHECKOUT" \
  --source-sha "$SOURCE_SHA" \
  --compare-repository "$SECOND_REPOSITORY" \
  --tuple-output "$TUPLE_OUTPUT" \
  "$FIRST_REPOSITORY"
[[ -f "$TUPLE_OUTPUT" && ! -L "$TUPLE_OUTPUT" ]] \
  || fail "two-tree verifier did not create one regular tuple"
assert_independent_regular_files \
  "$FIRST_REPOSITORY" "$SECOND_REPOSITORY" "artifact repositories"

first_tree=$(artifact_tree_sha256 "$FIRST_REPOSITORY")
second_tree=$(artifact_tree_sha256 "$SECOND_REPOSITORY")
write_two_build_proof "$TUPLE_OUTPUT" "$first_tree" "$second_tree"

printf 'PASS: two cold artifact builds are byte-identical; tuple: %s; proof: %s\n' \
  "$TUPLE_OUTPUT" "$PROOF_OUTPUT"
