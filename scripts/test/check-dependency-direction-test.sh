#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
CHECKER="$ROOT/scripts/check-dependency-direction.sh"
FIXTURE="$ROOT/scripts/test/fixtures/dependency-direction/valid"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-dependency-direction-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local haystack=$2
  local needle=$3
  if [[ "$haystack" != *"$needle"* ]]; then
    printf 'FAIL: %s\nexpected output containing: %s\nactual output:\n%s\n' \
      "$label" "$needle" "$haystack" >&2
    exit 1
  fi
}

assert_not_contains() {
  local label=$1
  local haystack=$2
  local needle=$3
  if [[ "$haystack" == *"$needle"* ]]; then
    printf 'FAIL: %s\nunexpected output containing: %s\nactual output:\n%s\n' \
      "$label" "$needle" "$haystack" >&2
    exit 1
  fi
}

fresh_fixture() {
  local name=$1
  local destination="$TMP/$name"
  cp -R "$FIXTURE" "$destination"
  printf '%s\n' "$destination"
}

expect_failure() {
  local label=$1
  local fixture_root=$2
  local expected=$3
  local output
  if output=$("$CHECKER" "$fixture_root" 2>&1); then
    printf 'FAIL: %s unexpectedly passed\noutput:\n%s\n' "$label" "$output" >&2
    exit 1
  fi
  assert_contains "$label" "$output" "$expected"
}

add_private_testkit_project() {
  local fixture_root=$1
  printf '\ninclude("testkit")\n' >>"$fixture_root/settings.gradle.kts"
  mkdir -p "$fixture_root/testkit"
  printf 'plugins { java }\n' >"$fixture_root/testkit/build.gradle.kts"
  printf 'testkit\t0\tzw3rk\ttest-fixture-library\tretain\t-\t-\t-\t-\n' \
    >>"$fixture_root/config/architecture/module-layers.tsv"
}

# Regression: the former hand-written RANK loop returned success without inspecting every project.
actual_output=$("$CHECKER" "$ROOT" 2>&1) || fail "current repository checker failed: $actual_output"
# D-04B/LEAN-07 retire two projects, the from-genesis composition's three production edges, and
# its two temporary exceptions from the post-PKG-09 graph. PKG-15 then adds the neutral
# sentry-domain leaf and replaces two application edges with three domain edges. PKG-14 finally
# moves ledger-conway's network-protocols dependency from production to integration test.
# CUT-04 adds the zw3rk publication platform. LEAN-05 then adds the pure-JDK observability leaf and
# two Bitgongjakso operator tools. The forge tool consumes the neutral leaf plus the public zw3rk
# diffusion/protocol seams. PKG-08B adds the narrow Kalxas DEX leaf and replaces sentry-ingest's
# application edge to Bean Index with that leaf. KVM-0 adds the dependency-free Kalxas chain-model
# leaf; KVM1C adds its owner-local adapter over the neutral zw3rk ledger projection. R10 adds the
# retained node-diagnostics library, its eight production dependencies, the retained node edge, and
# two test edges. R11 adds the Bitgongjakso-owned node-ops-tools application, its seven supported
# production dependencies, and the diagnostics facade's Byron dependency needed by the moved
# genesis-sync probe. CUT-04 then removes tx-fuzzer's in-process node integration edge in favor of
# its external distribution test. The complete accounting-provider state adds ledger-byron as an
# independent test oracle for ledger-conway while keeping the same-layer production siblings apart.
assert_contains "current project count" "$actual_output" \
  "40 projects; 118 direct main edges; 19 declared test/integration edges"
assert_contains "Kalxas chain model is a dependency-free owner-local leaf" "$actual_output" \
  $'PROJECT\tkalxas-chain-model\tlayer=0\towner=kalxas\trole=chain-model-library\tdisposition=move'
assert_contains "Kalxas chain adapter is owner-local" "$actual_output" \
  $'PROJECT\tkalxas-chain-adapter\tlayer=4\towner=kalxas\trole=chain-adapter-library\tdisposition=move'
assert_contains "Kalxas chain adapter consumes the owner-neutral ledger API" "$actual_output" \
  $'MAIN\tkalxas-chain-adapter\tapi\tledger-conway'
assert_contains "Kalxas chain adapter returns owner-local values" "$actual_output" \
  $'MAIN\tkalxas-chain-adapter\tapi\tkalxas-chain-model'
assert_contains "node diagnostics is retained" "$actual_output" \
  $'PROJECT\tnode-diagnostics\tlayer=5\towner=zw3rk\trole=node-diagnostics-library\tdisposition=retain'
assert_contains "retained node consumes diagnostics facade" "$actual_output" \
  $'MAIN\tnode-app\timplementation\tnode-diagnostics'
assert_not_contains "diagnostics has no reverse node application edge" "$actual_output" \
  $'MAIN\tnode-diagnostics\timplementation\tnode-app'
assert_contains "node operations tools are Bitgongjakso-owned" "$actual_output" \
  $'PROJECT\tnode-ops-tools\tlayer=6\towner=bitgongjakso\trole=node-operations-application\tdisposition=move'
assert_contains "node operations tools consume the supported diagnostics facade" "$actual_output" \
  $'MAIN\tnode-ops-tools\timplementation\tnode-diagnostics'
assert_contains "node operations tools consume public diffusion" "$actual_output" \
  $'MAIN\tnode-ops-tools\timplementation\tnode-diffusion'
assert_not_contains "node operations tools do not consume the retained node application" \
  "$actual_output" $'MAIN\tnode-ops-tools\timplementation\tnode-app'
assert_contains "node diffusion runtime is explicit" "$actual_output" \
  $'PROJECT\tnode-diffusion\tlayer=3\towner=zw3rk\trole=node-network-runtime\tdisposition=retain'
assert_contains "retained node consumes only the zw3rk diffusion runtime" "$actual_output" \
  $'MAIN\tnode-app\timplementation\tnode-diffusion'
assert_contains "relay app consumes the Bitgongjakso runtime" "$actual_output" \
  $'MAIN\trelay-app\timplementation\trelay-runtime'
assert_not_contains "retained node has no relay-runtime test edge" "$actual_output" \
  $'TEST\tnode-app\ttestImplementation\trelay-runtime'
assert_not_contains "retained node has no relay-app test edge" "$actual_output" \
  $'TEST\tnode-app\ttestImplementation\trelay-app'
assert_not_contains "retained node has no relay-runtime fixtures edge" "$actual_output" \
  $'TEST\tnode-app\ttestFixtures\trelay-runtime'
assert_not_contains "standalone relay runtime tests do not consume retained node" "$actual_output" \
  $'TEST\trelay-runtime\ttestImplementation\tnode-app'
assert_not_contains "relay runtime tests do not consume the application layer" "$actual_output" \
  $'TEST\trelay-runtime\ttestImplementation\trelay-app'
