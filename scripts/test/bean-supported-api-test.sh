#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-bean-supported-api.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-supported-api-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

HEADER=$'id\tkind\tbase_sha\tconsumer_owner\tconsumer_project\tconsumer_path\tprovider_project\tprovider_symbol\tprovider_source\tclassification\tpurpose\tartifact\tcompatibility\tclosure\tevidence\tremediation\tdecision\tstatus'
BASE=1111111111111111111111111111111111111111

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local output=$2
  local expected=$3
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected' in: $output"
}

# Exercise the exact R12 distribution-policy expression embedded in the checker. Keeping this
# source-only makes Perl precedence regressions reproducible without the full census fixture.
perl - "$CHECKER" <<'PERL'
use strict;
use warnings;

my ($checker) = @ARGV;
open my $fh, "<:raw", $checker or die "FAIL: cannot read $checker: $!\n";
local $/;
my $source = <$fh>;
close $fh or die "FAIL: cannot close $checker: $!\n";
my $failure =
  'fail("distribution remediation differs from exact application inventory for $owner")';
my $failure_offset = index($source, $failure);
my $assignment = 'my $expected_remediation =';
my $assignment_offset =
  rindex(substr($source, 0, $failure_offset), $assignment);
my $expression_offset = $assignment_offset + length($assignment);
my $semicolon_offset = index($source, ";", $expression_offset);
die "FAIL: cannot extract exact R12 distribution-remediation expression\n"
  if $failure_offset < 0 || $assignment_offset < 0
    || $semicolon_offset < 0 || $semicolon_offset > $failure_offset;
my $expression =
  substr($source, $expression_offset, $semicolon_offset - $expression_offset);

sub remediation {
  my ($owner, @project) = @_;
  my %application = ($owner => { map { $_ => 1 } @project });
  my $value = eval $expression;
  die "FAIL: cannot evaluate exact R12 distribution-remediation expression: $@\n"
    if $@;
  return $value;
}

sub assert_remediation {
  my ($label, $expected, $owner, @project) = @_;
  my $actual = remediation($owner, @project);
  die "FAIL: $label: expected $expected, found $actual\n"
    unless $actual eq $expected;
}

assert_remediation(
  "Bitgong inventory without zw3rk applications",
  "PKG-16D", "bitgongjakso", qw(bean-wallet relay-app));
assert_remediation(
  "Bitgong inventory including node-app",
  "LEAN-05,PKG-16D", "bitgongjakso", qw(bean-wallet node-app));
assert_remediation(
  "Bitgong inventory including benchmark",
  "LEAN-05,PKG-16D", "bitgongjakso", qw(benchmark bean-wallet));
assert_remediation(
  "Kalxas inventory",
  "PKG-16C", "kalxas", qw(bean-index));
PERL

if [[ "${BEAN_SUPPORTED_API_DISTRIBUTION_PRECEDENCE_ONLY:-0}" == "1" ]]; then
  echo "PASS: bean supported API distribution precedence fixture"
  exit 0
fi

# Exercise the exact source-freshness policy used by the generated R12 native-row validator. This
# stays source-only: no class build is needed to distinguish runtime loaders from restricted JDK
# native access such as storage's FileChannel FFM mapping.
perl - "$CHECKER" "$ROOT" <<'PERL'
use strict;
use warnings;

my ($checker, $root) = @ARGV;
sub slurp {
  my ($path) = @_;
  open my $fh, "<:raw", $path or die "FAIL: cannot read $path: $!\n";
  local $/;
  my $bytes = <$fh>;
  close $fh or die "FAIL: cannot close $path: $!\n";
  return defined($bytes) ? $bytes : "";
}

my $checker_source = slurp($checker);
my ($policy_source) = $checker_source =~ m{
  ^[ ]*\#[ ]BEGIN[ ]R12[ ]native[ ]source-freshness[ ]policy\n
  (.*?)
  ^[ ]*\#[ ]END[ ]R12[ ]native[ ]source-freshness[ ]policy\n
}msx;
die "FAIL: cannot extract exact R12 native source-freshness policy\n"
  unless defined $policy_source;
eval $policy_source;
die "FAIL: cannot compile exact R12 native source-freshness policy: $@\n" if $@;
my $storage_current = __PACKAGE__->can("storage_native_access_current")
  or die "FAIL: R12 native policy lacks storage source/native-access detection\n";
my $row_current = __PACKAGE__->can("native_row_source_current")
  or die "FAIL: R12 native policy lacks row-aware source freshness\n";
my $project_required = __PACKAGE__->can("native_project_requires_row")
  or die "FAIL: R12 native policy lacks missing-row detection\n";

my $table = slurp("$root/config/architecture/bean-supported-api.tsv");
my @native_row;
for my $line (split(/\n/, $table)) {
  my @field = split(/\t/, $line, -1);
  next unless @field == 18 && $field[1] eq "native";
  push @native_row, {
    id => $field[0],
    provider_project => $field[6],
    purpose => $field[10],
  };
}
my $native_ids = join(",", sort map { $_->{id} } @native_row);
my $exact_native_ids =
  "NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE";
die "FAIL: R12 table native signature set differs: $native_ids\n"
  unless $native_ids eq $exact_native_ids;
my @signature_ids =
  $checker_source =~ /^[ ]*"((?:NATIVE-CRYPTO|NATIVE-NODE[.]DIFFUSION|NATIVE-STORAGE))"[ ]*=>/mg;
die "FAIL: R12 checker native signature set differs\n"
  unless join(",", sort @signature_ids) eq $exact_native_ids;
die "FAIL: R12 checker lost duplicate native-project rejection\n"
  unless index(
    $checker_source,
    'fail("duplicate native closure metadata for $row->{provider_project}")'
  ) >= 0;
die "FAIL: R12 checker no longer requires non-prohibited native providers\n"
  unless index(
    $checker_source,
    '&& $nonprohibited_project{$project};'
  ) >= 0;

my $storage_path =
  "storage/src/main/java/com/zw3rk/bean/storage/RawUtxoStore.java";
my %storage_source = ($storage_path => slurp("$root/$storage_path"));
my %storage_classification = ($storage_path => "zw3rk-retained");
my $storage_build = slurp("$root/storage/build.gradle.kts");
die "FAIL: current storage source/native-access evidence was not detected\n"
  unless $storage_current->(
    \%storage_source, \%storage_classification, $storage_build);

(my $no_map_source = $storage_source{$storage_path}) =~
  s/FileChannel[.]MapMode[.]READ_ONLY/FileChannel.MapMode.PRIVATE/;
my %storage_without_map = ($storage_path => $no_map_source);
die "FAIL: storage evidence accepted source without the exact read-only FFM map\n"
  if $storage_current->(
    \%storage_without_map, \%storage_classification, $storage_build);
(my $no_native_access = $storage_build) =~
  s/--enable-native-access=ALL-UNNAMED/--enable-native-access=drift/;
die "FAIL: storage evidence accepted a build without the exact native-access grant\n"
  if $storage_current->(
    \%storage_source, \%storage_classification, $no_native_access);
my %moved_storage_classification = ($storage_path => "kalxas-moved");
die "FAIL: storage evidence accepted a non-retained mapping source\n"
  if $storage_current->(
    \%storage_source, \%moved_storage_classification, $storage_build);

my %runtime_native = (
  "crypto-ffi-sodium" => 1,
  "node-diffusion" => 1,
);
my %restricted_native = (storage => 1);
for my $row (@native_row) {
  die "FAIL: current native row is stale under its exact source policy: $row->{id}\n"
    unless $row_current->($row, \%runtime_native, \%restricted_native);
}
my ($crypto_row) = grep { $_->{id} eq "NATIVE-CRYPTO" } @native_row;
my ($storage_row) = grep { $_->{id} eq "NATIVE-STORAGE" } @native_row;
my %no_runtime;
my %wrong_restricted = ("crypto-ffi-sodium" => 1);
die "FAIL: runtime-loader row accepted restricted-access evidence\n"
  if $row_current->($crypto_row, \%no_runtime, \%wrong_restricted);
my %wrong_runtime = (storage => 1);
my %no_restricted;
die "FAIL: storage row accepted runtime-loader evidence\n"
  if $row_current->($storage_row, \%wrong_runtime, \%no_restricted);
die "FAIL: storage source/native-access evidence does not require its row\n"
  unless $project_required->("storage", \%no_runtime, \%restricted_native);
die "FAIL: runtime native evidence does not require its row\n"
  unless $project_required->(
    "crypto-ffi-sodium", \%runtime_native, \%no_restricted);
die "FAIL: project without native evidence requires a row\n"
  if $project_required->("ghost", \%runtime_native, \%restricted_native);
PERL

if [[ "${BEAN_SUPPORTED_API_NATIVE_STALE_ONLY:-0}" == "1" ]]; then
  echo "PASS: bean supported API native stale-detection fixture"
  exit 0
fi

write_fixture() {
  local directory=$1
  mkdir -p "$directory"
  {
    printf '%s\n' "$HEADER"
    printf 'API-0001\ttype\t%s\tkalxas\tanalytics\tanalytics/src/main/java/k/Use.java\tcbor\tcom.zw3rk.bean.cbor.CborReader\tcbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java\tproposed-supported\tcbor-codec\tproject::cbor@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime\texplicit-import\t-\tD-02A\tPROPOSED\n' "$BASE"
    printf 'API-0002\ttype\t%s\tbitgongjakso\twallet\twallet/src/main/java/b/Use.java\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxsubmission/LocalTxSubmissionClient.java\tadapter-needed\tn2c-lifecycle-facade\tproject::network-protocols@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime\texplicit-import\tPKG-13A\tD-02A\tREMEDIATION-REQUIRED\n' "$BASE"
    printf 'META-BASE\tmeta\t%s\t-\t-\t-\t-\t-\t-\tproposal-only\tpinned-census\t-\tlockstep-0.x\t-\tfixture\tPKG-07B\tD-02A\tPROPOSED\n' "$BASE"
  } >"$directory/api.tsv"
  {
    printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
    printf 'bitgongjakso\twallet\twallet/src/main/java/b/Use.java\tproduction\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxsubmission/LocalTxSubmissionClient.java\texplicit-import\n'
    printf 'kalxas\tanalytics\tanalytics/src/main/java/k/Use.java\tproduction\tcbor\tcom.zw3rk.bean.cbor.CborReader\tcbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java\texplicit-import\n'
  } >"$directory/observations.tsv"
}

