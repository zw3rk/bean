#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
VERIFIER="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-proof-bundle-test.XXXXXX")
trap 'find -P "$TMP" -type d -exec chmod u+rwx {} + 2>/dev/null || true; rm -rf "$TMP"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

REVIEW_REPOSITORY="$TMP/review-repository"
mkdir "$REVIEW_REPOSITORY"
git -C "$REVIEW_REPOSITORY" init -q
git -C "$REVIEW_REPOSITORY" config user.name "Owner proof review fixture"
git -C "$REVIEW_REPOSITORY" config user.email owner-proof@example.invalid
mkdir "$REVIEW_REPOSITORY/subdirectory"
printf 'reviewed owner proof policy fixture\n' >"$REVIEW_REPOSITORY/README.md"
printf 'tracked nested fixture\n' >"$REVIEW_REPOSITORY/subdirectory/README.md"
git -C "$REVIEW_REPOSITORY" add README.md subdirectory/README.md
git -C "$REVIEW_REPOSITORY" commit -qm "fixture: bind owner proof review"
CUT_SHA=$(git -C "$REVIEW_REPOSITORY" rev-parse HEAD)
VERSION="0.1.0-cut.${CUT_SHA:0:12}"
ROOT=$REVIEW_REPOSITORY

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

freeze_bundle() {
  local bundle=$1
  find "$bundle" -type f -exec chmod 0444 {} +
  find "$bundle" -type d -exec chmod 0555 {} +
}

write_manifest() {
  local owner=$1
  local bundle=$2
  local path
  {
    printf 'format=bean-owner-cold-proof-bundle-v1\n'
    printf 'owner=%s\n' "$owner"
    printf 'cut_sha=%s\n' "$CUT_SHA"
    printf 'version=%s\n' "$VERSION"
    printf 'path\tsha256\n'
    (
      cd "$bundle"
      find . -type f ! -name manifest.tsv -print \
        | sed 's#^\./##' \
        | LC_ALL=C sort \
        | while IFS= read -r path; do
            printf '%s\t%s\n' "$path" \
              "$(shasum -a 256 "$path" | awk '{print $1}')"
          done
    )
  } >"$bundle/manifest.tsv"
}

make_bundle() {
  local owner=$1
  local name=$2
  local bundle="$TMP/$name"
  local project first_project=
  rm -rf "$bundle"
  mkdir -p "$bundle/buildSrc" "$bundle/gradle"
  while IFS= read -r project; do
    mkdir -p "$bundle/$project"
    printf 'empty=compileClasspath\n' >"$bundle/$project/gradle.lockfile"
    [[ -n "$first_project" ]] || first_project=$project
  done < <(owner_projects "$owner")
  printf 'org.example:reviewed-library:1.0=compileClasspath\n' \
    >"$bundle/$first_project/gradle.lockfile"
  printf 'org.example:reviewed-plugin:2.0=classpath\n' \
    >"$bundle/buildSrc/gradle.lockfile"
  cat >"$bundle/gradle/verification-metadata.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification">
  <configuration>
    <verify-metadata>true</verify-metadata>
    <verify-signatures>false</verify-signatures>
    <trusted-artifacts>
      <!-- ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER -->
      <trust group="com.zw3rk.bean"
        reason="Exclusive local repository; exact version and every ledger-bound byte are verified during settings evaluation."/>
    </trusted-artifacts>
  </configuration>
  <components>
    <component group="org.example" name="reviewed-library" version="1.0">
      <artifact name="reviewed-library-1.0.jar">
        <sha256 value="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          origin="Reviewed owner cold proof fixture"/>
      </artifact>
    </component>
    <component group="org.example" name="reviewed-plugin" version="2.0">
      <artifact name="reviewed-plugin-2.0.jar">
        <sha256 value="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
          origin="Reviewed owner cold proof fixture"/>
      </artifact>
    </component>
  </components>
</verification-metadata>
XML
  write_manifest "$owner" "$bundle"
  freeze_bundle "$bundle"
  printf '%s\n' "$bundle"
}

for owner in zw3rk bitgongjakso kalxas; do
  bundle=$(make_bundle "$owner" "positive-$owner")
  output=$(
    "$VERIFIER" \
      --repository "$ROOT" \
      --bundle "$bundle" \
      --owner "$owner" \
      --cut-sha "$CUT_SHA" \
      --version "$VERSION"
  ) || fail "$owner positive bundle failed"
  [[ "$output" == "bundle_sha256="* ]] \
    || fail "$owner positive bundle did not emit its canonical manifest SHA"
