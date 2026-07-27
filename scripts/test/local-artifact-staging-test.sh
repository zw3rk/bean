#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
GENERATOR="$ROOT/scripts/generate-local-artifact-evidence.sh"
VERIFIER="$ROOT/scripts/verify-local-artifact-repository.sh"
WRAPPER="$ROOT/scripts/stage-local-artifact-repository.sh"
TABLE="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
SOURCE_SHA=$(git -C "$ROOT" rev-parse HEAD)
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
GROUP_PATH=com/zw3rk/bean
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-artifact-staging-test.XXXXXX")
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

write_pom() {
  local path=$1
  local artifact=$2
  local platform=$3
  {
    printf '<project><modelVersion>4.0.0</modelVersion>'
    printf '<groupId>com.zw3rk.bean</groupId>'
    printf '<artifactId>%s</artifactId><version>%s</version>' "$artifact" "$VERSION"
    if [[ "$platform" == 1 ]]; then
      printf '<dependencyManagement><dependencies>'
      while IFS=$'\t' read -r _ dependency dependency_kind _; do
        [[ "$dependency_kind" == "library" ]] || continue
        printf '<dependency><groupId>com.zw3rk.bean</groupId>'
        printf '<artifactId>%s</artifactId><version>%s</version>' "$dependency" "$VERSION"
        printf '<scope>runtime</scope></dependency>'
      done < <(tail -n +2 "$TABLE")
      printf '</dependencies></dependencyManagement>'
    fi
    printf '</project>\n'
  } >"$path"
}

write_module_metadata() {
  local path=$1
  local artifact=$2
  local platform=$3
  {
    printf '{"formatVersion":"1.1","component":'
    printf '{"group":"com.zw3rk.bean","module":"%s","version":"%s"}' \
      "$artifact" "$VERSION"
    if [[ "$platform" == 1 ]]; then
      printf ',"variants":[{"name":"apiElements","dependencyConstraints":['
      local comma=
      while IFS=$'\t' read -r _ dependency dependency_kind _; do
        [[ "$dependency_kind" == "library" ]] || continue
        printf '%s{"group":"com.zw3rk.bean","module":"%s","version":{"requires":"%s"}}' \
          "$comma" "$dependency" "$VERSION"
        comma=,
      done < <(tail -n +2 "$TABLE")
      printf ']}]'
    else
      printf ',"variants":[{"name":"apiElements","dependencies":[]}]'
    fi
    printf '}\n'
  } >"$path"
}

fresh_repository() {
  local name=$1
  local repository="$TMP/$name"
  mkdir -p "$repository/$GROUP_PATH"
  while IFS=$'\t' read -r _ artifact kind _; do
    local coordinate="$repository/$GROUP_PATH/$artifact/$VERSION"
    mkdir -p "$coordinate"
    write_pom "$coordinate/$artifact-$VERSION.pom" "$artifact" \
      "$([[ "$kind" == "platform" ]] && printf 1 || printf 0)"
    write_module_metadata "$coordinate/$artifact-$VERSION.module" "$artifact" \
      "$([[ "$kind" == "platform" ]] && printf 1 || printf 0)"
    if [[ "$kind" == "library" ]]; then
      printf 'jar:%s:%s\n' "$artifact" "$VERSION" >"$coordinate/$artifact-$VERSION.jar"
      printf 'sources:%s:%s\n' "$artifact" "$VERSION" \
        >"$coordinate/$artifact-$VERSION-sources.jar"
      printf 'javadoc:%s:%s\n' "$artifact" "$VERSION" \
        >"$coordinate/$artifact-$VERSION-javadoc.jar"
    fi
  done < <(tail -n +2 "$TABLE")
  printf '%s\n' "$repository"
}

[[ -x "$GENERATOR" ]] || fail "missing evidence generator: $GENERATOR"
[[ -x "$VERIFIER" ]] || fail "missing repository verifier: $VERIFIER"
[[ -x "$WRAPPER" ]] || fail "missing atomic staging wrapper: $WRAPPER"

positive=$(fresh_repository positive)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$positive"
positive_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$positive" 2>&1) \
  || fail "positive repository failed: $positive_output"
