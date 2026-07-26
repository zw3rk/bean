#!/usr/bin/env bash
# Apply the reviewed lode ownership catalog to the universal and explicit owner manifests.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: resolve-lode-ownership.sh [--write|--check] [REPOSITORY]

Generate or check the lode rows in the universal, Bitgongjakso, and zw3rk manifests.
EOF
}

mode=write
root_arg=
while (($#)); do
  case "$1" in
    --write)
      mode=write
      ;;
    --check)
      mode=check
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

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
if [[ -z "$root_arg" ]]; then
  root_arg=$(cd "$script_dir/../.." && pwd)
fi
root=$(cd "$root_arg" && pwd -P)
classifier="$script_dir/classify-lode-ownership.sh"
catalog="$root/config/architecture/lode-ownership.tsv"
universal="$root/config/architecture/kalxas-extraction.paths"
bitgong="$root/config/architecture/bitgongjakso-extraction.paths"
zw3rk="$root/config/architecture/zw3rk-bean-retained.paths"

[[ -x "$classifier" ]] || {
  printf '✗ missing executable lode ownership classifier: %s\n' "$classifier" >&2
  exit 1
}
"$classifier" --check "$root" >/dev/null

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bean-resolve-lode-ownership.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

perl - "$catalog" "$universal" "$bitgong" "$zw3rk" "$tmp" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);

my ($catalog_path, $universal_path, $bitgong_path, $zw3rk_path, $output_dir) = @ARGV;
my $manifest_header =
  "record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline";

sub fail {
  print STDERR "✗ $_[0]\n";
  exit 1;
}

open my $catalog, "<:raw", $catalog_path
  or fail("cannot read $catalog_path: $!");
my $catalog_header = <$catalog>;
defined $catalog_header or fail("empty catalog: $catalog_path");
chomp $catalog_header;
fail("invalid catalog header: $catalog_path")
  unless $catalog_header eq "path\tdisposition\towner\treason";

my %catalog;
my %catalog_count;
my $catalog_line = 1;
my $previous_path;
while (my $line = <$catalog>) {
  ++$catalog_line;
  chomp $line;
  fail("$catalog_path:$catalog_line: blank rows are forbidden") if $line eq "";
  my @field = split /\t/, $line, -1;
  fail("$catalog_path:$catalog_line: expected 4 fields") unless @field == 4;
  my ($path, $disposition, $owner, $reason) = @field;
  fail("$catalog_path:$catalog_line: invalid lode path '$path'")
    unless $path =~ m{\Alode/};
  fail("$catalog_path:$catalog_line: rows are not in deterministic byte order")
    if defined($previous_path) && $path lt $previous_path;
  $previous_path = $path;
  fail("$catalog_path:$catalog_line: duplicate path '$path'")
    if exists $catalog{$path};
  fail("$catalog_path:$catalog_line: empty reason") if $reason eq "" || $reason eq "-";
  if ($disposition eq "move") {
    fail("$catalog_path:$catalog_line: invalid move owner '$owner'")
      unless $owner eq "zw3rk" || $owner eq "bitgongjakso" || $owner eq "kalxas";
  } elsif ($disposition eq "replace" || $disposition eq "shared") {
    fail("$catalog_path:$catalog_line: $disposition authority must be split-coordinator")
      unless $owner eq "split-coordinator";
  } else {
    fail("$catalog_path:$catalog_line: invalid disposition '$disposition'");
  }
  $catalog{$path} = {
    disposition => $disposition,
    owner => $owner,
    reason => $reason,
  };
  ++$catalog_count{"$disposition:$owner"};
}
close $catalog or fail("cannot close $catalog_path: $!");
fail("catalog has no lode paths: $catalog_path") unless keys %catalog;

sub expected_disposition {
  my ($entry) = @_;
  return "repository-global-replacement" if $entry->{disposition} eq "replace";
  return "generated/shared-contract" if $entry->{disposition} eq "shared";
  return "kalxas-moved" if $entry->{owner} eq "kalxas";
  return "bitgongjakso-moved" if $entry->{owner} eq "bitgongjakso";
  return "zw3rk-retained";
}

sub expected_authority {
  my ($entry) = @_;
  return "split-coordinator"
    if $entry->{disposition} eq "replace" || $entry->{disposition} eq "shared";
  return $entry->{owner};
}

sub universal_row {
  my ($path, $entry) = @_;
  my $disposition = expected_disposition($entry);
  my $destination = $disposition eq "kalxas-moved" ? $path : "-";
  return join("\t", "classify", $disposition, "literal", $path, $destination,
    expected_authority($entry), "-", "-", "-");
}