done

bundle=$(make_bundle zw3rk positive-mixed-lock-state)
chmod u+w "$bundle/bean-platform/gradle.lockfile" "$bundle/manifest.tsv"
printf 'empty=testRuntimeClasspath\n' >>"$bundle/bean-platform/gradle.lockfile"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
if ! output=$(
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION" 2>&1
); then
  fail "valid mixed coordinate and empty lock state failed: $output"
fi
[[ "$output" == bundle_sha256=* ]] \
  || fail "mixed lock-state bundle did not emit its canonical manifest SHA"

bundle=$(make_bundle zw3rk positive-reviewed-metadata-closure)
chmod u+w \
  "$bundle/gradle" "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -0pi -e '
  s#</components>#    <component group="org.example.parent" name="reviewed-parent" version="3.0">
      <artifact name="reviewed-parent-3.0.pom">
        <sha256 value="cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
          origin="Reviewed candidate dependency metadata closure fixture"/>
      </artifact>
    </component>
  </components>#
' "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
if ! output=$(
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION" 2>&1
); then
  fail "valid reviewed metadata closure failed: $output"
fi
[[ "$output" == bundle_sha256=* ]] \
  || fail "reviewed metadata-closure bundle did not emit its canonical manifest SHA"

expect_failure "nested repository path" \
  "repository must be its true Git top-level" \
  "$VERIFIER" --repository "$REVIEW_REPOSITORY/subdirectory" \
    --bundle "$bundle" --owner kalxas --cut-sha "$CUT_SHA" --version "$VERSION"
printf 'dirty source fixture\n' >"$REVIEW_REPOSITORY/untracked"
expect_failure "dirty repository binding" "repository must be clean at CUT_SHA" \
  "$VERIFIER" --repository "$REVIEW_REPOSITORY" \
    --bundle "$bundle" --owner kalxas --cut-sha "$CUT_SHA" --version "$VERSION"
rm "$REVIEW_REPOSITORY/untracked"

bundle=$(make_bundle zw3rk wrong-owner)
chmod u+w "$bundle" "$bundle/manifest.tsv"
perl -pi -e 's/^owner=zw3rk$/owner=kalxas/' "$bundle/manifest.tsv"
freeze_bundle "$bundle"
expect_failure "wrong owner" "bundle owner mismatch" \
  "$VERIFIER" --repository "$REVIEW_REPOSITORY" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wrong-cut)
chmod u+w "$bundle" "$bundle/manifest.tsv"
perl -pi -e 's/^cut_sha=.*/cut_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bundle/manifest.tsv"
freeze_bundle "$bundle"
expect_failure "wrong CUT SHA" "bundle CUT_SHA mismatch" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wrong-version)
chmod u+w "$bundle" "$bundle/manifest.tsv"
perl -pi -e 's/^version=.*/version=0.1.0-cut.aaaaaaaaaaaa/' "$bundle/manifest.tsv"
freeze_bundle "$bundle"
expect_failure "wrong version" "bundle version mismatch" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk false-metadata)
chmod u+w "$bundle" "$bundle/gradle" \
  "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -pi -e \
  's#<verify-metadata>true</verify-metadata>#<verify-metadata>false</verify-metadata>#' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "false metadata verification" \
  "bundle verification metadata policy or lock completeness failure" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wildcard-trust)
chmod u+w "$bundle" "$bundle/gradle" \
  "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -pi -e 's#group="com\.zw3rk\.bean"#groupRegex=".*"#' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "wildcard trust" \
  "bundle verification metadata policy or lock completeness failure" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk extra-trust)
chmod u+w "$bundle" "$bundle/gradle" \
  "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -0pi -e \
  's#</trusted-artifacts>#<trust group="org.example"/>\\n      </trusted-artifacts>#' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "additional trust" \
  "bundle verification metadata policy or lock completeness failure" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk pending-marker)
chmod u+w "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
printf '%s\n' '<!-- THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF -->' \
  >>"$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "pending metadata marker" "pending marker is forbidden" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk missing-locked-component)
chmod u+w "$bundle" "$bundle/gradle" \
  "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -0pi -e \
  's#\s*<component group="org\.example" name="reviewed-plugin".*?</component>##s' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "missing locked metadata component" \
  "metadata is missing locked component org.example:reviewed-plugin:2.0" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk unreviewed-origin)
