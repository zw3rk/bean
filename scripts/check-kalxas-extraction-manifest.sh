#!/usr/bin/env bash
# ADR-0040 / PKG-06 — validate the provisional Kalxas extraction inventory.
#
# Paths in the TSV are byte-preserving. A literal percent, tab, LF, or CR in a path is encoded as
# %25, %09, %0A, or %0D respectively. The checker obtains the tracked set from Git's NUL-delimited
# tree output; shell variables never hold the path inventory.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-kalxas-extraction-manifest.sh [--require-final] [REPOSITORY]

Validate config/architecture/kalxas-extraction.paths against REPOSITORY's HEAD.
--require-final additionally rejects every tracked path whose disposition is conditional.
EOF
}

REQUIRE_FINAL=0
ROOT_ARG=
while (($#)); do
  case "$1" in
    --require-final)
      REQUIRE_FINAL=1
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
      if [[ -n "$ROOT_ARG" ]]; then
        printf '✗ only one repository argument is allowed\n' >&2
        usage >&2
        exit 2
      fi
      ROOT_ARG=$1
      ;;
  esac
  shift
done

if [[ -z "$ROOT_ARG" ]]; then
  ROOT_ARG=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
fi
ROOT=$(cd "$ROOT_ARG" && pwd -P)
MANIFEST="$ROOT/config/architecture/kalxas-extraction.paths"

[[ -f "$MANIFEST" ]] || {
  printf '✗ missing Kalxas extraction manifest: %s\n' "$MANIFEST" >&2
  exit 1
}

exec perl - "$ROOT" "$MANIFEST" "$REQUIRE_FINAL" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);

my ($root, $manifest, $require_final) = @ARGV;
my $header =
  "record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline";
my %valid_record = map { $_ => 1 } qw(classify require deny);
my %valid_disposition = map { $_ => 1 } (
  "kalxas-moved",
  "zw3rk-retained",
  "bitgongjakso-moved",
  "generated/shared-contract",
  "conditional",
  "repository-global-replacement",
  "excluded",
);
my %valid_match = map { $_ => 1 } qw(literal tree);
my %classify_authority = (
  "kalxas-moved" => "kalxas",
  "zw3rk-retained" => "zw3rk",
  "bitgongjakso-moved" => "bitgongjakso",
  "generated/shared-contract" => "split-coordinator",
  "conditional" => "split-coordinator",
  "repository-global-replacement" => "split-coordinator",
  "excluded" => "split-coordinator",
);
my %forbidden_kalxas_segment = map { $_ => 1 } qw(
  build
  dist
  .gradle
  .terraform
  node_modules
  keys
  wallets
  raw
  captures
  snapshots
);

sub fail {
  print STDERR "✗ $_[0]\n";
  exit 1;
}

sub git_bytes {
  my ($description, @arguments) = @_;
  open my $fh, "-|", "git", "-C", $root, @arguments
    or fail("$description: $!");
  binmode $fh, ":raw";
  my $bytes;
  {
    local $/;
    $bytes = <$fh>;
  }
  close $fh or fail($description);
  return defined($bytes) ? $bytes : "";
}

my $head = git_bytes(
  "repository has no readable HEAD commit: $root",
  "rev-parse", "--verify", "HEAD^{commit}");
$head =~ s/\n\z//;
fail("git rev-parse returned an invalid HEAD commit for $root")
  unless $head =~ /\A[0-9a-fA-F]{40,64}\z/;

open my $raw_manifest_fh, "<:raw", $manifest
  or fail("cannot read $manifest: $!");
my $manifest_bytes;
{
  local $/;
  $manifest_bytes = <$raw_manifest_fh>;
}
close $raw_manifest_fh or fail("cannot close $manifest: $!");
$manifest_bytes = "" unless defined $manifest_bytes;

if ($require_final) {
  my $committed_manifest = git_bytes(
    "cannot read committed Kalxas extraction manifest at $head",
    "cat-file", "blob", "$head:config/architecture/kalxas-extraction.paths");
  fail("worktree manifest differs from committed manifest at HEAD $head")
    unless $manifest_bytes eq $committed_manifest;
}

