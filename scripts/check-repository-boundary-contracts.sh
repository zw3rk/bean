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
my $expected_semantics_tsv = <<'SEMANTICS';
API-JAVA-BITGONG-V0	source-api	zw3rk	repo:config/architecture/bean-supported-api.tsv	bitgongjakso	repo:bean-wallet	source:PKG-07R12:owner=zw3rk:predicate=d02b-api-accepted	D-02B	SOURCE-BLOCKED
API-JAVA-KALXAS-V0	source-api	zw3rk	repo:config/architecture/bean-supported-api.tsv	kalxas	repo:bean-index	source:PKG-07R12:owner=zw3rk:predicate=d02b-api-accepted	D-02B	SOURCE-BLOCKED
ARTIFACT-BOM-V0	source-artifact	zw3rk	repo:bean-platform	bitgongjakso	artifact:com.zw3rk.bean:bean-platform:cut	source:CUT-06:owner=zw3rk:predicate=immutable-artifact-family-accepted	D-02B	SOURCE-BLOCKED
ARTIFACT-NATIVE-RUNTIME-V0	source-artifact	zw3rk	repo:crypto-ffi-sodium	bitgongjakso	artifact:native-runtime-closure	source:landed	ADR-0041	SOURCE-READY
ARTIFACT-NIX-LOCK-V1	source-artifact	split-coordinator	repo:flake.lock	zw3rk	artifact:nix-development-inputs	source:landed	ADR-0041	SOURCE-READY
ARTIFACT-NODE-DISTRIBUTION-V1	source-artifact	zw3rk	repo:scripts/stage-local-node-distribution.sh	bitgongjakso	artifact:cardano-bean-node-distribution	source:landed	ADR-0041	SOURCE-READY
ARTIFACT-SENTRY-TAR-V1	source-artifact	kalxas	repo:.github/workflows/bean-sentry-release.yml	external	artifact:bean-sentry-release-tar	source:landed	D-05	SOURCE-READY
ARTIFACT-TEST-FIXTURES-V0	source-artifact	zw3rk	repo:testkit	kalxas	artifact:accepted-test-fixtures	source:CUT-06:owner=zw3rk:predicate=accepted-test-fixture-family	D-02B	SOURCE-BLOCKED
CLICKHOUSE-API-READER-V1	source-storage	kalxas	repo:cloud/sentry-api-cf/src/clickhouse.ts	external	http:kalxas-public-data-api	source:landed	D-01A	SOURCE-READY
CLICKHOUSE-INDEX-ANCHOR-V1	source-storage	kalxas	repo:bean-index/src/main/java/com/zw3rk/bean/index/anchor/ClickHouseAnchorSink.java	kalxas	repo:config/sentry-clickhouse/schema.sql	source:landed	D-01A	SOURCE-READY
CLICKHOUSE-INGEST-WRITER-V1	source-storage	kalxas	repo:sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/ClickHouseSink.java	kalxas	repo:config/sentry-clickhouse/schema.sql	source:landed	D-01A	SOURCE-READY
CLICKHOUSE-SCHEMA-V1	source-storage	kalxas	repo:config/sentry-clickhouse/schema.sql	kalxas	repo:cloud/sentry-api-cf/src/clickhouse.ts	source:landed	D-01A	SOURCE-READY
CONFIG-NODE-CLI-V1	source-config	zw3rk	repo:node-app	bitgongjakso	config:node-cli-env-and-flags	source:landed	D-01A	SOURCE-READY
CONFIG-RELAY-FLEET-V1	source-config	bitgongjakso	repo:cloud/relay-fly/fly.toml	bitgongjakso	repo:relay-app	source:landed	D-01A	SOURCE-READY
CONFIG-SENTRY-EXAMPLES-V1	source-config	kalxas	repo:config/sentry.properties.example	kalxas	repo:sentry-agent	source:landed	D-01A	SOURCE-READY
DEPLOY-COORDINATOR-CF-V1	deploy-surface	kalxas	repo:cloud/coordinator-cf/wrangler.toml	external	infra:cloudflare-coordinator-worker	deploy:PKG-12B:owner=kalxas:predicate=coordinator-canary-green	DEP-02	DEPLOY-BLOCKED
DEPLOY-EXTERNAL-INFRA-PINS-V1	deploy-infra	kalxas	repo:cloud/cf-terraform/providers.tf	external	infra:cloudflare-dns-rulesets	deploy:DEP-05:owner=kalxas:predicate=infra-plan-owner-approved	DEP-05	DEPLOY-BLOCKED
DEPLOY-zw3rk-ARTIFACTS-V0	deploy-surface	zw3rk	repo:config/architecture/zw3rk-artifact-family.tsv	bitgongjakso	artifact:durable-zw3rk-repository	deploy:CUT-06:owner=zw3rk:predicate=durable-artifact-location-approved	D-02B	DEPLOY-BLOCKED
DEPLOY-RELAY-FLY-V1	deploy-surface	bitgongjakso	repo:cloud/relay-fly/fly.toml	external	image:bean-relays	deploy:BDEP-02:owner=bitgongjakso:predicate=relay-canary-green	DEP-BDEP-02	DEPLOY-BLOCKED
DEPLOY-SENTRY-API-CF-V1	deploy-surface	kalxas	repo:cloud/sentry-api-cf/wrangler.toml	external	public:kalxas-api-worker	deploy:PKG-12C:owner=kalxas:predicate=api-canary-green	DEP-03	DEPLOY-BLOCKED
DEPLOY-SENTRY-FLY-V1	deploy-surface	kalxas	repo:cloud/sentry-fly/fly.toml	external	image:bean-sentry	deploy:PKG-12D:owner=kalxas:predicate=sentry-canary-green	DEP-01	DEPLOY-BLOCKED
zw3rk-HEALTH-V1	source-http	zw3rk	repo:node-app/src/main/java/com/zw3rk/bean/node/perf/MetricsServer.java	bitgongjakso	http:node-health	source:landed	D-01A	SOURCE-READY
zw3rk-LOG-V1	source-observability	zw3rk	repo:node-observability-api/src/main/java/com/zw3rk/bean/observability/jfr/BeanEventNames.java	bitgongjakso	public:node-log-events	source:landed	D-01A	SOURCE-READY
zw3rk-METRICS-V1	source-observability	zw3rk	repo:node-app/src/main/java/com/zw3rk/bean/node/perf/LiveMetrics.java	bitgongjakso	http:node-metrics	source:landed	D-01A	SOURCE-READY
LEDGER-CHECKPOINT-V1	source-storage	zw3rk	repo:ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerStateCheckpointCodec.java	kalxas	artifact:ledger-checkpoint-v1	source:landed	D-02A	SOURCE-READY
LEDGER-CONWAY-CBOR-V1	source-wire	zw3rk	repo:ledger-conway	bitgongjakso	wire:conway-block-tx-value-cbor	source:landed	D-02A	SOURCE-READY
PUBLIC-MCP-V1	source-http	kalxas	repo:cloud/sentry-api-cf/src/mcp.ts	external	http:mcp-endpoint	source:landed	D-01A	SOURCE-READY
PUBLIC-REST-V1	source-http	kalxas	repo:cloud/sentry-api-cf/src/rest.ts	external	http:public-rest-api	source:landed	D-01A	SOURCE-READY
PUBLIC-SSE-V1	source-http	kalxas	repo:cloud/sentry-api-cf/src/chain-hub-do.ts	external	http:public-sse-stream	source:landed	D-01A	SOURCE-READY
RELAY-FOLLOW-V1	source-api	zw3rk	repo:node-diffusion	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
RELAY-N2N-SERVER-V1	source-wire	zw3rk	repo:network-protocols	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
SENTRY-BLOOM-V1	source-wire	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/BloomFilter.java	kalxas	repo:cloud/coordinator-cf/src/bloom.ts	source:landed	D-06	SOURCE-READY
SENTRY-BODY-IDENTITY-V1	source-wire	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/RawObject.java	kalxas	repo:cloud/coordinator-cf/src/verify.ts	source:landed	D-06	SOURCE-READY
SENTRY-BODYKEYS-V1	source-wire	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/BodyKeys.java	kalxas	repo:cloud/coordinator-cf/src/worker.ts	source:landed	D-06	SOURCE-READY
SENTRY-CLAIM-V1	source-wire	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/ClaimCodec.java	kalxas	repo:cloud/coordinator-cf/src/claim.ts	source:landed	D-06	SOURCE-READY
SENTRY-EVENT-V2	source-wire	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/SentryEvent.java	kalxas	repo:sentry-ingest	source:landed	D-06	SOURCE-READY
SENTRY-INGEST-BATCH-V1	source-wire	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/IngestBatch.java	kalxas	repo:sentry-ingest	source:landed	D-06	SOURCE-READY
SENTRY-R2-KEY-V1	source-storage	kalxas	repo:sentry-event/src/main/java/com/zw3rk/bean/sentry/event/BodyKeys.java	external	infra:r2-raw-object-namespace	source:landed	D-06	SOURCE-READY
SENTRY-SPOOL-V1	source-storage	kalxas	repo:sentry-spool	kalxas	repo:sentry-ingest	source:landed	D-06	SOURCE-READY
WALLET-REST-CHAIN-V1	source-http	kalxas	repo:cloud/sentry-api-cf/src/chain-model.ts	bitgongjakso	repo:node-ops-forge	source:landed	D-07	SOURCE-READY
WALLET-REST-HANDLE-V1	source-http	kalxas	repo:bean-index	bitgongjakso	repo:bean-wallet	source:landed	D-07	SOURCE-READY
WALLET-REST-MATCHES-V1	source-http	kalxas	repo:bean-index	bitgongjakso	repo:bean-wallet	source:landed	D-07	SOURCE-READY
WIRE-MUX-SDU-V1	source-wire	zw3rk	repo:network-mux	bitgongjakso	repo:relay-runtime	source:landed	D-02A	SOURCE-READY
WIRE-N2C-SESSION-V1	source-wire	zw3rk	repo:network-protocols/src/main/java/com/zw3rk/bean/network/protocols/n2c/NodeToClientSession.java	bitgongjakso	repo:bean-wallet	source:landed	D-03	SOURCE-READY
WIRE-N2N-BLOCKFETCH-V1	source-wire	zw3rk	repo:network-protocols	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
WIRE-N2N-CHAINSYNC-V1	source-wire	zw3rk	repo:network-protocols	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
WIRE-N2N-HANDSHAKE-V1	source-wire	zw3rk	repo:network-protocols	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
WIRE-N2N-KEEPALIVE-V1	source-wire	zw3rk	repo:network-protocols	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
WIRE-N2N-TXSUBMISSION2-V1	source-wire	zw3rk	repo:network-protocols	bitgongjakso	repo:relay-runtime	source:landed	D-03	SOURCE-READY
SEMANTICS
my %expected_semantics;
for my $semantic_line (split(/\n/, $expected_semantics_tsv)) {
  my ($id, @semantic_field) = split(/\t/, $semantic_line, -1);
  die "duplicate embedded semantics for $id\n" if exists $expected_semantics{$id};
  die "malformed embedded semantics for $id\n" unless @semantic_field == 8;
  $expected_semantics{$id} = join("\t", @semantic_field);
}
die "embedded semantic scope does not match stable ID scope\n"
  unless keys(%expected_semantics) == keys(%required_id);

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
  my $absolute = "$root/$path";
  if ($tracked{$path}) {
    return -f $absolute && !-l $absolute;
  }
  return 0 unless -d $absolute && !-l $absolute;
  for my $tracked_path (@tracked) {
    return 1 if index($tracked_path, "$path/") == 0
      && -f "$root/$tracked_path" && !-l "$root/$tracked_path";
  }
  return 0;
}