chmod u+w "$bundle" "$bundle/gradle" \
  "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -pi -e 's/origin="Reviewed /origin="Generated /' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "unreviewed checksum origin" \
  "SHA-256 must be exact and reviewed" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wrong-zw3rk-lock-version)
chmod u+w "$bundle/consensus/gradle.lockfile" "$bundle/manifest.tsv"
printf 'com.zw3rk.bean:cbor:0.1.0-cut.aaaaaaaaaaaa=compileClasspath\n' \
  >"$bundle/consensus/gradle.lockfile"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "wrong zw3rk lock version" \
  "zw3rk lock version differs from bundle version" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk dynamic-lock-version)
chmod u+w "$bundle/bean-platform/gradle.lockfile" "$bundle/manifest.tsv"
printf 'org.example:reviewed-library:1.+=compileClasspath\n' \
  >"$bundle/bean-platform/gradle.lockfile"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "dynamic lock version" \
  "mutable, placeholder, or dynamic version" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk malformed-empty-lock)
chmod u+w "$bundle/consensus/gradle.lockfile" "$bundle/manifest.tsv"
printf 'empty=\n' >"$bundle/consensus/gradle.lockfile"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "malformed empty lock row" "malformed empty lock row" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk control-lock)
chmod u+w "$bundle/consensus/gradle.lockfile" "$bundle/manifest.tsv"
printf 'empty=compileClasspath\r\n' >"$bundle/consensus/gradle.lockfile"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "control byte lockfile" \
  "contains a control byte, CR, or lacks a final newline" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wrong-sha)
chmod u+w "$bundle/cbor/gradle.lockfile"
printf 'tampered=compileClasspath\n' >"$bundle/cbor/gradle.lockfile"
chmod a-w "$bundle/cbor/gradle.lockfile"
expect_failure "wrong payload SHA" "bundle payload SHA-256 mismatch" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk symlink-entry)
chmod u+w "$bundle/cbor"
rm "$bundle/cbor/gradle.lockfile"
ln -s ../consensus/gradle.lockfile "$bundle/cbor/gradle.lockfile"
chmod a-w "$bundle/cbor"
expect_failure "symlink payload" "bundle contains a symlink or special entry" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk hardlink-entry)
chmod u+w "$bundle/cbor"
rm "$bundle/cbor/gradle.lockfile"
ln "$bundle/consensus/gradle.lockfile" "$bundle/cbor/gradle.lockfile"
chmod a-w "$bundle/cbor"
expect_failure "hardlink payload" "bundle contains a symlink or special entry" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk mutable-entry)
chmod 0644 "$bundle/cbor/gradle.lockfile"
expect_failure "mutable payload" "bundle entry must be immutable" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk missing-buildsrc)
chmod u+w "$bundle/buildSrc"
rm "$bundle/buildSrc/gradle.lockfile"
chmod a-w "$bundle/buildSrc"
expect_failure "missing buildSrc lock" "bundle file inventory differs" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle bitgongjakso missing-project)
chmod u+w "$bundle/bean-wallet"
rm "$bundle/bean-wallet/gradle.lockfile"
chmod a-w "$bundle/bean-wallet"
expect_failure "missing project lock" "bundle file inventory differs" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner bitgongjakso \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle kalxas extra-project)
chmod u+w "$bundle"
mkdir "$bundle/foreign-project"
printf 'empty=compileClasspath\n' >"$bundle/foreign-project/gradle.lockfile"
chmod 0444 "$bundle/foreign-project/gradle.lockfile"
chmod 0555 "$bundle/foreign-project" "$bundle"
expect_failure "extra project lock" "bundle file inventory differs" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner kalxas \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk unsafe-path)
chmod u+w "$bundle/manifest.tsv"
printf '../escape\t%s\n' \
  0000000000000000000000000000000000000000000000000000000000000000 \
  >>"$bundle/manifest.tsv"
chmod a-w "$bundle/manifest.tsv"
expect_failure "unsafe manifest path" "bundle manifest contains an unsafe path" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk control-path)
chmod u+w "$bundle"
printf 'unexpected\n' >"$bundle/"$'bad\nname'
chmod 0444 "$bundle/"$'bad\nname'
chmod a-w "$bundle"
expect_failure "control-byte filesystem path" \
  "bundle manifest contains an unsafe path" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk special-entry)
chmod u+w "$bundle"
mkfifo "$bundle/unexpected.fifo"
chmod a-w "$bundle"
expect_failure "special entry" "bundle contains a symlink or special entry" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

printf 'PASS: owner cold-proof bundles\n'
