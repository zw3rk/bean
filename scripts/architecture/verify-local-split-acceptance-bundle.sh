#!/usr/bin/env bash
# Verify one immutable, source-bound local three-repository split acceptance bundle.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
bundle=
accepted_table=
proof_tool_root=
artifact_repository=
expected_git=
expected_gradle=
expected_java=
expected_cargo=
expected_rustc=
expected_java_home=
expected_libsodium=
expected_libblst=
expected_libsecp256k1=
artifact_tuple=
zw3rk_owner_proof_bundle=
bitgongjakso_owner_proof_bundle=
kalxas_owner_proof_bundle=

usage() {
  cat <<'USAGE'
Usage: verify-local-split-acceptance-bundle.sh \
  --repository CLEAN_GIT_TOP \
  --bundle IMMUTABLE_ACCEPTANCE_BUNDLE \
  --accepted-table ACCEPTED_R12_TABLE \
  --proof-tool-root CLEAN_EXACT_SHA_GIT_TOP \
  --artifact-repository VERIFIED_ARTIFACT_REPOSITORY \
  --expected-git IMMUTABLE_EXECUTABLE \
  --expected-gradle IMMUTABLE_EXECUTABLE \
  --expected-java IMMUTABLE_EXECUTABLE \
  --expected-cargo IMMUTABLE_EXECUTABLE \
  --expected-rustc IMMUTABLE_EXECUTABLE \
  --expected-java-home IMMUTABLE_JDK \
  --expected-libsodium DIRECTORY --expected-libblst DIRECTORY \
  --expected-libsecp256k1 DIRECTORY \
  [--artifact-tuple ARTIFACT_TUPLE \
   --zw3rk-owner-proof-bundle ZW3RK_BUNDLE \
   --bitgongjakso-owner-proof-bundle BITGONGJAKSO_BUNDLE \
   --kalxas-owner-proof-bundle KALXAS_BUNDLE]

The optional external tuple and owner bundles are all-or-none. Supplying them rebinds a captured
acceptance bundle to the exact artifacts that the local split runner will consume.
USAGE
}

fail() {
  printf 'verify-local-split-acceptance-bundle: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --repository)
      shift
      repository=${1-}
      ;;
    --bundle)
      shift
      bundle=${1-}
      ;;
    --accepted-table)
      shift
      accepted_table=${1-}
      ;;
    --proof-tool-root)
      shift
      proof_tool_root=${1-}
      ;;
    --artifact-repository)
      shift
      artifact_repository=${1-}
      ;;
    --expected-git) shift; expected_git=${1-} ;;
    --expected-gradle) shift; expected_gradle=${1-} ;;
    --expected-java) shift; expected_java=${1-} ;;
    --expected-cargo) shift; expected_cargo=${1-} ;;
    --expected-rustc) shift; expected_rustc=${1-} ;;
    --expected-java-home) shift; expected_java_home=${1-} ;;
    --expected-libsodium) shift; expected_libsodium=${1-} ;;
    --expected-libblst) shift; expected_libblst=${1-} ;;
    --expected-libsecp256k1) shift; expected_libsecp256k1=${1-} ;;
    --artifact-tuple)
      shift
      artifact_tuple=${1-}
      ;;
    --zw3rk-owner-proof-bundle)
      shift
      zw3rk_owner_proof_bundle=${1-}
      ;;
    --bitgongjakso-owner-proof-bundle)
      shift
      bitgongjakso_owner_proof_bundle=${1-}
      ;;
    --kalxas-owner-proof-bundle)
      shift
      kalxas_owner_proof_bundle=${1-}
      ;;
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

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$bundle" ]] || fail "--bundle is required"
[[ -n "$accepted_table" ]] || fail "--accepted-table is required"
for required in \
  proof_tool_root artifact_repository expected_git expected_gradle expected_java \
  expected_cargo expected_rustc expected_java_home expected_libsodium \
  expected_libblst expected_libsecp256k1; do
  [[ -n "${!required}" ]] || fail "--${required//_/-} is required"
done

external_count=0
for external in \
  "$artifact_tuple" \
  "$zw3rk_owner_proof_bundle" \
  "$bitgongjakso_owner_proof_bundle" \
  "$kalxas_owner_proof_bundle"; do
  [[ -z "$external" ]] || external_count=$((external_count + 1))
