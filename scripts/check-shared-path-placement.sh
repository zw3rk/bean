#!/usr/bin/env bash
# CUT-05A — validate the explicit destination of every generated/shared-contract source path.
#
# This catalog is only a source-path placement contract. It is deliberately distinct from the
# PKG-06B repository-boundary contract catalog, whose schema inventories runtime/API/wire contracts.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-shared-path-placement.sh [--require-cut-ready] \
  [--coordinate-transition-record FILE | --coordinate-terminal-closure FILE] \
  [--coordinate-zw3rk-owner-manifest FILE \
   --coordinate-bitgongjakso-owner-manifest FILE \
   --coordinate-kalxas-owner-manifest FILE \
   --coordinate-acceptance-manifest FILE] \
  [REPOSITORY]

Validate that every tracked path classified generated/shared-contract has exactly one explicit
owner-root, coordinator-only, or retire-before-cut placement.

--require-cut-ready also pins the manifest and catalog to HEAD and rejects authority-blocked rows.
It does not prove that destination repositories have been materialized or grant D-01B authority.
A coordinate placement marked READY is accepted only with an exact reviewed candidate transition
record or exact external terminal closure and the three owner plus acceptance manifests it binds.
EOF
}

REQUIRE_CUT_READY=0
ROOT_ARG=
COORDINATE_TRANSITION_RECORD=
COORDINATE_TERMINAL_CLOSURE=
COORDINATE_ZW3RK_OWNER_MANIFEST=
COORDINATE_BITGONG_OWNER_MANIFEST=
COORDINATE_KALXAS_OWNER_MANIFEST=
COORDINATE_ACCEPTANCE_MANIFEST=
while (($#)); do
  case "$1" in
    --require-cut-ready)
      REQUIRE_CUT_READY=1
      ;;
    --coordinate-transition-record)
      shift
      COORDINATE_TRANSITION_RECORD=${1-}
      ;;
    --coordinate-terminal-closure)
      shift
      COORDINATE_TERMINAL_CLOSURE=${1-}
      ;;
    --coordinate-zw3rk-owner-manifest)
      shift
      COORDINATE_ZW3RK_OWNER_MANIFEST=${1-}
      ;;
    --coordinate-bitgongjakso-owner-manifest)
      shift
      COORDINATE_BITGONG_OWNER_MANIFEST=${1-}
      ;;
    --coordinate-kalxas-owner-manifest)
      shift
      COORDINATE_KALXAS_OWNER_MANIFEST=${1-}
      ;;
    --coordinate-acceptance-manifest)
      shift
      COORDINATE_ACCEPTANCE_MANIFEST=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      printf 'shared-path placement: unknown option: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
    *)
      if [[ -n "$ROOT_ARG" ]]; then
        printf 'shared-path placement: only one repository argument is allowed\n' >&2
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

coordinate_status=$(
  awk -F '\t' \
    '$1 == "config/architecture/owner-root-coordinate-conversion.tsv" {
      count += 1
      status = $8
    }
    END {
      if (count == 1) {
        print status
      }
    }' "$ROOT/config/architecture/shared-path-placement.tsv"
)
if [[ "$REQUIRE_CUT_READY" == 1 && "$coordinate_status" == READY ]]; then
  [[ -z "$COORDINATE_TRANSITION_RECORD" \
    || -z "$COORDINATE_TERMINAL_CLOSURE" ]] \
    || {
      printf '%s\n' \
        "shared-path placement: coordinate transition record and terminal closure are mutually exclusive" \
        >&2
      exit 1
    }
  if [[ -z "$COORDINATE_TRANSITION_RECORD" \
    && -z "$COORDINATE_TERMINAL_CLOSURE" ]]; then
    printf '%s\n' \
      "shared-path placement: READY coordinate placement requires an exact transition record or terminal closure" \
      >&2
    exit 1
  fi
  coordinate_evidence_count=0
  for coordinate_evidence in \
    "$COORDINATE_ZW3RK_OWNER_MANIFEST" \
    "$COORDINATE_BITGONG_OWNER_MANIFEST" \
    "$COORDINATE_KALXAS_OWNER_MANIFEST" \
    "$COORDINATE_ACCEPTANCE_MANIFEST"; do
    [[ -z "$coordinate_evidence" ]] \
      || coordinate_evidence_count=$((coordinate_evidence_count + 1))
  done
  [[ "$coordinate_evidence_count" -eq 4 ]] \
    || {
      printf '%s\n' \
        "shared-path placement: READY coordinate placement requires all three owner manifests and the acceptance manifest" \
        >&2
      exit 1
    }
  coordinate_checker="$ROOT/scripts/check-owner-coordinate-conversion.sh"
  [[ -x "$coordinate_checker" && -f "$coordinate_checker" \
    && ! -L "$coordinate_checker" ]] \
    || {
      printf '%s\n' \
        "shared-path placement: committed owner coordinate checker is absent or non-executable" \
        >&2
      exit 1
    }
  coordinate_record_option=--transition-record
  coordinate_record=$COORDINATE_TRANSITION_RECORD
  if [[ -n "$COORDINATE_TERMINAL_CLOSURE" ]]; then
    coordinate_record_option=--terminal-closure
    coordinate_record=$COORDINATE_TERMINAL_CLOSURE
  fi
  "$coordinate_checker" \
    "$coordinate_record_option" "$coordinate_record" \
    --zw3rk-owner-manifest "$COORDINATE_ZW3RK_OWNER_MANIFEST" \
    --bitgongjakso-owner-manifest "$COORDINATE_BITGONG_OWNER_MANIFEST" \
    --kalxas-owner-manifest "$COORDINATE_KALXAS_OWNER_MANIFEST" \
    --acceptance-manifest "$COORDINATE_ACCEPTANCE_MANIFEST" \
    "$ROOT" >/dev/null