for retired_project in from-genesis-indexer ledger-api; do
  assert_not_contains "$retired_project stays retired" "$actual_output" \
    $'PROJECT\t'"$retired_project"$'\t'
done
for moved_project in bean-index sentry-protocol tx-fuzzer; do
  assert_not_contains "$moved_project does not declare retained testkit" "$actual_output" \
    $'TEST\t'"$moved_project"$'\ttestImplementation\ttestkit'
done
assert_not_contains "tx-fuzzer consumes the node only through its distribution" "$actual_output" \
  $'TEST\ttx-fuzzer\tintegrationTestImplementation\tnode-app'
assert_not_contains "PKG-14 removes the ledger production network edge" "$actual_output" \
  $'MAIN\tledger-conway\timplementation\tnetwork-protocols'
assert_contains "PKG-14 retains the ledger integration-test network edge" "$actual_output" \
  $'TEST\tledger-conway\tintegrationTestImplementation\tnetwork-protocols'
assert_not_contains "ledger production stays independent of its Byron sibling" "$actual_output" \
  $'MAIN\tledger-conway\timplementation\tledger-byron'
assert_contains "ledger retains the independent Byron test oracle" "$actual_output" \
  $'TEST\tledger-conway\ttestImplementation\tledger-byron'
assert_not_contains "PKG-14 exception is discharged" "$actual_output" \
  $'EXCEPTION\tledger-conway\tnetwork-protocols\t'
assert_contains "neutral observability API is an zw3rk leaf" "$actual_output" \
  $'PROJECT\tnode-observability-api\tlayer=0\towner=zw3rk\trole=observability-api-library\tdisposition=retain'
assert_contains "performance tool is Bitgongjakso-owned" "$actual_output" \
  $'PROJECT\tnode-ops-perf\tlayer=1\towner=bitgongjakso\trole=performance-tool\tdisposition=move'
assert_contains "node consumes the neutral observability API" "$actual_output" \
  $'MAIN\tnode-app\timplementation\tnode-observability-api'
assert_contains "performance tool consumes the neutral observability API" "$actual_output" \
  $'MAIN\tnode-ops-perf\timplementation\tnode-observability-api'
assert_contains "forge operations are Bitgongjakso-owned" "$actual_output" \
  $'PROJECT\tnode-ops-forge\tlayer=4\towner=bitgongjakso\trole=forge-operations-application\tdisposition=move'
assert_contains "forge operations consume the neutral tip seam" "$actual_output" \
  $'MAIN\tnode-ops-forge\timplementation\tnode-observability-api'
assert_contains "forge operations consume public diffusion" "$actual_output" \
  $'MAIN\tnode-ops-forge\timplementation\tnode-diffusion'
assert_contains "forge operations consume public network protocols" "$actual_output" \
  $'MAIN\tnode-ops-forge\timplementation\tnetwork-protocols'
assert_not_contains "retained node has no forge operations production edge" "$actual_output" \
  $'MAIN\tnode-app\timplementation\tnode-ops-forge'
assert_not_contains "retained node has no forge operations runtime edge" "$actual_output" \
  $'MAIN\tnode-app\truntimeOnly\tnode-ops-forge'
assert_not_contains "performance tool has no production node-app edge" "$actual_output" \
  $'MAIN\tnode-ops-perf\timplementation\tnode-app'
assert_not_contains "performance tool has no test node-app edge" "$actual_output" \
  $'TEST\tnode-ops-perf\ttestImplementation\tnode-app'
assert_contains "zw3rk benchmark retains its core node harness edge" "$actual_output" \
  $'MAIN\tbenchmark\timplementation\tnode-app'
assert_contains "pending DEX core is Kalxas-owned" "$actual_output" \
  $'PROJECT\tdex-pending\tlayer=4\towner=kalxas\trole=dex-library\tdisposition=move'
assert_contains "sentry ingest consumes pending DEX core" "$actual_output" \
  $'MAIN\tsentry-ingest\timplementation\tdex-pending'
assert_not_contains "sentry ingest no longer consumes Bean Index" "$actual_output" \
  $'MAIN\tsentry-ingest\timplementation\tbean-index'
assert_not_contains "PKG-08B exception is discharged" "$actual_output" \
  $'EXCEPTION\tsentry-ingest\tbean-index\t'

positive=$(fresh_fixture positive)
positive_output=$("$CHECKER" "$positive" 2>&1) || fail "positive fixture failed: $positive_output"
positive_output_again=$("$CHECKER" "$positive" 2>&1) \
  || fail "positive fixture repeat failed: $positive_output_again"
[[ "$positive_output" == "$positive_output_again" ]] \
  || fail "positive fixture output changed between clean runs"
assert_contains "positive counts" "$positive_output" \
  "5 projects; 6 direct main edges; 1 declared test/integration edges"
assert_contains "strictly downward composition" "$positive_output" \
  $'MAIN\tcompose\timplementation\tapp'
assert_contains "compileOnly production edge" "$positive_output" \
  $'MAIN\tapp\tcompileOnly\tleaf'
assert_contains "runtimeOnly production edge" "$positive_output" \
  $'MAIN\tapp\truntimeOnly\tleaf'
assert_contains "test edge reported separately" "$positive_output" \
  $'TEST\tapp\ttestImplementation\tmid'
assert_contains "live declared exception" "$positive_output" \
  $'EXCEPTION\texception-source\tapp\towner=kalxas\tremoval=PKG-99'

private_testkit_literal=$(fresh_fixture private-testkit-literal)
add_private_testkit_project "$private_testkit_literal"
printf '\ndependencies { testImplementation(project(":testkit")) }\n' \
  >>"$private_testkit_literal/app/build.gradle.kts"
expect_failure "literal private testkit edge" "$private_testkit_literal" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_named=$(fresh_fixture private-testkit-named)
add_private_testkit_project "$private_testkit_named"
printf '\ndependencies { integrationTestImplementation(project(path = ":testkit")) }\n' \
  >>"$private_testkit_named/compose/build.gradle.kts"
expect_failure "named-path private testkit edge" "$private_testkit_named" \
  "non-zw3rk project depends on private zw3rk testkit: compose (kalxas) -> testkit (integrationTestImplementation)"

private_testkit_alias=$(fresh_fixture private-testkit-alias)
add_private_testkit_project "$private_testkit_alias"
cat >>"$private_testkit_alias/app/build.gradle.kts" <<'EOF'

val privateFixtures = project(":testkit")
dependencies { testImplementation(privateFixtures) }
EOF
expect_failure "alias private testkit edge" "$private_testkit_alias" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_typed_alias=$(fresh_fixture private-testkit-typed-alias)
add_private_testkit_project "$private_testkit_typed_alias"
cat >>"$private_testkit_typed_alias/app/build.gradle.kts" <<'EOF'

