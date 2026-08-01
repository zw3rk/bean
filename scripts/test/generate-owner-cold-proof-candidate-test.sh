#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GENERATOR_SOURCE="$ROOT/scripts/architecture/generate-owner-cold-proof-candidate.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-candidate-test.XXXXXX")
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT

fail() {
  printf 'generate-owner-cold-proof-candidate-test: %s\n' "$*" >&2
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

sha256_file() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sha256sum "$1" | awk '{print $1}'
  fi
}

entry_mode() {
  if stat -c '%a' "$1" >/dev/null 2>&1; then
    stat -c '%a' "$1"
  else
    stat -f '%Lp' "$1"
  fi
}

owner_projects() {
  case "$1" in
    zw3rk)
      printf '%s\n' \
        bean-platform benchmark cbor consensus crypto crypto-ffi-sodium \
        ledger-byron ledger-conway ledger-dijkstra network-mux \
        network-protocols node-app node-diagnostics node-diffusion \
        node-observability-api plutus-uplc storage testkit
      ;;
    bitgongjakso)
      printf '%s\n' \
        bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools \
        relay-app relay-runtime tx-fuzzer
      ;;
    kalxas)
      printf '%s\n' \
        bean-index dex-pending kalxas-chain-adapter kalxas-chain-model \
        sentry-agent sentry-coordinator sentry-domain sentry-enricher \
        sentry-event sentry-forktracker sentry-ingest sentry-protocol \
        sentry-spool sentry-validator
      ;;
    *) fail "unknown owner: $1" ;;
  esac
}

[[ -x "$GENERATOR_SOURCE" ]] || fail "candidate generator is absent or non-executable"

SOURCE="$TMP/source"
ARTIFACT_REPOSITORY="$TMP/artifact-repository"
ARTIFACT_TUPLE="$TMP/artifact-tuple.properties"
FAKE_GRADLE="$TMP/fake-gradle"
GRADLE_LOG="$TMP/gradle.log"
MATERIALIZER_LOG="$TMP/materializer.log"
mkdir -p "$SOURCE/scripts/architecture" "$ARTIFACT_REPOSITORY/.bean-evidence"
cp "$GENERATOR_SOURCE" \
  "$SOURCE/scripts/architecture/generate-owner-cold-proof-candidate.sh"
printf '/ignored-proof-inputs/\n' >"$SOURCE/.gitignore"

cat >"$SOURCE/scripts/verify-local-artifact-repository.sh" <<'SCRIPT'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"${FIXTURE_ARTIFACT_VERIFIER_LOG:?}"
[[ "$*" == *"--artifact-tuple"* ]] || exit 31
SCRIPT
chmod +x "$SOURCE/scripts/verify-local-artifact-repository.sh"

for owner in zw3rk bitgongjakso kalxas; do
  materializer="$SOURCE/scripts/architecture/materialize-$owner-rehearsal.sh"
  cat >"$materializer" <<'SCRIPT'
