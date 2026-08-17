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
    printf 'project\tartifact_id\tkind\tstatus\tacceptance_basis\n'
    printf 'bean-platform\tbean-platform\tplatform\taccepted\tADR-0041+LEAN05+R12\n'
    printf 'cbor\tcbor\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'consensus\tconsensus\tlibrary\taccepted\tADR-0041+LEAN05+R12\n'
    printf 'crypto\tcrypto\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'crypto-ffi-sodium\tcrypto-ffi-sodium\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'ledger-byron\tledger-byron\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'ledger-conway\tledger-conway\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'ledger-dijkstra\tledger-dijkstra\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'network-mux\tnetwork-mux\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'network-protocols\tnetwork-protocols\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'node-diagnostics\tnode-diagnostics\tlibrary\taccepted\tADR-0041+LEAN05+R12\n'
    printf 'node-diffusion\tnode-diffusion\tlibrary\taccepted\tADR-0041+LEAN05+R12\n'
    printf 'node-observability-api\tnode-observability-api\tlibrary\taccepted\tADR-0041+LEAN05+R12\n'
    printf 'plutus-uplc\tplutus-uplc\tlibrary\taccepted\tADR-0041+R12\n'
    printf 'storage\tstorage\tlibrary\taccepted\tADR-0041+LEAN05+R12\n'
  } >"$repository/config/architecture/zw3rk-artifact-family.tsv"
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
    "$repository/gradle" \
    "$repository/bean-platform"
  write_family "$repository"
  {
    printf 'rootProject.name = "fixture"\n'
    printf 'include("bean-platform", "cbor", "consensus", "crypto", '
    printf '"crypto-ffi-sodium", "ledger-byron", "ledger-conway", '
    printf '"ledger-dijkstra", "network-mux", "network-protocols", '
    printf '"node-diagnostics", "node-diffusion", "node-observability-api", '
    printf '"plutus-uplc", "storage")\n'
  } >"$repository/settings.gradle.kts"
  printf '// fixture zw3rk artifact repository boundary\n' \
    >"$repository/gradle/zw3rk-cut-repository.settings.gradle.kts"
  {
    printf 'val sourceSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"\n'
    # shellcheck disable=SC2016
    printf 'val cutVersion = "0.1.0-cut.${sourceSha.take(12)}"\n'
    printf 'allprojects {\n'
    printf '  group = "com.zw3rk.bean"\n'
    printf '  version = cutVersion\n'
    printf '}\n'
  } >"$repository/build.gradle.kts"
  {
    # shellcheck disable=SC2016
    printf 'plugins { `maven-publish` }\n'
    printf 'artifactId = familyRow.artifactId\n'
    printf 'publishing.repositories.maven {\n'
    printf '  url = rootProject.layout.buildDirectory.dir("cut04/maven-staging").get().asFile.toURI()\n'
    printf '}\n'
  } >"$repository/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts"
  {
    # shellcheck disable=SC2016
    printf 'plugins { `java-platform`; id("cardano-bean.local-publication") }\n'
    printf 'val family = rootProject.file("config/architecture/zw3rk-artifact-family.tsv")\n'
    printf 'check(family.isFile)\n'
    printf 'dependencies { constraints {\n'
    printf '  family.filter { library -> library.kind == "library" }\n'
    printf '    .forEach { library ->\n'
    # shellcheck disable=SC2016
    printf '    api("${project.group}:${library.artifactId}:${project.version}")\n'
    printf '  }\n'
    printf '} }\n'
  } >"$repository/bean-platform/build.gradle.kts"
  local module
  for module in \
    cbor consensus crypto crypto-ffi-sodium ledger-byron ledger-conway ledger-dijkstra \
    network-mux network-protocols node-diagnostics node-diffusion node-observability-api \
    plutus-uplc storage; do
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

provisional=$(fresh_positive provisional)
sed 's/\taccepted\t/\tprovisional\t/g' \
  "$provisional/config/architecture/zw3rk-artifact-family.tsv" \
  >"$provisional/config/architecture/zw3rk-artifact-family.tsv.next"
mv "$provisional/config/architecture/zw3rk-artifact-family.tsv.next" \
  "$provisional/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "provisional family" "$provisional" \
  "artifact status must be accepted: provisional"

mixed=$(fresh_positive mixed)
sed 's/^cbor\tcbor\tlibrary\taccepted\t/cbor\tcbor\tlibrary\tprovisional\t/' \
  "$mixed/config/architecture/zw3rk-artifact-family.tsv" \
  >"$mixed/config/architecture/zw3rk-artifact-family.tsv.next"
mv "$mixed/config/architecture/zw3rk-artifact-family.tsv.next" \
  "$mixed/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "mixed family status" "$mixed" \
  "artifact status must be accepted: provisional"

unknown=$(fresh_positive unknown-status)
sed 's/^cbor\tcbor\tlibrary\taccepted\t/cbor\tcbor\tlibrary\tapproved\t/' \
  "$unknown/config/architecture/zw3rk-artifact-family.tsv" \
  >"$unknown/config/architecture/zw3rk-artifact-family.tsv.next"