val privateFixtures: Project = project(":testkit")
dependencies { testImplementation(privateFixtures) }
EOF
expect_failure "typed Project alias private testkit edge" "$private_testkit_typed_alias" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_add=$(fresh_fixture private-testkit-add)
add_private_testkit_project "$private_testkit_add"
printf '\ndependencies { add("testImplementation", project(":testkit")) }\n' \
  >>"$private_testkit_add/app/build.gradle.kts"
expect_failure "dependencies.add private testkit edge" "$private_testkit_add" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_top_level_add=$(fresh_fixture private-testkit-top-level-add)
add_private_testkit_project "$private_testkit_top_level_add"
printf '\ndependencies.add("custom-test", project(":testkit"))\n' \
  >>"$private_testkit_top_level_add/app/build.gradle.kts"
expect_failure "top-level dependencies.add private testkit edge" \
  "$private_testkit_top_level_add" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (custom-test)"

private_testkit_top_level_add_alias=$(fresh_fixture private-testkit-top-level-add-alias)
add_private_testkit_project "$private_testkit_top_level_add_alias"
cat >>"$private_testkit_top_level_add_alias/app/build.gradle.kts" <<'EOF'

val privateFixtures: Project = project(":testkit")
dependencies.add("custom-test", privateFixtures)
EOF
expect_failure "top-level dependencies.add typed alias private testkit edge" \
  "$private_testkit_top_level_add_alias" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (custom-test)"

private_testkit_apply=$(fresh_fixture private-testkit-apply)
add_private_testkit_project "$private_testkit_apply"
printf '\ndependencies.apply { add("testImplementation", project(":testkit")) }\n' \
  >>"$private_testkit_apply/app/build.gradle.kts"
expect_failure "dependencies.apply private testkit edge" "$private_testkit_apply" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_run=$(fresh_fixture private-testkit-run)
add_private_testkit_project "$private_testkit_run"
printf '\ndependencies.run { add("testImplementation", project(":testkit")) }\n' \
  >>"$private_testkit_run/app/build.gradle.kts"
expect_failure "dependencies.run private testkit edge" "$private_testkit_run" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_with=$(fresh_fixture private-testkit-with)
add_private_testkit_project "$private_testkit_with"
printf '\nwith(dependencies) { add("testImplementation", project(":testkit")) }\n' \
  >>"$private_testkit_with/app/build.gradle.kts"
expect_failure "with(dependencies) private testkit edge" "$private_testkit_with" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

typesafe_project_accessors_feature=$(fresh_fixture typesafe-project-accessors-feature)
printf '\nenableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")\n' \
  >>"$typesafe_project_accessors_feature/settings.gradle.kts"
expect_failure "type-safe project accessors feature preview fails closed" \
  "$typesafe_project_accessors_feature" \
  "unsupported Gradle type-safe project accessors feature in settings.gradle.kts"

typesafe_project_accessors_backtick_unicode=$(
  fresh_fixture typesafe-project-accessors-backtick-unicode
)
cat >>"$typesafe_project_accessors_backtick_unicode/settings.gradle.kts" <<'EOF'

`enableFeaturePreview`("\u0054YPESAFE_PROJECT_ACCESSORS")
EOF
expect_failure "backticked Unicode feature-preview call fails closed" \
  "$typesafe_project_accessors_backtick_unicode" \
  "unsupported Gradle type-safe project accessors feature in settings.gradle.kts"

typesafe_project_accessors_other_argument=$(fresh_fixture typesafe-project-accessors-other-argument)
printf '\nenableFeaturePreview("typesafe_project_accessors")\n' \
  >>"$typesafe_project_accessors_other_argument/settings.gradle.kts"
expect_failure "canonical feature-preview call fails closed regardless of argument" \
  "$typesafe_project_accessors_other_argument" \
  "unsupported Gradle type-safe project accessors feature in settings.gradle.kts"

private_testkit_accessor=$(fresh_fixture private-testkit-accessor)
add_private_testkit_project "$private_testkit_accessor"
printf '\ndependencies { testImplementation(projects.testkit) }\n' \
  >>"$private_testkit_accessor/app/build.gradle.kts"
expect_failure "type-safe private testkit accessor fails closed" \
  "$private_testkit_accessor" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_add_accessor=$(fresh_fixture private-testkit-add-accessor)
add_private_testkit_project "$private_testkit_add_accessor"
printf '\ndependencies.add("testImplementation", projects.testkit)\n' \
  >>"$private_testkit_add_accessor/app/build.gradle.kts"
expect_failure "dependencies.add type-safe private testkit accessor fails closed" \
  "$private_testkit_add_accessor" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_backticked_project=$(fresh_fixture private-testkit-backticked-project)
add_private_testkit_project "$private_testkit_backticked_project"
cat >>"$private_testkit_backticked_project/app/build.gradle.kts" <<'EOF'

dependencies { testImplementation(`project`(":testkit")) }
EOF
expect_failure "backticked project function private testkit edge" \
  "$private_testkit_backticked_project" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_callable_project=$(fresh_fixture private-testkit-callable-project)
add_private_testkit_project "$private_testkit_callable_project"
cat >>"$private_testkit_callable_project/app/build.gradle.kts" <<'EOF'

val resolver: (String) -> Project = this::project
dependencies { testImplementation(resolver(":testkit")) }
EOF
expect_failure "callable project reference fails closed" \
  "$private_testkit_callable_project" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_backticked_callable_project=$(
  fresh_fixture private-testkit-backticked-callable-project
)
add_private_testkit_project "$private_testkit_backticked_callable_project"
cat >>"$private_testkit_backticked_callable_project/app/build.gradle.kts" <<'EOF'

val resolver: (String) -> Project = this::`project`
dependencies { testImplementation(resolver(":testkit")) }
EOF
expect_failure "backticked callable project reference fails closed" \
  "$private_testkit_backticked_callable_project" \
  "unsupported project dependency declaration in app/build.gradle.kts"

callable_project_non_code=$(fresh_fixture callable-project-non-code)
cat >>"$callable_project_non_code/app/build.gradle.kts" <<'EOF'

val callableDiagnostic = """this::project and this::`project`"""
// val resolver = this::project
/* val resolver = this::`project` */
EOF
callable_project_non_code_output=$(
  "$CHECKER" "$callable_project_non_code" 2>&1
) || fail "callable project references in comments/strings failed: $callable_project_non_code_output"
assert_contains "callable reference non-code preserves graph counts" \
  "$callable_project_non_code_output" \
  "5 projects; 6 direct main edges; 1 declared test/integration edges"

private_testkit_find_project=$(fresh_fixture private-testkit-find-project)
add_private_testkit_project "$private_testkit_find_project"
cat >>"$private_testkit_find_project/app/build.gradle.kts" <<'EOF'

