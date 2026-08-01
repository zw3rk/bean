#!/usr/bin/env bash
# ADR-0040 / PKG-06C — validate the provisional three-owner source partition.
#
# This checker intentionally does not copy, filter, publish, deploy, or grant cut authority. Paths
# use the same byte-safe encoding as the PKG-06 Kalxas manifest: %, TAB, LF, and CR are encoded as
# %25, %09, %0A, and %0D. Diagnostics encode every control byte.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-three-owner-extraction-manifests.sh [--require-final] [REPOSITORY]

Validate the universal Kalxas classifier, the explicit Bitgongjakso extraction view, the
independently explicit zw3rk-retained view, and the provisional Bitgongjakso root template.

--require-final pins all inputs to one committed HEAD and rejects every unresolved conditional.
Even a successful final-mode check is NOT D-01B and grants no source-cut authority.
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

exec perl - "$ROOT" "$REQUIRE_FINAL" <<'PERL'
use strict;
use warnings;
use bytes;
use Digest::SHA qw(sha256_hex);
use File::Find ();

$| = 1;

my ($root, $require_final) = @ARGV;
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
my %classify_authority = (
  "kalxas-moved" => "kalxas",
  "zw3rk-retained" => "zw3rk",
  "bitgongjakso-moved" => "bitgongjakso",
  "generated/shared-contract" => "split-coordinator",
  "conditional" => "split-coordinator",
  "repository-global-replacement" => "split-coordinator",
  "excluded" => "split-coordinator",
);
my %view_disposition = (
  bitgongjakso => "bitgongjakso-moved",
  zw3rk => "zw3rk-retained",
);
my %mixed_root = map { $_ => 1 } qw(node-app scripts lode cloud);
my %forbidden_segment = map { $_ => 1 } qw(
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
my @root_template_paths = (
  ".github/workflows/ci.yml",
  ".gitignore",
  ".gitleaks-history.sha256",
  ".gitleaksignore",
  ".gitleaksignore.sha256",
  "AGENTS.md",
  "CLAUDE.md",
  "Makefile",
  "NOTICE",
  "README.md",
  "build.gradle.kts",
  "buildSrc/build.gradle.kts",
  "buildSrc/settings.gradle.kts",
  "buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts",
  "buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt",
  "flake.lock",
  "flake.nix",
  "gradle.properties",
  "gradle/zw3rk-cut-repository.settings.gradle.kts",
  "gradle/verification-metadata.xml",
  "settings.gradle.kts",
);
my $template_prefix = "config/architecture/bitgongjakso-root-template";
my %required_template_mode = map { $_ => "100644" } @root_template_paths;
my @sentinel_template_paths =
  qw(.github/workflows/ci.yml AGENTS.md CLAUDE.md Makefile README.md);
my @must_be_zw3rk = (
  "node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java",
  "node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java",
  "node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java",
  "node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionLedger.java",
  "node-app/src/main/java/com/zw3rk/bean/node/ForgeAdoptionTracker.java",
  "consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java",
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java",
  "storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java",
);
my @must_be_zw3rk_tree = (
  "node-app/src/main/java/com/zw3rk/bean/node/follow",
);
my @must_not_be_zw3rk_tree = (
  "bean-wallet",
  "tx-fuzzer",
  "cloud/relay-fly",
  "ops/darwin-2",
  "node-app/src/main/java/com/zw3rk/bean/node/forkoracle",
);
my @must_not_be_zw3rk = (
  "node-app/src/main/java/com/zw3rk/bean/node/relay/NetworkForkMain.java",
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

sub encode_path {
  my ($path) = @_;
  $path =~ s/%/%25/g;
  $path =~ s/([\x00-\x1F\x7F])/sprintf("%%%02X", ord($1))/ge;
  return $path;
}

sub decode_path {
  my ($encoded, $manifest, $line_number, $field_name) = @_;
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

sub forbidden_path {
  my ($path) = @_;
  my @component = split(m{/}, $path, -1);
  for my $component (@component) {
    my $lower = lc($component);
    next
      if $lower eq "build"
        && $path eq
          "buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt";
    return "generated/state path segment '$component'"
      if $forbidden_segment{$lower};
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
  return $row->{destination} if $row->{match} eq "literal";
  my $suffix = substr($path, length($row->{source}));
  return $row->{destination} . $suffix;
}

sub read_file {
  my ($path) = @_;
  open my $fh, "<:raw", "$root/$path" or fail("cannot read $path: $!");
  my $bytes;
  {
    local $/;
    $bytes = <$fh>;
  }
  close $fh or fail("cannot close $path: $!");
  return defined($bytes) ? $bytes : "";
}

sub parse_manifest {
  my ($relative_path, $kind) = @_;
  my $bytes = read_file($relative_path);
  if ($require_final) {
    my $committed = git_bytes(
      "cannot read committed manifest $relative_path at $head",
      "cat-file", "blob", "$head:$relative_path");
    fail("worktree manifest $relative_path differs from committed manifest at HEAD $head")
      unless $bytes eq $committed;
  }

  open my $fh, "<", \$bytes or fail("cannot parse $relative_path: $!");
  my $actual_header = <$fh>;
  fail("empty manifest: $relative_path") unless defined $actual_header;
  $actual_header =~ s/\n\z//;
  fail("malformed header in $relative_path") unless $actual_header eq $header;

  my @rows;
  my %seen;
  my $previous;
  my $line_number = 1;
  while (my $line = <$fh>) {
    ++$line_number;
    $line =~ s/\n\z//;
    fail("$relative_path:$line_number: CR bytes are forbidden in TSV records")
      if index($line, "\r") >= 0;
    fail("$relative_path:$line_number: blank records are forbidden") if $line eq "";
    my @field = split(/\t/, $line, -1);
    fail("$relative_path:$line_number: expected 9 TSV fields, found " . scalar(@field))
      unless @field == 9;
    for my $index (0 .. $#field) {
      fail("$relative_path:$line_number: empty TSV field " . ($index + 1))
        if $field[$index] eq "";
    }
    fail("$relative_path:$line_number: records are not in deterministic byte order")
      if defined($previous) && $line lt $previous;
    $previous = $line;
    fail("$relative_path:$line_number: duplicate record") if $seen{$line}++;

    my ($record, $disposition, $match, $source_encoded, $destination_encoded,
        $authority, $resolver, $predicate, $deadline) = @field;
    fail("$relative_path:$line_number: invalid record '$record'")
      unless $valid_record{$record};
    fail("$relative_path:$line_number: invalid disposition '$disposition'")
      unless $valid_disposition{$disposition};
    fail("$relative_path:$line_number: invalid match '$match'")
      unless $match eq "literal" || $match eq "tree";
    fail("$relative_path:$line_number: invalid authority '$authority'")
      unless $authority =~ /\A[a-z][a-z0-9+.-]*\z/;

    my $source = decode_path(
      $source_encoded, $relative_path, $line_number, "source");
    my $destination = $destination_encoded eq "-"
      ? "-"
      : decode_path(
          $destination_encoded, $relative_path, $line_number, "destination");

    if ($record eq "classify" && $match eq "tree" && $mixed_root{$source}) {
      fail("$relative_path:$line_number: broad mixed-root tree classification is forbidden: "
          . encode_path($source));
    }
    if ($record eq "classify"
        && ($source eq "scripts" || index($source, "scripts/") == 0
        || $source eq "lode" || index($source, "lode/") == 0)
        && $match ne "literal") {
      fail("$relative_path:$line_number: scripts/lode records must use literal matching");
    }

    if ($record eq "classify") {
      my $expected_authority = $classify_authority{$disposition};
      fail("$relative_path:$line_number: authority '$authority' does not match disposition "
          . "'$disposition' (expected '$expected_authority')")
        unless $authority eq $expected_authority;

      if ($kind eq "universal") {
        if ($disposition eq "kalxas-moved") {
          fail("$relative_path:$line_number: Kalxas-moved record requires a destination")
            if $destination eq "-";
        } else {
          fail("$relative_path:$line_number: only Kalxas-moved records may name a destination")
            if $destination ne "-";
        }
      } else {
        my $expected_disposition = $view_disposition{$kind};
        fail("$relative_path:$line_number: $kind view may classify only "
            . "'$expected_disposition'")
          unless $disposition eq $expected_disposition;
        fail("$relative_path:$line_number: $kind view classification requires a destination")
          if $destination eq "-";
      }

      if ($disposition eq "conditional") {
        fail("$relative_path:$line_number: conditional record lacks "
            . "resolver/producing-package, predicate, or deadline")
          if $resolver eq "-" || $predicate eq "-" || $deadline eq "-";
      } else {
        fail("$relative_path:$line_number: non-conditional record has conditional metadata")
          if $resolver ne "-" || $predicate ne "-" || $deadline ne "-";
      }
    } else {
      fail("$relative_path:$line_number: require/deny metadata must be '-'")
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
      manifest => $relative_path,
    };
  }
  close $fh or fail("cannot close parsed manifest $relative_path: $!");
  return {
    path => $relative_path,
    bytes => $bytes,
    rows => \@rows,
  };
}

my $universal = parse_manifest(
  "config/architecture/kalxas-extraction.paths", "universal");
my $bitgong = parse_manifest(
  "config/architecture/bitgongjakso-extraction.paths", "bitgongjakso");
my $zw3rk = parse_manifest(
  "config/architecture/zw3rk-bean-retained.paths", "zw3rk");

my $tree_bytes = git_bytes(
  "cannot read committed tree at $head",
  "ls-tree", "-rz", "-r", "--full-tree", $head);
my @paths;
my %entry;
for my $record (split(/\0/, $tree_bytes, -1)) {
  next if $record eq "";
  my ($metadata, $path) = split(/\t/, $record, 2);
  fail("malformed git ls-tree record") unless defined $path;
  my ($mode, $type, $object) = split(/ /, $metadata, 3);
  fail("malformed git ls-tree metadata for " . encode_path($path))
    unless defined($object) && $mode =~ /\A[0-7]{6}\z/
      && $type =~ /\A(?:blob|tree|commit)\z/;
  fail("duplicate tracked path: " . encode_path($path)) if exists $entry{$path};
  $entry{$path} = {
    mode => $mode,
    type => $type,
    object => $object,
  };
  push @paths, $path;
}
@paths = sort { $a cmp $b } @paths;
fail("HEAD has no tracked paths in $root") unless @paths;

sub classify_universal {
  my ($manifest) = @_;
  my @classify = grep { $_->{record} eq "classify" } @{$manifest->{rows}};
  my @rules = grep { $_->{record} ne "classify" } @{$manifest->{rows}};
  fail("$manifest->{path}: no classify records") unless @classify;
  my %literal;
  my @tree;
  for my $row (@classify) {
    if ($row->{match} eq "literal") {
      push @{$literal{$row->{source}}}, $row;
    } else {
      push @tree, $row;
    }
  }

  my %classification;
  my %counts;
  for my $path (@paths) {
    my @matches = @{$literal{$path} // []};
    push @matches, grep { row_matches($_, $path) } @tree;
    fail("unclassified tracked path: " . encode_path($path)) unless @matches;
    if (@matches > 1) {
      my $detail = join(", ", map {
        "$_->{disposition} at $_->{manifest}:$_->{line}"
      } @matches);
      fail("overlapping classifications for " . encode_path($path) . ": $detail");
    }
    my $row = $matches[0];
    if ($row->{disposition} eq "kalxas-moved"
        || $row->{disposition} eq "bitgongjakso-moved") {
      my $reason = forbidden_path($path);
      fail("forbidden $row->{disposition} source path: " . encode_path($path)
          . " ($reason)") if defined $reason;
    }
    ++$row->{matches};
    $classification{$path} = $row;
    ++$counts{$row->{disposition}};
  }
  for my $row (@classify) {
    fail("$row->{manifest}:$row->{line}: classification matches no tracked path: "
        . "$row->{source_encoded}") unless $row->{matches};
  }
  for my $rule (@rules) {
    my @matches = grep { row_matches($rule, $_) } @paths;
    if ($rule->{record} eq "require") {
      fail("$rule->{manifest}:$rule->{line}: required path is absent: "
          . "$rule->{source_encoded}") unless @matches;
      for my $path (@matches) {
        my $actual = $classification{$path}->{disposition};
        fail("required disposition $rule->{disposition} but found $actual for "
            . encode_path($path)) unless $actual eq $rule->{disposition};
      }
    } else {
      for my $path (@matches) {
        my $actual = $classification{$path}->{disposition};
        fail("denied disposition $rule->{disposition} for " . encode_path($path))
          if $actual eq $rule->{disposition};
      }
    }
  }
  return (\%classification, \%counts);
}

my ($classification, $counts) = classify_universal($universal);

for my $path (@must_be_zw3rk) {
  next unless exists $classification->{$path};
  my $actual = $classification->{$path}->{disposition};
  fail("required zw3rk core path has disposition '$actual': " . encode_path($path))
    unless $actual eq "zw3rk-retained";
}
for my $prefix (@must_be_zw3rk_tree) {
  for my $path (@paths) {
    next unless $path eq $prefix || index($path, "$prefix/") == 0;
    my $actual = $classification->{$path}->{disposition};
    fail("active follow path must remain zw3rk but has disposition '$actual': "
        . encode_path($path)) unless $actual eq "zw3rk-retained";
  }
}
for my $prefix (@must_not_be_zw3rk_tree) {
  for my $path (@paths) {
    next unless $path eq $prefix || index($path, "$prefix/") == 0;
    my $actual = $classification->{$path}->{disposition};
    fail("Bitgongjakso/passive-analysis path cannot be zw3rk-retained: "
        . encode_path($path)) if $actual eq "zw3rk-retained";
  }
}
for my $path (@must_not_be_zw3rk) {
  next unless exists $classification->{$path};
  fail("Bitgongjakso/passive-analysis path cannot be zw3rk-retained: "
      . encode_path($path))
    if $classification->{$path}->{disposition} eq "zw3rk-retained";
}

sub expand_view {
  my ($manifest, $kind) = @_;
  my $expected_disposition = $view_disposition{$kind};
  my @classify = grep { $_->{record} eq "classify" } @{$manifest->{rows}};
  my @rules = grep { $_->{record} ne "classify" } @{$manifest->{rows}};
  fail("$manifest->{path}: no classify records") unless @classify;
  my %literal;
  my @tree;
  for my $row (@classify) {
    if ($row->{match} eq "literal") {
      push @{$literal{$row->{source}}}, $row;
    } else {
      push @tree, $row;
    }
  }

  my %resolved;
  for my $path (@paths) {
    my @matches = @{$literal{$path} // []};
    push @matches, grep { row_matches($_, $path) } @tree;
    if (@matches > 1) {
      my $detail = join(", ", map { "$_->{manifest}:$_->{line}" } @matches);
      fail("overlapping $kind view classifications for " . encode_path($path)
          . ": $detail");
    }
    next unless @matches;
    my $row = $matches[0];
    ++$row->{matches};
    my $actual = $classification->{$path}->{disposition};
    fail("stale $kind view classifies " . encode_path($path)
        . " but universal disposition is '$actual'")
      unless $actual eq $expected_disposition;
    my $destination = resolved_destination($row, $path);
    my $reason = forbidden_path($destination);
    fail("forbidden resolved $kind destination " . encode_path($destination)
        . " for " . encode_path($path) . " ($reason)") if defined $reason;
    $resolved{$path} = {
      destination => $destination,
      row => $row,
    };
  }
  for my $row (@classify) {
    fail("$row->{manifest}:$row->{line}: classification matches no tracked path: "
        . "$row->{source_encoded}") unless $row->{matches};
  }
  for my $path (@paths) {
    my $expected = $classification->{$path}->{disposition} eq $expected_disposition;
    my $present = exists $resolved{$path};
    fail("$kind view is missing definite $expected_disposition path: "
        . encode_path($path)) if $expected && !$present;
    fail("$kind view unexpectedly includes path: " . encode_path($path))
      if !$expected && $present;
  }

  for my $rule (@rules) {
    my @matches = grep { row_matches($rule, $_) } @paths;
    if ($rule->{record} eq "require") {
      fail("$rule->{manifest}:$rule->{line}: required path is absent: "
          . "$rule->{source_encoded}") unless @matches;
      for my $path (@matches) {
        fail("required $kind view path is not in the definite view: "
            . encode_path($path)) unless exists $resolved{$path};
      }
    } else {
      for my $path (@matches) {
        fail("denied $kind view path is present: " . encode_path($path))
          if exists $resolved{$path};
      }
    }
  }
  return \%resolved;
}

my $bitgong_resolved = expand_view($bitgong, "bitgongjakso");
my $zw3rk_resolved = expand_view($zw3rk, "zw3rk");

for my $path (keys %{$bitgong_resolved}) {
  fail("source path appears in both Bitgongjakso and zw3rk views: " . encode_path($path))
    if exists $zw3rk_resolved->{$path};
}

my @actual_template_paths;
if (-d "$root/$template_prefix") {
  File::Find::find(
    {
      no_chdir => 1,
      wanted => sub {
        return if $_ eq "$root/$template_prefix";
        my $path = $File::Find::name;
        return if -d $path && !-l $path;
        $path =~ s{\A\Q$root/$template_prefix/\E}{};
        push @actual_template_paths, $path;
      },
    },
    "$root/$template_prefix");
}
@actual_template_paths = sort { $a cmp $b } @actual_template_paths;
my $expected_template = join("\0", @root_template_paths);
my $actual_template = join("\0", @actual_template_paths);
fail("Bitgongjakso root template path set differs from the exact PKG-06C template")
  unless $actual_template eq $expected_template;

my $template_bytes = "";
my %template_content;
for my $relative (@root_template_paths) {
  my $repository_path = "$template_prefix/$relative";
  my @stat = lstat("$root/$repository_path");
  fail("cannot stat root template path: $repository_path") unless @stat;
  my $mode = -l _ ? "120000" : (($stat[2] & 0111) ? "100755" : "100644");
  my $type = (-f _ || -l _) ? "blob" : "tree";
  my $bytes = read_file($repository_path);
  fail("root template path has a blank line at EOF: $repository_path")
    if $bytes =~ /\n\n\z/;
  if ($require_final) {
    fail("root template path is not committed at HEAD $head: $repository_path")
      unless exists $entry{$repository_path};
    fail("worktree root template mode/type differs from committed path at HEAD $head: "
        . "$repository_path")
      unless $mode eq $entry{$repository_path}->{mode}
        && $type eq $entry{$repository_path}->{type};
    my $committed = git_bytes(
      "cannot read committed root template path $repository_path at $head",
      "cat-file", "blob", "$head:$repository_path");
    fail("worktree root template differs from committed path at HEAD $head: $repository_path")
      unless $bytes eq $committed;
  }
  fail("root template path must be a regular non-executable file: $repository_path "
      . "(found mode=$mode type=$type)")
    unless $mode eq $required_template_mode{$relative} && $type eq "blob"
      && !-l "$root/$repository_path";
  my $destination_reason = forbidden_path($relative);
  fail("forbidden root-template destination " . encode_path($relative)
      . " ($destination_reason)") if defined $destination_reason;
  $template_bytes .= join("\t", $mode, $type, encode_path($relative),
    sha256_hex($bytes)) . "\n";
  $template_content{$relative} = $bytes;
}

for my $relative (@sentinel_template_paths) {
  fail("root template path lacks NOT_D01B_NOT_CUT_AUTHORITY sentinel: $relative")
    unless index($template_content{$relative}, "NOT_D01B_NOT_CUT_AUTHORITY") >= 0;
}
my $workflow = $template_content{".github/workflows/ci.yml"};
fail("provisional workflow must be manual-only")
  unless $workflow =~ /^\s*workflow_dispatch\s*:/m
    && $workflow !~ /^\s*(?:push|pull_request|schedule)\s*:/m;
fail("provisional workflow must declare contents: read")
  unless $workflow =~ /^\s*contents\s*:\s*read\s*$/m;
fail("provisional workflow checkout must be immutable and discard credentials")
  unless $workflow =~ m{actions/checkout@[0-9a-fA-F]{40}}
    && $workflow =~ /^\s*persist-credentials\s*:\s*false\s*$/m;
fail("provisional workflow requires a timeout")
  unless $workflow =~ /^\s*timeout-minutes\s*:\s*[1-9][0-9]*\s*$/m;
fail("provisional workflow contains forbidden privilege/publish/deploy/live syntax")
  if $workflow =~ /^\s*(?:id-token|packages)\s*:\s*write\s*$/m
    || $workflow =~ /^\s*environment\s*:/m
    || $workflow =~ /\$\{\{\s*secrets[.]/i
    || $workflow =~ /\b(?:deploy|publish|release|gradle|mvn|npm)\b/i;

my $makefile = $template_content{"Makefile"};
for my $target (qw(build check publish release deploy materialize)) {
  fail("provisional Makefile does not name fail-closed target '$target'")
    unless $makefile =~ /(?:^|[ \t])\Q$target\E(?:[ \t]|:)/m;
}
fail("provisional Makefile targets do not fail closed")
  unless $makefile =~ /NOT_D01B_NOT_CUT_AUTHORITY/
    && $makefile =~ /(?:^|\s)\@?exit\s+1(?:\s|$)/m;

for my $relative (qw(settings.gradle.kts build.gradle.kts gradle.properties)) {
  my $bytes = $template_content{$relative};
  fail("provisional root contains forbidden local/dynamic dependency syntax: $relative")
    if $bytes =~ /SNAPSHOT|mavenLocal\s*\(|includeBuild\s*\(|flatDir|files\s*\(|\.\.\/|file:/;
}
my $flake = $template_content{"flake.nix"};
fail("provisional flake must expose a development shell")
  unless $flake =~ /\bdevShells[.]default\b/;
fail("provisional flake must be development-shell only")
  if $flake =~ /\b(?:apps|nixosModules|darwinConfigurations|deploy)\b/
    || $flake =~ /\bpackages[.][A-Za-z0-9_-]+\s*=/;

eval {
  require JSON::PP;
  my $lock = JSON::PP::decode_json($template_content{"flake.lock"});
  my $inputs = $lock->{nodes}->{root}->{inputs};
  die "root inputs" unless ref($inputs) eq "HASH"
    && join("\0", sort keys %{$inputs}) eq join("\0", qw(flake-utils nixpkgs));
  for my $name (qw(flake-utils nixpkgs systems)) {
    my $locked = $lock->{nodes}->{$name}->{locked};
    die "$name identity" unless ref($locked) eq "HASH"
      && ($locked->{rev} // "") =~ /\A[0-9a-f]{40}\z/
      && ($locked->{narHash} // "") =~ /\Asha256-[A-Za-z0-9+\/=]+\z/;
  }
  1;
} or fail("provisional flake.lock lacks the exact pinned input identity: $@");

my %destination;
my %casefold_destination;
sub register_destination {
  my ($owner, $source, $destination_path) = @_;
  for my $component (split(m{/}, $destination_path, -1)) {
    fail("forbidden .git component in resolved destination "
        . encode_path($destination_path)) if lc($component) eq ".git";
  }
  if (exists $destination{$destination_path}) {
    my ($previous_owner, $previous_source) = @{$destination{$destination_path}};
    fail("duplicate resolved destination " . encode_path($destination_path)
        . " for $previous_owner:" . encode_path($previous_source)
        . " and $owner:" . encode_path($source));
  }
  my $casefold = lc($destination_path);
  if (exists $casefold_destination{$casefold}) {
    my ($previous_destination, $previous_owner, $previous_source) =
      @{$casefold_destination{$casefold}};
    fail("case-fold-equivalent resolved destinations "
        . encode_path($previous_destination) . " and "
        . encode_path($destination_path) . " for $previous_owner:"
        . encode_path($previous_source) . " and $owner:" . encode_path($source));
  }
  $destination{$destination_path} = [$owner, $source];
  $casefold_destination{$casefold} = [$destination_path, $owner, $source];
}

my $resolved_bytes = "";
my $kalxas_bytes = "";
my $bitgong_bytes = "";
my $zw3rk_bytes = "";
my @unresolved;
for my $path (@paths) {
  my $row = $classification->{$path};
  my $destination_path =
    $row->{disposition} eq "kalxas-moved"
      ? resolved_destination($row, $path)
      : "-";
  $resolved_bytes .= join("\t",
    $entry{$path}->{mode},
    $entry{$path}->{type},
    $row->{disposition},
    encode_path($path),
    encode_path($destination_path),
    $row->{authority},
    $row->{resolver},
    $row->{predicate},
    $row->{deadline},
  ) . "\n";

  if ($row->{disposition} eq "kalxas-moved") {
    my $reason = forbidden_path($destination_path);
    fail("forbidden resolved Kalxas destination " . encode_path($destination_path)
        . " for " . encode_path($path) . " ($reason)") if defined $reason;
    register_destination("kalxas", $path, $destination_path);
    $kalxas_bytes .= join("\t",
      $entry{$path}->{mode}, $entry{$path}->{type},
      encode_path($path), encode_path($destination_path)) . "\n";
  } elsif ($row->{disposition} eq "bitgongjakso-moved") {
    my $destination = $bitgong_resolved->{$path}->{destination};
    register_destination("bitgongjakso", $path, $destination);
    $bitgong_bytes .= join("\t",
      $entry{$path}->{mode}, $entry{$path}->{type},
      encode_path($path), encode_path($destination)) . "\n";
  } elsif ($row->{disposition} eq "zw3rk-retained") {
    my $destination = $zw3rk_resolved->{$path}->{destination};
    register_destination("zw3rk", $path, $destination);
    $zw3rk_bytes .= join("\t",
      $entry{$path}->{mode}, $entry{$path}->{type},
      encode_path($path), encode_path($destination)) . "\n";
  } elsif ($row->{disposition} eq "conditional") {
    push @unresolved, join("\t",
      encode_path($path),
      $row->{authority},
      $row->{resolver},
      $row->{predicate},
      $row->{deadline});
  }
}
for my $relative (@root_template_paths) {
  register_destination("bitgongjakso-root-template",
    "$template_prefix/$relative", $relative);
}

print "BASE\t$head\n";
print "STATUS\tprovisional\n";
print "AUTHORITY\tNOT_D01B_NOT_CUT_AUTHORITY\n";
for my $manifest ($universal, $bitgong, $zw3rk) {
  print "MANIFEST\t$manifest->{path}\tsha256=" . sha256_hex($manifest->{bytes})
    . "\trows=" . scalar(@{$manifest->{rows}}) . "\n";
}
print "ROOT_TEMPLATE\tsha256=" . sha256_hex($template_bytes)
  . "\tpaths=" . scalar(@root_template_paths) . "\n";
for my $disposition (sort keys %valid_disposition) {
  print "DISPOSITION\t$disposition\tcount="
    . ($counts->{$disposition} // 0) . "\n";
}
print "RESOLVED\tsha256=" . sha256_hex($resolved_bytes)
  . "\ttracked=" . scalar(@paths)
  . "\tconditionals=" . scalar(@unresolved) . "\n";
print "SET\tkalxas\tsha256=" . sha256_hex($kalxas_bytes)
  . "\tpaths=" . ($counts->{"kalxas-moved"} // 0) . "\n";
print "SET\tbitgongjakso\tsha256=" . sha256_hex($bitgong_bytes)
  . "\tpaths=" . scalar(keys %{$bitgong_resolved}) . "\n";
print "SET\tzw3rk\tsha256=" . sha256_hex($zw3rk_bytes)
  . "\tpaths=" . scalar(keys %{$zw3rk_resolved}) . "\n";
for my $unresolved (sort { $a cmp $b } @unresolved) {
  print "UNRESOLVED\t$unresolved\n";
}

if ($require_final && @unresolved) {
  fail("--require-final rejects " . scalar(@unresolved)
      . " unresolved conditional paths");
}

print "PASS\tThree-owner manifests are deterministic and complete"
  . ($require_final ? " (final checks only; no cut authority)"
                    : " (provisional; no cut authority)") . "\n";
PERL
