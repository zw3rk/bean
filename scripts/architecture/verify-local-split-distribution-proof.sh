#!/usr/bin/env bash
# Verify an immutable local-only distribution proof used by the three-owner split.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
bundle=
allow_fixture=0

usage() {
  cat <<'USAGE'
Usage: verify-local-split-distribution-proof.sh \
  [--allow-fixture] \
  --repository CLEAN_GIT_TOP --bundle IMMUTABLE_DISTRIBUTION_PROOF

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
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$repository" ]] || fail "--repository is required"
[[ -n "$bundle" ]] || fail "--bundle is required"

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
  top=$(git -C "$path" rev-parse --show-toplevel 2>/dev/null) \
    || fail "$label is not a readable Git worktree"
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

ROOT=$(canonical_git_top "$ROOT" "verifier script root")
repository=$(canonical_git_top "$repository" "repository")
bundle=$(canonical_directory "$bundle" "distribution proof bundle")

source_sha=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository has no readable HEAD"
source_tree=$(git -C "$repository" rev-parse --verify "HEAD^{tree}" 2>/dev/null) \
  || fail "repository has no readable HEAD tree"
[[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean"
root_sha=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "verifier script root has no readable HEAD"
[[ "$root_sha" == "$source_sha" ]] \
  || fail "verifier script root HEAD differs from repository HEAD"
[[ -z $(git -C "$ROOT" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "verifier script root must be clean"

root_verifier="$ROOT/scripts/architecture/verify-local-split-distribution-proof.sh"
committed_verifier="$repository/scripts/architecture/verify-local-split-distribution-proof.sh"
root_owner_verifier="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
committed_owner_verifier="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
for path in \
  "$root_verifier" "$committed_verifier" \
  "$root_owner_verifier" "$committed_owner_verifier"; do
  [[ -x "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "a source-bound verifier is absent, non-executable, or a symlink"
done
[[ $(sha256_file "$root_verifier") == "$(sha256_file "$committed_verifier")" ]] \
  || fail "committed distribution verifier differs from the executing verifier"
[[ $(sha256_file "$root_owner_verifier") == \
  "$(sha256_file "$committed_owner_verifier")" ]] \
  || fail "committed owner verifier differs from the executing verifier"

validation=$(
  LC_ALL=C perl -MDigest::SHA=sha256_hex -MFile::Find - \
    "$bundle" "$repository" "$source_sha" "$source_tree" "$allow_fixture" <<'PERL'
use strict;
use warnings;
use Digest::SHA qw(sha256_hex);
use File::Find;

my ($bundle, $repository, $source_sha, $source_tree, $allow_fixture) = @ARGV;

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
  die "$label terminal marker mismatch\n"
    unless $bytes =~ /\Q$terminal\E\n\z/;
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
if ($manifest{platform} eq "fixture/fixture") {
  die "fixture JDK identity mismatch\n"
    unless $execution->{jdk_release_sha256} eq "0" x 64;
} else {
  die "production Git version mismatch\n" unless $execution->{git_version} eq "2.54.0";
  die "production Gradle version mismatch\n"
    unless $execution->{gradle_version} eq "9.4.1";
  die "production JDK identity cannot be all zeroes\n"
    if $execution->{jdk_release_sha256} eq "0" x 64;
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
    eq "distribution-rows-only-native-rows-open-d06-d08";
die "execution authority mismatch\n"
  unless $execution->{authority} eq $manifest{authority};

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
for my $index (1 .. $#identity_line) {
  my ($role, $path, $identity, @extra) = split /\t/, $identity_line[$index], -1;
  die "identity ledger row is malformed\n"
    unless !@extra
      && defined($identity)
      && $role =~ /\A[A-Za-z0-9._-]+\z/
      && $path =~ m{\A/}
      && $path !~ /[\x00-\x1f\x7f=]/
      && $identity =~ /\A[0-9]+:[0-9]+\z/;
  die "identity ledger repeats role $role\n" if $identity_role{$role}++;
  die "identity ledger aliases roles at $identity\n" if $identity_value{$identity}++;
  die "identity ledger repeats path $path\n" if $identity_path{$path}++;
}
my @required_identity = qw(
  source_repository artifact_repository source_clone_1 source_clone_2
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
  scripts/architecture/materialize-bitgongjakso-rehearsal.sh
  scripts/architecture/materialize-zw3rk-rehearsal.sh
  scripts/architecture/materialize-kalxas-rehearsal.sh
  scripts/architecture/materialize-three-owner-rehearsal.sh
  scripts/architecture/run-local-split-distribution-proof.sh
  scripts/architecture/verify-local-split-distribution-proof.sh
  scripts/architecture/verify-owner-cold-proof-bundle.sh
  scripts/check-local-node-distribution-closure.sh
  scripts/extract-local-node-distribution.sh
  scripts/run-local-node-distribution-consumer-test.sh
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
