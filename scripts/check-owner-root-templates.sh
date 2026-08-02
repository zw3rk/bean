#!/usr/bin/env bash
# CUT-05B — validate complete structural root overlays for all three destination owners.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-owner-root-templates.sh [REPOSITORY]

Validate owner membership, root repository policy, build/Nix/CI overlays, and fail-closed
readiness markers. Source-coordinate conversion is validated separately by
check-owner-coordinate-conversion.sh. This is static validation only. It does not perform a cold
dependency proof, materialize repositories, publish artifacts, or grant cut authority.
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
my $legal_readiness = "READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY";
my @policy_paths = qw(
  .github/workflows/ci.yml
  AGENTS.md
  CLAUDE.md
  Makefile
  README.md
);
my @template_paths = (
  ".github/workflows/ci.yml",
  ".gitignore",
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
  "buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt",
  "buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts",
  "flake.lock",
  "flake.nix",
  "gradle/zw3rk-cut-repository.settings.gradle.kts",
  "gradle/verification-metadata.xml",
  "gradle.properties",
  "settings.gradle.kts",
);
my @zw3rk_only_template_paths = (
  "buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts",
);
sub template_paths_for_owner {
  my ($owner) = @_;
  return $owner eq "zw3rk"
    ? (@template_paths, @zw3rk_only_template_paths)
    : (@template_paths, ".gitleaks-history.sha256");
}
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
    bean-index dex-pending kalxas-chain-adapter kalxas-chain-model sentry-agent
    sentry-coordinator sentry-domain sentry-enricher sentry-event sentry-forktracker
    sentry-ingest sentry-protocol sentry-spool sentry-validator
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
my %approved_policy_sha256 = (
  zw3rk => {
    "README.md" =>
      "ebbda05c34de204b7d753d20aa92d13856a3759d9f814fe1220d9a1d6e665644",
    "AGENTS.md" =>
      "7349af6c900d1adbca5e41f693cd44b0d4c1a6cb8ec5243e6491c9d4e796de12",
    "CLAUDE.md" =>
      "c63e59be0ffce51db097c79c787646efce653e2c7a10197981f2a8534436e944",
    "Makefile" =>
      "89b13647dc0aa5b00b3fd3d3bc33c1a76c6dbb1f9f66744a1a12da85704456c9",
  },
  bitgongjakso => {
    "README.md" =>
      "ee03a9afe6b5c4ed3f292715a199def552e8680fc5eb853ddc4e7588d7c687cd",
    "AGENTS.md" =>
      "4f5d6948b93ecdb4732ef8ec7a17ec04e9d3401a5e254db6285bc35657a01e06",
    "CLAUDE.md" =>
      "c2057644fa25dc785188ccd0f4a258ce59faefacf38197ad8f06d972ce13e7e3",
    "Makefile" =>
      "d525ebc68ccc884ed7af82f1b68eb3b0c6dd962ff031e279841643ff5fdeb937",
  },
  kalxas => {
    "README.md" =>
      "8ef4b3b941d38fdd472f4a56fe07bf4f5e01459707f8428d1874381d24245c8d",
    "AGENTS.md" =>
      "f17a56fb54c384c59f8c25bb4bdce050a1e0a31ddf1b3070cace56dbfedc4e25",
    "CLAUDE.md" =>
      "8b0c6e5a24678ab9743df038ab607cd81a897eae2ecf2bc6fc751028f28a9183",
    "Makefile" =>
      "2fd67f73066043003b3ac8be3bff2145173845fe042960b0314141c3630e620d",
  },
);
my $canonical_workflow_template = <<'WORKFLOW';
name: structural-boundary-static-policy

on:
  workflow_dispatch:

concurrency:
  group: ${{ github.workflow }}-${{ github.ref }}
  cancel-in-progress: true

permissions:
  contents: read

jobs:
  policy:
    runs-on: ubuntu-latest
    timeout-minutes: 10
    steps:
      - uses: actions/checkout@11bd71901bbe5b1630ceea73d27597364c9af683
        with:
          persist-credentials: false
      - name: Check structural overlay policy
        run: make policy-check
      - name: Authority sentinel
        run: test "NOT_D01B_NOT_CUT_AUTHORITY" = "NOT_D01B_NOT_CUT_AUTHORITY"

# NOT_D01B_NOT_CUT_AUTHORITY. This manual structural workflow has no secrets, write permission,
# artifact publication, deployment, product build, or live-system job.
# Readiness: __OWNER_READINESS__.
# Legal readiness: READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY.
WORKFLOW
my $canonical_buildsrc_build = <<'BUILDSRC';
import org.gradle.api.artifacts.dsl.LockMode