dependencies { testImplementation(findProject(":testkit")!!) }
EOF
expect_failure "dynamic findProject private testkit edge fails closed" \
  "$private_testkit_find_project" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_qualified_find_project=$(fresh_fixture private-testkit-qualified-find-project)
add_private_testkit_project "$private_testkit_qualified_find_project"
cat >>"$private_testkit_qualified_find_project/app/build.gradle.kts" <<'EOF'

dependencies { testImplementation(rootProject.findProject(":testkit")!!) }
EOF
expect_failure "qualified findProject private testkit edge fails closed" \
  "$private_testkit_qualified_find_project" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_backticked_find_project=$(fresh_fixture private-testkit-backticked-find-project)
add_private_testkit_project "$private_testkit_backticked_find_project"
cat >>"$private_testkit_backticked_find_project/app/build.gradle.kts" <<'EOF'

dependencies { testImplementation(rootProject.`findProject`(":testkit")!!) }
EOF
expect_failure "backticked findProject private testkit edge fails closed" \
  "$private_testkit_backticked_find_project" \
  "unsupported project dependency declaration in app/build.gradle.kts"

find_project_non_code=$(fresh_fixture find-project-non-code)
cat >>"$find_project_non_code/app/build.gradle.kts" <<'EOF'

val findProjectDiagnostic = """findProject(":testkit") and rootProject.`findProject`(":testkit")"""
// findProject(":testkit")
/* rootProject.findProject(":testkit") */
EOF
find_project_non_code_output=$(
  "$CHECKER" "$find_project_non_code" 2>&1
) || fail "findProject references in comments/strings failed: $find_project_non_code_output"
assert_contains "findProject non-code preserves graph counts" \
  "$find_project_non_code_output" \
  "5 projects; 6 direct main edges; 1 declared test/integration edges"

private_testkit_backticked_accessor=$(fresh_fixture private-testkit-backticked-accessor)
add_private_testkit_project "$private_testkit_backticked_accessor"
cat >>"$private_testkit_backticked_accessor/app/build.gradle.kts" <<'EOF'

dependencies { testImplementation(`projects`.testkit) }
EOF
expect_failure "backticked type-safe private testkit accessor fails closed" \
  "$private_testkit_backticked_accessor" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_parenthesized_accessor=$(fresh_fixture private-testkit-parenthesized-accessor)
add_private_testkit_project "$private_testkit_parenthesized_accessor"
printf '\ndependencies { testImplementation((projects).testkit) }\n' \
  >>"$private_testkit_parenthesized_accessor/app/build.gradle.kts"
expect_failure "parenthesized type-safe private testkit accessor fails closed" \
  "$private_testkit_parenthesized_accessor" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_aliased_accessor=$(fresh_fixture private-testkit-aliased-accessor)
add_private_testkit_project "$private_testkit_aliased_accessor"
cat >>"$private_testkit_aliased_accessor/app/build.gradle.kts" <<'EOF'

val generatedProjects = projects
dependencies { testImplementation(generatedProjects.testkit) }
EOF
expect_failure "aliased type-safe private testkit accessor fails closed" \
  "$private_testkit_aliased_accessor" \
  "unsupported project dependency declaration in app/build.gradle.kts"

project_accessor_non_code=$(fresh_fixture project-accessor-non-code)
add_private_testkit_project "$project_accessor_non_code"
cat >>"$project_accessor_non_code/settings.gradle.kts" <<'EOF'

val featureDiagnostic = """enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")"""
// enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
/* enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS") */
EOF
cat >>"$project_accessor_non_code/app/build.gradle.kts" <<'EOF'

val accessorDiagnostic = "testImplementation(projects.testkit)"
dependencies {
    // testImplementation(projects.testkit)
    /* add("testImplementation", projects.testkit) */
}
EOF
project_accessor_non_code_output=$(
  "$CHECKER" "$project_accessor_non_code" 2>&1
) || fail "project accessors in comments/strings failed: $project_accessor_non_code_output"
assert_not_contains "project accessors in comments/strings emit no edge" \
  "$project_accessor_non_code_output" $'TEST\tapp\ttestImplementation\ttestkit'

project_accessor_wrong_case=$(fresh_fixture project-accessor-wrong-case)
add_private_testkit_project "$project_accessor_wrong_case"
printf '\nEnableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")\n' \
  >>"$project_accessor_wrong_case/settings.gradle.kts"
cat >>"$project_accessor_wrong_case/app/build.gradle.kts" <<'EOF'

dependencies {
    val upperCase = Projects.testkit
    val mixedCase = projectS.testkit
}
EOF
project_accessor_wrong_case_output=$(
  "$CHECKER" "$project_accessor_wrong_case" 2>&1
) || fail "wrong-case project accessors failed: $project_accessor_wrong_case_output"
assert_not_contains "wrong-case project accessors emit no edge" \
  "$project_accessor_wrong_case_output" $'TEST\tapp\ttestImplementation\ttestkit'

legitimate_backticked_identifiers=$(fresh_fixture legitimate-backticked-identifiers)
perl -0pi -e 's/plugins \\{\\n    java\\n\\}/plugins {\\n    `java-library`\\n}/' \
  "$legitimate_backticked_identifiers/app/build.gradle.kts"
cat >>"$legitimate_backticked_identifiers/app/build.gradle.kts" <<'EOF'

val standardInput = System.`in`
EOF
legitimate_backticks_output=$(
  "$CHECKER" "$legitimate_backticked_identifiers" 2>&1
) || fail "legitimate backticked identifiers failed: $legitimate_backticks_output"
assert_contains "legitimate backticks preserve graph counts" \
  "$legitimate_backticks_output" \
  "5 projects; 6 direct main edges; 1 declared test/integration edges"

private_testkit_delimiter_strings=$(fresh_fixture private-testkit-delimiter-strings)
add_private_testkit_project "$private_testkit_delimiter_strings"
cat >>"$private_testkit_delimiter_strings/app/build.gradle.kts" <<'EOF'

dependencies {
    val openMarker = "/*"
    testImplementation(project(":testkit"))
    val closeMarker = "*/"
}
EOF
expect_failure "comment delimiters in strings do not hide a private testkit edge" \
  "$private_testkit_delimiter_strings" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

private_testkit_escaped_delimiters=$(fresh_fixture private-testkit-escaped-delimiters)
add_private_testkit_project "$private_testkit_escaped_delimiters"
cat >>"$private_testkit_escaped_delimiters/app/build.gradle.kts" <<'EOF'

dependencies {
    val openMarker = "\"/*\""
    testImplementation(project(":testkit"))
    val closeMarker = "\"*/\""
}
EOF
expect_failure "escaped comment delimiters do not hide a private testkit edge" \
  "$private_testkit_escaped_delimiters" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (testImplementation)"

diagnostic_string=$(fresh_fixture diagnostic-string)
add_private_testkit_project "$diagnostic_string"
cat >>"$diagnostic_string/app/build.gradle.kts" <<'EOF'

