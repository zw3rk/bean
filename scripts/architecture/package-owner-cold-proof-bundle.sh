#!/usr/bin/env bash
# Package immutable candidate locks with separately reviewed metadata.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
repository=
cut_sha=
version=
owner=
candidate=
reviewed_metadata=
review_attestation=
output=

usage() {
  cat <<'USAGE'
Usage: package-owner-cold-proof-bundle.sh \
  --repository CLEAN_GIT_TOP \
  --cut-sha SHA \
  --version VERSION \
  --owner zw3rk|bitgongjakso|kalxas \
  --candidate IMMUTABLE_CANDIDATE_DIRECTORY \
  --reviewed-metadata INDEPENDENT_REVIEWED_METADATA_FILE \
  --review-attestation IMMUTABLE_EXTERNAL_ATTESTATION_FILE \
  --output ABSENT_ABSOLUTE_DIRECTORY

The reviewed metadata must already satisfy the owner proof verifier. This command copies it
byte-for-byte; it never rewrites Generated origins as Reviewed.
USAGE
}

fail() {
  printf 'package-owner-cold-proof-bundle: %s\n' "$*" >&2
  exit 1
}

while (($#)); do
  case "$1" in
    --repository)
      shift
      repository=${1-}
      ;;
    --cut-sha)
      shift
      cut_sha=${1-}
      ;;
    --version)
      shift
      version=${1-}
      ;;
    --owner)
      shift
      owner=${1-}
      ;;
    --candidate)
      shift
      candidate=${1-}
      ;;
    --reviewed-metadata)
      shift
      reviewed_metadata=${1-}
      ;;
    --review-attestation)
      shift
      review_attestation=${1-}
      ;;
    --output)
      shift
      output=${1-}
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
[[ -n "$cut_sha" ]] || fail "--cut-sha is required"
[[ -n "$version" ]] || fail "--version is required"
[[ -n "$owner" ]] || fail "--owner is required"
[[ -n "$candidate" ]] || fail "--candidate is required"
[[ -n "$reviewed_metadata" ]] || fail "--reviewed-metadata is required"
[[ -n "$review_attestation" ]] || fail "--review-attestation is required"
[[ -n "$output" ]] || fail "--output is required"
[[ "$owner" == zw3rk || "$owner" == bitgongjakso || "$owner" == kalxas ]] \
  || fail "unsupported owner: $owner"
[[ "$cut_sha" =~ ^[0-9a-f]{40}$ ]] \
  || fail "CUT_SHA must be a full lowercase commit SHA"
expected_version="0.1.0-cut.${cut_sha:0:12}"
[[ "$version" == "$expected_version" ]] \
  || fail "version must be derived from the full CUT_SHA as $expected_version"