#!/usr/bin/env bash
set -euo pipefail
owner=${0##*/}
owner=${owner#materialize-}
owner=${owner%-rehearsal.sh}
output=
evidence=
while (($#)); do
  case "$1" in
    --output) shift; output=${1-} ;;
    --evidence) shift; evidence=${1-} ;;
  esac
  shift
done
[[ -n "$output" && -n "$evidence" && ! -e "$output" && ! -e "$evidence" ]]
printf '%s\t%s\t%s\n' "$owner" "$output" "$evidence" \
  >>"${FIXTURE_MATERIALIZER_LOG:?}"
mkdir -p "$output/buildSrc" "$output/gradle" "$evidence"
printf '%s\n' "$owner" >"$output/.fixture-owner"
printf 'fixture evidence\n' >"$evidence/tree.tsv"
if [[ "${FIXTURE_MUTATE_SOURCE:-0}" == 1 ]]; then
  printf 'mutation\n' >"${FIXTURE_SOURCE:?}/unexpected-mutation"
fi
SCRIPT
  chmod +x "$materializer"
done

cat >"$FAKE_GRADLE" <<'SCRIPT'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1-}" == --version ]]; then
  printf '\nGradle %s\n' "${FIXTURE_GRADLE_VERSION:-9.4.1}"
  exit 0
fi
printf '%s\t%s\n' "${GRADLE_USER_HOME:-}" "$*" >>"${FIXTURE_GRADLE_LOG:?}"
[[ -n "${GRADLE_USER_HOME:-}" && "$GRADLE_USER_HOME" == /* ]]
[[ ! -e "$GRADLE_USER_HOME" && ! -L "$GRADLE_USER_HOME" ]]
[[ "$*" == *"--no-daemon"* ]]
[[ "$*" == *"--no-build-cache"* ]]
[[ "$*" == *"--max-workers=1"* ]]
[[ "$*" == *"--refresh-dependencies"* ]]
[[ "$*" == *"--write-locks"* ]]
[[ "$*" == *"beanResolveAllLockableConfigurations"* ]]
init_script=
previous=
for argument in "$@"; do
  if [[ "$previous" == --init-script ]]; then
    init_script=$argument
    break
  fi
  previous=$argument
done
[[ -f "$init_script" ]]
grep -F 'project.tasks.register("beanResolveLockableConfigurations")' \
  "$init_script" >/dev/null
grep -F 'root.tasks.register("beanResolveAllLockableConfigurations")' \
  "$init_script" >/dev/null
grep -F 'dependsOn resolveTasks' "$init_script" >/dev/null
grep -F 'configuration.canBeResolved' "$init_script" >/dev/null
grep -F 'configuration.incoming.files.files' "$init_script" >/dev/null
mkdir "$GRADLE_USER_HOME"
project=
previous=
for argument in "$@"; do
  if [[ "$previous" == -p || "$previous" == --project-dir ]]; then
    project=$argument
    break
  fi
  previous=$argument
done
[[ -n "$project" ]]
if [[ "$project" == */buildSrc ]]; then
  printf 'org.example:reviewed-plugin:2.0=classpath\n' \
    >"$project/gradle.lockfile"
  exit 0
fi
[[ "$*" == *"--write-verification-metadata sha256"* ]]
owner=$(<"$project/.fixture-owner")
case "$owner" in
  zw3rk)
    projects=(
      bean-platform benchmark cbor consensus crypto crypto-ffi-sodium
      ledger-byron ledger-conway ledger-dijkstra network-mux network-protocols
      node-app node-diagnostics node-diffusion node-observability-api
      plutus-uplc storage testkit
    )
    ;;
  bitgongjakso)
    projects=(
      bean-commons bean-wallet node-ops-forge node-ops-perf node-ops-tools
      relay-app relay-runtime tx-fuzzer
    )
    ;;
  kalxas)
    projects=(
      bean-index dex-pending kalxas-chain-adapter kalxas-chain-model
      sentry-agent sentry-coordinator sentry-domain sentry-enricher sentry-event
      sentry-forktracker sentry-ingest sentry-protocol sentry-spool
      sentry-validator
    )
    ;;
  *) exit 41 ;;
esac
first=1
for module in "${projects[@]}"; do
  mkdir -p "$project/$module"
  if [[ "$first" == 1 ]]; then
    {
      printf 'com.zw3rk.bean:cbor:%s=compileClasspath\n' \
        "${ZW3RK_ARTIFACT_VERSION:?}"
      printf 'org.example:reviewed-library:1.0=compileClasspath\n'
      printf 'org.example:uncommon-library:3.0=ownerProofResolvable\n'
    } >"$project/$module/gradle.lockfile"
    first=0
  else
    printf 'empty=compileClasspath\n' >"$project/$module/gradle.lockfile"
  fi
