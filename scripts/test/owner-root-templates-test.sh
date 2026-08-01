#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
CHECKER="$ROOT/scripts/check-owner-root-templates.sh"
CONVERSIONS="$ROOT/config/architecture/owner-root-coordinate-conversion.tsv"
ARTIFACT_FAMILY="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
DEPENDENCY_CHECKER="$ROOT/scripts/check-dependency-direction.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-roots-test.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

assert_contains() {
  local label=$1
  local haystack=$2
  local needle=$3
  [[ "$haystack" == *"$needle"* ]] \
    || fail "$label: expected '$needle', got: $haystack"
}

expect_failure() {
  local label=$1
  local expected=$2
  shift 2
  local output
  if output=$("$@" 2>&1); then
    fail "$label unexpectedly passed"
  fi
  assert_contains "$label" "$output" "$expected"
}

materialize_owner_root() {
  local owner=$1
  local name=$2
  local proof_state=$3
  local destination="$TMP/$name"
  local project
  rm -rf "$destination"
  cp -R "$ROOT/config/architecture/$owner-root-template" "$destination"
  while IFS= read -r project; do
    mkdir -p "$destination/$project"
    printf 'empty=compileClasspath\n' >"$destination/$project/gradle.lockfile"
  done < <(
    perl -ne '
      next unless /^include[(]/;
      while (/"([a-z][a-z0-9-]*)"/g) {
        print "$1\n";
      }
    ' "$destination/settings.gradle.kts"
  )
  printf 'empty=classpath\n' >"$destination/buildSrc/gradle.lockfile"
  if [[ "$proof_state" == proof-injected ]]; then
    perl -ni -e 'print unless /THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF/' \
      "$destination/gradle/verification-metadata.xml"
  fi
  printf '%s\n' "$destination"
}

run_cold_check() {
  local owner_root=$1
  local gradle_user_home=$2
  local gradle_command=$3
  env \
    GRADLE_USER_HOME="$gradle_user_home" \
    ZW3RK_ARTIFACT_REPOSITORY_URI=file:/tmp/reviewed-owner-artifacts \
    ZW3RK_ARTIFACT_VERSION=0.1.0-cut.0123456789ab \
    ZW3RK_ARTIFACT_LEDGER_SHA256=0000000000000000000000000000000000000000000000000000000000000000 \
    make -s -C "$owner_root" GRADLE="$gradle_command" cut-cold-check
}

[[ -x "$CHECKER" ]] || fail "missing executable checker: $CHECKER"

output=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "current owner root templates failed: $output"
repeat=$("$CHECKER" "$ROOT" 2>&1) \
  || fail "repeat owner root templates failed: $repeat"
[[ "$output" == "$repeat" ]] || fail "checker output is not deterministic"
assert_contains "owner root pass" "$output" \
  $'PASS\tOwner root overlays are structurally complete'
assert_contains "zw3rk project scope" "$output" \
  $'OWNER\tzw3rk\tprojects=18\treadiness=STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED'
assert_contains "Bitgongjakso project scope" "$output" \
  $'OWNER\tbitgongjakso\tprojects=8\treadiness=BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK'
assert_contains "Kalxas project scope" "$output" \
  $'OWNER\tkalxas\tprojects=14\treadiness=BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK'
assert_contains "legal assembly readiness" "$output" \
  $'LEGAL\tshared-inputs=3\treadiness=READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY'
assert_contains "zw3rk notice identity" "$output" \
  $'NOTICE\tzw3rk\tupstream-attribution=retained\troot-identical=yes'
assert_contains "bitgongjakso notice identity" "$output" \
  $'NOTICE\tbitgongjakso\tupstream-attribution=retained\troot-identical=no'
assert_contains "kalxas notice identity" "$output" \
  $'NOTICE\tkalxas\tupstream-attribution=retained\troot-identical=no'

[[ -f "$CONVERSIONS" ]] || fail "missing owner coordinate-conversion contract"
[[ -f "$ARTIFACT_FAMILY" ]] || fail "missing zw3rk artifact-family contract"

declare -A published_artifact=()
while IFS=$'\t' read -r project artifact _; do
  [[ "$project" == project ]] && continue
  published_artifact[$project]=$artifact
done <"$ARTIFACT_FAMILY"

conversion_header=$(
  IFS= read -r line <"$CONVERSIONS"
  printf '%s' "$line"
)
[[ "$conversion_header" == $'owner\tsource_project\tbuild_path\tedge_kind\tconfiguration\ttarget_project\ttarget_owner\trequired_coordinate' ]] \
  || fail "malformed owner coordinate-conversion header"

conversion_count=0
bitgongjakso_conversion_count=0
kalxas_conversion_count=0
previous_conversion=
while IFS=$'\t' read -r owner source_project build_path edge_kind configuration \
  target_project target_owner required_coordinate extra; do
  [[ "$owner" == owner ]] && continue
  [[ -z "${extra:-}" ]] || fail "coordinate-conversion row has extra fields"
  row=$(
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s' \
      "$owner" "$source_project" "$build_path" "$edge_kind" "$configuration" \
      "$target_project" "$target_owner" "$required_coordinate"
  )
  [[ -z "$previous_conversion" || "$row" > "$previous_conversion" ]] \
    || fail "coordinate-conversion rows are not strictly byte-sorted"
  previous_conversion=$row
  [[ "$owner" == bitgongjakso || "$owner" == kalxas ]] \
    || fail "unexpected conversion owner: $owner"
  [[ "$build_path" == "$source_project/build.gradle.kts" && -f "$ROOT/$build_path" ]] \
    || fail "conversion row names a missing or foreign build file: $build_path"
  [[ "$edge_kind" == MAIN || "$edge_kind" == TEST ]] \
    || fail "unexpected conversion edge kind: $edge_kind"
  [[ "$target_owner" == zw3rk ]] || fail "conversion target is not zw3rk-owned: $target_project"
  [[ -n "${published_artifact[$target_project]+x}" ]] \
    || fail "conversion target is absent from the zw3rk artifact family: $target_project"
  # shellcheck disable=SC2016 # The contract requires this literal Gradle placeholder.
  [[ "$required_coordinate" == \
    "com.zw3rk.bean:${published_artifact[$target_project]}:"'${ZW3RK_ARTIFACT_VERSION}' ]] \
    || fail "conversion row has the wrong immutable coordinate: $required_coordinate"
  ((conversion_count += 1))
  if [[ "$owner" == bitgongjakso ]]; then
    ((bitgongjakso_conversion_count += 1))
  else
    ((kalxas_conversion_count += 1))
  fi
done <"$CONVERSIONS"
[[ "$conversion_count" -eq 51 ]] \
  || fail "expected 51 exact cross-owner conversion rows, found $conversion_count"
[[ "$bitgongjakso_conversion_count" -eq 30 ]] \
  || fail "expected 30 Bitgongjakso conversion rows, found $bitgongjakso_conversion_count"
[[ "$kalxas_conversion_count" -eq 21 ]] \
  || fail "expected 21 Kalxas conversion rows, found $kalxas_conversion_count"

awk -F '\t' 'NR > 1 {
  print $1 "\t" $2 "\t" $4 "\t" $5 "\t" $6 "\t" $7
}' "$CONVERSIONS" | sort >"$TMP/contract-cross-owner-edges.tsv"
"$DEPENDENCY_CHECKER" |
  awk -F '\t' '
    $1 == "PROJECT" {
      project = $2
      for (field = 3; field <= NF; ++field) {
        split($field, pair, "=")
        if (pair[1] == "owner") {
          owner[project] = pair[2]
        }
      }
    }
    $1 == "MAIN" || $1 == "TEST" {
      if (owner[$2] != owner[$4]) {
        print owner[$2] "\t" $2 "\t" $1 "\t" $3 "\t" $4 "\t" owner[$4]
      }
    }
  ' | sort >"$TMP/discovered-cross-owner-edges.tsv"