fi

exec perl - "$ROOT" "$REQUIRE_CUT_READY" <<'PERL'
use strict;
use warnings;
use bytes;

use Digest::SHA qw(sha256_hex);

$| = 1;

my ($root, $require_cut_ready) = @ARGV;
my $manifest_path = "config/architecture/kalxas-extraction.paths";
my $catalog_path = "config/architecture/shared-path-placement.tsv";
my $canonical_contract_path =
  "config/architecture/repository-boundary-contracts.tsv";
my $manifest_header =
  "record\tdisposition\tmatch\tsource\tdestination\tauthority"
  . "\tresolver\tpredicate\tdeadline";
my $catalog_header =
  "source\tdisposition\tdestination_roots\tdestination\tgenerator"
  . "\tauthority\tgate\tstatus";
my %valid_disposition = map { $_ => 1 } qw(
  owner-root-copy
  owner-root-template
  owner-root-generated
  split-coordinator-only
  retire-before-cut
);
my %valid_authority = map { $_ => 1 } qw(
  zw3rk
  bitgongjakso
  kalxas
  all-owners
  split-coordinator
);
my %valid_status = map { $_ => 1 } qw(READY BLOCKED);
my %valid_roots = map { $_ => 1 } (
  "-",
  "zw3rk",
  "bitgongjakso",
  "kalxas",
  "bitgongjakso,zw3rk",
  "bitgongjakso,kalxas",
  "zw3rk,kalxas",
  "bitgongjakso,zw3rk,kalxas",
);
my %new_cut05a_path = map { $_ => 1 } (
  $catalog_path,
  "scripts/check-shared-path-placement.sh",
  "scripts/test/shared-path-placement-test.sh",
);

sub fail {
  print STDERR "shared-path placement: $_[0]\n";
  exit 1;
}

sub read_file {
  my ($path) = @_;
  open my $fh, "<:raw", "$root/$path"
    or fail("cannot read $path: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $path: $!");
  return defined($bytes) ? $bytes : "";
}

sub git_capture {
  my ($description, @arguments) = @_;
  open my $fh, "-|", "git", "-C", $root, @arguments
    or fail("$description: $!");
  binmode $fh, ":raw";
  local $/;
  my $bytes = <$fh>;
  close $fh or fail($description);
  return defined($bytes) ? $bytes : "";
}

sub encode_path {
  my ($path) = @_;
  $path =~ s/%/%25/g;
  $path =~ s/([\x00-\x1F\x7F])/sprintf("%%%02X", ord($1))/ge;
  return $path;
}

sub decode_path {
  my ($encoded, $description) = @_;
  fail("empty $description") if $encoded eq "";
  fail("NUL byte in $description") if index($encoded, "\0") >= 0;
  my $invalid = $encoded;
  $invalid =~ s/%(?:25|09|0A|0D)//g;
  fail("invalid or non-canonical percent escape in $description")
    if index($invalid, "%") >= 0;
  $encoded =~ s/%(25|09|0A|0D)/chr(hex($1))/ge;
  fail("absolute $description is forbidden: " . encode_path($encoded))
    if substr($encoded, 0, 1) eq "/";
  fail("trailing slash in $description: " . encode_path($encoded))
    if substr($encoded, -1, 1) eq "/";
  fail("empty path component in $description: " . encode_path($encoded))
    if index($encoded, "//") >= 0;
  for my $component (split(m{/}, $encoded, -1)) {
    fail("non-canonical component in $description: " . encode_path($encoded))
      if $component eq "." || $component eq "..";
    fail("forbidden .git component in $description: " . encode_path($encoded))
      if lc($component) eq ".git";
  }
  return $encoded;
}

