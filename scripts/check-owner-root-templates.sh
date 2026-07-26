#!/usr/bin/env bash
# CUT-05B — validate complete structural root overlays for all three destination owners.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-owner-root-templates.sh [REPOSITORY]

Validate owner membership, root policy/build/Nix/CI overlays, and fail-closed readiness markers.
This is structural validation only. It does not materialize repositories, convert cross-owner
project dependencies, invent immutable coordinates, publish artifacts, or grant cut authority.
EOF
}

if (($# > 1)); then
  usage >&2
  exit 2
fi
if (($# == 1)) && [[ "$1" == "-h" || "$1" == "--help" ]]; then
  usage
  exit 0
fi

ROOT_ARG=${1:-"$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"}
ROOT=$(cd "$ROOT_ARG" && pwd -P)

exec perl - "$ROOT" <<'PERL'
use strict;
use warnings;
use bytes;

use Digest::SHA qw(sha256_hex);
use File::Find ();
use JSON::PP ();

$| = 1;

my ($root) = @ARGV;
my $layers_path = "config/architecture/module-layers.tsv";
my $sentinel = "NOT_D01B_NOT_CUT_AUTHORITY";
my $legal_readiness = "BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY";
my @policy_paths = qw(
  .github/workflows/ci.yml
  AGENTS.md
  CLAUDE.md
  Makefile
  README.md
);
my $checkout_action =
  "actions/checkout\@11bd71901bbe5b1630ceea73d27597364c9af683";
my @template_paths = (
  ".github/workflows/ci.yml",
  ".gitignore",
  "AGENTS.md",
  "CLAUDE.md",
  "Makefile",
  "README.md",
  "build.gradle.kts",
  "buildSrc/build.gradle.kts",
  "buildSrc/settings.gradle.kts",
  "buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts",
  "flake.lock",
  "flake.nix",
  "gradle.properties",
  "settings.gradle.kts",
);
my %expected_project = (
  zw3rk => [qw(
    bean-platform benchmark cbor consensus crypto crypto-ffi-sodium ledger-byron
    ledger-conway ledger-dijkstra network-mux network-protocols node-app
    node-diagnostics node-diffusion node-observability-api plutus-uplc storage testkit
  )],
  bitgongjakso => [qw(
    bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools relay-app
    relay-runtime tx-fuzzer
  )],
  kalxas => [qw(
    bean-index dex-pending sentry-agent sentry-coordinator sentry-domain sentry-enricher
    sentry-event sentry-forktracker sentry-ingest sentry-protocol sentry-spool sentry-validator
  )],
);
my %root_name = (
  zw3rk => "cardano-bean",
  bitgongjakso => "bitgongjakso-cardano-operations",
  kalxas => "kalxas-cardano-data",
);
my %readiness = (
  zw3rk => "STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED",
  bitgongjakso => "BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK",
  kalxas => "BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK",
);
my %group = (
  zw3rk => "com.zw3rk.bean",
  bitgongjakso => "kr.co.bitgongjakso.cardano",
  kalxas => "com.kalxas.cardano",
);

sub fail {
  print STDERR "owner roots: $_[0]\n";
  exit 1;
}

sub read_file {
  my ($path) = @_;
  open my $fh, "<:raw", "$root/$path" or fail("cannot read $path: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $path: $!");
  return defined($bytes) ? $bytes : "";
}

sub sorted_list {
  return sort { $a cmp $b } @_;
}

sub compare_set {
  my ($label, $actual_ref, $expected_ref) = @_;
  my %actual = map { $_ => 1 } @{$actual_ref};
  my %expected = map { $_ => 1 } @{$expected_ref};
  my @missing = sorted_list(grep { !$actual{$_} } keys %expected);
  my @foreign = sorted_list(grep { !$expected{$_} } keys %actual);
  fail("$label: missing=" . (@missing ? join(",", @missing) : "-")
      . " foreign=" . (@foreign ? join(",", @foreign) : "-"))
    if @missing || @foreign;
}

my $layers = read_file($layers_path);
fail("$layers_path contains CR bytes") if index($layers, "\r") >= 0;
fail("$layers_path contains a literal C0 or DEL byte")
  if $layers =~ /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/;
my @layer_line = split(/\n/, $layers, -1);
fail("$layers_path lacks one final newline") unless pop(@layer_line) eq "";
my $layer_header = shift @layer_line;
my $expected_header =
  "project\tlayer\ttarget_owner\trole\tdisposition\texceptional_outgoing_edges"
  . "\texception_owner\tremoval_package\tremoval_predicate";
fail("$layers_path has malformed header")
  unless defined($layer_header) && $layer_header eq $expected_header;

my %inventory;
my %seen_project;
my $line_number = 1;
for my $line (@layer_line) {
  ++$line_number;
  fail("$layers_path:$line_number contains a blank row") if $line eq "";
  my @field = split(/\t/, $line, -1);
  fail("$layers_path:$line_number expected 9 fields, found " . scalar(@field))
    unless @field == 9;
  my ($project, $layer, $owner, $role, $disposition) = @field[0 .. 4];
  fail("$layers_path:$line_number invalid project '$project'")
    unless $project =~ /\A[a-z][a-z0-9-]*\z/;
  fail("$layers_path:$line_number duplicate project '$project'")
    if $seen_project{$project}++;
  fail("$layers_path:$line_number invalid layer '$layer'")
    unless $layer =~ /\A[0-9]+\z/;
  fail("$layers_path:$line_number invalid target owner '$owner'")
    unless exists $expected_project{$owner};
  fail("$layers_path:$line_number empty role") if $role eq "";
  fail("$layers_path:$line_number conditional or unknown disposition '$disposition'")
    unless $disposition eq "retain"
      || $disposition eq "move"
      || $disposition eq "split-before-cut";
  push @{$inventory{$owner}}, $project;
}

for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  my @actual = sorted_list(@{$inventory{$owner} // []});
  my @expected = sorted_list(@{$expected_project{$owner}});
  compare_set("$owner module inventory differs from closed CUT-05B scope", \@actual, \@expected);
}

my @shared_legal = ("LICENSE", "NOTICE", "config/license-header.txt");
for my $path (@shared_legal) {
  fail("required shared legal input is absent: $path")
    unless -f "$root/$path" && !-l "$root/$path" && -s "$root/$path";
}

for my $owner (qw(zw3rk bitgongjakso kalxas)) {
  my $prefix = "config/architecture/$owner-root-template";
  fail("$owner template directory is absent: $prefix")
    unless -d "$root/$prefix" && !-l "$root/$prefix";

  my @actual_path;
  File::Find::find(
    {
      no_chdir => 1,
      wanted => sub {
        return if $_ eq "$root/$prefix";
        my $path = $File::Find::name;
        return if -d $path && !-l $path;
        $path =~ s{\A\Q$root/$prefix/\E}{};
        push @actual_path, $path;
      },
    },
    "$root/$prefix",
  );
  @actual_path = sorted_list(@actual_path);
  my @expected_path = sorted_list(@template_paths);
  my %actual_path = map { $_ => 1 } @actual_path;
  my %expected_path = map { $_ => 1 } @expected_path;
  my @missing = grep { !$actual_path{$_} } @expected_path;
  my @extra = grep { !$expected_path{$_} } @actual_path;
  fail("$owner template path set differs: missing="
      . (@missing ? join(",", @missing) : "-")
      . " extra=" . (@extra ? join(",", @extra) : "-"))
    if @missing || @extra;

  my %content;
  my $template_ledger = "";
  for my $relative (@expected_path) {
    my $path = "$prefix/$relative";
    my @stat = stat("$root/$path");
    fail("$owner template path is not a regular non-executable file: $relative")
      unless @stat && -f "$root/$path" && !-l "$root/$path"
        && (($stat[2] & 0111) == 0);
    my $bytes = read_file($path);
    fail("$owner template path is empty: $relative") if $bytes eq "";
    fail("$owner template path lacks one final newline: $relative")
      unless $bytes =~ /\n\z/;
    fail("$owner template path has a blank line at EOF: $relative")
      if $bytes =~ /\n\n\z/;
    fail("$owner template path contains CR or literal nonstructural control bytes: $relative")
      if index($bytes, "\r") >= 0
        || $bytes =~ /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/;
    $content{$relative} = $bytes;
    $template_ledger .= join(
      "\t", "100644", $relative, sha256_hex($bytes)) . "\n";
  }

  for my $relative (@policy_paths) {
    fail("$owner policy root lacks $sentinel: $relative")
      unless index($content{$relative}, $sentinel) >= 0;
    my $owner_readiness_count =
      () = $content{$relative} =~ /\Q$readiness{$owner}\E/g;
    fail("$owner $relative lacks exact readiness marker $readiness{$owner}")
      unless $owner_readiness_count == 1;
    my $legal_readiness_count =
      () = $content{$relative} =~ /\Q$legal_readiness\E/g;
    fail("$owner $relative lacks exact legal blocker $legal_readiness")
      unless $legal_readiness_count == 1;
    for my $known_readiness (
      "STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED",
      "BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK",
    ) {
      next if $known_readiness eq $readiness{$owner};
      fail("$owner $relative contradicts exact readiness marker $readiness{$owner}")
        if index($content{$relative}, $known_readiness) >= 0;
    }
    fail("$owner $relative contradicts exact legal blocker $legal_readiness")
      if $content{$relative} =~ /READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY/
        || $content{$relative} =~
          /\bNOTICE(?:\s+[A-Za-z-]+){0,4}\s*:\s*READY\b/i
        || $content{$relative} =~
          /\bowner-specific\s+NOTICE\s+assembly\s+(?:is\s+)?(?:ready|resolved|complete|accepted)\b/i;
    fail("$owner $relative contradicts exact readiness marker $readiness{$owner}")
      if $content{$relative} =~ /\breadiness\s*:\s*READY\b/i
        || $content{$relative} =~ /\b(?:is|now)\s+build-ready\b/i
        || $content{$relative} =~
          /\bcoordinate conversion\s+(?:is\s+)?(?:complete|landed|ready)\b/i
        || $content{$relative} =~
          /\bartifact lock\s+(?:is\s+)?(?:complete|landed|ready)\b/i;
  }
  fail("$owner AGENTS.md does not route to CLAUDE.md")
    unless $content{"AGENTS.md"} =~ /Read `CLAUDE[.]md`/;

  my $settings = $content{"settings.gradle.kts"};
  fail("$owner settings has wrong rootProject.name")
    unless $settings =~
      /^\s*rootProject[.]name\s*=\s*"\Q$root_name{$owner}\E"\s*$/m;
  fail("$owner settings contains conditional or environment-dependent project syntax")
    if $settings =~
      /\b(?:if|when)\s*\(|System[.]getenv|providers[.]|findProject|exists\s*\(|includeBuild|projectDir|file\s*\(/;
  my @settings_code = grep { $_ !~ /\A\s*(?:\/\/.*)?\z/ }
    split(/\n/, $settings, -1);
  fail("$owner settings contains conditional or environment-dependent project syntax")
    unless @settings_code == 2
      && $settings_code[0] =~
        /\A\s*rootProject[.]name\s*=\s*"\Q$root_name{$owner}\E"\s*\z/
      && $settings_code[1] =~ /\A\s*include\s*\([^)]*\)\s*\z/;
  my @included;
  while ($settings =~ /\binclude\s*\(([^)]*)\)/g) {
    my $arguments = $1;
    my @argument = split(/\s*,\s*/, $arguments, -1);
    for my $argument (@argument) {
      fail("$owner settings contains malformed include argument '$argument'")
        unless $argument =~ /\A"([a-z][a-z0-9-]*)"\z/;
      push @included, $1;
    }
  }
  fail("$owner settings must contain one unconditional include declaration")
    unless @included && (() = $settings =~ /\binclude\s*\(/g) == 1;
  my %included;
  fail("$owner settings contains duplicate project '$included[$_]'")
    if grep { $included{$included[$_]}++ } 0 .. $#included;
  my @inventory_project = sorted_list(@{$inventory{$owner}});
  compare_set(
    "$owner settings project set mismatch",
    [sorted_list(@included)],
    \@inventory_project,
  );

  my $all_text = join("\n", values %content);
  fail("$owner root contains stale provisional project-scope claim")
    if $all_text =~ /only the two current whole-project roots/i
      || $all_text =~ /relay\/tool modules do not yet exist/i
      || $all_text =~ /seam-dependent relay.*conditional/i
      || $all_text =~ /possible future repository root/i;

  my $readme = $content{"README.md"};
  fail("$owner README lacks exact readiness blocker")
    unless index($readme, $readiness{$owner}) >= 0;
  for my $project (@inventory_project) {
    fail("$owner README does not enumerate owner project '$project'")
      unless $readme =~ /(?:^|[^a-z0-9-])\Q$project\E(?:[^a-z0-9-]|$)/;
  }

  my $build = $content{"build.gradle.kts"};
  fail("$owner build root has wrong group")
    unless $build =~ /^\s*group\s*=\s*"\Q$group{$owner}\E"\s*$/m;
  fail("$owner build root must use structural non-release version")
    unless $build =~ /^\s*version\s*=\s*"0[.]0[.]0-structural"\s*$/m;
  fail("$owner build root must not declare dependency resolution or cross-project dependencies")
    if $build =~ /\b(?:repositories|dependencies)\s*\{|\bproject\s*\(/;

  for my $relative (
    "settings.gradle.kts",
    "build.gradle.kts",
    "gradle.properties",
    "buildSrc/build.gradle.kts",
    "buildSrc/settings.gradle.kts",
    "buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts",
  ) {
    my $bytes = $content{$relative};
    fail("$owner root contains forbidden dependency fallback syntax")
      if $bytes =~
        /SNAPSHOT|mavenLocal\s*\(|includeBuild\s*\(|sourceControl\s*\{|flatDir|files\s*\(|[.][.]\/|file:|dependencySubstitution|projectDir|rootDir|settingsDir|latest[.]|["'][^"']*[+][^"']*["']/;
  }

  my $makefile = $content{"Makefile"};
  fail("$owner Makefile lacks the exact fail-closed aggregate target")
    unless $makefile =~
      /^build check publish release deploy materialize:\n(?:\t[^\n]*\n)+?\t\@exit 1$/m
      && index($makefile, $sentinel) >= 0;
  my $makefile_without_allowed = $makefile;
  $makefile_without_allowed =~ s/^build check publish release deploy materialize:\n(?:\t[^\n]*\n)+//m;
  fail("$owner root contains an actionable publish/deploy/live target")
    if $makefile_without_allowed =~
      /^(?:[A-Za-z0-9_.-]*(?:publish|release|deploy|live)[A-Za-z0-9_.-]*)(?:\s[^:]*)?:/mi
      || $makefile =~
        /^\t.*\b(?:fly|wrangler|kubectl|helm|scp|ssh|terraform\s+apply|curl)\b/im;

  my $workflow = $content{".github/workflows/ci.yml"};
  my @top_level = $workflow =~ /^([A-Za-z][A-Za-z0-9_-]*):/mg;
  fail("$owner workflow top-level structure is not closed")
    unless join("\0", @top_level)
      eq join("\0", qw(name on concurrency permissions jobs));
  fail("$owner workflow identity or concurrency policy differs from the closed structure")
    unless $workflow =~ /^name:\s*structural-boundary-static-policy\s*$/m
      && index(
        $workflow,
        '  group: ${{ github.workflow }}-${{ github.ref }}' . "\n",
      ) >= 0
      && $workflow =~ /^  cancel-in-progress:\s*true\s*$/m;

  my ($trigger_block) =
    $workflow =~ /^on:\n(.*?)(?=^[A-Za-z][A-Za-z0-9_-]*:)/ms;
  my @trigger_line = grep { $_ ne "" }
    map { my $line = $_; $line =~ s/\s+\z//; $line }
    split(/\n/, $trigger_block // "", -1);
  fail("$owner workflow trigger block must contain only workflow_dispatch")
    unless @trigger_line == 1 && $trigger_line[0] eq "  workflow_dispatch:";

  my ($permissions_block) =
    $workflow =~ /^permissions:\n(.*?)(?=^[A-Za-z][A-Za-z0-9_-]*:)/ms;
  my @permissions_line = grep { $_ ne "" }
    map { my $line = $_; $line =~ s/\s+\z//; $line }
    split(/\n/, $permissions_block // "", -1);
  fail("$owner workflow permissions block must be exactly contents: read")
    unless @permissions_line == 1 && $permissions_line[0] eq "  contents: read";

  fail("$owner workflow may not declare or inherit secrets")
    if $workflow =~ /\$\{\{\s*secrets\b/i
      || $workflow =~ /^\s*secrets\s*:/mi;
  fail("$owner workflow may not use reusable workflow jobs")
    if $workflow =~ /^    uses\s*:/m;

  my ($jobs_block) = $workflow =~ /^jobs:\n(.*)\z/ms;
  my @job = ($jobs_block // "") =~ /^  ([A-Za-z][A-Za-z0-9_-]*):\s*$/mg;
  fail("$owner workflow jobs must contain only policy")
    unless @job == 1 && $job[0] eq "policy";

  my @uses = $workflow =~
    /^\s+(?:-\s+)?uses:\s*(\S+)\s*$/mg;
  fail("$owner workflow uses is not pinned and allowlisted")
    unless @uses == 1 && $uses[0] eq $checkout_action;
  fail("$owner workflow checkout must discard credentials")
    unless (() = $workflow =~
      /^\s*persist-credentials\s*:\s*false\s*$/mg) == 1;
  fail("$owner workflow runner and timeout policy differ from the closed structure")
    unless (() = $workflow =~ /^\s*runs-on\s*:\s*ubuntu-latest\s*$/mg) == 1
      && (() = $workflow =~ /^\s*timeout-minutes\s*:\s*10\s*$/mg) == 1;

  my @command = $workflow =~ /^\s*run\s*:\s*(.*?)\s*$/mg;
  my @expected_command = (
    "make policy-check",
    "test \"$sentinel\" = \"$sentinel\"",
  );
  fail("$owner workflow must contain exactly two approved commands")
    unless join("\0", @command) eq join("\0", @expected_command);

  my @actual_structure;
  for my $line (split(/\n/, $workflow, -1)) {
    next unless $line =~ /^(\s*)(?:-\s+)?([A-Za-z][A-Za-z0-9_-]*):/;
    push @actual_structure, length($1) . ":" . $2;
  }
  my @expected_structure = qw(
    0:name
    0:on
    2:workflow_dispatch
    0:concurrency
    2:group
    2:cancel-in-progress
    0:permissions
    2:contents
    0:jobs
    2:policy
    4:runs-on
    4:timeout-minutes
    4:steps
    6:uses
    8:with
    10:persist-credentials
    6:name
    8:run
    6:name
    8:run
  );
  fail("$owner workflow mapping structure differs from the closed allowlist")
    unless join("\0", @actual_structure) eq join("\0", @expected_structure);

  my $flake = $content{"flake.nix"};
  fail("$owner flake must expose a development shell only")
    unless $flake =~ /\bdevShells[.]default\b/
      && $flake !~ /\b(?:apps|nixosModules|darwinConfigurations|deploy)\b/
      && $flake !~ /\bpackages[.][A-Za-z0-9_-]+\s*=/;
  my $lock;
  eval { $lock = JSON::PP::decode_json($content{"flake.lock"}); 1 }
    or fail("$owner flake.lock is not valid JSON: $@");
  my $inputs = $lock->{nodes}->{root}->{inputs};
  fail("$owner flake.lock has unexpected root inputs")
    unless ref($inputs) eq "HASH"
      && join("\0", sorted_list(keys %{$inputs}))
        eq join("\0", qw(flake-utils nixpkgs));
  for my $name (qw(flake-utils nixpkgs systems)) {
    my $locked = $lock->{nodes}->{$name}->{locked};
    fail("$owner flake.lock lacks exact immutable identity for $name")
      unless ref($locked) eq "HASH"
        && ($locked->{rev} // "") =~ /\A[0-9a-f]{40}\z/
        && ($locked->{narHash} // "") =~ /\Asha256-[A-Za-z0-9+\/=]+\z/;
  }

  print "TEMPLATE\t$owner\tsha256=" . sha256_hex($template_ledger)
    . "\tpaths=" . scalar(@template_paths) . "\n";
  print "OWNER\t$owner\tprojects=" . scalar(@inventory_project)
    . "\treadiness=$readiness{$owner}\n";
}

print "INVENTORY\tsha256=" . sha256_hex($layers)
  . "\tprojects=" . scalar(keys %seen_project) . "\n";
print "LEGAL\tshared-inputs=" . scalar(@shared_legal)
  . "\treadiness=BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY\n";
print "AUTHORITY\t$sentinel\n";
print "PASS\tOwner root overlays are structurally complete"
  . " (no coordinate conversion, materialization, publication, deploy, or cut authority)\n";
PERL