dependencies {
    val diagnostic = "testImplementation(project(\":testkit\"))"
}
EOF
diagnostic_string_output=$("$CHECKER" "$diagnostic_string" 2>&1) \
  || fail "dependency syntax in a diagnostic string failed: $diagnostic_string_output"
assert_not_contains "diagnostic string does not emit a dependency edge" \
  "$diagnostic_string_output" $'TEST\tapp\ttestImplementation\ttestkit'

nested_block_comment=$(fresh_fixture nested-block-comment)
add_private_testkit_project "$nested_block_comment"
cat >>"$nested_block_comment/app/build.gradle.kts" <<'EOF'

dependencies {
    /*
     * Outer comment.
     * /* testImplementation(project(":testkit")) */
     * Still inside the outer comment.
     */
}
EOF
nested_block_comment_output=$("$CHECKER" "$nested_block_comment" 2>&1) \
  || fail "nested Kotlin block comment failed: $nested_block_comment_output"
assert_not_contains "nested block comment does not emit a dependency edge" \
  "$nested_block_comment_output" $'TEST\tapp\ttestImplementation\ttestkit'

triple_diagnostic_string=$(fresh_fixture triple-diagnostic-string)
add_private_testkit_project "$triple_diagnostic_string"
cat >>"$triple_diagnostic_string/app/build.gradle.kts" <<'EOF'

dependencies {
    val diagnostic = """testImplementation(project(":testkit"))"""
}
EOF
triple_diagnostic_output=$("$CHECKER" "$triple_diagnostic_string" 2>&1) \
  || fail "dependency syntax in a triple string failed: $triple_diagnostic_output"
assert_not_contains "triple string does not emit a dependency edge" \
  "$triple_diagnostic_output" $'TEST\tapp\ttestImplementation\ttestkit'

triple_literal_project=$(fresh_fixture triple-literal-project)
add_private_testkit_project "$triple_literal_project"
cat >>"$triple_literal_project/app/build.gradle.kts" <<'EOF'

dependencies { "custom-test"(project(""":testkit""")) }
EOF
expect_failure "literal triple-string private testkit path" \
  "$triple_literal_project" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (custom-test)"

triple_interpolated_project=$(fresh_fixture triple-interpolated-project)
add_private_testkit_project "$triple_interpolated_project"
cat >>"$triple_interpolated_project/app/build.gradle.kts" <<'EOF'

val privateFixtureName = "testkit"
dependencies { testImplementation(project(""":${privateFixtureName}""")) }
EOF
expect_failure "interpolated triple-string project path fails closed" \
  "$triple_interpolated_project" \
  "unsupported project dependency declaration in app/build.gradle.kts"

existing_main_task_wiring=$(fresh_fixture existing-main-task-wiring)
cat >>"$existing_main_task_wiring/app/build.gradle.kts" <<'EOF'

tasks.register("wireMainProject") {
    val directPath = project(":mid").file("marker")
    val mainProject = project(":mid")
    val aliasPath = mainProject.file("marker")
    inputs.files(directPath, aliasPath)
}
EOF
existing_main_task_wiring_output=$(
  "$CHECKER" "$existing_main_task_wiring" 2>&1
) || fail "existing MAIN task wiring failed: $existing_main_task_wiring_output"
assert_contains "existing MAIN task wiring does not add an edge" \
  "$existing_main_task_wiring_output" \
  "5 projects; 6 direct main edges; 1 declared test/integration edges"

existing_test_task_wiring=$(fresh_fixture existing-test-task-wiring)
add_private_testkit_project "$existing_test_task_wiring"
cat >>"$existing_test_task_wiring/mid/build.gradle.kts" <<'EOF'

dependencies { testImplementation(project(":testkit")) }
tasks.register("wireTestProject") {
    val testProject = project(":testkit")
    inputs.file(testProject.file("marker"))
}
EOF
expect_failure "existing TEST edge does not authorize task wiring" \
  "$existing_test_task_wiring" \
  "unsupported project dependency declaration in mid/build.gradle.kts"

hidden_global_alias=$(fresh_fixture hidden-global-alias)
add_private_testkit_project "$hidden_global_alias"
cat >>"$hidden_global_alias/app/build.gradle.kts" <<'EOF'

tasks.register("hideProject") {
    val hiddenProject = project(":testkit")
    println(hiddenProject)
}
EOF
expect_failure "global project alias use fails closed" "$hidden_global_alias" \
  "unsupported project dependency declaration in app/build.gradle.kts"

hidden_global_dynamic=$(fresh_fixture hidden-global-dynamic)
add_private_testkit_project "$hidden_global_dynamic"
cat >>"$hidden_global_dynamic/app/build.gradle.kts" <<'EOF'

val hiddenPath = ":testkit"
tasks.register("hideDynamicProject") {
    project(hiddenPath)
}
EOF
expect_failure "global dynamic project call fails closed" "$hidden_global_dynamic" \
  "unsupported project dependency declaration in app/build.gradle.kts"

unbalanced_string=$(fresh_fixture unbalanced-string)
printf '\nval malformed = "unterminated\n' \
  >>"$unbalanced_string/app/build.gradle.kts"
expect_failure "unbalanced Kotlin string fails closed" "$unbalanced_string" \
  "unsupported project dependency declaration in app/build.gradle.kts"

unbalanced_nested_comment=$(fresh_fixture unbalanced-nested-comment)
cat >>"$unbalanced_nested_comment/app/build.gradle.kts" <<'EOF'

/* outer /* inner */ still open
EOF
expect_failure "unbalanced nested Kotlin comment fails closed" \
  "$unbalanced_nested_comment" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_custom=$(fresh_fixture private-testkit-custom)
add_private_testkit_project "$private_testkit_custom"
printf '\ndependencies { "customTestClasspath"(project(":testkit")) }\n' \
  >>"$private_testkit_custom/app/build.gradle.kts"
expect_failure "custom-configuration private testkit edge" "$private_testkit_custom" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (customTestClasspath)"

private_testkit_hyphen_custom=$(fresh_fixture private-testkit-hyphen-custom)
add_private_testkit_project "$private_testkit_hyphen_custom"
printf '\ndependencies { "custom-test"(project(":testkit")) }\n' \
  >>"$private_testkit_hyphen_custom/app/build.gradle.kts"
expect_failure "hyphenated custom-configuration private testkit edge" \
  "$private_testkit_hyphen_custom" \
  "non-zw3rk project depends on private zw3rk testkit: app (bitgongjakso) -> testkit (custom-test)"

private_testkit_unknown_scope=$(fresh_fixture private-testkit-unknown-scope)
add_private_testkit_project "$private_testkit_unknown_scope"
printf '\ndependencies { "custom-classpath"(project(":testkit")) }\n' \
  >>"$private_testkit_unknown_scope/app/build.gradle.kts"
