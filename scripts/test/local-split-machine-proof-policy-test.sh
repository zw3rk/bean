#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
POLICY="$ROOT/scripts/architecture/local-split-machine-proof-policy.pl"
CHECKER="$ROOT/scripts/check-bean-supported-api.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-machine-proof-policy-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected', got: $output"
}

table="$TMP/table.tsv"
family="$TMP/family.tsv"
base=1111111111111111111111111111111111111111
header=$'id\tkind\tbase_sha\tconsumer_owner\tconsumer_project\tconsumer_path\tprovider_project\tprovider_symbol\tprovider_source\tclassification\tpurpose\tartifact\tcompatibility\tclosure\tevidence\tremediation\tdecision\tstatus'
{
  printf '%s\n' "$header"
  printf 'ARTIFACT-ADAPTER\tartifact\t%s\tkalxas\tbean-index\t-\tconsensus\tcandidate-artifact\tconsensus/build.gradle.kts\tadapter-needed\tprovider-artifact-budget\tproject::consensus@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\tPKG-07B,PKG-16B\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'ARTIFACT-CBOR\tartifact\t%s\tkalxas\tbean-index\t-\tcbor\tcandidate-artifact\tcbor/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::cbor@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\tPKG-16B\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'ARTIFACT-NODE.DIAGNOSTICS\tartifact\t%s\tbitgongjakso\tnode-ops-tools\t-\tnode-diagnostics\tcandidate-artifact\tnode-diagnostics/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::node-diagnostics@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\t-\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'ARTIFACT-NODE.APP\tartifact\t%s\tbitgongjakso\tnode-ops-tools\t-\tnode-app\tcandidate-artifact\tnode-app/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::node-app@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\t-\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'ARTIFACT-UNKNOWN\tartifact\t%s\tkalxas\tbean-index\t-\tunknown-provider\tcandidate-artifact\tunknown-provider/build.gradle.kts\tproposed-supported\tprovider-artifact-budget\tproject::unknown-provider@0.0.1-SNAPSHOT\tlockstep-0.x\tapi+runtime;resolved-not-machine-verified\ttype-row-derived\t-\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'CLOSURE-API-EXAMPLE\tclosure\t%s\tzw3rk\tcbor\tcbor/src/main/java/Example.java\tcbor\texample.Api\tcbor/src/main/java/Example.java\tproposed-supported\tapi-provider-signature\tproject::cbor@0.0.1-SNAPSHOT\tlockstep-0.x\tapi-only-jdeps-enforced\tjdeps-api-only-exact-class\t-\tD-02A\tPROPOSED\n' "$base"
  printf 'CLOSURE-CURRENT\tclosure\t%s\t-\t-\t-\tgradle\tall-resolvable-configurations\tsettings.gradle.kts\toverapproximation\tdeclared-only-resolved-not-measured\t-\tlockstep-0.x\tcompile+runtime\tsettings-sha256:fixture;build-tree-sha256:fixture\tPKG-16C,PKG-16D\tD-02A\tOVERAPPROXIMATION\n' "$base"
  printf 'CONFIG-BEAN.INDEX-COMPILECLASSPATH\tconfiguration\t%s\tkalxas\tbean-index\tbean-index/build.gradle.kts\tgradle\tcompileClasspath\tbean-index/build.gradle.kts\toverapproximation\tproduction-compile\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tbuild-script+java-conventions\tPKG-16C\tD-02A\tOVERAPPROXIMATION\n' "$base"
  printf 'CONFIG-BEAN.WALLET-RUNTIMECLASSPATH\tconfiguration\t%s\tbitgongjakso\tbean-wallet\tbean-wallet/build.gradle.kts\tgradle\truntimeClasspath\tbean-wallet/build.gradle.kts\toverapproximation\tproduction-runtime\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tbuild-script+java-conventions\tPKG-16D\tD-02A\tOVERAPPROXIMATION\n' "$base"
  printf 'CONFIG-FORGED-REMEDIATION\tconfiguration\t%s\tkalxas\tbean-index\tbean-index/build.gradle.kts\tgradle\truntimeClasspath\tbean-index/build.gradle.kts\toverapproximation\tproduction-runtime\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tfixture\tPKG-07B,PKG-16C\tD-02A\tOVERAPPROXIMATION\n' "$base"
  printf 'CONFIG-FORGED-STATUS\tconfiguration\t%s\tkalxas\tbean-index\tbean-index/build.gradle.kts\tgradle\ttest-family\tbean-index/build.gradle.kts\toverapproximation\ttest\t-\tlockstep-0.x\tdeclared-current;resolved-not-machine-verified\tfixture\tPKG-16C\tD-02A\tBLOCKED-D04B\n' "$base"
  printf 'DIST-BITGONG\tdistribution\t%s\tbitgongjakso\tbean-wallet+node-ops-forge+node-ops-tools+relay-app+tx-fuzzer\t-\tgradle\tapplication+installDist+JavaExec\t-\toverapproximation\tinventory-not-path-sliced-closure\t-\tlockstep-0.x\truntimeClasspath+applicationDefaultJvmArgs+native-access\tr12-committed-application-plugin-inventory\tPKG-16D\tD-02A\tOVERAPPROXIMATION\n' "$base"
  printf 'DIST-KALXAS\tdistribution\t%s\tkalxas\tbean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+sentry-validator\t-\tgradle\tapplication+installDist+JavaExec\t-\toverapproximation\tdestination-closure-not-measured\t-\tlockstep-0.x\truntimeClasspath+applicationDefaultJvmArgs+native-access\tr12-committed-application-plugin-inventory\tPKG-16C\tD-02A\tOVERAPPROXIMATION\n' "$base"
  printf 'NATIVE-CRYPTO\tnative\t%s\tkalxas+bitgongjakso\tcrypto-ffi-sodium\t-\tcrypto-ffi-sodium\tlibsodium+blst+ed25519batch+libsecp256k1\tcrypto-ffi-sodium/src/main/java\trequired\tnative-runtime-closure-manual\tproject::crypto-ffi-sodium@0.0.1-SNAPSHOT\tlockstep-0.x\tmacos-aarch64+linux-x86_64+linux-aarch64\tbase-source-scan+flake-native-bundle+System.mapLibraryName+FFM+enable-native-access\tPKG-16,PKG-16B\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'NATIVE-NODE.DIFFUSION\tnative\t%s\tbitgongjakso\tnode-diffusion\t-\tnode-diffusion\tmacos-libproc+FFM\tnode-diffusion/src/main/java/com/zw3rk/bean/node/ProcessMemory.java\trequired\tnative-runtime-closure-manual\tproject::node-diffusion@0.0.1-SNAPSHOT\tlockstep-0.x\tmacos-aarch64+macos-x86_64;linux-procfs-no-shared-library\tbase-source-scan+libproc+FFM+enable-native-access\tPKG-16,PKG-16B\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'NATIVE-STORAGE\tnative\t%s\tkalxas+bitgongjakso\tstorage\t-\tstorage\tFFM-mmap\tstorage/src/main/java\trequired\tnative-access-manual-no-shared-library\tproject::storage@0.0.1-SNAPSHOT\tlockstep-0.x\tenable-native-access=ALL-UNNAMED\tADR-0008+ADR-0010\tPKG-16\tD-02A\tBLOCKED-D06\n' "$base"
  printf 'TYPE-BLOCKED\ttype\t%s\tkalxas\tbean-index\tbean-index/src/main/java/Use.java\tstorage\texample.Internal\tstorage/src/main/java/Internal.java\tadapter-needed\tinternal\tproject::storage@0.0.1-SNAPSHOT\tlockstep-0.x\tcompile+runtime\tfixture\tPKG-14\tD-02A\tREMEDIATION-REQUIRED\n' "$base"
} >"$table"
{
  printf 'project\tartifact_id\tkind\tstatus\tacceptance_basis\n'
  printf 'cbor\tcbor\tlibrary\taccepted\tADR-0041+R12\n'
  printf 'consensus\tconsensus\tlibrary\taccepted\tADR-0041+R12\n'
  printf 'node-diagnostics\tnode-diagnostics\tlibrary\taccepted\tADR-0041+R12\n'
  printf 'node-app\tnode-app\tapplication\texcluded\tLEAN-05\n'
} >"$family"