sub decode_path {
  my ($encoded, $line_number, $field_name) = @_;
  fail("$manifest:$line_number: empty $field_name") if $encoded eq "";
  fail("$manifest:$line_number: NUL byte in $field_name")
    if index($encoded, "\0") >= 0;

  my $invalid = $encoded;
  $invalid =~ s/%(?:25|09|0A|0D)//g;
  fail("$manifest:$line_number: invalid or non-canonical percent escape in $field_name")
    if index($invalid, "%") >= 0;

  $encoded =~ s/%(25|09|0A|0D)/chr(hex($1))/ge;
  fail("$manifest:$line_number: absolute $field_name is forbidden")
    if substr($encoded, 0, 1) eq "/";
  fail("$manifest:$line_number: trailing slash in $field_name")
    if substr($encoded, -1, 1) eq "/";
  fail("$manifest:$line_number: empty path component in $field_name")
    if index($encoded, "//") >= 0;
  for my $component (split(m{/}, $encoded, -1)) {
    fail("$manifest:$line_number: non-canonical component in $field_name")
      if $component eq "." || $component eq "..";
    fail("$manifest:$line_number: forbidden .git component in destination")
      if $field_name eq "destination" && lc($component) eq ".git";
  }
  return $encoded;
}

sub encode_path {
  my ($path) = @_;
  $path =~ s/%/%25/g;
  $path =~ s/([\x00-\x1F\x7F])/sprintf("%%%02X", ord($1))/ge;
  return $path;
}

sub forbidden_kalxas_path {
  my ($path) = @_;
  my @component = split(m{/}, $path, -1);
  for my $component (@component) {
    my $lower = lc($component);
    return "generated/state path segment '$component'"
      if $forbidden_kalxas_segment{$lower};
  }

  my $basename = lc($component[-1]);
  return "Terraform state basename '$component[-1]'"
    if $basename =~ /\Aterraform[.]tfstate(?:[.].*)?\z/;
  return "environment basename '$component[-1]'"
    if $basename =~ /\A[.]env(?:[.].*)?\z/;
  return "credential/secret basename '$component[-1]'"
    if $basename =~ /\A(?:credentials?|secrets?|passwords?)\z/
      || $basename =~
        /\A(?:credentials?|secrets?|passwords?)[.](?:json|ya?ml|toml|properties|txt|enc)\z/
      || $basename =~ /[.](?:pem|key|p12|pfx|jks|keystore|skey|mnemonic)\z/
      || $basename =~ /\Aid_(?:rsa|dsa|ecdsa|ed25519)(?:[.].*)?\z/;
  return;
}

sub row_matches {
  my ($row, $path) = @_;
  return $path eq $row->{source} if $row->{match} eq "literal";
  return 1 if $path eq $row->{source};
  return index($path, $row->{source} . "/") == 0;
}

sub resolved_destination {
  my ($row, $path) = @_;
  return "-" if $row->{destination} eq "-";
  return $row->{destination} if $row->{match} eq "literal";
  my $suffix = substr($path, length($row->{source}));
  return $row->{destination} . $suffix;
}

open my $manifest_fh, "<", \$manifest_bytes
  or fail("cannot parse $manifest: $!");
my $actual_header = <$manifest_fh>;
fail("empty Kalxas extraction manifest: $manifest") unless defined $actual_header;
$actual_header =~ s/\n\z//;
fail("malformed header in $manifest") unless $actual_header eq $header;