my $canonical = "$root/$canonical_contract_path";
if (-f $canonical) {
  open my $fh, "<:raw", $canonical
    or fail("cannot read $canonical_contract_path: $!");
  my $header = <$fh> // "";
  close $fh or fail("cannot close $canonical_contract_path: $!");
  $header =~ s/\n\z//;
  fail("$canonical_contract_path cannot use the shared-path placement schema")
    if $header eq $catalog_header;
}

my $tracked_bytes = git_capture(
  "cannot enumerate tracked repository paths", "ls-files", "-z");
my @tracked = sort { $a cmp $b } grep { $_ ne "" } split(/\0/, $tracked_bytes, -1);
my %tracked = map { $_ => 1 } @tracked;
fail("repository has no tracked paths") unless @tracked;

my $manifest_bytes = read_file($manifest_path);
fail("$manifest_path contains CR or NUL bytes")
  if index($manifest_bytes, "\r") >= 0 || index($manifest_bytes, "\0") >= 0;
my @manifest_line = split(/\n/, $manifest_bytes, -1);
fail("$manifest_path lacks one final newline") unless pop(@manifest_line) eq "";
my $actual_manifest_header = shift @manifest_line;
fail("$manifest_path has malformed header")
  unless defined($actual_manifest_header)
    && $actual_manifest_header eq $manifest_header;

my @shared_rule;
my $manifest_line_number = 1;
for my $line (@manifest_line) {
  ++$manifest_line_number;
  fail("$manifest_path:$manifest_line_number contains a blank row")
    if $line eq "";
  my @field = split(/\t/, $line, -1);
  fail("$manifest_path:$manifest_line_number expected 9 fields")
    unless @field == 9;
  next unless $field[0] eq "classify"
    && $field[1] eq "generated/shared-contract";
  fail("$manifest_path:$manifest_line_number has unsupported match '$field[2]'")
    unless $field[2] eq "literal" || $field[2] eq "tree";
  push @shared_rule, {
    match => $field[2],
    source => decode_path(
      $field[3], "$manifest_path:$manifest_line_number source"),
    line => $manifest_line_number,
  };
}
fail("$manifest_path has no generated/shared-contract classifications")
  unless @shared_rule;

sub rule_matches {
  my ($rule, $path) = @_;
  return $path eq $rule->{source} if $rule->{match} eq "literal";
  return $path eq $rule->{source}
    || index($path, $rule->{source} . "/") == 0;
}

my @shared;
for my $path (@tracked) {
  my @match = grep { rule_matches($_, $path) } @shared_rule;
  fail("overlapping generated/shared-contract classifications for "
      . encode_path($path)) if @match > 1;
  push @shared, $path if @match == 1;
}
for my $rule (@shared_rule) {
  my @match = grep { rule_matches($rule, $_) } @tracked;
  fail("$manifest_path:$rule->{line}: generated/shared-contract rule matches no "
      . "tracked path: " . encode_path($rule->{source}))
    unless @match;
}

my $catalog_bytes = read_file($catalog_path);
fail("$catalog_path contains CR or NUL bytes")
  if index($catalog_bytes, "\r") >= 0 || index($catalog_bytes, "\0") >= 0;
my @catalog_line = split(/\n/, $catalog_bytes, -1);
fail("$catalog_path lacks one final newline") unless pop(@catalog_line) eq "";
my $actual_catalog_header = shift @catalog_line;
fail("$catalog_path has malformed header")
  unless defined($actual_catalog_header)
    && $actual_catalog_header eq $catalog_header;

