#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-local-artifact-publication.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-artifact-publication-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local output=$2
  local expected=$3
  [[ "$output" == *"$expected"* ]] \
    || fail "$label: expected '$expected' in output: $output"
}

write_family() {
  local repository=$1
  {
    printf 'project\tartifact_id\tkind\tstatus\trefresh_after\n'
    printf 'bean-platform\tbean-platform\tplatform\tprovisional\tLEAN05+R5+R6\n'
    printf 'cbor\tcbor\tlibrary\tprovisional\tR5+R6\n'
    printf 'consensus\tconsensus\tlibrary\tprovisional\tLEAN05+R5+R6\n'
    printf 'crypto\tcrypto\tlibrary\tprovisional\tR5+R6\n'
    printf 'crypto-ffi-sodium\tcrypto-ffi-sodium\tlibrary\tprovisional\tR5+R6\n'
    printf 'ledger-byron\tledger-byron\tlibrary\tprovisional\tR5+R6\n'
    printf 'ledger-conway\tledger-conway\tlibrary\tprovisional\tR5+R6\n'
    printf 'ledger-dijkstra\tledger-dijkstra\tlibrary\tprovisional\tR5+R6\n'
    printf 'network-mux\tnetwork-mux\tlibrary\tprovisional\tR5+R6\n'
    printf 'network-protocols\tnetwork-protocols\tlibrary\tprovisional\tR5+R6\n'
    printf 'node-diffusion\tnode-diffusion\tlibrary\tprovisional\tLEAN05+R5+R6\n'
    printf 'node-observability-api\tnode-observability-api\tlibrary\tprovisional\tLEAN05+R6\n'
    printf 'plutus-uplc\tplutus-uplc\tlibrary\tprovisional\tR5+R6\n'
    printf 'storage\tstorage\tlibrary\tprovisional\tLEAN05+R5+R6\n'
  } >"$repository/config/architecture/zw3rk-artifact-family.tsv"
}

write_layers() {
  local repository=$1
  {
    printf 'project\tlayer\ttarget_owner\trole\tdisposition\texceptional_outgoing_edges'
    printf '\texception_owner\tremoval_package\tremoval_predicate\n'
    while IFS=$'\t' read -r project _; do
      [[ "$project" == "project" ]] && continue
      printf '%s\t0\tzw3rk\tfixture\tretain\t-\t-\t-\t-\n' "$project"
    done <"$repository/config/architecture/zw3rk-artifact-family.tsv"
    printf 'bean-index\t5\tkalxas\tindex-application\tmove\t-\t-\t-\t-\n'
  } >"$repository/config/architecture/module-layers.tsv"
}

write_module() {
  local repository=$1
  local module=$2
  mkdir -p "$repository/$module"
  printf 'plugins { id("cardano-bean.local-publication") }\n' \
    >"$repository/$module/build.gradle.kts"
}

fresh_positive() {
  local name=$1
  local repository="$TMP/$name"
  mkdir -p \
    "$repository/config/architecture" \
    "$repository/buildSrc/src/main/kotlin" \
    "$repository/bean-platform"
  write_family "$repository"
  write_layers "$repository"
  {
    printf 'rootProject.name = "fixture"\n'
    printf 'include("bean-platform", "cbor", "consensus", "crypto", '
    printf '"crypto-ffi-sodium", "ledger-byron", "ledger-conway", '
    printf '"ledger-dijkstra", "network-mux", "network-protocols", '
    printf '"node-diffusion", "node-observability-api", "plutus-uplc", "storage")\n'
  } >"$repository/settings.gradle.kts"
  {
    printf 'allprojects {\n'
    printf '  group = "com.zw3rk.bean"\n'
    printf '  version = "0.1.0-cut.aaaaaaaaaaaa"\n'
    printf '}\n'
  } >"$repository/build.gradle.kts"
  {
    # shellcheck disable=SC2016
    printf 'plugins { `maven-publish` }\n'
    printf 'publishing.repositories.maven {\n'
    printf '  url = rootProject.layout.buildDirectory.dir("cut04/maven-staging").get().asFile.toURI()\n'
    printf '}\n'
  } >"$repository/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts"
  {
    # shellcheck disable=SC2016
    printf 'plugins { `java-platform`; id("cardano-bean.local-publication") }\n'
    printf 'val family = rootProject.file("config/architecture/zw3rk-artifact-family.tsv")\n'
    printf 'check(family.isFile)\n'
  } >"$repository/bean-platform/build.gradle.kts"
  local module
  for module in \
    cbor consensus crypto crypto-ffi-sodium ledger-byron ledger-conway ledger-dijkstra \
    network-mux network-protocols node-diffusion node-observability-api plutus-uplc storage; do
    write_module "$repository" "$module"
  done
  printf '%s\n' "$repository"
}