plugins {
    `kotlin-dsl`
}

repositories {
    gradlePluginPortal()
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}
BUILDSRC
my $canonical_verification_metadata = <<'VERIFICATION';
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification"
   xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
   xsi:schemaLocation="https://schema.gradle.org/dependency-verification https://schema.gradle.org/dependency-verification/dependency-verification-1.3.xsd">
   <configuration>
      <verify-metadata>true</verify-metadata>
      <verify-signatures>false</verify-signatures>
      <trusted-artifacts>
         <!-- ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER -->
         <trust group="com.zw3rk.bean"
            reason="Exclusive local repository; exact version and every ledger-bound byte are verified during settings evaluation."/>
      </trusted-artifacts>
   </configuration>
   <components>
      <!-- THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF -->
      <component group="org.bouncycastle" name="bcprov-jdk18on" version="1.78.1">
         <artifact name="bcprov-jdk18on-1.78.1.jar">
            <sha256 value="add5915e6acfc6ab5836e1fd8a5e21c6488536a8c1f21f386eeb3bf280b702d7"
               origin="Reviewed CUT-04 external-consumer metadata"/>
         </artifact>
         <artifact name="bcprov-jdk18on-1.78.1.pom">
            <sha256 value="28912d139f9eed141c394371fbe5ba6ffff91e78f1c9cb8348f944a24d204ed2"
               origin="Reviewed CUT-04 external-consumer metadata"/>
         </artifact>
      </component>
   </components>