done
if [[ "${FIXTURE_OMIT_LOCK:-0}" == 1 ]]; then
  last_index=$((${#projects[@]} - 1))
  rm "$project/${projects[$last_index]}/gradle.lockfile"
fi
cat >"$project/gradle/verification-metadata.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata>
  <!-- THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF -->
  <components>
    <component group="org.example" name="reviewed-library" version="1.0">
      <artifact name="reviewed-library-1.0.jar">
        <sha256 value="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          origin="Generated by Gradle"/>
      </artifact>
    </component>
    <component group="org.example" name="reviewed-plugin" version="2.0">
      <artifact name="reviewed-plugin-2.0.jar">
        <sha256 value="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
          origin="Generated by Gradle"/>
      </artifact>
    </component>
    <component group="org.example" name="uncommon-library" version="3.0">
      <artifact name="uncommon-library-3.0.jar">
        <sha256 value="cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
          origin="Generated by Gradle"/>
      </artifact>
    </component>
  </components>
</verification-metadata>
XML
if [[ "${FIXTURE_OMIT_METADATA_COMPONENT:-0}" == 1 ]]; then
  perl -0pi -e \
    's#\s*<component group="org\.example" name="reviewed-plugin".*?</component>##s' \
    "$project/gradle/verification-metadata.xml"
fi
if [[ -n "${FIXTURE_LATE_OUTPUT:-}" ]]; then
  mkdir "$FIXTURE_LATE_OUTPUT"
fi
SCRIPT
chmod +x "$FAKE_GRADLE"

printf 'path\tsha256\nfixture\t%s\n' \
  aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  >"$ARTIFACT_REPOSITORY/.bean-evidence/sha256sums.tsv"

git -C "$SOURCE" init -q
git -C "$SOURCE" config user.name "Owner candidate fixture"
git -C "$SOURCE" config user.email owner-candidate@example.invalid
git -C "$SOURCE" add .
git -C "$SOURCE" commit -qm "fixture: candidate source"
CUT_SHA=$(git -C "$SOURCE" rev-parse HEAD)
GENERATOR="$SOURCE/scripts/architecture/generate-owner-cold-proof-candidate.sh"
VERSION="0.1.0-cut.${CUT_SHA:0:12}"
LEDGER_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
TREE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
cat >"$ARTIFACT_TUPLE" <<EOF
format=bean-local-split-artifact-tuple-v1
cut_sha=$CUT_SHA
version=$VERSION
ledger_sha256=$LEDGER_SHA
repository_tree_sha256=$TREE_SHA
EOF
TUPLE_SHA=$(sha256_file "$ARTIFACT_TUPLE")

export FIXTURE_ARTIFACT_VERIFIER_LOG="$TMP/artifact-verifier.log"
export FIXTURE_GRADLE_LOG="$GRADLE_LOG"
export FIXTURE_MATERIALIZER_LOG="$MATERIALIZER_LOG"
export FIXTURE_SOURCE="$SOURCE"

run_generator() {
  local owner=$1
  local output=$2
  "$GENERATOR" \
    --repository "$SOURCE" \
    --cut-sha "$CUT_SHA" \
    --version "$VERSION" \
    --owner "$owner" \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$output" \
    --gradle "$FAKE_GRADLE"
}

for owner in zw3rk bitgongjakso kalxas; do
  output="$TMP/candidate-$owner"
  run_generator "$owner" "$output" >/dev/null \
    || fail "$owner candidate generation failed"
  [[ -f "$output/candidate-manifest.tsv" ]] \
    || fail "$owner candidate manifest is absent"
  grep -Fx "format=bean-owner-cold-proof-candidate-v1" \
    "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate format is absent"
  grep -Fx "owner=$owner" "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate owner binding is absent"
  grep -Fx "cut_sha=$CUT_SHA" "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate CUT binding is absent"
  grep -Fx "version=$VERSION" "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate version binding is absent"
  grep -Fx "artifact_tuple_sha256=$TUPLE_SHA" \
    "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate tuple binding is absent"
  grep -Fx "artifact_ledger_sha256=$LEDGER_SHA" \
    "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate ledger binding is absent"
  grep -Fx "artifact_repository_tree_sha256=$TREE_SHA" \
    "$output/candidate-manifest.tsv" >/dev/null \
    || fail "$owner candidate tree binding is absent"
  grep -F 'origin="Generated by Gradle"' \
    "$output/gradle/verification-metadata.xml" >/dev/null \
    || fail "$owner generator hid the generated origin"
  grep -F 'THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF' \
    "$output/gradle/verification-metadata.xml" >/dev/null \
    || fail "$owner generator removed the pending review marker"
  expected_payload=$(owner_projects "$owner" | wc -l | tr -d ' ')
  expected_payload=$((expected_payload + 2))
  actual_payload=$(find "$output" -type f ! -name candidate-manifest.tsv | wc -l | tr -d ' ')
  [[ "$actual_payload" == "$expected_payload" ]] \
    || fail "$owner candidate payload count differs"
  while IFS= read -r entry; do
    mode=$(entry_mode "$entry")
    (( (8#$mode & 8#222) == 0 )) \
      || fail "$owner candidate entry is writable: $entry"
  done < <(find "$output" -print)
done

[[ $(wc -l <"$GRADLE_LOG" | tr -d ' ') == 6 ]] \
  || fail "generator did not use exactly separate root/buildSrc Gradle runs"
root_cache=$(sed -n '1s/\t.*//p' "$GRADLE_LOG")
buildsrc_cache=$(sed -n '2s/\t.*//p' "$GRADLE_LOG")
[[ -n "$root_cache" && -n "$buildsrc_cache" && "$root_cache" != "$buildsrc_cache" ]] \
  || fail "root and buildSrc Gradle caches were not distinct"
[[ $(cut -f1 "$GRADLE_LOG" | sort -u | wc -l | tr -d ' ') == 6 ]] \
  || fail "Gradle caches were reused across candidate runs"
[[ $(wc -l <"$MATERIALIZER_LOG" | tr -d ' ') == 3 ]] \
  || fail "one committed-object materializer was not used per owner"

SOURCE_CLONE="$TMP/source-clone"
git clone -q "$SOURCE" "$SOURCE_CLONE"
"$GENERATOR" \
  --repository "$SOURCE_CLONE" \
  --cut-sha "$CUT_SHA" \
  --version "$VERSION" \
  --owner zw3rk \
  --artifact-repository "$ARTIFACT_REPOSITORY" \
  --artifact-tuple "$ARTIFACT_TUPLE" \
  --output "$TMP/distinct-clean-checkout" \
  --gradle "$FAKE_GRADLE" >/dev/null \
  || fail "distinct clean checkout at the exact CUT_SHA was rejected"

FOREIGN_ROOT="$TMP/foreign-generator-root"
mkdir -p "$FOREIGN_ROOT/scripts/architecture"
cp "$GENERATOR_SOURCE" \
  "$FOREIGN_ROOT/scripts/architecture/generate-owner-cold-proof-candidate.sh"
printf 'foreign generator root\n' >"$FOREIGN_ROOT/README.md"
git -C "$FOREIGN_ROOT" init -q
git -C "$FOREIGN_ROOT" config user.name "Foreign generator fixture"
git -C "$FOREIGN_ROOT" config user.email foreign-generator@example.invalid
git -C "$FOREIGN_ROOT" add .
git -C "$FOREIGN_ROOT" commit -qm "fixture: foreign generator root"
FOREIGN_GENERATOR="$FOREIGN_ROOT/scripts/architecture/generate-owner-cold-proof-candidate.sh"
expect_failure "different-HEAD generator root" \
  "generator script root HEAD does not equal CUT_SHA" \
  "$FOREIGN_GENERATOR" --repository "$SOURCE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$TMP/foreign-generator-output" --gradle "$FAKE_GRADLE"

printf 'dirty generator root\n' >"$SOURCE/generator-root-dirty"
expect_failure "dirty generator root" \
  "generator script root must be clean at CUT_SHA" \
  "$GENERATOR" --repository "$SOURCE_CLONE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$TMP/dirty-generator-root" --gradle "$FAKE_GRADLE"
rm "$SOURCE/generator-root-dirty"

expect_failure "repository subdirectory" "repository must be its true Git top-level" \
  "$GENERATOR" --repository "$SOURCE/scripts" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$TMP/repository-subdirectory" --gradle "$FAKE_GRADLE"

expect_failure "inside-generator-root output" \
  "output target must be outside the generator script root" \
  "$GENERATOR" --repository "$SOURCE_CLONE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$SOURCE/inside-generator-root" --gradle "$FAKE_GRADLE"

IGNORED_INPUTS="$SOURCE/ignored-proof-inputs"
mkdir -p "$IGNORED_INPUTS/artifact-repository/.bean-evidence"
cp "$ARTIFACT_REPOSITORY/.bean-evidence/sha256sums.tsv" \
  "$IGNORED_INPUTS/artifact-repository/.bean-evidence/sha256sums.tsv"
cp "$ARTIFACT_TUPLE" "$IGNORED_INPUTS/artifact-tuple.properties"
expect_failure "inside-generator-root artifact repository" \
  "artifact repository must be outside the generator script root" \
  "$GENERATOR" --repository "$SOURCE_CLONE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$IGNORED_INPUTS/artifact-repository" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$TMP/inside-root-artifact-repository" --gradle "$FAKE_GRADLE"
expect_failure "inside-generator-root artifact tuple" \
  "artifact tuple must be outside the generator script root" \
  "$GENERATOR" --repository "$SOURCE_CLONE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$IGNORED_INPUTS/artifact-tuple.properties" \
    --output "$TMP/inside-root-artifact-tuple" --gradle "$FAKE_GRADLE"

late_output="$TMP/late-generator-output"
FIXTURE_LATE_OUTPUT="$late_output" expect_failure \
  "late candidate output claim" \
  "output target was claimed during candidate publication" \
  run_generator zw3rk "$late_output"
[[ -d "$late_output" \
  && -z $(find "$late_output" -mindepth 1 -print -quit) ]] \
  || fail "late candidate output claimant was modified or nested into"

expect_failure "wrong source SHA" "generator script root HEAD does not equal CUT_SHA" \
  "$GENERATOR" --repository "$SOURCE" \
    --cut-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    --version 0.1.0-cut.aaaaaaaaaaaa --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" --output "$TMP/wrong-sha" \
    --gradle "$FAKE_GRADLE"

mkdir "$TMP/preexisting-output"
expect_failure "pre-existing output" "output target must be absent" \
  run_generator zw3rk "$TMP/preexisting-output"
ln -s "$TMP/missing-output" "$TMP/symlink-output"
expect_failure "symlink output" "output target must be absent" \
  run_generator zw3rk "$TMP/symlink-output"
expect_failure "inside-source output" "output target must be outside the source repository" \
  run_generator zw3rk "$SOURCE/inside-source"
expect_failure "inside-artifact output" \
  "output target must be outside the artifact repository" \
  run_generator zw3rk "$ARTIFACT_REPOSITORY/inside-artifact"

printf 'dirty\n' >"$SOURCE_CLONE/untracked"
expect_failure "dirty source" "repository must be clean at CUT_SHA" \
  "$GENERATOR" --repository "$SOURCE_CLONE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$ARTIFACT_TUPLE" \
    --output "$TMP/dirty-source" --gradle "$FAKE_GRADLE"
rm "$SOURCE_CLONE/untracked"

FIXTURE_GRADLE_VERSION=9.4.0 expect_failure \
  "wrong Gradle version" "Gradle 9.4.1 is required" \
  run_generator zw3rk "$TMP/wrong-gradle"

FIXTURE_OMIT_LOCK=1 expect_failure \
  "missing generated lock" "generated lock inventory is incomplete" \
  run_generator kalxas "$TMP/missing-lock"

FIXTURE_OMIT_METADATA_COMPONENT=1 expect_failure \
  "missing metadata coordinate" \
  "candidate metadata is missing locked component org.example:reviewed-plugin:2.0" \
  run_generator bitgongjakso "$TMP/missing-metadata"

FIXTURE_MUTATE_SOURCE=1 expect_failure \
  "source mutation" "repository changed during candidate generation" \
  run_generator zw3rk "$TMP/source-mutation"
rm -f "$SOURCE/unexpected-mutation"

cp "$ARTIFACT_TUPLE" "$TMP/wrong-tuple.properties"
perl -pi -e 's/^cut_sha=.*/cut_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$TMP/wrong-tuple.properties"
expect_failure "wrong artifact tuple" "artifact tuple CUT_SHA mismatch" \
  "$GENERATOR" --repository "$SOURCE" --cut-sha "$CUT_SHA" \
    --version "$VERSION" --owner zw3rk \
    --artifact-repository "$ARTIFACT_REPOSITORY" \
    --artifact-tuple "$TMP/wrong-tuple.properties" \
    --output "$TMP/wrong-tuple" --gradle "$FAKE_GRADLE"

printf '%s\n' "PASS: owner cold-proof candidate generator"
