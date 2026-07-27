#!/usr/bin/env perl
use strict;
use warnings;

sub fail {
  die "local-split-machine-proof-policy: $_[0]\n";
}

my ($table, $artifact_family, $scope);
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
  } elsif ($argument eq "-h" || $argument eq "--help") {
    print <<'USAGE';
Usage: local-split-machine-proof-policy.pl \
  --table R12_TABLE \
  --artifact-family ZW3RK_ARTIFACT_FAMILY \
  --scope artifact+configuration+global-closure
USAGE
    exit 0;
  } else {
    fail("unknown option: $argument");
  }
}
defined($table) or fail("--table is required");
defined($artifact_family) or fail("--artifact-family is required");
defined($scope) or fail("--scope is required");
$scope eq "artifact+configuration+global-closure"
  or fail("unsupported machine proof scope: $scope");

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

print "$_\n" for sort @eligible;