expect_failure() {
  local label=$1
  local repository=$2
  local expected=$3
  local output
  if output=$("$CHECKER" "$repository" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

[[ -x "$CHECKER" ]] || fail "missing checker: $CHECKER"

positive=$(fresh_positive positive)
positive_output=$("$CHECKER" "$positive" 2>&1) \
  || fail "positive fixture failed: $positive_output"
assert_contains "positive fixture" "$positive_output" \
  "PASS: local artifact publication boundary"

for forbidden in node-app testkit bean-commons bean-wallet bean-index relay-app sentry-agent; do
  fixture=$(fresh_positive "forbidden-$forbidden")
  printf '%s\t%s\tlibrary\tprovisional\tR5+R6\n' "$forbidden" "$forbidden" \
    >>"$fixture/config/architecture/zw3rk-artifact-family.tsv"
  expect_failure "forbidden project $forbidden" "$fixture" \
    "forbidden publication project: $forbidden"
done

non_zw3rk_testkit=$(fresh_positive non-zw3rk-testkit)
mkdir -p "$non_zw3rk_testkit/bean-index"
printf "dependencies { testImplementation(project(':testkit')) }\n" \
  >"$non_zw3rk_testkit/bean-index/build.gradle.kts"
expect_failure "non-zw3rk testkit dependency" "$non_zw3rk_testkit" \
  "non-zw3rk project depends on private zw3rk testkit: bean-index"

missing_plutus=$(fresh_positive missing-plutus)
sed '/^plutus-uplc	/d' "$missing_plutus/config/architecture/zw3rk-artifact-family.tsv" \
  >"$missing_plutus/config/architecture/zw3rk-artifact-family.tsv.next"
mv "$missing_plutus/config/architecture/zw3rk-artifact-family.tsv.next" \
  "$missing_plutus/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "plutus closure is mandatory" "$missing_plutus" \
  "required publication project missing: plutus-uplc"

missing_observability=$(fresh_positive missing-observability)
sed '/^node-observability-api	/d' \
  "$missing_observability/config/architecture/zw3rk-artifact-family.tsv" \
  >"$missing_observability/config/architecture/zw3rk-artifact-family.tsv.next"
mv "$missing_observability/config/architecture/zw3rk-artifact-family.tsv.next" \
  "$missing_observability/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "observability seam is mandatory" "$missing_observability" \
  "required publication project missing: node-observability-api"

duplicate=$(fresh_positive duplicate)
printf 'storage\tstorage\tlibrary\tprovisional\tLEAN05+R5+R6\n' \
  >>"$duplicate/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "duplicate row" "$duplicate" "duplicate publication project: storage"

unsorted=$(fresh_positive unsorted)
awk 'NR == 2 { first = $0; next } NR == 3 { print; print first; next } { print }' \
  "$unsorted/config/architecture/zw3rk-artifact-family.tsv" \
  >"$unsorted/config/architecture/zw3rk-artifact-family.tsv.next"
mv "$unsorted/config/architecture/zw3rk-artifact-family.tsv.next" \
  "$unsorted/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "unsorted rows" "$unsorted" "rows are not in deterministic byte order"

malformed=$(fresh_positive malformed)
printf 'broken\trow\n' >>"$malformed/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "malformed row" "$malformed" "expected 5 tab-separated fields"

missing_plugin=$(fresh_positive missing-plugin)
# shellcheck disable=SC2016
printf 'plugins { `java-library` }\n' >"$missing_plugin/cbor/build.gradle.kts"
expect_failure "allowlisted module missing plugin" "$missing_plugin" \
  "allowlisted project lacks explicit local-publication plugin: cbor"

extra_plugin=$(fresh_positive extra-plugin)
write_module "$extra_plugin" bean-wallet
expect_failure "unlisted module applies plugin" "$extra_plugin" \
  "unlisted project applies local-publication plugin: bean-wallet"

for forbidden_token in mavenLocal includeBuild dependencySubstitution; do
  fixture=$(fresh_positive "fallback-$forbidden_token")
  printf '%s()\n' "$forbidden_token" >>"$fixture/settings.gradle.kts"
  expect_failure "forbidden fallback $forbidden_token" "$fixture" \
    "forbidden publication fallback token: $forbidden_token"
done

for mutable in '0.1.+' 'latest.release' '[0.1,0.2]' '0.1.0-SNAPSHOT'; do
  fixture=$(fresh_positive "mutable-${mutable//[^A-Za-z0-9]/-}")
  printf 'val forbiddenCoordinate = "%s"\n' "$mutable" >>"$fixture/build.gradle.kts"
  expect_failure "mutable coordinate $mutable" "$fixture" \
    "mutable publication coordinate or version"
done

outside_staging=$(fresh_positive outside-staging)
printf 'publishing.repositories.maven { url = uri("/tmp/final") }\n' \
  >>"$outside_staging/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts"
expect_failure "direct final repository" "$outside_staging" \
  "publication repository must be the fixed build-local CUT04 staging root"

printf 'PASS: local artifact publication fixtures\n'