my %placement;
my %owner_destination;
my $previous;
my $catalog_line_number = 1;
my @blocked;
my %count;
for my $line (@catalog_line) {
  ++$catalog_line_number;
  fail("$catalog_path:$catalog_line_number contains a blank row") if $line eq "";
  fail("$catalog_path:$catalog_line_number literal C0 or DEL byte is forbidden")
    if $line =~ /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/;
  my @field = split(/\t/, $line, -1);
  fail("$catalog_path:$catalog_line_number expected 8 fields")
    unless @field == 8;
  for my $index (0 .. $#field) {
    fail("$catalog_path:$catalog_line_number contains empty field " . ($index + 1))
      if $field[$index] eq "";
  }
  fail("$catalog_path:$catalog_line_number records are not in deterministic byte order")
    if defined($previous) && $line lt $previous;
  $previous = $line;

  my ($source_encoded, $disposition, $roots, $destination_encoded,
      $generator, $authority, $gate, $status) = @field;
  my $source = decode_path(
    $source_encoded, "$catalog_path:$catalog_line_number source");
  fail("$catalog_path:$catalog_line_number duplicate source: "
      . encode_path($source)) if exists $placement{$source};
  fail("$catalog_path:$catalog_line_number invalid disposition '$disposition'")
    unless $valid_disposition{$disposition};
  fail("$catalog_path:$catalog_line_number invalid destination roots '$roots'")
    unless $valid_roots{$roots};
  fail("$catalog_path:$catalog_line_number invalid authority '$authority'")
    unless $valid_authority{$authority};
  fail("$catalog_path:$catalog_line_number invalid status '$status'")
    unless $valid_status{$status};
  my $destination = $destination_encoded eq "-"
    ? "-"
    : decode_path(
        $destination_encoded,
        "$catalog_path:$catalog_line_number destination");

  if ($disposition eq "split-coordinator-only"
      || $disposition eq "retire-before-cut") {
    fail("$catalog_path:$catalog_line_number $disposition requires roots '-'")
      unless $roots eq "-";
    fail("$catalog_path:$catalog_line_number $disposition requires destination '-'")
      unless $destination eq "-";
    fail("$catalog_path:$catalog_line_number $disposition requires generator '-'")
      unless $generator eq "-";
    fail("$catalog_path:$catalog_line_number $disposition requires "
        . "split-coordinator authority")
      unless $authority eq "split-coordinator";
  } else {
    fail("$catalog_path:$catalog_line_number $disposition requires owner roots")
      if $roots eq "-";
    fail("$catalog_path:$catalog_line_number $disposition requires a destination")
      if $destination eq "-";
    if ($authority eq "zw3rk"
        || $authority eq "bitgongjakso"
        || $authority eq "kalxas") {
      fail("$catalog_path:$catalog_line_number authority $authority is incompatible "
          . "with destination roots $roots")
        unless $roots eq $authority;
    } elsif ($authority eq "all-owners") {
      fail("$catalog_path:$catalog_line_number all-owners authority requires all "
          . "three destination roots")
        unless $roots eq "bitgongjakso,zw3rk,kalxas";
    } elsif ($authority eq "split-coordinator") {
      fail("$catalog_path:$catalog_line_number split-coordinator owner-root placement "
          . "requires all three destination roots")
        unless $roots eq "bitgongjakso,zw3rk,kalxas";
    }
    for my $root_name (split(/,/, $roots, -1)) {
      my $key = "$root_name\0$destination";
      if (exists $owner_destination{$key}) {
        fail("$catalog_path:$catalog_line_number duplicate owner-root destination "
            . "$root_name:" . encode_path($destination)
            . " for " . encode_path($owner_destination{$key})
            . " and " . encode_path($source));
      }
      $owner_destination{$key} = $source;
    }
  }
  if ($disposition eq "owner-root-copy") {
    fail("$catalog_path:$catalog_line_number owner-root-copy generator must be '-'")
      unless $generator eq "-";
  } elsif ($disposition eq "owner-root-template"
      || $disposition eq "owner-root-generated") {
    fail("$catalog_path:$catalog_line_number $disposition requires a generator")
      if $generator eq "-";
  }
  if ($status eq "BLOCKED") {
    fail("$catalog_path:$catalog_line_number BLOCKED row requires a gate")
      if $gate eq "-";
    push @blocked, [$source, $gate];
  }

  $placement{$source} = {
    disposition => $disposition,
    roots => $roots,
    destination => $destination,
    generator => $generator,
    authority => $authority,
    gate => $gate,
    status => $status,
  };
  ++$count{$disposition};
}
fail("$catalog_path has no placement rows") unless keys %placement;

my %shared = map { $_ => 1 } @shared;
for my $path (@shared) {
  fail("missing placement row for " . encode_path($path))
    unless exists $placement{$path};
}
for my $path (sort keys %placement) {
  fail("placement row is not a generated/shared-contract path: "
      . encode_path($path))
    unless $shared{$path};
}

sub require_exact {
  my ($path, $field, $expected, $message) = @_;
  fail("required placement path is absent: " . encode_path($path))
    unless exists $placement{$path};
  my $actual = $placement{$path}->{$field};
  fail($message) unless $actual eq $expected;
}

require_exact(
  "LICENSE", "disposition", "owner-root-copy",
  "LICENSE must be copied byte-exactly to all three owner roots");
