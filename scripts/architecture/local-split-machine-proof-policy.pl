#!/usr/bin/env perl
use strict;
use warnings;

sub fail {
  die "local-split-machine-proof-policy: $_[0]\n";
}

my ($table, $artifact_family, $scope, $native_rows, $distribution_rows);
while (@ARGV) {
  my $argument = shift @ARGV;
  if ($argument eq "--table") {
    @ARGV or fail("--table requires a path");
    $table = shift @ARGV;
  } elsif ($argument eq "--artifact-family") {
    @ARGV or fail("--artifact-family requires a path");
    $artifact_family = shift @ARGV;
  } elsif ($argument eq "--scope") {
    @ARGV or fail("--scope requires a value");
    $scope = shift @ARGV;
  } elsif ($argument eq "--native-rows") {
    @ARGV or fail("--native-rows requires a value");
    $native_rows = shift @ARGV;
  } elsif ($argument eq "--distribution-rows") {
    @ARGV or fail("--distribution-rows requires a value");
    $distribution_rows = shift @ARGV;
  } elsif ($argument eq "-h" || $argument eq "--help") {
    print <<'USAGE';
Usage: local-split-machine-proof-policy.pl \
  --table R12_TABLE \
  --artifact-family ZW3RK_ARTIFACT_FAMILY \
  --scope artifact+configuration+global-closure

Usage with accepted current-platform native and distribution proof:
  local-split-machine-proof-policy.pl \
    --table R12_TABLE \
    --artifact-family ZW3RK_ARTIFACT_FAMILY \
    --scope artifact+configuration+native+distribution+global-closure \
    --native-rows NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE \
    --distribution-rows DIST-BITGONG,DIST-KALXAS
USAGE
    exit 0;
  } else {
    fail("unknown option: $argument");
  }
}
defined($table) or fail("--table is required");
defined($artifact_family) or fail("--artifact-family is required");
defined($scope) or fail("--scope is required");
my $full_scope =
  $scope eq "artifact+configuration+native+distribution+global-closure";
$scope eq "artifact+configuration+global-closure" || $full_scope
  or fail("unsupported machine proof scope: $scope");
if ($full_scope) {
  defined($native_rows) or fail("--native-rows is required for the full proof scope");
  defined($distribution_rows)
    or fail("--distribution-rows is required for the full proof scope");
  $native_rows eq "NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE"
    or fail("native proof rows differ from the exact scope");
  $distribution_rows eq "DIST-BITGONG,DIST-KALXAS"
    or fail("distribution proof rows differ from the exact scope");
} elsif (defined($native_rows) || defined($distribution_rows)) {
  fail("native/distribution proof rows require the full proof scope");
}

sub slurp {
  my ($path, $label) = @_;
  open my $fh, "<:raw", $path or fail("cannot read $label: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $label: $!");
  defined($bytes) && $bytes =~ /\n\z/ && $bytes !~ /\n\n\z/
    or fail("$label must have exactly one final newline");
  $bytes !~ /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/
    && index($bytes, "\r") < 0
    or fail("$label contains a forbidden control byte");
  return $bytes;
}

my $family_bytes = slurp($artifact_family, "artifact family");
my @family_line = split /\n/, $family_bytes;
@family_line && shift(@family_line)
  eq "project\tartifact_id\tkind\tstatus\tacceptance_basis"
  or fail("artifact family header differs from the exact schema");
my %accepted_project;
my (%family_project, %family_artifact);
for my $line (@family_line) {
  my ($project, $artifact_id, $kind, $status, $basis, @extra) =
    split /\t/, $line, -1;
  !@extra
    && defined($basis)
    && $project =~ /\A[A-Za-z0-9][A-Za-z0-9.-]*\z/
    && $artifact_id =~ /\A[A-Za-z0-9][A-Za-z0-9.-]*\z/
    && $kind =~ /\A[A-Za-z0-9][A-Za-z0-9.-]*\z/
    && $status =~ /\A[A-Za-z0-9][A-Za-z0-9.-]*\z/
    && $basis =~ /\A[A-Za-z0-9][A-Za-z0-9+.-]*\z/
    or fail("artifact family row is malformed");
  !$family_project{$project}++ or fail("artifact family repeats project: $project");
  !$family_artifact{$artifact_id}++
    or fail("artifact family repeats artifact ID: $artifact_id");
  $accepted_project{$project} = $artifact_id if $status eq "accepted";
}

my $table_bytes = slurp($table, "R12 table");
my @table_line = split /\n/, $table_bytes;
my $header = join "\t", qw(
  id kind base_sha consumer_owner consumer_project consumer_path provider_project
  provider_symbol provider_source classification purpose artifact compatibility closure
  evidence remediation decision status
);
@table_line && shift(@table_line) eq $header
  or fail("R12 table header differs from the exact schema");
