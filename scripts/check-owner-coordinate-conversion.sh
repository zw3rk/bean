#!/usr/bin/env bash
# Validate the exact cross-owner coordinate inventory and optional external proof evidence.
set -euo pipefail

usage() {
  cat <<'USAGE'
usage: check-owner-coordinate-conversion.sh \
  [--transition-record FILE | --terminal-closure FILE] \
  [--zw3rk-owner-manifest FILE \
   --bitgongjakso-owner-manifest FILE \
   --kalxas-owner-manifest FILE \
   --acceptance-manifest FILE] \
  [REPOSITORY]

Without external evidence, validate the exact 51-row source contract in its fail-closed pending
state. A transition record binds reviewed candidate-C manifests and permits only terminal replay.
A terminal closure binds exact terminal-T manifests and records external proof acceptance. Neither
external record grants source-cut, publication, deployment, or remote authority.
USAGE
}

fail() {
  printf 'owner coordinate conversion: %s\n' "$*" >&2
  exit 1
}

transition_record=
terminal_closure=
zw3rk_owner_manifest=
bitgongjakso_owner_manifest=
kalxas_owner_manifest=
acceptance_manifest=
root_arg=
while (($#)); do
  case "$1" in
    --transition-record)
      shift
      transition_record=${1-}
      ;;
    --terminal-closure)
      shift
      terminal_closure=${1-}
      ;;
    --zw3rk-owner-manifest)
      shift
      zw3rk_owner_manifest=${1-}
      ;;
    --bitgongjakso-owner-manifest)
      shift
      bitgongjakso_owner_manifest=${1-}
      ;;
    --kalxas-owner-manifest)
      shift
      kalxas_owner_manifest=${1-}
      ;;
    --acceptance-manifest)
      shift
      acceptance_manifest=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      fail "unknown option: $1"
      ;;
    *)
      [[ -z "$root_arg" ]] || fail "only one repository argument is allowed"
      root_arg=$1
      ;;
  esac
  shift
done

[[ -z "$transition_record" || -z "$terminal_closure" ]] \
  || fail "transition record and terminal closure are mutually exclusive"

evidence_count=0
for evidence in \
  "$zw3rk_owner_manifest" "$bitgongjakso_owner_manifest" \
  "$kalxas_owner_manifest" "$acceptance_manifest"; do
  [[ -z "$evidence" ]] || evidence_count=$((evidence_count + 1))
done
if [[ -n "$transition_record" || -n "$terminal_closure" ]]; then
  [[ "$evidence_count" -eq 4 ]] \
    || fail "external evidence requires all three owner manifests and the acceptance manifest"
elif [[ "$evidence_count" -ne 0 ]]; then
  fail "owner and acceptance manifests require a transition record or terminal closure"
fi

if [[ -z "$root_arg" ]]; then
  root_arg=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi
[[ -d "$root_arg" && ! -L "$root_arg" ]] \
  || fail "repository must be an existing non-symlink directory"
ROOT=$(cd "$root_arg" && pwd -P)
CONTRACT_REL=config/architecture/owner-root-coordinate-conversion.tsv
ARTIFACT_FAMILY_REL=config/architecture/zw3rk-artifact-family.tsv
CONTRACT="$ROOT/$CONTRACT_REL"
ARTIFACT_FAMILY="$ROOT/$ARTIFACT_FAMILY_REL"
DEPENDENCY_CHECKER="$ROOT/scripts/check-dependency-direction.sh"

[[ -f "$CONTRACT" && ! -L "$CONTRACT" ]] \
  || fail "coordinate contract is absent, non-regular, or a symlink"
[[ -f "$ARTIFACT_FAMILY" && ! -L "$ARTIFACT_FAMILY" ]] \
  || fail "zw3rk artifact family is absent, non-regular, or a symlink"
[[ -x "$DEPENDENCY_CHECKER" && -f "$DEPENDENCY_CHECKER" \
  && ! -L "$DEPENDENCY_CHECKER" ]] \
  || fail "dependency-direction checker is absent or non-executable"

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

