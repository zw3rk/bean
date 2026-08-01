#!/usr/bin/env bash
set -euo pipefail

fail() {
  printf 'verify-owner-cold-proof-bundle: %s\n' "$*" >&2
  exit 1
}

usage() {
  cat <<'USAGE'
Usage: verify-owner-cold-proof-bundle.sh \
  --repository PATH \
  --bundle PATH \
  --owner zw3rk|bitgongjakso|kalxas \
  --cut-sha SHA \
  --version VERSION
USAGE
}

repository=
bundle=
owner=
cut_sha=
version=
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
    --owner)
      shift
      owner=${1-}
      ;;
    --cut-sha)
      shift
      cut_sha=${1-}
      ;;
    --version)
      shift
      version=${1-}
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
[[ -n "$owner" ]] || fail "--owner is required"
[[ -n "$cut_sha" ]] || fail "--cut-sha is required"
[[ -n "$version" ]] || fail "--version is required"
[[ "$owner" == zw3rk || "$owner" == bitgongjakso || "$owner" == kalxas ]] \
  || fail "unsupported owner: $owner"
[[ "$cut_sha" =~ ^[0-9a-f]{40}$ ]] || fail "CUT_SHA must be a full lowercase commit SHA"
expected_version="0.1.0-cut.${cut_sha:0:12}"
[[ "$version" == "$expected_version" ]] \
  || fail "version must be derived from the full CUT_SHA as $expected_version"
[[ ! -L "$repository" && -d "$repository" ]] \
  || fail "repository must be an existing non-symlink directory"
[[ ! -L "$bundle" && -d "$bundle" ]] \
  || fail "bundle must be an existing non-symlink directory"
repository=$(cd "$repository" && pwd -P)
bundle=$(cd "$bundle" && pwd -P)
repository_top=$(git -C "$repository" rev-parse --show-toplevel 2>/dev/null) \
  || fail "repository must be a Git worktree"
repository_top=$(cd "$repository_top" && pwd -P)
[[ "$repository_top" == "$repository" ]] \
  || fail "repository must be its true Git top-level"
repository_head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository must have a valid HEAD"
[[ "$repository_head" == "$cut_sha" ]] \
  || fail "repository HEAD does not equal CUT_SHA"