</verification-metadata>
VERIFICATION
my $checked_helper = read_file(
  "buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt",
);
my $checked_publication_plugin = read_file(
  "buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts",
);
my $canonical_repository_policy;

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
  my @expected_path = sorted_list(template_paths_for_owner($owner));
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

  my $owner_notice = $content{"NOTICE"};
  fail("$owner NOTICE does not open with the owner root identity $root_name{$owner}")
    unless $owner_notice =~ /\A\Q$root_name{$owner}\E\n/;
  fail("$owner NOTICE does not retain the upstream zw3rk pte. ltd. attribution")
    unless index($owner_notice, "Copyright 2026 zw3rk pte. ltd.") >= 0
      && index($owner_notice, "software developed at zw3rk pte. ltd.") >= 0;
  fail("$owner NOTICE does not reference the Apache License, Version 2.0")
    unless index($owner_notice, "Apache License, Version 2.0") >= 0
      && index($owner_notice, "http://www.apache.org/licenses/LICENSE-2.0") >= 0;
  my $root_notice = read_file("NOTICE");
  my $notice_identical = ($owner_notice eq $root_notice) ? "yes" : "no";
  if ($owner eq "zw3rk") {
    fail("$owner NOTICE differs from the repository-root NOTICE")
      unless $notice_identical eq "yes";
  } else {
    fail("$owner NOTICE does not carry the owner attribution")
      unless index($owner_notice, "bitgongjakso.co.kr") >= 0
        && index($owner_notice, "zw3rk pte. ltd.") >= 0;
    fail("$owner NOTICE must not be a byte-exact copy of the upstream NOTICE")
      if $notice_identical eq "yes";
  }
  print "NOTICE\t$owner\tupstream-attribution=retained"
    . "\troot-identical=$notice_identical\n";

  for my $relative (@policy_paths) {
    fail("$owner policy root lacks $sentinel: $relative")
      unless index($content{$relative}, $sentinel) >= 0;
    my $owner_readiness_count =
      () = $content{$relative} =~ /\Q$readiness{$owner}\E/g;
    fail("$owner $relative lacks exact readiness marker $readiness{$owner}")
      unless $owner_readiness_count == 1;
    my $legal_readiness_count =
      () = $content{$relative} =~ /\Q$legal_readiness\E/g;
    fail("$owner $relative lacks exact legal marker $legal_readiness")
      unless $legal_readiness_count == 1;
    for my $known_readiness (
      "STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED",
      "BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK",
    ) {
      next if $known_readiness eq $readiness{$owner};
      fail("$owner $relative contradicts exact readiness marker $readiness{$owner}")
        if index($content{$relative}, $known_readiness) >= 0;
    }
    fail("$owner $relative contradicts exact legal marker $legal_readiness")
      if $content{$relative} =~ /BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY/
        || $content{$relative} =~
          /\bNOTICE(?:\s+[A-Za-z-]+){0,4}\s*:\s*BLOCKED\b/i
        || $content{$relative} =~
          /\bowner-specific\s+NOTICE\s+assembly\s+(?:is\s+)?(?:blocked|pending|ungranted)\b/i;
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
    unless @settings_code == 8
      && $settings_code[0] eq 'pluginManagement {'
      && $settings_code[1] eq '    repositories {'
      && $settings_code[2] eq '        gradlePluginPortal()'
      && $settings_code[3] eq '    }'
      && $settings_code[4] eq '}'
      && $settings_code[5] =~
        /\A\s*rootProject[.]name\s*=\s*"\Q$root_name{$owner}\E"\s*\z/
      && $settings_code[6] eq
        'apply(from = "gradle/zw3rk-cut-repository.settings.gradle.kts")'
      && $settings_code[7] =~ /\A\s*include\s*\([^)]*\)\s*\z/;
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
  my $expected_version_pattern = $owner eq "zw3rk"
    ? qr/exactZw3rkArtifactVersion/
    : qr/"0[.]0[.]0-structural"/;
  my $expected_version_label = $owner eq "zw3rk"
    ? "the exact immutable artifact version"
    : "the structural non-release version";
  fail("$owner build root must use $expected_version_label")
    unless $build =~ /^\s*version\s*=\s*$expected_version_pattern\s*$/m;
  fail("$owner build root must not declare dependency resolution or cross-project dependencies")
    if $build =~ /\b(?:repositories|dependencies)\s*\{|\bproject\s*\(/;
  fail("$owner build root combines strict dependency locking with failOnDynamicVersions")
    unless (() = $build =~ /\bfailOnDynamicVersions\s*\(\)/g) == 0;
  fail("$owner build root combines strict dependency locking with failOnChangingVersions")
    unless (() = $build =~ /\bfailOnChangingVersions\s*\(\)/g) == 0;
  fail("$owner build root does not enforce the exact immutable zw3rk version")
    unless index($build, 'ZW3RK_ARTIFACT_VERSION') >= 0
      && index($build, 'requested.group == "com.zw3rk.bean"') >= 0;
  fail("$owner build root does not lock every project in strict mode")
    unless index($build, "import org.gradle.api.artifacts.dsl.LockMode\n") == 0
      && (() = $build =~ /\bdependencyLocking\s*\{/g) == 1
      && $build =~
        /allprojects\s*\{\s*group\s*=\s*"\Q$group{$owner}\E"\s*version\s*=\s*$expected_version_pattern\s*dependencyLocking\s*\{\s*lockAllConfigurations\s*\(\)\s*lockMode[.]set\s*\(\s*LockMode[.]STRICT\s*\)\s*\}\s*\}/s;

  my $buildsrc_build = $content{"buildSrc/build.gradle.kts"};
  fail("$owner buildSrc build must use only the exact Plugin Portal and strict locking")
    unless $buildsrc_build eq $canonical_buildsrc_build;

  my $helper_relative =
    "buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt";
  my $helper = $content{$helper_relative};
  fail("$owner dependency helper differs from the checked full-monorepo helper")
    unless $helper eq $checked_helper;
  if ($owner eq "zw3rk") {
    my $publication_plugin_relative =
      "buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts";
    fail("zw3rk local-publication convention differs from the checked retained source")
      unless $content{$publication_plugin_relative} eq $checked_publication_plugin;
  }
  for my $identity (
    "cardano-bean",
    "bitgongjakso-cardano-operations",
    "kalxas-cardano-data",
  ) {
    fail("$owner dependency helper lacks exact root identity $identity")
      unless index($helper, qq{"$identity"}) >= 0;
  }
  fail("$owner dependency helper does not fail closed on a missing in-tree zw3rk project")
    unless index($helper, 'rootProject.findProject(projectPath)') >= 0;
  fail("$owner dependency helper does not require the exact immutable zw3rk version")
    unless index(
      $helper,
      'providers.environmentVariable("ZW3RK_ARTIFACT_VERSION")',
    ) >= 0;

  my $repository_policy =
    $content{"gradle/zw3rk-cut-repository.settings.gradle.kts"};
  my $verification_metadata = $content{"gradle/verification-metadata.xml"};
  if ($owner eq "zw3rk") {
    $canonical_repository_policy = $repository_policy;
  }
  for my $variable (
    "ZW3RK_ARTIFACT_REPOSITORY_URI",
    "ZW3RK_ARTIFACT_VERSION",
    "ZW3RK_ARTIFACT_LEDGER_SHA256",
  ) {
    fail("$owner cut repository policy does not require $variable")
      unless index($repository_policy, $variable) >= 0;
  }
  for my $required (
    "RepositoriesMode.FAIL_ON_PROJECT_REPOS",
    "exclusiveContent",
    'includeGroup("com.zw3rk.bean")',
    "sha256sums.tsv",
    "provenance.properties",
    "LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08",
  ) {
    fail("$owner cut repository policy lacks strict binding $required")
      unless index($repository_policy, $required) >= 0;
  }
  fail("$owner cut repository policy does not reject symbolic-link regular files")
    unless index(
      $repository_policy,
      "Files.isRegularFile(declaredPath, LinkOption.NOFOLLOW_LINKS)",
    ) >= 0;
  fail("$owner cut repository policy does not require canonical confined regular files")
    unless index(
      $repository_policy,
      "declaredPath == realPath && realPath.startsWith(containmentRoot)",
    ) >= 0;
  fail("$owner cut repository policy does not confine canonical producer provenance")
    unless index(
      $repository_policy,
      "requireCanonicalRegularFile(provenanceFile, evidenceRealPath,",
    ) >= 0;
  fail("$owner cut repository policy does not confine the canonical producer ledger")
    unless index(
      $repository_policy,
      "requireCanonicalRegularFile(ledgerFile, evidenceRealPath,",
    ) >= 0;
  fail("$owner cut repository policy does not reject ledger-listed artifact symlinks")
    unless index(
      $repository_policy,
      "requireCanonicalRegularFile(artifact, repositoryRealPath,",
    ) >= 0;
  if ($owner ne "zw3rk") {
    fail("$owner cut repository policy differs from the zw3rk template")
      unless $repository_policy eq $canonical_repository_policy;
  }
  my @verify_metadata_values =
    $verification_metadata =~
      m{<verify-metadata>\s*([^<]+?)\s*</verify-metadata>}g;
  fail("$owner dependency verification metadata must set verify-metadata=true exactly once")
    unless @verify_metadata_values == 1
      && $verify_metadata_values[0] eq "true";
  my @trust_declarations =
    $verification_metadata =~ m{<trust\b[^>]*?/>}g;
  my $exact_zw3rk_trust =
    '<trust group="com.zw3rk.bean"'
    . "\n"
    . '            reason="Exclusive local repository; exact version and every ledger-bound byte are verified during settings evaluation."/>';
  fail("$owner dependency verification metadata must trust only the exact zw3rk group")
    unless @trust_declarations == 1
      && $trust_declarations[0] eq $exact_zw3rk_trust;
  fail("$owner dependency verification metadata lacks settings-ledger binding")
    unless index(
      $verification_metadata,
      "ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER",
    ) >= 0;
  fail("$owner dependency verification metadata falsely removes the cold-proof blocker")
    unless index(
      $verification_metadata,
      "THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF",
    ) >= 0;
  fail("$owner dependency verification metadata differs from reviewed exact component declarations")
    unless $verification_metadata eq $canonical_verification_metadata;

  for my $relative (
    "settings.gradle.kts",
    "build.gradle.kts",
    "gradle.properties",
    "buildSrc/build.gradle.kts",
    "buildSrc/settings.gradle.kts",
    "buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt",
    "buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts",
    "gradle/zw3rk-cut-repository.settings.gradle.kts",
    "gradle/verification-metadata.xml",
  ) {
    my $bytes = $content{$relative};
    fail("$owner root contains forbidden dependency fallback syntax")
      if $bytes =~
        /SNAPSHOT|mavenLocal\s*\(|includeBuild\s*\(|sourceControl\s*\{|flatDir|files\s*\(|[.][.]\/|dependencySubstitution|projectDir|rootDir|settingsDir|latest[.]/;
  }

  my $makefile = $content{"Makefile"};
  my ($owner_project_block) =
    $makefile =~
      /^OWNER_PROJECTS := \\\n((?:\t[^\n]*\n)+)COLD_PROOF_INPUTS :=/m;
  fail("$owner Makefile lacks the exact injected project lock inventory")
    unless defined($owner_project_block);
  $owner_project_block =~ s/\\\n/ /g;
  $owner_project_block =~ s/\s+/ /g;
  $owner_project_block =~ s/\A\s+|\s+\z//g;
  my @make_project = split(/ /, $owner_project_block);
  compare_set(
    "$owner Makefile injected project lock inventory mismatch",
    [sorted_list(@make_project)],
    \@inventory_project,
  );
  fail("$owner Makefile lacks the exact injected cold-proof input set")
    unless $makefile =~
      /^COLD_PROOF_INPUTS := \$\(addsuffix \/gradle[.]lockfile,\$\(OWNER_PROJECTS\)\) \\\n\tbuildSrc\/gradle[.]lockfile \\\n\tgradle\/verification-metadata[.]xml$/m;
  fail("$owner Makefile lacks the exact fail-closed aggregate target")
    unless $makefile =~
      /^build check publish release deploy materialize:\n(?:\t[^\n]*\n)+?\t\@exit 1$/m
      && index($makefile, $sentinel) >= 0;
  fail("$owner Makefile lacks the fail-closed cold dependency target")
    unless $makefile =~ /^cut-cold-preflight:\s+policy-check$/m
      && $makefile =~ /^cut-cold-check:\s+cut-cold-preflight$/m
      && index($makefile, '--dependency-verification strict') >= 0
      && index($makefile, '--no-build-cache') >= 0
      && index(
        $makefile,
        "THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF",
      ) >= 0
      && index(
        $makefile,
        "COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF",
      ) >= 0;
  fail("$owner Makefile does not reject absent or symbolic-link cold-proof inputs")
    unless index($makefile, 'for input in $(COLD_PROOF_INPUTS)') >= 0
      && index($makefile, 'test -f "$$input"') >= 0
      && index($makefile, 'test -L "$$input"') >= 0
      && index($makefile, 'MISSING_COLD_PROOF_INPUT') >= 0;
  my $pending_marker_position =
    index($makefile, "THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF");
  my $cache_position = index($makefile, "GRADLE_USER_HOME");
  fail("$owner Makefile does not preserve the pending proof marker before any cache access")
    unless $pending_marker_position >= 0
      && $cache_position > $pending_marker_position;
  fail("$owner Makefile does not require a fresh isolated Gradle user home")
    unless index($makefile, "COLD_PROOF_GRADLE_USER_HOME_REQUIRED") >= 0
      && index(
        $makefile,
        "COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSOLUTE",
      ) >= 0
      && index(
        $makefile,
        "COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSENT",
      ) >= 0
      && index($makefile, 'test -e "$$GRADLE_USER_HOME"') >= 0
      && index($makefile, 'test -L "$$GRADLE_USER_HOME"') >= 0;
  for my $variable (
    "ZW3RK_ARTIFACT_REPOSITORY_URI",
    "ZW3RK_ARTIFACT_VERSION",
    "ZW3RK_ARTIFACT_LEDGER_SHA256",
  ) {
    fail("$owner Makefile does not require $variable for the cold dependency target")
      unless index($makefile, $variable) >= 0;
  }
  my $makefile_without_allowed = $makefile;
  $makefile_without_allowed =~ s/^build check publish release deploy materialize:\n(?:\t[^\n]*\n)+//m;
  fail("$owner root contains an actionable publish/deploy/live target")
    if $makefile_without_allowed =~
      /^(?:[A-Za-z0-9_.-]*(?:publish|release|deploy|live)[A-Za-z0-9_.-]*)(?:\s[^:]*)?:/mi
      || $makefile =~
        /^\t.*\b(?:fly|wrangler|kubectl|helm|scp|ssh|terraform\s+apply|curl)\b/im;

  for my $relative (sort keys %{$approved_policy_sha256{$owner}}) {
    my $actual_sha256 = sha256_hex($content{$relative});
    fail("$owner $relative differs from approved policy content")
      unless $actual_sha256 eq $approved_policy_sha256{$owner}->{$relative};
  }

  my $workflow = $content{".github/workflows/ci.yml"};
  my $expected_workflow = $canonical_workflow_template;
  $expected_workflow =~ s/__OWNER_READINESS__/$readiness{$owner}/g;
  fail("$owner workflow differs byte-for-byte from canonical policy")
    unless $workflow eq $expected_workflow;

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
    . "\tpaths=" . scalar(@expected_path) . "\n";
  print "OWNER\t$owner\tprojects=" . scalar(@inventory_project)
    . "\treadiness=$readiness{$owner}\n";
}

print "INVENTORY\tsha256=" . sha256_hex($layers)
  . "\tprojects=" . scalar(keys %seen_project) . "\n";
print "LEGAL\tshared-inputs=" . scalar(@shared_legal)
  . "\treadiness=$legal_readiness\n";
print "AUTHORITY\t$sentinel\n";
print "PASS\tOwner root overlays are structurally complete"
  . " (coordinate wiring remains cold-proof blocked; no materialization, publication,"
  . " deploy, or cut authority)\n";
PERL
