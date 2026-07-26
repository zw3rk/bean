#!/usr/bin/env bash
# Insert the exact staged zw3rk artifact checksums into a copied consumer's strict Gradle metadata.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
FIXTURE=
REPOSITORY=
VERSION=
LEDGER_SHA=

usage() {
  printf '%s\n' \
    'usage: scripts/materialize-external-consumer-verification.sh' \
    '       --fixture COPIED_FIXTURE --repository STAGED_REPOSITORY' \
    '       --version IMMUTABLE_VERSION --ledger-sha256 SHA256'
}

while (($#)); do
  case "$1" in
    --fixture)
      shift
      FIXTURE=${1-}
      ;;
    --repository)
      shift
      REPOSITORY=${1-}
      ;;
    --version)
      shift
      VERSION=${1-}
      ;;
    --ledger-sha256)
      shift
      LEDGER_SHA=${1-}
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

[[ -n "$FIXTURE" && -d "$FIXTURE" ]] || fail "--fixture must name a copied fixture directory"
[[ -n "$REPOSITORY" && -d "$REPOSITORY" ]] \
  || fail "--repository must name a staged repository directory"
[[ "$VERSION" =~ ^0[.]1[.]0-cut[.][0-9a-f]{12}$ ]] \
  || fail "--version must be one exact immutable CUT-04 version"
[[ "$LEDGER_SHA" =~ ^[0-9a-f]{64}$ ]] \
  || fail "--ledger-sha256 must be one exact lowercase SHA-256"

FIXTURE=$(cd "$FIXTURE" && pwd -P)
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)
METADATA="$FIXTURE/gradle/verification-metadata.xml"
LEDGER="$REPOSITORY/.bean-evidence/sha256sums.tsv"
PROVENANCE="$REPOSITORY/.bean-evidence/provenance.properties"
[[ -f "$METADATA" ]] || fail "fixture lacks gradle/verification-metadata.xml"
[[ -f "$LEDGER" ]] || fail "staged repository lacks checksum ledger"
[[ -f "$PROVENANCE" ]] || fail "staged repository lacks provenance"

actual_ledger_sha=$(
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' "$LEDGER"
)
[[ "$actual_ledger_sha" == "$LEDGER_SHA" ]] || fail "producer checksum ledger SHA-256 mismatch"
grep -Fxq "version=$VERSION" "$PROVENANCE" || fail "producer provenance version mismatch"
source_sha=$(sed -n 's/^source_sha=//p' "$PROVENANCE")
[[ "$source_sha" =~ ^[0-9a-f]{40}$ ]] || fail "producer provenance source SHA is malformed"
[[ "$VERSION" == "0.1.0-cut.${source_sha:0:12}" ]] \
  || fail "producer provenance source SHA/version mismatch"
"$VERIFIER" --source-sha "$source_sha" "$REPOSITORY" >/dev/null

marker='<!-- ZW3RK_CUT_COMPONENTS_FROM_LEDGER -->'
[[ "$(grep -Fc "$marker" "$METADATA")" -eq 1 ]] \
  || fail "verification metadata must contain exactly one producer-ledger insertion marker"
if grep -Fq '<component group="com.zw3rk.bean"' "$METADATA"; then
  fail "checked metadata must not carry stale commit-specific zw3rk component checksums"
fi

perl - "$LEDGER" "$METADATA" "$VERSION" "$marker" <<'PERL'
use strict;
use warnings;

my ($ledger_path, $metadata_path, $version, $marker) = @ARGV;
my %components;

open my $ledger, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
my $header = <$ledger>;
die "invalid checksum ledger header\n" unless $header eq "path\tsha256\n";
while (my $line = <$ledger>) {
  chomp $line;
  my ($path, $sha) = split /\t/, $line, -1;
  next unless $path =~ m{\Acom/zw3rk/bean/([^/]+)/\Q$version\E/([^/]+)\z};
  my ($component, $artifact) = ($1, $2);
  next unless $artifact =~ /(?:[.]jar|[.]pom|[.]module)\z/;
  die "invalid producer checksum for $path\n" unless $sha =~ /\A[0-9a-f]{64}\z/;
  $components{$component}{$artifact} = $sha;
}
close $ledger or die "cannot close $ledger_path: $!\n";
die "producer ledger yielded no zw3rk components\n" unless keys %components;

my $generated = "";
for my $component (sort keys %components) {
  $generated .=
    qq{<component group="com.zw3rk.bean" name="$component" version="$version">\n};
  for my $artifact (sort keys %{$components{$component}}) {
    my $sha = $components{$component}{$artifact};
    $generated .= qq{            <artifact name="$artifact">\n};
    $generated .=
      qq{               <sha256 value="$sha" origin="CUT-04 producer sha256sums.tsv"/>\n};
    $generated .= qq{            </artifact>\n};
  }
  $generated .= qq{         </component>};
  $generated .= "\n         " unless $component eq (sort keys %components)[-1];
}

open my $input, "<:raw", $metadata_path or die "cannot read $metadata_path: $!\n";
local $/;
my $xml = <$input>;
close $input or die "cannot close $metadata_path: $!\n";
my $count = ($xml =~ s/\Q$marker\E/$generated/);
die "producer-ledger marker replacement was not unique\n" unless $count == 1;

open my $output, ">:raw", $metadata_path or die "cannot write $metadata_path: $!\n";
print {$output} $xml;
close $output or die "cannot close $metadata_path: $!\n";
PERL

printf 'PASS: materialized strict zw3rk dependency checksums from producer ledger: %s\n' "$FIXTURE"
