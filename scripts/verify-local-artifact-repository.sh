#!/usr/bin/env bash
# Verify one disposable CUT-04 repository against the checked accepted artifact family.
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required}
    CHECKER=${BEAN_SPLIT_TOOL_CHECK_ARTIFACT_PUBLICATION:?bound artifact checker is required}
    GENERATOR=${BEAN_SPLIT_TOOL_GENERATE_ARTIFACT_EVIDENCE:?bound artifact generator is required}
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
    CHECKER="$ROOT/scripts/check-local-artifact-publication.sh"
    GENERATOR="$ROOT/scripts/generate-local-artifact-evidence.sh"
    ;;
esac
TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
SOURCE_SHA=
SOURCE_REPOSITORY="$ROOT"
REPOSITORY=
COMPARE_REPOSITORY=
TUPLE_OUTPUT=
ARTIFACT_TUPLE=

usage() {
  printf '%s\n' \
    'usage: scripts/verify-local-artifact-repository.sh --source-sha COMMIT' \
    '       [--source-repository CLEAN_GIT_DIR]' \
    '       [--artifact-tuple TUPLE_FILE] REPOSITORY' \
    '   or: scripts/verify-local-artifact-repository.sh --source-sha COMMIT' \
    '       [--source-repository CLEAN_GIT_DIR]' \
    '       --compare-repository SECOND_REPOSITORY --tuple-output NEW_FILE' \
    '       FIRST_REPOSITORY'
}

while (($#)); do
  case "$1" in
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --source-repository)
      shift
      SOURCE_REPOSITORY=${1-}
      ;;
    --compare-repository)
      shift
      COMPARE_REPOSITORY=${1-}
      ;;
    --tuple-output)
      shift
      TUPLE_OUTPUT=${1-}
      ;;
    --artifact-tuple)
      shift
      ARTIFACT_TUPLE=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      printf '✗ unknown argument: %s\n' "$1" >&2
      exit 2
      ;;
    *)
      [[ -z "$REPOSITORY" ]] || {
        printf '✗ only one repository path is allowed\n' >&2
        exit 2
      }
      REPOSITORY=$1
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
  [[ -n "$path" && -d "$path" ]] || fail "$label must be an existing directory"
  [[ ! -L "$path" ]] || fail "$label path must not be a symlink"
  local physical
  physical=$(cd "$path" && pwd -P)
  printf '%s\n' "$physical"
}

canonical_existing_file() {
  local path=$1
  local label=$2
  [[ -n "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be one canonical non-symlink regular file"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  [[ "$parent" != "$path" ]] || parent=.
  parent=$(canonical_existing_directory "$parent" "$label parent")
  physical="$parent/$name"
  printf '%s\n' "$physical"
}

canonical_git_top_level() {
  local path=$1
  local label=$2
  local top_level
  top_level=$(git -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not inside a readable Git worktree"
  canonical_existing_directory "$top_level" "$label Git top-level"
}

assert_safe_repository_tree() {
  local repository=$1
  if find "$repository" -type l -print -quit | grep -q .; then
    fail "artifact repository must not contain symlinks"
  fi
  if find "$repository" -mindepth 1 ! -type d ! -type f -print -quit | grep -q .; then
    fail "artifact repository must contain only directories and regular files"
  fi
  if ! perl -MFile::Find - "$repository" <<'PERL'
use strict;
use warnings;
use File::Find;

my ($repository) = @ARGV;
my $unsafe;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      return if defined $unsafe;
      my $path = $File::Find::name;
      (my $relative = $path) =~ s{\A\Q$repository\E/?}{};
      $unsafe = $relative if $relative =~ /[\x00-\x1f\x7f]/;
    },
  },
  $repository,
);
exit defined($unsafe) ? 1 : 0;
PERL
  then
    fail "artifact repository paths must not contain control bytes"
  fi
}

sha256_file() {
  shasum -a 256 "$1" | awk '{print $1}'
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

complete_tree_manifest() {
  local repository=$1
  perl -MDigest::SHA -MFile::Find - "$repository" <<'PERL'
use strict;
use warnings;
use Digest::SHA;
use File::Find;

my ($repository) = @ARGV;
my @path;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $path = $File::Find::name;
      return if $path eq $repository;
      push @path, $path;
    },
  },
  $repository,
);
for my $path (sort @path) {
  (my $relative = $path) =~ s{\A\Q$repository/\E}{};
  die "unsafe artifact repository path\n" if $relative =~ /[\x00-\x1f\x7f]/;
  my @stat = lstat($path);
  die "cannot lstat $path: $!\n" unless @stat;
  if (-d _) {
    print "directory\t$relative\n";
  } elsif (-f _) {
    open my $fh, "<:raw", $path or die "cannot read $path: $!\n";
    my $digest = Digest::SHA->new(256);
    $digest->addfile($fh);
    close $fh or die "cannot close $path: $!\n";
    print "file\t$relative\t" . $digest->hexdigest . "\n";
  } else {
    die "non-regular artifact repository entry: $relative\n";
  }
}
PERL
}