[[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean at CUT_SHA"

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

assert_immutable() {
  local path=$1
  local mode
  mode=$(entry_mode "$path") || fail "cannot inspect bundle entry mode: $path"
  [[ "$mode" =~ ^[0-7]{3,4}$ ]] || fail "cannot parse bundle entry mode: $path"
  (( (8#$mode & 8#222) == 0 )) || fail "bundle entry must be immutable: $path"
}

assert_safe_relative_path() {
  local path=$1
  [[ -n "$path" \
    && "$path" != /* \
    && "$path" != "." \
    && "$path" != ".." \
    && "$path" != ../* \
    && "$path" != */.. \
    && "$path" != */../* \
    && "$path" != *//* \
    && "$path" != */ \
    && "$path" =~ ^[A-Za-z0-9._/-]+$ ]] \
    || fail "bundle manifest contains an unsafe path: $path"
}

owner_projects() {
  case "$1" in
    zw3rk)
      printf '%s\n' \
        bean-platform benchmark cbor consensus crypto crypto-ffi-sodium \
        ledger-byron ledger-conway ledger-dijkstra network-mux \
        network-protocols node-app node-diagnostics node-diffusion \
        node-observability-api plutus-uplc storage testkit
      ;;
    bitgongjakso)
      printf '%s\n' \
        bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools \
        relay-app relay-runtime tx-fuzzer
      ;;
    kalxas)
      printf '%s\n' \
        bean-index dex-pending kalxas-chain-adapter kalxas-chain-model \
        sentry-agent sentry-coordinator sentry-domain sentry-enricher \
        sentry-event sentry-forktracker sentry-ingest sentry-protocol \
        sentry-spool sentry-validator
      ;;
  esac
}

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-proof-verify.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
expected_payload="$tmp/expected-payload"
expected_files="$tmp/expected-files"
expected_entries="$tmp/expected-entries"
actual_entries="$tmp/actual-entries"
manifest_paths="$tmp/manifest-paths"

{
  printf '%s\n' buildSrc/gradle.lockfile gradle/verification-metadata.xml
  while IFS= read -r project; do
    printf '%s/gradle.lockfile\n' "$project"
  done < <(owner_projects "$owner")
} | LC_ALL=C sort >"$expected_payload"
{
  printf 'manifest.tsv\n'
  cat "$expected_payload"
} | LC_ALL=C sort >"$expected_files"
{
  while IFS= read -r path; do
    printf 'F\t%s\n' "$path"
    while [[ "$path" == */* ]]; do
      path=${path%/*}
      printf 'D\t%s\n' "$path"
    done
  done <"$expected_files"
} | LC_ALL=C sort -u >"$expected_entries"

assert_immutable "$bundle"
while IFS= read -r -d '' entry; do
  relative=${entry#"$bundle"/}
  assert_safe_relative_path "$relative"
  if [[ -L "$entry" || (! -f "$entry" && ! -d "$entry") ]]; then
    fail "bundle contains a symlink or special entry: $relative"
  fi
  assert_immutable "$entry"
  if [[ -f "$entry" ]]; then
    [[ $(entry_links "$entry") == 1 ]] \
      || fail "bundle contains a symlink or special entry: $relative"
    printf 'F\t%s\n' "$relative"
  else
    printf 'D\t%s\n' "$relative"
  fi
done < <(find "$bundle" -mindepth 1 -print0) | LC_ALL=C sort >"$actual_entries"

cmp -s "$expected_entries" "$actual_entries" \
  || fail "bundle file inventory differs from the exact $owner owner inventory"

manifest="$bundle/manifest.tsv"
[[ -f "$manifest" && ! -L "$manifest" ]] || fail "bundle manifest is missing"
LC_ALL=C perl -0777 -e '
  my $bytes = <>;
  exit(($bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $bytes !~ /\n\z/) ? 1 : 0);
' "$manifest" || fail "bundle manifest contains an unsafe path or control byte"

exec 3<"$manifest"
IFS= read -r manifest_format <&3 || fail "bundle manifest is truncated"
IFS= read -r manifest_owner <&3 || fail "bundle manifest is truncated"
IFS= read -r manifest_cut_sha <&3 || fail "bundle manifest is truncated"
IFS= read -r manifest_version <&3 || fail "bundle manifest is truncated"
IFS= read -r manifest_columns <&3 || fail "bundle manifest is truncated"
[[ "$manifest_format" == "format=bean-owner-cold-proof-bundle-v1" ]] \
  || fail "bundle manifest format mismatch"
[[ "$manifest_owner" == "owner=$owner" ]] || fail "bundle owner mismatch"
[[ "$manifest_cut_sha" == "cut_sha=$cut_sha" ]] || fail "bundle CUT_SHA mismatch"
[[ "$manifest_version" == "version=$version" ]] || fail "bundle version mismatch"
[[ "$manifest_columns" == $'path\tsha256' ]] \
  || fail "bundle manifest columns mismatch"

: >"$manifest_paths"
while IFS= read -r row <&3; do
  [[ "$row" == *$'\t'* ]] \
    || fail "bundle manifest payload row is malformed"
  path=${row%%$'\t'*}
  payload_sha=${row#*$'\t'}
  [[ "$payload_sha" != *$'\t'* && "$payload_sha" =~ ^[0-9a-f]{64}$ ]] \
    || fail "bundle manifest payload row is malformed"
  assert_safe_relative_path "$path"
  printf '%s\n' "$path" >>"$manifest_paths"
  [[ -f "$bundle/$path" && ! -L "$bundle/$path" ]] \
    || fail "bundle file inventory differs from the exact $owner owner inventory"
  actual_sha=$(sha256_file "$bundle/$path")
  [[ "$actual_sha" == "$payload_sha" ]] \
    || fail "bundle payload SHA-256 mismatch: $path"
done
exec 3<&-

cmp -s "$expected_payload" "$manifest_paths" \
  || fail "bundle file inventory differs from the exact $owner owner inventory"

metadata="$bundle/gradle/verification-metadata.xml"
metadata_error_file="$tmp/metadata-error"
if ! LC_ALL=C perl - "$metadata" "$bundle" "$expected_payload" "$version" \
  >"$metadata_error_file" 2>&1 <<'PERL'
use strict;
use warnings;

my ($metadata, $bundle, $expected_payload, $expected_version) = @ARGV;
open(my $metadata_fh, "<", $metadata) or die "cannot read metadata: $!\n";
my $xml = do {
  local $/;
  <$metadata_fh>;
};
close($metadata_fh) or die "cannot close metadata: $!\n";
die "verification metadata contains a control byte, CR, or lacks a final newline\n"
  if $xml =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $xml !~ /\n\z/;
(my $entity_check = $xml) =~ s/&(?:amp|lt|gt|quot|apos);//g;
die "verification metadata contains an unsupported or malformed XML entity\n"
  if $entity_check =~ /&/;
die "pending marker is forbidden in reviewed metadata\n"
  if $xml =~ /THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF/;

sub tag_count {
  my ($xml, $tag) = @_;
  my @found = $xml =~ /<$tag\b/g;
  return scalar @found;
}

sub parse_attrs {
  my ($raw, $label) = @_;
  my %attrs;
  pos($raw) = 0;
  while ($raw =~ /\G\s+([A-Za-z][A-Za-z0-9_-]*)="([^"]*)"/gc) {
    die "$label repeats attribute $1\n" if exists $attrs{$1};
    $attrs{$1} = $2;
  }
  my $position = pos($raw) // 0;
  die "$label has unsupported or malformed attributes\n"
    unless substr($raw, $position) =~ /^\s*$/;
  return %attrs;
}

die "verify-metadata policy must be exactly true\n"
  unless tag_count($xml, "verify-metadata") == 1
    && $xml =~ m{<verify-metadata>\s*true\s*</verify-metadata>};
die "verify-signatures policy must be exactly false\n"
  unless tag_count($xml, "verify-signatures") == 1
    && $xml =~ m{<verify-signatures>\s*false\s*</verify-signatures>};
die "trusted-artifacts policy must occur exactly once\n"
  unless tag_count($xml, "trusted-artifacts") == 1;
die "configuration policy must occur exactly once\n"
  unless tag_count($xml, "configuration") == 1;
my ($configuration) = $xml =~ m{<configuration>(.*?)</configuration>}s;
die "configuration policy is malformed\n" unless defined $configuration;
my ($trusted) = $xml =~ m{<trusted-artifacts>(.*?)</trusted-artifacts>}s;
die "trusted-artifacts policy is malformed\n" unless defined $trusted;
my @trust = $trusted =~ m{<trust\b([^>]*)/>}sg;
die "trusted-artifacts must contain exactly one trust declaration\n"
  unless @trust == 1;
(my $trusted_remainder = $trusted) =~ s{<trust\b[^>]*/>}{}sg;
$trusted_remainder =~ s{<!--.*?-->}{}sg;
die "trusted-artifacts contains an unsupported declaration\n"
  unless $trusted_remainder =~ /^\s*$/;
my %trust = parse_attrs($trust[0], "zw3rk trust");
my $expected_reason =
  "Exclusive local repository; exact version and every ledger-bound byte are verified during settings evaluation.";
die "zw3rk trust must be the sole exact reviewed group trust\n"
  unless keys(%trust) == 2
    && ($trust{group} // "") eq "com.zw3rk.bean"
    && ($trust{reason} // "") eq $expected_reason;
(my $configuration_remainder = $configuration) =~
  s{<verify-metadata>\s*true\s*</verify-metadata>}{}s;
$configuration_remainder =~
  s{<verify-signatures>\s*false\s*</verify-signatures>}{}s;
$configuration_remainder =~
  s{<trusted-artifacts>.*?</trusted-artifacts>}{}s;
$configuration_remainder =~ s{<!--.*?-->}{}sg;
die "configuration contains an unsupported trust or verification policy\n"
  unless $configuration_remainder =~ /^\s*$/;

my %locked;
open(my $payload_fh, "<", $expected_payload)
  or die "cannot read expected payload inventory: $!\n";
while (my $relative = <$payload_fh>) {
  chomp $relative;
  next unless $relative =~ m{/gradle\.lockfile$};
  open(my $lock_fh, "<", "$bundle/$relative")
    or die "cannot read $relative: $!\n";
  local $/;
  my $lock_bytes = <$lock_fh>;
  die "$relative contains a control byte, CR, or lacks a final newline\n"
    if $lock_bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/
      || $lock_bytes !~ /\n\z/;
  my @line = split(/\n/, $lock_bytes);
  my $saw_empty = 0;
  my $saw_coordinate = 0;
  for my $line (@line) {
    next if $line eq "" || $line =~ /^#/;
    if ($line =~ /^empty=([A-Za-z][A-Za-z0-9_.-]*(?:,[A-Za-z][A-Za-z0-9_.-]*)*)$/) {
      $saw_empty = 1;
      next;
    }
    die "$relative contains a malformed empty lock row\n" if $line =~ /^empty=/;
    die "$relative contains a malformed lock row\n"
      unless $line =~ /^([^:=\s]+):([^:=\s]+):([^=\s]+)=([A-Za-z][A-Za-z0-9_.-]*(?:,[A-Za-z][A-Za-z0-9_.-]*)*)$/;
    my ($group, $name, $version) = ($1, $2, $3);
    $saw_coordinate = 1;
    die "$relative contains a mutable, placeholder, or dynamic version\n"
      if $version =~ /(?:SNAPSHOT|PENDING|PLACEHOLDER|latest)/i
        || $version =~ /[+*\[\]\{\}\(\)]/
        || $version =~ /\$\{/;
    if ($group eq "com.zw3rk.bean") {
      die "$relative zw3rk lock version differs from bundle version\n"
        unless $version eq $expected_version;
      next;
    }
    $locked{"$group:$name:$version"} = 1;
  }
  # Gradle records resolved coordinates and empty configurations in the same project lockfile.
  # Both are exact lock state; require at least one while validating every row independently.
  die "$relative has no lock state\n" unless $saw_empty || $saw_coordinate;
  close($lock_fh) or die "cannot close $relative: $!\n";
}
close($payload_fh) or die "cannot close expected payload inventory: $!\n";

die "components policy must occur exactly once\n"
  unless tag_count($xml, "components") == 1;
my ($components) = $xml =~ m{<components>(.*?)</components>}s;
die "components policy is malformed\n" unless defined $components;
my @component;
while ($components =~ m{<component\b([^>]*)>(.*?)</component>}sg) {
  push @component, [$1, $2];
}
(my $component_remainder = $components) =~
  s{<component\b[^>]*>.*?</component>}{}sg;
$component_remainder =~ s{<!--.*?-->}{}sg;
die "components contains an unsupported declaration\n"
  unless $component_remainder =~ /^\s*$/;

my %reviewed;
for my $component (@component) {
  my ($raw_attrs, $body) = @$component;
  my %attrs = parse_attrs($raw_attrs, "component");
  die "component coordinates must be exact group/name/version attributes\n"
    unless keys(%attrs) == 3
      && defined $attrs{group}
      && defined $attrs{name}
      && defined $attrs{version};
  my $coordinate = "$attrs{group}:$attrs{name}:$attrs{version}";
  die "zw3rk artifacts must use only the exact group trust\n"
    if $attrs{group} eq "com.zw3rk.bean";
  die "metadata repeats component $coordinate\n" if $reviewed{$coordinate}++;
  # Verification metadata is a strict superset of dependency locks: Gradle also records parent
  # POMs, BOMs, plugin-resolution artifacts, and their metadata closure. The packager binds this
  # full reviewed set to the generated candidate; this verifier still requires every locked
  # coordinate below and validates every additional artifact as an exact reviewed SHA-256.
  my @artifact;
  while ($body =~ m{<artifact\b([^>]*)>(.*?)</artifact>}sg) {
    push @artifact, [$1, $2];
  }
  die "component $coordinate has no reviewed artifacts\n" unless @artifact;
  (my $artifact_remainder = $body) =~
    s{<artifact\b[^>]*>.*?</artifact>}{}sg;
  $artifact_remainder =~ s{<!--.*?-->}{}sg;
  die "component $coordinate contains an unsupported declaration\n"
    unless $artifact_remainder =~ /^\s*$/;
  my %artifact_name;
  for my $artifact (@artifact) {
    my ($artifact_attrs, $artifact_body) = @$artifact;
    my %artifact_attrs = parse_attrs($artifact_attrs, "artifact");
    die "artifact name must be exact\n"
      unless keys(%artifact_attrs) == 1
        && defined $artifact_attrs{name}
        && $artifact_attrs{name} ne "";
    die "component $coordinate repeats artifact $artifact_attrs{name}\n"
      if $artifact_name{$artifact_attrs{name}}++;
    my @sha = $artifact_body =~ m{<sha256\b([^>]*)/>}sg;
    die "artifact $artifact_attrs{name} must have exactly one SHA-256\n"
      unless @sha == 1;
    (my $sha_remainder = $artifact_body) =~ s{<sha256\b[^>]*/>}{}sg;
    $sha_remainder =~ s{<!--.*?-->}{}sg;
    die "artifact $artifact_attrs{name} contains unsupported verification\n"
      unless $sha_remainder =~ /^\s*$/;
    my %sha = parse_attrs($sha[0], "SHA-256");
    die "artifact $artifact_attrs{name} SHA-256 must be exact and reviewed\n"
      unless keys(%sha) == 2
        && ($sha{value} // "") =~ /^[0-9a-f]{64}$/
        && ($sha{origin} // "") =~ /^Reviewed\b/;
  }
}
for my $coordinate (sort keys %locked) {
  die "metadata is missing locked component $coordinate\n"
    unless $reviewed{$coordinate};
}
die "verification-metadata root must occur exactly once\n"
  unless tag_count($xml, "verification-metadata") == 1
    && (() = $xml =~ m{</verification-metadata>}g) == 1;
(my $top_level = $xml) =~ s{<\?xml[^>]*\?>}{}s;
$top_level =~ s{<verification-metadata\b[^>]*>}{}s;
$top_level =~ s{</verification-metadata>}{}s;
$top_level =~ s{<configuration>.*?</configuration>}{}s;
$top_level =~ s{<components>.*?</components>}{}s;
$top_level =~ s{<!--.*?-->}{}sg;
die "verification metadata contains an unsupported top-level policy\n"
  unless $top_level =~ /^\s*$/;
PERL
then
  metadata_error=$(<"$metadata_error_file")
  fail "bundle verification metadata policy or lock completeness failure: $metadata_error"
fi

printf 'bundle_sha256=%s\n' "$(sha256_file "$manifest")"
