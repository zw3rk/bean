#!/usr/bin/env bash
# Package the immutable evidence that can close the machine-proven portion of R12.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
source_sha=
proof_tool_root=
native_proof_bundle=
distribution_proof_bundle=
git_tool=
gradle=
java=
cargo=
rustc=
java_home=
libsodium=
libblst=
libsecp256k1=
accepted_table=
first_refresh_table=
first_observations=
second_refresh_table=
second_observations=
first_artifact_repository=
second_artifact_repository=
first_gradle_cache=
second_gradle_cache=
artifact_tuple=
two_build_proof=
zw3rk_candidate=
zw3rk_review_attestation=
zw3rk_owner_proof_bundle=
bitgongjakso_candidate=
bitgongjakso_review_attestation=
bitgongjakso_owner_proof_bundle=
kalxas_candidate=
kalxas_review_attestation=
kalxas_owner_proof_bundle=
output=

usage() {
  cat <<'USAGE'
Usage: package-local-split-acceptance-bundle.sh \
  --repository CLEAN_GIT_TOP --source-sha SHA \
  --proof-tool-root CLEAN_EXACT_SHA_GIT_TOP \
  --native-proof-bundle IMMUTABLE_NATIVE_PROOF \
  --distribution-proof-bundle IMMUTABLE_DISTRIBUTION_PROOF \
  --git IMMUTABLE_EXECUTABLE --gradle IMMUTABLE_EXECUTABLE \
  --java IMMUTABLE_EXECUTABLE --cargo IMMUTABLE_EXECUTABLE \
  --rustc IMMUTABLE_EXECUTABLE --java-home IMMUTABLE_JDK \
  --libsodium DIRECTORY --libblst DIRECTORY --libsecp256k1 DIRECTORY \
  --accepted-table ACCEPTED_R12_TABLE \
  --first-refresh-table TABLE --first-observations OBSERVATIONS \
  --second-refresh-table TABLE --second-observations OBSERVATIONS \
  --first-artifact-repository DIRECTORY --second-artifact-repository DIRECTORY \
  --first-gradle-cache DIRECTORY --second-gradle-cache DIRECTORY \
  --artifact-tuple FILE --two-build-proof FILE \
  --zw3rk-candidate DIRECTORY --zw3rk-review-attestation FILE \
  --zw3rk-owner-proof-bundle DIRECTORY \
  --bitgongjakso-candidate DIRECTORY --bitgongjakso-review-attestation FILE \
  --bitgongjakso-owner-proof-bundle DIRECTORY \
  --kalxas-candidate DIRECTORY --kalxas-review-attestation FILE \
  --kalxas-owner-proof-bundle DIRECTORY \
  --output ABSENT_ABSOLUTE_DIRECTORY

The native and distribution proof bundles are copied into the immutable acceptance bundle and
reverified from the independent exact-SHA proof tool root with caller-authoritative runtime tools.
USAGE
}

fail() {
  printf 'package-local-split-acceptance-bundle: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --repository) shift; repository=${1-} ;;
    --source-sha) shift; source_sha=${1-} ;;
    --proof-tool-root) shift; proof_tool_root=${1-} ;;
    --native-proof-bundle) shift; native_proof_bundle=${1-} ;;
    --distribution-proof-bundle) shift; distribution_proof_bundle=${1-} ;;
    --git) shift; git_tool=${1-} ;;
    --gradle) shift; gradle=${1-} ;;
    --java) shift; java=${1-} ;;
    --cargo) shift; cargo=${1-} ;;
    --rustc) shift; rustc=${1-} ;;
    --java-home) shift; java_home=${1-} ;;
    --libsodium) shift; libsodium=${1-} ;;
    --libblst) shift; libblst=${1-} ;;
    --libsecp256k1) shift; libsecp256k1=${1-} ;;
    --accepted-table) shift; accepted_table=${1-} ;;
    --first-refresh-table) shift; first_refresh_table=${1-} ;;
    --first-observations) shift; first_observations=${1-} ;;
    --second-refresh-table) shift; second_refresh_table=${1-} ;;
    --second-observations) shift; second_observations=${1-} ;;
    --first-artifact-repository) shift; first_artifact_repository=${1-} ;;
    --second-artifact-repository) shift; second_artifact_repository=${1-} ;;
    --first-gradle-cache) shift; first_gradle_cache=${1-} ;;
    --second-gradle-cache) shift; second_gradle_cache=${1-} ;;
    --artifact-tuple) shift; artifact_tuple=${1-} ;;
    --two-build-proof) shift; two_build_proof=${1-} ;;
    --zw3rk-candidate) shift; zw3rk_candidate=${1-} ;;
    --zw3rk-review-attestation) shift; zw3rk_review_attestation=${1-} ;;
    --zw3rk-owner-proof-bundle) shift; zw3rk_owner_proof_bundle=${1-} ;;
    --bitgongjakso-candidate) shift; bitgongjakso_candidate=${1-} ;;
    --bitgongjakso-review-attestation)
      shift
      bitgongjakso_review_attestation=${1-}
      ;;
    --bitgongjakso-owner-proof-bundle)
      shift
      bitgongjakso_owner_proof_bundle=${1-}
      ;;
    --kalxas-candidate) shift; kalxas_candidate=${1-} ;;
    --kalxas-review-attestation) shift; kalxas_review_attestation=${1-} ;;
    --kalxas-owner-proof-bundle) shift; kalxas_owner_proof_bundle=${1-} ;;
    --output) shift; output=${1-} ;;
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

