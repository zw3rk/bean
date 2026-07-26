#!/usr/bin/env bash
# PKG-06B — validate the canonical runtime/API/wire repository-boundary contract catalog.
set -euo pipefail

usage() {
  cat <<'EOF'
usage: check-repository-boundary-contracts.sh [--require-source-ready] [REPOSITORY]

Validate the canonical PKG-06B contract inventory. Default mode permits explicitly blocked source
and deployment rows. --require-source-ready pins the catalog to HEAD and rejects every unresolved
hard-source row; deployment-only blockers remain visible but do not fail source readiness.

This checker inventories contracts. It does not accept D-02B, deploy, publish, or grant D-01B.
EOF
}

REQUIRE_SOURCE_READY=0
ROOT_ARG=
while (($#)); do
  case "$1" in
    --require-source-ready)
      REQUIRE_SOURCE_READY=1
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      printf 'repository contracts: unknown option: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
    *)
      if [[ -n "$ROOT_ARG" ]]; then
        printf 'repository contracts: only one repository argument is allowed\n' >&2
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

exec perl - "$ROOT" "$REQUIRE_SOURCE_READY" <<'PERL'
use strict;
use warnings;
use bytes;

use Digest::SHA qw(sha256_hex);

$| = 1;

my ($root, $require_source_ready) = @ARGV;
my $catalog_path = "config/architecture/repository-boundary-contracts.tsv";
my $header =
  "id\tcategory\tprovider_owner\tprovider_path\tconsumer_owner\tconsumer_path"
  . "\tcurrent_identity\tcompatibility_window\tbaseline_fixture_or_artifact"
  . "\tgenerator\tpositive_test\tnegative_test\tmigration_rollback"
  . "\tsource_or_deployment_gate\tdecision_id\tstatus";
my %valid_owner = map { $_ => 1 } qw(
  zw3rk bitgongjakso kalxas external split-coordinator
);
my %valid_category = map { $_ => 1 } qw(
  source-api
  source-artifact
  source-config
  source-http
  source-observability
  source-storage
  source-wire
  deploy-infra
  deploy-surface
);
my %valid_status = map { $_ => 1 } qw(
  SOURCE-READY SOURCE-BLOCKED DEPLOY-READY DEPLOY-BLOCKED
);
my @required_id = qw(
  API-JAVA-BITGONG-V0
  API-JAVA-KALXAS-V0
  ARTIFACT-BOM-V0
  ARTIFACT-NATIVE-RUNTIME-V0
  ARTIFACT-NIX-LOCK-V1
  ARTIFACT-NODE-DISTRIBUTION-V1
  ARTIFACT-SENTRY-TAR-V1
  ARTIFACT-TEST-FIXTURES-V0
  CLICKHOUSE-API-READER-V1
  CLICKHOUSE-INDEX-ANCHOR-V1
  CLICKHOUSE-INGEST-WRITER-V1
  CLICKHOUSE-SCHEMA-V1
  CONFIG-NODE-CLI-V1
  CONFIG-RELAY-FLEET-V1
  CONFIG-SENTRY-EXAMPLES-V1
  DEPLOY-COORDINATOR-CF-V1
  DEPLOY-EXTERNAL-INFRA-PINS-V1
  DEPLOY-zw3rk-ARTIFACTS-V0
  DEPLOY-RELAY-FLY-V1
  DEPLOY-SENTRY-API-CF-V1
  DEPLOY-SENTRY-FLY-V1
  zw3rk-HEALTH-V1
  zw3rk-LOG-V1
  zw3rk-METRICS-V1
  LEDGER-CHECKPOINT-V1
  LEDGER-CONWAY-CBOR-V1
  PUBLIC-MCP-V1
  PUBLIC-REST-V1
  PUBLIC-SSE-V1
  RELAY-FOLLOW-V1
  RELAY-N2N-SERVER-V1
  SENTRY-BLOOM-V1
  SENTRY-BODY-IDENTITY-V1
  SENTRY-BODYKEYS-V1
  SENTRY-CLAIM-V1
  SENTRY-EVENT-V2
  SENTRY-INGEST-BATCH-V1
  SENTRY-R2-KEY-V1
  SENTRY-SPOOL-V1
  WALLET-REST-CHAIN-V1
  WALLET-REST-HANDLE-V1
  WALLET-REST-MATCHES-V1
  WIRE-MUX-SDU-V1
  WIRE-N2C-SESSION-V1
  WIRE-N2N-BLOCKFETCH-V1
  WIRE-N2N-CHAINSYNC-V1
  WIRE-N2N-HANDSHAKE-V1
  WIRE-N2N-KEEPALIVE-V1
  WIRE-N2N-TXSUBMISSION2-V1
);
my %required_id = map { $_ => 1 } @required_id;