canonical_existing_directory() {
  local path=$1
  local label=$2
  [[ -n "$path" && -d "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink directory"
  (cd "$path" && pwd -P)
}

canonical_existing_file() {
  local path=$1
  local label=$2
  [[ -n "$path" && -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink regular file"
  local name parent
  name=${path##*/}
  parent=${path%/*}
  [[ "$parent" != "$path" ]] || parent=.
  parent=$(canonical_existing_directory "$parent" "$label parent")
  printf '%s/%s\n' "$parent" "$name"
}

canonical_absent_output() {
  local path=$1
  [[ "$path" == /* ]] || fail "output target must be absolute"
  [[ "$path" != */ ]] || path=${path%/}
  local name parent
  name=${path##*/}
  parent=${path%/*}
  [[ -n "$name" && "$name" != "." && "$name" != ".." ]] \
    || fail "output target is unsafe"
  [[ -d "$parent" && ! -L "$parent" ]] \
    || fail "output parent must be an existing non-symlink directory"
  parent=$(cd "$parent" && pwd -P)
  path="$parent/$name"
  [[ ! -e "$path" && ! -L "$path" ]] || fail "output target must be absent"
  printf '%s\n' "$path"
}

path_is_within() {
  local path=$1
  local root=$2
  [[ "$path" == "$root" || "$path" == "$root/"* ]]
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

assert_immutable() {
  local path=$1
  local mode
  mode=$(entry_mode "$path") || fail "cannot inspect candidate entry mode: $path"
  [[ "$mode" =~ ^[0-7]{3,4}$ ]] || fail "cannot parse candidate entry mode: $path"
  (( (8#$mode & 8#222) == 0 )) || fail "candidate entry must be immutable: $path"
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
    || fail "candidate manifest contains an unsafe path: $path"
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

packager_root=$(canonical_existing_directory "$ROOT" "packager script root")
packager_top=$(git -C "$packager_root" rev-parse --show-toplevel 2>/dev/null) \
  || fail "packager script root must be a Git worktree"
packager_top=$(
  canonical_existing_directory "$packager_top" "packager script root Git top-level"
)
[[ "$packager_root" == "$packager_top" ]] \
  || fail "packager script root must be its true Git top-level"
packager_head=$(git -C "$packager_root" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "packager script root must have a valid HEAD"
[[ "$packager_head" == "$cut_sha" ]] \
  || fail "packager script root HEAD does not equal CUT_SHA"
[[ -z $(git -C "$packager_root" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "packager script root must be clean at CUT_SHA"

repository=$(canonical_existing_directory "$repository" "repository")
repository_top=$(git -C "$repository" rev-parse --show-toplevel 2>/dev/null) \
  || fail "repository must be a Git worktree"
repository_top=$(canonical_existing_directory "$repository_top" "repository Git top-level")
[[ "$repository" == "$repository_top" ]] \
  || fail "repository must be its true Git top-level"
repository_head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository must have a valid HEAD"
[[ "$repository_head" == "$cut_sha" ]] \
  || fail "repository HEAD does not equal CUT_SHA"
[[ -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "repository must be clean at CUT_SHA"

root_packager="$packager_root/scripts/architecture/package-owner-cold-proof-bundle.sh"
root_verifier="$packager_root/scripts/architecture/verify-owner-cold-proof-bundle.sh"
committed_packager="$repository/scripts/architecture/package-owner-cold-proof-bundle.sh"
committed_verifier="$repository/scripts/architecture/verify-owner-cold-proof-bundle.sh"
for binding in \
  "$root_packager" "$root_verifier" "$committed_packager" "$committed_verifier"; do
  [[ -x "$binding" && -f "$binding" && ! -L "$binding" ]] \
    || fail "packager or landed verifier is absent, non-executable, or a symlink"
done
[[ "$(sha256_file "$root_packager")" == "$(sha256_file "$committed_packager")" ]] \
  || fail "committed owner proof packager differs from the executing script root"
[[ "$(sha256_file "$root_verifier")" == "$(sha256_file "$committed_verifier")" ]] \
  || fail "committed owner proof verifier differs from the executing script root"
VERIFIER=$committed_verifier

candidate=$(canonical_existing_directory "$candidate" "candidate")
reviewed_metadata=$(canonical_existing_file "$reviewed_metadata" "reviewed metadata")
review_attestation=$(
  canonical_existing_file "$review_attestation" "review attestation"
)
output=$(canonical_absent_output "$output")
path_is_within "$candidate" "$repository" \
  && fail "candidate must be outside the source repository"
if [[ "$packager_root" != "$repository" ]]; then
  path_is_within "$candidate" "$packager_root" \
    && fail "candidate must be outside the packager script root"
fi
path_is_within "$reviewed_metadata" "$repository" \
  && fail "reviewed metadata must be outside the source repository"
if [[ "$packager_root" != "$repository" ]]; then
  path_is_within "$reviewed_metadata" "$packager_root" \
    && fail "reviewed metadata must be outside the packager script root"
fi
path_is_within "$reviewed_metadata" "$candidate" \
  && fail "reviewed metadata must be independent of the candidate directory"
path_is_within "$review_attestation" "$repository" \
  && fail "review attestation must be outside the source repository"
if [[ "$packager_root" != "$repository" ]]; then
  path_is_within "$review_attestation" "$packager_root" \
    && fail "review attestation must be outside the packager script root"
fi
path_is_within "$review_attestation" "$candidate" \
  && fail "review attestation must be independent of the candidate directory"
[[ "$review_attestation" != "$reviewed_metadata" ]] \
  || fail "review attestation and reviewed metadata must be distinct files"
path_is_within "$output" "$repository" \
  && fail "output target must be outside the source repository"
if [[ "$packager_root" != "$repository" ]]; then
  path_is_within "$output" "$packager_root" \
    && fail "output target must be outside the packager script root"
fi
path_is_within "$output" "$candidate" \
  && fail "output target must be outside the candidate"

grep -F 'Generated by Gradle' "$reviewed_metadata" >/dev/null \
  && fail "reviewed metadata contains Generated by Gradle"
grep -F 'THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF' \
  "$reviewed_metadata" >/dev/null \
  && fail "reviewed metadata contains the pending proof marker"
LC_ALL=C perl -0777 -e '
  my $bytes = <>;
  exit(
    ($bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $bytes !~ /\n\z/) ? 1 : 0
  );
' "$reviewed_metadata" \
  || fail "reviewed metadata contains a control byte or lacks a final newline"
reviewed_metadata_sha=$(sha256_file "$reviewed_metadata")
attestation_mode=$(entry_mode "$review_attestation") \
  || fail "cannot inspect review attestation mode"
[[ "$attestation_mode" =~ ^[0-7]{3,4}$ ]] \
  || fail "cannot parse review attestation mode"
(( (8#$attestation_mode & 8#222) == 0 )) \
  || fail "review attestation must be immutable"
[[ $(entry_links "$review_attestation") == 1 ]] \
  || fail "review attestation must not be a hard link"
review_attestation_sha=$(sha256_file "$review_attestation")

assert_source_roots_unchanged() {
  local head
  head=$(git -C "$repository" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
    || fail "repository changed during bundle packaging"
  [[ "$head" == "$cut_sha" \
    && -z $(git -C "$repository" status --porcelain=v1 --untracked-files=all) ]] \
    || fail "repository changed during bundle packaging"
  if [[ "$packager_root" != "$repository" ]]; then
    head=$(git -C "$packager_root" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
      || fail "packager script root changed during bundle packaging"
    [[ "$head" == "$cut_sha" \
      && -z $(git -C "$packager_root" status --porcelain=v1 --untracked-files=all) ]] \
      || fail "packager script root changed during bundle packaging"
  fi
}

write_metadata_artifact_ledger() {
  local metadata=$1
  local ledger=$2
  local error
  error=$(
    LC_ALL=C perl - "$metadata" "$ledger" <<'PERL' 2>&1
use strict;
use warnings;

my ($metadata_path, $ledger_path) = @ARGV;
open(my $metadata_fh, "<", $metadata_path) or die "cannot read metadata\n";
my $xml = do { local $/; <$metadata_fh> };
close($metadata_fh) or die "cannot close metadata\n";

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

my @row;
while ($xml =~ m{<component\b([^>]*)>(.*?)</component>}sg) {
    my ($component_attrs, $component_body) = ($1, $2);
    my %component = parse_attrs($component_attrs, "component");
    die "component coordinates must be exact\n"
        unless keys(%component) == 3
            && defined $component{group}
            && defined $component{name}
            && defined $component{version};
    next if $component{group} eq "com.zw3rk.bean";
    while ($component_body =~ m{<artifact\b([^>]*)>(.*?)</artifact>}sg) {
        my ($artifact_attrs, $artifact_body) = ($1, $2);
        my %artifact = parse_attrs($artifact_attrs, "artifact");
        die "artifact name must be exact\n"
            unless keys(%artifact) == 1
                && defined $artifact{name}
                && $artifact{name} ne "";
        my @sha = $artifact_body =~ m{<sha256\b([^>]*)/>}sg;
        die "artifact must have exactly one SHA-256\n" unless @sha == 1;
        my %sha = parse_attrs($sha[0], "SHA-256");
        die "artifact SHA-256 must be exact\n"
            unless defined $sha{value}
                && $sha{value} =~ /^[0-9a-f]{64}$/;
        for my $field (
            $component{group},
            $component{name},
            $component{version},
            $artifact{name}
        ) {
            die "metadata artifact identity contains a control byte\n"
                if $field =~ /[\x00-\x1f\x7f]/;
        }
        push @row, join(
            "\t",
            $component{group},
            $component{name},
            $component{version},
            $artifact{name},
            $sha{value}
        );
    }
}
@row = sort @row;
for (my $index = 1; $index < @row; $index++) {
    die "metadata repeats an artifact SHA-256 identity\n"
        if $row[$index] eq $row[$index - 1];
}
open(my $ledger_fh, ">", $ledger_path) or die "cannot write metadata ledger\n";
print {$ledger_fh} "$_\n" for @row;
close($ledger_fh) or die "cannot close metadata ledger\n";
PERL
  ) || fail "cannot derive exact metadata artifact SHA-256 set: $error"
}

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-package-verify.XXXXXX")
stage=
installed=0
reservation_active=0
reservation_identity=
cleanup() {
  find -P "$tmp" -type d -exec chmod u+rwx {} + 2>/dev/null || true
  rm -rf "$tmp"
  if [[ -n "$stage" && "$installed" == 0 ]]; then
    find -P "$stage" -type d -exec chmod u+rwx {} + 2>/dev/null || true
    rm -rf "$stage"
  fi
  if [[ "$reservation_active" == 1 \
    && -d "$output" && ! -L "$output" \
    && "$(path_identity "$output" 2>/dev/null || true)" == \
      "$reservation_identity" ]]; then
    find -P "$output" -type d -exec chmod u+rwx {} + 2>/dev/null || true
    rm -rf "$output"
  fi
}
trap cleanup EXIT

expected_payload="$tmp/expected-payload"
{
  printf '%s\n' buildSrc/gradle.lockfile gradle/verification-metadata.xml
  while IFS= read -r project; do
    printf '%s/gradle.lockfile\n' "$project"
  done < <(owner_projects "$owner")
} | LC_ALL=C sort >"$expected_payload"
{
  printf '%s\n' candidate-manifest.tsv
  cat "$expected_payload"
} | LC_ALL=C sort >"$tmp/expected-files"
{
  while IFS= read -r path; do
    printf 'F\t%s\n' "$path"
    while [[ "$path" == */* ]]; do
      path=${path%/*}
      printf 'D\t%s\n' "$path"
    done
  done <"$tmp/expected-files"
} | LC_ALL=C sort -u >"$tmp/expected-entries"

validate_candidate() {
  local actual_entries="$tmp/actual-entries"
  local manifest_paths="$tmp/manifest-paths"
  local manifest="$candidate/candidate-manifest.tsv"
  local relative path payload_sha actual_sha
  assert_immutable "$candidate"
  : >"$actual_entries"
  while IFS= read -r -d '' entry; do
    relative=${entry#"$candidate"/}
    assert_safe_relative_path "$relative"
    if [[ -L "$entry" || (! -f "$entry" && ! -d "$entry") ]]; then
      fail "candidate contains a symlink or special entry: $relative"
    fi
    assert_immutable "$entry"
    if [[ -f "$entry" ]]; then
      [[ $(entry_links "$entry") == 1 ]] \
        || fail "candidate contains a symlink, hard link, or special entry: $relative"
      printf 'F\t%s\n' "$relative"
    else
      printf 'D\t%s\n' "$relative"
    fi
  done < <(find "$candidate" -mindepth 1 -print0) | LC_ALL=C sort >"$actual_entries"
  cmp -s "$tmp/expected-entries" "$actual_entries" \
    || fail "candidate file inventory differs from the exact $owner owner inventory"

  [[ -f "$manifest" && ! -L "$manifest" ]] || fail "candidate manifest is missing"
  exec 3<"$manifest"
  IFS= read -r manifest_format <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_owner <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_cut <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_version <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_tuple <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_ledger <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_tree <&3 || fail "candidate manifest is truncated"
  IFS= read -r manifest_columns <&3 || fail "candidate manifest is truncated"
  [[ "$manifest_format" == "format=bean-owner-cold-proof-candidate-v1" ]] \
    || fail "candidate manifest format mismatch"
  [[ "$manifest_owner" == "owner=$owner" ]] || fail "candidate owner mismatch"
  [[ "$manifest_cut" == "cut_sha=$cut_sha" ]] || fail "candidate CUT_SHA mismatch"
  [[ "$manifest_version" == "version=$version" ]] || fail "candidate version mismatch"
  [[ "$manifest_tuple" =~ ^artifact_tuple_sha256=[0-9a-f]{64}$ ]] \
    || fail "candidate artifact tuple SHA-256 is malformed"
  [[ "$manifest_ledger" =~ ^artifact_ledger_sha256=[0-9a-f]{64}$ ]] \
    || fail "candidate artifact ledger SHA-256 is malformed"
  [[ "$manifest_tree" =~ ^artifact_repository_tree_sha256=[0-9a-f]{64}$ ]] \
    || fail "candidate artifact repository tree SHA-256 is malformed"
  [[ "$manifest_columns" == $'path\tsha256' ]] \
    || fail "candidate manifest columns mismatch"

  : >"$manifest_paths"
  while IFS= read -r row <&3; do
    [[ "$row" == *$'\t'* ]] || fail "candidate manifest payload row is malformed"
    path=${row%%$'\t'*}
    payload_sha=${row#*$'\t'}
    [[ "$payload_sha" != *$'\t'* && "$payload_sha" =~ ^[0-9a-f]{64}$ ]] \
      || fail "candidate manifest payload row is malformed"
    assert_safe_relative_path "$path"
    printf '%s\n' "$path" >>"$manifest_paths"
    [[ -f "$candidate/$path" && ! -L "$candidate/$path" ]] \
      || fail "candidate payload is absent: $path"
    actual_sha=$(sha256_file "$candidate/$path")
    [[ "$actual_sha" == "$payload_sha" ]] \
      || fail "candidate payload SHA-256 mismatch: $path"
  done
  exec 3<&-
  cmp -s "$expected_payload" "$manifest_paths" \
    || fail "candidate manifest payload order or inventory differs"
}

validate_candidate
candidate_manifest_sha=$(sha256_file "$candidate/candidate-manifest.tsv")
verify_review_attestation() {
  local attestation=$1
  local format_row owner_row cut_row version_row candidate_row metadata_row
  local reviewer_row reviewed_at_row extra
  LC_ALL=C perl -0777 -e '
    my $bytes = <>;
    exit(
      ($bytes =~ /[\x00-\x08\x0b-\x1f\x7f]/ || $bytes !~ /\n\z/) ? 1 : 0
    );
  ' "$attestation" \
    || fail "review attestation contains a control byte or lacks a final newline"
  exec 3<"$attestation"
  IFS= read -r format_row <&3 || fail "review attestation is truncated"
  IFS= read -r owner_row <&3 || fail "review attestation is truncated"
  IFS= read -r cut_row <&3 || fail "review attestation is truncated"
  IFS= read -r version_row <&3 || fail "review attestation is truncated"
  IFS= read -r candidate_row <&3 || fail "review attestation is truncated"
  IFS= read -r metadata_row <&3 || fail "review attestation is truncated"
  IFS= read -r reviewer_row <&3 || fail "review attestation is truncated"
  IFS= read -r reviewed_at_row <&3 || fail "review attestation is truncated"
  if IFS= read -r extra <&3; then
    exec 3<&-
    fail "review attestation is malformed"
  fi
  exec 3<&-
  [[ "$format_row" == \
    "format=bean-owner-cold-proof-review-attestation-v1" ]] \
    || fail "review attestation format mismatch"
  [[ "$owner_row" == "owner=$owner" ]] || fail "review attestation owner mismatch"
  [[ "$cut_row" == "cut_sha=$cut_sha" ]] \
    || fail "review attestation CUT_SHA mismatch"
  [[ "$version_row" == "version=$version" ]] \
    || fail "review attestation version mismatch"
  [[ "$candidate_row" == \
    "candidate_manifest_sha256=$candidate_manifest_sha" ]] \
    || fail "review attestation candidate manifest SHA-256 mismatch"
  [[ "$metadata_row" == \
    "reviewed_metadata_sha256=$reviewed_metadata_sha" ]] \
    || fail "review attestation reviewed metadata SHA-256 mismatch"
  [[ "$reviewer_row" =~ ^reviewer=[A-Za-z0-9][A-Za-z0-9._@+-]{2,127}$ ]] \
    || fail "review attestation reviewer identity is malformed"
  [[ "$reviewed_at_row" =~ \
    ^reviewed_at=[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] \
    || fail "review attestation timestamp is malformed"
}
verify_review_attestation "$review_attestation"
write_metadata_artifact_ledger \
  "$candidate/gradle/verification-metadata.xml" \
  "$tmp/candidate-artifacts.tsv"
write_metadata_artifact_ledger "$reviewed_metadata" "$tmp/reviewed-artifacts.tsv"
cmp -s "$tmp/candidate-artifacts.tsv" "$tmp/reviewed-artifacts.tsv" \
  || fail "reviewed metadata artifact SHA-256 set differs from candidate evidence"
assert_source_roots_unchanged

output_parent=${output%/*}
output_name=${output##*/}
stage=$(mktemp -d "$output_parent/.${output_name}.staging.XXXXXX")
while IFS= read -r path; do
  mkdir -p "$stage/${path%/*}"
  if [[ "$path" == gradle/verification-metadata.xml ]]; then
    install -m 0600 "$reviewed_metadata" "$stage/$path"
  else
    install -m 0600 "$candidate/$path" "$stage/$path"
  fi
done <"$expected_payload"
[[ "$(sha256_file "$stage/gradle/verification-metadata.xml")" == \
  "$reviewed_metadata_sha" ]] \
  || fail "reviewed metadata changed while copying"

manifest="$stage/manifest.tsv"
{
  printf 'format=bean-owner-cold-proof-bundle-v1\n'
  printf 'owner=%s\n' "$owner"
  printf 'cut_sha=%s\n' "$cut_sha"
  printf 'version=%s\n' "$version"
  printf 'path\tsha256\n'
  while IFS= read -r path; do
    printf '%s\t%s\n' "$path" "$(sha256_file "$stage/$path")"
  done <"$expected_payload"
} >"$manifest"
find "$stage" -type f -exec chmod 0444 {} +
find "$stage" -type d -exec chmod 0555 {} +

validate_candidate
[[ "$(sha256_file "$candidate/candidate-manifest.tsv")" == \
  "$candidate_manifest_sha" ]] \
  || fail "candidate changed during bundle packaging"
[[ "$(sha256_file "$reviewed_metadata")" == "$reviewed_metadata_sha" ]] \
  || fail "reviewed metadata changed during bundle packaging"
[[ "$(sha256_file "$review_attestation")" == "$review_attestation_sha" ]] \
  || fail "review attestation changed during bundle packaging"
assert_source_roots_unchanged

stage_verifier_output=$(
  "$VERIFIER" \
    --repository "$repository" \
    --bundle "$stage" \
    --owner "$owner" \
    --cut-sha "$cut_sha" \
    --version "$version"
) || fail "reviewed metadata or packaged bundle failed the landed verifier"
[[ "$stage_verifier_output" == bundle_sha256=* ]] \
  || fail "landed verifier did not emit the bundle identity"

validate_candidate
[[ "$(sha256_file "$reviewed_metadata")" == "$reviewed_metadata_sha" ]] \
  || fail "reviewed metadata changed during bundle verification"
[[ "$(sha256_file "$review_attestation")" == "$review_attestation_sha" ]] \
  || fail "review attestation changed during bundle verification"
assert_source_roots_unchanged
[[ ! -e "$output" && ! -L "$output" ]] \
  || fail "output target was claimed during bundle publication"
mkdir -m 0700 "$output" 2>/dev/null \
  || fail "output target was claimed during bundle publication"
reservation_active=1
reservation_identity=$(path_identity "$output")
find "$stage" -type d -exec chmod u+rwx {} +
shopt -s dotglob nullglob
stage_entries=("$stage"/*)
shopt -u dotglob nullglob
((${#stage_entries[@]} > 0)) || fail "bundle staging directory is empty"
mv "${stage_entries[@]}" "$output/"
rmdir "$stage"
find "$output" -type d -exec chmod 0555 {} +
verifier_output=$(
  "$VERIFIER" \
    --repository "$repository" \
    --bundle "$output" \
    --owner "$owner" \
    --cut-sha "$cut_sha" \
    --version "$version"
) || fail "published reviewed bundle failed exact verification"
[[ "$verifier_output" == "$stage_verifier_output" ]] \
  || fail "published reviewed bundle identity differs from staging"
validate_candidate
[[ "$(sha256_file "$reviewed_metadata")" == "$reviewed_metadata_sha" ]] \
  || fail "reviewed metadata changed during bundle publication"
[[ "$(sha256_file "$review_attestation")" == "$review_attestation_sha" ]] \
  || fail "review attestation changed during bundle publication"
assert_source_roots_unchanged
installed=1
reservation_active=0
printf 'review_attestation_sha256=%s\n' "$review_attestation_sha"
printf '%s\n' "$verifier_output"
printf 'PASS: packaged reviewed owner cold-proof bundle: %s\n' "$output"