assert_contains "positive repository" "$positive_output" \
  "PASS: verified accepted local artifact repository"

tampered=$(fresh_repository tampered)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$tampered"
printf 'tamper\n' >>"$tampered/$GROUP_PATH/cbor/$VERSION/cbor-$VERSION.jar"
expect_failure "checksum tamper" "artifact checksum mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$tampered"

missing_sources=$(fresh_repository missing-sources)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$missing_sources"
rm "$missing_sources/$GROUP_PATH/cbor/$VERSION/cbor-$VERSION-sources.jar"
expect_failure "missing sources" "missing published file: cbor-$VERSION-sources.jar" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$missing_sources"

forbidden=$(fresh_repository forbidden)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$forbidden"
mkdir -p "$forbidden/$GROUP_PATH/node-app/$VERSION"
expect_failure "forbidden coordinate" "repository contains unallowlisted coordinate: node-app" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$forbidden"

forbidden_commons=$(fresh_repository forbidden-commons)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$forbidden_commons"
mkdir -p "$forbidden_commons/$GROUP_PATH/bean-commons/$VERSION"
expect_failure "owner source in zw3rk ledger" \
  "repository contains unallowlisted coordinate: bean-commons" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$forbidden_commons"

metadata=$(fresh_repository metadata)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$metadata"
printf '<metadata/>\n' >"$metadata/$GROUP_PATH/cbor/maven-metadata.xml"
expect_failure "nondeterministic Maven metadata" "maven-metadata files are forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$metadata"

metadata_checksum=$(fresh_repository metadata-checksum)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$metadata_checksum"
printf 'mutable-checksum\n' >"$metadata_checksum/$GROUP_PATH/cbor/maven-metadata.xml.sha256"
expect_failure "nondeterministic Maven metadata checksum" "maven-metadata files are forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$metadata_checksum"

snapshot=$(fresh_repository snapshot)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$snapshot"
printf 'mutable\n' >"$snapshot/$GROUP_PATH/cbor/cbor-SNAPSHOT.jar"
expect_failure "snapshot artifact" "mutable artifact path is forbidden" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$snapshot"

wrong_source=$(fresh_repository wrong-source)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$wrong_source"
sed -i.bak 's/^source_sha=.*/source_sha=0000000000000000000000000000000000000000/' \
  "$wrong_source/.bean-evidence/provenance.properties"
rm "$wrong_source/.bean-evidence/provenance.properties.bak"
expect_failure "wrong provenance" "provenance source SHA mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$wrong_source"

missing_family_status=$(fresh_repository missing-family-status)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$missing_family_status"
sed -i.bak '/^artifact_family_status=/d' \
  "$missing_family_status/.bean-evidence/provenance.properties"
rm "$missing_family_status/.bean-evidence/provenance.properties.bak"
expect_failure "missing accepted family status" \
  "provenance accepted artifact-family status missing" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$missing_family_status"

provisional_family_status=$(fresh_repository provisional-family-status)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$provisional_family_status"
sed -i.bak 's/^artifact_family_status=.*/artifact_family_status=provisional/' \
  "$provisional_family_status/.bean-evidence/provenance.properties"
rm "$provisional_family_status/.bean-evidence/provenance.properties.bak"
expect_failure "provisional artifact family provenance" \
  "provenance accepted artifact-family status missing" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$provisional_family_status"

bad_sbom=$(fresh_repository bad-sbom)
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --repository "$bad_sbom"
printf '\n' >>"$bad_sbom/.bean-evidence/sbom.cdx.json"
expect_failure "stale SBOM" "stale deterministic artifact evidence" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$bad_sbom"

existing_target="$TMP/existing-target"
mkdir "$existing_target"
expect_failure "non-overwrite" "output target already exists" \
  "$WRAPPER" --source-sha "$SOURCE_SHA" --output "$existing_target"

expect_failure "source-tree output" "output target must be outside the source repository" \
  "$WRAPPER" --source-sha "$SOURCE_SHA" --output "$ROOT/build/forbidden-final"

printf 'PASS: local artifact staging fixtures\n'