validate_artifact_tuple() {
  local tuple=$1
  local repository=$2
  tuple=$(canonical_existing_file "$tuple" "artifact tuple")
  if ! perl -e '
    my @metadata = lstat($ARGV[0]);
    exit(!@metadata || ($metadata[2] & 0222) ? 1 : 0);
  ' "$tuple"; then
    fail "artifact tuple must not be writable"
  fi
  local values
  if ! values=$(perl - "$tuple" <<'PERL'
use strict;
use warnings;

my ($path) = @ARGV;
open my $fh, "<:raw", $path or die "cannot read $path: $!\n";
local $/;
my $bytes = <$fh>;
close $fh or die "cannot close $path: $!\n";
die "artifact tuple must have one final newline\n"
  unless defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/;
die "artifact tuple contains a control byte\n"
  if $bytes =~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/ || index($bytes, "\r") >= 0;
my @line = split /\n/, $bytes;
my @key = qw(format cut_sha version ledger_sha256 repository_tree_sha256);
die "artifact tuple must contain exactly five canonical properties\n"
  unless @line == @key;
my %value;
for my $index (0 .. $#key) {
  my ($actual_key, $actual_value) = split /=/, $line[$index], 2;
  die "artifact tuple property order or key differs\n"
    unless defined($actual_value) && $actual_key eq $key[$index] && $actual_value ne "";
  $value{$actual_key} = $actual_value;
}
print join("\n", @value{@key}), "\n";
PERL
  ); then
    fail "artifact tuple is malformed"
  fi
  local tuple_format tuple_cut tuple_version tuple_ledger tuple_tree extra
  {
    IFS= read -r tuple_format
    IFS= read -r tuple_cut
    IFS= read -r tuple_version
    IFS= read -r tuple_ledger
    IFS= read -r tuple_tree
    IFS= read -r extra || true
  } <<<"$values"
  [[ -z "$extra" ]] || fail "artifact tuple is malformed"
  [[ "$tuple_format" == bean-local-split-artifact-tuple-v1 ]] \
    || fail "artifact tuple has the wrong format"
  [[ "$tuple_cut" == "$SOURCE_SHA" ]] || fail "artifact tuple CUT_SHA mismatch"
  [[ "$tuple_version" == "$VERSION" ]] || fail "artifact tuple version mismatch"
  [[ "$tuple_ledger" =~ ^[0-9a-f]{64}$ && "$tuple_tree" =~ ^[0-9a-f]{64}$ ]] \
    || fail "artifact tuple contains a malformed SHA-256"
  local ledger="$repository/.bean-evidence/sha256sums.tsv"
  [[ "$(sha256_file "$ledger")" == "$tuple_ledger" ]] \
    || fail "artifact tuple ledger SHA-256 mismatch"
  [[ "$(artifact_tree_sha256 "$repository")" == "$tuple_tree" ]] \
    || fail "artifact tuple repository tree SHA-256 mismatch"
}

