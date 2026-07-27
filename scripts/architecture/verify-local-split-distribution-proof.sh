#!/usr/bin/env bash
# Verify an immutable local-only distribution proof used by the three-owner split.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
bundle=
artifact_repository=
expected_git=
expected_gradle=
expected_java_home=
expected_libsodium=
expected_libblst=
expected_libsecp256k1=
allow_fixture=0

usage() {
  cat <<'USAGE'
Usage: verify-local-split-distribution-proof.sh \
  [--allow-fixture] \
  --repository CLEAN_GIT_TOP --bundle IMMUTABLE_DISTRIBUTION_PROOF \
  --artifact-repository VERIFIED_ARTIFACT_REPOSITORY \
  --expected-git IMMUTABLE_EXECUTABLE --expected-gradle IMMUTABLE_EXECUTABLE \
  --expected-java-home IMMUTABLE_JDK \
  --expected-libsodium DIRECTORY --expected-libblst DIRECTORY \
  --expected-libsecp256k1 DIRECTORY

This verifies local ADR-0041 machine evidence only. It grants no remote, deployment,
durable-publication, live-system, credential-transfer, or cross-platform authority.
The fixture flag is test-only and must never be used by an acceptance packager.
USAGE
}

fail() {
  printf 'verify-local-split-distribution-proof: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --allow-fixture) allow_fixture=1 ;;
    --repository) shift; repository=${1-} ;;
    --bundle) shift; bundle=${1-} ;;
    --artifact-repository) shift; artifact_repository=${1-} ;;
    --expected-git) shift; expected_git=${1-} ;;
    --expected-gradle) shift; expected_gradle=${1-} ;;
    --expected-java-home) shift; expected_java_home=${1-} ;;
    --expected-libsodium) shift; expected_libsodium=${1-} ;;
    --expected-libblst) shift; expected_libblst=${1-} ;;
    --expected-libsecp256k1) shift; expected_libsecp256k1=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$bundle" ]] || fail "--bundle is required"
for required in artifact_repository expected_git expected_gradle expected_java_home \
  expected_libsodium expected_libblst expected_libsecp256k1; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

canonical_directory() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$physical" == "$path" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_git_top() {
  local path=$1
  local label=$2
  path=$(canonical_directory "$path" "$label")
  local top
  top=$("$expected_git" -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
  top=$(cd "$top" && pwd -P)
  [[ "$path" == "$top" ]] || fail "$label must name its true Git top-level"
  printf '%s\n' "$path"
}