sub fail {
  print STDERR "repository contracts: $_[0]\n";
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

sub git_capture {
  my ($description, @argument) = @_;
  open my $fh, "-|", "git", "-C", $root, @argument
    or fail("$description: $!");
  binmode $fh, ":raw";
  local $/;
  my $bytes = <$fh>;
  close $fh or fail($description);
  return defined($bytes) ? $bytes : "";
}

my $tracked_bytes =
  git_capture("cannot enumerate tracked paths", "ls-files", "-z");
my @tracked = grep { $_ ne "" } split(/\0/, $tracked_bytes, -1);
my %tracked = map { $_ => 1 } @tracked;

sub tracked_reference_exists {
  my ($path) = @_;
  return 1 if $tracked{$path};
  for my $tracked_path (@tracked) {
    return 1 if index($tracked_path, "$path/") == 0;
  }
  return 0;
}

sub validate_repo_references {
  my ($value, $line_number) = @_;
  while ($value =~ /(?:^|[ ;])repo:([A-Za-z0-9_.\/-]+)/g) {
    my $path = $1;
    fail("$catalog_path:$line_number tracked repository reference is absent: $path")
      unless tracked_reference_exists($path);
  }
}

my $bytes = read_file($catalog_path);
fail("$catalog_path contains a literal C0 or DEL byte")
  if $bytes =~ /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/;
fail("$catalog_path contains CR bytes") if index($bytes, "\r") >= 0;
my @line = split(/\n/, $bytes, -1);
fail("$catalog_path lacks one final newline") unless pop(@line) eq "";
my $actual_header = shift @line;
fail("$catalog_path has malformed header")
  unless defined($actual_header) && $actual_header eq $header;

my %row;
my %status_count;
my %category_count;
my $previous;
my $line_number = 1;
for my $line (@line) {
  ++$line_number;
  fail("$catalog_path:$line_number contains a blank row") if $line eq "";
  my @field = split(/\t/, $line, -1);
  fail("$catalog_path:$line_number expected 16 fields, found " . scalar(@field))
    unless @field == 16;
  for my $index (0 .. $#field) {
    fail("$catalog_path:$line_number empty field " . ($index + 1))
      if $field[$index] eq "";
  }
  fail("$catalog_path:$line_number records are not in deterministic byte order")
    if defined($previous) && $line lt $previous;
  $previous = $line;

  my ($id, $category, $provider_owner, $provider_path, $consumer_owner,
      $consumer_path, $identity, $window, $baseline, $generator,
      $positive, $negative, $migration, $gate, $decision, $status) = @field;
  fail("$catalog_path:$line_number invalid stable contract ID '$id'")
    unless $id =~ /\A[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)+\z/;
  fail("$catalog_path:$line_number duplicate contract ID: $id")
    if exists $row{$id};
  fail("$catalog_path:$line_number contract ID is not in the closed PKG-06B scope: $id")
    unless $required_id{$id};
  fail("$catalog_path:$line_number invalid category '$category'")
    unless $valid_category{$category};
  fail("$catalog_path:$line_number invalid provider owner '$provider_owner'")
    unless $valid_owner{$provider_owner};
  fail("$catalog_path:$line_number invalid consumer owner '$consumer_owner'")
    unless $valid_owner{$consumer_owner};
  fail("$catalog_path:$line_number invalid status '$status'")
    unless $valid_status{$status};
  fail("$catalog_path:$line_number provider path lacks a typed prefix")
    unless $provider_path =~ /\A(?:repo|symbol|wire|http|artifact|config|infra|image|public):/;
  fail("$catalog_path:$line_number consumer path lacks a typed prefix")
    unless $consumer_path =~ /\A(?:repo|symbol|wire|http|artifact|config|infra|image|public):/;
  fail("$catalog_path:$line_number compatibility window is missing")
    if $window eq "-";
  fail("$catalog_path:$line_number baseline fixture/artifact is missing")
    if $baseline eq "-";
  fail("$catalog_path:$line_number generator is missing") if $generator eq "-";
  fail("$catalog_path:$line_number positive test is missing") if $positive eq "-";
  fail("$catalog_path:$line_number negative test is missing") if $negative eq "-";
  fail("$catalog_path:$line_number migration/rollback rule is missing")
    if $migration eq "-";
  fail("$catalog_path:$line_number decision ID is malformed")
    unless $decision =~ /\A(?:D-[0-9]{2}[A-Z]?|ADR-00(?:40|41)|DEP-[A-Z0-9-]+)\z/;

  if ($category =~ /\Adeploy-/) {
    fail("$catalog_path:$line_number deploy category requires DEPLOY status")
      unless $status =~ /\ADEPLOY-/;
  } else {
    fail("$catalog_path:$line_number source category requires SOURCE status")
      unless $status =~ /\ASOURCE-/;
  }
  if ($status eq "SOURCE-BLOCKED") {
    fail("$catalog_path:$line_number SOURCE-BLOCKED row requires "
        . "source:PRODUCER:owner=OWNER:predicate=PREDICATE")
      unless $gate =~
        /\Asource:[A-Z0-9-]+:owner=(?:zw3rk|bitgongjakso|kalxas|split-coordinator):predicate=[a-z0-9-]+\z/;
  } elsif ($status eq "DEPLOY-BLOCKED") {
    fail("$catalog_path:$line_number DEPLOY-BLOCKED row requires "
        . "deploy:PRODUCER:owner=OWNER:predicate=PREDICATE")
      unless $gate =~
        /\Adeploy:[A-Z0-9-]+:owner=(?:zw3rk|bitgongjakso|kalxas|split-coordinator):predicate=[a-z0-9-]+\z/;
  } elsif ($status eq "SOURCE-READY") {
    fail("$catalog_path:$line_number SOURCE-READY gate must be source:landed")
      unless $gate eq "source:landed";
  } elsif ($status eq "DEPLOY-READY") {
    fail("$catalog_path:$line_number DEPLOY-READY gate must be deploy:landed")
      unless $gate eq "deploy:landed";
  }

  for my $value (
    $provider_path, $consumer_path, $baseline, $generator, $positive, $negative
  ) {
    validate_repo_references($value, $line_number);
  }

  $row{$id} = {
    status => $status,
    category => $category,
    provider_owner => $provider_owner,
    consumer_owner => $consumer_owner,
  };
  ++$status_count{$status};
  ++$category_count{$category};
}

for my $id (@required_id) {
  fail("missing required contract ID: $id") unless exists $row{$id};
}
for my $category (sort keys %valid_category) {
  fail("PKG-06B scope has no row in category $category")
    unless $category_count{$category};
}
my %seen_owner;
for my $contract (values %row) {
  $seen_owner{$contract->{provider_owner}} = 1;
  $seen_owner{$contract->{consumer_owner}} = 1;
}
for my $owner (qw(zw3rk bitgongjakso kalxas external)) {
  fail("PKG-06B scope does not cover owner $owner") unless $seen_owner{$owner};
}

if ($require_source_ready) {
  my $head =
    git_capture("repository has no readable HEAD", "rev-parse", "--verify", "HEAD^{commit}");
  $head =~ s/\n\z//;
  my $committed = git_capture(
    "cannot read committed $catalog_path at HEAD",
    "cat-file", "blob", "$head:$catalog_path");
  fail("worktree $catalog_path differs from committed HEAD $head")
    unless $committed eq $bytes;
}

print "CATALOG\tsha256=" . sha256_hex($bytes)
  . "\trows=" . scalar(keys %row) . "\n";
print "SCOPE\tcontracts=" . scalar(keys %row)
  . "\tcategories=" . scalar(keys %category_count) . "\n";
for my $status (sort keys %valid_status) {
  print "STATUS\t$status\tcount=" . ($status_count{$status} // 0) . "\n";
}
for my $category (sort keys %category_count) {
  print "CATEGORY\t$category\tcount=$category_count{$category}\n";
}

my $source_blocked = $status_count{"SOURCE-BLOCKED"} // 0;
if ($require_source_ready && $source_blocked) {
  fail("--require-source-ready rejects $source_blocked unresolved "
      . "hard-source contracts");
}

print "PASS\tRepository-boundary contract catalog is complete"
  . " (inventory only; no D-02B/D-01B/deploy authority)\n";
PERL