write_artifact_tuple() {
  local output=$1
  local repository=$2
  [[ -n "$output" ]] || fail "--tuple-output is required for repository comparison"
  [[ ! -e "$output" && ! -L "$output" ]] \
    || fail "tuple output target already exists"
  local name parent
  name=${output##*/}
  parent=${output%/*}
  [[ "$parent" != "$output" ]] || parent=.
  [[ -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "unsafe tuple output target"
  parent=$(canonical_existing_directory "$parent" "tuple output parent")
  output="$parent/$name"
  case "$output" in
    "$ROOT"|"$ROOT"/*|"$SOURCE_REPOSITORY"|"$SOURCE_REPOSITORY"/*|\
    "$REPOSITORY"|"$REPOSITORY"/*)
      fail "tuple output must be outside source and artifact repositories"
      ;;
  esac
  if [[ -n "$COMPARE_REPOSITORY" ]]; then
    case "$output" in
      "$COMPARE_REPOSITORY"|"$COMPARE_REPOSITORY"/*)
        fail "tuple output must be outside source and artifact repositories"
        ;;
    esac
  fi
  local ledger_sha tree_sha stage
  ledger_sha=$(sha256_file "$repository/.bean-evidence/sha256sums.tsv")
  tree_sha=$(artifact_tree_sha256 "$repository")
  stage=$(mktemp "$parent/.$name.staging.XXXXXX")
  if ! {
    {
      printf 'format=bean-local-split-artifact-tuple-v1\n'
      printf 'cut_sha=%s\n' "$SOURCE_SHA"
      printf 'version=%s\n' "$VERSION"
      printf 'ledger_sha256=%s\n' "$ledger_sha"
      printf 'repository_tree_sha256=%s\n' "$tree_sha"
    } >"$stage"
    chmod 0400 "$stage"
    ln "$stage" "$output"
    rm "$stage"
  }; then
    rm -f "$stage"
    fail "could not atomically write artifact tuple"
  fi
  validate_artifact_tuple "$output" "$repository"
  printf '%s\n' "$output"
}

[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"
if [[ -n "$COMPARE_REPOSITORY" || -n "$TUPLE_OUTPUT" ]]; then
  [[ -n "$COMPARE_REPOSITORY" && -n "$TUPLE_OUTPUT" ]] \
    || fail "--compare-repository and --tuple-output must be supplied together"
  [[ -z "$ARTIFACT_TUPLE" ]] \
    || fail "--artifact-tuple cannot be combined with repository comparison"
fi
ROOT_TOP_LEVEL=$(canonical_git_top_level "$ROOT" "verifier script root")
[[ "$ROOT" == "$ROOT_TOP_LEVEL" ]] \
  || fail "verifier script root must name its Git top-level"
root_head=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "verifier script root has no readable HEAD"
[[ "$root_head" == "$SOURCE_SHA" ]] \
  || fail "verifier script root HEAD does not equal source SHA"
[[ -z "$(git -C "$ROOT" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "verifier script root must be clean"
SOURCE_REPOSITORY=$(
  canonical_existing_directory "$SOURCE_REPOSITORY" "verifier source repository"
)
SOURCE_TOP_LEVEL=$(
  canonical_git_top_level "$SOURCE_REPOSITORY" "verifier source repository"
)
[[ "$SOURCE_REPOSITORY" == "$SOURCE_TOP_LEVEL" ]] \
  || fail "verifier source repository must name its Git top-level"
source_head=$(git -C "$SOURCE_REPOSITORY" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "verifier source repository has no readable HEAD"
[[ "$source_head" == "$SOURCE_SHA" ]] \
  || fail "source SHA does not equal verifier source HEAD"
[[ -z "$(git -C "$SOURCE_REPOSITORY" status --porcelain=v1 --untracked-files=all)" ]] \
  || fail "verifier source repository must be clean"
REPOSITORY=$(canonical_existing_directory "$REPOSITORY" "repository")
assert_safe_repository_tree "$REPOSITORY"
if [[ -n "$COMPARE_REPOSITORY" ]]; then
  COMPARE_REPOSITORY=$(
    canonical_existing_directory "$COMPARE_REPOSITORY" "comparison repository"
  )
  [[ "$COMPARE_REPOSITORY" != "$REPOSITORY" ]] \
    || fail "comparison repository must differ from the first repository"
  assert_safe_repository_tree "$COMPARE_REPOSITORY"
fi
bash "$CHECKER" "$ROOT" >/dev/null
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
GROUP_PATH=com/zw3rk/bean
EVIDENCE="$REPOSITORY/.bean-evidence"

[[ -d "$EVIDENCE" ]] || fail "missing .bean-evidence directory"
[[ -f "$EVIDENCE/provenance.properties" ]] || fail "missing provenance.properties"
grep -Fxq "source_sha=$SOURCE_SHA" "$EVIDENCE/provenance.properties" \
  || fail "provenance source SHA mismatch"
grep -Fxq "version=$VERSION" "$EVIDENCE/provenance.properties" \
  || fail "provenance version mismatch"
grep -Fxq 'artifact_family_status=accepted' "$EVIDENCE/provenance.properties" \
  || fail "provenance accepted artifact-family status missing"
grep -Fxq 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08' \
  "$EVIDENCE/provenance.properties" || fail "local-only authority marker missing"
grep -Fxq 'platform_matrix=OPEN_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64' \
  "$EVIDENCE/provenance.properties" || fail "open platform-matrix marker missing"
cmp -s "$TABLE" "$EVIDENCE/module-inventory.tsv" \
  || fail "artifact-family inventory differs from checked table"

if find "$REPOSITORY" -type f -name 'maven-metadata*.xml*' -print -quit | grep -q .; then
  fail "maven-metadata files are forbidden"
fi
if find "$REPOSITORY" -print \
  | grep -Ei 'SNAPSHOT|latest[.]|[+]|[[][0-9][^]]*,[^]]*[]]' >/dev/null; then
  fail "mutable artifact path is forbidden"
fi

declare -A EXPECTED=()
while IFS=$'\t' read -r _project artifact kind _; do
  EXPECTED[$artifact]=1
  coordinate="$REPOSITORY/$GROUP_PATH/$artifact/$VERSION"
  [[ -d "$coordinate" ]] || fail "missing published coordinate: $artifact:$VERSION"
  for suffix in pom module; do
    file="$artifact-$VERSION.$suffix"
    [[ -f "$coordinate/$file" ]] || fail "missing published file: $file"
  done
  if [[ "$kind" == "library" ]]; then
    for suffix in jar sources.jar javadoc.jar; do
      if [[ "$suffix" == "jar" ]]; then
        file="$artifact-$VERSION.jar"
      else
        file="$artifact-$VERSION-$suffix"
      fi
      [[ -f "$coordinate/$file" ]] || fail "missing published file: $file"
    done
  fi
done < <(tail -n +2 "$TABLE")

if [[ -d "$REPOSITORY/$GROUP_PATH" ]]; then
  while IFS= read -r coordinate; do
    artifact=${coordinate##*/}
    [[ -n "${EXPECTED[$artifact]+x}" ]] \
      || fail "repository contains unallowlisted coordinate: $artifact"
  done < <(find "$REPOSITORY/$GROUP_PATH" -mindepth 1 -maxdepth 1 -type d | sort)
fi

[[ -f "$EVIDENCE/sha256sums.tsv" ]] || fail "missing checksum ledger"
while IFS=$'\t' read -r relative expected; do
  [[ "$relative" == "path" ]] && continue
  [[ -f "$REPOSITORY/$relative" ]] || fail "artifact checksum mismatch: $relative is missing"
  actual=$(
    perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' \
      "$REPOSITORY/$relative"
  )
  if [[ "$actual" != "$expected" ]]; then
    if [[ "$relative" == .bean-evidence/* ]]; then
      fail "stale deterministic artifact evidence: $relative"
    fi
    fail "artifact checksum mismatch: $relative"
  fi
done <"$EVIDENCE/sha256sums.tsv"

bash "$GENERATOR" --check --source-sha "$SOURCE_SHA" --repository "$REPOSITORY" >/dev/null

perl - "$REPOSITORY" "$EVIDENCE/dependency-ledger.tsv" "$VERSION" "$GROUP_PATH" <<'PERL'
use strict;
use warnings;

my ($repository, $ledger_path, $family_version, $group_path) = @ARGV;
open my $ledger, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
<$ledger>;
while (my $line = <$ledger>) {
  chomp $line;
  my ($consumer_group, $consumer, $consumer_version,
      $dependency_group, $dependency, $dependency_version) = split /\t/, $line, 7;
  my $module =
    "$repository/$group_path/$consumer/$consumer_version/$consumer-$consumer_version.module";
  open my $fh, "<:raw", $module or die "missing Gradle module metadata: $module\n";
  local $/;
  my $json = <$fh>;
  close $fh or die "cannot close $module: $!\n";
  die "POM/Gradle dependency metadata mismatch: $consumer -> $dependency"
    . " ($dependency_group:$dependency_version) in $json\n"
    unless $json =~ /"group"\s*:\s*"\Q$dependency_group\E"/
      && $json =~ /"module"\s*:\s*"\Q$dependency\E"/
      && $json =~ /"requires"\s*:\s*"\Q$dependency_version\E"/;
}
close $ledger or die "cannot close $ledger_path: $!\n";
PERL

if [[ -n "$COMPARE_REPOSITORY" ]]; then
  bash "$0" --source-repository "$SOURCE_REPOSITORY" \
    --source-sha "$SOURCE_SHA" "$COMPARE_REPOSITORY" >/dev/null
  if ! cmp -s \
    <(complete_tree_manifest "$REPOSITORY") \
    <(complete_tree_manifest "$COMPARE_REPOSITORY"); then
    fail "artifact repositories are not completely byte-identical"
  fi
  tuple_path=$(write_artifact_tuple "$TUPLE_OUTPUT" "$REPOSITORY")
  printf 'PASS: byte-identical accepted local artifact repositories; tuple: %s\n' \
    "$tuple_path"
elif [[ -n "$ARTIFACT_TUPLE" ]]; then
  validate_artifact_tuple "$ARTIFACT_TUPLE" "$REPOSITORY"
  printf 'PASS: verified accepted local artifact repository and exact split tuple (%s)\n' \
    "$VERSION"
else
  printf 'PASS: verified accepted local artifact repository (%d coordinates, %s)\n' \
    "${#EXPECTED[@]}" "$VERSION"
fi