require_exact(
  "LICENSE", "roots", "bitgongjakso,zw3rk,kalxas",
  "LICENSE must be copied byte-exactly to all three owner roots");
require_exact(
  "LICENSE", "destination", "LICENSE",
  "LICENSE must be copied byte-exactly to all three owner roots");
require_exact(
  "config/license-header.txt", "disposition", "owner-root-copy",
  "config/license-header.txt must be copied byte-exactly to all three owner roots");
require_exact(
  "config/license-header.txt", "roots", "bitgongjakso,zw3rk,kalxas",
  "config/license-header.txt must be copied byte-exactly to all three owner roots");
require_exact(
  "config/license-header.txt", "destination", "config/license-header.txt",
  "config/license-header.txt must be copied byte-exactly to all three owner roots");
require_exact(
  "NOTICE", "disposition", "split-coordinator-only",
  "the source NOTICE is a coordinator input; each owner root is served by its own template");
for my $owner (qw(bitgongjakso zw3rk kalxas)) {
  my $template_notice = "config/architecture/$owner-root-template/NOTICE";
  for my $field_value (
    ["disposition", "owner-root-template"],
    ["roots", $owner],
    ["destination", "NOTICE"],
    ["generator", "$owner-root-template"],
    ["authority", $owner],
    ["gate", "before-$owner-materialization"],
    ["status", "READY"],
  ) {
    require_exact(
      $template_notice, $field_value->[0], $field_value->[1],
      "$owner NOTICE must be delivered by its own owner root template");
  }
}
for my $field_value (
  ["disposition", "split-coordinator-only"],
  ["roots", "-"],
  ["destination", "-"],
  ["generator", "-"],
  ["authority", "split-coordinator"],
  ["gate", "durable-coordinator-archive-path"],
  ["status", "BLOCKED"],
) {
  require_exact(
    $catalog_path, $field_value->[0], $field_value->[1],
    "$catalog_path must remain BLOCKED on durable-coordinator-archive-path");
}

my @stale_kalxas_chain = qw(
  node-app/src/test/resources/contracts/kalxas-chain/contract.properties
  node-app/src/test/resources/contracts/kalxas-chain/empty.json
  node-app/src/test/resources/contracts/kalxas-chain/forked.json
  node-app/src/test/resources/contracts/kalxas-chain/linear.json
);
for my $path (@stale_kalxas_chain) {
  for my $field_value (
    ["disposition", "retire-before-cut"],
    ["roots", "-"],
    ["destination", "-"],
    ["gate", "before-local-materialization"],
    ["status", "READY"],
  ) {
    require_exact(
      $path, $field_value->[0], $field_value->[1],
      "$path must be retired before local materialization");
  }
}

if ($require_cut_ready) {
  my $head = git_capture(
    "repository has no readable HEAD", "rev-parse", "--verify", "HEAD^{commit}");
  $head =~ s/\n\z//;
  for my $path ($manifest_path, $catalog_path) {
    my $committed = git_capture(
      "cannot read committed $path at HEAD",
      "cat-file", "blob", "$head:$path");
    my $worktree = read_file($path);
    fail("worktree $path differs from committed HEAD $head")
      unless $committed eq $worktree;
  }
}

my @base_shared = grep { !$new_cut05a_path{$_} } @shared;
my $base_bytes = join("", map { encode_path($_) . "\n" } @base_shared);
my $shared_bytes = join("", map { encode_path($_) . "\n" } @shared);
print "BASE_SHARED_SET\tpaths=" . scalar(@base_shared)
  . "\tsha256=" . sha256_hex($base_bytes) . "\n";
print "SHARED_SET\tpaths=" . scalar(@shared)
  . "\tsha256=" . sha256_hex($shared_bytes) . "\n";
print "PLACEMENT_CATALOG\tsha256=" . sha256_hex($catalog_bytes)
  . "\trows=" . scalar(keys %placement) . "\n";
for my $disposition (sort keys %valid_disposition) {
  print "DISPOSITION\t$disposition\tcount="
    . ($count{$disposition} // 0) . "\n";
}
for my $blocked (sort { $a->[0] cmp $b->[0] } @blocked) {
  print "BLOCKED\t" . encode_path($blocked->[0]) . "\t$blocked->[1]\n";
}

if ($require_cut_ready && @blocked) {
  fail("--require-cut-ready rejects " . scalar(@blocked)
      . " blocked or planned placements");
}

print "PASS\tShared-path placement is explicit and complete"
  . " (not the PKG-06B interface catalog; no D-01B authority)\n";
PERL