expect_failure "unknown custom configuration scope" "$private_testkit_unknown_scope" \
  "unsupported project dependency configuration: app -> testkit (custom-classpath)"

private_testkit_variable=$(fresh_fixture private-testkit-variable)
add_private_testkit_project "$private_testkit_variable"
cat >>"$private_testkit_variable/app/build.gradle.kts" <<'EOF'

val privateFixturePath = ":testkit"
dependencies { testImplementation(project(privateFixturePath)) }
EOF
expect_failure "variable private testkit path fails closed" "$private_testkit_variable" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_interpolation=$(fresh_fixture private-testkit-interpolation)
add_private_testkit_project "$private_testkit_interpolation"
cat >>"$private_testkit_interpolation/app/build.gradle.kts" <<'EOF'

val privateFixtureName = "testkit"
dependencies { testImplementation(project(":${privateFixtureName}")) }
EOF
expect_failure "interpolated private testkit path fails closed" \
  "$private_testkit_interpolation" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_concatenation=$(fresh_fixture private-testkit-concatenation)
add_private_testkit_project "$private_testkit_concatenation"
printf '\ndependencies { testImplementation(project(":" + "testkit")) }\n' \
  >>"$private_testkit_concatenation/app/build.gradle.kts"
expect_failure "concatenated private testkit path fails closed" \
  "$private_testkit_concatenation" \
  "unsupported project dependency declaration in app/build.gradle.kts"

private_testkit_accounting=$(fresh_fixture private-testkit-accounting)
add_private_testkit_project "$private_testkit_accounting"
cat >>"$private_testkit_accounting/app/build.gradle.kts" <<'EOF'

val privateFixturePath = ":testkit"
dependencies { "custom-test"(project(privateFixturePath)) }
EOF
expect_failure "dependency project occurrence accounting fails closed" \
  "$private_testkit_accounting" \
  "dependency project reference accounting mismatch in app/build.gradle.kts: 5 occurrences, 4 accounted references"

private_testkit_groovy=$(fresh_fixture private-testkit-groovy)
add_private_testkit_project "$private_testkit_groovy"
rm "$private_testkit_groovy/app/build.gradle.kts"
printf "dependencies { testImplementation project(':testkit') }\n" \
  >"$private_testkit_groovy/app/build.gradle"
expect_failure "Groovy private testkit path fails closed" "$private_testkit_groovy" \
  "unsupported Groovy build file for settings project: app/build.gradle"

private_testkit_zw3rk_main=$(fresh_fixture private-testkit-zw3rk-main)
add_private_testkit_project "$private_testkit_zw3rk_main"
printf '\ndependencies { implementation(project(":testkit")) }\n' \
  >>"$private_testkit_zw3rk_main/mid/build.gradle.kts"
expect_failure "zw3rk private testkit production scope" "$private_testkit_zw3rk_main" \
  "zw3rk private testkit dependency must use test/integration scope: mid -> testkit (implementation)"

private_testkit_zw3rk_test=$(fresh_fixture private-testkit-zw3rk-test)
add_private_testkit_project "$private_testkit_zw3rk_test"
printf '\ndependencies { testImplementation(project(":testkit")) }\n' \
  >>"$private_testkit_zw3rk_test/mid/build.gradle.kts"
private_testkit_zw3rk_output=$("$CHECKER" "$private_testkit_zw3rk_test" 2>&1) \
  || fail "zw3rk private testkit test edge failed: $private_testkit_zw3rk_output"
assert_contains "zw3rk private testkit test edge remains allowed" \
  "$private_testkit_zw3rk_output" $'TEST\tmid\ttestImplementation\ttestkit'

private_testkit_zw3rk_typed_alias=$(fresh_fixture private-testkit-zw3rk-typed-alias)
add_private_testkit_project "$private_testkit_zw3rk_typed_alias"
cat >>"$private_testkit_zw3rk_typed_alias/mid/build.gradle.kts" <<'EOF'

dependencies {
    val privateFixtures: Project = project(":testkit")
    testImplementation(privateFixtures)
}
EOF
private_testkit_zw3rk_typed_output=$(
  "$CHECKER" "$private_testkit_zw3rk_typed_alias" 2>&1
) || fail "zw3rk in-block typed Project alias failed: $private_testkit_zw3rk_typed_output"
assert_contains "zw3rk in-block typed Project alias emits one edge" \
  "$private_testkit_zw3rk_typed_output" $'TEST\tmid\ttestImplementation\ttestkit'

bitgong_fixture_edge=$(fresh_fixture bitgong-fixture-edge)
perl -0pi -e \
  's/mid\t1\tzw3rk\tcore-library/mid\t1\tzw3rk\ttest-fixture-library/' \
  "$bitgong_fixture_edge/config/architecture/module-layers.tsv"
expect_failure "Bitgongjakso retained test-fixture edge" "$bitgong_fixture_edge" \
  "cross-owner retained test-fixture dependency: app (bitgongjakso) -> mid (zw3rk) (testImplementation)"

kalxas_fixture_edge=$(fresh_fixture kalxas-fixture-edge)
perl -0pi -e \
  's/mid\t1\tzw3rk\tcore-library/mid\t1\tzw3rk\ttest-fixture-library/' \
  "$kalxas_fixture_edge/config/architecture/module-layers.tsv"
printf '\ndependencies { \"integrationTestImplementation\"(project(\":mid\")) }\n' \
  >>"$kalxas_fixture_edge/compose/build.gradle.kts"
expect_failure "Kalxas retained test-fixture edge" "$kalxas_fixture_edge" \
  "cross-owner retained test-fixture dependency: compose (kalxas) -> mid (zw3rk) (integrationTestImplementation)"

production_fixture_edge=$(fresh_fixture production-fixture-edge)
perl -0pi -e \
  's/mid\t1\tzw3rk\tcore-library/mid\t1\tzw3rk\ttest-fixture-library/' \
  "$production_fixture_edge/config/architecture/module-layers.tsv"
printf '\ndependencies { implementation(project(\":mid\")) }\n' \
  >>"$production_fixture_edge/compose/build.gradle.kts"
expect_failure "production retained test-fixture edge" "$production_fixture_edge" \
  "cross-owner retained test-fixture dependency: compose (kalxas) -> mid (zw3rk) (implementation)"

named_path_fixture_edge=$(fresh_fixture named-path-fixture-edge)
perl -0pi -e \
  's/mid\t1\tzw3rk\tcore-library/mid\t1\tzw3rk\ttest-fixture-library/' \
  "$named_path_fixture_edge/config/architecture/module-layers.tsv"
perl -0pi -e \
  's/testImplementation\(project\(":mid"\)\)/testImplementation(project(path = ":mid"))/' \
  "$named_path_fixture_edge/app/build.gradle.kts"
expect_failure "named-path retained test-fixture edge" "$named_path_fixture_edge" \
  "cross-owner retained test-fixture dependency: app (bitgongjakso) -> mid (zw3rk) (testImplementation)"