my %seen_id;
my @eligible;
my (%accepted_native, %accepted_distribution);
for my $line (@table_line) {
  my @field = split /\t/, $line, -1;
  @field == 18 or fail("R12 table row does not contain exactly 18 columns");
  my (
    $id,
    $kind,
    $base,
    $consumer_owner,
    $consumer_project,
    $consumer_path,
    $provider_project,
    $provider_symbol,
    $provider_source,
    $classification,
    $purpose,
    $artifact,
    $compatibility,
    $closure,
    $evidence,
    $remediation,
    $decision,
    $status,
  ) = @field;
  !$seen_id{$id}++ or fail("R12 table repeats row ID: $id");
  $base =~ /\A[0-9a-f]{40}\z/ or fail("R12 table contains a malformed base SHA");

  if ($kind eq "artifact") {
    next if $provider_project eq "node-app";
    next unless exists $accepted_project{$provider_project};
    (my $expected_id = uc($provider_project)) =~ tr/-/./;
    $expected_id = "ARTIFACT-$expected_id";
    next unless $id eq $expected_id;
    next unless $classification eq "proposed-supported";
    next unless $remediation eq "-" || $remediation eq "PKG-16B";
    next unless $provider_symbol eq "candidate-artifact";
    next unless $provider_source eq "$provider_project/build.gradle.kts";
    next unless $purpose eq "provider-artifact-budget";
    next unless $artifact
      eq "project::$accepted_project{$provider_project}\@0.0.1-SNAPSHOT";
    next unless $compatibility eq "lockstep-0.x";
    next unless $closure eq "api+runtime;resolved-not-machine-verified";
    next unless $decision eq "D-02A" && $status eq "BLOCKED-D06";
    push @eligible, $id;
    next;
  }

  if ($kind eq "configuration") {
    next unless $id =~ /\ACONFIG-[A-Z0-9][A-Z0-9.-]*\z/;
    next unless $classification eq "overapproximation";
    next unless $consumer_owner eq "kalxas"
      ? $remediation eq "PKG-16C"
      : $consumer_owner eq "bitgongjakso"
        ? $remediation eq "PKG-16D"
        : 0;
    next unless $provider_project eq "gradle";
    next unless $provider_symbol
      =~ /\A(?:compileClasspath|runtimeClasspath|annotationProcessor|test-family)\z/;
    next unless $consumer_project ne "-"
      && $consumer_path eq "$consumer_project/build.gradle.kts"
      && $provider_source eq "$consumer_project/build.gradle.kts";
    next unless $compatibility eq "lockstep-0.x";
    next unless $closure eq "declared-current;resolved-not-machine-verified";
    next unless $decision eq "D-02A" && $status eq "OVERAPPROXIMATION";
    push @eligible, $id;
    next;
  }

  if ($full_scope && $id =~ /\ANATIVE-(?:CRYPTO|NODE\.DIFFUSION|STORAGE)\z/) {
    my $valid =
      $id eq "NATIVE-CRYPTO"
        ? $kind eq "native"
          && $consumer_owner eq "kalxas+bitgongjakso"
          && $consumer_project eq "crypto-ffi-sodium"
          && $consumer_path eq "-"
          && $provider_project eq "crypto-ffi-sodium"
          && $provider_symbol eq "libsodium+blst+ed25519batch+libsecp256k1"
          && $provider_source eq "crypto-ffi-sodium/src/main/java"
          && $classification eq "required"
          && $purpose eq "native-runtime-closure-manual"
          && $artifact eq "project::crypto-ffi-sodium\@0.0.1-SNAPSHOT"
          && $compatibility eq "lockstep-0.x"
          && $closure eq "macos-aarch64+linux-x86_64+linux-aarch64"
          && $evidence
            eq "base-source-scan+flake-native-bundle+System.mapLibraryName+FFM+enable-native-access"
          && $remediation eq "PKG-16,PKG-16B"
          && $decision eq "D-02A"
          && $status eq "BLOCKED-D06"
        : $id eq "NATIVE-NODE.DIFFUSION"
          ? $kind eq "native"
            && $consumer_owner eq "bitgongjakso"
            && $consumer_project eq "node-diffusion"
            && $consumer_path eq "-"
            && $provider_project eq "node-diffusion"
            && $provider_symbol eq "macos-libproc+FFM"
            && $provider_source
              eq "node-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java"
            && $classification eq "required"
            && $purpose eq "native-runtime-closure-manual"
            && $artifact eq "project::node-diffusion\@0.0.1-SNAPSHOT"
            && $compatibility eq "lockstep-0.x"
            && $closure
              eq "macos-aarch64+macos-x86_64;linux-procfs-no-shared-library"
            && $evidence eq "base-source-scan+libproc+FFM+enable-native-access"
            && $remediation eq "PKG-16,PKG-16B"
            && $decision eq "D-02A"
            && $status eq "BLOCKED-D06"
          : $kind eq "native"
            && $consumer_owner eq "kalxas+bitgongjakso"
            && $consumer_project eq "storage"
            && $consumer_path eq "-"
            && $provider_project eq "storage"
            && $provider_symbol eq "FFM-mmap"
            && $provider_source eq "storage/src/main/java"
            && $classification eq "required"
            && $purpose eq "native-access-manual-no-shared-library"
            && $artifact eq "project::storage\@0.0.1-SNAPSHOT"
            && $compatibility eq "lockstep-0.x"
            && $closure eq "enable-native-access=ALL-UNNAMED"
            && $evidence eq "ADR-0008+ADR-0010"
            && $remediation eq "PKG-16"
            && $decision eq "D-02A"
            && $status eq "BLOCKED-D06";
    $valid
      or fail("R12 native row differs from the exact machine-proof contract: $id");
    $accepted_native{$id} = 1;
    push @eligible, $id;
    next;
  }

  if ($full_scope && $id =~ /\ADIST-(?:BITGONG|KALXAS)\z/) {
    my $valid =
      $id eq "DIST-BITGONG"
        ? $kind eq "distribution"
          && $consumer_owner eq "bitgongjakso"
          && $consumer_project
            eq "bean-wallet+node-ops-forge+node-ops-tools+relay-app+tx-fuzzer"
          && $consumer_path eq "-"
          && $provider_project eq "gradle"
          && $provider_symbol eq "application+installDist+JavaExec"
          && $provider_source eq "-"
          && $classification eq "overapproximation"
          && $purpose eq "inventory-not-path-sliced-closure"
          && $artifact eq "-"
          && $compatibility eq "lockstep-0.x"
          && $closure
            eq "runtimeClasspath+applicationDefaultJvmArgs+native-access"
          && $evidence eq "r12-committed-application-plugin-inventory"
          && $remediation eq "PKG-16D"
          && $decision eq "D-02A"
          && $status eq "OVERAPPROXIMATION"
        : $kind eq "distribution"
          && $consumer_owner eq "kalxas"
          && $consumer_project
            eq "bean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+sentry-validator"
          && $consumer_path eq "-"
          && $provider_project eq "gradle"
          && $provider_symbol eq "application+installDist+JavaExec"
          && $provider_source eq "-"
          && $classification eq "overapproximation"
          && $purpose eq "destination-closure-not-measured"
          && $artifact eq "-"
          && $compatibility eq "lockstep-0.x"
          && $closure
            eq "runtimeClasspath+applicationDefaultJvmArgs+native-access"
          && $evidence eq "r12-committed-application-plugin-inventory"
          && $remediation eq "PKG-16C"
          && $decision eq "D-02A"
          && $status eq "OVERAPPROXIMATION";
    $valid
      or fail("R12 distribution row differs from the exact machine-proof contract: $id");
    $accepted_distribution{$id} = 1;
    push @eligible, $id;
    next;
  }

  if ($id eq "CLOSURE-CURRENT") {
    next unless $kind eq "closure";
    next unless $consumer_owner eq "-"
      && $consumer_project eq "-"
      && $consumer_path eq "-";
    next unless $provider_project eq "gradle"
      && $provider_symbol eq "all-resolvable-configurations"
      && $provider_source eq "settings.gradle.kts";
    next unless $classification eq "overapproximation";
    next unless $purpose eq "declared-only-resolved-not-measured";
    next unless $artifact eq "-" && $compatibility eq "lockstep-0.x";
    next unless $remediation eq "PKG-16C,PKG-16D";
    next unless $decision eq "D-02A" && $status eq "OVERAPPROXIMATION";
    push @eligible, $id;
  }
}

if ($full_scope) {
  for my $id (qw(NATIVE-CRYPTO NATIVE-NODE.DIFFUSION NATIVE-STORAGE)) {
    $accepted_native{$id}
      or fail("R12 table omits exact machine-proven native row: $id");
  }
  for my $id (qw(DIST-BITGONG DIST-KALXAS)) {
    $accepted_distribution{$id}
      or fail("R12 table omits exact machine-proven distribution row: $id");
  }
}

print "$_\n" for sort @eligible;