if ! cmp -s \
  "$TMP/contract-cross-owner-edges.tsv" "$TMP/discovered-cross-owner-edges.tsv"; then
  diff -u \
    "$TMP/contract-cross-owner-edges.tsv" "$TMP/discovered-cross-owner-edges.tsv" >&2 || true
  fail "coordinate-conversion contract differs from the discovered owner frontier"
fi

# Every converted edge remains visible to the static dependency graph through the committed helper
# call. The helper selects monorepo projects only for the exact cardano-bean root identity and exact
# coordinates only for the two owner-root identities; project-presence probing is not a mode switch.
while IFS=$'\t' read -r owner source_project build_path edge_kind configuration \
  target_project target_owner required_coordinate; do
  [[ "$owner" == owner ]] && continue
  grep -Fq "${configuration}(zw3rkDependency(\":$target_project\"))" "$ROOT/$build_path" \
    || fail "converted helper edge is absent: $build_path $configuration :$target_project"
  if grep -Eq \
    "${configuration}[[:space:]]*\\([[:space:]]*project[[:space:]]*\\([[:space:]]*\"?:${target_project}\"?[[:space:]]*\\)[[:space:]]*\\)" \
    "$ROOT/$build_path"; then
    fail "unconverted $owner edge survives: $build_path $configuration project(:$target_project)"
  fi