sub view_row {
  my ($path, $entry, $owner) = @_;
  return unless $entry->{disposition} eq "move" && $entry->{owner} eq $owner;
  my $disposition = $owner eq "bitgongjakso"
    ? "bitgongjakso-moved"
    : "zw3rk-retained";
  return join("\t", "classify", $disposition, "literal", $path, $path,
    $owner, "-", "-", "-");
}

sub read_manifest {
  my ($path) = @_;
  open my $fh, "<:raw", $path or fail("cannot read $path: $!");
  my $header = <$fh>;
  defined $header or fail("empty manifest: $path");
  chomp $header;
  fail("invalid manifest header: $path") unless $header eq $manifest_header;
  my @row;
  my $line_number = 1;
  my $previous;
  while (my $line = <$fh>) {
    ++$line_number;
    chomp $line;
    fail("$path:$line_number: blank rows are forbidden") if $line eq "";
    my @field = split /\t/, $line, -1;
    fail("$path:$line_number: expected 9 fields") unless @field == 9;
    fail("$path:$line_number: rows are not in deterministic byte order")
      if defined($previous) && $line lt $previous;
    $previous = $line;
    push @row, \@field;
  }
  close $fh or fail("cannot close $path: $!");
  return \@row;
}

sub write_manifest {
  my ($input_path, $kind, $output_path) = @_;
  my $rows = read_manifest($input_path);
  my @output;
  my %seen_lode;
  for my $field (@{$rows}) {
    my ($record, $disposition, $match, $source, $destination, $authority,
        $resolver, $predicate, $deadline) = @{$field};
    if ($record eq "classify" && $source =~ m{\Alode/}) {
      my $entry = $catalog{$source};
      fail("$input_path: lode classification is absent from catalog: $source")
        unless defined $entry;
      fail("$input_path: duplicate lode classification: $source")
        if $seen_lode{$source}++;
      if ($kind eq "universal"
          && $disposition eq "generated/shared-contract"
          && $entry->{disposition} ne "shared") {
        fail("existing shared contract is not declared shared in catalog: $source");
      }
      next;
    }
    if ($kind eq "universal" && $record eq "require" && $source =~ m{\Alode/}) {
      my $entry = $catalog{$source};
      fail("$input_path: required lode path is absent from catalog: $source")
        unless defined $entry;
      $field->[1] = expected_disposition($entry);
      $field->[5] = expected_authority($entry);
    }
    push @output, join("\t", @{$field});
  }

  if ($kind eq "universal") {
    for my $path (keys %catalog) {
      fail("$input_path: catalog path has no existing universal classification: $path")
        unless $seen_lode{$path};
      push @output, universal_row($path, $catalog{$path});
    }
  } else {
    my $owner = $kind;
    for my $path (keys %catalog) {
      my $row = view_row($path, $catalog{$path}, $owner);
      push @output, $row if defined $row;
    }
  }

  @output = sort { $a cmp $b } @output;
  my %seen;
  for my $line (@output) {
    fail("$input_path: generated duplicate row: $line") if $seen{$line}++;
  }
  my $bytes = $manifest_header . "\n" . join("\n", @output) . "\n";
  open my $out, ">:raw", $output_path or fail("cannot write $output_path: $!");
  print {$out} $bytes or fail("cannot write $output_path: $!");
  close $out or fail("cannot close $output_path: $!");
  print STDERR "MANIFEST\t$kind\trows=" . scalar(@output)
    . "\tsha256=" . sha256_hex($bytes) . "\n";
}

write_manifest($universal_path, "universal", "$output_dir/universal");
write_manifest($bitgong_path, "bitgongjakso", "$output_dir/bitgongjakso");
write_manifest($zw3rk_path, "zw3rk", "$output_dir/zw3rk");

print STDERR "CATALOG\tpaths=" . scalar(keys %catalog) . "\n";
for my $key (sort keys %catalog_count) {
  print STDERR "COUNT\t$key\t$catalog_count{$key}\n";
}
PERL

check_or_write() {
  local generated=$1
  local destination=$2
  case "$mode" in
    write)
      cp "$generated" "$destination"
      ;;
    check)
      if ! cmp -s "$generated" "$destination"; then
        printf '✗ stale resolved lode rows: %s (run --write)\n' "$destination" >&2
        diff -u "$destination" "$generated" >&2 || true
        exit 1
      fi
      ;;
  esac
}

check_or_write "$tmp/universal" "$universal"
check_or_write "$tmp/bitgongjakso" "$bitgong"
check_or_write "$tmp/zw3rk" "$zw3rk"

if [[ "$mode" == write ]]; then
  printf '✓ wrote resolved lode ownership rows to all three manifests\n'
else
  printf '✓ resolved lode ownership rows are deterministic and fresh\n'
fi
