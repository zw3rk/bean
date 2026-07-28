#!/usr/bin/env bash
# Resolve every tracked lode artifact to one subject owner, an exact shared contract, or a
# repository-local generated index.
#
# The classifier is deliberately path-subject based. Mixed-subject paths must have an exact,
# reviewed override; independently editable copies are never emitted.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: classify-lode-ownership.sh [--write|--check] [REPOSITORY]

Generate or check config/architecture/lode-ownership.tsv for every tracked path under lode/.
EOF
}

mode='print'
root_arg=
while (($#)); do
  case "$1" in
    --write)
      mode='write'
      ;;
    --check)
      mode='check'
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      printf '✗ unknown option: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
    *)
      if [[ -n "$root_arg" ]]; then
        printf '✗ only one repository argument is allowed\n' >&2
        exit 2
      fi
      root_arg=$1
      ;;
  esac
  shift
done

if [[ -z "$root_arg" ]]; then
  root_arg=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
fi
root=$(cd "$root_arg" && pwd -P)
policy="$root/config/architecture/lode-owner-overrides.tsv"
output="$root/config/architecture/lode-ownership.tsv"

[[ -f "$policy" ]] || {
  printf '✗ missing lode owner override policy: %s\n' "$policy" >&2
  exit 1
}

tmp=$(mktemp "${TMPDIR:-/tmp}/bean-lode-ownership.XXXXXX")
trap 'rm -f "$tmp"' EXIT

perl - "$root" "$policy" >"$tmp" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);

my ($root, $policy_path) = @ARGV;

sub fail {
  print STDERR "✗ $_[0]\n";
  exit 1;
}

sub encode_path {
  my ($path) = @_;
  $path =~ s/%/%25/g;
  $path =~ s/\t/%09/g;
  $path =~ s/\n/%0A/g;
  $path =~ s/\r/%0D/g;
  return $path;
}

open my $policy, "<:raw", $policy_path or fail("cannot read $policy_path: $!");
my $header = <$policy>;
defined $header or fail("empty override policy: $policy_path");
chomp $header;
fail("invalid override policy header: $policy_path")
  unless $header eq "path\towner\treason";

my %override;
my $line_number = 1;
my $previous_path;
while (my $line = <$policy>) {
  $line_number++;
  chomp $line;
  next if $line eq "";
  my @field = split /\t/, $line, -1;
  fail("$policy_path:$line_number: expected 3 fields") unless @field == 3;
  my ($path, $owner, $reason) = @field;
  fail("$policy_path:$line_number: invalid path") unless $path =~ m{\Alode/};
  fail("$policy_path:$line_number: invalid owner '$owner'")
    unless $owner eq "zw3rk" || $owner eq "bitgongjakso" || $owner eq "kalxas"
      || $owner eq "shared";
  fail("$policy_path:$line_number: empty reason") if $reason eq "" || $reason eq "-";
  fail("$policy_path:$line_number: duplicate override '$path'") if exists $override{$path};
  fail("$policy_path:$line_number: overrides are not in deterministic byte order")
    if defined($previous_path) && $path lt $previous_path;
  $previous_path = $path;
  $override{$path} = [$owner, $reason];
}
close $policy or fail("cannot close $policy_path: $!");

open my $git, "-|", "git", "-C", $root, "ls-files", "-z", "--", "lode"
  or fail("cannot enumerate tracked lode paths: $!");
binmode $git, ":raw";
local $/;
my $bytes = <$git>;
close $git or fail("git ls-files failed for $root");
my @paths = grep { length $_ } split /\0/, defined($bytes) ? $bytes : "";
fail("no tracked lode paths in $root") unless @paths;

my @kalxas_pattern = (
  qr{\Alode/reports/(?:preview-lsm-smoke|synthetic-lsm-rollback)(?:/|\z)},
  qr{\Alode/reports/(?:local-verification-only|public-mempool-recheck|source-authority-recheck)-[0-9]{8}T[0-9]{6}Z(?:/|\z)},
  qr{(?:\A|[-_/])bean-index(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])indexer(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])sentry(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])kalxas(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])clickhouse(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])observatory(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])coordinator(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])cnt(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])dex(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])cardanoscan(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])koios(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])ogmios(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])utxorpc(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])kupo(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])pending-order(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])projection(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])token-metadata(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])cip26(?:[-_\/.]|\z)},
);
my @bitgong_pattern = (
  qr{(?:\A|[-_/])wallet(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])relay(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])forge(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])adoption(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])fuzzer(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])fuzzing(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])flood(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])wavefront(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])pooltool(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])winrate(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])darwin(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])node-ops(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])cluster-perf(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])perf-diff(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])net-fork(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])divergence(?:[-_\/.]|\z)},
  qr{(?:\A|[-_/])fork-analysis(?:[-_\/.]|\z)},
);

my %tracked = map { $_ => 1 } @paths;
for my $path (keys %override) {
  fail("stale override for untracked path '$path'") unless $tracked{$path};
}

my @row;
my %count;
for my $path (sort { $a cmp $b } @paths) {
  my $lower = lc $path;
  if ($path eq "lode/README.md" || $path =~ m{/index[.]md\z}) {
    fail("override targets generated index '$path'") if exists $override{$path};
    push @row, join("\t", encode_path($path), "replace", "split-coordinator",
      "repository-local-generated-index");
    $count{"replace:split-coordinator"}++;
    next;
  }

  my $kalxas = grep { $lower =~ $_ } @kalxas_pattern;
  my $bitgong = grep { $lower =~ $_ } @bitgong_pattern;
  my ($owner, $reason);
  if ($kalxas && $bitgong) {
    fail("mixed-subject path requires exact override: '$path'") unless exists $override{$path};
    ($owner, $reason) = @{$override{$path}};
  } elsif (exists $override{$path}) {
    ($owner, $reason) = @{$override{$path}};
  } elsif ($kalxas) {
    ($owner, $reason) = ("kalxas", "path-subject-kalxas");
  } elsif ($bitgong) {
    ($owner, $reason) = ("bitgongjakso", "path-subject-bitgongjakso");
  } else {
    ($owner, $reason) = ("zw3rk", "default-node-or-split-provenance");
  }
  if ($owner eq "shared") {
    push @row, join("\t", encode_path($path), "shared", "split-coordinator", $reason);
    $count{"shared:split-coordinator"}++;
  } else {
    push @row, join("\t", encode_path($path), "move", $owner, $reason);
    $count{"move:$owner"}++;
  }
}

print "path\tdisposition\towner\treason\n";
print "$_\n" for @row;

my $canonical = join("\n", @row) . "\n";
print STDERR "PATHS\t" . scalar(@row) . "\n";
for my $key (sort keys %count) {
  print STDERR "COUNT\t$key\t$count{$key}\n";
}
print STDERR "SHA256\t" . sha256_hex($canonical) . "\n";
PERL

case "$mode" in
  print)
    cat "$tmp"
    ;;
  write)
    cp "$tmp" "$output"
    printf '✓ wrote %s\n' "$output"
    ;;
  check)
    [[ -f "$output" ]] || {
      printf '✗ missing generated catalog: %s\n' "$output" >&2
      exit 1
    }
    if ! cmp -s "$tmp" "$output"; then
      printf '✗ stale generated catalog: %s (run --write)\n' "$output" >&2
      diff -u "$output" "$tmp" >&2 || true
      exit 1
    fi
    printf '✓ lode ownership catalog is deterministic and fresh\n'
    ;;
esac