dependencies_add_fixture_edge=$(fresh_fixture dependencies-add-fixture-edge)
perl -0pi -e \
  's/mid\t1\tzw3rk\tcore-library/mid\t1\tzw3rk\ttest-fixture-library/' \
  "$dependencies_add_fixture_edge/config/architecture/module-layers.tsv"
perl -0pi -e \
  's/testImplementation\(project\(":mid"\)\)/add("testImplementation", project(":mid"))/' \
  "$dependencies_add_fixture_edge/app/build.gradle.kts"
expect_failure "dependencies.add retained test-fixture edge" "$dependencies_add_fixture_edge" \
  "cross-owner retained test-fixture dependency: app (bitgongjakso) -> mid (zw3rk) (testImplementation)"

unsupported_project_wrapper=$(fresh_fixture unsupported-project-wrapper)
perl -0pi -e \
  's/testImplementation\(project\(":mid"\)\)/testImplementation(project(fixtureProject))/' \
  "$unsupported_project_wrapper/app/build.gradle.kts"
expect_failure "unsupported project wrapper fails closed" "$unsupported_project_wrapper" \
  "unsupported project dependency declaration in app/build.gradle.kts"

indirect_project_wrapper=$(fresh_fixture indirect-project-wrapper)
perl -0pi -e \
  's/mid\t1\tzw3rk\tcore-library/mid\t1\tzw3rk\ttest-fixture-library/' \
  "$indirect_project_wrapper/config/architecture/module-layers.tsv"
perl -0pi -e \
  's/testImplementation\(project\(":mid"\)\)/val fixtureProject = project(":mid")\n    testImplementation(fixtureProject)/' \
  "$indirect_project_wrapper/app/build.gradle.kts"
expect_failure "indirect project wrapper fails closed" "$indirect_project_wrapper" \
  "cross-owner retained test-fixture dependency: app (bitgongjakso) -> mid (zw3rk) (testImplementation)"

unknown=$(fresh_fixture unknown)
printf '\ninclude("ghost-project")\n' >>"$unknown/settings.gradle.kts"
mkdir -p "$unknown/ghost-project"
printf 'plugins { java }\n' >"$unknown/ghost-project/build.gradle.kts"
expect_failure "unknown project" "$unknown" \
  "unclassified settings project: ghost-project"

retired_setting=$(fresh_fixture retired-setting)
printf '\ninclude("from-genesis-indexer")\n' >>"$retired_setting/settings.gradle.kts"
mkdir -p "$retired_setting/from-genesis-indexer"
printf 'plugins { java }\n' >"$retired_setting/from-genesis-indexer/build.gradle.kts"
printf 'from-genesis-indexer\t4\tkalxas\tapplication\tmove\t-\t-\t-\t-\n' \
  >>"$retired_setting/config/architecture/module-layers.tsv"
expect_failure "retired from-genesis setting" "$retired_setting" \
  "retired project returned to settings: from-genesis-indexer"

retired_classification=$(fresh_fixture retired-classification)
printf 'ledger-api\t0\tzw3rk\tplaceholder-library\tcomplete-or-remove\t-\t-\t-\t-\n' \
  >>"$retired_classification/config/architecture/module-layers.tsv"
expect_failure "retired ledger D-10 row" "$retired_classification" \
  "retired project returned to D-10: ledger-api"

retired_source=$(fresh_fixture retired-source)
mkdir -p "$retired_source/ledger-api/src/main/java/example"
printf 'package example;\n' >"$retired_source/ledger-api/src/main/java/example/Other.java"
expect_failure "retired ledger source path" "$retired_source" \
  "retired source path returned: ledger-api"

retired_type=$(fresh_fixture retired-type)
mkdir -p "$retired_type/app/src/main/java/example"
printf 'package example;\nfinal class BootstrapMode {}\n' \
  >"$retired_type/app/src/main/java/example/BootstrapMode.java"
expect_failure "retired placeholder type" "$retired_type" \
  "retired entrypoint/type returned in production source"

retired_conditional=$(fresh_fixture retired-conditional)
cat >"$retired_conditional/config/architecture/kalxas-extraction.paths" <<'EOF'
record	disposition	match	source	destination	authority	resolver	predicate	deadline
classify	conditional	tree	from-genesis-indexer	-	split-coordinator	PKG-10B	retirement-not-implemented	before-cut
EOF
expect_failure "retired from-genesis conditional" "$retired_conditional" \
  "retired manifest conditional returned: from-genesis-indexer"

forbidden=$(fresh_fixture forbidden)
printf '\ndependencies { implementation(project(":app")) }\n' \
  >>"$forbidden/mid/build.gradle.kts"
expect_failure "same-or-up layer edge" "$forbidden" \
  "upward/same-layer dependency: mid (layer 1) -> app (layer 2)"

add_pkg15_projects() {
  local fixture_root=$1
  printf '\ninclude("sentry-enricher", "sentry-forktracker", "sentry-validator")\n' \
    >>"$fixture_root/settings.gradle.kts"
  mkdir -p \
    "$fixture_root/sentry-enricher" \
    "$fixture_root/sentry-forktracker" \
    "$fixture_root/sentry-validator"
  printf 'plugins { java }\n' >"$fixture_root/sentry-enricher/build.gradle.kts"
  printf 'plugins { java }\n' >"$fixture_root/sentry-forktracker/build.gradle.kts"
  printf 'plugins { java }\n' >"$fixture_root/sentry-validator/build.gradle.kts"
  {
    printf 'sentry-enricher\t1\tkalxas\tsentry-application\tmove\t-\t-\t-\t-\n'
    printf 'sentry-forktracker\t1\tkalxas\tsentry-application\tmove\t-\t-\t-\t-\n'
    printf 'sentry-validator\t2\tkalxas\tsentry-application\tmove\t-\t-\t-\t-\n'
  } >>"$fixture_root/config/architecture/module-layers.tsv"
}

pkg15_application_edge=$(fresh_fixture pkg15-application-edge)
add_pkg15_projects "$pkg15_application_edge"
printf '\ndependencies { implementation(project(":sentry-enricher")) }\n' \
  >>"$pkg15_application_edge/sentry-validator/build.gradle.kts"
expect_failure "PKG-15 application edge reintroduction" "$pkg15_application_edge" \
  "forbidden PKG-15 application dependency: sentry-validator -> sentry-enricher"

pkg15_application_import=$(fresh_fixture pkg15-application-import)
add_pkg15_projects "$pkg15_application_import"
mkdir -p "$pkg15_application_import/sentry-validator/src/main/java/example"
printf 'package example;\nimport com.zw3rk.bean.sentry.forktracker.BlockDag;\n' \
  >"$pkg15_application_import/sentry-validator/src/main/java/example/Use.java"
