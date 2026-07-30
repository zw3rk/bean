#!/usr/bin/env bash
# Validate the exact cross-owner source-coordinate inventory.
set -euo pipefail

usage() {
  cat <<'USAGE'
usage: check-owner-coordinate-conversion.sh [REPOSITORY]

Validate the exact 51-row source-coordinate contract. This check does not evaluate artifact,
cold-build, acceptance, publication, deployment, or source-cut evidence and grants no authority.
USAGE
}

fail() {
  printf 'owner coordinate conversion: %s\n' "$*" >&2
  exit 1
}

root_arg=
while (($#)); do
  case "$1" in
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

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-coordinate-check.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
contract_frontier="$TMP/contract-frontier.tsv"
counts="$TMP/counts.properties"

if ! perl - "$ROOT" "$CONTRACT" "$ARTIFACT_FAMILY" \
  "$contract_frontier" "$counts" <<'PERL'
use strict;
use warnings;
use bytes;

my ($root, $contract_path, $family_path, $frontier_path, $counts_path) = @ARGV;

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
    target_owner required_coordinate
  ));

open my $frontier, ">:raw", $frontier_path
  or fail("cannot create normalized coordinate frontier: $!");
my ($rows, $bitgong, $kalxas) = (0, 0, 0);
my $previous;
for my $line (@line) {
  fail("coordinate contract contains a blank row") if $line eq "";
  my @field = split /\t/, $line, -1;
  fail("coordinate row does not contain exactly eight fields") unless @field == 8;
  fail("coordinate rows are not strictly byte-sorted")
    if defined($previous) && $line le $previous;
  $previous = $line;
  my (
    $owner, $source, $build_path, $edge_kind, $configuration,
    $target, $target_owner, $coordinate,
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
  target _target_owner _coordinate; do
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
printf 'COORDINATES\trows=%s\tbitgongjakso=%s\tkalxas=%s\tsha256=%s\n' \
  "$rows" "$bitgongjakso_rows" "$kalxas_rows" "$contract_sha"
printf 'EVIDENCE_STATUS\tDEFERRED_NOT_EVALUATED\n'
printf 'AUTHORITY\tNOT_ARTIFACT_PROOF_NOT_CUT_AUTHORITY\n'
printf 'PASS\tOwner coordinate source conversion is exact; artifact and cold proof are deferred\n'
