#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
VERIFIER="$ROOT/scripts/architecture/verify-owner-cold-proof-bundle.sh"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-owner-proof-bundle-test.XXXXXX")
trap 'chmod -R u+w "$TMP" 2>/dev/null || true; rm -rf "$TMP"' EXIT

CUT_SHA=0123456789abcdef0123456789abcdef01234567
VERSION=0.1.0-cut.0123456789ab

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
  local project
  rm -rf "$bundle"
  mkdir -p "$bundle/buildSrc" "$bundle/gradle"
  while IFS= read -r project; do
    mkdir -p "$bundle/$project"
    printf 'empty=compileClasspath\n' >"$bundle/$project/gradle.lockfile"
  done < <(owner_projects "$owner")
  printf 'empty=classpath\n' >"$bundle/buildSrc/gradle.lockfile"
  cp "$ROOT/config/architecture/$owner-root-template/gradle/verification-metadata.xml" \
    "$bundle/gradle/verification-metadata.xml"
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

bundle=$(make_bundle zw3rk wrong-owner)
chmod u+w "$bundle/manifest.tsv"
perl -pi -e 's/^owner=zw3rk$/owner=kalxas/' "$bundle/manifest.tsv"
chmod a-w "$bundle/manifest.tsv"
expect_failure "wrong owner" "bundle owner mismatch" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wrong-cut)
chmod u+w "$bundle/manifest.tsv"
perl -pi -e 's/^cut_sha=.*/cut_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/' \
  "$bundle/manifest.tsv"
chmod a-w "$bundle/manifest.tsv"
expect_failure "wrong CUT SHA" "bundle CUT_SHA mismatch" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wrong-version)
chmod u+w "$bundle/manifest.tsv"
perl -pi -e 's/^version=.*/version=0.1.0-cut.aaaaaaaaaaaa/' "$bundle/manifest.tsv"
chmod a-w "$bundle/manifest.tsv"
expect_failure "wrong version" "bundle version mismatch" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk false-metadata)
chmod u+w "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -pi -e \
  's#<verify-metadata>true</verify-metadata>#<verify-metadata>false</verify-metadata>#' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "false metadata verification" \
  "bundle verification metadata differs from reviewed owner policy" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk wildcard-trust)
chmod u+w "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -pi -e 's#group="com\\.zw3rk\\.bean"#groupRegex=".*"#' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "wildcard trust" \
  "bundle verification metadata differs from reviewed owner policy" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

bundle=$(make_bundle zw3rk extra-trust)
chmod u+w "$bundle/gradle/verification-metadata.xml" "$bundle/manifest.tsv"
perl -0pi -e \
  's#</trusted-artifacts>#<trust group="org.example"/>\\n      </trusted-artifacts>#' \
  "$bundle/gradle/verification-metadata.xml"
write_manifest zw3rk "$bundle"
freeze_bundle "$bundle"
expect_failure "additional trust" \
  "bundle verification metadata differs from reviewed owner policy" \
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

bundle=$(make_bundle zw3rk special-entry)
chmod u+w "$bundle"
mkfifo "$bundle/unexpected.fifo"
chmod a-w "$bundle"
expect_failure "special entry" "bundle contains a symlink or special entry" \
  "$VERIFIER" --repository "$ROOT" --bundle "$bundle" --owner zw3rk \
    --cut-sha "$CUT_SHA" --version "$VERSION"

printf 'PASS: owner cold-proof bundles\n'