expect_failure "PKG-15 application import reintroduction" "$pkg15_application_import" \
  "forbidden PKG-15 application import in sentry-validator"

add_pkg15_domain() {
  local fixture_root=$1
  local source_root="$fixture_root/sentry-domain/src/main/java/com/zw3rk/bean/sentry"
  printf '\ninclude("sentry-domain")\n' >>"$fixture_root/settings.gradle.kts"
  printf 'sentry-domain\t0\tkalxas\tsentry-domain-library\tmove\t-\t-\t-\t-\n' \
    >>"$fixture_root/config/architecture/module-layers.tsv"
  mkdir -p "$source_root/body" "$source_root/fork"
  printf 'plugins { java }\n' >"$fixture_root/sentry-domain/build.gradle.kts"
  printf 'package com.zw3rk.bean.sentry.body;\n' >"$source_root/body/BodyFetcher.java"
  printf 'package com.zw3rk.bean.sentry.body;\n' >"$source_root/body/HttpBodyFetcher.java"
  printf 'package com.zw3rk.bean.sentry.fork;\n' >"$source_root/fork/BlockDag.java"
  printf 'package com.zw3rk.bean.sentry.fork;\n' >"$source_root/fork/ForkEvent.java"
}

pkg15_extra_domain_type=$(fresh_fixture pkg15-extra-domain-type)
add_pkg15_domain "$pkg15_extra_domain_type"
printf 'package com.zw3rk.bean.sentry.fork;\n' \
  >"$pkg15_extra_domain_type/sentry-domain/src/main/java/com/zw3rk/bean/sentry/fork/Extra.java"
expect_failure "PKG-15 exact four-file domain" "$pkg15_extra_domain_type" \
  "sentry-domain must contain exactly the four PKG-15 production Java sources"

pkg15_non_jdk_import=$(fresh_fixture pkg15-non-jdk-import)
add_pkg15_domain "$pkg15_non_jdk_import"
printf 'import com.zw3rk.bean.sentry.event.SentryEvent;\n' \
  >>"$pkg15_non_jdk_import/sentry-domain/src/main/java/com/zw3rk/bean/sentry/fork/ForkEvent.java"
expect_failure "PKG-15 pure-JDK domain" "$pkg15_non_jdk_import" \
  "non-JDK import in sentry-domain"

pkg14_production_network_edge=$(fresh_fixture pkg14-production-network-edge)
printf '\ninclude("ledger-conway", "network-protocols")\n' \
  >>"$pkg14_production_network_edge/settings.gradle.kts"
mkdir -p \
  "$pkg14_production_network_edge/ledger-conway" \
  "$pkg14_production_network_edge/network-protocols"
printf 'plugins { java }\ndependencies { implementation(project(":network-protocols")) }\n' \
  >"$pkg14_production_network_edge/ledger-conway/build.gradle.kts"
printf 'plugins { java }\n' \
  >"$pkg14_production_network_edge/network-protocols/build.gradle.kts"
{
  printf 'network-protocols\t0\tzw3rk\tcore-library\tretain\t-\t-\t-\t-\n'
  printf 'ledger-conway\t1\tzw3rk\tcore-library\tretain\t-\t-\t-\t-\n'
} >>"$pkg14_production_network_edge/config/architecture/module-layers.tsv"
expect_failure "PKG-14 ledger production network edge" "$pkg14_production_network_edge" \
  "forbidden PKG-14 production dependency: ledger-conway -> network-protocols"

stale=$(fresh_fixture stale)
printf 'plugins { java }\n' >"$stale/exception-source/build.gradle.kts"
expect_failure "stale exception" "$stale" \
  "unused exceptional edge: exception-source -> app"

missing_metadata=$(fresh_fixture missing-metadata)
perl -0pi -e 's/\tapp\tkalxas\tPKG-99\tapp contract is replaced/\tapp\t-\tPKG-99\tapp contract is replaced/' \
  "$missing_metadata/config/architecture/module-layers.tsv"
expect_failure "incomplete exception metadata" "$missing_metadata" \
  "exception metadata incomplete for project 'exception-source'"

undeclared_metadata=$(fresh_fixture undeclared-metadata)
perl -0pi -e 's/leaf\t0\tzw3rk\tcore-library\tretain\t-\t-\t-\t-/leaf\t0\tzw3rk\tcore-library\tretain\t-\tzw3rk\tPKG-98\tunexpected metadata/' \
  "$undeclared_metadata/config/architecture/module-layers.tsv"
expect_failure "metadata without exception" "$undeclared_metadata" \
  "exception metadata without exceptional edges for project 'leaf'"

invalid_layer=$(fresh_fixture invalid-layer)
perl -0pi -e 's/leaf\t0\tzw3rk/leaf\tx\tzw3rk/' \
  "$invalid_layer/config/architecture/module-layers.tsv"
expect_failure "invalid numeric layer" "$invalid_layer" \
  "invalid layer 'x' for project 'leaf'"

duplicate=$(fresh_fixture duplicate)
printf 'leaf\t0\tzw3rk\tcore-library\tretain\t-\t-\t-\t-\n' \
  >>"$duplicate/config/architecture/module-layers.tsv"
expect_failure "duplicate table row" "$duplicate" \
  "duplicate classification for project 'leaf'"

malformed=$(fresh_fixture malformed)
printf 'broken\t0\tzw3rk\tapplication\tmove\t-\t-\t-\n' \
  >>"$malformed/config/architecture/module-layers.tsv"
expect_failure "malformed table row" "$malformed" \
  "expected 9 TSV fields"

extra=$(fresh_fixture extra)
printf 'ghost\t0\tzw3rk\tcore-library\tretain\t-\t-\t-\t-\n' \
  >>"$extra/config/architecture/module-layers.tsv"
expect_failure "extra table project" "$extra" \
  "classification for non-settings project: ghost"

native=$(fresh_fixture native)
printf '\ninclude("ledger-conway", "crypto-ffi-sodium")\n' \
  >>"$native/settings.gradle.kts"
mkdir -p "$native/ledger-conway" "$native/crypto-ffi-sodium"
printf 'plugins { java }\ndependencies { implementation(project(":crypto-ffi-sodium")) }\n' \
  >"$native/ledger-conway/build.gradle.kts"
printf 'plugins { java }\n' >"$native/crypto-ffi-sodium/build.gradle.kts"
printf 'crypto-ffi-sodium\t0\tzw3rk\tcore-native-library\tretain\t-\t-\t-\t-\n' \
  >>"$native/config/architecture/module-layers.tsv"
printf 'ledger-conway\t1\tzw3rk\tcore-library\tretain\t-\t-\t-\t-\n' \
  >>"$native/config/architecture/module-layers.tsv"
expect_failure "ledger native confinement" "$native" \
  "ledger-conway depends on crypto-ffi-sodium"

echo "PASS: dependency-direction checker fixtures"