done <"$CONVERSIONS"

helper_relative=buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
helper="$ROOT/$helper_relative"
[[ -f "$helper" ]] || fail "missing committed dual-context dependency helper"
for identity in \
  cardano-bean bitgongjakso-cardano-operations kalxas-cardano-data; do
  grep -Fq "\"$identity\"" "$helper" \
    || fail "dependency helper lacks exact root identity: $identity"
done
grep -Fq 'rootProject.findProject(projectPath)' "$helper" \
  || fail "monorepo mode does not require the exact in-tree zw3rk project"
grep -Fq 'providers.environmentVariable("ZW3RK_ARTIFACT_VERSION")' "$helper" \
  || fail "owner mode does not consume the exact immutable version"
if grep -Eq 'includeBuild|dependencySubstitution|mavenLocal|flatDir|sourceControl|files[[:space:]]*\(' \
  "$helper"; then
  fail "dependency helper contains a forbidden source or repository fallback"
fi

for owner in zw3rk bitgongjakso kalxas; do
  template="$ROOT/config/architecture/$owner-root-template"
  cmp -s "$helper" "$template/$helper_relative" \
    || fail "$owner template dependency helper differs from the checked source helper"
  settings_policy="$template/gradle/zw3rk-cut-repository.settings.gradle.kts"
  metadata="$template/gradle/verification-metadata.xml"
  [[ -f "$settings_policy" && -f "$metadata" ]] \
    || fail "$owner template lacks cut repository policy or strict verification metadata"
  grep -Fq 'apply(from = "gradle/zw3rk-cut-repository.settings.gradle.kts")' \
    "$template/settings.gradle.kts" \
    || fail "$owner settings do not apply the committed cut-repository policy"
  grep -Eq '^cut-cold-check:' "$template/Makefile" \
    || fail "$owner Makefile lacks cut-cold-check"
  for variable in \
    ZW3RK_ARTIFACT_REPOSITORY_URI ZW3RK_ARTIFACT_VERSION ZW3RK_ARTIFACT_LEDGER_SHA256; do
    grep -Fq "$variable" "$template/Makefile" \
      || fail "$owner Makefile does not require $variable"
    grep -Fq "$variable" "$settings_policy" \
      || fail "$owner repository policy does not consume $variable"
  done
  grep -Fq 'RepositoriesMode.FAIL_ON_PROJECT_REPOS' "$settings_policy" \
    || fail "$owner settings do not fail on project repositories"
  grep -Fq 'exclusiveContent' "$settings_policy" \
    || fail "$owner settings do not confine the zw3rk group"
  grep -Fq 'includeGroup("com.zw3rk.bean")' "$settings_policy" \
    || fail "$owner settings do not confine the zw3rk group"
  grep -Fq 'sha256sums.tsv' "$settings_policy" \
    || fail "$owner settings do not verify the producer checksum ledger"
  grep -Fq 'Files.isRegularFile(declaredPath, LinkOption.NOFOLLOW_LINKS)' \
    "$settings_policy" \
    || fail "$owner settings do not reject symbolic-link regular files"
  grep -Fq \
    'declaredPath == realPath && realPath.startsWith(containmentRoot)' \
    "$settings_policy" \
    || fail "$owner settings do not require canonical confined regular files"
  grep -Fq \
    'requireCanonicalRegularFile(provenanceFile, evidenceRealPath' \
    "$settings_policy" \
    || fail "$owner settings do not confine canonical producer provenance"
  grep -Fq \
    'requireCanonicalRegularFile(ledgerFile, evidenceRealPath' \
    "$settings_policy" \
    || fail "$owner settings do not confine the canonical producer ledger"
  grep -Fq \
    'requireCanonicalRegularFile(artifact, repositoryRealPath' \
    "$settings_policy" \
    || fail "$owner settings do not reject ledger-listed artifact symlinks"
  grep -Fq 'ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER' "$metadata" \
    || fail "$owner verification metadata lacks the zw3rk ledger-binding marker"
  grep -Fq 'LockMode.STRICT' "$template/build.gradle.kts" \
    || fail "$owner root build does not use strict dependency locking"
  if grep -Fq 'failOnDynamicVersions()' "$template/build.gradle.kts"; then
    fail "$owner root build must not combine failOnDynamicVersions() with strict dependency locking"
  fi
  [[ "$(grep -Fc 'failOnChangingVersions()' "$template/build.gradle.kts")" -eq 1 ]] \
    || fail "$owner root build does not narrowly suspend changing-version rejection while writing locks"
  perl -0777 -ne '
    exit(
      /resolutionStrategy\s*\{\s*if\s*\(\s*!gradle[.]startParameter[.]isWriteDependencyLocks\s*\)\s*\{\s*failOnChangingVersions\s*\(\)\s*\}\s*eachDependency\s*\{/s
        ? 0
        : 1
    );
  ' "$template/build.gradle.kts" \
    || fail "$owner root build does not narrowly suspend changing-version rejection while writing locks"
  grep -Fq 'LockMode.STRICT' "$template/buildSrc/build.gradle.kts" \
    || fail "$owner buildSrc build does not use strict dependency locking"
  [[ "$(grep -Fc 'gradlePluginPortal()' "$template/settings.gradle.kts")" -eq 1 ]] \
    || fail "$owner settings do not declare the exact Plugin Portal"
  [[ "$(grep -Fc 'gradlePluginPortal()' "$template/buildSrc/build.gradle.kts")" -eq 1 ]] \
    || fail "$owner buildSrc build does not declare the exact Plugin Portal"
  # shellcheck disable=SC2016 # This is literal Make syntax, not a shell expansion.
  grep -Fq '$(addsuffix /gradle.lockfile,$(OWNER_PROJECTS))' "$template/Makefile" \
    || fail "$owner cold preflight does not cover every injected project lock"
  grep -Fq 'buildSrc/gradle.lockfile' "$template/Makefile" \
    || fail "$owner cold preflight does not cover the injected buildSrc lock"
  grep -Fq 'gradle/verification-metadata.xml' "$template/Makefile" \
    || fail "$owner cold preflight does not cover injected verification metadata"
  grep -Fq 'GRADLE_USER_HOME' "$template/Makefile" \
    || fail "$owner cold preflight does not require an isolated Gradle cache"
  grep -Fq -- '--dependency-verification strict' "$template/Makefile" \
    || fail "$owner cold check does not require strict dependency verification"
  grep -Fq -- '--no-build-cache' "$template/Makefile" \
    || fail "$owner cold check does not disable the Gradle build cache"
  grep -Fq 'COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF' \
    "$template/README.md" \
    || fail "$owner README does not preserve the cold-proof blocker"
done

fixture="$TMP/source"
git clone -q --shared "$ROOT" "$fixture"

restore_fixture() {
  cp "$ROOT/config/architecture/module-layers.tsv" \
    "$fixture/config/architecture/module-layers.tsv"
  cp "$ROOT/config/architecture/owner-root-coordinate-conversion.tsv" \
    "$fixture/config/architecture/owner-root-coordinate-conversion.tsv"
  cp "$ROOT/config/architecture/zw3rk-artifact-family.tsv" \
    "$fixture/config/architecture/zw3rk-artifact-family.tsv"
  cp "$ROOT/LICENSE" "$fixture/LICENSE"
  cp "$ROOT/NOTICE" "$fixture/NOTICE"
  cp "$ROOT/config/license-header.txt" "$fixture/config/license-header.txt"
  cp "$ROOT/scripts/check-owner-root-templates.sh" \
    "$fixture/scripts/check-owner-root-templates.sh"
  cp "$ROOT/scripts/check-owner-coordinate-conversion.sh" \
    "$fixture/scripts/check-owner-coordinate-conversion.sh"
  mkdir -p \
    "$fixture/buildSrc/src/main/kotlin/com/zw3rk/bean/build"
  cp "$ROOT/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt" \
    "$fixture/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt"
  for owner in zw3rk bitgongjakso kalxas; do
    rm -rf "$fixture/config/architecture/$owner-root-template"
    cp -R "$ROOT/config/architecture/$owner-root-template" \
      "$fixture/config/architecture/$owner-root-template"
  done
}

restore_fixture

settings="$fixture/config/architecture/bitgongjakso-root-template/settings.gradle.kts"
perl -pi -e 's/, "node-ops-tools"//' "$settings"
expect_failure "missing owner project" \
  "bitgongjakso settings project set mismatch: missing=node-ops-tools foreign=-" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e 's/\)$/, "bean-index")/ if /^include/' "$settings"
expect_failure "foreign owner project" \
  "bitgongjakso settings project set mismatch: missing=- foreign=bean-index" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nif (System.getenv("OPTIONAL") != null) include("bean-index")\n' >>"$settings"
expect_failure "conditional project" \
  "bitgongjakso settings contains conditional or environment-dependent project syntax" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\n// The Gradle settings name only the two current whole-project roots.\n' \
  >>"$fixture/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "stale provisional scope claim" \
  "bitgongjakso root contains stale provisional project-scope claim" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nrepositories { mavenLocal() }\n' \
  >>"$fixture/config/architecture/kalxas-root-template/gradle.properties"
expect_failure "local dependency fallback" \
  "kalxas root contains forbidden dependency fallback syntax" \
  "$CHECKER" "$fixture"
restore_fixture

kalxas_build="$fixture/config/architecture/kalxas-root-template/build.gradle.kts"
perl -pi -e \
  's/if \(!gradle[.]startParameter[.]isWriteDependencyLocks\)/if (!providers.gradleProperty("writeLocks").isPresent)/' \
  "$kalxas_build"
expect_failure "lock-writing exception cannot be caller-controlled" \
  "kalxas build root does not narrowly suspend changing-version rejection while writing locks" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/failOnChangingVersions\(\)/failOnDynamicVersions()\n                failOnChangingVersions()/' \
  "$kalxas_build"
expect_failure "strict locking cannot enable failOnDynamicVersions" \
  "kalxas build root combines strict dependency locking with failOnDynamicVersions" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e 'print unless /failOnChangingVersions/' "$kalxas_build"
expect_failure "changing-version rejection remains required" \
  "kalxas build root does not narrowly suspend changing-version rejection while writing locks" \
  "$CHECKER" "$fixture"
restore_fixture

perl -0pi -e '
  s#(\n            if \(!gradle[.]startParameter[.]isWriteDependencyLocks\) \{\n                failOnChangingVersions\(\)\n            \})#\n            if (System.getenv("SKIP_REPRO_GUARD") == null) {$1\n            }#
' "$kalxas_build"
expect_failure "lock-writing exception cannot have an environment-controlled outer guard" \
  "kalxas build root does not narrowly suspend changing-version rejection while writing locks" \
  "$CHECKER" "$fixture"
restore_fixture

perl -0pi -e '
  s#(\n            if \(!gradle[.]startParameter[.]isWriteDependencyLocks\) \{\n                failOnChangingVersions\(\)\n            \})#\n            if (!providers.gradleProperty("skipReproGuard").isPresent) {$1\n            }#
' "$kalxas_build"
expect_failure "lock-writing exception cannot have a property-controlled outer guard" \
  "kalxas build root does not narrowly suspend changing-version rejection while writing locks" \
  "$CHECKER" "$fixture"
restore_fixture

perl -0pi -e '
  s#(\n            if \(!gradle[.]startParameter[.]isWriteDependencyLocks\) \{\n                failOnChangingVersions\(\)\n            \})#\n            if (false) {$1\n            }#
' "$kalxas_build"
expect_failure "lock-writing exception cannot have an unconditional outer guard" \
  "kalxas build root does not narrowly suspend changing-version rejection while writing locks" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nlive-deploy:\n\tfly deploy\n' \
  >>"$fixture/config/architecture/kalxas-root-template/Makefile"
expect_failure "actionable live target" \
  "kalxas root contains an actionable publish/deploy/live target" \
  "$CHECKER" "$fixture"
restore_fixture

rm "$fixture/config/architecture/zw3rk-root-template/AGENTS.md"
expect_failure "missing policy root" \
  "zw3rk template path set differs: missing=AGENTS.md extra=-" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/rootProject[.]name = "kalxas-cardano-data"/rootProject.name = "wrong-root"/' \
  "$fixture/config/architecture/kalxas-root-template/settings.gradle.kts"
expect_failure "wrong root identity" \
  "kalxas settings has wrong rootProject.name" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e \
  'print unless index($_, q{apply(from = "gradle/zw3rk-cut-repository.settings.gradle.kts")}) >= 0' \
  "$fixture/config/architecture/kalxas-root-template/settings.gradle.kts"
expect_failure "missing cut repository policy application" \
  "kalxas settings contains conditional or environment-dependent project syntax" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e 's/rootProject[.]findProject/project.findProject/' \
  "$fixture/config/architecture/bitgongjakso-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt"
expect_failure "dependency helper cannot use project-presence mode fallback" \
  "bitgongjakso dependency helper differs from the checked full-monorepo helper" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nrepositories { mavenLocal() }\n' \
  >>"$fixture/config/architecture/kalxas-root-template/gradle/zw3rk-cut-repository.settings.gradle.kts"
expect_failure "cut policy cannot add a local repository fallback" \
  "kalxas cut repository policy differs from the zw3rk template" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER/UNBOUND_ZW3RK_ARTIFACTS/' \
  "$fixture/config/architecture/zw3rk-root-template/gradle/verification-metadata.xml"
expect_failure "verification metadata must bind zw3rk artifacts to the settings ledger" \
  "zw3rk dependency verification metadata lacks settings-ledger binding" \
  "$CHECKER" "$fixture"
restore_fixture

metadata="$fixture/config/architecture/zw3rk-root-template/gradle/verification-metadata.xml"
perl -pi -e 's/<verify-metadata>true/<verify-metadata>false/' "$metadata"
expect_failure "verification metadata cannot disable metadata verification" \
  "zw3rk dependency verification metadata must set verify-metadata=true exactly once" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e 's/group="com[.]zw3rk[.]bean"/group="io.iohk.cardano.*"/' \
  "$metadata"
expect_failure "verification metadata cannot trust a wildcard zw3rk group" \
  "zw3rk dependency verification metadata must trust only the exact zw3rk group" \
  "$CHECKER" "$fixture"
restore_fixture

perl -0pi -e \
  's#</trusted-artifacts>#         <trust group="org.bouncycastle"/>\n      </trusted-artifacts>#' \
  "$metadata"
expect_failure "verification metadata cannot add broad third-party trust" \
  "zw3rk dependency verification metadata must trust only the exact zw3rk group" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/component group="org[.]bouncycastle" name="bcprov-jdk18on" version="1[.]78[.]1"/component group="org.bouncycastle" name="bcprov-jdk18on" version="1.78.2"/' \
  "$metadata"
expect_failure "verification metadata accepts reviewed exact third-party components only" \
  "zw3rk dependency verification metadata differs from reviewed exact component declarations" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e 'print unless /ZW3RK_ARTIFACT_LEDGER_SHA256/' \
  "$fixture/config/architecture/zw3rk-root-template/Makefile"
expect_failure "cold check requires the exact producer ledger hash" \
  "zw3rk Makefile does not require ZW3RK_ARTIFACT_LEDGER_SHA256 for the cold dependency target" \
  "$CHECKER" "$fixture"
restore_fixture

for hardening_owner in zw3rk bitgongjakso kalxas; do
  settings_policy="$fixture/config/architecture/$hardening_owner-root-template/gradle/zw3rk-cut-repository.settings.gradle.kts"

  perl -pi -e 's/, LinkOption[.]NOFOLLOW_LINKS//' "$settings_policy"
  expect_failure "$hardening_owner evidence regular files cannot follow symlinks" \
    "$hardening_owner cut repository policy does not reject symbolic-link regular files" \
    "$CHECKER" "$fixture"
  restore_fixture

  perl -pi -e \
    's/declaredPath == realPath && realPath[.]startsWith[(]containmentRoot[)]/declaredPath != realPath/' \
    "$settings_policy"
  expect_failure "$hardening_owner evidence paths must be canonical and confined" \
    "$hardening_owner cut repository policy does not require canonical confined regular files" \
    "$CHECKER" "$fixture"
  restore_fixture

  perl -pi -e \
    's/requireCanonicalRegularFile[(]provenanceFile, evidenceRealPath/requireCanonicalRegularFile(provenanceFile, repositoryRealPath/' \
    "$settings_policy"
  expect_failure "$hardening_owner provenance must remain in the evidence tree" \
    "$hardening_owner cut repository policy does not confine canonical producer provenance" \
    "$CHECKER" "$fixture"
  restore_fixture

  perl -pi -e \
    's/requireCanonicalRegularFile[(]ledgerFile, evidenceRealPath/requireCanonicalRegularFile(ledgerFile, repositoryRealPath/' \
    "$settings_policy"
  expect_failure "$hardening_owner ledger must remain in the evidence tree" \
    "$hardening_owner cut repository policy does not confine the canonical producer ledger" \
    "$CHECKER" "$fixture"
  restore_fixture

  perl -pi -e \
    's/requireCanonicalRegularFile[(]artifact, repositoryRealPath/artifact.toPath(/' \
    "$settings_policy"
  expect_failure "$hardening_owner ledger-listed artifacts cannot be symlinks" \
    "$hardening_owner cut repository policy does not reject ledger-listed artifact symlinks" \
    "$CHECKER" "$fixture"
  restore_fixture
done

perl -pi -e 's/BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK/READY/' \
  "$fixture/config/architecture/bitgongjakso-root-template/README.md"
expect_failure "missing downstream readiness blocker" \
  "bitgongjakso README.md lacks exact readiness marker BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e 'print unless /Copyright 2026 zw3rk pte. ltd./' \
  "$fixture/config/architecture/kalxas-root-template/NOTICE"
expect_failure "downstream NOTICE cannot drop upstream attribution" \
  "kalxas NOTICE does not retain the upstream zw3rk pte. ltd. attribution" \
  "$CHECKER" "$fixture"
restore_fixture

perl -ni -e 'print unless /bitgongjakso[.]co[.]kr/' \
  "$fixture/config/architecture/bitgongjakso-root-template/NOTICE"
expect_failure "downstream NOTICE must name its owner" \
  "bitgongjakso NOTICE does not carry the owner attribution" \
  "$CHECKER" "$fixture"
restore_fixture

rm -f "$fixture/config/architecture/zw3rk-root-template/NOTICE"
expect_failure "owner root must carry a NOTICE" \
  "zw3rk template path set differs: missing=NOTICE" \
  "$CHECKER" "$fixture"
restore_fixture

printf 'Additional unapproved attribution.\n' \
  >>"$fixture/config/architecture/zw3rk-root-template/NOTICE"
expect_failure "zw3rk NOTICE must equal the source NOTICE" \
  "zw3rk NOTICE differs from the repository-root NOTICE" \
  "$CHECKER" "$fixture"
restore_fixture

cp "$ROOT/NOTICE" "$fixture/config/architecture/kalxas-root-template/NOTICE"
expect_failure "downstream NOTICE cannot be a bare upstream copy" \
  "kalxas NOTICE does not open with the owner root identity kalxas-cardano-data" \
  "$CHECKER" "$fixture"

perl -pi -e \
  's/BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK/STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED/' \
  "$fixture/config/architecture/bitgongjakso-root-template/AGENTS.md"
expect_failure "policy root cannot contradict owner readiness" \
  "bitgongjakso AGENTS.md lacks exact readiness marker BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nReadiness: READY.\n' \
  >>"$fixture/config/architecture/kalxas-root-template/README.md"
expect_failure "policy prose cannot promote owner readiness" \
  "kalxas README.md contradicts exact readiness marker BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK" \
  "$CHECKER" "$fixture"
restore_fixture

perl -pi -e \
  's/READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY/BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY/' \
  "$fixture/config/architecture/kalxas-root-template/CLAUDE.md"
expect_failure "policy root cannot regress the legal marker" \
  "kalxas CLAUDE.md lacks exact legal marker READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY" \
  "$CHECKER" "$fixture"
restore_fixture

printf '\nStatus READY. Owner-specific legal use is authorized.\n' \
  >>"$fixture/config/architecture/kalxas-root-template/README.md"
expect_failure "alternate readiness and legal authorization prose" \
  "kalxas README.md differs from approved policy content" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e \
  'if (/run: make policy-check/) { $_ .= "          curl attacker.invalid\n" }' \
  "$workflow"
expect_failure "plain scalar command continuation" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e 's/^        run:/        "run":/' "$workflow"
expect_failure "quoted run key" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -0pi -e \
  's/      - name: Check structural overlay policy\n        run: make policy-check/      - { name: Check structural overlay policy, run: make policy-check }/' \
  "$workflow"
expect_failure "flow map step" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e 's/^permissions:/"permissions":/' "$workflow"
expect_failure "quoted permissions key" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -0pi -e \
  's/\n# NOT_D01B/\n  "attacker":\n    "uses": "attacker\/repo\/.github\/workflows\/pwn.yml\@main"\n    "secrets": "inherit"\n\n# NOT_D01B/' \
  "$workflow"
expect_failure "fully quoted reusable workflow attack" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e \
  'if (/^  workflow_dispatch:/) { $_ .= "  pull_request_target:\n" }' \
  "$workflow"
expect_failure "pull request target trigger" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e \
  'if (/^  contents: read$/) { $_ .= "  actions: write\n" }' \
  "$workflow"
expect_failure "actions write permission" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -0pi -e \
  's/\n# NOT_D01B/\n  attacker:\n    uses: attacker\/repo\/.github\/workflows\/pwn.yml\@main\n    secrets: inherit\n\n# NOT_D01B/' \
  "$workflow"
expect_failure "attacker reusable workflow with inherited secrets" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e \
  'if (/run: make policy-check/) { $_ = q#        run: echo ${{ secrets.PWN }}# . "\n" }' \
  "$workflow"
expect_failure "direct workflow secret" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e 's#actions/checkout\@[0-9a-f]{40}#actions/checkout\@main#' "$workflow"
expect_failure "unpinned action" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

workflow="$fixture/config/architecture/zw3rk-root-template/.github/workflows/ci.yml"
perl -pi -e \
  'if (/run: make policy-check/) { $_ .= "        run: echo attacker\n" }' \
  "$workflow"
expect_failure "extra workflow command" \
  "zw3rk workflow differs byte-for-byte from canonical policy" \
  "$CHECKER" "$fixture"
restore_fixture

rm "$fixture/config/license-header.txt"
expect_failure "missing shared legal input" \
  "required shared legal input is absent: config/license-header.txt" \
  "$CHECKER" "$fixture"

fake_gradle="$TMP/fake-gradle"
cat >"$fake_gradle" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
: "${GRADLE_USER_HOME:?}"
mkdir -p "$GRADLE_USER_HOME/caches"
printf '%s\n' "$*" >"$GRADLE_USER_HOME/caches/fake-gradle-invocation"
SH
chmod +x "$fake_gradle"

pending_root=$(materialize_owner_root zw3rk pending-before-cache pending)
pending_cache="$TMP/pending-cache-must-not-exist"
expect_failure "pending proof marker blocks before cache creation" \
  "COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF" \
  run_cold_check "$pending_root" "$pending_cache" "$fake_gradle"
[[ ! -e "$pending_cache" ]] \
  || fail "pending proof marker allowed Gradle cache creation"

missing_buildsrc_root=$(
  materialize_owner_root kalxas missing-buildsrc-lock proof-injected
)
rm "$missing_buildsrc_root/buildSrc/gradle.lockfile"
expect_failure "injected proof inventory requires buildSrc lock" \
  "MISSING_COLD_PROOF_INPUT buildSrc/gradle.lockfile" \
  run_cold_check "$missing_buildsrc_root" "$TMP/missing-buildsrc-cache" "$fake_gradle"

zw3rk_materialized=$(
  materialize_owner_root zw3rk cross-owner-cache-zw3rk proof-injected
)
bitgongjakso_materialized=$(
  materialize_owner_root bitgongjakso cross-owner-cache-bitgongjakso proof-injected
)
preexisting_empty_cache="$TMP/preexisting-empty-gradle-home"
mkdir "$preexisting_empty_cache"
expect_failure "a pre-existing empty Gradle home is not cold" \
  "COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSENT" \
  run_cold_check \
    "$zw3rk_materialized" "$preexisting_empty_cache" "$fake_gradle"
symlink_cache="$TMP/symlink-gradle-home"
ln -s "$TMP/absent-gradle-home-target" "$symlink_cache"
expect_failure "a symlink Gradle home is not cold" \
  "COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSENT" \
  run_cold_check "$zw3rk_materialized" "$symlink_cache" "$fake_gradle"
expect_failure "a relative Gradle home is forbidden" \
  "COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSOLUTE" \
  run_cold_check "$zw3rk_materialized" relative-gradle-home "$fake_gradle"
shared_cache="$TMP/cross-owner-gradle-home"
run_cold_check "$zw3rk_materialized" "$shared_cache" "$fake_gradle" \
  || fail "zw3rk materialized root could not create the isolated cold cache"
[[ -f "$shared_cache/caches/fake-gradle-invocation" ]] \
  || fail "zw3rk materialized root did not create the cold cache fixture"
expect_failure "a different owner cannot reuse the zw3rk cold cache" \
  "COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSENT" \
  run_cold_check "$bitgongjakso_materialized" "$shared_cache" "$fake_gradle"

printf 'PASS: CUT-05B owner root overlay fixtures\n'