canonical_file() {
  local path=$1
  local label=$2
  LC_ALL=C perl -e 'exit($ARGV[0] =~ /[\x00-\x1f\x7f=]/ ? 1 : 0)' "$path" \
    || fail "$label path contains a forbidden byte"
  [[ "$path" == /* && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an absolute existing non-symlink regular file"
  local parent name
  parent=$(canonical_directory "${path%/*}" "$label parent")
  name=${path##*/}
  [[ "$path" == "$parent/$name" ]] || fail "$label must be canonical"
  printf '%s\n' "$path"
}

canonical_executable() {
  local path=$1
  local label=$2
  path=$(canonical_file "$path" "$label")
  [[ -x "$path" ]] || fail "$label must be executable"
  printf '%s\n' "$path"
}

canonical_followed_file() {
  local path=$1
  local label=$2
  local resolved
  resolved=$(perl -MCwd=abs_path -e '
    my $path = abs_path(shift);
    defined($path) or exit 1;
    print $path;
  ' "$path") || fail "$label cannot be resolved"
  canonical_file "$resolved" "$label"
}

path_identity() {
  if stat -c '%d:%i' "$1" >/dev/null 2>&1; then
    stat -c '%d:%i' "$1"
  else
    stat -f '%d:%i' "$1"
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

assert_immutable_file() {
  local path=$1
  local label=$2
  local mode
  mode=$(entry_mode "$path")
  (( (8#$mode & 8#222) == 0 )) || fail "$label must be immutable"
  [[ $(entry_links "$path") == 1 ]] || fail "$label must not be a hard link"
}

resolve_runtime_library() {
  local directory=$1
  local pattern=$2
  local label=$3
  local selected
  selected=$(
    find -L "$directory" -maxdepth 1 -type f -name "$pattern" -print \
      | LC_ALL=C sort \
      | awk 'NR == 1 { first = $0 } END { if (length(first)) print first }'
  )
  [[ -n "$selected" ]] || fail "$label is absent from $directory"
  canonical_followed_file "$selected" "$label"
}

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

expected_git=$(canonical_executable "$expected_git" "expected Git executable")
expected_gradle=$(canonical_executable "$expected_gradle" "expected Gradle executable")
ROOT=$(canonical_git_top "$ROOT" "verifier script root")
repository=$(canonical_git_top "$repository" "repository")
bundle=$(canonical_directory "$bundle" "distribution proof bundle")
artifact_repository=$(canonical_directory "$artifact_repository" "artifact repository")
expected_java_home=$(canonical_directory "$expected_java_home" "expected JAVA_HOME")
expected_libsodium=$(canonical_directory "$expected_libsodium" "expected libsodium directory")
expected_libblst=$(canonical_directory "$expected_libblst" "expected blst directory")
expected_libsecp256k1=$(
  canonical_directory "$expected_libsecp256k1" "expected secp256k1 directory"
)
case "$repository" in
  "$ROOT"|"$ROOT"/*) fail "verifier and candidate source repositories must be disjoint" ;;
esac
case "$ROOT" in
  "$repository"/*) fail "verifier and candidate source repositories must be disjoint" ;;
esac
[[ "$(path_identity "$ROOT")" != "$(path_identity "$repository")" ]] \
  || fail "verifier and candidate source repositories must have distinct identities"

source_sha=$("$expected_git" -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository has no readable HEAD"
source_tree=$("$expected_git" -C "$repository" rev-parse --verify "HEAD^{tree}" 2>/dev/null) \
  || fail "repository has no readable HEAD tree"
[[ -z $("$expected_git" -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean"
root_sha=$("$expected_git" -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "verifier script root has no readable HEAD"
[[ "$root_sha" == "$source_sha" ]] \
  || fail "verifier script root HEAD differs from repository HEAD"
[[ -z $("$expected_git" -C "$ROOT" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "verifier script root must be clean"

root_verifier="$ROOT/scripts/architecture/verify-local-split-distribution-proof.sh"
committed_verifier="$repository/scripts/architecture/verify-local-split-distribution-proof.sh"
root_owner_verifier="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
committed_owner_verifier="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
root_artifact_verifier="$ROOT/scripts/verify-local-artifact-repository.sh"
committed_artifact_verifier="$repository/scripts/verify-local-artifact-repository.sh"
for path in \
  "$root_verifier" "$committed_verifier" \
  "$root_owner_verifier" "$committed_owner_verifier" \
  "$root_artifact_verifier" "$committed_artifact_verifier"; do
  [[ -x "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "a source-bound verifier is absent, non-executable, or a symlink"
done
[[ $(sha256_file "$root_verifier") == "$(sha256_file "$committed_verifier")" ]] \
  || fail "committed distribution verifier differs from the executing verifier"
[[ $(sha256_file "$root_owner_verifier") == \
  "$(sha256_file "$committed_owner_verifier")" ]] \
  || fail "committed owner verifier differs from the executing verifier"
[[ $(sha256_file "$root_artifact_verifier") == \
  "$(sha256_file "$committed_artifact_verifier")" ]] \
  || fail "committed artifact verifier differs from the executing verifier"

case "$(uname -s)" in
  Darwin) runtime_extension=dylib ;;
  Linux) runtime_extension=so ;;
  *) fail "unsupported runtime-tool OS" ;;
esac
expected_java=$(
  canonical_followed_file "$expected_java_home/bin/java" "expected Java executable"
)
expected_release=$(canonical_file "$expected_java_home/release" "expected JDK release")
expected_sodium=$(resolve_runtime_library \
  "$expected_libsodium" "libsodium.$runtime_extension" "expected libsodium runtime")
expected_blst=$(resolve_runtime_library \
  "$expected_libblst" "libblst.$runtime_extension" "expected blst runtime")
expected_secp=$(resolve_runtime_library \
  "$expected_libsecp256k1" "libsecp256k1.$runtime_extension" \
  "expected secp256k1 runtime")
for runtime_file in \
  "$expected_git" "$expected_gradle" "$expected_java" "$expected_release" \
  "$expected_sodium" "$expected_blst" "$expected_secp"; do
  assert_immutable_file "$runtime_file" "expected runtime authority file"
done
runtime_tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-distribution-runtime-verify.XXXXXX")
trap 'rm -rf "$runtime_tmp"' EXIT
gradle_version=$(
  GRADLE_USER_HOME="$runtime_tmp/gradle-version-cache" \
    "$expected_gradle" --version 2>/dev/null \
    | awk '/^Gradle / && !seen { version = $2; seen = 1 } END { if (seen) print version }'
)
[[ "$gradle_version" == 9.4.1 ]] || fail "expected Gradle 9.4.1"
java_version=$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$expected_release")
[[ -n "$java_version" ]] || fail "expected JDK release omits JAVA_VERSION"
runtime_expected="$runtime_tmp/runtime-tools.tsv"
{
  printf 'role\tpath\tidentity\tmode\tsha256\tversion\n'
  printf 'git_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$expected_git" "$(path_identity "$expected_git")" "$(entry_mode "$expected_git")" \
    "$(sha256_file "$expected_git")" \
    "$("$expected_git" --version | sed 's/^git version //')"
  printf 'gradle_executable\t%s\t%s\t%s\t%s\t%s\n' \
    "$expected_gradle" "$(path_identity "$expected_gradle")" \
    "$(entry_mode "$expected_gradle")" "$(sha256_file "$expected_gradle")" \
    "$gradle_version"
  for role_path in \
    "java_executable:$expected_java" "jdk_release:$expected_release"; do
    role=${role_path%%:*}
    path=${role_path#*:}
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
      "$role" "$path" "$(path_identity "$path")" "$(entry_mode "$path")" \
      "$(sha256_file "$path")" "$java_version"
  done
  for role_path in \
    "libsodium_library:$expected_sodium" \
    "libblst_library:$expected_blst" \
    "libsecp256k1_library:$expected_secp"; do
    role=${role_path%%:*}
    path=${role_path#*:}
    printf '%s\t%s\t%s\t%s\t%s\tpackaged-input\n' \
      "$role" "$path" "$(path_identity "$path")" "$(entry_mode "$path")" \
      "$(sha256_file "$path")"
  done
} >"$runtime_expected"

validation=$(
  LC_ALL=C perl -MDigest::SHA=sha256_hex -MFile::Find -MJSON::PP - \
    "$bundle" "$repository" "$source_sha" "$source_tree" "$allow_fixture" \
    "$ROOT" "$artifact_repository" "$runtime_expected" \
    "$(path_identity "$bundle")" "$(path_identity "$artifact_repository")" <<'PERL'
use strict;
use warnings;
use Digest::SHA qw(sha256_hex);
use File::Find;
use JSON::PP;

my (
  $bundle, $repository, $source_sha, $source_tree, $allow_fixture,
  $coordinator_repository, $artifact_repository, $runtime_expected,
  $bundle_identity, $artifact_repository_identity
) = @ARGV;

sub slurp {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or die "cannot read $label: $!\n";
  local $/;
  my $bytes = <$fh>;
  close $fh or die "cannot close $label: $!\n";
  return $bytes;
}

sub safe_text {
  my ($bytes, $label) = @_;
  die "$label must have exactly one final newline\n"
    unless defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/;
  die "$label contains a forbidden control byte\n"
    if $bytes =~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/ || index($bytes, "\r") >= 0;
}

sub safe_path {
  my ($path, $label) = @_;
  die "$label contains an unsafe path: $path\n"
    unless length($path)
      && $path !~ m{\A/}
      && $path ne "."
      && $path ne ".."
      && $path !~ m{\A\.\./}
      && $path !~ m{/\.\.(?:/|\z)}
      && $path !~ m{//}
      && $path !~ m{/\z}
      && $path =~ /\A[A-Za-z0-9._\/-]+\z/;
}

sub safe_tree_path {
  my ($path, $label) = @_;
  die "$label contains an unsafe tree path\n"
    unless length($path)
      && $path !~ /[\x00-\x1f\x7f]/
      && $path !~ m{\A/}
      && $path ne "."
      && $path ne ".."
      && $path !~ m{\A\.\./}
      && $path !~ m{/\.\.(?:/|\z)}
      && $path !~ m{//}
      && $path !~ m{/\z};
}

sub parse_properties {
  my ($path, $label, @keys) = @_;
  my $bytes = slurp($path, $label);
  safe_text($bytes, $label);
  my @line = split /\n/, $bytes;
  die "$label is malformed\n" unless @line == @keys;
  my %value;
  for my $index (0 .. $#keys) {
    my ($key, $entry) = split /=/, $line[$index], 2;
    die "$label is malformed\n"
      unless defined($entry)
        && $key eq $keys[$index]
        && length($entry)
        && index($entry, "=") < 0;
    $value{$key} = $entry;
  }
  return \%value;
}

sub parse_tree_ledger {
  my ($path, $label) = @_;
  my $bytes = slurp($path, $label);
  safe_text($bytes, $label);
  my @line = split /\n/, $bytes;
  die "$label has the wrong tree-ledger header\n"
    unless @line && shift(@line) eq "type\tmode\tpath\tsize\tsha256";
  die "$label tree ledger has no entries\n" unless @line;
  my (%entry, @order);
  for my $line (@line) {
    my ($type, $mode, $relative, $size, $sha, @extra) = split /\t/, $line, -1;
    die "$label tree-ledger row is malformed\n"
      unless !@extra
        && defined($sha)
        && ($type eq "directory" || $type eq "file")
        && $mode =~ /\A[0-7]{4}\z/
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/;
    safe_tree_path($relative, $label);
    die "$label repeats tree path: $relative\n" if exists $entry{$relative};
    if ($type eq "directory") {
      die "$label directory row is malformed: $relative\n"
        unless $size eq "0" && $sha eq "-";
    } else {
      die "$label file row is malformed: $relative\n"
        unless $sha =~ /\A[0-9a-f]{64}\z/;
    }
    $entry{$relative} = {
      type => $type,
      mode => $mode,
      size => $size,
      sha => $sha,
    };
    push @order, $relative;
  }
  die "$label tree paths are not strictly sorted\n"
    unless join("\0", @order) eq join("\0", sort @order);
  for my $relative (keys %entry) {
    my $parent = $relative;
    while ($parent =~ s{/[^/]+\z}{}) {
      die "$label omits parent directory: $parent\n"
        unless exists($entry{$parent}) && $entry{$parent}{type} eq "directory";
    }
  }
  return (\%entry, $bytes);
}

sub require_terminal_log {
  my ($payload, $bundle, $relative, $label, $terminal) = @_;
  die "distribution proof omits required execution log: $relative\n"
    unless exists $payload->{$relative};
  my $bytes = slurp("$bundle/$relative", $label);
  safe_text($bytes, $label);
  my $prefix = $bytes;
  $prefix =~ s/\Q$terminal\E\n\z//;
  die "$label terminal marker mismatch\n"
    unless $bytes =~ /\Q$terminal\E\n\z/
      && $prefix =~ /[^\s]/;
}

sub parse_contents_ledger {
  my ($bytes, $label) = @_;
  safe_text($bytes, $label);
  my @line = split /\n/, $bytes;
  die "$label header mismatch\n"
    unless @line && shift(@line) eq "path\tsha256\tmode\tsize";
  die "$label has no entries\n" unless @line;
  my (%entry, @order);
  for my $line (@line) {
    my ($path, $sha, $mode, $size, @extra) = split /\t/, $line, -1;
    die "$label row is malformed\n"
      unless !@extra
        && defined($size)
        && $sha =~ /\A[0-9a-f]{64}\z/
        && $mode =~ /\A[0-7]{4}\z/
        && $size =~ /\A(?:0|[1-9][0-9]*)\z/;
    safe_tree_path($path, $label);
    die "$label repeats path: $path\n" if exists $entry{$path};
    $entry{$path} = { sha => $sha, mode => $mode, size => $size };
    push @order, $path;
  }
  die "$label paths are not strictly sorted\n"
    unless join("\0", @order) eq join("\0", sort @order);
  return \%entry;
}

my @manifest_key = qw(
  format source_sha source_tree version platform scope authority
);
my $manifest_bytes = slurp("$bundle/manifest.tsv", "distribution proof manifest");
safe_text($manifest_bytes, "distribution proof manifest");
my @manifest_line = split /\n/, $manifest_bytes;
die "distribution proof manifest is truncated\n"
  unless @manifest_line >= @manifest_key + 2;
my %manifest;
for my $index (0 .. $#manifest_key) {
  my ($key, $value) = split /=/, $manifest_line[$index], 2;
  die "distribution proof manifest metadata is malformed\n"
    unless defined($value)
      && $key eq $manifest_key[$index]
      && length($value)
      && index($value, "=") < 0;
  $manifest{$key} = $value;
}
die "distribution proof manifest format mismatch\n"
  unless $manifest{format} eq "bean-local-split-distribution-proof-v1";
die "bundle source SHA differs from repository HEAD\n"
  unless $manifest{source_sha} eq $source_sha;
die "bundle source tree differs from repository HEAD tree\n"
  unless $manifest{source_tree} eq $source_tree;
die "distribution proof version mismatch\n"
  unless $manifest{version} eq "0.1.0-cut." . substr($source_sha, 0, 12);
die "distribution proof platform is malformed\n"
  unless $manifest{platform} =~ /\A(?:darwin|linux|fixture)\/(?:aarch64|x86_64|fixture)\z/;
die "distribution proof scope mismatch\n"
  unless $manifest{scope}
    eq "node-distribution-packaged-native-smoke+bitgong-wire+owner-install-dist";
die "distribution proof authority mismatch\n"
  unless $manifest{authority}
    eq "ADR-0041-LOCAL-ONLY-NOT-REMOTE-NOT-DEPLOYMENT-NOT-D08";
die "fixture proof requires --allow-fixture\n"
  if $manifest{platform} eq "fixture/fixture" && !$allow_fixture;
die "--allow-fixture cannot authorize a production-platform proof\n"
  if $manifest{platform} ne "fixture/fixture" && $allow_fixture;
die "distribution proof manifest columns mismatch\n"
  unless $manifest_line[@manifest_key] eq "path\tsha256";

my (%payload, @payload_order);
for my $index (@manifest_key + 1 .. $#manifest_line) {
  my ($path, $sha, @extra) = split /\t/, $manifest_line[$index], -1;
  die "distribution proof manifest payload row is malformed\n"
    unless !@extra && defined($sha) && $sha =~ /\A[0-9a-f]{64}\z/;
  safe_path($path, "distribution proof manifest");
  die "distribution proof manifest repeats path: $path\n" if exists $payload{$path};
  $payload{$path} = $sha;
  push @payload_order, $path;
}
die "distribution proof manifest has no payload\n" unless @payload_order;
my @sorted_payload = sort @payload_order;
die "distribution proof manifest payload paths are not strictly sorted\n"
  unless join("\0", @payload_order) eq join("\0", @sorted_payload);

my (%actual_file, %actual_dir);
my @root_stat = lstat($bundle);
die "cannot inspect distribution proof bundle\n" unless @root_stat;
die "distribution proof bundle must be immutable\n" if $root_stat[2] & 0222;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $absolute = $File::Find::name;
      return if $absolute eq $bundle;
      (my $relative = $absolute) =~ s{\A\Q$bundle/\E}{};
      safe_path($relative, "distribution proof bundle");
      my @stat = lstat($absolute);
      die "cannot inspect distribution proof entry: $relative\n" unless @stat;
      if (-d _) {
        die "distribution proof entry must be immutable: $relative\n"
          if $stat[2] & 0222;
        $actual_dir{$relative} = 1;
      } elsif (-f _) {
        die "distribution proof entry must be immutable: $relative\n"
          if $stat[2] & 0222;
        die "distribution proof file must not be a hard link: $relative\n"
          unless $stat[3] == 1;
        $actual_file{$relative} = 1;
      } else {
        die "distribution proof contains a symlink or special entry: $relative\n";
      }
    },
  },
  $bundle,
);

my %expected_file = (%payload, "manifest.tsv" => sha256_hex($manifest_bytes));
my %expected_dir;
for my $path (keys %expected_file) {
  my $parent = $path;
  while ($parent =~ s{/[^/]+\z}{}) {
    $expected_dir{$parent} = 1;
  }
}
die "distribution proof bundle file inventory differs\n"
  unless join("\0", sort keys %actual_file) eq join("\0", sort keys %expected_file);
die "distribution proof bundle directory inventory differs\n"
  unless join("\0", sort keys %actual_dir) eq join("\0", sort keys %expected_dir);
for my $path (@payload_order) {
  die "payload SHA-256 mismatch: $path\n"
    unless sha256_hex(slurp("$bundle/$path", $path)) eq $payload{$path};
}

my @execution_key = qw(
  format source_sha source_tree version platform git_version gradle_version
  git_executable_sha256 gradle_executable_sha256 jdk_release_sha256
  clone_mode clone_count gradle_cache_mode build_cache rerun_tasks
  dependency_verification alternates shared_inodes node_repository_equality
  node_extraction_equality native_smoke_count closure_check_count
  bitgong_consumer_count owner_install_dist_count census_authority
  runtime_tools_sha256 artifact_snapshot_tree_sha256 census_rows_sha256
  runs_sha256
  supported_api_table_sha256 authority
);
my $execution = parse_properties(
  "$bundle/execution.properties", "execution properties", @execution_key
);
die "execution format mismatch\n"
  unless $execution->{format} eq "bean-local-split-distribution-execution-v1";
die "execution source SHA mismatch\n" unless $execution->{source_sha} eq $source_sha;
die "execution source tree mismatch\n" unless $execution->{source_tree} eq $source_tree;
die "execution version mismatch\n" unless $execution->{version} eq $manifest{version};
die "execution platform mismatch\n" unless $execution->{platform} eq $manifest{platform};
if ($manifest{platform} ne "fixture/fixture") {
  die "production Git version mismatch\n" unless $execution->{git_version} eq "2.54.0";
  die "production Gradle version mismatch\n"
    unless $execution->{gradle_version} eq "9.4.1";
}
die "execution tool SHA-256 is malformed\n"
  unless $execution->{git_executable_sha256} =~ /\A[0-9a-f]{64}\z/
    && $execution->{gradle_executable_sha256} =~ /\A[0-9a-f]{64}\z/
    && $execution->{jdk_release_sha256} =~ /\A[0-9a-f]{64}\z/;
die "execution clone contract mismatch\n"
  unless $execution->{clone_mode} eq "no-local-no-hardlinks"
    && $execution->{clone_count} eq "2";
die "execution Gradle isolation mismatch\n"
  unless $execution->{gradle_cache_mode} eq "unique-absent"
    && $execution->{build_cache} eq "disabled"
    && $execution->{rerun_tasks} eq "required"
    && $execution->{dependency_verification} eq "strict";
die "execution object isolation mismatch\n"
  unless $execution->{alternates} eq "absent"
    && $execution->{shared_inodes} eq "absent";
die "execution equality mismatch\n"
  unless $execution->{node_repository_equality} eq "byte-exact"
    && $execution->{node_extraction_equality} eq "byte-exact";
die "execution check counts mismatch\n"
  unless $execution->{native_smoke_count} eq "2"
    && $execution->{closure_check_count} eq "2"
    && $execution->{bitgong_consumer_count} eq "1"
    && $execution->{owner_install_dist_count} eq "13";
die "execution supported-API table mismatch\n"
  unless $execution->{supported_api_table_sha256}
    eq sha256_hex(slurp(
      "$repository/config/architecture/bean-supported-api.tsv",
      "committed supported-API table"
    ));
die "execution census authority overclaims native rows\n"
  unless $execution->{census_authority}
    eq "DIST-BITGONG+DIST-KALXAS-only-native-rows-open-d06-d08";
for my $binding (
  [runtime_tools_sha256 => "runtime-tools.tsv"],
  [artifact_snapshot_tree_sha256 => "inputs/artifact-repository-snapshot.tsv"],
  [census_rows_sha256 => "census-rows.tsv"],
  [runs_sha256 => "runs.tsv"],
) {
  my ($key, $relative) = @$binding;
  die "execution binding omits $relative\n" unless exists $payload{$relative};
  die "execution binding mismatch for $relative\n"
    unless $execution->{$key} eq sha256_hex(slurp("$bundle/$relative", $relative));
}
my $runtime_bytes = slurp("$bundle/runtime-tools.tsv", "runtime tool authority");
my $expected_runtime_bytes = slurp($runtime_expected, "expected runtime tool authority");
safe_text($runtime_bytes, "runtime tool authority");
safe_text($expected_runtime_bytes, "expected runtime tool authority");
die "runtime tool authority differs from explicit expected tools\n"
  unless $runtime_bytes eq $expected_runtime_bytes;
my @runtime_line = split /\n/, $runtime_bytes;
die "runtime tool authority header mismatch\n"
  unless shift(@runtime_line) eq "role\tpath\tidentity\tmode\tsha256\tversion";
my %runtime;
for my $line (@runtime_line) {
  my ($role, $path, $identity, $mode, $sha, $version, @extra) =
    split /\t/, $line, -1;
  die "runtime tool authority row is malformed\n"
    unless !@extra
      && defined($version)
      && $role =~ /\A[A-Za-z0-9._-]+\z/
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
      && $identity =~ /\A[0-9]+:[0-9]+\z/
      && $mode =~ /\A[0-7]{3,4}\z/
      && $sha =~ /\A[0-9a-f]{64}\z/
      && length($version);
  die "runtime tool authority repeats $role\n" if exists $runtime{$role};
  $runtime{$role} = { sha => $sha, version => $version };
}
my @runtime_role = qw(
  git_executable gradle_executable java_executable jdk_release
  libsodium_library libblst_library libsecp256k1_library
);
die "runtime tool authority role inventory mismatch\n"
  unless join("\0", sort keys %runtime) eq join("\0", sort @runtime_role);
die "execution Git hash differs from runtime authority\n"
  unless $execution->{git_executable_sha256} eq $runtime{git_executable}{sha};
die "execution Gradle hash differs from runtime authority\n"
  unless $execution->{gradle_executable_sha256} eq $runtime{gradle_executable}{sha};
die "execution JDK release hash differs from runtime authority\n"
  unless $execution->{jdk_release_sha256} eq $runtime{jdk_release}{sha};
die "execution Gradle version differs from runtime authority\n"
  unless $execution->{gradle_version} eq $runtime{gradle_executable}{version};
die "execution authority mismatch\n"
  unless $execution->{authority} eq $manifest{authority};

my ($artifact_snapshot_tree) = parse_tree_ledger(
  "$bundle/inputs/artifact-repository-snapshot.tsv",
  "artifact repository snapshot tree"
);
if ($manifest{platform} eq "fixture/fixture") {
  die "fixture artifact repository snapshot omits artifact.bin\n"
    unless exists($artifact_snapshot_tree->{"artifact.bin"})
      && $artifact_snapshot_tree->{"artifact.bin"}{type} eq "file";
} else {
  die "artifact repository snapshot tree has no Maven evidence directory\n"
    unless exists($artifact_snapshot_tree->{".bean-evidence"})
      && $artifact_snapshot_tree->{".bean-evidence"}{type} eq "directory";
}

my $census_bytes = slurp("$bundle/census-rows.tsv", "census row authority");
safe_text($census_bytes, "census row authority");
my @expected_census = (
  "disposition\trow_id\tkind\tlocal_gate\tcross_platform_gate",
  "PROVED\tDIST-BITGONG\tdistribution\tD-02A\t-",
  "PROVED\tDIST-KALXAS\tdistribution\tD-02A\t-",
  "OPEN\tNATIVE-CRYPTO\tnative\tD-06\tD-08",
  "OPEN\tNATIVE-NODE.DIFFUSION\tnative\tD-06\tD-08",
  "OPEN\tNATIVE-STORAGE\tnative\tD-06\tD-08",
);
die "census row authority is not the exact proved/open row set\n"
  unless $census_bytes eq join("\n", @expected_census) . "\n";

my $supported_table = slurp(
  "$repository/config/architecture/bean-supported-api.tsv",
  "committed supported-API table"
);
safe_text($supported_table, "committed supported-API table");
my (@distribution_row, @native_row);
for my $line (split /\n/, $supported_table) {
  next if $line =~ /\Aid\t/;
  my @field = split /\t/, $line, -1;
  die "committed supported-API row is malformed\n" unless @field == 18;
  push @distribution_row, $field[0] if $field[1] eq "distribution";
  push @native_row, $field[0]
    if $field[1] eq "native" && $field[0] =~ /\ANATIVE-/;
}
die "distribution census rows differ from exact proof scope\n"
  unless join("\0", sort @distribution_row)
    eq join("\0", qw(DIST-BITGONG DIST-KALXAS));
die "native census rows differ from exact open scope\n"
  unless join("\0", sort @native_row)
    eq join("\0", qw(NATIVE-CRYPTO NATIVE-NODE.DIFFUSION NATIVE-STORAGE));

my $runs_bytes = slurp("$bundle/runs.tsv", "structured run ledger");
safe_text($runs_bytes, "structured run ledger");
my @expected_run = (
  "run_id\tcommand\ttool_role\tcache_role\texit_code\tlog\tterminal",
);
for my $run (1, 2) {
  push @expected_run,
    "node-stage-$run\tstage-node-distribution\tgradle_executable\tnode_cache_$run\t0\tnode/run-$run/stage.log\tPASS node distribution stage run $run",
    "node-verify-$run\tverify-node-distribution\tsource_tool\t-\t0\tnode/run-$run/verify.log\tPASS node distribution verify run $run",
    "node-extract-$run\textract-node-distribution\tsource_tool\t-\t0\tnode/run-$run/extract.log\tPASS node distribution extract run $run",
    "native-smoke-$run\tpackaged-native-smoke\tpackaged_node\t-\t0\tnode/native-smoke-$run.log\tPASS native smoke run $run",
    "node-closure-$run\tcheck-node-closure\tsource_tool\t-\t0\tnode/closure-$run.log\tPASS node closure run $run";
}
for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  push @expected_run,
    "owner-install-$owner\towner-install-dist\tgradle_executable\towner_cache_$owner\t0\towners/$owner/gradle.log\tPASS owner installDist $owner";
}
push @expected_run,
  "bitgong-consumer\tbitgong-distribution-consumer\tgradle_executable\tconsumer_cache\t0\tnode/bitgong-consumer.log\tPASS Bitgong external local-N2C distribution consumer";
die "structured run ledger differs from exact execution plan\n"
  unless $runs_bytes eq join("\n", @expected_run) . "\n";
for my $index (1 .. $#expected_run) {
  my @field = split /\t/, $expected_run[$index], -1;
  require_terminal_log(\%payload, $bundle, $field[5], $field[0], $field[6]);
}

my (@repository_tree, @repository_tree_bytes, @extracted_tree, @extracted_tree_bytes);
for my $run (1, 2) {
  my $repository_relative = "node/run-$run/repository-tree.tsv";
  my $extracted_relative = "node/run-$run/extracted-tree.tsv";
  for my $relative ($repository_relative, $extracted_relative) {
    die "distribution proof omits required tree ledger: $relative\n"
      unless exists $payload{$relative};
  }
  ($repository_tree[$run], $repository_tree_bytes[$run]) =
    parse_tree_ledger("$bundle/$repository_relative", $repository_relative);
  ($extracted_tree[$run], $extracted_tree_bytes[$run]) =
    parse_tree_ledger("$bundle/$extracted_relative", $extracted_relative);
}
die "node distribution repositories are not byte-identical\n"
  unless $repository_tree_bytes[1] eq $repository_tree_bytes[2];
die "node distribution extractions are not byte-identical\n"
  unless $extracted_tree_bytes[1] eq $extracted_tree_bytes[2];

my ($proof_os, $proof_arch) = split m{/}, $manifest{platform}, 2;
my $archive = $manifest{platform} eq "fixture/fixture"
  ? "cardano-bean-node-fixture.tar.gz"
  : "cardano-bean-node-$manifest{version}-$proof_os-$proof_arch.tar.gz";
my %expected_repository_file = map { $_ => 1 } (
  $archive, "contents.sha256.tsv", "provenance.properties",
  "sbom.cdx.json", "sha256sums.tsv"
);
die "node distribution repository inventory mismatch\n"
  unless join("\0", sort keys %{$repository_tree[1]})
    eq join("\0", sort keys %expected_repository_file);
for my $path (keys %expected_repository_file) {
  die "node distribution repository contains a non-file: $path\n"
    unless $repository_tree[1]{$path}{type} eq "file";
}

for my $required_directory (qw(bin jdk lib lib-native)) {
  die "node extraction omits required directory: $required_directory\n"
    unless exists($extracted_tree[1]{$required_directory})
      && $extracted_tree[1]{$required_directory}{type} eq "directory";
}
die "node extraction omits executable launcher\n"
  unless exists($extracted_tree[1]{"bin/cardano-bean"})
    && $extracted_tree[1]{"bin/cardano-bean"}{type} eq "file"
    && (oct($extracted_tree[1]{"bin/cardano-bean"}{mode}) & 0111);
for my $native_prefix (qw(libsodium. libblst. libsecp256k1.)) {
  die "node extraction omits packaged native: $native_prefix\n"
    unless grep {
      /\Alib-native\/\Q$native_prefix\E/
        && $extracted_tree[1]{$_}{type} eq "file"
    } keys %{$extracted_tree[1]};
}

for my $run (1, 2) {
  my %retained_evidence;
  for my $name (qw(provenance.properties contents.sha256.tsv sbom.cdx.json sha256sums.tsv)) {
    my $relative = "node/run-$run/evidence/$name";
    die "distribution proof omits node evidence: $relative\n"
      unless exists $payload{$relative};
    my $bytes = slurp("$bundle/$relative", $relative);
    $retained_evidence{$name} = $bytes;
    die "node evidence differs from repository tree ledger: $relative\n"
      unless sha256_hex($bytes) eq $repository_tree[$run]{$name}{sha}
        && length($bytes) == $repository_tree[$run]{$name}{size};
  }
  my $contents = parse_contents_ledger(
    $retained_evidence{"contents.sha256.tsv"},
    "node run $run contents ledger"
  );
  my %extracted_file = map {
    $_ => $extracted_tree[$run]{$_}
  } grep {
    $extracted_tree[$run]{$_}{type} eq "file"
  } keys %{$extracted_tree[$run]};
  die "node contents ledger differs from extracted file inventory\n"
    unless join("\0", sort keys %$contents)
      eq join("\0", sort keys %extracted_file);
  for my $path (keys %extracted_file) {
    die "node contents ledger differs from extracted tree hash: $path\n"
      unless $contents->{$path}{sha} eq $extracted_file{$path}{sha}
        && $contents->{$path}{mode} eq $extracted_file{$path}{mode}
        && $contents->{$path}{size} eq $extracted_file{$path}{size};
  }
  my $provenance = parse_properties(
    "$bundle/node/run-$run/evidence/provenance.properties",
    "node run $run provenance",
    qw(
      authority source_sha version os arch archive archive_format tar_tool
      gzip_tool jdk_release_sha256 jdk_java_version jdk_implementor
      jdk_file_count jar_count launcher_sha256 required_natives
      platform_matrix network_startup_smoke runtime_closure
      runtime_closure_inventory_sha256
    )
  );
  die "node provenance authority mismatch\n"
    unless $provenance->{authority}
      eq "LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08";
  die "node provenance source mismatch\n"
    unless $provenance->{source_sha} eq $source_sha
      && $provenance->{version} eq $manifest{version};
  die "node provenance platform mismatch\n"
    unless $provenance->{os} eq $proof_os && $provenance->{arch} eq $proof_arch;
  die "node provenance archive mismatch\n" unless $provenance->{archive} eq $archive;
  die "node provenance platform authority mismatch\n"
    unless $provenance->{platform_matrix}
      eq "OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64"
      && $provenance->{network_startup_smoke}
        eq "LOCAL_N2C_ONLY_NO_EXTERNAL_NETWORK"
      && $provenance->{runtime_closure}
        eq "ZW3RK_ONLY_EXCLUDES_ALL_BITGONGJAKSO_KALXAS_PROJECT_JARS_AND_SHADED_UTILITIES";
  die "node provenance JDK release mismatch\n"
    unless exists($extracted_file{"jdk/release"})
      && $provenance->{jdk_release_sha256} eq $extracted_file{"jdk/release"}{sha};
  die "node provenance launcher mismatch\n"
    unless $provenance->{launcher_sha256} eq $extracted_file{"bin/cardano-bean"}{sha};
  my @jar = grep { /\Alib\/[^\/]+[.]jar\z/ } keys %extracted_file;
  my @jdk_file = grep { /\Ajdk\// } keys %extracted_file;
  die "node provenance file counts mismatch\n"
    unless $provenance->{jar_count} =~ /\A(?:0|[1-9][0-9]*)\z/
      && $provenance->{jdk_file_count} =~ /\A(?:0|[1-9][0-9]*)\z/
      && $provenance->{jar_count} == @jar
      && $provenance->{jdk_file_count} == @jdk_file;
  my $native_extension = $proof_os eq "darwin" ? "dylib"
    : $proof_os eq "linux" ? "so" : "fixture";
  die "node provenance native inventory mismatch\n"
    unless $provenance->{required_natives}
      eq "libsodium.$native_extension,libblst.$native_extension,libsecp256k1.$native_extension";
  die "node provenance closure inventory mismatch\n"
    unless $provenance->{runtime_closure_inventory_sha256}
      eq sha256_hex(slurp(
        "$repository/config/architecture/module-layers.tsv",
        "module-layer inventory"
      ));

  my $checksums = $retained_evidence{"sha256sums.tsv"};
  safe_text($checksums, "node run $run checksum ledger");
  my @checksum_line = split /\n/, $checksums;
  die "node checksum ledger header mismatch\n"
    unless shift(@checksum_line) eq "path\tsha256";
  my %checksum;
  my @checksum_order;
  for my $line (@checksum_line) {
    my ($path, $sha, @extra) = split /\t/, $line, -1;
    die "node checksum ledger row is malformed\n"
      unless !@extra
        && defined($sha)
        && $path =~ /\A[A-Za-z0-9._-]+\z/
        && $sha =~ /\A[0-9a-f]{64}\z/;
    die "node checksum ledger repeats $path\n" if exists $checksum{$path};
    $checksum{$path} = $sha;
    push @checksum_order, $path;
  }
  my @checksum_expected = sort {$a cmp $b} (
    $archive, qw(contents.sha256.tsv provenance.properties sbom.cdx.json)
  );
  die "node checksum ledger inventory mismatch\n"
    unless join("\0", @checksum_order) eq join("\0", @checksum_expected);
  for my $path (@checksum_expected) {
    die "node checksum ledger differs from repository tree\n"
      unless $checksum{$path} eq $repository_tree[$run]{$path}{sha};
  }

  my $sbom;
  eval { $sbom = JSON::PP->new->utf8->decode($retained_evidence{"sbom.cdx.json"}); 1 }
    or die "node SBOM is malformed JSON\n";
  die "node SBOM envelope mismatch\n"
    unless ref($sbom) eq "HASH"
      && join("\0", sort keys %$sbom)
        eq join("\0", sort qw(bomFormat components metadata specVersion version))
      && $sbom->{bomFormat} eq "CycloneDX"
      && $sbom->{specVersion} eq "1.5"
      && $sbom->{version} == 1;
  my $metadata_component = $sbom->{metadata}{component};
  die "node SBOM metadata mismatch\n"
    unless ref($sbom->{metadata}) eq "HASH"
      && join("\0", sort keys %{$sbom->{metadata}}) eq "component"
      && ref($metadata_component) eq "HASH"
      && join("\0", sort keys %$metadata_component)
        eq join("\0", sort qw(group name properties type version))
      && $metadata_component->{type} eq "application"
      && $metadata_component->{group} eq "com.zw3rk.bean"
      && $metadata_component->{name} eq "cardano-bean-node"
      && $metadata_component->{version} eq $manifest{version};
  my @property_entry = @{$metadata_component->{properties} // []};
  die "node SBOM property inventory mismatch\n" unless @property_entry == 2;
  my %property = map {
    die "node SBOM property is malformed\n"
      unless ref($_) eq "HASH"
        && join("\0", sort keys %$_) eq "name\0value";
    $_->{name} => $_->{value}
  } @property_entry;
  die "node SBOM source/platform properties mismatch\n"
    unless keys(%property) == 2
      && $property{"cardano-bean:source-sha"} eq $source_sha
      && $property{"cardano-bean:platform"} eq "$proof_os/$proof_arch";
  my %expected_component;
  for my $path (keys %extracted_file) {
    my ($type, $name, $component_version);
    if ($path =~ m{\Alib/([^/]+[.]jar)\z}) {
      ($type, $name) = ("library", $1);
    } elsif ($path =~ m{\Alib-native/([^/]+)\z}) {
      ($type, $name) = ("library", $1);
    } elsif ($path eq "jdk/release") {
      ($type, $name, $component_version) =
        ("framework", "jdk", $provenance->{jdk_java_version});
    } else {
      next;
    }
    my $key = join("\t", $type, $name, $extracted_file{$path}{sha},
      defined($component_version) ? $component_version : "");
    $expected_component{$key} = 1;
  }
  my %actual_component;
  for my $component (@{$sbom->{components} // []}) {
    my @component_key = sort keys %$component;
    my @expected_component_key = qw(hashes name type);
    push @expected_component_key, "version" if exists($component->{version});
    @expected_component_key = sort @expected_component_key;
    die "node SBOM component is malformed\n"
      unless ref($component) eq "HASH"
        && join("\0", @component_key) eq join("\0", @expected_component_key)
        && ref($component->{hashes}) eq "ARRAY"
        && @{$component->{hashes}} == 1
        && ref($component->{hashes}[0]) eq "HASH"
        && join("\0", sort keys %{$component->{hashes}[0]}) eq "alg\0content"
        && $component->{hashes}[0]{alg} eq "SHA-256"
        && $component->{hashes}[0]{content} =~ /\A[0-9a-f]{64}\z/;
    my $key = join("\t", $component->{type}, $component->{name},
      $component->{hashes}[0]{content}, $component->{version} // "");
    die "node SBOM repeats a component\n" if $actual_component{$key}++;
  }
  die "node SBOM component inventory mismatch\n"
    unless join("\0", sort keys %actual_component)
      eq join("\0", sort keys %expected_component);
  require_terminal_log(
    \%payload, $bundle, "node/run-$run/stage.log",
    "node stage log", "PASS node distribution stage run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/run-$run/verify.log",
    "node verify log", "PASS node distribution verify run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/run-$run/extract.log",
    "node extract log", "PASS node distribution extract run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/native-smoke-$run.log",
    "native smoke", "PASS native smoke run $run"
  );
  require_terminal_log(
    \%payload, $bundle, "node/closure-$run.log",
    "node closure", "PASS node closure run $run"
  );
}
require_terminal_log(
  \%payload, $bundle, "node/bitgong-consumer.log", "Bitgong consumer",
  "PASS Bitgong external local-N2C distribution consumer"
);

my $table = slurp(
  "$repository/config/architecture/bean-supported-api.tsv",
  "committed supported-API table"
);
safe_text($table, "committed supported-API table");
my %expected_application = (zw3rk => { "node-app" => 1 });
for my $line (split /\n/, $table) {
  next if $line =~ /\Aid\t/;
  my @field = split /\t/, $line, -1;
  next unless @field == 18 && $field[0] =~ /\ADIST-(BITGONG|KALXAS)\z/;
  my $owner = $1 eq "BITGONG" ? "bitgongjakso" : "kalxas";
  $expected_application{$owner}{$_} = 1 for split /\+/, $field[4];
}
die "supported-API table lacks exact downstream distribution inventories\n"
  unless keys(%{$expected_application{bitgongjakso} // {}}) == 5
    && keys(%{$expected_application{kalxas} // {}}) == 7;

my $application_count = 0;
for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  my $relative = "owners/$owner/applications.tsv";
  die "distribution proof omits owner application ledger: $relative\n"
    unless exists $payload{$relative};
  my $bytes = slurp("$bundle/$relative", "$owner application ledger");
  safe_text($bytes, "$owner application ledger");
  my @line = split /\n/, $bytes;
  die "$owner application ledger header mismatch\n"
    unless @line && $line[0] eq "application\ttask\toutput_tree_sha256";
  my %actual;
  my @application_order;
  for my $index (1 .. $#line) {
    my ($application, $task, $tree, @extra) = split /\t/, $line[$index], -1;
    die "$owner application ledger row is malformed\n"
      unless !@extra
        && defined($tree)
        && $application =~ /\A[A-Za-z0-9._-]+\z/
        && $task eq ":$application:installDist"
        && $tree =~ /\A[0-9a-f]{64}\z/;
    die "$owner application ledger repeats $application\n" if $actual{$application}++;
    push @application_order, $application;
    my $tree_path = "owners/$owner/install-trees/$application.tsv";
    die "$owner application ledger omits output tree $tree_path\n"
      unless exists $payload{$tree_path}
        && sha256_hex(slurp("$bundle/$tree_path", $tree_path)) eq $tree;
    parse_tree_ledger("$bundle/$tree_path", "$owner $application install tree");
    ++$application_count;
  }
  die "$owner application ledger is not strictly sorted\n"
    unless join("\0", @application_order) eq join("\0", sort @application_order);
  die "application inventory mismatch for $owner\n"
    unless join("\0", sort keys %actual)
      eq join("\0", sort keys %{$expected_application{$owner}});
  require_terminal_log(
    \%payload, $bundle, "owners/$owner/gradle.log", "$owner Gradle log",
    "PASS owner installDist $owner"
  );
}
die "owner installDist count mismatch\n" unless $application_count == 13;

my $identities = slurp("$bundle/identities.tsv", "identity ledger");
safe_text($identities, "identity ledger");
my @identity_line = split /\n/, $identities;
die "identity ledger header mismatch\n"
  unless @identity_line
    && $identity_line[0] eq "role\tpath\tidentity";
my %identity_role;
my %identity_value;
my %identity_path;
my %identity_path_for;
my %identity_for;
for my $index (1 .. $#identity_line) {
  my ($role, $path, $identity, @extra) = split /\t/, $identity_line[$index], -1;
  die "identity ledger row is malformed\n"
    unless !@extra
      && defined($identity)
      && $role =~ /\A[A-Za-z0-9._-]+\z/
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
      && $path !~ m{//|(?:\A|/)\.(?:/|\z)|(?:\A|/)\.\.(?:/|\z)|/\z}
      && $identity =~ /\A[0-9]+:[0-9]+\z/;
  die "identity ledger repeats role $role\n" if $identity_role{$role}++;
  die "identity ledger aliases roles at $identity\n" if $identity_value{$identity}++;
  die "identity ledger repeats path $path\n" if $identity_path{$path}++;
  $identity_path_for{$role} = $path;
  $identity_for{$role} = $identity;
}
my @required_identity = qw(
  coordinator_repository source_repository proof_output work_root
  artifact_repository_input artifact_repository_snapshot
  source_clone_1 source_clone_2
  node_repository_1 node_repository_2 node_extracted_1 node_extracted_2
  node_cache_1 node_cache_2 gradle_version_cache
  owner_root_zw3rk owner_root_bitgongjakso
  owner_root_kalxas owner_cache_zw3rk owner_cache_bitgongjakso
  owner_cache_kalxas consumer_cache
);
for my $role (@required_identity) {
  die "identity ledger omits $role\n" unless $identity_role{$role};
}
die "identity ledger contains an unexpected role\n"
  unless keys(%identity_role) == @required_identity;
die "identity source repository differs from verifier argument\n"
  unless $identity_path_for{source_repository} eq $repository;
die "identity coordinator repository differs from verifier root\n"
  unless $identity_path_for{coordinator_repository} eq $coordinator_repository;
die "identity proof output differs from verified bundle\n"
  unless $identity_path_for{proof_output} eq $bundle;
die "identity artifact input differs from verifier argument\n"
  unless $identity_path_for{artifact_repository_input} eq $artifact_repository;
sub live_identity {
  my ($path) = @_;
  my @stat = stat($path);
  die "cannot inspect live identity path: $path\n" unless @stat;
  return "$stat[0]:$stat[1]";
}
die "live source repository identity differs\n"
  unless $identity_for{source_repository} eq live_identity($repository);
die "live coordinator repository identity differs\n"
  unless $identity_for{coordinator_repository} eq live_identity($coordinator_repository);
die "live proof output identity differs\n"
  unless $identity_for{proof_output} eq $bundle_identity;
die "live artifact repository identity differs\n"
  unless $identity_for{artifact_repository_input} eq $artifact_repository_identity;
my $work_root = $identity_path_for{work_root};
my %derived_identity_path = (
  artifact_repository_snapshot => "$work_root/private/artifact-repository-snapshot",
  source_clone_1 => "$work_root/private/source-1",
  source_clone_2 => "$work_root/private/source-2",
  node_repository_1 => "$work_root/private/node-repository-1",
  node_repository_2 => "$work_root/private/node-repository-2",
  node_extracted_1 => "$work_root/private/node-extracted-1",
  node_extracted_2 => "$work_root/private/node-extracted-2",
  node_cache_1 => "$work_root/private/node-gradle-cache-1",
  node_cache_2 => "$work_root/private/node-gradle-cache-2",
  gradle_version_cache => "$work_root/private/gradle-version-cache",
  owner_root_zw3rk => "$work_root/private/owner-zw3rk",
  owner_root_bitgongjakso => "$work_root/private/owner-bitgongjakso",
  owner_root_kalxas => "$work_root/private/owner-kalxas",
  owner_cache_zw3rk => "$work_root/private/owner-gradle-cache-zw3rk",
  owner_cache_bitgongjakso => "$work_root/private/owner-gradle-cache-bitgongjakso",
  owner_cache_kalxas => "$work_root/private/owner-gradle-cache-kalxas",
  consumer_cache => "$work_root/private/bitgong-consumer-gradle-cache",
);
for my $role (sort keys %derived_identity_path) {
  die "identity role path is not derived from the exact work root: $role\n"
    unless $identity_path_for{$role} eq $derived_identity_path{$role};
  if (-e $identity_path_for{$role}) {
    die "live internal proof identity differs: $role\n"
      unless $identity_for{$role} eq live_identity($identity_path_for{$role});
  }
}
if (-e $work_root) {
  die "live work-root identity differs\n"
    unless $identity_for{work_root} eq live_identity($work_root);
}
for my $external (
  $repository, $coordinator_repository, $bundle, $artifact_repository
) {
  die "recorded work root aliases or contains an external proof root\n"
    if $work_root eq $external
      || index("$work_root/", "$external/") == 0
      || index("$external/", "$work_root/") == 0;
}

my $tools = slurp("$bundle/tools.tsv", "tool ledger");
safe_text($tools, "tool ledger");
my @tool_line = split /\n/, $tools;
die "tool ledger header mismatch\n"
  unless @tool_line && $tool_line[0] eq "path\tsha256";
my %tool;
for my $index (1 .. $#tool_line) {
  my ($path, $sha, @extra) = split /\t/, $tool_line[$index], -1;
  safe_path($path, "tool ledger");
  die "tool ledger row is malformed\n"
    unless !@extra && defined($sha) && $sha =~ /\A[0-9a-f]{64}\z/;
  die "tool ledger repeats $path\n" if $tool{$path}++;
  die "tool ledger path is not committed: $path\n" unless -f "$repository/$path";
  die "tool ledger SHA-256 mismatch: $path\n"
    unless sha256_hex(slurp("$repository/$path", $path)) eq $sha;
}
my @required_tool = qw(
  scripts/architecture/cut-materializer.pl
  scripts/architecture/materialize-bitgongjakso-rehearsal.sh
  scripts/architecture/materialize-zw3rk-rehearsal.sh
  scripts/architecture/materialize-kalxas-rehearsal.sh
  scripts/architecture/materialize-three-owner-rehearsal.sh
  scripts/architecture/resolve-three-owner-cut.sh
  scripts/architecture/run-local-split-distribution-proof.sh
  scripts/architecture/verify-local-split-distribution-proof.sh
  scripts/architecture/verify-owner-cold-proof-bundle.sh
  scripts/check-local-artifact-publication.sh
  scripts/check-local-node-distribution-closure.sh
  scripts/check-three-owner-extraction-manifests.sh
  scripts/extract-local-node-distribution.sh
  scripts/generate-local-artifact-evidence.sh
  scripts/generate-local-node-distribution-evidence.sh
  scripts/stage-local-node-distribution.sh
  scripts/verify-local-artifact-repository.sh
  scripts/verify-local-node-distribution.sh
);
for my $path (@required_tool) {
  die "tool ledger omits $path\n" unless $tool{$path};
}
die "tool ledger contains an unexpected path\n"
  unless keys(%tool) == @required_tool;

my $tuple = parse_properties(
  "$bundle/inputs/artifact-tuple.properties",
  "artifact tuple",
  qw(format cut_sha version ledger_sha256 repository_tree_sha256)
);
die "artifact tuple format mismatch\n"
  unless $tuple->{format} eq "bean-local-split-artifact-tuple-v1";
die "artifact tuple CUT_SHA mismatch\n" unless $tuple->{cut_sha} eq $source_sha;
die "artifact tuple version mismatch\n" unless $tuple->{version} eq $manifest{version};
die "artifact tuple contains a malformed SHA-256\n"
  unless $tuple->{ledger_sha256} =~ /\A[0-9a-f]{64}\z/
    && $tuple->{repository_tree_sha256} =~ /\A[0-9a-f]{64}\z/;
my $artifact_tree_material = "";
for my $path (sort keys %$artifact_snapshot_tree) {
  next unless $artifact_snapshot_tree->{$path}{type} eq "file";
  $artifact_tree_material .=
    "$artifact_snapshot_tree->{$path}{sha}  ./$path\n";
}
die "artifact snapshot tree differs from the embedded artifact tuple\n"
  unless sha256_hex($artifact_tree_material) eq $tuple->{repository_tree_sha256};

print "format=$manifest{format}\n";
print "source_sha=$manifest{source_sha}\n";
print "version=$manifest{version}\n";
print "platform=$manifest{platform}\n";
print "scope=$manifest{scope}\n";
print "census_authority=$execution->{census_authority}\n";
print "manifest_sha256=" . sha256_hex($manifest_bytes) . "\n";
PERL
) || fail "bundle validation failed"

version="0.1.0-cut.${source_sha:0:12}"
"$root_artifact_verifier" \
  --source-repository "$repository" \
  --source-sha "$source_sha" \
  --artifact-tuple "$bundle/inputs/artifact-tuple.properties" \
  "$artifact_repository" >/dev/null \
  || fail "live artifact repository differs from the embedded source-bound tuple"
for owner in zw3rk bitgongjakso kalxas; do
  "$root_owner_verifier" \
    --repository "$repository" \
    --bundle "$bundle/inputs/owner-proofs/$owner" \
    --owner "$owner" \
    --cut-sha "$source_sha" \
    --version "$version" >/dev/null \
    || fail "$owner embedded owner proof failed source-bound verification"
done

printf '%s\n' "$validation"
printf 'PASS: verified local split distribution proof\n'