my @rows;
my %row_seen;
my $previous_line;
my $line_number = 1;
while (my $line = <$manifest_fh>) {
  ++$line_number;
  $line =~ s/\n\z//;
  fail("$manifest:$line_number: CR bytes are forbidden in TSV records")
    if index($line, "\r") >= 0;
  fail("$manifest:$line_number: blank records are forbidden") if $line eq "";
  my @field = split(/\t/, $line, -1);
  fail("$manifest:$line_number: expected 9 TSV fields, found " . scalar(@field))
    unless @field == 9;
  for my $index (0 .. $#field) {
    fail("$manifest:$line_number: empty TSV field " . ($index + 1))
      if $field[$index] eq "";
  }
  fail("$manifest:$line_number: records are not in deterministic byte order")
    if defined($previous_line) && $line lt $previous_line;
  $previous_line = $line;
  fail("$manifest:$line_number: duplicate record")
    if $row_seen{$line}++;

  my ($record, $disposition, $match, $source_encoded, $destination_encoded,
      $authority, $resolver, $predicate, $deadline) = @field;
  fail("$manifest:$line_number: invalid record '$record'")
    unless $valid_record{$record};
  fail("$manifest:$line_number: invalid disposition '$disposition'")
    unless $valid_disposition{$disposition};
  fail("$manifest:$line_number: invalid match '$match'")
    unless $valid_match{$match};
  fail("$manifest:$line_number: invalid authority '$authority'")
    unless $authority =~ /\A[a-z][a-z0-9+.-]*\z/;

  my $source = decode_path($source_encoded, $line_number, "source");
  my $destination = $destination_encoded eq "-"
    ? "-"
    : decode_path($destination_encoded, $line_number, "destination");

  if (($source eq "scripts" || index($source, "scripts/") == 0
      || $source eq "lode" || index($source, "lode/") == 0)
      && $match ne "literal") {
    fail("$manifest:$line_number: scripts/lode records must use literal matching");
  }

  if ($record eq "classify") {
    my $expected_authority = $classify_authority{$disposition};
    fail("$manifest:$line_number: authority '$authority' does not match disposition '$disposition'"
        . " (expected '$expected_authority')")
      unless $authority eq $expected_authority;
    if ($disposition eq "kalxas-moved") {
      fail("$manifest:$line_number: Kalxas-moved record requires a destination")
        if $destination eq "-";
    } else {
      fail("$manifest:$line_number: only Kalxas-moved records may name a destination")
        if $destination ne "-";
    }
    if ($disposition eq "conditional") {
      fail("$manifest:$line_number: conditional record lacks resolver/predicate/deadline")
        if $resolver eq "-" || $predicate eq "-" || $deadline eq "-";
    } else {
      fail("$manifest:$line_number: non-conditional record has conditional metadata")
        if $resolver ne "-" || $predicate ne "-" || $deadline ne "-";
    }
  } else {
    fail("$manifest:$line_number: require/deny metadata must be '-'")
      if $destination ne "-" || $resolver ne "-" || $predicate ne "-" || $deadline ne "-";
  }

  push @rows, {
    record => $record,
    disposition => $disposition,
    match => $match,
    source => $source,
    source_encoded => $source_encoded,
    destination => $destination,
    authority => $authority,
    resolver => $resolver,
    predicate => $predicate,
    deadline => $deadline,
    line => $line_number,
    matches => 0,
  };
}
close $manifest_fh or fail("cannot close $manifest: $!");

my @classify = grep { $_->{record} eq "classify" } @rows;
my @rules = grep { $_->{record} ne "classify" } @rows;
fail("$manifest: no classify records") unless @classify;

my %literal;
my @tree;
for my $row (@classify) {
  if ($row->{match} eq "literal") {
    push @{$literal{$row->{source}}}, $row;
  } else {
    push @tree, $row;
  }
}

open my $tree_fh, "-|", "git", "-C", $root, "ls-tree", "-rz", "--name-only", $head
  or fail("cannot run git ls-tree in $root: $!");
binmode $tree_fh, ":raw";
my @paths;
my %tracked_seen;
{
  local $/ = "\0";
  while (my $path = <$tree_fh>) {
    chop $path;
    fail("git ls-tree returned a duplicate path: " . encode_path($path))
      if $tracked_seen{$path}++;
    push @paths, $path;
  }
}
close $tree_fh or fail("git ls-tree failed in $root");
@paths = sort { $a cmp $b } @paths;
fail("HEAD has no tracked paths in $root") unless @paths;