canonical_file() {
  local path=$1
  local label=$2
  [[ -f "$path" && ! -L "$path" ]] \
    || fail "$label must be an existing non-symlink regular file"
  local name parent physical
  name=${path##*/}
  parent=${path%/*}
  [[ "$parent" != "$path" ]] || parent=.
  parent=$(cd "$parent" && pwd -P)
  physical="$parent/$name"
  [[ "$path" == "$physical" ]] || fail "$label must use its canonical absolute path"
  printf '%s\n' "$physical"
}

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-coordinate-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
contract_frontier="$TMP/contract-frontier.tsv"
counts="$TMP/counts.properties"

if ! perl -MDigest::SHA=sha256_hex - "$ROOT" "$CONTRACT" "$ARTIFACT_FAMILY" \
  "$contract_frontier" "$counts" <<'PERL'
use strict;
use warnings;
use bytes;

my ($root, $contract_path, $family_path, $frontier_path, $counts_path) = @ARGV;
my $pending = "CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF";
my $terminal = "TERMINAL_COLD_PROOF_ACCEPTED";

sub fail {
  print STDERR "owner coordinate conversion: $_[0]\n";
  exit 1;
}

sub bytes {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or fail("cannot read $label: $!");
  local $/;
  my $value = <$fh>;
  close $fh or fail("cannot close $label: $!");
  $value = "" unless defined $value;
  fail("$label contains CR, NUL, C0, or DEL bytes")
    if $value =~ /[\x00-\x08\x0b-\x1f\x7f]/;
  fail("$label lacks one final newline") unless $value =~ /\n\z/;
  return $value;
}

my $family = bytes($family_path, "zw3rk artifact family");
my @family_line = split /\n/, $family;
my $family_header = shift @family_line;
fail("zw3rk artifact family header mismatch")
  unless $family_header eq
    "project\tartifact_id\tkind\tstatus\tacceptance_basis";
my %artifact;
my $previous_family;
for my $line (@family_line) {
  my @field = split /\t/, $line, -1;
  fail("zw3rk artifact family row does not contain exactly five fields")
    unless @field == 5;
  fail("zw3rk artifact family rows are not strictly byte-sorted")
    if defined($previous_family) && $line le $previous_family;
  $previous_family = $line;
  my ($project, $artifact, $kind, $status, $basis) = @field;
  fail("zw3rk artifact family contains a duplicate project: $project")
    if exists $artifact{$project};
  fail("zw3rk artifact family contains a non-accepted project: $project")
    unless $status eq "accepted";
  $artifact{$project} = $artifact;
}

my $contract = bytes($contract_path, "coordinate contract");
my @line = split /\n/, $contract;
my $header = shift @line;
fail("coordinate contract header mismatch")
  unless $header eq join("\t", qw(
    owner source_project build_path edge_kind configuration target_project
    target_owner required_coordinate status
  ));

open my $frontier, ">:raw", $frontier_path
  or fail("cannot create normalized coordinate frontier: $!");
my ($rows, $bitgong, $kalxas) = (0, 0, 0);
my $previous;
for my $line (@line) {
  fail("coordinate contract contains a blank row") if $line eq "";
  my @field = split /\t/, $line, -1;
  fail("coordinate row does not contain exactly nine fields") unless @field == 9;
  fail("coordinate rows are not strictly byte-sorted")
    if defined($previous) && $line le $previous;
  $previous = $line;
  my (
    $owner, $source, $build_path, $edge_kind, $configuration,
    $target, $target_owner, $coordinate, $status,
  ) = @field;
  fail("unexpected coordinate owner: $owner")
    unless $owner eq "bitgongjakso" || $owner eq "kalxas";
  fail("coordinate row names a missing or foreign build file: $build_path")
    unless $build_path eq "$source/build.gradle.kts"
      && -f "$root/$build_path" && !-l "$root/$build_path";
  fail("unexpected coordinate edge kind: $edge_kind")
    unless $edge_kind eq "MAIN" || $edge_kind eq "TEST";
  fail("coordinate target is not zw3rk-owned: $target") unless $target_owner eq "zw3rk";
  fail("coordinate target is absent from the zw3rk artifact family: $target")
    unless exists $artifact{$target};
  my $expected =
    'com.zw3rk.bean:' . $artifact{$target} . ':${ZW3RK_ARTIFACT_VERSION}';
  fail("coordinate differs from the zw3rk artifact family: $coordinate")
    unless $coordinate eq $expected;
  if ($status eq $terminal) {
    fail("terminal cold-proof status is external evidence and is forbidden in the source contract");
  }
  fail("coordinate rows must atomically retain $pending")
    unless $status eq $pending;
  print {$frontier} join(
    "\t", $owner, $source, $edge_kind, $configuration, $target, $target_owner
  ), "\n";
  ++$rows;
  $owner eq "bitgongjakso" ? ++$bitgong : ++$kalxas;
}
close $frontier or fail("cannot close normalized coordinate frontier: $!");
fail("expected 51 coordinate rows, found $rows") unless $rows == 51;
fail("expected 30 Bitgongjakso coordinate rows, found $bitgong") unless $bitgong == 30;
fail("expected 21 Kalxas coordinate rows, found $kalxas") unless $kalxas == 21;

open my $counts, ">:raw", $counts_path
  or fail("cannot create coordinate counts: $!");
print {$counts} "rows=$rows\nbitgongjakso=$bitgong\nkalxas=$kalxas\n";
close $counts or fail("cannot close coordinate counts: $!");
PERL
then
  exit 1
fi

"$DEPENDENCY_CHECKER" "$ROOT" |
  awk -F '\t' '
    $1 == "PROJECT" {
      project = $2
      for (field = 3; field <= NF; ++field) {
        split($field, pair, "=")
        if (pair[1] == "owner") {
          owner[project] = pair[2]
        }
      }
    }
    $1 == "MAIN" || $1 == "TEST" {
      if (owner[$2] != owner[$4]) {
        print owner[$2] "\t" $2 "\t" $1 "\t" $3 "\t" $4 "\t" owner[$4]
      }
    }
  ' | LC_ALL=C sort >"$TMP/discovered-frontier.tsv"
if ! cmp -s "$contract_frontier" "$TMP/discovered-frontier.tsv"; then
  diff -u "$contract_frontier" "$TMP/discovered-frontier.tsv" >&2 || true
  fail "coordinate contract differs from the discovered owner frontier"
fi

while IFS=$'\t' read -r owner _source build_path _edge_kind configuration \
  target _target_owner _coordinate _status; do
  [[ "$owner" == owner ]] && continue
  grep -Fq "${configuration}(zw3rkDependency(\":$target\"))" "$ROOT/$build_path" \
    || fail "converted helper edge is absent: $build_path $configuration :$target"
  if grep -Eq \
    "${configuration}[[:space:]]*\\([[:space:]]*project[[:space:]]*\\([[:space:]]*\\\"?:${target}\\\"?[[:space:]]*\\)[[:space:]]*\\)" \
    "$ROOT/$build_path"; then
    fail "direct cross-owner project edge survives: $build_path $configuration :$target"
  fi
done <"$CONTRACT"

rows=$(awk -F= '$1 == "rows" { print $2 }' "$counts")
bitgongjakso_rows=$(awk -F= '$1 == "bitgongjakso" { print $2 }' "$counts")
kalxas_rows=$(awk -F= '$1 == "kalxas" { print $2 }' "$counts")
contract_sha=$(sha256_file "$CONTRACT")
printf 'COORDINATES\trows=%s\tbitgongjakso=%s\tkalxas=%s' \
  "$rows" "$bitgongjakso_rows" "$kalxas_rows"
printf '\tstatus=CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF\tsha256=%s\n' \
  "$contract_sha"

if [[ -z "$transition_record" && -z "$terminal_closure" ]]; then
  printf 'PROOF_STATUS\tPENDING_COLD_PROOF\n'
  printf 'PASS\tOwner coordinate conversion is exact; external cold proof remains pending\n'
  exit 0
fi

record_mode=
record=
if [[ -n "$transition_record" ]]; then
  record_mode=transition
  record=$transition_record
else
  record_mode=terminal
  record=$terminal_closure
fi

record=$(canonical_file "$record" "$record_mode record")
zw3rk_owner_manifest=$(canonical_file "$zw3rk_owner_manifest" "zw3rk owner manifest")
bitgongjakso_owner_manifest=$(
  canonical_file "$bitgongjakso_owner_manifest" "Bitgongjakso owner manifest"
)
kalxas_owner_manifest=$(
  canonical_file "$kalxas_owner_manifest" "Kalxas owner manifest"
)
acceptance_manifest=$(canonical_file "$acceptance_manifest" "acceptance manifest")
for external_evidence in \
  "$record" "$zw3rk_owner_manifest" "$bitgongjakso_owner_manifest" \
  "$kalxas_owner_manifest" "$acceptance_manifest"; do
  case "$external_evidence" in
    "$ROOT"|"$ROOT"/*)
      fail "proof records and manifests must remain external to the source repository"
      ;;
  esac
done

repository_top=$(git -C "$ROOT" rev-parse --show-toplevel 2>/dev/null) \
  || fail "evidence validation requires a Git worktree"
repository_top=$(cd "$repository_top" && pwd -P)
[[ "$repository_top" == "$ROOT" ]] \
  || fail "evidence validation requires the true Git top-level"
head_sha=$(git -C "$ROOT" rev-parse --verify "HEAD^{commit}" 2>/dev/null) \
  || fail "repository has no readable HEAD"
[[ -z $(git -C "$ROOT" status --porcelain=v1 --untracked-files=all) ]] \
  || fail "evidence validation requires a clean repository"

bound_sha=
if [[ "$record_mode" == transition ]]; then
  bound_sha=$(awk -F= '$1 == "candidate_cut_sha" { print $2 }' "$record")
  [[ "$bound_sha" =~ ^[0-9a-f]{40}$ ]] \
    || fail "transition candidate CUT is malformed"
  [[ "$bound_sha" != "$head_sha" ]] \
    || fail "transition candidate CUT must precede the terminal source"
  git -C "$ROOT" merge-base --is-ancestor "$bound_sha" "$head_sha" 2>/dev/null \
    || fail "transition candidate CUT is not an ancestor of the terminal source"
  git -C "$ROOT" cat-file blob "$bound_sha:$CONTRACT_REL" \
    >"$TMP/candidate-coordinate-contract.tsv" 2>/dev/null \
    || fail "transition candidate CUT lacks the coordinate contract"
  candidate_contract_sha=$(sha256_file "$TMP/candidate-coordinate-contract.tsv")
  [[ "$candidate_contract_sha" == "$contract_sha" ]] \
    || fail "transition candidate and terminal coordinate contracts differ"
else
  bound_sha=$(awk -F= '$1 == "terminal_cut_sha" { print $2 }' "$record")
  [[ "$bound_sha" =~ ^[0-9a-f]{40}$ ]] \
    || fail "terminal closure CUT is malformed"
  [[ "$bound_sha" == "$head_sha" ]] \
    || fail "terminal closure CUT differs from repository HEAD"
fi

if ! perl -MDigest::SHA=sha256_hex - \
  "$record_mode" "$record" "$bound_sha" "$contract_sha" \
  "$zw3rk_owner_manifest" "$bitgongjakso_owner_manifest" \
  "$kalxas_owner_manifest" "$acceptance_manifest" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);

my (
  $mode, $record_path, $bound_sha, $contract_sha,
  $zw3rk_path, $bitgong_path, $kalxas_path, $acceptance_path,
) = @ARGV;

sub fail {
  print STDERR "owner coordinate conversion: $_[0]\n";
  exit 1;
}

sub bytes {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or fail("cannot read $label: $!");
  local $/;
  my $value = <$fh>;
  close $fh or fail("cannot close $label: $!");
  $value = "" unless defined $value;
  fail("$label contains CR, NUL, C0, or DEL bytes")
    if $value =~ /[\x00-\x08\x0b-\x1f\x7f]/;
  fail("$label lacks one final newline") unless $value =~ /\n\z/;
  return $value;
}

sub file_sha {
  my ($path, $label) = @_;
  return sha256_hex(bytes($path, $label));
}

sub properties {
  my ($path, $label, $keys) = @_;
  my @line = split /\n/, bytes($path, $label);
  fail("$label keys or order mismatch") unless @line == @$keys;
  my %value;
  for my $index (0 .. $#$keys) {
    my ($key, $value) = split /=/, $line[$index], 2;
    fail("$label keys or order mismatch")
      unless defined($value) && $key eq $keys->[$index] && length($value);
    fail("$label value contains a second equals sign: $key") if index($value, "=") >= 0;
    $value{$key} = $value;
  }
  return \%value;
}

sub owner_manifest {
  my ($path, $expected_owner, $cut_sha, $version) = @_;
  my @line = split /\n/, bytes($path, "$expected_owner owner manifest");
  fail("$expected_owner owner manifest is truncated") unless @line >= 6;
  fail("$expected_owner owner manifest format mismatch")
    unless shift(@line) eq "format=bean-owner-cold-proof-bundle-v1";
  fail("$expected_owner owner manifest owner mismatch")
    unless shift(@line) eq "owner=$expected_owner";
  fail("$expected_owner owner manifest CUT mismatch")
    unless shift(@line) eq "cut_sha=$cut_sha";
  fail("$expected_owner owner manifest version mismatch")
    unless shift(@line) eq "version=$version";
  fail("$expected_owner owner manifest columns mismatch")
    unless shift(@line) eq "path\tsha256";
  my $previous;
  for my $row (@line) {
    my ($path, $sha, @extra) = split /\t/, $row, -1;
    fail("$expected_owner owner manifest payload row is malformed")
      unless !@extra && length($path) && $sha =~ /\A[0-9a-f]{64}\z/;
    fail("$expected_owner owner manifest payload is not strictly sorted")
      if defined($previous) && $path le $previous;
    $previous = $path;
  }
}

sub acceptance_manifest {
  my ($path, $cut_sha, $version, $owner_sha) = @_;
  my @line = split /\n/, bytes($path, "acceptance manifest");
  my @expected = (
    "format=bean-local-split-acceptance-bundle-v1",
    "source_sha=$cut_sha",
    undef,
    "version=$version",
    "decision=ADR-0041",
    "authority_scope=LOCAL_THREE_REPOSITORY_SPLIT_ONLY",
    "machine_proof_scope=artifact+configuration+native+distribution+global-closure",
    "path\tsha256",
  );
  fail("acceptance manifest is truncated") unless @line >= @expected + 3;
  for my $index (0 .. $#expected) {
    next if $index == 2;
    fail("acceptance manifest metadata mismatch")
      unless $line[$index] eq $expected[$index];
  }
  fail("acceptance manifest census base is malformed")
    unless $line[2] =~ /\Acensus_base_sha=[0-9a-f]{40}\z/;
  splice @line, 0, scalar(@expected);
  my %payload;
  my $previous;
  for my $row (@line) {
    my ($payload_path, $sha, @extra) = split /\t/, $row, -1;
    fail("acceptance manifest payload row is malformed")
      unless !@extra && length($payload_path) && $sha =~ /\A[0-9a-f]{64}\z/;
    fail("acceptance manifest payload is not strictly sorted")
      if defined($previous) && $payload_path le $previous;
    fail("acceptance manifest contains a duplicate payload path")
      if exists $payload{$payload_path};
    $previous = $payload_path;
    $payload{$payload_path} = $sha;
  }
  for my $owner (qw(zw3rk bitgongjakso kalxas)) {
    my $payload_path = "owners/$owner/bundle-manifest.tsv";
    fail("acceptance manifest owner binding mismatch: $owner")
      unless ($payload{$payload_path} // "") eq $owner_sha->{$owner};
  }
}

my (@record_keys, $record_label);
if ($mode eq "transition") {
  $record_label = "transition record";
  @record_keys = qw(
    format candidate_cut_sha version coordinate_contract_sha256
    zw3rk_owner_manifest_sha256 bitgongjakso_owner_manifest_sha256
    kalxas_owner_manifest_sha256 acceptance_manifest_sha256
    terminal_replay_required reviewer reviewed_at
  );
} else {
  $record_label = "terminal closure";
  @record_keys = qw(
    format terminal_cut_sha version coordinate_contract_sha256
    zw3rk_owner_manifest_sha256 bitgongjakso_owner_manifest_sha256
    kalxas_owner_manifest_sha256 acceptance_manifest_sha256 status closed_at
  );
}
my $record = properties($record_path, $record_label, \@record_keys);
my $expected_version = "0.1.0-cut." . substr($bound_sha, 0, 12);
if ($mode eq "transition") {
  fail("transition record format mismatch")
    unless $record->{format} eq "bean-owner-coordinate-readiness-transition-v1";
  fail("transition candidate CUT mismatch")
    unless $record->{candidate_cut_sha} eq $bound_sha;
  fail("transition version is not derived from candidate CUT")
    unless $record->{version} eq $expected_version;
  fail("transition coordinate contract SHA-256 mismatch")
    unless $record->{coordinate_contract_sha256} eq $contract_sha;
  fail("transition record must require terminal replay")
    unless $record->{terminal_replay_required} eq "true";
  fail("transition reviewer binding is malformed")
    unless $record->{reviewer} =~ /\A[A-Za-z0-9][A-Za-z0-9._@+-]{2,127}\z/;
  fail("transition review time is malformed")
    unless $record->{reviewed_at}
      =~ /\A[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z\z/;
} else {
  fail("terminal closure format mismatch")
    unless $record->{format} eq "bean-owner-coordinate-terminal-closure-v1";
  fail("terminal closure CUT mismatch") unless $record->{terminal_cut_sha} eq $bound_sha;
  fail("terminal closure version is not derived from terminal CUT")
    unless $record->{version} eq $expected_version;
  fail("terminal coordinate contract SHA-256 mismatch")
    unless $record->{coordinate_contract_sha256} eq $contract_sha;
  fail("terminal closure status must be TERMINAL_COLD_PROOF_ACCEPTED")
    unless $record->{status} eq "TERMINAL_COLD_PROOF_ACCEPTED";
  fail("terminal closure time is malformed")
    unless $record->{closed_at}
      =~ /\A[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z\z/;
}

my %path = (
  zw3rk => $zw3rk_path,
  bitgongjakso => $bitgong_path,
  kalxas => $kalxas_path,
);
my %label = (
  zw3rk => "zw3rk",
  bitgongjakso => "Bitgongjakso",
  kalxas => "Kalxas",
);
my %owner_sha;
for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  $owner_sha{$owner} = file_sha($path{$owner}, "$owner owner manifest");
  my $key = "${owner}_owner_manifest_sha256";
  fail("$label{$owner} owner manifest SHA-256 mismatch")
    unless $record->{$key} eq $owner_sha{$owner};
  owner_manifest($path{$owner}, $owner, $bound_sha, $expected_version);
}
my $acceptance_sha = file_sha($acceptance_path, "acceptance manifest");
fail("acceptance manifest SHA-256 mismatch")
  unless $record->{acceptance_manifest_sha256} eq $acceptance_sha;
acceptance_manifest(
  $acceptance_path, $bound_sha, $expected_version, \%owner_sha
);
PERL
then
  exit 1
fi

if [[ "$record_mode" == transition ]]; then
  printf 'PROOF_STATUS\tCANDIDATE_ACCEPTED_TERMINAL_REPLAY_REQUIRED\n'
  printf 'PASS\tReviewed candidate bindings are exact; terminal replay remains required\n'
else
  printf 'PROOF_STATUS\tTERMINAL_COLD_PROOF_ACCEPTED\n'
  printf 'PASS\tExternal terminal coordinate proof closure is exact\n'
fi