mv "$unknown/config/architecture/zw3rk-artifact-family.tsv.next" \
  "$unknown/config/architecture/zw3rk-artifact-family.tsv"
expect_failure "unknown family status" "$unknown" \
  "artifact status must be accepted: approved"

# Any project outside the accepted family is rejected, whether it is an in-tree project that is
# deliberately not published (node-app, testkit, benchmark) or a name this repository does not carry
# at all. The checker holds one allowlist, so these need no maintained denylist to stay honest.
for outside in node-app testkit benchmark ledger-api out-of-family-service; do
  fixture=$(fresh_positive "outside-$outside")
  printf '%s\t%s\tlibrary\taccepted\tADR-0041+R12\n' "$outside" "$outside" \
    >>"$fixture/config/architecture/zw3rk-artifact-family.tsv"
  expect_failure "out-of-family project $outside" "$fixture" \
    "publication project is outside the accepted artifact family: $outside"
done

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
printf 'storage\tstorage\tlibrary\taccepted\tADR-0041+LEAN05+R12\n' \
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
write_module "$extra_plugin" out-of-family-service
expect_failure "unlisted module applies plugin" "$extra_plugin" \
  "unlisted project applies local-publication plugin: out-of-family-service"

wrong_group=$(fresh_positive wrong-group)
sed 's/group = "com.zw3rk.bean"/group = "example.invalid"/' \
  "$wrong_group/build.gradle.kts" >"$wrong_group/build.gradle.kts.next"
mv "$wrong_group/build.gradle.kts.next" "$wrong_group/build.gradle.kts"
expect_failure "publication group drift" "$wrong_group" \
  "publication group must be com.zw3rk.bean"

wrong_version=$(fresh_positive wrong-version)
sed 's/0.1.0-cut/0.2.0-cut/' \
  "$wrong_version/build.gradle.kts" >"$wrong_version/build.gradle.kts.next"
mv "$wrong_version/build.gradle.kts.next" "$wrong_version/build.gradle.kts"
expect_failure "publication version drift" "$wrong_version" \
  "publication version must derive from exact source SHA"

missing_platform_plugin=$(fresh_positive missing-platform-plugin)
# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
sed 's/`java-platform`;//' "$missing_platform_plugin/bean-platform/build.gradle.kts" \
  >"$missing_platform_plugin/bean-platform/build.gradle.kts.next"
mv "$missing_platform_plugin/bean-platform/build.gradle.kts.next" \
  "$missing_platform_plugin/bean-platform/build.gradle.kts"
expect_failure "missing java-platform plugin" "$missing_platform_plugin" \
  "bean-platform lacks java-platform plugin"

missing_platform_constraint=$(fresh_positive missing-platform-constraint)
# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
sed '/api("${project.group}:${library.artifactId}:${project.version}")/d' \
  "$missing_platform_constraint/bean-platform/build.gradle.kts" \
  >"$missing_platform_constraint/bean-platform/build.gradle.kts.next"
mv "$missing_platform_constraint/bean-platform/build.gradle.kts.next" \
  "$missing_platform_constraint/bean-platform/build.gradle.kts"
expect_failure "missing immutable platform constraint" "$missing_platform_constraint" \
  "bean-platform lacks immutable family constraints"

missing_publish_plugin=$(fresh_positive missing-publish-plugin)
# shellcheck disable=SC2016 # Exact Kotlin source literal; shell expansion would be wrong.
sed 's/`maven-publish`/`java-library`/' \
  "$missing_publish_plugin/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts" \
  >"$missing_publish_plugin/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts.next"
mv "$missing_publish_plugin/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts.next" \
  "$missing_publish_plugin/buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts"
expect_failure "missing maven-publish plugin" "$missing_publish_plugin" \
  "local-publication convention lacks maven-publish plugin"

for forbidden_token in mavenLocal includeBuild useTarget 'substitute(' flatDir sourceControl; do
  fixture=$(fresh_positive "fallback-$forbidden_token")
  printf '%s()\n' "$forbidden_token" >>"$fixture/settings.gradle.kts"
  expect_failure "forbidden fallback $forbidden_token" "$fixture" \
    "forbidden publication fallback token: $forbidden_token"
done

sibling=$(fresh_positive sibling-fallback)
printf 'maven { url = uri("../sibling-repository") }\n' >>"$sibling/settings.gradle.kts"
expect_failure "sibling repository fallback" "$sibling" \
  "forbidden sibling repository fallback"

project_fallback=$(fresh_positive project-fallback)
printf 'dependencies { api(project(":cbor")) }\n' \
  >>"$project_fallback/bean-platform/build.gradle.kts"
expect_failure "platform project fallback" "$project_fallback" \
  "bean-platform must constrain immutable coordinates, not projects"

file_fallback=$(fresh_positive file-fallback)
printf 'dependencies { api(files("../cbor.jar")) }\n' \
  >>"$file_fallback/bean-platform/build.gradle.kts"
expect_failure "platform file fallback" "$file_fallback" \
  "forbidden publication fallback token: files("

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