expected=$(
  printf '%s\n' \
    ARTIFACT-CBOR \
    ARTIFACT-NODE.DIAGNOSTICS \
    CLOSURE-CURRENT \
    CONFIG-BEAN.INDEX-COMPILECLASSPATH \
    CONFIG-BEAN.WALLET-RUNTIMECLASSPATH
)
actual=$("$POLICY" \
  --table "$table" \
  --artifact-family "$family" \
  --scope artifact+configuration+global-closure)
[[ "$actual" == "$expected" ]] \
  || fail "machine-proof policy discharged an ineligible row: $actual"

full_expected=$(
  printf '%s\n' \
    ARTIFACT-CBOR \
    ARTIFACT-NODE.DIAGNOSTICS \
    CLOSURE-CURRENT \
    CONFIG-BEAN.INDEX-COMPILECLASSPATH \
    CONFIG-BEAN.WALLET-RUNTIMECLASSPATH \
    DIST-BITGONG \
    DIST-KALXAS \
    NATIVE-CRYPTO \
    NATIVE-NODE.DIFFUSION \
    NATIVE-STORAGE
)
full_actual=$(
  "$POLICY" \
    --table "$table" \
    --artifact-family "$family" \
    --scope artifact+configuration+native+distribution+global-closure \
    --native-rows NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE \
    --distribution-rows DIST-BITGONG,DIST-KALXAS
)
[[ "$full_actual" == "$full_expected" ]] \
  || fail "full machine-proof policy discharged the wrong rows: $full_actual"