for required_name in \
  repository source_sha proof_tool_root native_proof_bundle \
  distribution_proof_bundle git_tool gradle java cargo rustc java_home \
  libsodium libblst libsecp256k1 \
  accepted_table first_refresh_table first_observations \
  second_refresh_table second_observations first_artifact_repository \
  second_artifact_repository first_gradle_cache second_gradle_cache artifact_tuple \
  two_build_proof zw3rk_candidate zw3rk_review_attestation zw3rk_owner_proof_bundle \
  bitgongjakso_candidate bitgongjakso_review_attestation \
  bitgongjakso_owner_proof_bundle kalxas_candidate kalxas_review_attestation \
  kalxas_owner_proof_bundle output; do
  eval "required_value=\${$required_name}"
  [[ -n "$required_value" ]] || fail "--${required_name//_/-} is required"
done
[[ "$source_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "source SHA must be one full lowercase commit"
version="0.1.0-cut.${source_sha:0:12}"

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

canonical_existing_file() {
  local path=$1
  local label=$2
  [[ "$path" == /* ]] || fail "$label must be absolute"
  [[ -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink regular file"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  parent=$(cd "$parent" && pwd -P)
  physical="$parent/$name"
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

canonical_absent_output() {
  local path=$1
  [[ "$path" == /* ]] || fail "output target must be absolute"
  [[ ! -e "$path" && ! -L "$path" ]] || fail "output target must be absent"
  local name parent physical_parent
  name=${path##*/}
  parent=${path%/*}
  [[ -n "$name" && "$name" != "." && "$name" != ".." && "$parent" != "$path" ]] \
    || fail "output target is unsafe"
  [[ -d "$parent" && ! -L "$parent" ]] \
    || fail "output parent must be an existing non-symlink directory"
  physical_parent=$(cd "$parent" && pwd -P)
  [[ "$path" == "$physical_parent/$name" ]] || fail "output target must be canonical"
  printf '%s\n' "$path"
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

entry_mode() {
  if stat -c '%a' "$1" >/dev/null 2>&1; then
    stat -c '%a' "$1"
  else
    stat -f '%Lp' "$1"
  fi
}

entry_links() {
  if stat -c '%h' "$1" >/dev/null 2>&1; then
    stat -c '%h' "$1"
  else
    stat -f '%l' "$1"
  fi
}

path_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
  fi
}

artifact_tree_sha256() {
  local artifact_repository=$1
  (
    cd "$artifact_repository"
    find . -type f -print0 \
      | LC_ALL=C sort -z \
      | xargs -0 shasum -a 256
  ) | shasum -a 256 | awk '{print $1}'
}

immutable_tree_sha256() {
  local root=$1
  (
    cd "$root"
    find -P . -type f -print0 \
      | LC_ALL=C sort -z \
      | while IFS= read -r -d '' path; do
        printf '%s\t%s\n' "${path#./}" "$(sha256_file "$path")"
      done
  ) | shasum -a 256 | awk '{print $1}'
}

assert_immutable_regular_file() {
  local path=$1
  local label=$2
  local mode
  mode=$(entry_mode "$path")
  (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  [[ "$(entry_links "$path")" == 1 ]] || fail "$label must not be a hard link"
}

assert_immutable_tree() {
  local root=$1
  local label=$2
  local error
  if ! error=$(LC_ALL=C perl -MFile::Find - "$root" <<'PERL' 2>&1
use strict;
use warnings;
use File::Find;

my ($root) = @ARGV;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $path = $File::Find::name;
      my @stat = lstat($path);
      die "cannot inspect $path\n" unless @stat;
      die "writable entry: $path\n" if $stat[2] & 0222;
      if (-f _) {
        die "hardlinked file: $path\n" unless $stat[3] == 1;
      } elsif (!-d _) {
        die "symlink or special entry: $path\n";
      }
    },
  },
  $root,
);
PERL
  ); then
    fail "$label must be one immutable link-free tree: $error"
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
sub identities {
  my ($root) = @_;
  my %identity;
  find(
    {
      no_chdir => 1,
      follow => 0,
      wanted => sub {
        return unless -f $File::Find::name;
        my @stat = lstat($File::Find::name);
        die "cannot inspect $File::Find::name\n" unless @stat;
        die "hardlinked file: $File::Find::name\n" unless $stat[3] == 1;
        $identity{"$stat[0]:$stat[1]"} = $File::Find::name;
      },
    },
    $root,
  );
  return %identity;
}
my %first_identity = identities($first);
my %second_identity = identities($second);
for my $identity (keys %first_identity) {
  die "shared file identity: $first_identity{$identity} / $second_identity{$identity}\n"
    if exists $second_identity{$identity};
}
PERL
  ); then
    fail "$label must have independent regular files: $error"
  fi
}

validate_candidate() {
  local candidate_root=$1
  local owner=$2
  local error
  if ! error=$(LC_ALL=C perl -MDigest::SHA -MFile::Find - \
    "$candidate_root" "$owner" "$source_sha" "$version" \
    "$(sha256_file "$artifact_tuple")" \
    "$(awk -F= '$1 == "ledger_sha256" { print $2 }' "$artifact_tuple")" \
    "$(awk -F= '$1 == "repository_tree_sha256" { print $2 }' "$artifact_tuple")" \
    <<'PERL' 2>&1
use strict;
use warnings;
use Digest::SHA qw(sha256_hex);
use File::Find;

my ($root, $owner, $cut, $version, $tuple_sha, $ledger_sha, $tree_sha) = @ARGV;
sub digest {
  my ($path) = @_;
  open my $fh, "<:raw", $path or die "cannot read $path\n";
  my $digest = Digest::SHA->new(256);
  $digest->addfile($fh);
  close $fh or die "cannot close $path\n";
  return $digest->hexdigest;
}
my (%actual, %directory);
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $path = $File::Find::name;
      my @stat = lstat($path);
      die "cannot inspect candidate entry\n" unless @stat;
      die "candidate entry is writable\n" if $stat[2] & 0222;
      return if $path eq $root;
      (my $relative = $path) =~ s{\A\Q$root/\E}{};
      die "candidate contains an unsafe path\n"
        unless $relative =~ /\A[A-Za-z0-9._\/-]+\z/;
      if (-f _) {
        die "candidate file is hardlinked\n" unless $stat[3] == 1;
        $actual{$relative} = 1;
      } elsif (-d _) {
        $directory{$relative} = 1;
      } else {
        die "candidate contains a symlink or special entry\n";
      }
    },
  },
  $root,
);
my $manifest = "$root/candidate-manifest.tsv";
open my $fh, "<:raw", $manifest or die "candidate manifest is missing\n";
local $/;
my $bytes = <$fh>;
close $fh or die "cannot close candidate manifest\n";
die "candidate manifest has unsafe bytes or EOF\n"
  if $bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $bytes !~ /\n\z/ || $bytes =~ /\n\n\z/;
my @line = split /\n/, $bytes;
my @expected = (
  "format=bean-owner-cold-proof-candidate-v1",
  "owner=$owner",
  "cut_sha=$cut",
  "version=$version",
  "artifact_tuple_sha256=$tuple_sha",
  "artifact_ledger_sha256=$ledger_sha",
  "artifact_repository_tree_sha256=$tree_sha",
  "path\tsha256",
);
die "candidate manifest metadata mismatch\n" unless @line >= @expected + 1;
die "candidate owner mismatch\n" unless $line[1] eq "owner=$owner";
for my $index (0 .. $#expected) {
  die "candidate manifest metadata mismatch\n" unless $line[$index] eq $expected[$index];
}
my @path;
for my $index (@expected .. $#line) {
  my ($path, $sha, @extra) = split /\t/, $line[$index], -1;
  die "candidate manifest payload row is malformed\n"
    unless !@extra
      && defined($sha)
      && $sha =~ /\A[0-9a-f]{64}\z/
      && $path =~ /\A[A-Za-z0-9._\/-]+\z/
      && $path ne "candidate-manifest.tsv"
      && $actual{$path};
  die "candidate payload SHA-256 mismatch: $path\n"
    unless digest("$root/$path") eq $sha;
  push @path, $path;
}
die "candidate manifest paths are not strictly sorted\n"
  unless join("\0", @path) eq join("\0", sort @path);
my @actual_payload = sort grep { $_ ne "candidate-manifest.tsv" } keys %actual;
die "candidate inventory differs from its manifest\n"
  unless join("\0", @path) eq join("\0", @actual_payload);
PERL
  ); then
    fail "$owner candidate is invalid: $error"
  fi
}

ROOT=$(canonical_git_top_level "$ROOT" "packager script root")
repository=$(canonical_git_top_level "$repository" "repository")
proof_tool_root=$(canonical_git_top_level "$proof_tool_root" "proof tool root")
root_head=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "packager script root has no readable HEAD"
repository_head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository has no readable HEAD"
proof_tool_head=$(git -C "$proof_tool_root" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "proof tool root has no readable HEAD"
[[ "$root_head" == "$source_sha" && "$repository_head" == "$source_sha" \
  && "$proof_tool_head" == "$source_sha" ]] \
  || fail "packager, proof tool, and repository roots must be at source SHA"
[[ "$proof_tool_root" == "$ROOT" ]] \
  || fail "proof tool root must equal the executing packager root"
[[ "$proof_tool_root" != "$repository" ]] \
  || fail "proof tool root and candidate repository must be distinct"
[[ -z $(git -C "$ROOT" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "packager script root must be clean"
[[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean"
[[ -z $(git -C "$proof_tool_root" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "proof tool root must be clean"

PACKAGER="$ROOT/scripts/architecture/package-local-split-acceptance-bundle.sh"
VERIFIER="$ROOT/scripts/architecture/verify-local-split-acceptance-bundle.sh"
OWNER_VERIFIER="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
ARTIFACT_VERIFIER="$repository/scripts/verify-local-artifact-repository.sh"
NATIVE_VERIFIER="$proof_tool_root/scripts/architecture/verify-local-split-native-proof.sh"
DISTRIBUTION_VERIFIER=$(
  printf '%s\n' \
    "$proof_tool_root/scripts/architecture/verify-local-split-distribution-proof.sh"
)
for tool in \
  "$PACKAGER" "$VERIFIER" "$OWNER_VERIFIER" "$ARTIFACT_VERIFIER" \
  "$NATIVE_VERIFIER" "$DISTRIBUTION_VERIFIER"; do
  [[ -x "$tool" && -f "$tool" && ! -L "$tool" ]] \
    || fail "a required source-bound proof tool is absent or not executable"
done
for relative in \
  scripts/architecture/package-local-split-acceptance-bundle.sh \
  scripts/architecture/verify-local-split-acceptance-bundle.sh; do
  [[ "$(sha256_file "$ROOT/$relative")" == "$(sha256_file "$repository/$relative")" ]] \
    || fail "committed acceptance tool differs from executing script root: $relative"
done

native_proof_bundle=$(
  canonical_existing_directory "$native_proof_bundle" "native proof bundle"
)
distribution_proof_bundle=$(
  canonical_existing_directory "$distribution_proof_bundle" "distribution proof bundle"
)
git_tool=$(canonical_existing_file "$git_tool" "Git executable")
gradle=$(canonical_existing_file "$gradle" "Gradle executable")
java=$(canonical_existing_file "$java" "Java executable")
cargo=$(canonical_existing_file "$cargo" "Cargo executable")
rustc=$(canonical_existing_file "$rustc" "Rust compiler")
java_home=$(canonical_existing_directory "$java_home" "Java home")
libsodium=$(canonical_existing_directory "$libsodium" "libsodium directory")
libblst=$(canonical_existing_directory "$libblst" "libblst directory")
libsecp256k1=$(
  canonical_existing_directory "$libsecp256k1" "libsecp256k1 directory"
)
accepted_table=$(canonical_existing_file "$accepted_table" "accepted R12 table")
first_refresh_table=$(
  canonical_existing_file "$first_refresh_table" "first refreshed R12 table"
)
first_observations=$(
  canonical_existing_file "$first_observations" "first R12 observations"
)
second_refresh_table=$(
  canonical_existing_file "$second_refresh_table" "second refreshed R12 table"
)
second_observations=$(
  canonical_existing_file "$second_observations" "second R12 observations"
)
artifact_tuple=$(canonical_existing_file "$artifact_tuple" "artifact tuple")
two_build_proof=$(canonical_existing_file "$two_build_proof" "two-build proof")
first_artifact_repository=$(
  canonical_existing_directory "$first_artifact_repository" "first artifact repository"
)
second_artifact_repository=$(
  canonical_existing_directory "$second_artifact_repository" "second artifact repository"
)
first_gradle_cache=$(
  canonical_existing_directory "$first_gradle_cache" "first Gradle cache"
)
second_gradle_cache=$(
  canonical_existing_directory "$second_gradle_cache" "second Gradle cache"
)
zw3rk_candidate=$(canonical_existing_directory "$zw3rk_candidate" "zw3rk candidate")
zw3rk_review_attestation=$(
  canonical_existing_file "$zw3rk_review_attestation" "zw3rk review attestation"
)
zw3rk_owner_proof_bundle=$(
  canonical_existing_directory "$zw3rk_owner_proof_bundle" "zw3rk owner proof bundle"
)
bitgongjakso_candidate=$(
  canonical_existing_directory "$bitgongjakso_candidate" "Bitgongjakso candidate"
)
bitgongjakso_review_attestation=$(
  canonical_existing_file \
    "$bitgongjakso_review_attestation" "Bitgongjakso review attestation"
)
bitgongjakso_owner_proof_bundle=$(
  canonical_existing_directory \
    "$bitgongjakso_owner_proof_bundle" "Bitgongjakso owner proof bundle"
)
kalxas_candidate=$(canonical_existing_directory "$kalxas_candidate" "Kalxas candidate")
kalxas_review_attestation=$(
  canonical_existing_file "$kalxas_review_attestation" "Kalxas review attestation"
)
kalxas_owner_proof_bundle=$(
  canonical_existing_directory "$kalxas_owner_proof_bundle" "Kalxas owner proof bundle"
)
output=$(canonical_absent_output "$output")

all_input_roots=(
  "$ROOT" "$repository" "$native_proof_bundle" "$distribution_proof_bundle"
  "$java_home" "$libsodium" "$libblst" "$libsecp256k1"
  "$first_artifact_repository" "$second_artifact_repository"
  "$first_gradle_cache" "$second_gradle_cache"
  "$zw3rk_candidate" "$zw3rk_owner_proof_bundle"
  "$bitgongjakso_candidate" "$bitgongjakso_owner_proof_bundle"
  "$kalxas_candidate" "$kalxas_owner_proof_bundle"
)
for input_root in "${all_input_roots[@]}"; do
  case "$output" in
    "$input_root"|"$input_root"/*)
      fail "output must be outside every source and proof input"
      ;;
  esac
done

assert_immutable_tree "$native_proof_bundle" "native proof bundle"
assert_immutable_tree "$distribution_proof_bundle" "distribution proof bundle"
native_proof_tree_sha=$(immutable_tree_sha256 "$native_proof_bundle")
distribution_proof_tree_sha=$(immutable_tree_sha256 "$distribution_proof_bundle")

native_output=$(
  "$NATIVE_VERIFIER" \
    --repository "$repository" \
    --bundle "$native_proof_bundle" \
    --gradle "$gradle" \
    --java "$java" \
    --cargo "$cargo" \
    --rustc "$rustc" \
    --git "$git_tool"
) || fail "native proof bundle failed source-bound verification"
[[ "$(printf '%s\n' "$native_output" | grep -c "^source_sha=$source_sha$")" -eq 1 \
  && "$(printf '%s\n' "$native_output" \
    | grep -c '^verified_rows=NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE$')" \
    -eq 1 ]] || fail "native proof verifier emitted unsupported source or row authority"

distribution_output=$(
  "$DISTRIBUTION_VERIFIER" \
    --repository "$repository" \
    --bundle "$distribution_proof_bundle" \
    --artifact-repository "$first_artifact_repository" \
    --expected-git "$git_tool" \
    --expected-gradle "$gradle" \
    --expected-java-home "$java_home" \
    --expected-libsodium "$libsodium" \
    --expected-libblst "$libblst" \
    --expected-libsecp256k1 "$libsecp256k1"
) || fail "distribution proof bundle failed source-bound verification"
[[ "$(printf '%s\n' "$distribution_output" | grep -c "^source_sha=$source_sha$")" \
    -eq 1 \
  && "$(printf '%s\n' "$distribution_output" \
    | grep -c '^verified_rows=DIST-BITGONG,DIST-KALXAS$')" -eq 1 ]] \
  || fail "distribution proof verifier emitted unsupported source or row authority"

cmp -s "$first_refresh_table" "$second_refresh_table" \
  || fail "independent refreshed R12 tables differ"
cmp -s "$first_observations" "$second_observations" \
  || fail "independent R12 observations differ"
for immutable in "$artifact_tuple" "$two_build_proof" \
  "$zw3rk_review_attestation" "$bitgongjakso_review_attestation" \
  "$kalxas_review_attestation"; do
  assert_immutable_regular_file "$immutable" "proof input"
done
for owner in zw3rk bitgongjakso kalxas; do
  eval "candidate=\${${owner}_candidate}"
  eval "attestation=\${${owner}_review_attestation}"
  eval "owner_bundle=\${${owner}_owner_proof_bundle}"
  assert_immutable_tree "$candidate" "$owner candidate"
  assert_immutable_tree "$owner_bundle" "$owner owner proof bundle"
  validate_candidate "$candidate" "$owner"
  "$OWNER_VERIFIER" \
    --repository "$repository" \
    --bundle "$owner_bundle" \
    --owner "$owner" \
    --cut-sha "$source_sha" \
    --version "$version" >/dev/null \
    || fail "$owner owner proof bundle failed source-bound verification"
done

proof_value() {
  local key=$1
  awk -F= -v wanted="$key" '$1 == wanted { print substr($0, length($1) + 2) }' \
    "$two_build_proof"
}

proof_gradle=$(canonical_existing_file \
  "$(proof_value gradle_executable)" "two-build proof Gradle executable")
[[ "$(sha256_file "$proof_gradle")" == \
  "$(proof_value gradle_executable_sha256)" ]] \
  || fail "Gradle executable bytes differ from the two-build proof"
[[ "$(proof_value gradle_version)" == 9.4.1 ]] \
  || fail "two-build proof Gradle version differs from 9.4.1"
proof_version_cache=$(
  canonical_existing_directory \
    "$(proof_value gradle_version_cache)" "two-build proof Gradle version cache"
)
[[ "$(path_identity "$proof_version_cache")" == \
  "$(proof_value gradle_version_cache_identity)" ]] \
  || fail "Gradle version cache identity changed after the two-build proof"
case "$output" in
  "$proof_version_cache"|"$proof_version_cache"/*)
    fail "output must be outside the Gradle version cache"
    ;;
esac

first_source_checkout=$(
  canonical_existing_directory \
    "$(proof_value first_source_checkout)" "first proof source checkout"
)
second_source_checkout=$(
  canonical_existing_directory \
    "$(proof_value second_source_checkout)" "second proof source checkout"
)
for checkout in "$first_source_checkout" "$second_source_checkout"; do
  [[ "$(git -C "$checkout" rev-parse --verify "HEAD^{commit}")" == "$source_sha" ]] \
    || fail "proof source checkout HEAD differs from source SHA"
  [[ -z $(git -C "$checkout" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "proof source checkout is dirty"
  [[ ! -e "$checkout/.git/objects/info/alternates" ]] \
    || fail "proof source checkout uses forbidden Git alternates"
done
[[ "$(proof_value first_source_checkout_identity)" == \
  "$(path_identity "$first_source_checkout")" ]] \
  || fail "first proof source checkout identity changed"
[[ "$(proof_value second_source_checkout_identity)" == \
  "$(path_identity "$second_source_checkout")" ]] \
  || fail "second proof source checkout identity changed"
[[ "$(proof_value first_repository)" == "$first_artifact_repository" \
  && "$(proof_value first_repository_identity)" == \
    "$(path_identity "$first_artifact_repository")" ]] \
  || fail "first artifact repository differs from the two-build proof"
[[ "$(proof_value second_repository)" == "$second_artifact_repository" \
  && "$(proof_value second_repository_identity)" == \
    "$(path_identity "$second_artifact_repository")" ]] \
  || fail "second artifact repository differs from the two-build proof"
[[ "$(proof_value first_gradle_cache)" == "$first_gradle_cache" \
  && "$(proof_value first_gradle_cache_identity)" == \
    "$(path_identity "$first_gradle_cache")" ]] \
  || fail "first Gradle cache differs from the two-build proof"
[[ "$(proof_value second_gradle_cache)" == "$second_gradle_cache" \
  && "$(proof_value second_gradle_cache_identity)" == \
    "$(path_identity "$second_gradle_cache")" ]] \
  || fail "second Gradle cache differs from the two-build proof"
first_tree=$(artifact_tree_sha256 "$first_artifact_repository")
second_tree=$(artifact_tree_sha256 "$second_artifact_repository")
[[ "$first_tree" == "$second_tree" \
  && "$first_tree" == "$(proof_value repository_tree_sha256)" \
  && "$first_tree" == "$(proof_value first_repository_tree_sha256)" \
  && "$second_tree" == "$(proof_value second_repository_tree_sha256)" ]] \
  || fail "artifact repository trees differ from the two-build proof"
assert_independent_regular_files \
  "$first_source_checkout" "$second_source_checkout" "proof source checkouts"
assert_independent_regular_files \
  "$first_artifact_repository" "$second_artifact_repository" \
  "proof artifact repositories"

for artifact_repository in \
  "$first_artifact_repository" "$second_artifact_repository"; do
  "$ARTIFACT_VERIFIER" \
    --source-repository "$repository" \
    --source-sha "$source_sha" \
    --artifact-tuple "$artifact_tuple" \
    "$artifact_repository" >/dev/null \
    || fail "artifact repository failed the source-bound tuple verifier"
done

input_files=(
  "$native_proof_bundle/manifest.tsv"
  "$distribution_proof_bundle/manifest.tsv"
  "$accepted_table"
  "$first_refresh_table"
  "$first_observations"
  "$second_refresh_table"
  "$second_observations"
  "$artifact_tuple"
  "$two_build_proof"
  "$zw3rk_candidate/candidate-manifest.tsv"
  "$zw3rk_review_attestation"
  "$zw3rk_owner_proof_bundle/manifest.tsv"
  "$bitgongjakso_candidate/candidate-manifest.tsv"
  "$bitgongjakso_review_attestation"
  "$bitgongjakso_owner_proof_bundle/manifest.tsv"
  "$kalxas_candidate/candidate-manifest.tsv"
  "$kalxas_review_attestation"
  "$kalxas_owner_proof_bundle/manifest.tsv"
)
declare -a input_hashes=()
for input_file in "${input_files[@]}"; do
  input_hashes+=("$(sha256_file "$input_file")")
done

output_parent=${output%/*}
output_name=${output##*/}
stage=$(mktemp -d "$output_parent/.${output_name}.staging.XXXXXX")
published=0
cleanup() {
  if [[ "$published" -eq 0 ]]; then
    if [[ -d "${stage-}" ]]; then
      find "$stage" -type d -exec chmod u+rwx {} + 2>/dev/null || true
      rm -rf "$stage"
    fi
    if [[ -d "$output" ]]; then
      find "$output" -type d -exec chmod u+rwx {} + 2>/dev/null || true
      rm -rf "$output"
    fi
  fi
}
trap cleanup EXIT

mkdir -p "$stage/inputs" "$stage/r12" "$stage/proofs/native" \
  "$stage/proofs/distribution"
for owner in zw3rk bitgongjakso kalxas; do
  mkdir -p "$stage/owners/$owner"
done
install -m 0400 "$artifact_tuple" "$stage/inputs/artifact-tuple.properties"
install -m 0400 "$two_build_proof" "$stage/inputs/two-build-proof.properties"
install -m 0400 "$accepted_table" "$stage/r12/accepted-table.tsv"
install -m 0400 "$first_refresh_table" "$stage/r12/refresh-table.tsv"
install -m 0400 "$first_observations" "$stage/r12/observations.tsv"
cp -R "$native_proof_bundle/." "$stage/proofs/native/"
cp -R "$distribution_proof_bundle/." "$stage/proofs/distribution/"
find "$stage/proofs" -type f -exec chmod 0400 {} +
find "$stage/proofs" -type d -exec chmod 0500 {} +
assert_immutable_tree "$stage/proofs/native" "captured native proof bundle"
assert_immutable_tree "$stage/proofs/distribution" \
  "captured distribution proof bundle"
[[ "$(immutable_tree_sha256 "$stage/proofs/native")" == "$native_proof_tree_sha" ]] \
  || fail "captured native proof bytes differ from the caller bundle"
[[ "$(immutable_tree_sha256 "$stage/proofs/distribution")" == \
  "$distribution_proof_tree_sha" ]] \
  || fail "captured distribution proof bytes differ from the caller bundle"
for owner in zw3rk bitgongjakso kalxas; do
  eval "candidate=\${${owner}_candidate}"
  eval "attestation=\${${owner}_review_attestation}"
  eval "owner_bundle=\${${owner}_owner_proof_bundle}"
  install -m 0400 "$candidate/candidate-manifest.tsv" \
    "$stage/owners/$owner/candidate-manifest.tsv"
  install -m 0400 "$attestation" \
    "$stage/owners/$owner/review-attestation.properties"
  install -m 0400 "$owner_bundle/manifest.tsv" \
    "$stage/owners/$owner/bundle-manifest.tsv"
done

census_base=$(awk -F '\t' 'NR == 2 { print $3 }' "$accepted_table")
manifest="$stage/manifest.tsv"
{
  printf 'format=bean-local-split-acceptance-bundle-v1\n'
  printf 'source_sha=%s\n' "$source_sha"
  printf 'census_base_sha=%s\n' "$census_base"
  printf 'version=%s\n' "$version"
  printf 'decision=ADR-0041\n'
  printf 'authority_scope=LOCAL_THREE_REPOSITORY_SPLIT_ONLY\n'
  printf \
    'machine_proof_scope=artifact+configuration+native+distribution+global-closure\n'
  printf 'path\tsha256\n'
  (
    cd "$stage"
    find inputs owners proofs r12 -type f -print \
      | LC_ALL=C sort \
      | while IFS= read -r path; do
        printf '%s\t%s\n' "$path" "$(sha256_file "$stage/$path")"
      done
  )
} >"$manifest"
chmod 0400 "$manifest"
find "$stage" -type d -exec chmod 0500 {} +

stage_output=$(
  "$VERIFIER" \
    --repository "$repository" \
    --bundle "$stage" \
    --accepted-table "$accepted_table" \
    --proof-tool-root "$proof_tool_root" \
    --artifact-repository "$first_artifact_repository" \
    --expected-git "$git_tool" \
    --expected-gradle "$gradle" \
    --expected-java "$java" \
    --expected-cargo "$cargo" \
    --expected-rustc "$rustc" \
    --expected-java-home "$java_home" \
    --expected-libsodium "$libsodium" \
    --expected-libblst "$libblst" \
    --expected-libsecp256k1 "$libsecp256k1" \
    --artifact-tuple "$artifact_tuple" \
    --zw3rk-owner-proof-bundle "$zw3rk_owner_proof_bundle" \
    --bitgongjakso-owner-proof-bundle "$bitgongjakso_owner_proof_bundle" \
    --kalxas-owner-proof-bundle "$kalxas_owner_proof_bundle"
) || fail "staged acceptance bundle failed source-bound verification"

for index in "${!input_files[@]}"; do
  [[ "$(sha256_file "${input_files[$index]}")" == "${input_hashes[$index]}" ]] \
    || fail "proof input changed during acceptance packaging"
done
assert_immutable_tree "$native_proof_bundle" "native proof bundle"
assert_immutable_tree "$distribution_proof_bundle" "distribution proof bundle"
[[ "$(immutable_tree_sha256 "$native_proof_bundle")" == "$native_proof_tree_sha" ]] \
  || fail "native proof caller bytes changed during acceptance packaging"
[[ "$(immutable_tree_sha256 "$distribution_proof_bundle")" == \
  "$distribution_proof_tree_sha" ]] \
  || fail "distribution proof caller bytes changed during acceptance packaging"
[[ ! -e "$output" && ! -L "$output" ]] \
  || fail "output target was claimed during acceptance publication"
mkdir -m 0700 "$output" 2>/dev/null \
  || fail "output target was claimed during acceptance publication"
find "$stage" -type d -exec chmod u+rwx {} +
shopt -s dotglob nullglob
stage_entries=("$stage"/*)
shopt -u dotglob nullglob
mv "${stage_entries[@]}" "$output/"
rmdir "$stage"
find "$output" -type d -exec chmod 0500 {} +

published_output=$(
  "$VERIFIER" \
    --repository "$repository" \
    --bundle "$output" \
    --accepted-table "$accepted_table" \
    --proof-tool-root "$proof_tool_root" \
    --artifact-repository "$first_artifact_repository" \
    --expected-git "$git_tool" \
    --expected-gradle "$gradle" \
    --expected-java "$java" \
    --expected-cargo "$cargo" \
    --expected-rustc "$rustc" \
    --expected-java-home "$java_home" \
    --expected-libsodium "$libsodium" \
    --expected-libblst "$libblst" \
    --expected-libsecp256k1 "$libsecp256k1" \
    --artifact-tuple "$artifact_tuple" \
    --zw3rk-owner-proof-bundle "$zw3rk_owner_proof_bundle" \
    --bitgongjakso-owner-proof-bundle "$bitgongjakso_owner_proof_bundle" \
    --kalxas-owner-proof-bundle "$kalxas_owner_proof_bundle"
) || fail "published acceptance bundle failed source-bound verification"
[[ "$published_output" == "$stage_output" ]] \
  || fail "published acceptance identity differs from staging"
published=1
printf '%s\n' "$published_output"
printf 'PASS: packaged local split acceptance bundle: %s\n' "$output"