expect_failure() {
  local label=$1
  local expected=$2
  local table=$3
  local observations=$4
  local output
  if output=$(BEAN_SUPPORTED_API_TABLE="$table" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$observations" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    "$CHECKER" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
  assert_contains "$label authority" "$output" "AUTHORITY PROPOSES_D02B_NOT_ACCEPTED"
}

expect_r12_failure() {
  local label=$1
  local expected=$2
  local table=$3
  local observations=$4
  local output
  if output=$(BEAN_SUPPORTED_API_TABLE="$table" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$observations" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    "$CHECKER" --epoch R12 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
  assert_contains "$label authority" "$output" "AUTHORITY PROPOSES_D02B_NOT_ACCEPTED"
}

expect_source_closed_failure() {
  local label=$1
  local expected=$2
  local table=$3
  local observations=$4
  shift 4
  local output
  if output=$(BEAN_SUPPORTED_API_TABLE="$table" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$observations" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    "$CHECKER" --epoch R12 --require-source-closed "$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

resort_table() {
  local table=$1
  {
    head -n 1 "$table"
    tail -n +2 "$table" | LC_ALL=C sort
  } >"$table.sorted"
  mv "$table.sorted" "$table"
}

add_proposed_type() {
  local directory=$1
  local id=$2
  local owner=$3
  local consumer_project=$4
  local consumer_path=$5
  local provider_project=$6
  local provider_symbol=$7
  local provider_source=$8
  printf '%s\ttype\t%s\t%s\t%s\t%s\t%s\t%s\t%s\tproposed-supported\tfixture-policy-type\tproject::%s@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime\tfixture\t-\tD-02A\tPROPOSED\n' \
    "$id" "$BASE" "$owner" "$consumer_project" "$consumer_path" \
    "$provider_project" "$provider_symbol" "$provider_source" "$provider_project" \
    >>"$directory/api.tsv"
  resort_table "$directory/api.tsv"
  printf '%s\t%s\t%s\tproduction\t%s\t%s\t%s\tfixture\n' \
    "$owner" "$consumer_project" "$consumer_path" "$provider_project" \
    "$provider_symbol" "$provider_source" >>"$directory/observations.tsv"
}

add_internal_node_closure() {
  local directory=$1
  local id=$2
  local provider_symbol=$3
  local provider_source=$4
  printf '%s\tclosure\t%s\tzw3rk\tnode-diffusion\t%s\tnode-diffusion\t%s\t%s\tcurrent-closure\tapi-nested-internal\t-\tlockstep-0.x\tapi-only-jdeps-enforced\tnonpublic-generated-nested+jdeps-api-only-exact-class\t-\tD-02A\tPROPOSED\n' \
    "$id" "$BASE" "$provider_source" "$provider_symbol" "$provider_source" \
    >>"$directory/api.tsv"
  resort_table "$directory/api.tsv"
}

write_source_closed_fixture() {
  local directory=$1
  write_fixture "$directory"
  perl -ni -e 'print unless /^API-0002\t/' "$directory/api.tsv"
  perl -ni -e 'print unless /^bitgongjakso\twallet\t/' "$directory/observations.tsv"
  {
    printf 'ARTIFACT-CBOR\tartifact\t%s\tkalxas\tanalytics\t-\tcbor\tcandidate-artifact\tcbor/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::cbor@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\tPKG-16B\tD-02A\tBLOCKED-D06\n' \
      "$BASE"
    printf 'CLOSURE-CURRENT\tclosure\t%s\t-\t-\t-\tgradle\tall-resolvable-configurations\tsettings.gradle.kts\toverapproximation\tdeclared-only-resolved-not-measured\t-\tlockstep-0.x\tcompile+runtime+compileOnly+runtimeOnly+annotationProcessor+test+propertyTest+integrationTest\tsettings-sha256:1111111111111111111111111111111111111111111111111111111111111111;build-tree-sha256:2222222222222222222222222222222222222222222222222222222222222222\tPKG-16C,PKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
      "$BASE"
    printf 'CONFIG-ANALYTICS-COMPILECLASSPATH\tconfiguration\t%s\tkalxas\tanalytics\tanalytics/build.gradle.kts\tgradle\tcompileClasspath\tanalytics/build.gradle.kts\toverapproximation\tproduction-compile\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tbuild-script+java-conventions\tPKG-16C\tD-02A\tOVERAPPROXIMATION\n' \
      "$BASE"
    printf 'DIST-KALXAS\tdistribution\t%s\tkalxas\tanalytics\t-\tgradle\tapplication+installDist+JavaExec\t-\toverapproximation\tdestination-closure-not-measured\t-\tlockstep-0.x\truntimeClasspath+applicationDefaultJvmArgs+native-access\tr12-committed-application-plugin-inventory\tPKG-16C\tD-02A\tOVERAPPROXIMATION\n' \
      "$BASE"
    printf 'NATIVE-CRYPTO\tnative\t%s\tkalxas+bitgongjakso\tcrypto-ffi-sodium\t-\tcrypto-ffi-sodium\tlibsodium+blst+ed25519batch+libsecp256k1\tcrypto-ffi-sodium/src/main/java\trequired\tnative-runtime-closure-manual\tproject::crypto-ffi-sodium@0.0.1-SNAPSHOT\tlockstep-0.x\tmacos-aarch64+linux-x86_64+linux-aarch64\tbase-source-scan+flake-native-bundle+System.mapLibraryName+FFM+enable-native-access\tPKG-16,PKG-16B\tD-02A\tBLOCKED-D06\n' \
      "$BASE"
  } >>"$directory/api.tsv"
  resort_table "$directory/api.tsv"
}

write_fixture "$TMP/positive"
positive=$(BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER")
positive_again=$(BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER")
[[ "$positive" == "$positive_again" ]] || fail "fixture output is nondeterministic"
assert_contains "positive" "$positive" "types=2"
assert_contains "fixture test accounting" "$positive" \
  "fixture_test_observations_excluded=0"
assert_contains "positive authority" "$positive" "AUTHORITY PROPOSES_D02B_NOT_ACCEPTED"

BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="lode/handoff/unrelated-coordination.md" \
  "$CHECKER" >/dev/null

for materializer_history_map in \
  "config/architecture/bitgongjakso-history-filter.paths" \
  "config/architecture/kalxas-history-filter.paths"; do
  BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="$materializer_history_map" \
    "$CHECKER" >/dev/null
done

for cut04_non_census_path in \
  "architecture-tests/external-consumer-kalxas/build.gradle.kts" \
  "architecture-tests/external-consumer-bitgongjakso/src/main/java/kr/co/bitgongjakso/cut04/BitgongjaksoConsumerMain.java" \
  "bean-platform/build.gradle.kts" \
  "build.gradle.kts" \
  "buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts" \
  "cbor/build.gradle.kts" \
  "config/architecture/zw3rk-bean-retained.paths" \
  "config/architecture/module-layers.tsv" \
  "consensus/src/main/java/com/zw3rk/bean/consensus/LeaderElection.java" \
  "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java" \
  "network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java" \
  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java" \
  "node-diffusion/src/main/java/com/zw3rk/bean/node/NetworkTarget.java" \
  "plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcAst.java" \
  "settings.gradle.kts" \
  "storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java"; do
  BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="$cut04_non_census_path" \
    "$CHECKER" >/dev/null
done

for relevant_path in \
  "wallet/src/main/java/b/New.java" \
  "wallet/build.gradle.kts" \
  "buildSrc/src/main/kotlin/Dependencies.kt" \
  "config/architecture/unapproved-history-filter.paths" \
  "node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/EtaDiagnostics.java" \
  "config/architecture/bitgongjakso-extraction.paths"; do
  if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="$relevant_path" \
    "$CHECKER" 2>&1); then
    fail "census-relevant drift unexpectedly passed: $relevant_path"
  fi
  assert_contains "census-relevant drift" "$output" \
    "census-relevant drift from pinned base: $relevant_path"
done

MANIFEST_HEADER=$'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline'
PKG07R1_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07r1-supported-zw3rk-api-census-b753d2761.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR1_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07b-api-remediation-fanout-2b7b5ca21.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R2_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07r2-supported-zw3rk-api-census-381d1907e.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR2_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07b-api-remediation-fanout-8858195cc.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R3_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07r3-supported-zw3rk-api-census-c3a432a6d.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR3_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07b-api-remediation-fanout-b3acb8fae.md\t-\tsplit-coordinator\t-\t-\t-'
CHECKPOINT_MANIFEST_ROW=$'classify\tconditional\tliteral\tlode/reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md\t-\tsplit-coordinator\tPKG-06C\tsubject-owner-and-single-authoritative-source-recorded\tbefore-PKG-20K'
ADR0041_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/decisions/0041-local-three-repository-cut-contracts.md\t-\tsplit-coordinator\t-\t-\t-'
SPLIT_HANDOFF_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/handoff/2026-07-26-three-owner-full-local-split.md\t-\tsplit-coordinator\t-\t-\t-'
INVENTORY_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-authoritative-project-inventory.md\t-\tsplit-coordinator\t-\t-\t-'
INVENTORY_GENERATOR_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/generate-project-inventory.sh\t-\tsplit-coordinator\t-\t-\t-'
INVENTORY_TEST_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/test/project-inventory-test.sh\t-\tsplit-coordinator\t-\t-\t-'
D02B_V1_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-d02b-immutable-ledger-value-v1-a6a16b388.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R4_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r4-supported-zw3rk-api-census-1df6d5fb0.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR4_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r4-1df6d5fb0.md\t-\tsplit-coordinator\t-\t-\t-'
R4_REFRESH_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/refresh-bean-supported-api.sh\t-\tsplit-coordinator\t-\t-\t-'
PKG07R5_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r5-supported-zw3rk-api-census-ee8ae316b.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR5_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r5-ee8ae316b.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R6_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r6-supported-zw3rk-api-census-37f896dd3.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR6_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r6-37f896dd3.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R7_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r7-supported-zw3rk-api-census-5e2169f07.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR7_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r7-5e2169f07.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R8_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r8-supported-zw3rk-api-census-4a764d1f0.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR8_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r8-4a764d1f0.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R9_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r9-supported-zw3rk-api-census-5272650c8.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR9_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r9-5272650c8.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07R10_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md\t-\tsplit-coordinator\t-\t-\t-'
PKG07BR10_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-pkg-07b-api-remediation-fanout-r10-046d173cf.md\t-\tsplit-coordinator\t-\t-\t-'
CUT_MATERIALIZER_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/cut-materializer.pl\t-\tsplit-coordinator\t-\t-\t-'
CHECK_HISTORY_MAPS_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/check-cut-history-maps.sh\t-\tsplit-coordinator\t-\t-\t-'
FILTER_BITGONG_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/filter-bitgongjakso-history.sh\t-\tsplit-coordinator\t-\t-\t-'
FILTER_KALXAS_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/filter-kalxas-history.sh\t-\tsplit-coordinator\t-\t-\t-'
FILTER_THREE_OWNER_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/filter-three-owner-history.sh\t-\tsplit-coordinator\t-\t-\t-'
GENERATE_HISTORY_MAP_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/generate-cut-history-map.sh\t-\tsplit-coordinator\t-\t-\t-'
MATERIALIZE_BITGONG_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/materialize-bitgongjakso-rehearsal.sh\t-\tsplit-coordinator\t-\t-\t-'
MATERIALIZE_ZW3RK_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/materialize-zw3rk-rehearsal.sh\t-\tsplit-coordinator\t-\t-\t-'
MATERIALIZE_KALXAS_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/materialize-kalxas-rehearsal.sh\t-\tsplit-coordinator\t-\t-\t-'
MATERIALIZE_THREE_OWNER_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/materialize-three-owner-rehearsal.sh\t-\tsplit-coordinator\t-\t-\t-'
RESOLVE_CUT_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/architecture/resolve-three-owner-cut.sh\t-\tsplit-coordinator\t-\t-\t-'
CUT_HISTORY_TEST_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/test/cut-history-filter-test.sh\t-\tsplit-coordinator\t-\t-\t-'
CUT_MATERIALIZER_FIXTURE_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/test/cut-materializer-fixture.sh\t-\tsplit-coordinator\t-\t-\t-'
CUT_MATERIALIZER_TEST_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tscripts/test/cut-materializer-test.sh\t-\tsplit-coordinator\t-\t-\t-'
PRIOR_MANIFEST_ADDITIONS=(
  "$PKG07BR3_MANIFEST_ROW"
  "$CHECKPOINT_MANIFEST_ROW"
  "$ADR0041_MANIFEST_ROW"
  "$SPLIT_HANDOFF_MANIFEST_ROW"
  "$INVENTORY_MANIFEST_ROW"
  "$INVENTORY_GENERATOR_MANIFEST_ROW"
  "$INVENTORY_TEST_MANIFEST_ROW"
  "$D02B_V1_MANIFEST_ROW"
  "$PKG07BR4_MANIFEST_ROW"
  "$PKG07R4_MANIFEST_ROW"
  "$R4_REFRESH_MANIFEST_ROW"
)
R5_CUT04_MANIFEST_ADDITIONS=(
  "$PKG07BR5_MANIFEST_ROW"
  "$PKG07R5_MANIFEST_ROW"
  "$CUT_MATERIALIZER_MANIFEST_ROW"
  "$CHECK_HISTORY_MAPS_MANIFEST_ROW"
  "$FILTER_BITGONG_MANIFEST_ROW"
  "$FILTER_KALXAS_MANIFEST_ROW"
  "$FILTER_THREE_OWNER_MANIFEST_ROW"
  "$GENERATE_HISTORY_MAP_MANIFEST_ROW"
  "$MATERIALIZE_BITGONG_MANIFEST_ROW"
  "$MATERIALIZE_ZW3RK_MANIFEST_ROW"
  "$MATERIALIZE_KALXAS_MANIFEST_ROW"
  "$MATERIALIZE_THREE_OWNER_MANIFEST_ROW"
  "$RESOLVE_CUT_MANIFEST_ROW"
  "$CUT_HISTORY_TEST_MANIFEST_ROW"
  "$CUT_MATERIALIZER_FIXTURE_MANIFEST_ROW"
  "$CUT_MATERIALIZER_TEST_MANIFEST_ROW"
  $'classify\tgenerated/shared-contract\tliteral\tlode/handoff/2026-07-26-cut04-local-artifact-production.md\t-\tsplit-coordinator\t-\t-\t-'
  $'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-26-cut04-local-artifact-production.md\t-\tsplit-coordinator\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/check-external-consumer-fixtures.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/check-local-artifact-publication.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/generate-local-artifact-evidence.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/materialize-external-consumer-verification.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/run-external-consumer-bitgongjakso.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/run-external-consumer-kalxas.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/run-external-consumer.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/stage-local-artifact-repository.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/test/external-consumer-fixtures-test.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/test/local-artifact-publication-test.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/test/local-artifact-staging-test.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\tliteral\tscripts/verify-local-artifact-repository.sh\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\ttree\tarchitecture-tests\t-\tzw3rk\t-\t-\t-'
  $'classify\tzw3rk-retained\ttree\tbean-platform\t-\tzw3rk\t-\t-\t-'
)
APPROVED_MANIFEST_ADDITIONS=(
  "$PKG07BR10_MANIFEST_ROW"
  "$PKG07R10_MANIFEST_ROW"
)
{
  printf '%s\n' "$MANIFEST_HEADER"
  {
    printf 'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-23-pkg-07-supported-zw3rk-api-census-6ed2bc236.md\t-\tsplit-coordinator\t-\t-\t-\n'
    printf '%s\n' "$PKG07R1_MANIFEST_ROW"
    printf '%s\n' "$PKG07BR1_MANIFEST_ROW"
    printf '%s\n' "$PKG07R2_MANIFEST_ROW"
    printf '%s\n' "$PKG07BR2_MANIFEST_ROW"
    printf '%s\n' "$PKG07R3_MANIFEST_ROW"
    printf '%s\n' "${PRIOR_MANIFEST_ADDITIONS[@]}"
    printf '%s\n' "${R5_CUT04_MANIFEST_ADDITIONS[@]}"
    printf '%s\n' "$PKG07BR6_MANIFEST_ROW"
    printf '%s\n' "$PKG07R6_MANIFEST_ROW"
    printf '%s\n' "$PKG07BR7_MANIFEST_ROW"
    printf '%s\n' "$PKG07R7_MANIFEST_ROW"
    printf '%s\n' "$PKG07BR8_MANIFEST_ROW"
    printf '%s\n' "$PKG07R8_MANIFEST_ROW"
    printf '%s\n' "$PKG07BR9_MANIFEST_ROW"
    printf '%s\n' "$PKG07R9_MANIFEST_ROW"
    printf 'classify\tgenerated/shared-contract\tliteral\tscripts/check-bean-supported-api.sh\t-\tsplit-coordinator\t-\t-\t-\n'
    printf 'classify\tgenerated/shared-contract\tliteral\tscripts/test/bean-supported-api-test.sh\t-\tsplit-coordinator\t-\t-\t-\n'
    printf 'classify\tzw3rk-retained\ttree\tcbor\t-\tzw3rk\t-\t-\t-\n'
  } | LC_ALL=C sort
} >"$TMP/universal-base.paths"

write_manifest_from_base() {
  local output=$1
  shift
  {
    printf '%s\n' "$MANIFEST_HEADER"
    {
      tail -n +2 "$TMP/universal-base.paths"
      for row in "$@"; do
        printf '%s\n' "$row"
      done
    } | LC_ALL=C sort
  } >"$output"
}

expect_manifest_failure_from_base() {
  local label=$1
  local base=$2
  local current=$3
  local output
  if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
    BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="config/architecture/kalxas-extraction.paths" \
    BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_BASE="$base" \
    BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_CURRENT="$current" \
    "$CHECKER" 2>&1); then
    fail "$label passed"
  fi
  assert_contains "$label" "$output" \
    "delta is not the exact approved R10 report rows"
}

expect_manifest_failure() {
  expect_manifest_failure_from_base "$1" "$TMP/universal-base.paths" "$2"
}

write_manifest_from_base "$TMP/universal-current.paths" "${APPROVED_MANIFEST_ADDITIONS[@]}"
BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="config/architecture/kalxas-extraction.paths" \
  BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_BASE="$TMP/universal-base.paths" \
  BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_CURRENT="$TMP/universal-current.paths" \
  "$CHECKER" >/dev/null

# A later census starts from a committed evidence tree where the exact report rows already exist.
# Reapplying the same epoch additions must be idempotent rather than demanding duplicate rows.
BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  BEAN_SUPPORTED_API_FIXTURE_CHANGED_PATHS="config/architecture/kalxas-extraction.paths" \
  BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_BASE="$TMP/universal-current.paths" \
BEAN_SUPPORTED_API_FIXTURE_UNIVERSAL_CURRENT="$TMP/universal-current.paths" \
  "$CHECKER" >/dev/null

write_manifest_from_base "$TMP/universal-preaccepted-duplicate.paths" \
  "${APPROVED_MANIFEST_ADDITIONS[@]}" "${APPROVED_MANIFEST_ADDITIONS[0]}"
expect_manifest_failure_from_base \
  "duplicate preaccepted universal-manifest report row" \
  "$TMP/universal-preaccepted-duplicate.paths" \
  "$TMP/universal-preaccepted-duplicate.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-preaccepted-conflict.paths"
perl -0pi -e \
  's#(pkg-07r10-supported-zw3rk-api-census-046d173cf[.]md\t-\t)split-coordinator#$1zw3rk#' \
  "$TMP/universal-preaccepted-conflict.paths"
expect_manifest_failure_from_base \
  "conflicting preaccepted universal-manifest report row" \
  "$TMP/universal-preaccepted-conflict.paths" \
  "$TMP/universal-preaccepted-conflict.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-malformed.paths"
printf 'malformed\tmanifest\trow\n' >>"$TMP/universal-malformed.paths"
expect_manifest_failure "malformed universal-manifest row" \
  "$TMP/universal-malformed.paths"

expect_manifest_failure "missing all approved universal-manifest additions" \
  "$TMP/universal-base.paths"

manifest_case=0
for omitted in "${APPROVED_MANIFEST_ADDITIONS[@]}"; do
  ((manifest_case += 1))
  remaining=()
  for row in "${APPROVED_MANIFEST_ADDITIONS[@]}"; do
    [[ "$row" == "$omitted" ]] || remaining+=("$row")
  done
  write_manifest_from_base "$TMP/universal-missing-$manifest_case.paths" "${remaining[@]}"
  expect_manifest_failure "missing approved universal-manifest addition $manifest_case" \
    "$TMP/universal-missing-$manifest_case.paths"
done

UNEXPECTED_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tunexpected.txt\t-\tsplit-coordinator\t-\t-\t-'
write_manifest_from_base "$TMP/universal-unexpected.paths" \
  "${APPROVED_MANIFEST_ADDITIONS[@]}" "$UNEXPECTED_MANIFEST_ROW"
expect_manifest_failure "unexpected universal-manifest delta" \
  "$TMP/universal-unexpected.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-census.paths"
perl -0pi -e \
  's/pkg-07r3-supported-zw3rk-api-census-c3a432a6d[.]md/pkg-07r3-supported-zw3rk-api-census-WRONG.md/' \
  "$TMP/universal-mutated-census.paths"
expect_manifest_failure "mutated census universal-manifest addition" \
  "$TMP/universal-mutated-census.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-fanout.paths"
perl -0pi -e \
  's/pkg-07b-api-remediation-fanout-b3acb8fae[.]md/pkg-07b-api-remediation-fanout-WRONG.md/' \
  "$TMP/universal-mutated-fanout.paths"
expect_manifest_failure "mutated fanout universal-manifest addition" \
  "$TMP/universal-mutated-fanout.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-checkpoint.paths"
perl -0pi -e \
  's/repository-boundary-post-consumer-r3-checkpoint[.]md/repository-boundary-post-consumer-r3-WRONG.md/' \
  "$TMP/universal-mutated-checkpoint.paths"
expect_manifest_failure "mutated checkpoint universal-manifest addition" \
  "$TMP/universal-mutated-checkpoint.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-adr0041.paths"
perl -0pi -e \
  's/0041-local-three-repository-cut-contracts[.]md/0041-local-three-repository-cut-contracts-WRONG.md/' \
  "$TMP/universal-mutated-adr0041.paths"
expect_manifest_failure "mutated ADR-0041 universal-manifest addition" \
  "$TMP/universal-mutated-adr0041.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-handoff.paths"
perl -0pi -e \
  's/2026-07-26-three-owner-full-local-split[.]md/2026-07-26-three-owner-full-local-split-WRONG.md/' \
  "$TMP/universal-mutated-handoff.paths"
expect_manifest_failure "mutated split handoff universal-manifest addition" \
  "$TMP/universal-mutated-handoff.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-inventory.paths"
perl -0pi -e \
  's/2026-07-26-authoritative-project-inventory[.]md/2026-07-26-authoritative-project-inventory-WRONG.md/' \
  "$TMP/universal-mutated-inventory.paths"
expect_manifest_failure "mutated inventory universal-manifest addition" \
  "$TMP/universal-mutated-inventory.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-inventory-generator.paths"
perl -0pi -e \
  's/generate-project-inventory[.]sh/generate-project-inventory-WRONG.sh/' \
  "$TMP/universal-mutated-inventory-generator.paths"
expect_manifest_failure "mutated inventory generator universal-manifest addition" \
  "$TMP/universal-mutated-inventory-generator.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-inventory-test.paths"
perl -0pi -e \
  's/project-inventory-test[.]sh/project-inventory-test-WRONG.sh/' \
  "$TMP/universal-mutated-inventory-test.paths"
expect_manifest_failure "mutated inventory test universal-manifest addition" \
  "$TMP/universal-mutated-inventory-test.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-d02b-v1.paths"
perl -0pi -e \
  's/d02b-immutable-ledger-value-v1-a6a16b388[.]md/d02b-immutable-ledger-value-v1-WRONG.md/' \
  "$TMP/universal-mutated-d02b-v1.paths"
expect_manifest_failure "mutated D02B V1 universal-manifest addition" \
  "$TMP/universal-mutated-d02b-v1.paths"

manifest_case=0
for duplicate in "${APPROVED_MANIFEST_ADDITIONS[@]}"; do
  ((manifest_case += 1))
  write_manifest_from_base "$TMP/universal-duplicate-$manifest_case.paths" \
    "${APPROVED_MANIFEST_ADDITIONS[@]}" "$duplicate"
  expect_manifest_failure "duplicate approved universal-manifest addition $manifest_case" \
    "$TMP/universal-duplicate-$manifest_case.paths"
done

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-r2-census.paths"
perl -0pi -e \
  's/pkg-07r2-supported-zw3rk-api-census-381d1907e[.]md/pkg-07r2-supported-zw3rk-api-census-WRONG.md/' \
  "$TMP/universal-mutated-r2-census.paths"
expect_manifest_failure "mutated historical R2 census universal-manifest row" \
  "$TMP/universal-mutated-r2-census.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-r2-fanout.paths"
perl -0pi -e \
  's/pkg-07b-api-remediation-fanout-8858195cc[.]md/pkg-07b-api-remediation-fanout-WRONG.md/' \
  "$TMP/universal-mutated-r2-fanout.paths"
expect_manifest_failure "mutated historical R2 fanout universal-manifest row" \
  "$TMP/universal-mutated-r2-fanout.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-mutated-historical.paths"
perl -0pi -e \
  's/pkg-07r1-supported-zw3rk-api-census-b753d2761[.]md/pkg-07r1-supported-zw3rk-api-census-WRONG.md/' \
  "$TMP/universal-mutated-historical.paths"
expect_manifest_failure "mutated historical universal-manifest row" \
  "$TMP/universal-mutated-historical.paths"

cp "$TMP/universal-current.paths" "$TMP/universal-cr.paths"
perl -0pi -e 's/\n/\r/' "$TMP/universal-cr.paths"
expect_manifest_failure "universal manifest with bare CR bytes" \
  "$TMP/universal-cr.paths"

perl -0pe 's/\n/\r\n/g' "$TMP/universal-current.paths" \
  >"$TMP/universal-crlf.paths"
expect_manifest_failure "universal manifest with CR bytes" \
  "$TMP/universal-crlf.paths"

perl -0pe 's/\n\z//' "$TMP/universal-current.paths" >"$TMP/universal-missing-lf.paths"
expect_manifest_failure "universal manifest without final LF" \
  "$TMP/universal-missing-lf.paths"

if BEAN_SUPPORTED_API_TABLE="$TMP/positive/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/positive/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  "$CHECKER" --require-remediated >"$TMP/remediated.out" 2>&1; then
  fail "--require-remediated unexpectedly accepted adapter work"
fi
assert_contains "remediated authority" "$(<"$TMP/remediated.out")" \
  "NOT_D02B_NOT_PUBLICATION_AUTHORITY"

write_source_closed_fixture "$TMP/source-closed"
source_closed=$(BEAN_SUPPORTED_API_TABLE="$TMP/source-closed/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/source-closed/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  "$CHECKER" --epoch R12 --require-source-closed)
assert_contains "source-closed status" "$source_closed" "STATUS SOURCE_CLOSED"
assert_contains "source-closed counts" "$source_closed" \
  "source_remediation_rows=0 evidence_deferred_rows=5 unexpected_non_source_rows=0"
assert_contains "source-closed evidence counts" "$source_closed" \
  "evidence_deferrals artifact=1 native=1 configuration=1 distribution=1 closure-current=1"
assert_contains "source-closed evidence status" "$source_closed" \
  "EVIDENCE_STATUS DEFERRED_NOT_EVALUATED"
assert_contains "source-closed D02B authority" "$source_closed" \
  "NOT_D02B_NOT_PUBLICATION_AUTHORITY"
assert_contains "source-closed cut authority" "$source_closed" \
  "NOT_EVIDENCE_NOT_CUT_AUTHORITY"

expect_source_closed_failure "source-closed is R12-only" \
  "--require-source-closed requires --epoch R12" \
  "$TMP/source-closed/api.tsv" "$TMP/source-closed/observations.tsv" --epoch R10
expect_source_closed_failure "source-closed and remediated are exclusive" \
  "--require-source-closed cannot be combined with --require-remediated" \
  "$TMP/source-closed/api.tsv" "$TMP/source-closed/observations.tsv" \
  --require-remediated
expect_source_closed_failure "source-closed cannot emit observations" \
  "--require-source-closed validates only the normal frozen table" \
  "$TMP/source-closed/api.tsv" "$TMP/source-closed/observations.tsv" \
  --emit-observations
expect_source_closed_failure "source-closed cannot select an observation base" \
  "--require-source-closed validates only the normal frozen table" \
  "$TMP/source-closed/api.tsv" "$TMP/source-closed/observations.tsv" \
  --emit-observations --observations-base HEAD
expect_source_closed_failure "source-closed cannot validate generated output" \
  "--require-source-closed validates only the normal frozen table" \
  "$TMP/source-closed/api.tsv" "$TMP/source-closed/observations.tsv" \
  --validate-generated "$TMP/source-closed/generated.paths"

cp -R "$TMP/source-closed" "$TMP/source-closed-type-red"
sed -n '/^API-0002\t/p' "$TMP/positive/api.tsv" \
  >>"$TMP/source-closed-type-red/api.tsv"
sed -n '/^bitgongjakso\twallet\t/p' "$TMP/positive/observations.tsv" \
  >>"$TMP/source-closed-type-red/observations.tsv"
resort_table "$TMP/source-closed-type-red/api.tsv"
expect_source_closed_failure "source-closed rejects type remediation" \
  "--require-source-closed: 1 kind=type remediation rows remain" \
  "$TMP/source-closed-type-red/api.tsv" \
  "$TMP/source-closed-type-red/observations.tsv"

cp -R "$TMP/source-closed" "$TMP/source-closed-artifact-shape"
perl -0pi -e \
  's/ARTIFACT-CBOR\tartifact\t/ARTIFACT-CBOR\tservice\t/' \
  "$TMP/source-closed-artifact-shape/api.tsv"
expect_source_closed_failure "source-closed rejects artifact-shaped service deferral" \
  "--require-source-closed: 1 unexpected non-source rows remain" \
  "$TMP/source-closed-artifact-shape/api.tsv" \
  "$TMP/source-closed-artifact-shape/observations.tsv"

cp -R "$TMP/source-closed" "$TMP/source-closed-native-shape"
perl -0pi -e \
  's/^(NATIVE-CRYPTO\t.*\t)BLOCKED-D06$/${1}REMEDIATION-REQUIRED/m' \
  "$TMP/source-closed-native-shape/api.tsv"
expect_source_closed_failure "source-closed rejects non-deferred native red" \
  "--require-source-closed: 1 unexpected non-source rows remain" \
  "$TMP/source-closed-native-shape/api.tsv" \
  "$TMP/source-closed-native-shape/observations.tsv"

cp -R "$TMP/source-closed" "$TMP/source-closed-config-shape"
perl -0pi -e \
  's/^(CONFIG-ANALYTICS-COMPILECLASSPATH\t.*\t)OVERAPPROXIMATION$/${1}BLOCKED-D04B/m' \
  "$TMP/source-closed-config-shape/api.tsv"
expect_source_closed_failure "source-closed rejects blocked configuration deferral" \
  "--require-source-closed: 1 unexpected non-source rows remain" \
  "$TMP/source-closed-config-shape/api.tsv" \
  "$TMP/source-closed-config-shape/observations.tsv"

cp -R "$TMP/source-closed" "$TMP/source-closed-distribution-shape"
perl -0pi -e \
  's/^(DIST-KALXAS\t.*\t)OVERAPPROXIMATION$/${1}BLOCKED-D04B/m' \
  "$TMP/source-closed-distribution-shape/api.tsv"
expect_source_closed_failure "source-closed rejects blocked distribution deferral" \
  "--require-source-closed: 1 unexpected non-source rows remain" \
  "$TMP/source-closed-distribution-shape/api.tsv" \
  "$TMP/source-closed-distribution-shape/observations.tsv"

cp -R "$TMP/source-closed" "$TMP/source-closed-closure-shape"
perl -0pi -e \
  's/^(CLOSURE-CURRENT\t.*\t)OVERAPPROXIMATION$/${1}BLOCKED-D04B/m' \
  "$TMP/source-closed-closure-shape/api.tsv"
expect_source_closed_failure "source-closed rejects blocked global closure deferral" \
  "--require-source-closed: 1 unexpected non-source rows remain" \
  "$TMP/source-closed-closure-shape/api.tsv" \
  "$TMP/source-closed-closure-shape/observations.tsv"

expect_source_closed_field_mutation() {
  local label=$1
  local directory=$2
  local row_id=$3
  local field=$4
  local value=$5
  local expected=${6:---require-source-closed: 1 unexpected non-source rows remain}
  cp -R "$TMP/source-closed" "$TMP/$directory"
  awk -F '\t' -v OFS='\t' -v row_id="$row_id" -v field="$field" -v value="$value" '
    $1 == row_id { $field = value }
    { print }
  ' "$TMP/$directory/api.tsv" >"$TMP/$directory/api.tsv.mutated"
  mv "$TMP/$directory/api.tsv.mutated" "$TMP/$directory/api.tsv"
  resort_table "$TMP/$directory/api.tsv"
  expect_source_closed_failure "$label" "$expected" \
    "$TMP/$directory/api.tsv" "$TMP/$directory/observations.tsv"
}

while IFS='|' read -r label directory row_id field value expected; do
  expect_source_closed_field_mutation \
    "$label" "$directory" "$row_id" "$field" "$value" "$expected"
done <<'MUTATIONS'
source-closed partitions proposed native evidence|source-closed-native-proposed|NATIVE-CRYPTO|18|PROPOSED|
source-closed partitions proposed artifact evidence|source-closed-artifact-proposed|ARTIFACT-CBOR|18|PROPOSED|artifact metadata must remain blocked by D-06
source-closed pins distribution identity|source-closed-distribution-id|DIST-KALXAS|1|DIST-RENAMED|
source-closed pins artifact provider symbol|source-closed-artifact-symbol|ARTIFACT-CBOR|8|candidate-artifact-drift|
source-closed pins artifact consumer owner|source-closed-artifact-owner|ARTIFACT-CBOR|4|zw3rk|
source-closed pins artifact consumer project|source-closed-artifact-consumer|ARTIFACT-CBOR|5|analytics/drift|
source-closed pins artifact classification|source-closed-artifact-classification|ARTIFACT-CBOR|10|required|
source-closed pins artifact remediation|source-closed-artifact-remediation|ARTIFACT-CBOR|16|PKG-16C|
source-closed pins configuration purpose|source-closed-configuration-purpose|CONFIG-ANALYTICS-COMPILECLASSPATH|11|production-runtime|
source-closed pins configuration owner|source-closed-configuration-owner|CONFIG-ANALYTICS-COMPILECLASSPATH|4|zw3rk|
source-closed pins configuration evidence|source-closed-configuration-evidence|CONFIG-ANALYTICS-COMPILECLASSPATH|15|fixture|
source-closed pins configuration remediation|source-closed-configuration-remediation|CONFIG-ANALYTICS-COMPILECLASSPATH|16|PKG-16D|Kalxas configuration must remediate through PKG-16C
source-closed pins native source shape|source-closed-native-source|NATIVE-CRYPTO|9|fixture/native.java|
source-closed pins native owner|source-closed-native-owner|NATIVE-CRYPTO|4|bitgongjakso+kalxas|
source-closed pins native symbol|source-closed-native-symbol|NATIVE-CRYPTO|8|libsodium+blst|
source-closed pins native purpose|source-closed-native-purpose|NATIVE-CRYPTO|11|native-runtime-bundle|
source-closed pins native closure|source-closed-native-closure|NATIVE-CRYPTO|14|runtime|
source-closed pins native evidence|source-closed-native-evidence|NATIVE-CRYPTO|15|fixture|
source-closed pins native remediation|source-closed-native-remediation|NATIVE-CRYPTO|16|PKG-16|
source-closed pins distribution remediation|source-closed-distribution-remediation|DIST-KALXAS|16|PKG-16D|Kalxas distribution must remediate through PKG-16C
source-closed rejects extra closure evidence|source-closed-closure-extra-evidence|CLOSURE-CURRENT|15|settings-sha256:1111111111111111111111111111111111111111111111111111111111111111;build-tree-sha256:2222222222222222222222222222222222222222222222222222222222222222;extra-sha256:3333333333333333333333333333333333333333333333333333333333333333|
source-closed pins closure evidence order|source-closed-closure-evidence-order|CLOSURE-CURRENT|15|build-tree-sha256:2222222222222222222222222222222222222222222222222222222222222222;settings-sha256:1111111111111111111111111111111111111111111111111111111111111111|
source-closed pins closure remediation|source-closed-closure-remediation|CLOSURE-CURRENT|16|PKG-16C|global closure must name both PKG-16C and PKG-16D
MUTATIONS

for duplicate_kind in distribution native; do
  duplicate_directory="$TMP/source-closed-$duplicate_kind-duplicate"
  cp -R "$TMP/source-closed" "$duplicate_directory"
  if [[ "$duplicate_kind" == distribution ]]; then
    sed -n 's/^DIST-KALXAS\t/DIST-KALXAS.COPY\t/p' \
      "$TMP/source-closed/api.tsv" >>"$duplicate_directory/api.tsv"
  else
    sed -n 's/^NATIVE-CRYPTO\t/NATIVE-CRYPTO.COPY\t/p' \
      "$TMP/source-closed/api.tsv" >>"$duplicate_directory/api.tsv"
  fi
  resort_table "$duplicate_directory/api.tsv"
  expect_source_closed_failure "source-closed rejects duplicate $duplicate_kind evidence" \
    "--require-source-closed: 1 unexpected non-source rows remain" \
    "$duplicate_directory/api.tsv" "$duplicate_directory/observations.tsv"
done

cp -R "$TMP/source-closed" "$TMP/source-closed-native-stale"
awk -F '\t' -v OFS='\t' '
  $1 == "NATIVE-CRYPTO" {
    $1 = "NATIVE-GHOST";
    $5 = $7 = "ghost";
    $9 = "ghost/src/main/java";
    $12 = "project::ghost@0.0.1-SNAPSHOT";
    print
  }
' "$TMP/source-closed/api.tsv" >>"$TMP/source-closed-native-stale/api.tsv"
resort_table "$TMP/source-closed-native-stale/api.tsv"
expect_source_closed_failure "source-closed rejects stale native evidence" \
  "--require-source-closed: 1 unexpected non-source rows remain" \
  "$TMP/source-closed-native-stale/api.tsv" \
  "$TMP/source-closed-native-stale/observations.tsv"

if [[ ${BEAN_SUPPORTED_API_TEST_SOURCE_CLOSURE_ONLY:-0} == 1 ]]; then
  printf 'PASS: source-closure supported-API fixtures\n'
  exit 0
fi

if "$CHECKER" --local-split-acceptance-bundle "$TMP/positive" \
  >"$TMP/removed-waiver.out" 2>&1; then
  fail "removed local split acceptance waiver unexpectedly passed"
fi
assert_contains "removed local split acceptance waiver" \
  "$(<"$TMP/removed-waiver.out")" \
  "unknown option: --local-split-acceptance-bundle"

write_fixture "$TMP/new"
printf 'kalxas\tanalytics\tanalytics/src/main/java/k/New.java\tproduction\tcrypto\tcom.zw3rk.bean.crypto.Blake2b\tcrypto/src/main/java/com/zw3rk/bean/crypto/Blake2b.java\tfully-qualified\n' \
  >>"$TMP/new/observations.tsv"
expect_failure "new fully-qualified dependency" "unclassified production dependency" \
  "$TMP/new/api.tsv" "$TMP/new/observations.tsv"

write_fixture "$TMP/test-only"
printf 'kalxas\tanalytics\tanalytics/src/test/java/k/TestOnly.java\ttest\tcrypto\tcom.zw3rk.bean.crypto.Blake2b\tcrypto/src/main/java/com/zw3rk/bean/crypto/Blake2b.java\texplicit-import\n' \
  >>"$TMP/test-only/observations.tsv"
BEAN_SUPPORTED_API_TABLE="$TMP/test-only/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/test-only/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

write_fixture "$TMP/same-package"
printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/relay/R.java\tproduction\tnode-app\tcom.zw3rk.bean.node.MultiPeerFollower\tnode-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java\tsame-package-bytecode\n' \
  >>"$TMP/same-package/observations.tsv"
expect_failure "same-package internal dependency" "hard-denied production dependency" \
  "$TMP/same-package/api.tsv" "$TMP/same-package/observations.tsv"

write_fixture "$TMP/wildcard"
printf 'kalxas\tanalytics\tanalytics/src/main/java/k/Use.java\twildcard\tcbor\tcom.zw3rk.bean.cbor.*\t-\texplicit-import\n' \
  >>"$TMP/wildcard/observations.tsv"
expect_failure "wildcard" "cross-owner wildcard import" \
  "$TMP/wildcard/api.tsv" "$TMP/wildcard/observations.tsv"

write_fixture "$TMP/signature"
printf 'zw3rk\tcbor\tcom.zw3rk.bean.cbor.CborReader\tapi-signature\tnode-app\tcom.zw3rk.bean.node.ChainDb\tnode-app/src/main/java/com/zw3rk/bean/node/ChainDb.java\tjdeps-api-only\n' \
  >>"$TMP/signature/observations.tsv"
expect_failure "signature leak" "proposed-supported signature leaks" \
  "$TMP/signature/api.tsv" "$TMP/signature/observations.tsv"

write_fixture "$TMP/api-edge-signature"
add_proposed_type "$TMP/api-edge-signature" API-0003 bitgongjakso node-app \
  node-app/src/main/java/b/ConsensusUse.java consensus \
  com.zw3rk.bean.consensus.LeadershipScheduleProbe.Request \
  consensus/src/main/java/com/zw3rk/bean/consensus/LeadershipScheduleProbe.java
printf 'zw3rk\tconsensus\tcom.zw3rk.bean.consensus.LeadershipScheduleProbe.Request\tapi-signature\tledger-conway\tcom.zw3rk.bean.ledger.conway.Ratio\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Ratio.java\tjdeps-api-only-record-component\n' \
  >>"$TMP/api-edge-signature/observations.tsv"
BEAN_SUPPORTED_API_TABLE="$TMP/api-edge-signature/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/api-edge-signature/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  BEAN_SUPPORTED_API_FIXTURE_PROJECT_EDGES=$'consensus\tledger-conway\tapi\nconsensus\tcrypto\timplementation' \
  "$CHECKER" >/dev/null

cp -R "$TMP/api-edge-signature" "$TMP/implementation-edge-signature"
perl -0pi -e \
  's#ledger-conway\tcom[.]zw3rk[.]bean[.]ledger[.]conway[.]Ratio\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Ratio[.]java#crypto\tcom.zw3rk.bean.crypto.Blake2b\tcrypto/src/main/java/com/zw3rk/bean/crypto/Blake2b.java#' \
  "$TMP/implementation-edge-signature/observations.tsv"
if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/implementation-edge-signature/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/implementation-edge-signature/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" \
  BEAN_SUPPORTED_API_FIXTURE_PROJECT_EDGES=$'consensus\tledger-conway\tapi\nconsensus\tcrypto\timplementation' \
  "$CHECKER" 2>&1); then
  fail "implementation-only signature leak unexpectedly passed"
fi
assert_contains "implementation-only signature leak" "$output" \
  "signature leaks adapter/prohibited/unclassified type"

write_fixture "$TMP/static"
perl -0pi -e 's/explicit-import/static-import-declaring-type/' "$TMP/static/observations.tsv"
BEAN_SUPPORTED_API_TABLE="$TMP/static/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/static/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

write_fixture "$TMP/stale"
sed -i.bak '/localtxsubmission/d' "$TMP/stale/observations.tsv"
rm "$TMP/stale/observations.tsv.bak"
expect_failure "stale row" "stale type row" \
  "$TMP/stale/api.tsv" "$TMP/stale/observations.tsv"

write_fixture "$TMP/closure"
printf 'kalxas\tanalytics\tanalytics/build.gradle.kts\tclosure\tgradle\tcompileClasspath=changed\t-\tresolved-model\n' \
  >>"$TMP/closure/observations.tsv"
expect_failure "closure drift" "unclassified closure observation" \
  "$TMP/closure/api.tsv" "$TMP/closure/observations.tsv"

for scope in native service distribution; do
  write_fixture "$TMP/$scope"
  printf 'kalxas\tanalytics\tanalytics/build.gradle.kts\t%s\tgradle\tchanged\t-\tmodel\n' \
    "$scope" >>"$TMP/$scope/observations.tsv"
  expect_failure "$scope drift" "unclassified $scope observation" \
    "$TMP/$scope/api.tsv" "$TMP/$scope/observations.tsv"
done

write_fixture "$TMP/kalxas-distribution-owner"
printf 'DIST-KALXAS\tdistribution\t%s\tkalxas\tbean-index+sentry-*\t-\tgradle\tapplication+installDist\t-\toverapproximation\tdestination-closure-not-measured\t-\tlockstep-0.x\truntimeClasspath\tfixture\tPKG-10B,PKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/kalxas-distribution-owner/api.tsv"
resort_table "$TMP/kalxas-distribution-owner/api.tsv"
expect_failure "Kalxas distribution owner package" \
  "Kalxas distribution must remediate through PKG-16C" \
  "$TMP/kalxas-distribution-owner/api.tsv" \
  "$TMP/kalxas-distribution-owner/observations.tsv"

write_fixture "$TMP/bitgong-distribution-owner"
printf 'DIST-BITGONG\tdistribution\t%s\tbitgongjakso\tnode-app+bean-wallet\t-\tgradle\tapplication+installDist\t-\toverapproximation\tinventory-not-path-sliced-closure\t-\tlockstep-0.x\truntimeClasspath\tfixture\tLEAN-01,LEAN-05,PKG-16C\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/bitgong-distribution-owner/api.tsv"
resort_table "$TMP/bitgong-distribution-owner/api.tsv"
expect_failure "Bitgongjakso distribution owner package" \
  "Bitgongjakso distribution must remediate through PKG-16D" \
  "$TMP/bitgong-distribution-owner/api.tsv" \
  "$TMP/bitgong-distribution-owner/observations.tsv"

write_fixture "$TMP/node-app-artifact"
printf 'ARTIFACT-NODE.APP\tartifact\t%s\tkalxas\tanalytics\t-\tnode-app\tcandidate-artifact\tnode-app/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::node-app@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime\tfixture\tPKG-16B\tD-02A\tBLOCKED-D06\n' \
  "$BASE" >>"$TMP/node-app-artifact/api.tsv"
resort_table "$TMP/node-app-artifact/api.tsv"
expect_failure "node-app artifact" "node-app artifact must be prohibited" \
  "$TMP/node-app-artifact/api.tsv" "$TMP/node-app-artifact/observations.tsv"

write_fixture "$TMP/config-claim"
printf 'CONFIG-APP-COMPILECLASSPATH\tconfiguration\t%s\tkalxas\tanalytics\tanalytics/build.gradle.kts\tgradle\tcompileClasspath\tanalytics/build.gradle.kts\tcurrent-closure\tproduction-compile\t-\tlockstep-0.x\tresolved\tfixture\t-\tD-02A\tPROPOSED\n' \
  "$BASE" >>"$TMP/config-claim/api.tsv"
resort_table "$TMP/config-claim/api.tsv"
expect_failure "configuration overclaim" "configuration closure must be explicit overapproximation" \
  "$TMP/config-claim/api.tsv" "$TMP/config-claim/observations.tsv"

write_fixture "$TMP/config-unknown"
printf 'CONFIG-APP-MYSTERY\tconfiguration\t%s\tkalxas\tanalytics\tanalytics/build.gradle.kts\tgradle\tmysteryClasspath\tanalytics/build.gradle.kts\toverapproximation\tunknown\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tfixture\tPKG-16C\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/config-unknown/api.tsv"
resort_table "$TMP/config-unknown/api.tsv"
expect_failure "unknown configuration" "invalid named configuration" \
  "$TMP/config-unknown/api.tsv" "$TMP/config-unknown/observations.tsv"

write_fixture "$TMP/kalxas-config-owner"
printf 'CONFIG-KALXAS-COMPILE\tconfiguration\t%s\tkalxas\tanalytics\tanalytics/build.gradle.kts\tgradle\tcompileClasspath\tanalytics/build.gradle.kts\toverapproximation\tproduction-compile\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tfixture\tPKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/kalxas-config-owner/api.tsv"
resort_table "$TMP/kalxas-config-owner/api.tsv"
expect_failure "Kalxas configuration owner package" \
  "Kalxas configuration must remediate through PKG-16C" \
  "$TMP/kalxas-config-owner/api.tsv" \
  "$TMP/kalxas-config-owner/observations.tsv"

write_fixture "$TMP/bitgong-config-owner"
printf 'CONFIG-BITGONG-COMPILE\tconfiguration\t%s\tbitgongjakso\twallet\twallet/build.gradle.kts\tgradle\tcompileClasspath\twallet/build.gradle.kts\toverapproximation\tproduction-compile\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tfixture\tPKG-16C\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/bitgong-config-owner/api.tsv"
resort_table "$TMP/bitgong-config-owner/api.tsv"
expect_failure "Bitgongjakso configuration owner package" \
  "Bitgongjakso configuration must remediate through PKG-16D" \
  "$TMP/bitgong-config-owner/api.tsv" \
  "$TMP/bitgong-config-owner/observations.tsv"

write_fixture "$TMP/tx-fuzzer-config"
printf 'CONFIG-TX.FUZZER-TEST.FAMILY\tconfiguration\t%s\tbitgongjakso\ttx-fuzzer\ttx-fuzzer/build.gradle.kts\tgradle\ttest-family\ttx-fuzzer/build.gradle.kts\toverapproximation\ttest+propertyTest+integrationTest\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\texternal-verified-node-distribution:distributionTest;no-declared-cross-owner-test-edge\tPKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/tx-fuzzer-config/api.tsv"
resort_table "$TMP/tx-fuzzer-config/api.tsv"
BEAN_SUPPORTED_API_TABLE="$TMP/tx-fuzzer-config/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/tx-fuzzer-config/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" --epoch R12 >/dev/null

cp -R "$TMP/tx-fuzzer-config" "$TMP/retired-pkg07c2-config"
perl -0pi -e 's/\tPKG-16D\tD-02A/\tPKG-07C2,PKG-16D\tD-02A/' \
  "$TMP/retired-pkg07c2-config/api.tsv"
expect_r12_failure "retired PKG-07C2 configuration remediation" \
  "Bitgongjakso configuration must remediate through PKG-16D" \
  "$TMP/retired-pkg07c2-config/api.tsv" \
  "$TMP/retired-pkg07c2-config/observations.tsv"

write_fixture "$TMP/global-closure-owner"
printf 'CLOSURE-CURRENT\tclosure\t%s\t-\t-\t-\tgradle\tall-resolvable-configurations\tsettings.gradle.kts\toverapproximation\tdeclared-only-resolved-not-measured\t-\tlockstep-0.x\tcompile+runtime\tfixture\tPKG-07C2,PKG-16C\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/global-closure-owner/api.tsv"
resort_table "$TMP/global-closure-owner/api.tsv"
expect_failure "global closure owner packages" \
  "global closure must name both PKG-16C and PKG-16D" \
  "$TMP/global-closure-owner/api.tsv" \
  "$TMP/global-closure-owner/observations.tsv"

write_fixture "$TMP/global-closure-current"
printf 'CLOSURE-CURRENT\tclosure\t%s\t-\t-\t-\tgradle\tall-resolvable-configurations\tsettings.gradle.kts\toverapproximation\tdeclared-only-resolved-not-measured\t-\tlockstep-0.x\tcompile+runtime\tfixture\tPKG-16C,PKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
  "$BASE" >>"$TMP/global-closure-current/api.tsv"
resort_table "$TMP/global-closure-current/api.tsv"
BEAN_SUPPORTED_API_TABLE="$TMP/global-closure-current/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/global-closure-current/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" --epoch R12 >/dev/null

cp -R "$TMP/global-closure-current" "$TMP/retired-pkg07c2-global-closure"
perl -0pi -e 's/PKG-16C,PKG-16D/PKG-07C2,PKG-16C,PKG-16D/' \
  "$TMP/retired-pkg07c2-global-closure/api.tsv"
expect_r12_failure "retired PKG-07C2 global closure remediation" \
  "global closure must name both PKG-16C and PKG-16D" \
  "$TMP/retired-pkg07c2-global-closure/api.tsv" \
  "$TMP/retired-pkg07c2-global-closure/observations.tsv"

write_fixture "$TMP/deny"
perl -0pi -e 's/proposed-supported\tcbor-codec/proposed-supported\tleios-producer/' \
  "$TMP/deny/api.tsv"
perl -0pi -e 's#cbor.CborReader#network.protocols.leios.demo.LeiosEbProducer#g; s#cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java#network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosEbProducer.java#g; s/\tcbor\t/\tnetwork-protocols\t/g' \
  "$TMP/deny/api.tsv" "$TMP/deny/observations.tsv"
expect_failure "hard deny cannot be supported" "hard-denied type is proposed-supported" \
  "$TMP/deny/api.tsv" "$TMP/deny/observations.tsv"

write_fixture "$TMP/node-app-blanket"
add_proposed_type "$TMP/node-app-blanket" API-0003 kalxas analytics \
  analytics/src/main/java/k/Innocuous.java node-app \
  com.zw3rk.bean.node.InnocuousValue \
  node-app/src/main/java/com/zw3rk/bean/node/InnocuousValue.java
expect_failure "blanket node-app deny" "hard-denied type is proposed-supported" \
  "$TMP/node-app-blanket/api.tsv" "$TMP/node-app-blanket/observations.tsv"

write_fixture "$TMP/observability-approved"
add_proposed_type "$TMP/observability-approved" API-0003 bitgongjakso node-ops-forge \
  node-ops-forge/src/main/java/com/zw3rk/bean/ops/pooltool/PoolToolTipEventSinkProvider.java \
  node-observability-api \
  com.zw3rk.bean.observability.tip.TipEventSinkProviderV1 \
  node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java
BEAN_SUPPORTED_API_TABLE="$TMP/observability-approved/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/observability-approved/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

cp -R "$TMP/observability-approved" "$TMP/observability-unapproved"
perl -0pi -e \
  's/TipEventSinkProviderV1/UnreviewedTipEventSinkProviderV2/g' \
  "$TMP/observability-unapproved/api.tsv" \
  "$TMP/observability-unapproved/observations.tsv"
expect_failure "unapproved observability seam" \
  "unapproved node-observability-api type is proposed-supported" \
  "$TMP/observability-unapproved/api.tsv" \
  "$TMP/observability-unapproved/observations.tsv"

write_fixture "$TMP/n2n-follow-approved"
add_proposed_type "$TMP/n2n-follow-approved" API-0003 bitgongjakso node-app \
  node-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java \
  node-diffusion com.zw3rk.bean.node.n2n.ChainSyncPipeline \
  node-diffusion/src/main/java/com/zw3rk/bean/node/n2n/ChainSyncPipeline.java
add_proposed_type "$TMP/n2n-follow-approved" API-0004 bitgongjakso relay-runtime \
  relay-runtime/src/main/java/com/zw3rk/bean/node/follow/FollowSession.java \
  node-diffusion com.zw3rk.bean.node.n2n.N2nFollowSessions.Settings \
  node-diffusion/src/main/java/com/zw3rk/bean/node/n2n/N2nFollowSessions.java
BEAN_SUPPORTED_API_TABLE="$TMP/n2n-follow-approved/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/n2n-follow-approved/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

write_fixture "$TMP/n2n-follow-unapproved"
add_proposed_type "$TMP/n2n-follow-unapproved" API-0003 bitgongjakso node-app \
  node-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java \
  node-diffusion com.zw3rk.bean.node.n2n.UnreviewedFollow \
  node-diffusion/src/main/java/com/zw3rk/bean/node/n2n/UnreviewedFollow.java
expect_failure "unapproved N2N follow seam" \
  "unapproved node-diffusion type is proposed-supported" \
  "$TMP/n2n-follow-unapproved/api.tsv" \
  "$TMP/n2n-follow-unapproved/observations.tsv"

write_fixture "$TMP/consensus-operator-approved"
add_proposed_type "$TMP/consensus-operator-approved" API-0003 bitgongjakso node-app \
  node-app/src/main/java/com/zw3rk/bean/node/replay/EtaScheduleProbeMain.java \
  consensus com.zw3rk.bean.consensus.LeadershipScheduleProbe.Request \
  consensus/src/main/java/com/zw3rk/bean/consensus/LeadershipScheduleProbe.java
BEAN_SUPPORTED_API_TABLE="$TMP/consensus-operator-approved/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/consensus-operator-approved/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

cp -R "$TMP/consensus-operator-approved" "$TMP/consensus-operator-unapproved"
perl -0pi -e 's/LeadershipScheduleProbe[.]Request/LeadershipScheduleProbe.Unreviewed/g' \
  "$TMP/consensus-operator-unapproved/api.tsv" \
  "$TMP/consensus-operator-unapproved/observations.tsv"
expect_failure "unapproved consensus operator seam" \
  "unapproved consensus operator type is proposed-supported" \
  "$TMP/consensus-operator-unapproved/api.tsv" \
  "$TMP/consensus-operator-unapproved/observations.tsv"

write_fixture "$TMP/ledger-diagnostics-approved"
add_proposed_type "$TMP/ledger-diagnostics-approved" API-0003 bitgongjakso node-app \
  node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisRatifyCompareMain.java \
  ledger-conway com.zw3rk.bean.ledger.conway.PParamsScalars \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PParamsScalars.java
BEAN_SUPPORTED_API_TABLE="$TMP/ledger-diagnostics-approved/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/ledger-diagnostics-approved/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

cp -R "$TMP/ledger-diagnostics-approved" "$TMP/ledger-diagnostics-unapproved"
perl -0pi -e 's/PParamsScalars/PParamsScalars.Unreviewed/g' \
  "$TMP/ledger-diagnostics-unapproved/api.tsv" \
  "$TMP/ledger-diagnostics-unapproved/observations.tsv"
expect_failure "unapproved ledger diagnostics seam" \
  "unapproved ledger diagnostics type is proposed-supported" \
  "$TMP/ledger-diagnostics-unapproved/api.tsv" \
  "$TMP/ledger-diagnostics-unapproved/observations.tsv"

write_fixture "$TMP/internal-node-approved"
add_internal_node_closure "$TMP/internal-node-approved" CLOSURE-N2N.SESSIONS.1 \
  com.zw3rk.bean.node.n2n.N2nFollowSessions.1 \
  node-diffusion/src/main/java/com/zw3rk/bean/node/n2n/N2nFollowSessions.java
add_internal_node_closure "$TMP/internal-node-approved" CLOSURE-N2N.DISCOVERY.QUERY \
  com.zw3rk.bean.node.n2n.PeerDiscovery.Query \
  node-diffusion/src/main/java/com/zw3rk/bean/node/n2n/PeerDiscovery.java
BEAN_SUPPORTED_API_TABLE="$TMP/internal-node-approved/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/internal-node-approved/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

cp -R "$TMP/internal-node-approved" "$TMP/internal-node-unapproved"
perl -0pi -e 's/N2nFollowSessions[.]1/N2nFollowSessions.Hidden/g' \
  "$TMP/internal-node-unapproved/api.tsv"
expect_failure "unapproved internal node closure" \
  "unapproved internal node-diffusion API closure" \
  "$TMP/internal-node-unapproved/api.tsv" \
  "$TMP/internal-node-unapproved/observations.tsv"

write_fixture "$TMP/n2n-mux-allowed"
add_proposed_type "$TMP/n2n-mux-allowed" API-0003 bitgongjakso benchmark \
  benchmark/src/main/java/com/zw3rk/bean/benchmark/N2nHarness.java network-mux \
  com.zw3rk.bean.network.mux.MuxChannel \
  network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java
BEAN_SUPPORTED_API_TABLE="$TMP/n2n-mux-allowed/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/n2n-mux-allowed/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER" >/dev/null

write_fixture "$TMP/n2c-mux-deny"
add_proposed_type "$TMP/n2c-mux-deny" API-0003 bitgongjakso bean-wallet \
  bean-wallet/src/main/java/com/zw3rk/bean/wallet/RawN2c.java network-mux \
  com.zw3rk.bean.network.mux.MuxChannel \
  network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java
expect_failure "raw N2C mux policy" "raw N2C mux use must remain adapter-needed" \
  "$TMP/n2c-mux-deny/api.tsv" "$TMP/n2c-mux-deny/observations.tsv"

write_fixture "$TMP/kalxas-n2c-mux-deny"
add_proposed_type "$TMP/kalxas-n2c-mux-deny" API-0003 kalxas bean-index \
  bean-index/src/main/java/com/zw3rk/bean/index/node/N2cClient.java network-mux \
  com.zw3rk.bean.network.mux.MuxChannel \
  network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java
expect_failure "Kalxas raw N2C mux policy" \
  "raw N2C mux use must remain adapter-needed" \
  "$TMP/kalxas-n2c-mux-deny/api.tsv" \
  "$TMP/kalxas-n2c-mux-deny/observations.tsv"

write_fixture "$TMP/n2c-handshake-deny"
add_proposed_type "$TMP/n2c-handshake-deny" API-0003 kalxas analytics \
  analytics/src/main/java/k/RawN2c.java network-protocols \
  com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake \
  network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/NodeToClientHandshake.java
expect_failure "raw N2C handshake policy" \
  "raw N2C handshake must remain adapter-needed" \
  "$TMP/n2c-handshake-deny/api.tsv" "$TMP/n2c-handshake-deny/observations.tsv"

write_fixture "$TMP/leios-unfrozen-deny"
add_proposed_type "$TMP/leios-unfrozen-deny" API-0003 kalxas analytics \
  analytics/src/main/java/k/Leios.java network-protocols \
  com.zw3rk.bean.network.protocols.leios.LeiosFetchClient \
  network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosFetchClient.java
expect_failure "unfrozen Leios policy" \
  "unfrozen Leios wire/client type must remain adapter-needed" \
  "$TMP/leios-unfrozen-deny/api.tsv" "$TMP/leios-unfrozen-deny/observations.tsv"

write_fixture "$TMP/provider-signature"
printf 'CLOSURE-API-ED25519\tclosure\t%s\tzw3rk\tcrypto\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tcrypto\tcom.zw3rk.bean.crypto.Ed25519\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tproposed-supported\tapi-provider-signature\tproject::crypto@0.0.1-SNAPSHOT\tlockstep-0.x\tapi-only-jdeps-enforced\tjdeps-api-only-exact-class\t-\tD-02A\tPROPOSED\n' \
  "$BASE" >>"$TMP/provider-signature/api.tsv"
resort_table "$TMP/provider-signature/api.tsv"
provider_output=$(BEAN_SUPPORTED_API_TABLE="$TMP/provider-signature/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/provider-signature/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER")
assert_contains "top-level provider-signature closure" "$provider_output" \
  "proposed_api_symbols=2 nested_api_symbols=0"

cp -R "$TMP/provider-signature" "$TMP/provider-signature-nested"
perl -0pi -e \
  's#com[.]zw3rk[.]bean[.]crypto[.]Ed25519\tcrypto/src#com.zw3rk.bean.crypto.Ed25519.Backend\tcrypto/src#' \
  "$TMP/provider-signature-nested/api.tsv"
nested_provider_output=$(BEAN_SUPPORTED_API_TABLE="$TMP/provider-signature-nested/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/provider-signature-nested/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER")
assert_contains "nested provider-signature closure" "$nested_provider_output" \
  "proposed_api_symbols=2 nested_api_symbols=1"

cp -R "$TMP/provider-signature" "$TMP/nested-purpose-top"
perl -0pi -e 's/api-provider-signature/api-nested-signature/' \
  "$TMP/nested-purpose-top/api.tsv"
expect_failure "nested signature must identify a nested class" \
  "nested API closure must identify a nested class" \
  "$TMP/nested-purpose-top/api.tsv" \
  "$TMP/nested-purpose-top/observations.tsv"

write_fixture "$TMP/nested"
printf 'API-0003\ttype\t%s\tkalxas\tanalytics\tanalytics/src/main/java/k/Nested.java\tcrypto\tcom.zw3rk.bean.crypto.Ed25519.Backend\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tproposed-supported\tnested-api-type\tproject::crypto@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime\tjdeps-bytecode\t-\tD-02A\tPROPOSED\n' \
  "$BASE" >>"$TMP/nested/api.tsv"
resort_table "$TMP/nested/api.tsv"
printf 'kalxas\tanalytics\tanalytics/src/main/java/k/Nested.java\tproduction\tcrypto\tcom.zw3rk.bean.crypto.Ed25519.Backend\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tjdeps-bytecode\n' \
  >>"$TMP/nested/observations.tsv"
nested_output=$(BEAN_SUPPORTED_API_TABLE="$TMP/nested/api.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/nested/observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$BASE" "$CHECKER")
assert_contains "nested exact-class mapping" "$nested_output" \
  "proposed_api_symbols=2 nested_api_symbols=1"

write_fixture "$TMP/unclassified-generated-nested"
printf 'zw3rk\tcbor\tcom.zw3rk.bean.cbor.CborReader\tapi-generated-class\tcbor\tcom.zw3rk.bean.cbor.CborReader.Hidden\tcbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java\tclassfile-enumeration\n' \
  >>"$TMP/unclassified-generated-nested/observations.tsv"
expect_failure "unclassified generated nested class" \
  "unclassified generated class under proposed provider source" \
  "$TMP/unclassified-generated-nested/api.tsv" \
  "$TMP/unclassified-generated-nested/observations.tsv"

write_fixture "$TMP/nested-signature-leak"
add_proposed_type "$TMP/nested-signature-leak" API-0003 kalxas analytics \
  analytics/src/main/java/k/Nested.java crypto \
  com.zw3rk.bean.crypto.Ed25519.Backend \
  crypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java
printf 'zw3rk\tcrypto\tcom.zw3rk.bean.crypto.Ed25519.Backend\tapi-signature\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxsubmission/LocalTxSubmissionClient.java\tjdeps-api-only-nested\n' \
  >>"$TMP/nested-signature-leak/observations.tsv"
expect_failure "nested signature leak" \
  "signature leaks adapter/prohibited/unclassified type" \
  "$TMP/nested-signature-leak/api.tsv" \
  "$TMP/nested-signature-leak/observations.tsv"

for form in generic record-component checked-exception annotation array superclass; do
  write_fixture "$TMP/signature-$form"
  printf 'zw3rk\tcbor\tcom.zw3rk.bean.cbor.CborReader\tapi-signature\tnode-app\tcom.zw3rk.bean.node.ChainDb\tnode-app/src/main/java/com/zw3rk/bean/node/ChainDb.java\tjdeps-api-only-%s\n' \
    "$form" >>"$TMP/signature-$form/observations.tsv"
  expect_failure "signature $form" "proposed-supported signature leaks" \
    "$TMP/signature-$form/api.tsv" "$TMP/signature-$form/observations.tsv"
done

write_fixture "$TMP/duplicate-id"
duplicate_id_line=$(tail -n 1 "$TMP/duplicate-id/api.tsv")
printf '%s\n' "$duplicate_id_line" >>"$TMP/duplicate-id/api.tsv"
expect_failure "duplicate id" "duplicate id" \
  "$TMP/duplicate-id/api.tsv" "$TMP/duplicate-id/observations.tsv"

write_fixture "$TMP/duplicate-key"
duplicate_key_line=$(sed 's/API-0002/API-0003/' "$TMP/duplicate-key/api.tsv" | sed -n '3p')
printf '%s\n' "$duplicate_key_line" >>"$TMP/duplicate-key/api.tsv"
resort_table "$TMP/duplicate-key/api.tsv"
expect_failure "duplicate type key" "duplicate type key" \
  "$TMP/duplicate-key/api.tsv" "$TMP/duplicate-key/observations.tsv"

write_fixture "$TMP/unsorted"
{
  head -n 1 "$TMP/unsorted/api.tsv"
  sed -n '3p' "$TMP/unsorted/api.tsv"
  sed -n '2p' "$TMP/unsorted/api.tsv"
  tail -n 1 "$TMP/unsorted/api.tsv"
} >"$TMP/unsorted/reordered.tsv"
expect_failure "unsorted rows" "not in deterministic byte order" \
  "$TMP/unsorted/reordered.tsv" "$TMP/unsorted/observations.tsv"

write_fixture "$TMP/malformed"
perl -0pi -e 's/\tPROPOSED\n/\n/' "$TMP/malformed/api.tsv"
expect_failure "malformed row" "expected 18 fields" \
  "$TMP/malformed/api.tsv" "$TMP/malformed/observations.tsv"

write_fixture "$TMP/wrong-base"
perl -0pi -e 's/1111111111111111111111111111111111111111/2222222222222222222222222222222222222222/g' \
  "$TMP/wrong-base/api.tsv"
expect_failure "wrong base" "fixture base mismatch" \
  "$TMP/wrong-base/api.tsv" "$TMP/wrong-base/observations.tsv"

write_fixture "$TMP/missing-remediation"
perl -0pi -e 's/\tPKG-13A\tD-02A\tREMEDIATION-REQUIRED/\t-\tD-02A\tREMEDIATION-REQUIRED/' \
  "$TMP/missing-remediation/api.tsv"
expect_failure "missing remediation" "remediation classification lacks package" \
  "$TMP/missing-remediation/api.tsv" "$TMP/missing-remediation/observations.tsv"

write_fixture "$TMP/proposal-vocabulary"
perl -0pi -e 's/\tPROPOSED\n/\tACCEPTED\n/' "$TMP/proposal-vocabulary/api.tsv"
expect_failure "authority vocabulary" "invalid status 'ACCEPTED'" \
  "$TMP/proposal-vocabulary/api.tsv" "$TMP/proposal-vocabulary/observations.tsv"

# The real scanner strips comments and string/character literals before its supplemental lexical
# pass; compiled jdeps remains authoritative for executable references.
assert_contains "comment stripping implementation" "$(<"$CHECKER")" \
  'lexed =~ s{/\*.*?\*/}{ }sg'
assert_contains "string stripping implementation" "$(<"$CHECKER")" \
  'lexed =~ s{"(?:\\.|[^"\\])*"}{"..." }sg'
assert_contains "exact R10 service row" "$(<"$CHECKER")" \
  'SERVICE-TIP.EVENT.V1'
assert_contains "provider classpath smoke evidence" "$(<"$CHECKER")" \
  'base-source-scan+service-descriptor+provider-classpath-smoke'

REFRESH="$ROOT/scripts/refresh-bean-supported-api.sh"
R10_BASE=046d173cf97b72c10dcc4f87fc44eef93a166cfc
R10_CENSUS=3919c7342bf706937e5a775661ed8960daac3194
assert_contains "checker exact R10 pin" "$(<"$CHECKER")" "$R10_BASE"
assert_contains "checker disables Gradle build cache" "$(<"$CHECKER")" \
  "--no-build-cache"
assert_contains "checker reruns exact build tasks" "$(<"$CHECKER")" \
  "--rerun-tasks"
assert_contains "refresh disables Gradle build cache" "$(<"$REFRESH")" \
  "--no-build-cache"
assert_contains "refresh reruns exact build tasks" "$(<"$REFRESH")" \
  "--rerun-tasks"
for exact_builder in "$CHECKER" "$REFRESH"; do
  assert_contains "exact build allowlist uses committed settings" \
    "$(<"$exact_builder")" 'settings.gradle.kts'
  assert_contains "exact build allowlist requires committed build files" \
    "$(<"$exact_builder")" 'build.gradle.kts'
  if rg -q '"!! "\*/[.]gradle/|"!! "\*/build/' "$exact_builder"; then
    fail "R12 exact build provenance retains a wildcard ignored-output allowlist"
  fi
done
assert_contains "checker closes compiled classes to committed source" \
  "$(<"$CHECKER")" \
  "compiled consumer class has no committed top-level source"
assert_contains "refresh epoch-scoped nested-closure IDs" "$(<"$REFRESH")" \
  'CLOSURE-%s-NODE-%03d'
assert_contains "checker exact R10 declared graph" "$(<"$CHECKER")" \
  '37 projects; 105 direct main edges; 19 declared test/integration edges'
# shellcheck disable=SC2016
assert_contains "checker consumes complete node-diagnostics allowlist closure" "$(<"$CHECKER")" \
  'for my $symbol (sort keys %approved_node_diagnostics_symbol)'
for internal_node_symbol in \
  com.zw3rk.bean.node.DiffusionObserver.1 \
  com.zw3rk.bean.node.n2n.N2nFollowSessions.1 \
  com.zw3rk.bean.node.n2n.PeerDiscovery.Query \
  com.zw3rk.bean.node.relay.N2nPeerHealth.Aggregation; do
  assert_contains "checker exact internal node allowlist" "$(<"$CHECKER")" \
    "$internal_node_symbol"
  assert_contains "refresh exact internal node allowlist" "$(<"$REFRESH")" \
    "$internal_node_symbol"
done
if rg -q 'from-genesis-indexer' "$CHECKER" "$REFRESH"; then
  fail "retired from-genesis-indexer policy exception remains"
fi

# A proposed nested symbol can be the intentional API seam even when its enclosing source shell is
# not proposed. Close only its provider-owned API signature to a fixed point: Output reaches Value,
# which reaches Asset. Value deliberately also has an adapter-needed consumer row; that consumer
# classification must not suppress the exact provider closure. Unrelated stays outside the surface.
git clone -q --no-hardlinks "$ROOT" "$TMP/r12-signature-fixed-point-repository"
signature_repository="$TMP/r12-signature-fixed-point-repository"
cp "$CHECKER" "$signature_repository/scripts/check-bean-supported-api.sh"
cp "$REFRESH" "$signature_repository/scripts/refresh-bean-supported-api.sh"
printf 'bean-supported-api synthetic fixture v1\n' \
  >"$signature_repository/.bean-supported-api-synthetic-fixture"
{
  head -n 1 "$signature_repository/config/architecture/kalxas-extraction.paths"
  {
    tail -n +2 "$signature_repository/config/architecture/kalxas-extraction.paths"
    printf 'classify\tgenerated/shared-contract\tliteral\t.bean-supported-api-synthetic-fixture\t-\tsplit-coordinator\t-\t-\t-\n'
  } | LC_ALL=C sort
} >"$TMP/r12-signature-kalxas.paths"
mv "$TMP/r12-signature-kalxas.paths" \
  "$signature_repository/config/architecture/kalxas-extraction.paths"
signature_source="$signature_repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java"
signature_factory_source="$signature_repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/FixtureFactory.java"
signature_cbor_source="$signature_repository/cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java"
signature_crypto_source="$signature_repository/crypto/src/main/java/com/zw3rk/bean/crypto/FixtureCrypto.java"
signature_duplicate_cbor_source="$signature_repository/crypto/src/main/java/com/zw3rk/bean/cbor/CborReader.java"
signature_shape_source="$signature_repository/cbor/src/main/java/com/zw3rk/bean/cbor/Shape.java"
signature_shape_part_source="$signature_repository/crypto/src/main/java/com/zw3rk/bean/cbor/Shape/Part.java"
mkdir -p "$(dirname "$signature_duplicate_cbor_source")" \
  "$(dirname "$signature_shape_part_source")"
cat >"$signature_source" <<'EOF'
package com.zw3rk.bean.ledger.conway;
import com.zw3rk.bean.cbor.CborReader;
public final class Transaction {
  public record Output(Value value, CborReader reader, FixtureFactory factory) {}
  public record Value(Asset asset) {}
  public record Asset(long amount) {}
  public record Unrelated(String value) {}
}
EOF
cat >"$signature_factory_source" <<'EOF'
package com.zw3rk.bean.ledger.conway;
public interface FixtureFactory {
  Result create();
  record Result(long value) {}
  record Unrelated(String value) {}
}
EOF
cat >"$signature_cbor_source" <<'EOF'
package com.zw3rk.bean.cbor;
public final class CborReader {}
EOF
cat >"$signature_crypto_source" <<'EOF'
package com.zw3rk.bean.crypto;
public final class FixtureCrypto {}
EOF
cat >"$signature_duplicate_cbor_source" <<'EOF'
package com.zw3rk.bean.cbor;
public final class CborReader {}
EOF
cat >"$signature_shape_source" <<'EOF'
package com.zw3rk.bean.cbor;
public final class Shape {
  public static final class Part {}
  public static final class Only {}
}
EOF
cat >"$signature_shape_part_source" <<'EOF'
package com.zw3rk.bean.cbor.Shape;
public final class Part {}
EOF
signature_previous="$signature_repository/config/architecture/bean-supported-api.tsv"
signature_previous_base=$(awk -F '\t' '$2 == "meta" { print $3 }' "$signature_previous")
{
  head -n 1 "$signature_previous"
  {
    tail -n +2 "$signature_previous"
    printf 'API-FIXED-OUTPUT\ttype\t%s\tkalxas\tbean-index\tbean-index/src/main/java/fixture/OutputConsumer.java\tledger-conway\tcom.zw3rk.bean.ledger.conway.Transaction.Output\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java\tproposed-supported\tfixture-neutral-output\tproject::ledger-conway@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime;api-only-jdeps-enforced\tfixture-direct-output\t-\tD-02A\tPROPOSED\n' \
      "$signature_previous_base"
    printf 'API-FIXED-VALUE\ttype\t%s\tkalxas\tbean-index\tbean-index/src/main/java/fixture/ValueConsumer.java\tledger-conway\tcom.zw3rk.bean.ledger.conway.Transaction.Value\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java\tadapter-needed\tfixture-raw-value-consumer\tproject::ledger-conway@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime;api-only-jdeps-enforced\tfixture-direct-value\tPKG-14\tD-02A\tREMEDIATION-REQUIRED\n' \
      "$signature_previous_base"
  } | LC_ALL=C sort
} >"$TMP/r12-signature-previous.tsv"
mv "$TMP/r12-signature-previous.tsv" "$signature_previous"
git -C "$signature_repository" add \
  .bean-supported-api-synthetic-fixture \
  cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java \
  cbor/src/main/java/com/zw3rk/bean/cbor/Shape.java \
  config/architecture/bean-supported-api.tsv \
  config/architecture/kalxas-extraction.paths \
  crypto/src/main/java/com/zw3rk/bean/cbor/CborReader.java \
  crypto/src/main/java/com/zw3rk/bean/cbor/Shape/Part.java \
  crypto/src/main/java/com/zw3rk/bean/crypto/FixtureCrypto.java \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/FixtureFactory.java \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java \
  scripts/check-bean-supported-api.sh scripts/refresh-bean-supported-api.sh
git -C "$signature_repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: install nested signature fixed-point fixture'
signature_base=$(git -C "$signature_repository" rev-parse HEAD)
signature_classes="$signature_repository/ledger-conway/build/classes/java/main"
signature_cbor_classes="$signature_repository/cbor/build/classes/java/main"
signature_crypto_classes="$signature_repository/crypto/build/classes/java/main"
mkdir -p "$signature_classes" "$signature_cbor_classes" "$signature_crypto_classes"
javac -d "$signature_cbor_classes" "$signature_cbor_source"
javac -d "$signature_crypto_classes" "$signature_crypto_source"
javac -d "$signature_classes" "$signature_factory_source"
javac -cp "$signature_cbor_classes:$signature_classes" \
  -d "$signature_classes" "$signature_source"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/fixture/OutputConsumer.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.Transaction.Output\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java\tfixture-proposed-output\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/fixture/ValueConsumer.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.Transaction.Value\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java\tfixture-adapter-value\n'
} >"$TMP/r12-signature-observations.tsv"
"$signature_repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$signature_base" \
  --fixture-observations-input "$TMP/r12-signature-observations.tsv" \
  --output "$TMP/r12-signature-table-1.tsv" >/dev/null
signature_closure=$(awk -F '\t' '
  $2 == "closure" &&
    ($8 == "com.zw3rk.bean.ledger.conway.Transaction.Asset" ||
     $8 == "com.zw3rk.bean.ledger.conway.Transaction.Value") {
    print $8 "\t" $10 "\t" $11 "\t" $12 "\t" $18
  }
' "$TMP/r12-signature-table-1.tsv" | LC_ALL=C sort)
[[ "$signature_closure" == \
    $'com.zw3rk.bean.ledger.conway.Transaction.Asset\tproposed-supported\tapi-nested-signature\tproject::ledger-conway@0.0.1-SNAPSHOT\tPROPOSED\ncom.zw3rk.bean.ledger.conway.Transaction.Value\tproposed-supported\tapi-nested-signature\tproject::ledger-conway@0.0.1-SNAPSHOT\tPROPOSED' ]] \
  || fail "refresh did not close the proposed Output(Value)->Asset signature: $signature_closure"
signature_cross_source_closure=$(awk -F '\t' '
  $2 == "closure" &&
    ($8 == "com.zw3rk.bean.ledger.conway.FixtureFactory" ||
     $8 == "com.zw3rk.bean.ledger.conway.FixtureFactory.Result") {
    print $8 "\t" $10 "\t" $11 "\t" $12 "\t" $18
  }
' "$TMP/r12-signature-table-1.tsv" | LC_ALL=C sort)
[[ "$signature_cross_source_closure" == \
    $'com.zw3rk.bean.ledger.conway.FixtureFactory\tproposed-supported\tapi-provider-signature\tproject::ledger-conway@0.0.1-SNAPSHOT\tPROPOSED\ncom.zw3rk.bean.ledger.conway.FixtureFactory.Result\tproposed-supported\tapi-nested-signature\tproject::ledger-conway@0.0.1-SNAPSHOT\tPROPOSED' ]] \
  || fail "refresh did not close the cross-source Output->Factory->Result signature: $signature_cross_source_closure"
if awk -F '\t' '
    ($2 == "type" || $2 == "closure") &&
      $8 == "com.zw3rk.bean.ledger.conway.FixtureFactory.Unrelated" {
      found=1
    }
    END { exit found ? 0 : 1 }
  ' "$TMP/r12-signature-table-1.tsv"; then
  fail "cross-source signature closure promoted an unrelated nested sibling"
fi
if awk -F '\t' '
    ($2 == "type" || $2 == "closure") &&
      $10 == "proposed-supported" &&
      ($8 == "com.zw3rk.bean.ledger.conway.Transaction" ||
       $8 == "com.zw3rk.bean.ledger.conway.Transaction.Unrelated") {
      found=1
    }
    END { exit found ? 0 : 1 }
  ' "$TMP/r12-signature-table-1.tsv"; then
  fail "nested signature closure promoted the Transaction shell or unrelated sibling"
fi
if awk -F '\t' '
    $2 == "closure" &&
      $8 == "com.zw3rk.bean.cbor.CborReader" {
      found=1
    }
    END { exit found ? 0 : 1 }
  ' "$TMP/r12-signature-table-1.tsv"; then
  fail "nested signature closure copied a dependency carried by an exact project api edge"
fi
signature_value_types=$(awk -F '\t' '
  $2 == "type" &&
    $8 == "com.zw3rk.bean.ledger.conway.Transaction.Value" {
    print $10 "\t" $18
  }
' "$TMP/r12-signature-table-1.tsv")
[[ "$signature_value_types" == $'adapter-needed\tREMEDIATION-REQUIRED' ]] \
  || fail "provider closure erased the adapter-needed Value consumer: $signature_value_types"

# Project-api exceptions are safe only when a compiled dependency has one unambiguous provider
# project. Exercise both ambiguity shapes against the exact resolver embedded in the refresh and
# checker: one FQCN duplicated across projects, and one dotted symbol that can denote either a
# nested binary name (Shape$Part) or a top-level package path (Shape/Part).
javac -d "$signature_crypto_classes" "$signature_duplicate_cbor_source"
javac -d "$signature_cbor_classes" "$signature_shape_source"
javac -d "$signature_crypto_classes" "$signature_shape_part_source"
perl - "$signature_repository" \
  "$signature_repository/scripts/refresh-bean-supported-api.sh" \
  "$signature_repository/scripts/check-bean-supported-api.sh" <<'PERL'
use strict;
use warnings;

our $fixture_root;
my @script;
($fixture_root, @script) = @ARGV;
sub slurp {
  my ($path) = @_;
  open my $fh, "<:raw", $path or die "FAIL: cannot read $path: $!\n";
  local $/;
  my $bytes = <$fh>;
  close $fh or die "FAIL: cannot close $path: $!\n";
  return defined($bytes) ? $bytes : "";
}

for my $index (0 .. $#script) {
  my $source = slurp($script[$index]);
  my ($resolver) = $source =~ m{
    (my[ ]%compiled_symbol_project;\n
     sub[ ]compiled_project_for_symbol[ ]\{\n
     .*?
     ^\})
  }msx;
  die "FAIL: cannot extract exact compiled-symbol resolver from $script[$index]\n"
    unless defined $resolver;
  my $package = "FixtureResolver$index";
  my $compiled = eval
    "package $package; my \$root = \$main::fixture_root; $resolver; 1;";
  die "FAIL: cannot compile resolver from $script[$index]: $@\n"
    unless $compiled;
  my $call = $package->can("compiled_project_for_symbol")
    or die "FAIL: resolver unavailable from $script[$index]\n";
  my $duplicate = $call->("com.zw3rk.bean.cbor.CborReader");
  die "FAIL: duplicate FQCN resolved to '$duplicate' in $script[$index]\n"
    unless $duplicate eq "";
  my $binary_ambiguous = $call->("com.zw3rk.bean.cbor.Shape.Part");
  die "FAIL: dotted/binary ambiguity resolved to '$binary_ambiguous' in $script[$index]\n"
    unless $binary_ambiguous eq "";
  my $unique = $call->("com.zw3rk.bean.cbor.Shape.Only");
  die "FAIL: unique compiled symbol resolved to '$unique' in $script[$index]\n"
    unless $unique eq "cbor";
}
PERL
if output=$("$signature_repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$signature_base" \
  --fixture-observations-input "$TMP/r12-signature-observations.tsv" \
  --output "$TMP/r12-signature-ambiguous.tsv" 2>&1); then
  fail "nested signature refresh accepted an ambiguous compiled provider"
fi
assert_contains "ambiguous compiled provider" "$output" \
  "generated nested API has ambiguous, unresolved, or sourceless signature"
[[ ! -e "$TMP/r12-signature-ambiguous.tsv" ]] \
  || fail "ambiguous compiled provider refresh published an output"
rm "$signature_crypto_classes/com/zw3rk/bean/cbor/CborReader.class"
rm -rf "$signature_crypto_classes/com/zw3rk/bean/cbor/Shape"

if [[ "${BEAN_SUPPORTED_API_COMPILED_SYMBOL_ONLY:-0}" == "1" ]]; then
  echo "PASS: bean supported API compiled-symbol ambiguity fixture"
  exit 0
fi

"$signature_repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$signature_base" \
  --previous "$TMP/r12-signature-table-1.tsv" \
  --fixture-observations-input "$TMP/r12-signature-observations.tsv" \
  --output "$TMP/r12-signature-table-2.tsv" >/dev/null
cmp -s "$TMP/r12-signature-table-1.tsv" "$TMP/r12-signature-table-2.tsv" \
  || fail "nested signature closure is not byte-identical on a second refresh"

# Removing Output's edges retires all generated closure rows on the next exact-base refresh.
cat >"$signature_source" <<'EOF'
package com.zw3rk.bean.ledger.conway;
public final class Transaction {
  public record Output(long amount) {}
  public record Value(Asset asset) {}
  public record Asset(long amount) {}
  public record Unrelated(String value) {}
}
EOF
git -C "$signature_repository" add \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java
git -C "$signature_repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: retire nested signature edge'
signature_retired_base=$(git -C "$signature_repository" rev-parse HEAD)
rm -rf "$signature_classes"
mkdir -p "$signature_classes"
javac -d "$signature_classes" "$signature_factory_source"
javac -d "$signature_classes" "$signature_source"
"$signature_repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$signature_retired_base" \
  --previous "$TMP/r12-signature-table-1.tsv" \
  --fixture-observations-input "$TMP/r12-signature-observations.tsv" \
  --output "$TMP/r12-signature-retired.tsv" >/dev/null
if awk -F '\t' '
    $2 == "closure" &&
      ($8 == "com.zw3rk.bean.ledger.conway.Transaction.Asset" ||
       $8 == "com.zw3rk.bean.ledger.conway.Transaction.Value" ||
       $8 == "com.zw3rk.bean.ledger.conway.FixtureFactory" ||
       $8 == "com.zw3rk.bean.ledger.conway.FixtureFactory.Result") {
      found=1
    }
    END { exit found ? 0 : 1 }
  ' "$TMP/r12-signature-retired.tsv"; then
  fail "nested signature refresh retained closure after its reachable edge disappeared"
fi

# A foreign Bean signature behind only an implementation dependency remains fatal.
cat >"$signature_source" <<'EOF'
package com.zw3rk.bean.ledger.conway;
import com.zw3rk.bean.crypto.FixtureCrypto;
public final class Transaction {
  public record Output(FixtureCrypto crypto) {}
  public record Unrelated(String value) {}
}
EOF
git -C "$signature_repository" add \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java
git -C "$signature_repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: expose implementation-only nested signature'
signature_implementation_base=$(git -C "$signature_repository" rev-parse HEAD)
rm -rf "$signature_classes"
mkdir -p "$signature_classes"
javac -cp "$signature_crypto_classes" -d "$signature_classes" "$signature_source"
if output=$("$signature_repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$signature_implementation_base" \
  --previous "$TMP/r12-signature-retired.tsv" \
  --fixture-observations-input "$TMP/r12-signature-observations.tsv" \
  --output "$TMP/r12-signature-implementation.tsv" 2>&1); then
  fail "nested signature fixed point accepted an implementation-only Bean type"
fi
assert_contains "nested signature implementation edge" "$output" \
  "generated nested API leaks foreign/unclassified signature"
[[ ! -e "$TMP/r12-signature-implementation.tsv" ]] \
  || fail "failed implementation-only signature refresh published an output"

# A reachable hard-denied type is never made proposed by the provider fixed point.
cat >"$signature_source" <<'EOF'
package com.zw3rk.bean.ledger.conway;
public final class Transaction {
  public record Output(Mempool state) {}
  public record Mempool(long size) {}
  public record Unrelated(String value) {}
}
EOF
git -C "$signature_repository" add \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Transaction.java
git -C "$signature_repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: expose hard-denied nested signature'
signature_denied_base=$(git -C "$signature_repository" rev-parse HEAD)
rm -rf "$signature_classes"
mkdir -p "$signature_classes"
javac -d "$signature_classes" "$signature_source"
if output=$("$signature_repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$signature_denied_base" \
  --previous "$TMP/r12-signature-retired.tsv" \
  --fixture-observations-input "$TMP/r12-signature-observations.tsv" \
  --output "$TMP/r12-signature-denied.tsv" 2>&1); then
  fail "nested signature fixed point accepted a hard-denied type"
fi
assert_contains "nested signature fixed-point hard deny" "$output" \
  "generated nested API leaks hard-denied signature"
[[ ! -e "$TMP/r12-signature-denied.tsv" ]] \
  || fail "failed hard-denied signature refresh published an output"

if [[ "${BEAN_SUPPORTED_API_SIGNATURE_FIXED_POINT_ONLY:-0}" == "1" ]]; then
  echo "PASS: bean supported API nested signature fixed-point fixture"
  exit 0
fi

# A direct consumer observation can disappear while the top-level provider remains supported by a
# different consumer. The refresh must still inventory every generated nested class under that
# exact proposed source. Model RelayAuthCert.Credential with fixture bytecode so this regression
# stays fast and remains anchored to a current supported owner boundary without a Gradle build.
git clone -q --no-hardlinks "$ROOT" "$TMP/r12-nested-repository"
cp "$CHECKER" "$TMP/r12-nested-repository/scripts/check-bean-supported-api.sh"
cp "$REFRESH" "$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh"
printf 'bean-supported-api synthetic fixture v1\n' \
  >"$TMP/r12-nested-repository/.bean-supported-api-synthetic-fixture"
{
  head -n 1 "$TMP/r12-nested-repository/config/architecture/kalxas-extraction.paths"
  {
    tail -n +2 "$TMP/r12-nested-repository/config/architecture/kalxas-extraction.paths"
    printf 'classify\tgenerated/shared-contract\tliteral\t.bean-supported-api-synthetic-fixture\t-\tsplit-coordinator\t-\t-\t-\n'
  } | LC_ALL=C sort
} >"$TMP/r12-nested-kalxas.paths"
mv "$TMP/r12-nested-kalxas.paths" \
  "$TMP/r12-nested-repository/config/architecture/kalxas-extraction.paths"
mkdir -p \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api" \
  "$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api" \
  "$TMP/r12-nested-repository/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2"
cat >"$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.conway.api;
import java.util.List;
public final class LedgerStateEventProjection {
  private LedgerStateEventProjection() {}
  public static Events fromBody(byte[] body, boolean valid) {
    return new Events(valid ? List.of(body.clone()) : List.of());
  }
  public record Events(List<byte[]> payloads) {}
  sealed interface InternalItem {
    record Failure(String detail) implements InternalItem {}
  }
}
EOF
cat >"$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerTransactionProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.conway.api;
public final class LedgerTransactionProjection {
  private LedgerTransactionProjection() {}
  public record TransactionView(byte[] transactionId) {}
}
EOF
cat >"$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerIndexingProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.conway.api;
public final class LedgerIndexingProjection {
  private LedgerIndexingProjection() {}
  public static LedgerTransactionProjection.TransactionView transaction(byte[] transactionId) {
    return new LedgerTransactionProjection.TransactionView(transactionId);
  }
}
EOF
cat >"$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjectionSupport.java" <<'EOF'
package com.zw3rk.bean.ledger.conway.api;
public final class LedgerStateEventProjectionSupport {}
EOF
cat >"$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.byron.api;
import java.util.List;
public final class ByronTransactionProjection {
  private ByronTransactionProjection() {}
  public static List<TransactionView> fromBlock(byte[] block) {
    return List.of(new TransactionView(block, List.of(), List.of()));
  }
  public record TransactionView(
      byte[] txId, List<InputReference> inputs, List<Output> outputs) {}
  public record InputReference(byte[] txId, long index) {}
  public record Output(byte[] address, long coin) {}
}
EOF
cat >"$TMP/r12-nested-repository/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java" <<'EOF'
package com.zw3rk.bean.network.protocols.txsubmission2;
public final class TxSubmission2WireSizes {
  private TxSubmission2WireSizes() {}
  public static long txWireSize(long innerLength) { return innerLength + 3L; }
}
EOF
git -C "$TMP/r12-nested-repository" add \
  .bean-supported-api-synthetic-fixture \
  config/architecture/kalxas-extraction.paths \
  ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerIndexingProjection.java \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjectionSupport.java \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerTransactionProjection.java \
  network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java \
  scripts/check-bean-supported-api.sh scripts/refresh-bean-supported-api.sh
git -C "$TMP/r12-nested-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: install nested API refresh fixture'
r12_nested_base=$(git -C "$TMP/r12-nested-repository" rev-parse HEAD)
r12_nested_classes="$TMP/r12-nested-repository/ledger-conway/build/classes/java/main"
r12_byron_classes="$TMP/r12-nested-repository/ledger-byron/build/classes/java/main"
r12_network_classes="$TMP/r12-nested-repository/network-protocols/build/classes/java/main"
r12_relay_classes="$TMP/r12-nested-repository/node-diffusion/build/classes/java/main"
mkdir -p \
  "$TMP/r12-nested-sources/com/zw3rk/bean/ledger/conway" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/node/relay" \
  "$r12_nested_classes" \
  "$r12_byron_classes" \
  "$r12_network_classes" \
  "$r12_relay_classes"
cat >"$TMP/r12-nested-sources/com/zw3rk/bean/node/relay/RelayAuthCert.java" <<'EOF'
package com.zw3rk.bean.node.relay;
public final class RelayAuthCert {
  private RelayAuthCert() {}
  public record Credential(byte[] publicKey) {}
}
EOF
javac -d "$r12_relay_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/node/relay/RelayAuthCert.java"
javac -d "$r12_nested_classes" \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java" \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjectionSupport.java" \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerTransactionProjection.java" \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerIndexingProjection.java"
javac -d "$r12_byron_classes" \
  "$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java"
javac -d "$r12_network_classes" \
  "$TMP/r12-nested-repository/network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  awk -F '\t' '
    $2 == "type" &&
      $8 == "com.zw3rk.bean.node.relay.RelayAuthCert" &&
      $10 == "proposed-supported" {
      print $4 "\t" $5 "\t" $6 "\tproduction\t" $7 "\t" $8 "\t" $9 \
        "\tfixture-top-level-relay-auth-cert-still-proposed"
      exit
    }
  ' "$TMP/r12-nested-repository/config/architecture/bean-supported-api.tsv"
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/CommitteeStateTracker.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java\tfixture-reviewed-state-event-facade\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/CommitteeStateTracker.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java\tfixture-reviewed-state-event-nested\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/CommitteeStateTracker.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerIndexingProjection.java\tfixture-reviewed-cross-family-source\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java\tproduction\tledger-byron\tcom.zw3rk.bean.ledger.byron.api.ByronTransactionProjection\tledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java\tfixture-reviewed-byron-transaction-facade\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tproduction\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java\tfixture-reviewed-wire-sizes\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tproduction\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2.java\tfixture-raw-txsubmission2\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjectionSupport\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjectionSupport.java\tfixture-unknown-reviewed-sibling\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tproduction\tstorage\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java\tfixture-reviewed-project-mismatch\n'
} >"$TMP/r12-nested-observations.tsv"
[[ "$(wc -l <"$TMP/r12-nested-observations.tsv" | tr -d ' ')" -eq 10 ]] \
  || fail "nested refresh fixture did not retain its nine exact observations"
"$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_nested_base" \
  --fixture-observations-input "$TMP/r12-nested-observations.tsv" \
  --output "$TMP/r12-nested-table.tsv" >/dev/null
r12_nested_row=$(awk -F '\t' '
  $2 == "closure" &&
    $8 == "com.zw3rk.bean.node.relay.RelayAuthCert.Credential" {
    print $7 "\t" $9 "\t" $10 "\t" $11 "\t" $12 "\t" $14 "\t" $15 "\t" $18
  }
' "$TMP/r12-nested-table.tsv")
[[ "$r12_nested_row" == \
    $'node-diffusion\tnode-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayAuthCert.java\tproposed-supported\tapi-nested-signature\tproject::node-diffusion@0.0.1-SNAPSHOT\tapi-only-jdeps-enforced\tpublic-generated-nested+jdeps-api-only-exact-class\tPROPOSED' ]] \
  || fail "refresh lost exact public nested closure for RelayAuthCert.Credential: $r12_nested_row"
r12_state_top=$(awk -F '\t' '
  $2 == "type" &&
    $7 == "ledger-conway" &&
    $8 == "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection" &&
    $9 == "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }
' "$TMP/r12-nested-table.tsv")
[[ "$r12_state_top" == \
    $'proposed-supported\tledger-state-event-projection\tproject::ledger-conway@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not apply the reviewed state-event facade policy: $r12_state_top"
r12_state_nested=$(awk -F '\t' '
  $2 == "type" &&
    $8 == "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }
' "$TMP/r12-nested-table.tsv")
[[ "$r12_state_nested" == \
    $'proposed-supported\tledger-state-event-projection\tproject::ledger-conway@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not approve the exact reviewed nested DTO: $r12_state_nested"
r12_effectively_internal=$(awk -F '\t' '
  $2 == "closure" &&
    $8 ~ /LedgerStateEventProjection[.]InternalItem/ {
    print $8 "\t" $10 "\t" $11 "\t" $12 "\t" $18
  }
' "$TMP/r12-nested-table.tsv" | LC_ALL=C sort)
[[ "$r12_effectively_internal" == \
    $'com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.InternalItem\tcurrent-closure\tapi-nested-internal\t-\tPROPOSED\ncom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.InternalItem.Failure\tcurrent-closure\tapi-nested-internal\t-\tPROPOSED' ]] \
  || fail "refresh promoted a class behind a nonpublic enclosing type: $r12_effectively_internal"
r12_byron_top=$(awk -F '\t' '
  $2 == "type" &&
    $8 == "com.zw3rk.bean.ledger.byron.api.ByronTransactionProjection" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }
' "$TMP/r12-nested-table.tsv")
[[ "$r12_byron_top" == \
    $'proposed-supported\tbyron-transaction-projection\tproject::ledger-byron@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not apply the reviewed Byron transaction facade policy: $r12_byron_top"
r12_byron_nested=$(awk -F '\t' '
  $2 == "closure" &&
    $8 ~ /^com[.]zw3rk[.]bean[.]ledger[.]byron[.]api[.]ByronTransactionProjection[.]/ {
    print $8 "\t" $10 "\t" $11 "\t" $12 "\t" $18
  }
' "$TMP/r12-nested-table.tsv" | LC_ALL=C sort)
[[ "$r12_byron_nested" == \
    $'com.zw3rk.bean.ledger.byron.api.ByronTransactionProjection.InputReference\tproposed-supported\tapi-nested-signature\tproject::ledger-byron@0.0.1-SNAPSHOT\tPROPOSED\ncom.zw3rk.bean.ledger.byron.api.ByronTransactionProjection.Output\tproposed-supported\tapi-nested-signature\tproject::ledger-byron@0.0.1-SNAPSHOT\tPROPOSED\ncom.zw3rk.bean.ledger.byron.api.ByronTransactionProjection.TransactionView\tproposed-supported\tapi-nested-signature\tproject::ledger-byron@0.0.1-SNAPSHOT\tPROPOSED' ]] \
  || fail "refresh did not close the reviewed Byron transaction DTOs: $r12_byron_nested"

r12_reviewed_matrix=$(awk -F '\t' '
  $2 == "type" {
    selected = 0
    if ($8 == "com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes")
      selected = 1
    if ($8 == "com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2")
      selected = 1
    if ($8 == "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjectionSupport")
      selected = 1
    if ($8 == "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection" &&
        $7 == "storage")
      selected = 1
    if (selected) {
      print $7 "\t" $8 "\t" $9 "\t" $10 "\t" $11 "\t" $16 "\t" $18
    }
  }
' "$TMP/r12-nested-table.tsv" | LC_ALL=C sort)
[[ "$r12_reviewed_matrix" == \
    $'ledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjectionSupport\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjectionSupport.java\tadapter-needed\tnew-unreviewed-seam\tPKG-07B\tREMEDIATION-REQUIRED\nnetwork-protocols\tcom.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2.java\tadapter-needed\tnew-unreviewed-seam\tPKG-07B\tREMEDIATION-REQUIRED\nnetwork-protocols\tcom.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java\tproposed-supported\ttxsubmission2-wire-sizes\t-\tPROPOSED\nstorage\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java\tadapter-needed\treviewed-provider-family-tuple-mismatch\tPKG-07B\tREMEDIATION-REQUIRED' ]] \
  || fail "reviewed family exact tuple matrix differs: $r12_reviewed_matrix"

r12_cross_family=$(awk -F '\t' '
  $2 == "closure" &&
    $8 == "com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.TransactionView" {
    print $7 "\t" $9 "\t" $10 "\t" $11 "\t" $12 "\t" $18
  }
' "$TMP/r12-nested-table.tsv")
[[ "$r12_cross_family" == \
    $'ledger-conway\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerTransactionProjection.java\tproposed-supported\tapi-nested-signature\tproject::ledger-conway@0.0.1-SNAPSHOT\tPROPOSED' ]] \
  || fail "reviewed cross-family signature did not close exactly: $r12_cross_family"

cp "$TMP/r12-nested-table.tsv" "$TMP/r12-nested-raw-promoted.tsv"
perl -F'\t' -lane '
  if ($F[1] eq "type" &&
      $F[7] eq "com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2") {
    @F[9,10,11,15,17] = (
      "proposed-supported", "txsubmission2-wire-sizes",
      "project::network-protocols\@0.0.1-SNAPSHOT", "-", "PROPOSED");
  }
  print join("\t", @F);
' "$TMP/r12-nested-raw-promoted.tsv" >"$TMP/r12-nested-raw-promoted.next"
mv "$TMP/r12-nested-raw-promoted.next" "$TMP/r12-nested-raw-promoted.tsv"
if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/r12-nested-raw-promoted.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/r12-nested-observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$r12_nested_base" \
  "$TMP/r12-nested-repository/scripts/check-bean-supported-api.sh" \
  --epoch R12 "$TMP/r12-nested-repository" 2>&1); then
  fail "R12 checker accepted raw TxSubmission2 as a reviewed provider family"
fi
assert_contains "R12 checker raw TxSubmission2 promotion" "$output" \
  "raw TxSubmission2 is not a reviewed provider family"

cp "$TMP/r12-nested-table.tsv" "$TMP/r12-nested-sibling-promoted.tsv"
perl -F'\t' -lane '
  if ($F[1] eq "type" &&
      $F[7] eq "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjectionSupport") {
    @F[9,10,11,15,17] = (
      "proposed-supported", "ledger-state-event-projection",
      "project::ledger-conway\@0.0.1-SNAPSHOT", "-", "PROPOSED");
  }
  print join("\t", @F);
' "$TMP/r12-nested-sibling-promoted.tsv" \
  >"$TMP/r12-nested-sibling-promoted.next"
mv "$TMP/r12-nested-sibling-promoted.next" \
  "$TMP/r12-nested-sibling-promoted.tsv"
if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/r12-nested-sibling-promoted.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/r12-nested-observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$r12_nested_base" \
  "$TMP/r12-nested-repository/scripts/check-bean-supported-api.sh" \
  --epoch R12 "$TMP/r12-nested-repository" 2>&1); then
  fail "R12 checker accepted an unknown reviewed-provider sibling"
fi
assert_contains "R12 checker reviewed-provider sibling" "$output" \
  "reviewed provider purpose lacks its exact project/top/source"

for reviewed_mismatch in source project; do
  mismatch_table="$TMP/r12-nested-${reviewed_mismatch}-promoted.tsv"
  perl -F'\t' -lane '
    BEGIN { $mismatch = shift @ARGV; }
    my $source_mismatch =
      $F[1] eq "type" &&
      $F[6] eq "ledger-conway" &&
      $F[7] eq "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection" &&
      $F[8] =~ /LedgerStateEventProjection[.]java$/;
    my $project_mismatch =
      $F[1] eq "type" &&
      $F[6] eq "storage" &&
      $F[7] eq "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection";
    if (($mismatch eq "source" && $source_mismatch) ||
        ($mismatch eq "project" && $project_mismatch)) {
      $F[8] =~ s/LedgerStateEventProjection[.]java$/LedgerStateEventProjectionSupport.java/
        if $mismatch eq "source";
      @F[9,10,11,15,17] = (
        "proposed-supported", "generic-reviewed-bypass",
        "project::$F[6]\@0.0.1-SNAPSHOT", "-", "PROPOSED");
    }
    print join("\t", @F);
  ' "$reviewed_mismatch" "$TMP/r12-nested-table.tsv" >"$mismatch_table"
  if output=$(BEAN_SUPPORTED_API_TABLE="$mismatch_table" \
    BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/r12-nested-observations.tsv" \
    BEAN_SUPPORTED_API_FIXTURE_BASE="$r12_nested_base" \
    "$TMP/r12-nested-repository/scripts/check-bean-supported-api.sh" \
    --epoch R12 "$TMP/r12-nested-repository" 2>&1); then
    fail "R12 checker accepted reviewed-provider $reviewed_mismatch mismatch"
  fi
  assert_contains "R12 checker reviewed-provider $reviewed_mismatch mismatch" \
    "$output" "reviewed provider symbol lacks its exact project/top/source"
done

cp "$TMP/r12-nested-observations.tsv" \
  "$TMP/r12-nested-unreviewed-signature-observations.tsv"
printf 'zw3rk\tledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection\tapi-signature\tledger-conway\tcom.zw3rk.bean.ledger.conway.api.LedgerStateEventProjectionSupport\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjectionSupport.java\tfixture-api-edge-bypass\n' \
  >>"$TMP/r12-nested-unreviewed-signature-observations.tsv"
if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/r12-nested-table.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/r12-nested-unreviewed-signature-observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$r12_nested_base" \
  BEAN_SUPPORTED_API_FIXTURE_PROJECT_EDGES=$'ledger-conway\tledger-conway\tapi' \
  "$TMP/r12-nested-repository/scripts/check-bean-supported-api.sh" \
  --epoch R12 "$TMP/r12-nested-repository" 2>&1); then
  fail "R12 checker accepted an unreviewed signature through an API edge"
fi
assert_contains "R12 checker reviewed-provider API-edge bypass" "$output" \
  "reviewed provider signature leaks an unreviewed Bean type"

# The same inventory must not turn a hard-denied API signature edge into supported closure.
cat >"$TMP/r12-nested-sources/com/zw3rk/bean/ledger/conway/Mempool.java" <<'EOF'
package com.zw3rk.bean.ledger.conway;
public final class Mempool {}
EOF
cat >"$TMP/r12-nested-sources/com/zw3rk/bean/node/relay/RelayAuthCert.java" <<'EOF'
package com.zw3rk.bean.node.relay;
import com.zw3rk.bean.ledger.conway.Mempool;
public final class RelayAuthCert {
  private RelayAuthCert() {}
  public record Credential(Mempool state) {}
}
EOF
javac -d "$r12_nested_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/ledger/conway/Mempool.java"
javac -cp "$r12_nested_classes" -d "$r12_relay_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/node/relay/RelayAuthCert.java"
if output=$("$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_nested_base" \
  --fixture-observations-input "$TMP/r12-nested-observations.tsv" \
  --output "$TMP/r12-nested-hard-denied.tsv" 2>&1); then
  fail "R12 nested refresh accepted a hard-denied signature edge"
fi
assert_contains "R12 nested hard-denied signature" "$output" \
  "generated nested API leaks hard-denied signature"
[[ ! -e "$TMP/r12-nested-hard-denied.tsv" ]] \
  || fail "failed nested hard-denied refresh published an output"

# The reviewed facade may expose only its own DTOs, JDK types, primitives, and byte arrays.
cat >"$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.conway.api;
import com.zw3rk.bean.ledger.conway.Transaction;
public final class LedgerStateEventProjection {
  private LedgerStateEventProjection() {}
  public static Transaction raw(Transaction state) {
    return state;
  }
}
EOF
cat >"$TMP/r12-nested-sources/com/zw3rk/bean/ledger/conway/Transaction.java" <<'EOF'
package com.zw3rk.bean.ledger.conway;
public final class Transaction {}
EOF
git -C "$TMP/r12-nested-repository" add \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java
git -C "$TMP/r12-nested-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: reintroduce raw ledger state-event signature'
r12_nested_raw_base=$(git -C "$TMP/r12-nested-repository" rev-parse HEAD)
javac -d "$r12_nested_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/ledger/conway/Transaction.java" \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java"
{
  head -n 1 "$TMP/r12-nested-observations.tsv"
  awk -F '\t' \
    '$6 == "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection"' \
    "$TMP/r12-nested-observations.tsv"
} >"$TMP/r12-state-observations.tsv"
if output=$("$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_nested_raw_base" \
  --fixture-observations-input "$TMP/r12-state-observations.tsv" \
  --output "$TMP/r12-nested-raw-ledger.tsv" 2>&1); then
  fail "R12 nested refresh accepted a raw ledger state-event signature"
fi
assert_contains "R12 state-event raw ledger signature" "$output" \
  "reviewed provider family leaks an unreviewed Bean signature"
[[ ! -e "$TMP/r12-nested-raw-ledger.tsv" ]] \
  || fail "failed raw ledger state-event refresh published an output"

# The same exact-family rule must reject foreign Bean API types, even when a declared project API
# edge would otherwise make the signature dependency look supported.
mkdir -p "$TMP/r12-nested-sources/com/zw3rk/bean/cbor"
cat >"$TMP/r12-nested-sources/com/zw3rk/bean/cbor/CborReader.java" <<'EOF'
package com.zw3rk.bean.cbor;
public final class CborReader {}
EOF
cat >"$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.conway.api;
import com.zw3rk.bean.cbor.CborReader;
public final class LedgerStateEventProjection {
  private LedgerStateEventProjection() {}
  public static CborReader raw(CborReader reader) {
    return reader;
  }
}
EOF
git -C "$TMP/r12-nested-repository" add \
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java
git -C "$TMP/r12-nested-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: expose foreign Bean state-event signature'
r12_state_foreign_base=$(git -C "$TMP/r12-nested-repository" rev-parse HEAD)
javac -d "$r12_nested_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/cbor/CborReader.java" \
  "$TMP/r12-nested-repository/ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerStateEventProjection.java"
if output=$("$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_state_foreign_base" \
  --fixture-observations-input "$TMP/r12-state-observations.tsv" \
  --output "$TMP/r12-nested-foreign-ledger.tsv" 2>&1); then
  fail "R12 nested refresh accepted a foreign Bean state-event signature"
fi
assert_contains "R12 state-event foreign Bean signature" "$output" \
  "reviewed provider family leaks an unreviewed Bean signature"
[[ ! -e "$TMP/r12-nested-foreign-ledger.tsv" ]] \
  || fail "failed foreign Bean state-event refresh published an output"

# The reviewed Byron facade may expose only its own exact top/nested family, JDK types, primitives,
# and byte arrays. A nested public DTO must not smuggle a raw ledger-byron implementation type into
# the supported surface.
cat >"$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.byron.api;
import com.zw3rk.bean.ledger.byron.ByronTx;
import java.util.List;
public final class ByronTransactionProjection {
  private ByronTransactionProjection() {}
  public static List<TransactionView> fromBlock(byte[] block) {
    return List.of();
  }
  public record TransactionView(
      ByronTx raw, List<InputReference> inputs, List<Output> outputs) {}
  public record InputReference(byte[] txId, long index) {}
  public record Output(byte[] address, long coin) {}
}
EOF
mkdir -p "$TMP/r12-nested-sources/com/zw3rk/bean/ledger/byron"
cat >"$TMP/r12-nested-sources/com/zw3rk/bean/ledger/byron/ByronTx.java" <<'EOF'
package com.zw3rk.bean.ledger.byron;
public final class ByronTx {}
EOF
git -C "$TMP/r12-nested-repository" add \
  ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java
git -C "$TMP/r12-nested-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: reintroduce raw Byron transaction signature'
r12_byron_raw_base=$(git -C "$TMP/r12-nested-repository" rev-parse HEAD)
javac -d "$r12_byron_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/ledger/byron/ByronTx.java" \
  "$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java"
{
  head -n 1 "$TMP/r12-nested-observations.tsv"
  awk -F '\t' \
    '$6 == "com.zw3rk.bean.ledger.byron.api.ByronTransactionProjection"' \
    "$TMP/r12-nested-observations.tsv"
} >"$TMP/r12-byron-observations.tsv"
if output=$("$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_byron_raw_base" \
  --fixture-observations-input "$TMP/r12-byron-observations.tsv" \
  --output "$TMP/r12-nested-raw-byron.tsv" 2>&1); then
  fail "R12 nested refresh accepted a raw Byron transaction signature"
fi
assert_contains "R12 Byron raw transaction signature" "$output" \
  "reviewed provider family leaks an unreviewed Bean signature"
[[ ! -e "$TMP/r12-nested-raw-byron.tsv" ]] \
  || fail "failed raw Byron transaction refresh published an output"

cat >"$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java" <<'EOF'
package com.zw3rk.bean.ledger.byron.api;
import com.zw3rk.bean.cbor.CborReader;
public final class ByronTransactionProjection {
  private ByronTransactionProjection() {}
  public static CborReader raw(CborReader reader) {
    return reader;
  }
}
EOF
git -C "$TMP/r12-nested-repository" add \
  ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java
git -C "$TMP/r12-nested-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: expose foreign Bean Byron signature'
r12_byron_foreign_base=$(git -C "$TMP/r12-nested-repository" rev-parse HEAD)
javac -d "$r12_byron_classes" \
  "$TMP/r12-nested-sources/com/zw3rk/bean/cbor/CborReader.java" \
  "$TMP/r12-nested-repository/ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/api/ByronTransactionProjection.java"
if output=$("$TMP/r12-nested-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_byron_foreign_base" \
  --fixture-observations-input "$TMP/r12-byron-observations.tsv" \
  --output "$TMP/r12-nested-foreign-byron.tsv" 2>&1); then
  fail "R12 nested refresh accepted a foreign Bean Byron signature"
fi
assert_contains "R12 Byron foreign Bean signature" "$output" \
  "reviewed provider family leaks an unreviewed Bean signature"
[[ ! -e "$TMP/r12-nested-foreign-byron.tsv" ]] \
  || fail "failed foreign Bean Byron refresh published an output"

if [[ "${BEAN_SUPPORTED_API_NESTED_REFRESH_ONLY:-0}" == "1" ]]; then
  echo "PASS: bean supported API nested refresh fixture"
  exit 0
fi

git -C "$ROOT" show \
  "$R10_BASE:config/architecture/bean-supported-api.tsv" \
  >"$TMP/refresh-previous.tsv"
git clone -q --no-hardlinks "$ROOT" "$TMP/r10-repository"
git -C "$TMP/r10-repository" checkout -q --detach "$R10_BASE"
cp "$CHECKER" "$TMP/r10-repository/scripts/check-bean-supported-api.sh"
cp "$REFRESH" "$TMP/r10-repository/scripts/refresh-bean-supported-api.sh"
cp "$ROOT/scripts/check-node-diagnostics-supported-api.sh" \
  "$TMP/r10-repository/scripts/check-node-diagnostics-supported-api.sh"
(
  cd "$TMP/r10-repository"
  gradle --no-daemon --max-workers=1 :node-diffusion:classes >/dev/null
)
R10_REFRESH="$TMP/r10-repository/scripts/refresh-bean-supported-api.sh"
{
  printf 'CONFIG-RETIRED-COMPILE\tconfiguration\t%s\tbitgongjakso\tretired-project\tretired-project/build.gradle.kts\tgradle\tcompileClasspath\tretired-project/build.gradle.kts\toverapproximation\tproduction-compile\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tfixture\tPKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
    "$R10_BASE"
  printf 'DIST-RETIRED\tdistribution\t%s\tbitgongjakso\tretired-project\t-\tgradle\tapplication+installDist+JavaExec\t-\toverapproximation\tinventory-not-path-sliced-closure\t-\tlockstep-0.x\truntimeClasspath+applicationDefaultJvmArgs+native-access\tfixture\tPKG-16D\tD-02A\tOVERAPPROXIMATION\n' \
    "$R10_BASE"
  printf 'ARTIFACT-RETIRED\tartifact\t%s\tbitgongjakso\tretired-project\t-\tretired-project\tcandidate-artifact\tretired-project/build.gradle.kts\tadapter-needed\tprovider-artifact-budget\tproject::retired-project@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\tfixture\tPKG-16B\tD-02A\tBLOCKED-D06\n' \
    "$R10_BASE"
} >>"$TMP/refresh-previous.tsv"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'bitgongjakso\trelay-runtime\trelay-runtime/src/main/java/com/zw3rk/bean/relay/RelayService.java\tproduction\tnode-diffusion\tcom.zw3rk.bean.node.ProcessMemory\tnode-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java\tfixture-approved-node-seam\n'
  printf 'bitgongjakso\trelay-runtime\trelay-runtime/src/main/java/com/zw3rk/bean/relay/RelayService.java\tproduction\tnode-diffusion\tcom.zw3rk.bean.node.relay.RelayHealthCheck.Unapproved\tnode-diffusion/src/main/java/com/zw3rk/bean/node/relay/RelayHealthCheck.java\tfixture-unapproved-node-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java\tproduction\tnode-diffusion\tcom.zw3rk.bean.node.ProcessMemory\tnode-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java\tfixture-conditional-node-tool\n'
  printf 'bitgongjakso\tnode-ops-forge\tnode-ops-forge/src/main/java/com/zw3rk/bean/ops/pooltool/PoolToolTipEventSinkProvider.java\tproduction\tnode-observability-api\tcom.zw3rk.bean.observability.tip.TipEventSinkProviderV1\tnode-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java\tfixture-approved-observability-seam\n'
  printf 'bitgongjakso\tnode-ops-forge\tnode-ops-forge/src/main/java/com/zw3rk/bean/ops/pooltool/PoolToolTipEventSinkProvider.java\tproduction\tnode-observability-api\tcom.zw3rk.bean.observability.tip.UnreviewedTipEventSinkProviderV2\tnode-observability-api/src/main/java/com/zw3rk/bean/observability/tip/UnreviewedTipEventSinkProviderV2.java\tfixture-unapproved-observability-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/localclient/StakingQueryCaptureMain.java\tproduction\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.n2c.StakingLsqQueries\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/n2c/StakingLsqQueries.java\tfixture-approved-n2c-staking-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java\tproduction\tnode-diffusion\tcom.zw3rk.bean.node.n2n.ChainSyncPipeline\tnode-diffusion/src/main/java/com/zw3rk/bean/node/n2n/ChainSyncPipeline.java\tfixture-approved-n2n-follow-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java\tproduction\tnode-diffusion\tcom.zw3rk.bean.node.n2n.N2nFollowSessions\tnode-diffusion/src/main/java/com/zw3rk/bean/node/n2n/N2nFollowSessions.java\tfixture-approved-n2n-follow-closure\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java\tproduction\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.Point\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/Point.java\tfixture-approved-n2n-follow-signature\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java\tproduction\tnetwork-protocols\tcom.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage\tnetwork-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncMessage.java\tfixture-approved-n2n-follow-signature\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/sync/PeerDiscoveryMain.java\tproduction\tnode-diffusion\tcom.zw3rk.bean.node.n2n.PeerDiscovery\tnode-diffusion/src/main/java/com/zw3rk/bean/node/n2n/PeerDiscovery.java\tfixture-approved-n2n-follow-closure\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/replay/EtaScheduleProbeMain.java\tproduction\tconsensus\tcom.zw3rk.bean.consensus.LeadershipScheduleProbe.Request\tconsensus/src/main/java/com/zw3rk/bean/consensus/LeadershipScheduleProbe.java\tfixture-approved-consensus-operator-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/replay/EtaScheduleProbeMain.java\tproduction\tconsensus\tcom.zw3rk.bean.consensus.LeadershipScheduleProbe.Unreviewed\tconsensus/src/main/java/com/zw3rk/bean/consensus/LeadershipScheduleProbe.java\tfixture-unapproved-consensus-operator-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/replay/GenesisRatifyCompareMain.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.PParamsScalars\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PParamsScalars.java\tfixture-approved-ledger-diagnostics-seam\n'
  printf 'bitgongjakso\tnode-app\tnode-app/src/main/java/com/zw3rk/bean/node/replay/GenesisRatifyCompareMain.java\tproduction\tledger-conway\tcom.zw3rk.bean.ledger.conway.PParamsScalars.Unreviewed\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PParamsScalars.java\tfixture-unapproved-ledger-diagnostics-seam\n'
  printf 'bitgongjakso\tnode-ops-perf\tnode-ops-perf/src/main/java/com/zw3rk/bean/ops/DiagnosticsMain.java\tproduction\tnode-diagnostics\tcom.zw3rk.bean.diagnostics.EtaDiagnostics.NonceState\tnode-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/EtaDiagnostics.java\tfixture-approved-node-diagnostics-facade\n'
  printf 'bitgongjakso\tnode-ops-perf\tnode-ops-perf/src/main/java/com/zw3rk/bean/ops/DiagnosticsMain.java\tproduction\tnode-diagnostics\tcom.zw3rk.bean.diagnostics.internal.SnapshotBundleLoader\tnode-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/internal/SnapshotBundleLoader.java\tfixture-unapproved-node-diagnostics-internal\n'
} >"$TMP/refresh-observations.tsv"
"$R10_REFRESH" --base "$R10_BASE" \
  --previous "$TMP/refresh-previous.tsv" \
  --observations-input "$TMP/refresh-observations.tsv" \
  --output "$TMP/refresh-1.tsv" >/dev/null
"$R10_REFRESH" --base "$R10_BASE" \
  --previous "$TMP/refresh-previous.tsv" \
  --observations-input "$TMP/refresh-observations.tsv" \
  --output "$TMP/refresh-2.tsv" >/dev/null
cmp -s "$TMP/refresh-1.tsv" "$TMP/refresh-2.tsv" \
  || fail "refresh output is not byte-identical"
for immutable_r10_row in \
  CLOSURE-CURRENT \
  CONFIG-RELAY.RUNTIME-TEST-FAMILY \
  CONFIG-TX.FUZZER-TEST-FAMILY; do
  expected_r10_row=$(
    git -C "$ROOT" show \
      "$R10_CENSUS:config/architecture/bean-supported-api.tsv" \
      | awk -F '\t' -v id="$immutable_r10_row" '$1 == id'
  )
  actual_r10_row=$(
    awk -F '\t' -v id="$immutable_r10_row" '$1 == id' \
      "$TMP/refresh-1.tsv"
  )
  [[ -n "$expected_r10_row" && "$actual_r10_row" == "$expected_r10_row" ]] \
    || fail "refresh changed immutable R10 row: $immutable_r10_row
expected: $expected_r10_row
actual:   $actual_r10_row"
done
if awk -F '\t' 'NR > 1 && $2 == "type" && $1 !~ /^API-R10-/ { found=1 } END { exit !found }' \
  "$TMP/refresh-1.tsv"; then
  fail "refresh emitted a non-R10 type ID"
fi
if awk -F '\t' 'NR > 1 && $2 == "closure" && $1 ~ /^CLOSURE-R[0-9]-NODE-/ {
    found=1
  } END { exit !found }' \
  "$TMP/refresh-1.tsv"; then
  fail "refresh retained a pre-R10 generated-closure ID"
fi
if rg -q 'r[456789]-committed-application-plugin-inventory|from-genesis-indexer' \
  "$TMP/refresh-1.tsv"; then
  fail "refresh retained retired pre-R10/from-genesis evidence"
fi
rg -q 'r10-committed-application-plugin-inventory' "$TMP/refresh-1.tsv" \
  || fail "refresh lacks R10 application-inventory evidence"
bitgong_distribution_refresh_row=$(awk -F '\t' \
  '$1 == "DIST-BITGONG" { print $5 "\t" $16 }' "$TMP/refresh-1.tsv")
[[ "$bitgong_distribution_refresh_row" == \
  $'bean-wallet+node-ops-forge+relay-app+tx-fuzzer\tPKG-16D' ]] \
  || fail "refresh included an zw3rk application in the Bitgong distribution: $bitgong_distribution_refresh_row"
if rg -q 'retired-project' "$TMP/refresh-1.tsv"; then
  fail "refresh retained stale removed-project metadata"
fi
unapproved_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.node.relay.RelayHealthCheck.Unapproved" {
    print $10 "\t" $11 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$unapproved_refresh_row" == \
  $'adapter-needed\tnew-unreviewed-node-seam\tPKG-07B\tREMEDIATION-REQUIRED' ]] \
  || fail "refresh promoted an unapproved node-diffusion seam: $unapproved_refresh_row"
approved_n2n_follow_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.node.n2n.ChainSyncPipeline" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$approved_n2n_follow_refresh_row" == \
  $'proposed-supported\tn2n-follow-seam\tproject::node-diffusion@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not promote the approved N2N follow seam: $approved_n2n_follow_refresh_row"
approved_consensus_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.consensus.LeadershipScheduleProbe.Request" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$approved_consensus_refresh_row" == \
  $'proposed-supported\tconsensus-operator-seam\tproject::consensus@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not promote the approved consensus seam: $approved_consensus_refresh_row"
unapproved_consensus_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.consensus.LeadershipScheduleProbe.Unreviewed" {
    print $10 "\t" $11 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$unapproved_consensus_refresh_row" == \
  $'adapter-needed\tnew-unreviewed-consensus-operator-seam\tPKG-07B\tREMEDIATION-REQUIRED' ]] \
  || fail "refresh promoted an unapproved consensus seam: $unapproved_consensus_refresh_row"
approved_ledger_diagnostics_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.ledger.conway.PParamsScalars" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$approved_ledger_diagnostics_refresh_row" == \
  $'proposed-supported\tledger-diagnostics-seam\tproject::ledger-conway@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not promote the approved ledger diagnostics seam: $approved_ledger_diagnostics_refresh_row"
unapproved_ledger_diagnostics_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.ledger.conway.PParamsScalars.Unreviewed" {
    print $10 "\t" $11 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$unapproved_ledger_diagnostics_refresh_row" == \
  $'adapter-needed\tnew-unreviewed-ledger-diagnostics-seam\tPKG-07B\tREMEDIATION-REQUIRED' ]] \
  || fail "refresh promoted unapproved ledger diagnostics: $unapproved_ledger_diagnostics_refresh_row"
approved_node_diagnostics_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.diagnostics.EtaDiagnostics.NonceState" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$approved_node_diagnostics_refresh_row" == \
  $'proposed-supported\tnode-diagnostics-facade\tproject::node-diagnostics@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not promote the approved node-diagnostics facade: $approved_node_diagnostics_refresh_row"
unapproved_node_diagnostics_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.diagnostics.internal.SnapshotBundleLoader" {
    print $10 "\t" $11 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$unapproved_node_diagnostics_refresh_row" == \
  $'adapter-needed\tnode-diagnostics-internal-not-supported\tPKG-07B\tREMEDIATION-REQUIRED' ]] \
  || fail "refresh promoted a node-diagnostics internal: $unapproved_node_diagnostics_refresh_row"
for generated_internal_symbol in \
  com.zw3rk.bean.node.n2n.N2nFollowSessions.1 \
  com.zw3rk.bean.node.n2n.PeerDiscovery.Query; do
  generated_internal_row=$(awk -F '\t' -v symbol="$generated_internal_symbol" \
    '$2 == "closure" && $8 == symbol {
      count += 1
      row = ($1 ~ /^CLOSURE-R10-NODE-[0-9][0-9][0-9]$/ ? "r10-id" : $1) \
        "\t" $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
    } END {
      if (count == 1) print row
      else print "count=" count
    }' "$TMP/refresh-1.tsv")
  [[ "$generated_internal_row" == \
    $'r10-id\tcurrent-closure\tapi-nested-internal\t-\t-\tPROPOSED' ]] \
    || fail "refresh did not classify internal N2N closure $generated_internal_symbol: $generated_internal_row"
done
approved_observability_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.observability.tip.TipEventSinkProviderV1" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$approved_observability_refresh_row" == \
  $'proposed-supported\tneutral-observability-supported-seam\tproject::node-observability-api@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not promote the approved observability seam: $approved_observability_refresh_row"
unapproved_observability_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.observability.tip.UnreviewedTipEventSinkProviderV2" {
    print $10 "\t" $11 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$unapproved_observability_refresh_row" == \
  $'adapter-needed\tnew-unreviewed-observability-seam\tPKG-07B\tREMEDIATION-REQUIRED' ]] \
  || fail "refresh promoted an unapproved observability seam: $unapproved_observability_refresh_row"
approved_n2c_staking_refresh_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$approved_n2c_staking_refresh_row" == \
  $'proposed-supported\tn2c-staking-query-seam\tproject::network-protocols@0.0.1-SNAPSHOT\t-\tPROPOSED' ]] \
  || fail "refresh did not promote the approved N2C staking seam: $approved_n2c_staking_refresh_row"
artifact_observability_refresh_row=$(awk -F '\t' \
  '$2 == "artifact" && $7 == "node-observability-api" {
    print $10 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$artifact_observability_refresh_row" == \
  $'proposed-supported\tproject::node-observability-api@0.0.1-SNAPSHOT\t-\tBLOCKED-D06' ]] \
  || fail "refresh did not emit supported observability artifact metadata: $artifact_observability_refresh_row"
node_diagnostics_artifact_refresh_row=$(awk -F '\t' \
  '$2 == "artifact" && $7 == "node-diagnostics" {
    print $10 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/refresh-1.tsv")
[[ "$node_diagnostics_artifact_refresh_row" == \
  $'proposed-supported\tproject::node-diagnostics@0.0.1-SNAPSHOT\t-\tBLOCKED-D06' ]] \
  || fail "refresh did not emit supported node-diagnostics artifact metadata: $node_diagnostics_artifact_refresh_row"
consensus_artifact_refresh_row=$(awk -F '\t' \
  '$1 == "ARTIFACT-CONSENSUS" { print $10 "\t" $12 "\t" $16 "\t" $18 }' \
  "$TMP/refresh-1.tsv")
[[ "$consensus_artifact_refresh_row" == \
  $'adapter-needed\tproject::consensus@0.0.1-SNAPSHOT\tPKG-07B,PKG-16B\tBLOCKED-D06' ]] \
  || fail "refresh promoted the consensus artifact wholesale: $consensus_artifact_refresh_row"
ledger_artifact_refresh_row=$(awk -F '\t' \
  '$1 == "ARTIFACT-LEDGER.CONWAY" { print $10 "\t" $12 "\t" $16 "\t" $18 }' \
  "$TMP/refresh-1.tsv")
[[ "$ledger_artifact_refresh_row" == \
  $'adapter-needed\tproject::ledger-conway@0.0.1-SNAPSHOT\tPKG-14,PKG-16B\tBLOCKED-D06' ]] \
  || fail "refresh promoted the ledger artifact wholesale: $ledger_artifact_refresh_row"
service_refresh_row=$(awk -F '\t' \
  '$2 == "service" { print $1 "\t" $8 "\t" $14 "\t" $15 }' \
  "$TMP/refresh-1.tsv")
[[ "$service_refresh_row" == \
  $'SERVICE-TIP.EVENT.V1\tcom.zw3rk.bean.observability.tip.TipEventSinkProviderV1\tMETA-INF/services+ServiceLoader\tbase-source-scan+service-descriptor+provider-classpath-smoke' ]] \
  || fail "refresh did not replace the prior zero-service row exactly: $service_refresh_row"

cp "$TMP/refresh-1.tsv" "$TMP/bad-hash.tsv"
perl -0pi -e \
  's/kalxas-sha256:[0-9a-f]{64}/kalxas-sha256:0000000000000000000000000000000000000000000000000000000000000000/' \
  "$TMP/bad-hash.tsv"
if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/bad-hash.tsv" "$CHECKER" "$ROOT" 2>&1); then
  fail "stale manifest hash unexpectedly passed"
fi
assert_contains "stale manifest hash" "$output" "missing or stale pinned hash kalxas-sha256"

if output=$("$CHECKER" --epoch R11 "$ROOT" 2>&1); then
  fail "unknown checker epoch unexpectedly passed"
fi
assert_contains "unknown checker epoch" "$output" "--epoch must be R10 or R12"
if output=$("$REFRESH" --epoch R11 --base "$R10_BASE" \
  --output "$TMP/invalid-epoch.tsv" 2>&1); then
  fail "unknown refresh epoch unexpectedly passed"
fi
assert_contains "unknown refresh epoch" "$output" "--epoch must be R10 or R12"

# Exercise both R12 paths in an isolated clean committed repository. The production path compiles
# every downstream consumer in the clone and regenerates its own observations; the explicitly
# marked synthetic path uses simple direct-core observations. No build output is copied or linked.
git clone -q --no-hardlinks "$ROOT" "$TMP/r12-repository"
cp "$CHECKER" "$TMP/r12-repository/scripts/check-bean-supported-api.sh"
cp "$REFRESH" "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh"
printf 'bean-supported-api synthetic fixture v1\n' \
  >"$TMP/r12-repository/.bean-supported-api-synthetic-fixture"
{
  head -n 1 "$TMP/r12-repository/config/architecture/kalxas-extraction.paths"
  {
    tail -n +2 "$TMP/r12-repository/config/architecture/kalxas-extraction.paths"
    printf 'classify\tgenerated/shared-contract\tliteral\t.bean-supported-api-synthetic-fixture\t-\tsplit-coordinator\t-\t-\t-\n'
    if ! awk -F '\t' \
        '$1 == "classify" && $4 == "scripts/test/lean05-node-ops-tools-mechanical-split-test.sh" { found=1 } END { exit found ? 0 : 1 }' \
        "$TMP/r12-repository/config/architecture/kalxas-extraction.paths"; then
      printf 'classify\tgenerated/shared-contract\tliteral\tscripts/test/lean05-node-ops-tools-mechanical-split-test.sh\t-\tsplit-coordinator\t-\t-\t-\n'
    fi
    if ! awk -F '\t' \
        '$1 == "classify" && ($4 == "node-ops-tools" || index($4, "node-ops-tools/") == 1) { found=1 } END { exit found ? 0 : 1 }' \
        "$TMP/r12-repository/config/architecture/kalxas-extraction.paths"; then
      printf 'classify\tbitgongjakso-moved\ttree\tnode-ops-tools\t-\tbitgongjakso\t-\t-\t-\n'
    fi
  } | LC_ALL=C sort
} >"$TMP/r12-kalxas-fixture.paths"
mv "$TMP/r12-kalxas-fixture.paths" \
  "$TMP/r12-repository/config/architecture/kalxas-extraction.paths"
git -C "$TMP/r12-repository" add \
  .bean-supported-api-synthetic-fixture \
  config/architecture/kalxas-extraction.paths \
  scripts/check-bean-supported-api.sh scripts/refresh-bean-supported-api.sh
if ! git -C "$TMP/r12-repository" diff --cached --quiet; then
  git -C "$TMP/r12-repository" \
    -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
    commit -q -m 'test: install epoch-aware census tools'
fi
r12_base=$(git -C "$TMP/r12-repository" rev-parse HEAD)
git clone -q --no-hardlinks "$TMP/r12-repository" "$TMP/r12-unmarked-repository"
rm "$TMP/r12-unmarked-repository/.bean-supported-api-synthetic-fixture"
grep -v $'\t.bean-supported-api-synthetic-fixture\t' \
  "$TMP/r12-unmarked-repository/config/architecture/kalxas-extraction.paths" \
  >"$TMP/r12-unmarked.paths"
mv "$TMP/r12-unmarked.paths" \
  "$TMP/r12-unmarked-repository/config/architecture/kalxas-extraction.paths"
git -C "$TMP/r12-unmarked-repository" add \
  .bean-supported-api-synthetic-fixture \
  config/architecture/kalxas-extraction.paths
git -C "$TMP/r12-unmarked-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: remove synthetic fixture authority'
unmarked_base=$(git -C "$TMP/r12-unmarked-repository" rev-parse HEAD)
R12_PRODUCTION_REPOSITORY="$TMP/r12-unmarked-repository"
R12_PRODUCTION_BASE=$unmarked_base
R12_FANOUT_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-27-pkg-07b-api-remediation-fanout-r12.md\t-\tsplit-coordinator\t-\t-\t-'
R12_CENSUS_MANIFEST_ROW=$'classify\tgenerated/shared-contract\tliteral\tlode/reports/2026-07-27-pkg-07r12-supported-zw3rk-api-census.md\t-\tsplit-coordinator\t-\t-\t-'
for committed_report_row in \
  "$R12_FANOUT_MANIFEST_ROW" "$R12_CENSUS_MANIFEST_ROW"; do
  committed_report_count=$(
    git -C "$R12_PRODUCTION_REPOSITORY" show \
      "$R12_PRODUCTION_BASE:config/architecture/kalxas-extraction.paths" \
      | grep -Fxc -- "$committed_report_row"
  )
  [[ "$committed_report_count" -eq 1 ]] \
    || fail "R12 post-evidence fixture lacks one exact committed report row"
done
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'bitgongjakso\tbean-wallet\tbean-wallet/src/main/java/com/zw3rk/bean/wallet/App.java\tproduction\tcbor\tcom.zw3rk.bean.cbor.CborReader\tcbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java\tfixture-r12\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tproduction\tcbor\tcom.zw3rk.bean.cbor.CborReader\tcbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java\tfixture-r12\n'
} >"$TMP/r12-observations.tsv"
if output=$("$TMP/r12-unmarked-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$unmarked_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-unmarked-output.tsv" 2>&1); then
  fail "R12 normal repository accepted synthetic fixture observations"
fi
assert_contains "R12 committed fixture authority" "$output" \
  "fixture observations require the committed synthetic-fixture marker"
[[ ! -e "$TMP/r12-unmarked-output.tsv" ]] \
  || fail "R12 unmarked fixture rejection left an output"
if output=$("$R12_PRODUCTION_REPOSITORY/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$R12_PRODUCTION_BASE" \
  --output "$TMP/r12-unpaired-production.tsv" 2>&1); then
  fail "R12 normal refresh published a table without its observations"
fi
assert_contains "R12 production publication pair" "$output" \
  "R12 production refresh requires --observations"
[[ ! -e "$TMP/r12-unpaired-production.tsv" ]] \
  || fail "R12 unpaired production rejection left an output"
R12_FIXTURE_CENSUS_TASKS=()
while IFS= read -r r12_fixture_census_task; do
  R12_FIXTURE_CENSUS_TASKS+=("$r12_fixture_census_task")
done <"$R12_PRODUCTION_REPOSITORY/config/architecture/r12-census-class-tasks.txt"
(cd "$R12_PRODUCTION_REPOSITORY" && gradle --no-daemon --no-build-cache \
  --rerun-tasks --max-workers=1 "${R12_FIXTURE_CENSUS_TASKS[@]}") \
  >"$TMP/r12-classes.log"
[[ -f "$R12_PRODUCTION_REPOSITORY/node-diagnostics/build/classes/java/main/com/zw3rk/bean/diagnostics/CheckpointDiagnostics.class" ]] \
  || {
    sed -n '1,240p' "$TMP/r12-classes.log" >&2
    fail "R12 fixture did not compile node-diagnostics"
  }
git -C "$R12_PRODUCTION_REPOSITORY" show \
  "$R12_PRODUCTION_BASE:config/architecture/bean-supported-api.tsv" \
  >"$TMP/r12-caller-previous.tsv"
printf 'attacker policy\n' >>"$TMP/r12-caller-previous.tsv"
if output=$("$R12_PRODUCTION_REPOSITORY/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$R12_PRODUCTION_BASE" \
  --previous "$TMP/r12-caller-previous.tsv" \
  --observations "$TMP/r12-caller-previous-observations.tsv" \
  --output "$TMP/r12-caller-previous-output.tsv" 2>&1); then
  fail "R12 normal refresh accepted caller-managed previous policy"
fi
assert_contains "R12 committed previous policy" "$output" \
  "R12 production --previous is fixed to the committed base table"
[[ ! -e "$TMP/r12-caller-previous-output.tsv" \
    && ! -e "$TMP/r12-caller-previous-observations.tsv" ]] \
  || fail "R12 caller previous rejection left a partial pair"
poisoned_private_class="$R12_PRODUCTION_REPOSITORY/node-diagnostics/build/classes/java/main/com/zw3rk/bean/diagnostics/Phase2Diagnostics\$HeaderMeta.class"
[[ -f "$poisoned_private_class" ]] \
  || fail "R12 stale-bytecode fixture lacks Phase2Diagnostics.HeaderMeta"
rm "$poisoned_private_class"
mkdir "$TMP/r12-production-refresh-temp"
if ! TMPDIR="$TMP/r12-production-refresh-temp" \
    "$R12_PRODUCTION_REPOSITORY/scripts/refresh-bean-supported-api.sh" \
    --epoch R12 --base "$R12_PRODUCTION_BASE" \
    --observations "$TMP/r12-production-observations.tsv" \
    --output "$TMP/r12-table.tsv" \
    >"$TMP/r12-production-refresh.log"; then
  sed -n '1,240p' "$TMP/r12-production-refresh.log" >&2
  fail "R12 production refresh failed"
fi
if find "$TMP/r12-production-refresh-temp" -mindepth 1 -print -quit \
    | grep -q .; then
  fail "R12 successful production refresh left private temporary evidence"
fi
[[ -f "$R12_PRODUCTION_REPOSITORY/node-diagnostics/build/classes/java/main/com/zw3rk/bean/diagnostics/CheckpointDiagnostics.class" ]] \
  || fail "R12 production refresh removed node-diagnostics classes"
[[ ! -e "$poisoned_private_class" ]] \
  || fail "R12 production refresh mutated its caller-managed build tree"
rg -q $'\tcom.zw3rk.bean.diagnostics.Phase2Diagnostics.HeaderMeta\t' \
  "$TMP/r12-table.tsv" \
  || fail "R12 production refresh trusted stale caller bytecode and omitted a real closure"
"$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-fixture-table.tsv" >/dev/null
awk -F '\t' '
  NR > 1 && $2 == "type" && $1 !~ /^API-R12-[0-9][0-9][0-9][0-9]$/ {
    bad=1
  }
  END { exit bad }
' "$TMP/r12-table.tsv" || fail "R12 refresh emitted a non-R12 type ID"
rg -q 'r12-committed-application-plugin-inventory' "$TMP/r12-table.tsv" \
  || fail "R12 refresh lacks epoch-scoped application evidence"

tx_fuzzer_test_family=$(awk -F '\t' '
  $1 == "CONFIG-TX.FUZZER-TEST-FAMILY" { print $15 "\t" $16 }
' "$TMP/r12-table.tsv")
[[ "$tx_fuzzer_test_family" == \
    $'external-verified-node-distribution:distributionTest;no-declared-cross-owner-test-edge\tPKG-16D' ]] \
  || fail "R12 tx-fuzzer test-family evidence is stale: $tx_fuzzer_test_family"
relay_runtime_test_family=$(awk -F '\t' '
  $1 == "CONFIG-RELAY.RUNTIME-TEST-FAMILY" { print $15 "\t" $16 }
' "$TMP/r12-table.tsv")
[[ "$relay_runtime_test_family" == \
    $'declared-cross-owner-test-edges:testFixturesImplementation:crypto,testFixturesImplementation:network-protocols,testFixturesImplementation:storage,testImplementation:consensus,testImplementation:crypto-ffi-sodium,testImplementation:ledger-conway\tPKG-16D' ]] \
  || fail "R12 relay-runtime test-family evidence is not exact: $relay_runtime_test_family"
closure_current_remediation=$(awk -F '\t' '
  $1 == "CLOSURE-CURRENT" { print $16 }
' "$TMP/r12-table.tsv")
[[ "$closure_current_remediation" == "PKG-16C,PKG-16D" ]] \
  || fail "R12 global closure retains retired remediation: $closure_current_remediation"
if rg -q 'PKG-07C2' "$TMP/r12-table.tsv"; then
  fail "R12 refresh retained the retired PKG-07C2 label"
fi

# A table is published after the structural commit it records, so the next refresh has to reconcile
# against a prior-table base that differs from its current HEAD. Exercise that lifecycle through the
# production path while copying the already-verified caller bytecode into each private clone. The
# caller's configured origin is deliberately unusable: every required object must come from the
# explicitly trusted local caller repository.
(cd "$R12_PRODUCTION_REPOSITORY" && gradle --no-daemon --no-build-cache \
  --rerun-tasks --max-workers=1 :node-diagnostics:classes) \
  >"$TMP/r12-committed-base-classes.log"
git clone -q --no-hardlinks \
  "$R12_PRODUCTION_REPOSITORY" "$TMP/r12-committed-repository"
cp "$TMP/r12-table.tsv" \
  "$TMP/r12-committed-repository/config/architecture/bean-supported-api.tsv"
git -C "$TMP/r12-committed-repository" add \
  config/architecture/bean-supported-api.tsv
git -C "$TMP/r12-committed-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: commit R12 evidence after its structural base'
r12_committed_base=$(git -C "$TMP/r12-committed-repository" rev-parse HEAD)
git -C "$TMP/r12-committed-repository" remote set-url origin \
  https://network-access.invalid/cardano-bean.git
mkdir "$TMP/r12-copy-build-bin"
# shellcheck disable=SC2016
{
  printf '#!/usr/bin/env bash\n'
  printf 'set -euo pipefail\n'
  printf 'for source_build in "${BEAN_TEST_COPY_BUILD_FROM:?}"/*/build; do\n'
  printf '  project=$(basename "$(dirname "$source_build")")\n'
  printf '  mkdir -p "$project"\n'
  printf '  cp -R "$source_build" "$project/"\n'
  printf 'done\n'
} >"$TMP/r12-copy-build-bin/gradle"
chmod +x "$TMP/r12-copy-build-bin/gradle"
if ! PATH="$TMP/r12-copy-build-bin:$PATH" \
    BEAN_TEST_COPY_BUILD_FROM="$R12_PRODUCTION_REPOSITORY" \
    GIT_TERMINAL_PROMPT=0 \
    "$TMP/r12-committed-repository/scripts/refresh-bean-supported-api.sh" \
    --epoch R12 --base "$r12_committed_base" \
    --observations "$TMP/r12-committed-base-observations.tsv" \
    --output "$TMP/r12-committed-base-table.tsv" \
    >"$TMP/r12-committed-base-refresh.log" 2>&1; then
  sed -n '1,240p' "$TMP/r12-committed-base-refresh.log" >&2
  fail "R12 refresh could not reconcile a committed table with its recorded base"
fi
committed_refresh_meta_base=$(awk -F '\t' '$2 == "meta" { print $3 }' \
  "$TMP/r12-committed-base-table.tsv")
[[ "$committed_refresh_meta_base" == "$r12_committed_base" ]] \
  || fail "R12 committed-table refresh did not advance its exact base"
git init -q "$TMP/r12-missing-recorded-base-repository"
git -C "$TMP/r12-missing-recorded-base-repository" \
  -c protocol.file.allow=always fetch -q --depth=1 --no-tags \
  "file://$TMP/r12-committed-repository" "$r12_committed_base"
git -C "$TMP/r12-missing-recorded-base-repository" \
  update-ref refs/fixture/base FETCH_HEAD
git -C "$TMP/r12-missing-recorded-base-repository" \
  -c protocol.file.allow=always fetch -q --depth=1 --no-tags \
  "file://$TMP/r12-committed-repository" "$R10_BASE"
git -C "$TMP/r12-missing-recorded-base-repository" \
  update-ref refs/fixture/r10 FETCH_HEAD
git -C "$TMP/r12-missing-recorded-base-repository" \
  checkout -q --detach refs/fixture/base
git -C "$TMP/r12-missing-recorded-base-repository" remote add origin \
  https://network-access.invalid/cardano-bean.git
if output=$(PATH="$TMP/r12-copy-build-bin:$PATH" \
  BEAN_TEST_COPY_BUILD_FROM="$R12_PRODUCTION_REPOSITORY" \
  GIT_TERMINAL_PROMPT=0 \
  "$TMP/r12-missing-recorded-base-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_committed_base" \
  --observations "$TMP/r12-missing-recorded-base-observations.tsv" \
  --output "$TMP/r12-missing-recorded-base-table.tsv" 2>&1); then
  fail "R12 refresh fetched a missing recorded table base from an untrusted remote"
fi
assert_contains "R12 trusted recorded-table base" "$output" \
  "recorded previous-table base is not a commit in the trusted caller repository"
[[ ! -e "$TMP/r12-missing-recorded-base-observations.tsv" \
    && ! -e "$TMP/r12-missing-recorded-base-table.tsv" ]] \
  || fail "R12 missing recorded-table base left a partial pair"

git clone -q --no-hardlinks \
  "$TMP/r12-committed-repository" "$TMP/r12-mixed-recorded-base-repository"
awk -F '\t' -v OFS='\t' -v other="$R10_BASE" '
  NR > 1 && !changed++ { $3 = other }
  { print }
' "$TMP/r12-mixed-recorded-base-repository/config/architecture/bean-supported-api.tsv" \
  >"$TMP/r12-mixed-recorded-base.tsv"
mv "$TMP/r12-mixed-recorded-base.tsv" \
  "$TMP/r12-mixed-recorded-base-repository/config/architecture/bean-supported-api.tsv"
git -C "$TMP/r12-mixed-recorded-base-repository" add \
  config/architecture/bean-supported-api.tsv
git -C "$TMP/r12-mixed-recorded-base-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: poison one recorded table base'
r12_mixed_recorded_base=$(
  git -C "$TMP/r12-mixed-recorded-base-repository" rev-parse HEAD
)
if output=$(PATH="$TMP/r12-copy-build-bin:$PATH" \
  BEAN_TEST_COPY_BUILD_FROM="$R12_PRODUCTION_REPOSITORY" \
  "$TMP/r12-mixed-recorded-base-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_mixed_recorded_base" \
  --observations "$TMP/r12-mixed-recorded-base-observations.tsv" \
  --output "$TMP/r12-mixed-recorded-base-table.tsv" 2>&1); then
  fail "R12 refresh accepted mixed recorded table bases"
fi
assert_contains "R12 one recorded-table base" "$output" \
  "committed previous table has mixed base SHAs"

git clone -q --no-hardlinks \
  "$TMP/r12-committed-repository" "$TMP/r12-side-recorded-base-repository"
r12_side_tree=$(
  git -C "$TMP/r12-side-recorded-base-repository" rev-parse 'HEAD^{tree}'
)
r12_side_base=$(
  git -C "$TMP/r12-side-recorded-base-repository" \
    -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
    commit-tree "$r12_side_tree" -m 'test: unrelated recorded base'
)
git -C "$TMP/r12-side-recorded-base-repository" \
  update-ref refs/fixture/unrelated "$r12_side_base"
awk -F '\t' -v OFS='\t' -v base="$r12_side_base" '
  NR > 1 { $3 = base }
  { print }
' "$TMP/r12-side-recorded-base-repository/config/architecture/bean-supported-api.tsv" \
  >"$TMP/r12-side-recorded-base.tsv"
mv "$TMP/r12-side-recorded-base.tsv" \
  "$TMP/r12-side-recorded-base-repository/config/architecture/bean-supported-api.tsv"
git -C "$TMP/r12-side-recorded-base-repository" add \
  config/architecture/bean-supported-api.tsv
git -C "$TMP/r12-side-recorded-base-repository" \
  -c user.name='Bean Split Fixture' -c user.email='fixture@invalid' \
  commit -q -m 'test: point table at unrelated commit'
r12_side_recorded_head=$(
  git -C "$TMP/r12-side-recorded-base-repository" rev-parse HEAD
)
if output=$(PATH="$TMP/r12-copy-build-bin:$PATH" \
  BEAN_TEST_COPY_BUILD_FROM="$R12_PRODUCTION_REPOSITORY" \
  "$TMP/r12-side-recorded-base-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_side_recorded_head" \
  --observations "$TMP/r12-side-recorded-base-observations.tsv" \
  --output "$TMP/r12-side-recorded-base-table.tsv" 2>&1); then
  fail "R12 refresh accepted an unrelated recorded table base"
fi
assert_contains "R12 recorded-table ancestry" "$output" \
  "recorded previous-table base is not an ancestor of the refresh base"

r12_generated_manifest="$TMP/r12-generated-manifest.paths"
{
  git -C "$R12_PRODUCTION_REPOSITORY" show \
    "$R12_PRODUCTION_BASE:config/architecture/kalxas-extraction.paths" | sed -n '1p'
  {
    git -C "$R12_PRODUCTION_REPOSITORY" show \
      "$R12_PRODUCTION_BASE:config/architecture/kalxas-extraction.paths" | tail -n +2
    printf '%s\n' "$R12_FANOUT_MANIFEST_ROW"
    printf '%s\n' "$R12_CENSUS_MANIFEST_ROW"
  } | LC_ALL=C sort -u
} >"$r12_generated_manifest"

expect_r12_generated_validation_failure() {
  local label=$1
  local expected=$2
  local table=$3
  local output
  if output=$(BEAN_SUPPORTED_API_TABLE="$table" \
    "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
    --epoch R12 --validate-generated "$r12_generated_manifest" \
    "$R12_PRODUCTION_REPOSITORY" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
  assert_contains "$label authority" "$output" \
    "AUTHORITY PROPOSES_D02B_NOT_ACCEPTED"
}

cp "$TMP/r12-table.tsv" "$TMP/r12-stale-test-family-evidence.tsv"
perl -0pi -e \
  's/declared-cross-owner-test-edges:testFixturesImplementation:crypto,testFixturesImplementation:network-protocols,testFixturesImplementation:storage,testImplementation:consensus,testImplementation:crypto-ffi-sodium,testImplementation:ledger-conway/no-declared-cross-owner-test-edge/' \
  "$TMP/r12-stale-test-family-evidence.tsv"
expect_r12_generated_validation_failure "R12 exact test-family evidence" \
  "test-family evidence differs from exact declared graph/build" \
  "$TMP/r12-stale-test-family-evidence.tsv"

if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/r12-table.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/r12-observations.tsv" \
  "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
  --epoch R12 --validate-generated "$r12_generated_manifest" \
  "$R12_PRODUCTION_REPOSITORY" 2>&1); then
  fail "R12 generated validation accepted caller observations"
fi
assert_contains "R12 caller observations isolation" "$output" \
  "--validate-generated does not accept caller observations"

if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/r12-table.tsv" \
  BEAN_SUPPORTED_API_HERMETIC_SKIP_BYTECODE=1 \
  "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
  --epoch R12 --validate-generated "$r12_generated_manifest" \
  "$R12_PRODUCTION_REPOSITORY" 2>&1); then
  fail "R12 generated validation accepted the bytecode bypass"
fi
assert_contains "R12 bytecode bypass isolation" "$output" \
  "BEAN_SUPPORTED_API_HERMETIC_SKIP_BYTECODE is forbidden"

mkdir "$TMP/r12-fake-gradle-bin"
# shellcheck disable=SC2016
{
  printf '#!/usr/bin/env bash\n'
  printf 'printf '"'"'%%s\\n'"'"' "$@" >"${BEAN_TEST_GRADLE_ARGS:?}"\n'
  printf 'if [[ -n "${BEAN_TEST_BAD_OUTPUT:-}" ]]; then\n'
  printf '  mkdir -p "$BEAN_TEST_BAD_OUTPUT"\n'
  printf '  printf '"'"'poison\\n'"'"' >"$BEAN_TEST_BAD_OUTPUT/poison"\n'
  printf '  exit 0\n'
  printf 'fi\n'
  printf 'if [[ -n "${BEAN_TEST_COPY_BUILD_FROM:-}" ]]; then\n'
  printf '  for source_build in "$BEAN_TEST_COPY_BUILD_FROM"/*/build; do\n'
  printf '    project=$(basename "$(dirname "$source_build")")\n'
  printf '    mkdir -p "$project"\n'
  printf '    cp -R "$source_build" "$project/"\n'
  printf '  done\n'
  printf '  mkdir -p bean-index/build/classes/java/main/com/zw3rk/bean/index\n'
  printf '  printf '"'"'injected\\n'"'"' >bean-index/build/classes/java/main/com/zw3rk/bean/index/Injected.class\n'
  printf '  exit 0\n'
  printf 'fi\n'
  printf 'exit 73\n'
} >"$TMP/r12-fake-gradle-bin/gradle"
chmod +x "$TMP/r12-fake-gradle-bin/gradle"
mkdir "$TMP/r12-checker-fake-temp"
if output=$(TMPDIR="$TMP/r12-checker-fake-temp" \
  PATH="$TMP/r12-fake-gradle-bin:$PATH" \
  BEAN_TEST_GRADLE_ARGS="$TMP/r12-checker-gradle-args" \
  BEAN_SUPPORTED_API_TABLE="$TMP/r12-table.tsv" \
  "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
  --epoch R12 --validate-generated "$r12_generated_manifest" \
  "$R12_PRODUCTION_REPOSITORY" 2>&1); then
  fail "R12 checker survived its fake exact-build failure"
fi
for exact_build_flag in --no-build-cache --rerun-tasks --max-workers=1; do
  grep -Fxq -- "$exact_build_flag" "$TMP/r12-checker-gradle-args" \
    || fail "R12 checker exact build omitted $exact_build_flag"
done
if find "$TMP/r12-checker-fake-temp" -mindepth 1 -print -quit | grep -q .; then
  fail "R12 checker fake build failure left private temporary evidence"
fi
mkdir "$TMP/r12-refresh-fake-temp"
if output=$(TMPDIR="$TMP/r12-refresh-fake-temp" \
  PATH="$TMP/r12-fake-gradle-bin:$PATH" \
  BEAN_TEST_GRADLE_ARGS="$TMP/r12-refresh-gradle-args" \
  "$R12_PRODUCTION_REPOSITORY/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$R12_PRODUCTION_BASE" \
  --observations "$TMP/r12-fake-gradle-observations.tsv" \
  --output "$TMP/r12-fake-gradle-table.tsv" 2>&1); then
  fail "R12 refresh survived its fake exact-build failure"
fi
for exact_build_flag in --no-build-cache --rerun-tasks --max-workers=1; do
  grep -Fxq -- "$exact_build_flag" "$TMP/r12-refresh-gradle-args" \
    || fail "R12 refresh exact build omitted $exact_build_flag"
done
while IFS= read -r exact_census_task; do
  grep -Fxq -- "$exact_census_task" "$TMP/r12-refresh-gradle-args" \
    || fail "R12 refresh exact build omitted $exact_census_task"
done <"$R12_PRODUCTION_REPOSITORY/config/architecture/r12-census-class-tasks.txt"
for kalxas_census_task in \
  :kalxas-chain-adapter:classes \
  :kalxas-chain-model:classes; do
  grep -Fxq -- "$kalxas_census_task" "$TMP/r12-refresh-gradle-args" \
    || fail "R12 refresh exact build omitted $kalxas_census_task"
done
[[ ! -e "$TMP/r12-fake-gradle-table.tsv" \
    && ! -e "$TMP/r12-fake-gradle-observations.tsv" ]] \
  || fail "R12 fake exact-build failure left a partial pair"
if find "$TMP/r12-refresh-fake-temp" -mindepth 1 -print -quit | grep -q .; then
  fail "R12 refresh fake build failure left private temporary evidence"
fi

for bad_build_path in scripts/build attacker/.gradle; do
  bad_build_label=${bad_build_path//\//-}
  mkdir "$TMP/r12-bad-output-$bad_build_label-temp"
  if output=$(TMPDIR="$TMP/r12-bad-output-$bad_build_label-temp" \
    PATH="$TMP/r12-fake-gradle-bin:$PATH" \
    BEAN_TEST_GRADLE_ARGS="$TMP/r12-bad-output-$bad_build_label-args" \
    BEAN_TEST_BAD_OUTPUT="$bad_build_path" \
    BEAN_SUPPORTED_API_TABLE="$TMP/r12-table.tsv" \
    "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
    --epoch R12 --validate-generated "$r12_generated_manifest" \
    "$R12_PRODUCTION_REPOSITORY" 2>&1); then
    fail "R12 checker accepted unexpected ignored output $bad_build_path"
  fi
  assert_contains "R12 exact output allowlist $bad_build_path" "$output" \
    "generated build produced unexpected path: !! $bad_build_path/"
done

mkdir "$TMP/r12-injected-consumer-class-temp"
if output=$(TMPDIR="$TMP/r12-injected-consumer-class-temp" \
  PATH="$TMP/r12-fake-gradle-bin:$PATH" \
  BEAN_TEST_GRADLE_ARGS="$TMP/r12-injected-consumer-class-args" \
  BEAN_TEST_COPY_BUILD_FROM="$R12_PRODUCTION_REPOSITORY" \
  BEAN_SUPPORTED_API_TABLE="$TMP/r12-table.tsv" \
  "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
  --epoch R12 --validate-generated "$r12_generated_manifest" \
  "$R12_PRODUCTION_REPOSITORY" 2>&1); then
  fail "R12 checker accepted a consumer class without committed source"
fi
assert_contains "R12 compiled consumer source closure" "$output" \
  "compiled consumer class has no committed top-level source: bean-index:"

cp "$R12_PRODUCTION_REPOSITORY/scripts/check-dependency-direction.sh" \
  "$TMP/r12-dependency-direction-original.sh"
{
  printf '#!/usr/bin/env bash\n'
  printf 'printf '"'"'✓ dependency direction: 38 projects; 113 direct main edges; 19 declared test/integration edges; 1 live declared exceptions; fixture\\n'"'"'\n'
} >"$R12_PRODUCTION_REPOSITORY/scripts/check-dependency-direction.sh"
mkdir "$TMP/r12-checker-success-temp"
BEAN_SUPPORTED_API_TABLE="$TMP/r12-table.tsv" \
  TMPDIR="$TMP/r12-checker-success-temp" \
  "$R12_PRODUCTION_REPOSITORY/scripts/check-bean-supported-api.sh" \
  --epoch R12 --validate-generated "$r12_generated_manifest" \
  "$R12_PRODUCTION_REPOSITORY" >/dev/null \
  || fail "R12 exact-base validation consumed caller dependency-script drift"
if find "$TMP/r12-checker-success-temp" -mindepth 1 -print -quit \
    | grep -q .; then
  fail "R12 successful checker left private temporary evidence"
fi
cp "$TMP/r12-dependency-direction-original.sh" \
  "$R12_PRODUCTION_REPOSITORY/scripts/check-dependency-direction.sh"

awk -F '\t' 'NR == 1 || !($2 == "type" && !removed++)' \
  "$TMP/r12-table.tsv" >"$TMP/r12-omissive-table.tsv"
expect_r12_generated_validation_failure "R12 generated omissive observations" \
  "unclassified production dependency" "$TMP/r12-omissive-table.tsv"

cp "$TMP/r12-table.tsv" "$TMP/r12-bad-epoch.tsv"
perl -0pi -e 's/API-R12-/API-R11-/' "$TMP/r12-bad-epoch.tsv"
expect_r12_generated_validation_failure "R12 generated epoch IDs" \
  "type ID is not scoped to R12" "$TMP/r12-bad-epoch.tsv"

cp "$TMP/r12-table.tsv" "$TMP/r12-stale-meta.tsv"
perl -0pi -e \
  's/kalxas-sha256:[0-9a-f]{64}/kalxas-sha256:0000000000000000000000000000000000000000000000000000000000000000/' \
  "$TMP/r12-stale-meta.tsv"
expect_r12_generated_validation_failure "R12 generated meta hashes" \
  "missing or stale pinned hash kalxas-sha256" "$TMP/r12-stale-meta.tsv"

if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$R10_BASE" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-wrong-base.tsv" 2>&1); then
  fail "R12 refresh accepted a non-HEAD base"
fi
assert_contains "R12 exact HEAD base" "$output" "R12 --base must equal clean HEAD"

printf 'dirty\n' >"$TMP/r12-repository/untracked-dirty-marker"
if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-dirty.tsv" 2>&1); then
  fail "R12 refresh accepted a dirty worktree"
fi
assert_contains "R12 dirty worktree" "$output" "R12 refresh requires a clean worktree"
rm "$TMP/r12-repository/untracked-dirty-marker"

in_tree_output="$TMP/r12-repository/config/architecture/r12-through-output-link.tsv"
ln -s "$in_tree_output" "$TMP/r12-output-link.tsv"
if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-output-link.tsv" 2>&1); then
  fail "R12 refresh followed an output symlink into the source worktree"
fi
assert_contains "R12 output symlink" "$output" \
  "R12 --output must name a new non-symlink path"
[[ ! -e "$in_tree_output" ]] || fail "R12 output symlink created an in-tree file"

readme_before=$(shasum -a 256 "$TMP/r12-repository/README.md" | awk '{print $1}')
ln -s "$TMP/r12-repository/README.md" "$TMP/r12-observations-link.tsv"
if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$TMP/r12-observations-link.tsv" \
  --output "$TMP/r12-observations-link-output.tsv" 2>&1); then
  fail "R12 refresh followed an observations symlink into the source worktree"
fi
assert_contains "R12 observations symlink" "$output" \
  "R12 --observations must name a new non-symlink path"
readme_after=$(shasum -a 256 "$TMP/r12-repository/README.md" | awk '{print $1}')
[[ "$readme_before" == "$readme_after" ]] \
  || fail "R12 observations symlink modified its in-tree target"

if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-real-mode-input.tsv" 2>&1); then
  fail "R12 real refresh accepted caller observations"
fi
assert_contains "R12 fixture observation isolation" "$output" \
  "R12 --observations-input is fixture-only"

if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$TMP/r12-identical-target.tsv" \
  --output "$TMP/r12-identical-target.tsv" 2>&1); then
  fail "R12 refresh accepted identical publication targets"
fi
assert_contains "R12 identical targets" "$output" \
  "R12 output and observations targets collide"
[[ ! -e "$TMP/r12-identical-target.tsv" ]] \
  || fail "R12 identical target rejection left an artifact"

mkdir "$TMP/r12-other-parent"
if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$TMP/r12-other-parent/observations.tsv" \
  --output "$TMP/r12-same-parent-output.tsv" 2>&1); then
  fail "R12 refresh accepted a cross-parent publication pair"
fi
assert_contains "R12 same publication parent" "$output" \
  "output and observations must share one canonical parent"
[[ ! -e "$TMP/r12-other-parent/observations.tsv" \
    && ! -e "$TMP/r12-same-parent-output.tsv" ]] \
  || fail "R12 cross-parent rejection left a partial artifact"

wait_for_file() {
  local path=$1
  local pid=$2
  local label=$3
  for _ in $(seq 1 2000); do
    [[ -f "$path" ]] && return 0
    kill -0 "$pid" 2>/dev/null || fail "$label exited before its barrier"
    sleep 0.01
  done
  fail "$label did not reach its barrier"
}

mkdir "$TMP/r12-preinstalled-symlink-temp" \
  "$TMP/r12-preinstalled-symlink-attacker"
printf 'attacker symlink target\n' \
  >"$TMP/r12-preinstalled-symlink-attacker/attacker-marker"
TMPDIR="$TMP/r12-preinstalled-symlink-temp" \
  "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --observations "$TMP/r12-preinstalled-symlink-observations.tsv" \
  --output "$TMP/r12-preinstalled-symlink-table.tsv" \
  --fixture-temp-root-barrier \
    "$TMP/r12-preinstalled-symlink-ready" \
    "$TMP/r12-preinstalled-symlink-continue" \
  >"$TMP/r12-preinstalled-symlink.log" 2>&1 &
preinstalled_symlink_pid=$!
wait_for_file "$TMP/r12-preinstalled-symlink-ready" \
  "$preinstalled_symlink_pid" "R12 preinstalled exact-root symlink"
preinstalled_symlink_root=$(find "$TMP/r12-preinstalled-symlink-temp" \
  -mindepth 1 -maxdepth 1 -type d \
  -name 'bean-supported-api-r12.*' -print -quit)
[[ -n "$preinstalled_symlink_root" ]] \
  || fail "R12 preinstalled symlink exposed no private temp root"
ln -s "$TMP/r12-preinstalled-symlink-attacker" \
  "$preinstalled_symlink_root/exact-base"
touch "$TMP/r12-preinstalled-symlink-continue"
if wait "$preinstalled_symlink_pid"; then
  fail "R12 refresh accepted a preinstalled exact-root symlink"
fi
assert_contains "R12 exclusive exact-root creation" \
  "$(<"$TMP/r12-preinstalled-symlink.log")" \
  "cannot exclusively create exact-base"
[[ "$(cat "$TMP/r12-preinstalled-symlink-attacker/attacker-marker")" == \
    "attacker symlink target" ]] \
  || fail "R12 cleanup followed a preinstalled exact-root symlink"
[[ ! -e "$TMP/r12-preinstalled-symlink-table.tsv" \
    && ! -e "$TMP/r12-preinstalled-symlink-observations.tsv" ]] \
  || fail "R12 preinstalled symlink left a partial pair"

mkdir "$TMP/r12-refresh-evidence-temp"
TMPDIR="$TMP/r12-refresh-evidence-temp" \
  "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --observations "$TMP/r12-refresh-evidence-observations.tsv" \
  --output "$TMP/r12-refresh-evidence-table.tsv" \
  --fixture-evidence-barrier \
    "$TMP/r12-refresh-evidence-ready" "$TMP/r12-refresh-evidence-continue" \
  >"$TMP/r12-refresh-evidence-substitution.log" 2>&1 &
refresh_evidence_pid=$!
wait_for_file "$TMP/r12-refresh-evidence-ready" "$refresh_evidence_pid" \
  "R12 refresh evidence binding"
refresh_evidence_root=$(find "$TMP/r12-refresh-evidence-temp" \
  -mindepth 2 -maxdepth 2 -type d -name exact-base -print -quit)
[[ -n "$refresh_evidence_root" ]] \
  || fail "R12 refresh evidence binding exposed no exact root"
mv "$refresh_evidence_root" "$refresh_evidence_root.displaced"
mkdir "$refresh_evidence_root"
printf 'attacker evidence\n' >"$refresh_evidence_root/attacker-marker"
touch "$TMP/r12-refresh-evidence-continue"
if wait "$refresh_evidence_pid"; then
  fail "R12 refresh accepted exact evidence-root substitution"
fi
assert_contains "R12 refresh evidence-root substitution" \
  "$(<"$TMP/r12-refresh-evidence-substitution.log")" \
  "exact evidence root identity changed"
[[ "$(cat "$refresh_evidence_root/attacker-marker")" == "attacker evidence" ]] \
  || fail "R12 refresh evidence cleanup deleted replacement content"
[[ ! -e "$TMP/r12-refresh-evidence-table.tsv" \
    && ! -e "$TMP/r12-refresh-evidence-observations.tsv" ]] \
  || fail "R12 refresh evidence substitution left a partial pair"

mkdir "$TMP/r12-checker-evidence-temp"
TMPDIR="$TMP/r12-checker-evidence-temp" \
  BEAN_SUPPORTED_API_TABLE="$TMP/r12-fixture-table.tsv" \
  "$TMP/r12-repository/scripts/check-bean-supported-api.sh" \
  --epoch R12 --validate-generated "$r12_generated_manifest" \
  --fixture-evidence-barrier \
    "$TMP/r12-checker-evidence-ready" "$TMP/r12-checker-evidence-continue" \
  "$TMP/r12-repository" \
  >"$TMP/r12-checker-evidence-substitution.log" 2>&1 &
checker_evidence_pid=$!
wait_for_file "$TMP/r12-checker-evidence-ready" "$checker_evidence_pid" \
  "R12 checker evidence binding"
checker_evidence_root=$(find "$TMP/r12-checker-evidence-temp" \
  -mindepth 2 -maxdepth 2 -type d -name exact-base -print -quit)
[[ -n "$checker_evidence_root" ]] \
  || fail "R12 checker evidence binding exposed no exact root"
mv "$checker_evidence_root" "$checker_evidence_root.displaced"
mkdir "$checker_evidence_root"
printf 'attacker checker evidence\n' \
  >"$checker_evidence_root/attacker-marker"
touch "$TMP/r12-checker-evidence-continue"
if wait "$checker_evidence_pid"; then
  fail "R12 checker accepted exact evidence-root substitution"
fi
assert_contains "R12 checker evidence-root substitution" \
  "$(<"$TMP/r12-checker-evidence-substitution.log")" \
  "exact evidence root identity changed"
[[ "$(cat "$checker_evidence_root/attacker-marker")" == \
    "attacker checker evidence" ]] \
  || fail "R12 checker evidence cleanup deleted replacement content"

mkdir "$TMP/r12-object-injection-temp"
TMPDIR="$TMP/r12-object-injection-temp" \
  "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --observations "$TMP/r12-object-injection-observations.tsv" \
  --output "$TMP/r12-object-injection-table.tsv" \
  --fixture-evidence-barrier \
    "$TMP/r12-object-injection-ready" "$TMP/r12-object-injection-continue" \
  >"$TMP/r12-object-injection.log" 2>&1 &
object_injection_pid=$!
wait_for_file "$TMP/r12-object-injection-ready" "$object_injection_pid" \
  "R12 evidence object injection"
object_injection_root=$(find "$TMP/r12-object-injection-temp" \
  -mindepth 2 -maxdepth 2 -type d -name exact-base -print -quit)
[[ -n "$object_injection_root" ]] \
  || fail "R12 object injection exposed no exact root"
object_injection_tree=$(git -C "$object_injection_root" \
  rev-parse "$r12_base^{tree}")
{
  printf 'tree %s\n' "$object_injection_tree"
  printf 'author Attacker <attacker@invalid> 0 +0000\n'
  printf 'committer Attacker <attacker@invalid> 0 +0000\n'
  printf '\nobject injection\n'
} | git -C "$object_injection_root" hash-object -t commit -w --stdin \
  >"$TMP/r12-injected-object"
touch "$TMP/r12-object-injection-continue"
if wait "$object_injection_pid"; then
  fail "R12 refresh accepted an injected commit object"
fi
assert_contains "R12 exact commit-object set" \
  "$(<"$TMP/r12-object-injection.log")" \
  "commit object set is not exactly BASE and R10"
[[ ! -e "$TMP/r12-object-injection-table.tsv" \
    && ! -e "$TMP/r12-object-injection-observations.tsv" ]] \
  || fail "R12 object injection left a partial pair"

mkdir "$TMP/r12-prepopulated-evidence-temp"
TMPDIR="$TMP/r12-prepopulated-evidence-temp" \
  "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --observations "$TMP/r12-prepopulated-evidence-observations.tsv" \
  --output "$TMP/r12-prepopulated-evidence-table.tsv" \
  --fixture-evidence-barrier \
    "$TMP/r12-prepopulated-evidence-ready" \
    "$TMP/r12-prepopulated-evidence-continue" \
  >"$TMP/r12-prepopulated-evidence.log" 2>&1 &
prepopulated_evidence_pid=$!
wait_for_file "$TMP/r12-prepopulated-evidence-ready" \
  "$prepopulated_evidence_pid" "R12 prepopulated evidence"
prepopulated_evidence_root=$(find "$TMP/r12-prepopulated-evidence-temp" \
  -mindepth 2 -maxdepth 2 -type d -name exact-base -print -quit)
[[ -n "$prepopulated_evidence_root" ]] \
  || fail "R12 prepopulated evidence exposed no exact root"
mkdir -p "$prepopulated_evidence_root/node-app/build/classes/java/main"
printf 'poison\n' \
  >"$prepopulated_evidence_root/node-app/build/classes/java/main/Poison.class"
touch "$TMP/r12-prepopulated-evidence-continue"
if wait "$prepopulated_evidence_pid"; then
  fail "R12 refresh accepted prepopulated ignored build output"
fi
assert_contains "R12 prepopulated ignored evidence" \
  "$(<"$TMP/r12-prepopulated-evidence.log")" \
  "prepopulated ignored or untracked output"
[[ ! -e "$TMP/r12-prepopulated-evidence-table.tsv" \
    && ! -e "$TMP/r12-prepopulated-evidence-observations.tsv" ]] \
  || fail "R12 prepopulated evidence left a partial pair"

cp "$TMP/r12-observations.tsv" "$TMP/r12-racing-observations.tsv"
"$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-racing-observations.tsv" \
  --output "$TMP/r12-racing-observations-output.tsv" \
  --fixture-input-barrier \
    "$TMP/r12-input-ready" "$TMP/r12-input-continue" \
  >"$TMP/r12-input-race.log" 2>&1 &
input_pid=$!
wait_for_file "$TMP/r12-input-ready" "$input_pid" "R12 fixture input capture"
mv "$TMP/r12-racing-observations.tsv" \
  "$TMP/r12-racing-observations-original.tsv"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'bitgongjakso\tbean-wallet\tbean-wallet/src/main/java/com/zw3rk/bean/wallet/App.java\tproduction\tstorage\tcom.zw3rk.bean.storage.ChainDb\tstorage/src/main/java/com/zw3rk/bean/storage/ChainDb.java\tattacker-substitution\n'
} >"$TMP/r12-racing-observations.tsv"
touch "$TMP/r12-input-continue"
wait "$input_pid" \
  || {
    sed -n '1,240p' "$TMP/r12-input-race.log" >&2
    fail "R12 descriptor-bound fixture input failed after pathname substitution"
  }
rg -q $'\tcom.zw3rk.bean.cbor.CborReader\t' \
  "$TMP/r12-racing-observations-output.tsv" \
  || fail "R12 fixture input substitution lost the descriptor-captured observations"
if rg -q 'attacker-substitution|com.zw3rk.bean.storage.ChainDb' \
    "$TMP/r12-racing-observations-output.tsv"; then
  fail "R12 fixture input substitution consumed attacker pathname content"
fi

mkdir "$TMP/r12-hidden-failure-parent"
if output=$("$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$TMP/r12-hidden-failure-parent/observations.tsv" \
  --output "$TMP/r12-hidden-failure-parent/table.tsv" \
  --fixture-hidden-copy-failure output 2>&1); then
  fail "R12 refresh survived an injected hidden-copy failure"
fi
assert_contains "R12 hidden-copy injected failure" "$output" \
  "injected output hidden-copy failure"
[[ ! -e "$TMP/r12-hidden-failure-parent/table.tsv" \
    && ! -e "$TMP/r12-hidden-failure-parent/observations.tsv" ]] \
  || fail "R12 hidden-copy failure left a partial published pair"
if find "$TMP/r12-hidden-failure-parent" -mindepth 1 -maxdepth 1 \
    -name '.bean-census-*' -print -quit | grep -q .; then
  fail "R12 hidden-copy failure left a partial hidden file"
fi

mkdir "$TMP/r12-parent-original"
parent_output="$TMP/r12-parent-original/table.tsv"
parent_observations="$TMP/r12-parent-original/observations.tsv"
"$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$parent_observations" \
  --output "$parent_output" \
  --fixture-publication-barrier "$TMP/r12-parent-ready" "$TMP/r12-parent-continue" \
  >"$TMP/r12-parent-substitution.log" 2>&1 &
parent_pid=$!
wait_for_file "$TMP/r12-parent-ready" "$parent_pid" "R12 parent substitution"
mv "$TMP/r12-parent-original" "$TMP/r12-parent-displaced"
mkdir "$TMP/r12-parent-original"
printf 'attacker\n' >"$TMP/r12-parent-original/attacker-marker"
touch "$TMP/r12-parent-continue"
if wait "$parent_pid"; then
  fail "R12 refresh accepted publication parent substitution"
fi
[[ ! -e "$TMP/r12-parent-original/table.tsv" \
    && ! -e "$TMP/r12-parent-original/observations.tsv" \
    && ! -e "$TMP/r12-parent-displaced/table.tsv" \
    && ! -e "$TMP/r12-parent-displaced/observations.tsv" ]] \
  || fail "R12 parent substitution left a partial artifact"
[[ "$(cat "$TMP/r12-parent-original/attacker-marker")" == attacker ]] \
  || fail "R12 parent substitution cleanup deleted attacker content"

mkdir "$TMP/r12-temp-parent" "$TMP/r12-temp-publish"
TMPDIR="$TMP/r12-temp-parent" \
  "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$TMP/r12-temp-publish/observations.tsv" \
  --output "$TMP/r12-temp-publish/table.tsv" \
  --fixture-publication-barrier "$TMP/r12-temp-ready" "$TMP/r12-temp-continue" \
  >"$TMP/r12-temp-substitution.log" 2>&1 &
temp_pid=$!
wait_for_file "$TMP/r12-temp-ready" "$temp_pid" "R12 temp substitution"
internal_temp=$(find "$TMP/r12-temp-parent" -mindepth 1 -maxdepth 1 \
  -type d -name 'bean-supported-api-r12.*' -print -quit)
[[ -n "$internal_temp" ]] || fail "R12 temp substitution found no private temp"
mv "$internal_temp" "$internal_temp.displaced"
mkdir "$internal_temp"
printf 'attacker temp\n' >"$internal_temp/attacker-marker"
touch "$TMP/r12-temp-continue"
wait "$temp_pid" || fail "R12 inode-bound refresh failed after private temp substitution"
assert_contains "R12 substituted temp cleanup quarantine" \
  "$(<"$TMP/r12-temp-substitution.log")" \
  "cleanup quarantined private evidence"
[[ "$(cat "$internal_temp/attacker-marker")" == "attacker temp" ]] \
  || fail "R12 private-temp cleanup deleted attacker content"
[[ -s "$TMP/r12-temp-publish/table.tsv" \
    && -s "$TMP/r12-temp-publish/observations.tsv" ]] \
  || fail "R12 private temp substitution did not publish its bound pair"

mkdir "$TMP/r12-pair-parent"
pair_output="$TMP/r12-pair-parent/table.tsv"
pair_observations="$TMP/r12-pair-parent/observations.tsv"
"$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --observations "$pair_observations" \
  --output "$pair_output" \
  --fixture-second-publication-barrier \
    "$TMP/r12-second-ready" "$TMP/r12-second-continue" \
  >"$TMP/r12-second-publication.log" 2>&1 &
pair_pid=$!
wait_for_file "$TMP/r12-second-ready" "$pair_pid" "R12 second publication"
printf 'attacker second target\n' >"$pair_observations"
touch "$TMP/r12-second-continue"
if wait "$pair_pid"; then
  fail "R12 refresh accepted a failed second publication"
fi
[[ ! -e "$pair_output" ]] \
  || fail "R12 failed second publication left its first artifact"
[[ "$(cat "$pair_observations")" == "attacker second target" ]] \
  || fail "R12 rollback deleted or changed attacker content"

mkdir "$TMP/r12-fake-bin" "$TMP/r12-gnu-parent"
# shellcheck disable=SC2016
{
  printf '#!/usr/bin/env bash\n'
  printf 'printf '"'"'invoked\\n'"'"' >"${BEAN_TEST_STAT_MARKER:?}"\n'
  printf 'printf '"'"'  File: "%%s"\\n    ID: deadbeef Namelen: 255 Type: apfs\\n'"'"' "$*"\n'
} >"$TMP/r12-fake-bin/stat"
chmod +x "$TMP/r12-fake-bin/stat"
BEAN_TEST_STAT_MARKER="$TMP/r12-external-stat-invoked" \
  PATH="$TMP/r12-fake-bin:$PATH" \
  "$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --fixture-observations-input "$TMP/r12-observations.tsv" \
  --output "$TMP/r12-gnu-parent/table.tsv" >/dev/null
[[ -s "$TMP/r12-gnu-parent/table.tsv" ]] \
  || fail "R12 portable Perl identity publication produced no output"
[[ ! -e "$TMP/r12-external-stat-invoked" ]] \
  || fail "R12 identity logic invoked GNU/BSD-sensitive external stat"

{
  printf '%s\n' "$HEADER"
  printf 'API-R11-0001\ttype\t%s\tbitgongjakso\tbean-wallet\tbean-wallet/src/main/java/com/zw3rk/bean/wallet/App.java\tstorage\tcom.zw3rk.bean.storage.ChainDb\tstorage/src/main/java/com/zw3rk/bean/storage/ChainDb.java\tproposed-supported\tmalicious-carried-policy\tproject::storage@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime\tfixture\t-\tD-02A\tPROPOSED\n' \
    "$r12_base"
  printf 'META-BASE\tmeta\t%s\t-\t-\t-\t-\t-\t-\tproposal-only\tpinned-census\t-\tlockstep-0.x\t-\tfixture\tPKG-07B\tD-02A\tPROPOSED\n' \
    "$r12_base"
} >"$TMP/r12-hard-deny-previous.tsv"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'bitgongjakso\tbean-wallet\tbean-wallet/src/main/java/com/zw3rk/bean/wallet/App.java\tproduction\tstorage\tcom.zw3rk.bean.storage.ChainDb\tstorage/src/main/java/com/zw3rk/bean/storage/ChainDb.java\tfixture-carried-hard-deny\n'
} >"$TMP/r12-hard-deny-observations.tsv"
"$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --previous "$TMP/r12-hard-deny-previous.tsv" \
  --fixture-observations-input "$TMP/r12-hard-deny-observations.tsv" \
  --output "$TMP/r12-hard-deny-output.tsv" >/dev/null
hard_deny_row=$(awk -F '\t' \
  '$2 == "type" && $8 == "com.zw3rk.bean.storage.ChainDb" {
    print $10 "\t" $11 "\t" $12 "\t" $16 "\t" $18
  }' "$TMP/r12-hard-deny-output.tsv")
[[ "$hard_deny_row" == \
  $'prohibited\tinternal-implementation-not-api\t-\tLEAN-05\tREMEDIATION-REQUIRED' ]] \
  || fail "R12 refresh carried a hard-denied classification: $hard_deny_row"

# Exact API-closure rows remain authoritative only while the regenerated type census reaches their
# provider source. Preserve a live nested closure, but retire a stale source shell whose last
# downstream type use disappeared.
{
  printf '%s\n' "$HEADER"
  printf 'API-R12-0001\ttype\t%s\tkalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tcrypto\tcom.zw3rk.bean.crypto.Ed25519\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tproposed-supported\tfixture-live-provider-source\tproject::crypto@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime;api-only-jdeps-enforced\tfixture\t-\tD-02A\tPROPOSED\n' \
    "$r12_base"
  printf 'CLOSURE-API-ED25519.BACKEND\tclosure\t%s\tzw3rk\tcrypto\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tcrypto\tcom.zw3rk.bean.crypto.Ed25519.Backend\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tproposed-supported\tapi-nested-signature\tproject::crypto@0.0.1-SNAPSHOT\tlockstep-0.x\tapi-only-jdeps-enforced\tjdeps-api-only-exact-class\t-\tD-02A\tPROPOSED\n' \
    "$r12_base"
  printf 'CLOSURE-API-POOLDISTRIBUTION.POOLSTAKE\tclosure\t%s\tzw3rk\tledger-conway\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PoolDistribution.java\tledger-conway\tcom.zw3rk.bean.ledger.conway.PoolDistribution.PoolStake\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PoolDistribution.java\tproposed-supported\tapi-nested-signature\tproject::ledger-conway@0.0.1-SNAPSHOT\tlockstep-0.x\tapi-only-jdeps-enforced\tjdeps-api-only-exact-class\t-\tD-02A\tPROPOSED\n' \
    "$r12_base"
  printf 'META-BASE\tmeta\t%s\t-\t-\t-\t-\t-\t-\tproposal-only\tpinned-census\t-\tlockstep-0.x\t-\tfixture\tPKG-07B\tD-02A\tPROPOSED\n' \
    "$r12_base"
} >"$TMP/r12-source-closure-previous.tsv"
{
  printf 'consumer_owner\tconsumer_project\tconsumer_path\tscope\tprovider_project\tprovider_symbol\tprovider_source\tevidence\n'
  printf 'kalxas\tbean-index\tbean-index/src/main/java/com/zw3rk/bean/index/BeanIndexMain.java\tproduction\tcrypto\tcom.zw3rk.bean.crypto.Ed25519\tcrypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java\tfixture-live-provider-source\n'
} >"$TMP/r12-source-closure-observations.tsv"
"$TMP/r12-repository/scripts/refresh-bean-supported-api.sh" \
  --epoch R12 --base "$r12_base" \
  --previous "$TMP/r12-source-closure-previous.tsv" \
  --fixture-observations-input "$TMP/r12-source-closure-observations.tsv" \
  --output "$TMP/r12-source-closure-output.tsv" >/dev/null
rg -q $'^CLOSURE-API-ED25519[.]BACKEND\t' \
  "$TMP/r12-source-closure-output.tsv" \
  || fail "R12 refresh dropped a live provider-source API closure"
if rg -q $'^CLOSURE-API-POOLDISTRIBUTION[.]POOLSTAKE\t' \
    "$TMP/r12-source-closure-output.tsv"; then
  fail "R12 refresh retained a stale provider-source API closure"
fi

# Keep the checker fail-closed: reintroducing the stale nested row must expose its unclassified
# generated top-level source shell.
cp "$TMP/r12-source-closure-output.tsv" \
  "$TMP/r12-source-closure-reintroduced.tsv"
sed -n '/^CLOSURE-API-POOLDISTRIBUTION[.]POOLSTAKE\t/p' \
  "$TMP/r12-source-closure-previous.tsv" \
  >>"$TMP/r12-source-closure-reintroduced.tsv"
resort_table "$TMP/r12-source-closure-reintroduced.tsv"
cp "$TMP/r12-source-closure-observations.tsv" \
  "$TMP/r12-source-closure-reintroduced-observations.tsv"
printf 'zw3rk\tledger-conway\tcom.zw3rk.bean.ledger.conway.PoolDistribution.PoolStake\tapi-generated-class\tledger-conway\tcom.zw3rk.bean.ledger.conway.PoolDistribution\tledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PoolDistribution.java\tclassfile-enumeration\n' \
  >>"$TMP/r12-source-closure-reintroduced-observations.tsv"
if output=$(BEAN_SUPPORTED_API_TABLE="$TMP/r12-source-closure-reintroduced.tsv" \
  BEAN_SUPPORTED_API_OBSERVATIONS="$TMP/r12-source-closure-reintroduced-observations.tsv" \
  BEAN_SUPPORTED_API_FIXTURE_BASE="$r12_base" \
  "$TMP/r12-repository/scripts/check-bean-supported-api.sh" \
  --epoch R12 2>&1); then
  fail "R12 checker accepted a reintroduced stale provider-source closure"
fi
assert_contains "R12 stale provider-source shell remains fail-closed" "$output" \
  "unclassified generated class under proposed provider source: com.zw3rk.bean.ledger.conway.PoolDistribution"

echo "PASS: bean supported API checker fixtures"