sub validate_repo_path {
  my ($path, $line_number, $context) = @_;
  fail("$catalog_path:$line_number malformed repository path '$path' in $context")
    unless $path =~
      /\A[A-Za-z0-9._-]+(?:\/[A-Za-z0-9._-]+)*\z/;
  for my $component (split(/\//, $path)) {
    fail("$catalog_path:$line_number non-normalized repository path '$path' in $context")
      if $component eq "." || $component eq "..";
  }
  fail("$catalog_path:$line_number repository path is not tracked: $path")
    unless $tracked{$path}
      || grep { index($_, "$path/") == 0 } @tracked;
  fail("$catalog_path:$line_number repository path is absent from the current worktree: $path")
    unless tracked_reference_exists($path);
}

sub validate_repo_references {
  my ($value, $line_number) = @_;
  my $cursor = 0;
  while ((my $offset = index($value, "repo:", $cursor)) >= 0) {
    fail("$catalog_path:$line_number malformed repository token boundary in '$value'")
      if $offset > 0 && substr($value, $offset - 1, 1) !~ /\s/;
    my $tail = substr($value, $offset);
    $tail =~ /\A(\S+)/ or fail(
      "$catalog_path:$line_number malformed repository token in '$value'");
    my $token = $1;
    fail("$catalog_path:$line_number malformed repository token '$token'")
      unless $token =~
        /\Arepo:([A-Za-z0-9._-]+(?:\/[A-Za-z0-9._-]+)*)\z/;
    validate_repo_path($1, $line_number, "repository token");
    $cursor = $offset + length($token);
  }
}

sub validate_endpoint_token {
  my ($value, $line_number, $context) = @_;
  if ($value =~ /\Arepo:(.*)\z/s) {
    my $path = $1;
    fail("$catalog_path:$line_number malformed repository token '$value'")
      unless $path =~ /\A[A-Za-z0-9._-]+(?:\/[A-Za-z0-9._-]+)*\z/;
    validate_repo_path($path, $line_number, $context);
    return;
  }
  fail("$catalog_path:$line_number malformed typed $context token '$value'")
    unless $value =~
      /\A(?:symbol|wire|http|artifact|config|infra|image|public):[a-z0-9][a-z0-9._+\/-]*(?::[a-z0-9][a-z0-9._+-]*)*\z/;
}

sub validate_command_path {
  my ($path, $line_number) = @_;
  validate_repo_path($path, $line_number, "command");
  fail("$catalog_path:$line_number command repository path is not a regular current worktree file: $path")
    unless $tracked{$path} && -f "$root/$path" && !-l "$root/$path";
}

sub validate_command {
  my ($command, $line_number, $context) = @_;
  fail("$catalog_path:$line_number unsafe or malformed $context command '$command'")
    if $command =~ /[;&|`\x24<>\x5c]/ || $command =~ /\s{2,}/
      || $command =~ /\A\s|\s\z/;
  my @token = split(/ /, $command, -1);
  if ($token[0] eq "bash") {
    fail("$catalog_path:$line_number malformed bash $context command '$command'")
      unless @token == 2
        && $token[1] =~ /\A[A-Za-z0-9._-]+(?:\/[A-Za-z0-9._-]+)*[.]sh\z/;
    my $path = $token[1];
    fail("$catalog_path:$line_number command repository path is absent from the current worktree: $path")
      unless $tracked{$path} && -f "$root/$path" && !-l "$root/$path";
    validate_command_path($path, $line_number);
    return;
  }
  if ($token[0] eq "make") {
    fail("$catalog_path:$line_number malformed make $context command '$command'")
      unless @token == 2 && $token[1] =~ /\A[a-z0-9][a-z0-9-]*\z/;
    my $makefile = read_file("Makefile");
    fail("$catalog_path:$line_number make target is absent from current Makefile: $token[1]")
      unless $makefile =~ /^\Q$token[1]\E(?:\s[^:]*)?:/m;
    return;
  }
  if ($command eq "nix flake check --no-build"
      || $command eq "nix flake metadata --offline") {
    validate_command_path("flake.nix", $line_number);
    return;
  }
  if ($command =~
      /\Anix develop -c gradle --max-workers=1 :([a-z0-9][a-z0-9-]*):test(?: --tests [A-Za-z0-9_.]+\z|\z)/) {
    my $project = $1;
    validate_repo_path($project, $line_number, "Gradle project");
    fail("$catalog_path:$line_number Gradle project lacks a regular build file: $project")
      unless -f "$root/$project/build.gradle.kts"
        || -f "$root/$project/build.gradle";
    return;
  }
  if ($command =~
      /\Aterraform -chdir=([A-Za-z0-9._-]+(?:\/[A-Za-z0-9._-]+)*) validate\z/) {
    validate_repo_path($1, $line_number, "Terraform working directory");
    return;
  }
  fail("$catalog_path:$line_number unsupported or malformed $context command '$command'");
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
  validate_endpoint_token($provider_path, $line_number, "provider");
  validate_endpoint_token($consumer_path, $line_number, "consumer");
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
  for my $metadata (
    ["current identity", $identity],
    ["compatibility window", $window],
    ["baseline fixture/artifact", $baseline],
    ["migration/rollback", $migration],
  ) {
    fail("$catalog_path:$line_number malformed $metadata->[0] token '$metadata->[1]'")
      unless $metadata->[1] =~ /\A[A-Za-z0-9._+\/:-]+\z/;
  }
  if ($generator eq "manual-versioned") {
    # An explicit manual generator is a closed token, not an arbitrary command.
  } elsif ($generator =~ /\Arepo:/) {
    validate_endpoint_token($generator, $line_number, "generator");
  } else {
    fail("$catalog_path:$line_number malformed generator token '$generator'");
  }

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

  my $actual_semantics = join(
    "\t",
    $category,
    $provider_owner,
    $provider_path,
    $consumer_owner,
    $consumer_path,
    $gate,
    $decision,
    $status,
  );
  fail("$catalog_path:$line_number closed semantic mapping differs for $id")
    unless $actual_semantics eq $expected_semantics{$id};

  for my $value (@field) {
    validate_repo_references($value, $line_number);
  }
  validate_command($positive, $line_number, "positive-test");
  validate_command($negative, $line_number, "negative-test");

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