my %classification;
my %counts;
for my $path (@paths) {
  my @matches = @{$literal{$path} // []};
  push @matches, grep { row_matches($_, $path) } @tree;
  if (!@matches) {
    fail("unclassified tracked path: " . encode_path($path));
  }
  if (@matches > 1) {
    my $detail = join(", ", map {
      "$_->{disposition} at line $_->{line}"
    } @matches);
    fail("overlapping classifications for " . encode_path($path) . ": $detail");
  }
  my $row = $matches[0];
  if ($row->{disposition} eq "kalxas-moved") {
    my $reason = forbidden_kalxas_path($path);
    fail("forbidden Kalxas-moved path: " . encode_path($path) . " ($reason)")
      if defined $reason;
  }
  ++$row->{matches};
  $classification{$path} = $row;
  ++$counts{$row->{disposition}};
}

for my $row (@classify) {
  fail("$manifest:$row->{line}: classification matches no tracked path: $row->{source_encoded}")
    unless $row->{matches};
}

for my $rule (@rules) {
  my @matches = grep { row_matches($rule, $_) } @paths;
  if ($rule->{record} eq "require") {
    fail("$manifest:$rule->{line}: required path is absent: $rule->{source_encoded}")
      unless @matches;
    for my $path (@matches) {
      my $actual = $classification{$path}->{disposition};
      fail("required disposition $rule->{disposition} but found $actual for "
          . encode_path($path))
        unless $actual eq $rule->{disposition};
    }
  } else {
    for my $path (@matches) {
      my $actual = $classification{$path}->{disposition};
      fail("denied disposition $rule->{disposition} for " . encode_path($path))
        if $actual eq $rule->{disposition};
    }
  }
}

my $resolved_bytes = "";
my $kalxas_bytes = "";
my @conditional_paths;
my %kalxas_destination_source;
my %kalxas_casefold_destination;
for my $path (@paths) {
  my $row = $classification{$path};
  my $destination = resolved_destination($row, $path);
  $resolved_bytes .= join("\t",
    $row->{disposition},
    encode_path($path),
    encode_path($destination),
    $row->{authority},
    $row->{resolver},
    $row->{predicate},
    $row->{deadline},
  ) . "\n";
  if ($row->{disposition} eq "kalxas-moved") {
    for my $component (split(m{/}, $destination, -1)) {
      fail("forbidden .git component in resolved destination for " . encode_path($path))
        if lc($component) eq ".git";
    }
    my $destination_reason = forbidden_kalxas_path($destination);
    fail("forbidden resolved Kalxas destination " . encode_path($destination)
        . " for " . encode_path($path) . " ($destination_reason)")
      if defined $destination_reason;
    if (exists $kalxas_destination_source{$destination}) {
      fail("duplicate resolved Kalxas destination " . encode_path($destination)
          . " for " . encode_path($kalxas_destination_source{$destination})
          . " and " . encode_path($path));
    }
    my $casefold_destination = lc($destination);
    if (exists $kalxas_casefold_destination{$casefold_destination}) {
      my ($previous_destination, $previous_source) =
        @{$kalxas_casefold_destination{$casefold_destination}};
      fail("case-fold-equivalent resolved Kalxas destinations "
          . encode_path($previous_destination) . " and " . encode_path($destination)
          . " for " . encode_path($previous_source) . " and " . encode_path($path));
    }
    $kalxas_destination_source{$destination} = $path;
    $kalxas_casefold_destination{$casefold_destination} = [$destination, $path];
    $kalxas_bytes .= encode_path($path) . "\t" . encode_path($destination) . "\n";
  } elsif ($row->{disposition} eq "conditional") {
    push @conditional_paths, encode_path($path);
  }
}

print "BASE\t$head\n";
print "MANIFEST\tsha256=" . sha256_hex($manifest_bytes)
  . "\trows=" . scalar(@rows) . "\n";
for my $disposition (sort keys %valid_disposition) {
  print "DISPOSITION\t$disposition\tcount=" . ($counts{$disposition} // 0) . "\n";
}
print "RESOLVED\tsha256=" . sha256_hex($resolved_bytes)
  . "\ttracked=" . scalar(@paths)
  . "\tconditionals=" . scalar(@conditional_paths) . "\n";
print "KALXAS\tsha256=" . sha256_hex($kalxas_bytes)
  . "\tpaths=" . ($counts{"kalxas-moved"} // 0) . "\n";

if ($require_final && @conditional_paths) {
  my $shown = @conditional_paths < 20 ? scalar(@conditional_paths) : 20;
  for my $index (0 .. $shown - 1) {
    print STDERR "✗ unresolved conditional path: $conditional_paths[$index]\n";
  }
  if (@conditional_paths > $shown) {
    print STDERR "✗ ... and " . (@conditional_paths - $shown)
      . " more unresolved conditional paths\n";
  }
  fail("--require-final rejects " . scalar(@conditional_paths)
    . " unresolved conditional paths");
}

print "PASS\tKalxas extraction manifest is deterministic and complete"
  . ($require_final ? " (final)" : " (provisional)") . "\n";
PERL