expect_failure "full proof requires native rows" "--native-rows is required" \
  "$POLICY" \
  --table "$table" \
  --artifact-family "$family" \
  --scope artifact+configuration+native+distribution+global-closure \
  --distribution-rows DIST-BITGONG,DIST-KALXAS
expect_failure "full proof rejects partial native rows" \
  "native proof rows differ from the exact scope" \
  "$POLICY" \
  --table "$table" \
  --artifact-family "$family" \
  --scope artifact+configuration+native+distribution+global-closure \
  --native-rows NATIVE-CRYPTO,NATIVE-STORAGE \
  --distribution-rows DIST-BITGONG,DIST-KALXAS

forged_table="$TMP/forged-table.tsv"
cp "$table" "$forged_table"
perl -0pi -e \
  's/NATIVE-STORAGE\tnative\t([^\n]*?)\tADR-0008\+ADR-0010\tPKG-16\t/NATIVE-STORAGE\tnative\t$1\tforged\tPKG-16\t/' \
  "$forged_table"
expect_failure "full proof rejects forged native semantics" \
  "R12 native row differs from the exact machine-proof contract: NATIVE-STORAGE" \
  "$POLICY" \
  --table "$forged_table" \
  --artifact-family "$family" \
  --scope artifact+configuration+native+distribution+global-closure \
  --native-rows NATIVE-CRYPTO,NATIVE-NODE.DIFFUSION,NATIVE-STORAGE \
  --distribution-rows DIST-BITGONG,DIST-KALXAS

expect_failure "acceptance requires R12" \
  "--local-split-acceptance-bundle requires --epoch R12" \
  "$CHECKER" --local-split-acceptance-bundle "$TMP/absent"
expect_failure "acceptance requires strict mode" \
  "--local-split-acceptance-bundle requires --require-remediated" \
  "$CHECKER" --epoch R12 --local-split-acceptance-bundle "$TMP/absent"
expect_failure "acceptance forbids fixtures" \
  "--local-split-acceptance-bundle is unavailable in fixture mode" \
  env BEAN_SUPPORTED_API_FIXTURE_BASE="$base" \
  "$CHECKER" --epoch R12 --require-remediated \
  --local-split-acceptance-bundle "$TMP/absent"

printf 'PASS: local split machine-proof policy fixtures\n'