done
[[ "$external_count" -eq 0 || "$external_count" -eq 4 ]] \
  || fail "external artifact tuple and all three owner bundles must be supplied together"

canonical_existing_directory() {
  local path=$1
  local label=$2
  [[ -n "$path" && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink directory"
  local physical
  physical=$(cd "$path" && pwd -P)
  [[ "$path" == "$physical" ]] || fail "$label must be canonical"
  printf '%s\n' "$physical"
}

canonical_existing_file() {
  local path=$1
  local label=$2
  [[ -n "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink regular file"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  [[ "$parent" != "$path" ]] || parent=.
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

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

ROOT=$(canonical_git_top_level "$ROOT" "verifier script root")
repository=$(canonical_git_top_level "$repository" "repository")
proof_tool_root=$(canonical_git_top_level "$proof_tool_root" "proof tool root")
bundle=$(canonical_existing_directory "$bundle" "acceptance bundle")
accepted_table=$(canonical_existing_file "$accepted_table" "accepted R12 table")
artifact_repository=$(
  canonical_existing_directory "$artifact_repository" "artifact repository"
)
expected_git=$(canonical_existing_file "$expected_git" "expected Git executable")
expected_gradle=$(canonical_existing_file "$expected_gradle" "expected Gradle executable")
expected_java=$(canonical_existing_file "$expected_java" "expected Java executable")
expected_cargo=$(canonical_existing_file "$expected_cargo" "expected Cargo executable")
expected_rustc=$(canonical_existing_file "$expected_rustc" "expected Rust compiler")
expected_java_home=$(canonical_existing_directory "$expected_java_home" "expected Java home")
expected_libsodium=$(
  canonical_existing_directory "$expected_libsodium" "expected libsodium directory"
)
expected_libblst=$(
  canonical_existing_directory "$expected_libblst" "expected libblst directory"
)
expected_libsecp256k1=$(
  canonical_existing_directory \
    "$expected_libsecp256k1" "expected libsecp256k1 directory"
)

source_sha=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository has no readable HEAD"
[[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean"
root_sha=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "verifier script root has no readable HEAD"
[[ "$root_sha" == "$source_sha" ]] \
  || fail "verifier script root HEAD differs from repository HEAD"
proof_tool_sha=$(git -C "$proof_tool_root" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "proof tool root has no readable HEAD"
[[ "$proof_tool_root" == "$ROOT" && "$proof_tool_sha" == "$source_sha" ]] \
  || fail "proof tool root must be the executing exact-SHA verifier root"
[[ "$proof_tool_root" != "$repository" ]] \
  || fail "proof tool root and candidate repository must be distinct"
[[ -z $(git -C "$ROOT" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "verifier script root must be clean"
[[ -z $(git -C "$proof_tool_root" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "proof tool root must be clean"

root_verifier="$ROOT/scripts/architecture/verify-local-split-acceptance-bundle.sh"
committed_verifier="$repository/scripts/architecture/verify-local-split-acceptance-bundle.sh"
root_owner_verifier="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
committed_owner_verifier="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
root_native_verifier="$proof_tool_root/scripts/architecture/verify-local-split-native-proof.sh"
committed_native_verifier="$repository/scripts/architecture/verify-local-split-native-proof.sh"
root_distribution_verifier="$proof_tool_root/scripts/architecture/verify-local-split-distribution-proof.sh"
committed_distribution_verifier="$repository/scripts/architecture/verify-local-split-distribution-proof.sh"
for binding in \
  "$root_verifier" "$committed_verifier" \
  "$root_owner_verifier" "$committed_owner_verifier" \
  "$root_native_verifier" "$committed_native_verifier" \
  "$root_distribution_verifier" "$committed_distribution_verifier"; do
  [[ -x "$binding" && -f "$binding" && ! -L "$binding" ]] \
    || fail "a source-bound verifier is absent, non-executable, or a symlink"
done
[[ "$(sha256_file "$root_verifier")" == "$(sha256_file "$committed_verifier")" ]] \
  || fail "committed acceptance verifier differs from the executing verifier"
[[ "$(sha256_file "$root_owner_verifier")" == \
  "$(sha256_file "$committed_owner_verifier")" ]] \
  || fail "committed owner verifier differs from the executing verifier"
[[ "$(sha256_file "$root_native_verifier")" == \
  "$(sha256_file "$committed_native_verifier")" ]] \
  || fail "committed native verifier differs from the executing verifier"
[[ "$(sha256_file "$root_distribution_verifier")" == \
  "$(sha256_file "$committed_distribution_verifier")" ]] \
  || fail "committed distribution verifier differs from the executing verifier"

if [[ "$external_count" -eq 4 ]]; then
  artifact_tuple=$(canonical_existing_file "$artifact_tuple" "external artifact tuple")
  zw3rk_owner_proof_bundle=$(
    canonical_existing_directory "$zw3rk_owner_proof_bundle" "zw3rk owner proof bundle"
  )
  bitgongjakso_owner_proof_bundle=$(
    canonical_existing_directory \
      "$bitgongjakso_owner_proof_bundle" "Bitgongjakso owner proof bundle"
  )
  kalxas_owner_proof_bundle=$(
    canonical_existing_directory "$kalxas_owner_proof_bundle" "Kalxas owner proof bundle"
  )
fi

validation_output=
source_tree=$(git -C "$repository" rev-parse "$source_sha^{tree}")
stager_sha=$(sha256_file "$repository/scripts/stage-local-artifact-repository.sh")
artifact_verifier_sha=$(
  sha256_file "$repository/scripts/verify-local-artifact-repository.sh"
)
coordinator_sha=$(
  sha256_file "$repository/scripts/architecture/run-two-build-artifact-proof.sh"
)
if ! validation_output=$(LC_ALL=C perl -MDigest::SHA -MFile::Find - \
  "$bundle" "$accepted_table" "$source_sha" "$artifact_tuple" \
  "$zw3rk_owner_proof_bundle" "$bitgongjakso_owner_proof_bundle" \
  "$kalxas_owner_proof_bundle" "$source_tree" "$stager_sha" \
  "$artifact_verifier_sha" "$coordinator_sha" <<'PERL'
use strict;
use warnings;
use Digest::SHA qw(sha256_hex);
use File::Find;

my (
  $bundle,
  $accepted_external,
  $source_sha,
  $tuple_external,
  $zw3rk_external,
  $bitgong_external,
  $kalxas_external,
  $source_tree,
  $stager_sha,
  $artifact_verifier_sha,
  $coordinator_sha,
) = @ARGV;

sub bytes {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or die "cannot read $label: $!\n";
  local $/;
  my $value = <$fh>;
  close $fh or die "cannot close $label: $!\n";
  return $value;
}

sub safe_text {
  my ($value, $label) = @_;
  die "$label must have exactly one final newline\n"
    unless defined($value) && $value =~ /\n\z/ && $value !~ /\n\n\z/;
  die "$label contains a forbidden control byte\n"
    if $value =~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/ || index($value, "\r") >= 0;
}

sub sha_file {
  my ($path) = @_;
  return sha256_hex(bytes($path, $path));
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

sub parse_properties {
  my ($path, $label, $keys) = @_;
  my $value = bytes($path, $label);
  safe_text($value, $label);
  my @line = split /\n/, $value;
  die "$label is malformed\n" unless @line == @$keys;
  my %property;
  for my $index (0 .. $#$keys) {
    my ($key, $entry) = split /=/, $line[$index], 2;
    die "$label is malformed\n"
      unless defined($entry)
        && $key eq $keys->[$index]
        && length($entry)
        && index($entry, "=") < 0;
    $property{$key} = $entry;
  }
  return \%property;
}

sub parse_payload_manifest {
  my ($path, $label, $metadata_keys, $expected_metadata) = @_;
  my $value = bytes($path, $label);
  safe_text($value, $label);
  my @line = split /\n/, $value;
  die "$label is truncated\n" unless @line >= @$metadata_keys + 1;
  my %metadata;
  for my $index (0 .. $#$metadata_keys) {
    my ($key, $entry) = split /=/, $line[$index], 2;
    die "$label metadata is malformed\n"
      unless defined($entry)
        && $key eq $metadata_keys->[$index]
        && length($entry)
        && index($entry, "=") < 0;
    $metadata{$key} = $entry;
    if (exists $expected_metadata->{$key}) {
      die "$label $key mismatch\n" unless $entry eq $expected_metadata->{$key};
    }
  }
  die "$label columns mismatch\n" unless $line[@$metadata_keys] eq "path\tsha256";
  my %payload;
  my @path;
  for my $index (@$metadata_keys + 1 .. $#line) {
    my ($relative, $sha, @extra) = split /\t/, $line[$index], -1;
    die "$label payload row is malformed\n"
      unless !@extra
        && defined($sha)
        && $sha =~ /\A[0-9a-f]{64}\z/;
    safe_path($relative, $label);
    die "$label repeats payload path: $relative\n" if exists $payload{$relative};
    $payload{$relative} = $sha;
    push @path, $relative;
  }
  my @sorted = sort @path;
  die "$label payload paths are not strictly sorted\n"
    unless join("\0", @path) eq join("\0", @sorted);
  return (\%metadata, \%payload, \@path);
}

sub validate_table {
  my ($path, $label) = @_;
  my $value = bytes($path, $label);
  safe_text($value, $label);
  my @line = split /\n/, $value;
  my $header = join "\t", qw(
    id kind base_sha consumer_owner consumer_project consumer_path provider_project
    provider_symbol provider_source classification purpose artifact compatibility closure
    evidence remediation decision status
  );
  die "$label header differs from the exact R12 schema\n"
    unless @line >= 2 && $line[0] eq $header;
  my $base;
  my @normalized = ($line[0]);
  for my $index (1 .. $#line) {
    my @field = split /\t/, $line[$index], -1;
    die "$label row does not contain exactly 18 columns\n" unless @field == 18;
    die "$label contains a malformed base SHA\n"
      unless $field[2] =~ /\A[0-9a-f]{40}\z/;
    $base //= $field[2];
    die "$label mixes base SHAs\n" unless $field[2] eq $base;
    $field[2] = "<BASE>";
    push @normalized, join("\t", @field);
  }
  return ($base, join("\n", @normalized) . "\n");
}

sub validate_observations {
  my ($path) = @_;
  my $value = bytes($path, "R12 observations");
  safe_text($value, "R12 observations");
  my @line = split /\n/, $value;
  my $header = join "\t", qw(
    consumer_owner consumer_project consumer_path scope provider_project provider_symbol
    provider_source evidence
  );
  die "R12 observations header differs from the exact schema\n"
    unless @line && $line[0] eq $header;
  for my $index (1 .. $#line) {
    my @field = split /\t/, $line[$index], -1;
    die "R12 observations row does not contain exactly eight columns\n"
      unless @field == 8;
  }
}

my @base_payload = sort qw(
  inputs/artifact-tuple.properties
  inputs/two-build-proof.properties
  owners/bitgongjakso/bundle-manifest.tsv
  owners/bitgongjakso/candidate-manifest.tsv
  owners/bitgongjakso/review-attestation.properties
  owners/zw3rk/bundle-manifest.tsv
  owners/zw3rk/candidate-manifest.tsv
  owners/zw3rk/review-attestation.properties
  owners/kalxas/bundle-manifest.tsv
  owners/kalxas/candidate-manifest.tsv
  owners/kalxas/review-attestation.properties
  r12/accepted-table.tsv
  r12/observations.tsv
  r12/refresh-table.tsv
);
my %base_payload = map { $_ => 1 } @base_payload;

my (%actual_file, %actual_dir);
my @root_stat = lstat($bundle);
die "cannot inspect acceptance bundle\n" unless @root_stat;
die "acceptance bundle must be immutable\n" if $root_stat[2] & 0222;
find(
  {
    no_chdir => 1,
    follow => 0,
    wanted => sub {
      my $path = $File::Find::name;
      return if $path eq $bundle;
      (my $relative = $path) =~ s{\A\Q$bundle/\E}{};
      safe_path($relative, "acceptance bundle");
      my @stat = lstat($path);
      die "cannot inspect acceptance bundle entry: $relative\n" unless @stat;
      die "acceptance bundle entry must be immutable: $relative\n" if $stat[2] & 0222;
      if (-f _) {
        die "acceptance bundle file must not be a hard link: $relative\n"
          unless $stat[3] == 1;
        $actual_file{$relative} = 1;
      } elsif (-d _) {
        $actual_dir{$relative} = 1;
      } else {
        die "acceptance bundle contains a symlink or special entry: $relative\n";
      }
    },
  },
  $bundle,
);
for my $path (keys %actual_file) {
  next
    if $path eq "manifest.tsv"
      || $base_payload{$path}
      || $path =~ m{\Aproofs/(?:native|distribution)/};
  die "acceptance bundle file inventory differs from the exact schema\n";
}
for my $path (@base_payload, qw(
  manifest.tsv proofs/native/manifest.tsv proofs/distribution/manifest.tsv
)) {
  die "acceptance bundle file inventory differs from the exact schema\n"
    unless $actual_file{$path};
}
my %expected_dir;
for my $file (keys %actual_file) {
  my $path = $file;
  while ($path =~ s{/[^/]+\z}{}) {
    $expected_dir{$path} = 1;
  }
}
die "acceptance bundle directory inventory differs from the exact schema\n"
  unless join("\0", sort keys %actual_dir) eq join("\0", sort keys %expected_dir);
my @payload = sort grep { $_ ne "manifest.tsv" } keys %actual_file;

my $manifest_path = "$bundle/manifest.tsv";
my $manifest = bytes($manifest_path, "acceptance manifest");
safe_text($manifest, "acceptance manifest");
my @manifest_line = split /\n/, $manifest;
my @manifest_key = qw(
  format source_sha census_base_sha version decision authority_scope machine_proof_scope
);
die "acceptance manifest is truncated\n"
  unless @manifest_line == @manifest_key + 1 + @payload;
my %manifest_metadata;
for my $index (0 .. $#manifest_key) {
  my ($key, $value) = split /=/, $manifest_line[$index], 2;
  die "acceptance manifest metadata is malformed\n"
    unless defined($value)
      && $key eq $manifest_key[$index]
      && length($value)
      && index($value, "=") < 0;
  $manifest_metadata{$key} = $value;
}
die "acceptance manifest format mismatch\n"
  unless $manifest_metadata{format} eq "bean-local-split-acceptance-bundle-v1";
die "source SHA differs from repository HEAD\n"
  unless $manifest_metadata{source_sha} eq $source_sha;
die "acceptance manifest census base is malformed\n"
  unless $manifest_metadata{census_base_sha} =~ /\A[0-9a-f]{40}\z/;
die "acceptance manifest version mismatch\n"
  unless $manifest_metadata{version} eq "0.1.0-cut." . substr($source_sha, 0, 12);
die "acceptance authority decision mismatch\n"
  unless $manifest_metadata{decision} eq "ADR-0041";
die "acceptance authority scope mismatch\n"
  unless $manifest_metadata{authority_scope} eq "LOCAL_THREE_REPOSITORY_SPLIT_ONLY";
my $machine_scope =
  "artifact+configuration+native+distribution+global-closure";
die "acceptance machine proof scope mismatch\n"
  unless $manifest_metadata{machine_proof_scope} eq $machine_scope;
die "acceptance manifest columns mismatch\n"
  unless $manifest_line[@manifest_key] eq "path\tsha256";
for my $offset (0 .. $#payload) {
  my $row = $manifest_line[@manifest_key + 1 + $offset];
  my ($path, $sha, @extra) = split /\t/, $row, -1;
  die "acceptance manifest payload row is malformed\n"
    unless !@extra && defined($sha) && $sha =~ /\A[0-9a-f]{64}\z/;
  die "acceptance manifest payload order or path differs\n"
    unless $path eq $payload[$offset];
  my $actual_sha = sha_file("$bundle/$path");
  die "payload SHA-256 mismatch: $path\n" unless $actual_sha eq $sha;
}

my $tuple_path = "$bundle/inputs/artifact-tuple.properties";
my $tuple = parse_properties(
  $tuple_path,
  "artifact tuple",
  [qw(format cut_sha version ledger_sha256 repository_tree_sha256)],
);
die "artifact tuple format mismatch\n"
  unless $tuple->{format} eq "bean-local-split-artifact-tuple-v1";
die "artifact tuple CUT_SHA mismatch\n" unless $tuple->{cut_sha} eq $source_sha;
die "artifact tuple version mismatch\n"
  unless $tuple->{version} eq $manifest_metadata{version};
die "artifact tuple contains a malformed SHA-256\n"
  unless $tuple->{ledger_sha256} =~ /\A[0-9a-f]{64}\z/
    && $tuple->{repository_tree_sha256} =~ /\A[0-9a-f]{64}\z/;

my $proof = parse_properties(
  "$bundle/inputs/two-build-proof.properties",
  "two-build proof",
  [qw(
    format cut_sha version artifact_tuple_sha256 ledger_sha256 repository_tree_sha256
    source_git_tree_sha artifact_stager_sha256 artifact_verifier_sha256 coordinator_sha256
    gradle_executable gradle_executable_sha256 gradle_version
    gradle_version_cache gradle_version_cache_identity
    first_source_checkout first_source_checkout_identity
    first_source_checkout_head first_source_checkout_tree
    second_source_checkout second_source_checkout_identity
    second_source_checkout_head second_source_checkout_tree
    first_repository first_repository_identity first_repository_tree_sha256
    second_repository second_repository_identity second_repository_tree_sha256
    first_gradle_cache first_gradle_cache_identity
    second_gradle_cache second_gradle_cache_identity
    build_count source_checkout_mode gradle_cache_mode build_cache rerun_tasks
  )],
);
die "two-build proof format mismatch\n"
  unless $proof->{format} eq "bean-two-build-artifact-proof-v1";
die "two-build proof CUT_SHA mismatch\n" unless $proof->{cut_sha} eq $source_sha;
die "two-build proof version mismatch\n"
  unless $proof->{version} eq $manifest_metadata{version};
die "artifact tuple SHA-256 mismatch\n"
  unless $proof->{artifact_tuple_sha256} eq sha_file($tuple_path);
die "two-build proof ledger SHA-256 mismatch\n"
  unless $proof->{ledger_sha256} eq $tuple->{ledger_sha256};
die "two-build proof repository tree SHA-256 mismatch\n"
  unless $proof->{repository_tree_sha256} eq $tuple->{repository_tree_sha256}
    && $proof->{first_repository_tree_sha256} eq $tuple->{repository_tree_sha256}
    && $proof->{second_repository_tree_sha256} eq $tuple->{repository_tree_sha256};
die "two-build proof source tree mismatch\n"
  unless $proof->{source_git_tree_sha} eq $source_tree
    && $proof->{first_source_checkout_tree} eq $source_tree
    && $proof->{second_source_checkout_tree} eq $source_tree
    && $proof->{first_source_checkout_head} eq $source_sha
    && $proof->{second_source_checkout_head} eq $source_sha;
die "two-build proof artifact stager SHA-256 mismatch\n"
  unless $proof->{artifact_stager_sha256} eq $stager_sha;
die "two-build proof artifact verifier SHA-256 mismatch\n"
  unless $proof->{artifact_verifier_sha256} eq $artifact_verifier_sha;
die "two-build proof coordinator SHA-256 mismatch\n"
  unless $proof->{coordinator_sha256} eq $coordinator_sha;
die "two-build proof Gradle executable is malformed\n"
  unless $proof->{gradle_executable} =~ m{\A/}
    && $proof->{gradle_executable_sha256} =~ /\A[0-9a-f]{64}\z/
    && $proof->{gradle_version} eq "9.4.1";
die "two-build proof policy mismatch\n"
  unless $proof->{build_count} eq "2"
    && $proof->{source_checkout_mode} eq "independent-no-local"
    && $proof->{gradle_cache_mode} eq "distinct-absent"
    && $proof->{build_cache} eq "disabled"
    && $proof->{rerun_tasks} eq "required";
for my $path_key (qw(
  first_source_checkout second_source_checkout first_repository second_repository
  first_gradle_cache second_gradle_cache gradle_version_cache
)) {
  die "two-build proof contains a non-absolute path\n"
    unless $proof->{$path_key} =~ m{\A/};
}
for my $identity_key (qw(
  first_source_checkout_identity second_source_checkout_identity
  first_repository_identity second_repository_identity
  first_gradle_cache_identity second_gradle_cache_identity gradle_version_cache_identity
)) {
  die "two-build proof contains a malformed path identity\n"
    unless $proof->{$identity_key} =~ /\A[0-9]+:[0-9]+\z/;
}
my %identity;
for my $identity_key (qw(
  first_source_checkout_identity second_source_checkout_identity
  first_repository_identity second_repository_identity
  first_gradle_cache_identity second_gradle_cache_identity gradle_version_cache_identity
)) {
  die "two-build proof repeats a repository or cache identity\n"
    if $identity{$proof->{$identity_key}}++;
}

my ($census_base, $accepted_normalized) =
  validate_table("$bundle/r12/accepted-table.tsv", "accepted R12 table");
my ($refresh_base, $refresh_normalized) =
  validate_table("$bundle/r12/refresh-table.tsv", "refreshed R12 table");
die "accepted table census base differs from acceptance manifest\n"
  unless $census_base eq $manifest_metadata{census_base_sha};
die "refreshed table base differs from acceptance source SHA\n"
  unless $refresh_base eq $source_sha;
die "accepted and refreshed R12 tables differ beyond base_sha column 3\n"
  unless $accepted_normalized eq $refresh_normalized;
die "external accepted table differs from bundled accepted table\n"
  unless bytes($accepted_external, "external accepted R12 table")
    eq bytes("$bundle/r12/accepted-table.tsv", "bundled accepted R12 table");
validate_observations("$bundle/r12/observations.tsv");

if (length($tuple_external)) {
  die "external artifact tuple differs from bundled artifact tuple\n"
    unless bytes($tuple_external, "external artifact tuple")
      eq bytes($tuple_path, "bundled artifact tuple");
}

my %external_bundle = (
  zw3rk => $zw3rk_external,
  bitgongjakso => $bitgong_external,
  kalxas => $kalxas_external,
);
for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  my $candidate_path = "$bundle/owners/$owner/candidate-manifest.tsv";
  my $attestation_path = "$bundle/owners/$owner/review-attestation.properties";
  my $owner_manifest_path = "$bundle/owners/$owner/bundle-manifest.tsv";
  my ($candidate_metadata, $candidate_payload) = parse_payload_manifest(
    $candidate_path,
    "$owner candidate manifest",
    [qw(
      format owner cut_sha version artifact_tuple_sha256 artifact_ledger_sha256
      artifact_repository_tree_sha256
    )],
    {
      format => "bean-owner-cold-proof-candidate-v1",
      owner => $owner,
      cut_sha => $source_sha,
      version => $manifest_metadata{version},
      artifact_tuple_sha256 => sha_file($tuple_path),
      artifact_ledger_sha256 => $tuple->{ledger_sha256},
      artifact_repository_tree_sha256 => $tuple->{repository_tree_sha256},
    },
  );
  my ($owner_metadata, $owner_payload) = parse_payload_manifest(
    $owner_manifest_path,
    "$owner owner bundle manifest",
    [qw(format owner cut_sha version)],
    {
      format => "bean-owner-cold-proof-bundle-v1",
      owner => $owner,
      cut_sha => $source_sha,
      version => $manifest_metadata{version},
    },
  );
  die "$owner candidate manifest omits reviewed metadata\n"
    unless exists $candidate_payload->{"gradle/verification-metadata.xml"};
  die "$owner owner bundle manifest omits reviewed metadata\n"
    unless exists $owner_payload->{"gradle/verification-metadata.xml"};
  for my $path (sort keys %$candidate_payload) {
    next if $path eq "gradle/verification-metadata.xml";
    die "$owner owner bundle payload differs from candidate: $path\n"
      unless exists($owner_payload->{$path})
        && $owner_payload->{$path} eq $candidate_payload->{$path};
  }
  for my $path (sort keys %$owner_payload) {
    next if $path eq "gradle/verification-metadata.xml";
    die "$owner owner bundle has payload absent from candidate: $path\n"
      unless exists($candidate_payload->{$path});
  }

  my $attestation = parse_properties(
    $attestation_path,
    "$owner review attestation",
    [qw(
      format owner cut_sha version candidate_manifest_sha256 reviewed_metadata_sha256
      reviewer reviewed_at
    )],
  );
  die "review attestation format mismatch\n"
    unless $attestation->{format}
      eq "bean-owner-cold-proof-review-attestation-v1";
  die "review attestation owner mismatch\n" unless $attestation->{owner} eq $owner;
  die "review attestation CUT_SHA mismatch\n"
    unless $attestation->{cut_sha} eq $source_sha;
  die "review attestation version mismatch\n"
    unless $attestation->{version} eq $manifest_metadata{version};
  die "review attestation candidate manifest SHA-256 mismatch\n"
    unless $attestation->{candidate_manifest_sha256} eq sha_file($candidate_path);
  die "review attestation reviewed metadata SHA-256 mismatch\n"
    unless $attestation->{reviewed_metadata_sha256}
      eq $owner_payload->{"gradle/verification-metadata.xml"};
  die "review attestation reviewer byte-binding is malformed\n"
    unless $attestation->{reviewer}
      =~ /\A[A-Za-z0-9][A-Za-z0-9._@+-]{2,127}\z/;
  die "review attestation timestamp is malformed\n"
    unless $attestation->{reviewed_at}
      =~ /\A[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z\z/;

  if (length($external_bundle{$owner})) {
    my $external_manifest = "$external_bundle{$owner}/manifest.tsv";
    die "external $owner owner bundle manifest is absent\n" unless -f $external_manifest;
    die "external $owner owner bundle manifest differs from bundled manifest\n"
      unless bytes($external_manifest, "external $owner owner bundle manifest")
        eq bytes($owner_manifest_path, "bundled $owner owner bundle manifest");
    my $metadata = "$external_bundle{$owner}/gradle/verification-metadata.xml";
    die "external $owner reviewed metadata is absent\n" unless -f $metadata;
    die "external $owner reviewed metadata differs from attestation byte binding\n"
      unless sha_file($metadata) eq $attestation->{reviewed_metadata_sha256};
  }
}

print "source_sha=$source_sha\n";
print "census_base_sha=$census_base\n";
print "version=$manifest_metadata{version}\n";
print "decision=$manifest_metadata{decision}\n";
print "authority_scope=$manifest_metadata{authority_scope}\n";
print "machine_proof_scope=$machine_scope\n";
print "acceptance_bundle_sha256=" . sha_file($manifest_path) . "\n";
PERL
); then
  fail "${validation_output:-acceptance bundle validation failed}"
fi

census_base_sha=$(awk -F= '$1 == "census_base_sha" { print $2 }' \
  "$bundle/manifest.tsv")
git -C "$repository" merge-base --is-ancestor "$census_base_sha" "$source_sha" \
  || fail "acceptance census base is not an ancestor of repository HEAD"

native_output=$(
  "$root_native_verifier" \
    --repository "$repository" \
    --bundle "$bundle/proofs/native" \
    --gradle "$expected_gradle" \
    --java "$expected_java" \
    --cargo "$expected_cargo" \
    --rustc "$expected_rustc" \
    --git "$expected_git"
) || fail "captured native proof failed source-bound verification"
native_rows=$(
  printf '%s\n' "$native_output" \
    | awk -F= '$1 == "verified_rows" { print $2 }'
)
[[ "$native_rows" == "NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE" \
  && "$(printf '%s\n' "$native_output" | grep -c "^source_sha=$source_sha$")" \
    -eq 1 \
  && "$(printf '%s\n' "$native_output" | grep -c '^verified_rows=')" -eq 1 ]] \
  || fail "captured native proof emitted unsupported source or row authority"

distribution_output=$(
  "$root_distribution_verifier" \
    --repository "$repository" \
    --bundle "$bundle/proofs/distribution" \
    --artifact-repository "$artifact_repository" \
    --expected-git "$expected_git" \
    --expected-gradle "$expected_gradle" \
    --expected-java-home "$expected_java_home" \
    --expected-libsodium "$expected_libsodium" \
    --expected-libblst "$expected_libblst" \
    --expected-libsecp256k1 "$expected_libsecp256k1"
) || fail "captured distribution proof failed source-bound verification"
distribution_rows=$(
  printf '%s\n' "$distribution_output" \
    | awk -F= '$1 == "verified_rows" { print $2 }'
)
[[ "$distribution_rows" == "DIST-BITGONG,DIST-KALXAS" \
  && "$(printf '%s\n' "$distribution_output" \
    | grep -c "^source_sha=$source_sha$")" -eq 1 \
  && "$(printf '%s\n' "$distribution_output" | grep -c '^verified_rows=')" -eq 1 ]] \
  || fail "captured distribution proof emitted unsupported source or row authority"

if [[ "$external_count" -eq 4 ]]; then
  version="0.1.0-cut.${source_sha:0:12}"
  for owner in zw3rk bitgongjakso kalxas; do
    case "$owner" in
      zw3rk) owner_bundle=$zw3rk_owner_proof_bundle ;;
      bitgongjakso) owner_bundle=$bitgongjakso_owner_proof_bundle ;;
      kalxas) owner_bundle=$kalxas_owner_proof_bundle ;;
    esac
    "$committed_owner_verifier" \
      --repository "$repository" \
      --bundle "$owner_bundle" \
      --owner "$owner" \
      --cut-sha "$source_sha" \
      --version "$version" >/dev/null \
      || fail "$owner owner proof bundle failed source-bound verification"
  done
fi

printf '%s\n' "$validation_output"
printf 'native_rows=%s\n' "$native_rows"
printf 'distribution_rows=%s\n' "$distribution_rows"
