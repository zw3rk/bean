#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GENERATOR="$ROOT/scripts/generate-local-node-distribution-evidence.sh"
VERIFIER="$ROOT/scripts/verify-local-node-distribution.sh"
EXTRACTOR="$ROOT/scripts/extract-local-node-distribution.sh"
STAGER="$ROOT/scripts/stage-local-node-distribution.sh"
MAKE_DIST="$ROOT/scripts/make-dist.sh"
CLOSURE_CHECKER="$ROOT/scripts/check-local-node-distribution-closure.sh"
SOURCE_SHA=$(git -C "$ROOT" rev-parse HEAD)
VERSION="0.1.0-cut.${SOURCE_SHA:0:12}"
OS=darwin
ARCH=aarch64
NAME="cardano-bean-node-$VERSION-$OS-$ARCH"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-local-node-distribution-test.XXXXXX")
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

write_fixture_jar() {
  local archive=$1
  local entry=$2
  local input
  input=$(mktemp -d "$TMP/jar-input.XXXXXX")
  mkdir -p "$input/${entry%/*}"
  printf 'fixture bytecode\n' >"$input/$entry"
  # Our own jars (not the third-party commons-io fixture) carry the repo LICENSE and NOTICE.
  if [[ "$archive" != */commons-* ]]; then
    mkdir -p "$input/META-INF"
    cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$input/META-INF/"
  fi
  jar --create --file "$archive" --no-manifest --date=1980-01-01T00:00:02Z \
    -C "$input" .
}

fresh_bundle() {
  local label=$1
  local bundle="$TMP/$label-bundle"
  mkdir -p "$bundle/bin" "$bundle/lib" "$bundle/lib-native"
  {
    printf '#!/usr/bin/env bash\n'
    printf 'set -euo pipefail\n'
    # The literal is source for the generated fixture launcher, not an expression in this test.
    # shellcheck disable=SC2016
    printf 'if [[ "${1-}" == "--help" ]]; then\n'
    printf '  printf "cardano-bean node distribution %s\\\\n"\n' "$VERSION"
    printf '  printf "local-n2c --socket PATH --magic N\\\\n"\n'
    printf '  exit 0\n'
    printf 'fi\n'
    printf 'printf "fixture launcher\\\\n"\n'
  } >"$bundle/bin/cardano-bean"
  chmod 0555 "$bundle/bin/cardano-bean"
  "$ROOT/scripts/test/write-natives-properties-fixture.sh" "$OS-$ARCH" "$bundle/lib-native/natives.properties"
  write_fixture_jar "$bundle/lib/node-app-$VERSION.jar" \
    com/zw3rk/bean/node/FullNodeMain.class
  # A third-party runtime dependency must be an exactly pinned artifact of
  # gradle/verification-metadata.xml, so the fixture uses a real pinned coordinate rather than an
  # invented name — the closure screen accounts for every JAR positively.
  write_fixture_jar "$bundle/lib/commons-io-2.16.1.jar" org/apache/commons/io/IOUtils.class
  printf 'libsodium-vrf\n' >"$bundle/lib-native/libsodium.dylib"
  printf 'blst\n' >"$bundle/lib-native/libblst.dylib"
  printf 'secp256k1\n' >"$bundle/lib-native/libsecp256k1.dylib"
  # A shipped shared library must stay loadable; the pinned Nix libraries are 0555 upstream.
  chmod 0555 "$bundle/lib-native/"*.dylib
  printf '# cardano-bean node distribution\n' >"$bundle/README.md"
  cp "$ROOT/LICENSE" "$ROOT/NOTICE" "$bundle/"
  cp "$ROOT/legal/THIRD-PARTY-NOTICES.md" "$bundle/"
  printf '%s\n' "$bundle"
}

generate_repository() {
  local label=$1
  local bundle=$2
  local repository="$TMP/$label-repository"
  mkdir "$repository"
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
    --bundle "$bundle" --repository "$repository" >/dev/null
  printf '%s\n' "$repository"
}

refresh_repository_checksums() {
  local repository=$1
  local archive=$2
  perl -MDigest::SHA - "$repository" "$archive" >"$repository/sha256sums.tsv" <<'PERL'
use strict;
use warnings;
use Digest::SHA;

my ($repository, $archive) = @ARGV;
print "path\tsha256\n";
for my $relative (sort ($archive, qw(contents.sha256.tsv provenance.properties sbom.cdx.json))) {
  open my $fh, "<:raw", "$repository/$relative"
    or die "cannot read $repository/$relative: $!\n";
  my $digest = Digest::SHA->new(256);
  $digest->addfile($fh);
  close $fh or die "cannot close $repository/$relative: $!\n";
  print "$relative\t" . $digest->hexdigest . "\n";
}
PERL
}

[[ -x "$GENERATOR" ]] || fail "missing node-distribution evidence generator: $GENERATOR"
[[ -x "$VERIFIER" ]] || fail "missing node-distribution verifier: $VERIFIER"
[[ -x "$EXTRACTOR" ]] || fail "missing node-distribution extractor: $EXTRACTOR"
[[ -x "$STAGER" ]] || fail "missing node-distribution atomic staging wrapper: $STAGER"
[[ -x "$MAKE_DIST" ]] || fail "missing node-distribution compatibility entrypoint: $MAKE_DIST"
[[ -x "$CLOSURE_CHECKER" ]] \
  || fail "missing node-distribution runtime closure checker: $CLOSURE_CHECKER"
grep -Fq 'stage-local-node-distribution.sh' "$MAKE_DIST" \
  || fail "make-dist does not delegate to atomic staging"
if grep -Eq 'git describe|rm -rf|(^|[^A-Za-z])dist/' "$MAKE_DIST"; then
  fail "make-dist retains mutable or source-tree distribution behavior"
fi

positive_bundle=$(fresh_bundle positive)
closure_output=$("$CLOSURE_CHECKER" --bundle "$positive_bundle")
assert_contains "positive runtime closure" "$closure_output" \
  "retained node runtime closure contains only the accepted node artifact family"
assert_contains "positive closure allowlist coverage" "$closure_output" \
  "allowed module names"
assert_contains "positive closure pinned-dependency coverage" "$closure_output" \
  "pinned dependency artifacts, and the shaded fork/observability utilities"
positive=$(generate_repository positive "$positive_bundle")
positive_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$positive" 2>&1) \
  || fail "positive distribution failed: $positive_output"
assert_contains "positive distribution" "$positive_output" \
  "PASS: verified pinned local node distribution"


# A release version (`--version`, the tag without its `v`) names the archive and the provenance
# version; verifier and extractor need the same --version, and a mismatch or a malformed version
# fails closed.
RELEASE_VERSION=0.1.0-alpha.1
release_repository="$TMP/release-version-repository"
mkdir "$release_repository"
# The bundle's own jar is named after the release version, as installDist -PbeanVersion does.
release_bundle=$(fresh_bundle release-version)
rm "$release_bundle/lib/node-app-$VERSION.jar"
write_fixture_jar "$release_bundle/lib/node-app-$RELEASE_VERSION.jar" \
  com/zw3rk/bean/node/FullNodeMain.class
"$GENERATOR" --write --version "$RELEASE_VERSION" --source-sha "$SOURCE_SHA" --os "$OS" \
  --arch "$ARCH" --bundle "$release_bundle" --repository "$release_repository" >/dev/null
[[ -f "$release_repository/cardano-bean-node-$RELEASE_VERSION-$OS-$ARCH.tar.gz" ]] \
  || fail "--version did not name the archive"
grep -Fxq "version=$RELEASE_VERSION" "$release_repository/provenance.properties" \
  || fail "--version did not reach provenance"
release_output=$("$VERIFIER" --version "$RELEASE_VERSION" --source-sha "$SOURCE_SHA" \
  "$release_repository" 2>&1) || fail "release-version distribution failed: $release_output"
assert_contains "release-version distribution" "$release_output" "$RELEASE_VERSION"
expect_failure "release repository without --version" "provenance version mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$release_repository"
expect_failure "malformed --version" "--version must match" \
  "$VERIFIER" --version "v0.1.0" --source-sha "$SOURCE_SHA" "$release_repository"
"$EXTRACTOR" --version "$RELEASE_VERSION" --source-sha "$SOURCE_SHA" \
  --repository "$release_repository" --output "$TMP/release-version-extracted" >/dev/null \
  || fail "release-version extraction failed"

# The Windows package is a deterministic .zip with a .cmd + .ps1 launcher and .dll natives; the
# verifier and extractor apply the same path and member-type rules as for the tarballs.
windows_bundle=$(fresh_bundle windows)
rm -f "$windows_bundle/bin/cardano-bean" "$windows_bundle/lib-native/"*.dylib
printf '@echo off\r\n' >"$windows_bundle/bin/cardano-bean.cmd"
printf 'Write-Output "cardano-bean node distribution %s"\n' "$VERSION" >"$windows_bundle/bin/cardano-bean.ps1"
for native in libsodium libblst libsecp256k1; do
  printf '%s\n' "$native" >"$windows_bundle/lib-native/$native.dll"
done
chmod 0555 "$windows_bundle/lib-native/"*.dll
"$ROOT/scripts/test/write-natives-properties-fixture.sh" windows-x86_64 \
  "$windows_bundle/lib-native/natives.properties"
windows_repository="$TMP/windows-repository"
mkdir "$windows_repository"
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --os windows --arch x86_64 \
  --bundle "$windows_bundle" --repository "$windows_repository" >/dev/null
WINDOWS_NAME="cardano-bean-node-$VERSION-windows-x86_64"
[[ -f "$windows_repository/$WINDOWS_NAME.zip" ]] || fail "the Windows package is not $WINDOWS_NAME.zip"
grep -Fxq 'launcher=bin/cardano-bean.ps1' "$windows_repository/provenance.properties" \
  || fail "Windows provenance does not name the PowerShell launcher"
windows_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$windows_repository" 2>&1) \
  || fail "Windows distribution failed verification: $windows_output"
assert_contains "Windows distribution" "$windows_output" "windows/x86_64"
second_windows_bundle=$(fresh_bundle windows-second)
rm -rf "$second_windows_bundle"
cp -R "$windows_bundle" "$second_windows_bundle"
second_windows_repository="$TMP/windows-second-repository"
mkdir "$second_windows_repository"
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --os windows --arch x86_64 \
  --bundle "$second_windows_bundle" --repository "$second_windows_repository" >/dev/null
cmp -s "$windows_repository/$WINDOWS_NAME.zip" "$second_windows_repository/$WINDOWS_NAME.zip" \
  || fail "repeated Windows zips are not byte-identical"
"$EXTRACTOR" --source-sha "$SOURCE_SHA" --repository "$windows_repository" \
  --output "$TMP/windows-extracted" >/dev/null || fail "Windows extraction failed"
[[ -f "$TMP/windows-extracted/lib-native/libsodium.dll" ]] || fail "Windows extraction lost a DLL"
python3 - "$windows_repository/$WINDOWS_NAME.zip" "$WINDOWS_NAME" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a") as z:
    z.writestr(sys.argv[2] + "/../escape", b"x")
PY
refresh_repository_checksums "$windows_repository" "$WINDOWS_NAME.zip"
expect_failure "Windows zip traversal member" "unsafe path" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$windows_repository"

[[ -f "$positive/$NAME.tar.gz" ]] || fail "missing exact immutable archive name"
[[ -f "$positive/provenance.properties" ]] || fail "missing provenance"
[[ -f "$positive/sbom.cdx.json" ]] || fail "missing CycloneDX SBOM"
[[ -f "$positive/contents.sha256.tsv" ]] || fail "missing payload checksum ledger"
[[ -f "$positive/sha256sums.tsv" ]] || fail "missing repository checksum ledger"
grep -Fxq "source_sha=$SOURCE_SHA" "$positive/provenance.properties" \
  || fail "provenance does not pin the full source SHA"
grep -Fxq "version=$VERSION" "$positive/provenance.properties" \
  || fail "provenance does not pin the immutable version"
grep -Fxq 'tar_tool=GNU tar 1.35' "$positive/provenance.properties" \
  || fail "provenance does not pin GNU tar"
grep -Fxq 'gzip_tool=gzip 1.14' "$positive/provenance.properties" \
  || fail "provenance does not pin gzip"
grep -Fxq 'java_runtime=SYSTEM_JAVA_25_OR_NEWER_NOT_BUNDLED' "$positive/provenance.properties" \
  || fail "provenance does not state the system-Java requirement"
grep -Fxq "native_libsodium_source_sha256=$(awk -F'\t' '$1 == "libsodium" { print $4 }' \
  "$ROOT/config/natives/native-sources.tsv")" "$positive/provenance.properties" \
  || fail "provenance does not pin the libsodium source archive"
grep -Fxq 'platform_matrix=OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64_WINDOWS_X86_64' \
  "$positive/provenance.properties" || fail "D08-open platform marker missing"
grep -Fxq \
  'runtime_closure=ZW3RK_NODE_ARTIFACT_FAMILY_ONLY_SCREENED_AGAINST_POSITIVE_ALLOWLIST' \
  "$positive/provenance.properties" || fail "node-family runtime-closure marker missing"
grep -Eq '^runtime_closure_allowlist_sha256=[0-9a-f]{64}$' \
  "$positive/provenance.properties" || fail "runtime-closure allowlist digest missing"
grep -Eq '^runtime_closure_pinned_ledger_sha256=[0-9a-f]{64}$' \
  "$positive/provenance.properties" || fail "runtime-closure pinned-dependency digest missing"
jq -e '
  .bomFormat == "CycloneDX"
  and .specVersion == "1.5"
  and ([.components[].name] | index("node-app-'"$VERSION"'.jar") != null)
  and ([.components[].name] | index("libsodium.dylib") != null)
  and ([.components[].name] | index("libblst.dylib") != null)
  and ([.components[].name] | index("libsecp256k1.dylib") != null)
  and ([.components[].name] | index("jdk") == null)
  and ([.components[] | select(.name == "libsodium.dylib")][0].externalReferences[0].url
       | startswith("https://github.com/input-output-hk/libsodium/archive/"))
' "$positive/sbom.cdx.json" >/dev/null || fail "SBOM omits an exact runtime component"

second_bundle=$(fresh_bundle second)
second=$(generate_repository second "$second_bundle")
cmp -s "$positive/$NAME.tar.gz" "$second/$NAME.tar.gz" \
  || fail "repeated host-stable archives are not byte-identical"
cmp -s "$positive/provenance.properties" "$second/provenance.properties" \
  || fail "repeated provenance is not byte-identical"
cmp -s "$positive/sbom.cdx.json" "$second/sbom.cdx.json" \
  || fail "repeated SBOM is not byte-identical"
cmp -s "$positive/contents.sha256.tsv" "$second/contents.sha256.tsv" \
  || fail "repeated payload ledgers are not byte-identical"
cmp -s "$positive/sha256sums.tsv" "$second/sha256sums.tsv" \
  || fail "repeated repository ledgers are not byte-identical"

extracted="$TMP/extracted"
"$EXTRACTOR" --source-sha "$SOURCE_SHA" --repository "$positive" \
  --output "$extracted" >/dev/null
[[ -x "$extracted/bin/cardano-bean" ]] || fail "extractor did not install the launcher"
help_output=$("$extracted/bin/cardano-bean" --help)
assert_contains "distribution help version" "$help_output" "$VERSION"
assert_contains "distribution help local mode" "$help_output" "local-n2c"
expect_failure "extract non-overwrite" "output target already exists" \
  "$EXTRACTOR" --source-sha "$SOURCE_SHA" --repository "$positive" \
  --output "$extracted"

tampered_bundle=$(fresh_bundle tampered)
tampered=$(generate_repository tampered "$tampered_bundle")
printf 'tamper\n' >>"$tampered/$NAME.tar.gz"
expect_failure "archive checksum tamper" "distribution checksum mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$tampered"

stale_provenance_bundle=$(fresh_bundle stale-provenance)
stale_provenance=$(generate_repository stale-provenance "$stale_provenance_bundle")
printf 'tamper\n' >>"$stale_provenance/provenance.properties"
expect_failure "stale provenance" "distribution checksum mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$stale_provenance"

stale_contents_bundle=$(fresh_bundle stale-contents)
stale_contents=$(generate_repository stale-contents "$stale_contents_bundle")
printf 'bin/cardano-bean\t0000\n' >>"$stale_contents/contents.sha256.tsv"
expect_failure "stale contents ledger" "distribution checksum mismatch" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$stale_contents"

wrong_sha=0000000000000000000000000000000000000000
expect_failure "wrong source SHA" "source SHA does not equal verifier checkout HEAD" \
  "$VERIFIER" --source-sha "$wrong_sha" "$positive"
expect_failure "short source SHA" "must be one exact lowercase 40-hex commit" \
  "$VERIFIER" --source-sha deadbeef "$positive"

traversal_bundle=$(fresh_bundle traversal)
traversal=$(generate_repository traversal "$traversal_bundle")
mkdir "$TMP/traversal-member"
printf 'escape\n' >"$TMP/traversal-member/file"
tar -C "$TMP" --transform='s|traversal-member|../escape|' -czf \
  "$traversal/$NAME.tar.gz" traversal-member 2>/dev/null
refresh_repository_checksums "$traversal" "$NAME.tar.gz"
expect_failure "traversal archive member" "unsafe path" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$traversal"

absolute_bundle=$(fresh_bundle absolute)
absolute=$(generate_repository absolute "$absolute_bundle")
mkdir "$TMP/absolute-member"
printf 'escape\n' >"$TMP/absolute-member/file"
tar -C "$TMP" --transform='s|absolute-member|/absolute-escape|' -czf \
  "$absolute/$NAME.tar.gz" absolute-member 2>/dev/null
refresh_repository_checksums "$absolute" "$NAME.tar.gz"
expect_failure "absolute archive member" "unsafe path" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$absolute"

symlink_bundle=$(fresh_bundle symlink)
symlink=$(generate_repository symlink "$symlink_bundle")
mkdir -p "$TMP/symlink-member/$NAME"
ln -s ../../outside "$TMP/symlink-member/$NAME/escape"
tar -C "$TMP/symlink-member" -czf "$symlink/$NAME.tar.gz" "$NAME"
refresh_repository_checksums "$symlink" "$NAME.tar.gz"
expect_failure "symlink archive member" "forbidden archive member type" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$symlink"

hardlink_bundle=$(fresh_bundle hardlink)
hardlink=$(generate_repository hardlink "$hardlink_bundle")
mkdir -p "$TMP/hardlink-member/$NAME"
printf 'first\n' >"$TMP/hardlink-member/$NAME/first"
ln "$TMP/hardlink-member/$NAME/first" "$TMP/hardlink-member/$NAME/second"
tar -C "$TMP/hardlink-member" -czf "$hardlink/$NAME.tar.gz" "$NAME"
refresh_repository_checksums "$hardlink" "$NAME.tar.gz"
expect_failure "hardlink archive member" "forbidden archive member type" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$hardlink"

for native in libsodium.dylib libblst.dylib libsecp256k1.dylib; do
  missing_bundle=$(fresh_bundle "missing-$native")
  rm "$missing_bundle/lib-native/$native"
  missing_repository="$TMP/missing-$native-repository"
  mkdir "$missing_repository"
  expect_failure "missing $native" "missing required native library: $native" \
    "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
    --bundle "$missing_bundle" --repository "$missing_repository"
done

# A shipped native library must stay loadable. `install -m 0444` strips the execute bit the pinned
# Nix libraries carry (0555), producing a bundle whose libraries no longer look like the shared
# objects they are — the mode is recorded in the contents ledger, so it is part of the evidence.
nonexecutable_bundle=$(fresh_bundle nonexecutable-native)
chmod 0444 "$nonexecutable_bundle/lib-native/libsodium.dylib"
nonexecutable_repository="$TMP/nonexecutable-native-repository"
mkdir "$nonexecutable_repository"
expect_failure "non-executable native library" "not executable: libsodium.dylib" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$nonexecutable_bundle" --repository "$nonexecutable_repository"

# The archive forbids symlinks, so the versioned SONAME name a consumer may resolve by is shipped
# as its own regular file. It must be byte-identical to the library it aliases.
alias_bundle=$(fresh_bundle native-alias)
cp "$alias_bundle/lib-native/libsodium.dylib" "$alias_bundle/lib-native/libsodium.23.dylib"
chmod 0555 "$alias_bundle/lib-native/libsodium.23.dylib"
alias_repository=$(generate_repository native-alias "$alias_bundle")
alias_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$alias_repository" 2>&1) \
  || fail "a byte-identical versioned native alias was rejected: $alias_output"
grep -Fq 'lib-native/libsodium.23.dylib' "$alias_repository/contents.sha256.tsv" \
  || fail "the shipped native alias is absent from the contents ledger"

divergent_alias_bundle=$(fresh_bundle divergent-native-alias)
printf 'a different library\n' >"$divergent_alias_bundle/lib-native/libsodium.23.dylib"
chmod 0555 "$divergent_alias_bundle/lib-native/libsodium.23.dylib"
divergent_alias_repository="$TMP/divergent-native-alias-repository"
mkdir "$divergent_alias_repository"
expect_failure "divergent native alias" "does not match libsodium.dylib" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$divergent_alias_bundle" --repository "$divergent_alias_repository"

stray_native_bundle=$(fresh_bundle stray-native)
printf 'not a pinned runtime library\n' >"$stray_native_bundle/lib-native/libextra.dylib"
chmod 0555 "$stray_native_bundle/lib-native/libextra.dylib"
stray_native_repository="$TMP/stray-native-repository"
mkdir "$stray_native_repository"
expect_failure "unallowlisted native library" "unallowlisted native library: libextra.dylib" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$stray_native_bundle" --repository "$stray_native_repository"

# The distribution runs on the host's Java 25+: a bundled runtime image is refused.
bundled_jdk_bundle=$(fresh_bundle bundled-jdk)
mkdir -p "$bundled_jdk_bundle/jdk/bin"
printf '#!/nix/store/fake-bash/bin/bash\n' >"$bundled_jdk_bundle/jdk/bin/java"
bundled_jdk_repository="$TMP/bundled-jdk-repository"
mkdir "$bundled_jdk_repository"
expect_failure "bundled JDK" "must not bundle a JDK" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$bundled_jdk_bundle" --repository "$bundled_jdk_repository"

# The natives' build record must belong to this platform.
wrong_platform_bundle=$(fresh_bundle wrong-native-platform)
"$ROOT/scripts/test/write-natives-properties-fixture.sh" linux-x86_64 \
  "$wrong_platform_bundle/lib-native/natives.properties"
wrong_platform_repository="$TMP/wrong-native-platform-repository"
mkdir "$wrong_platform_repository"
expect_failure "natives for another platform" "is for linux-x86_64, not darwin-aarch64" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$wrong_platform_bundle" --repository "$wrong_platform_repository"

missing_jar_bundle=$(fresh_bundle missing-jar)
rm "$missing_jar_bundle/lib/node-app-$VERSION.jar"
missing_jar_repository="$TMP/missing-jar-repository"
mkdir "$missing_jar_repository"
expect_failure "missing node application" "missing node-app runtime jar" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
    --bundle "$missing_jar_bundle" --repository "$missing_jar_repository"

# The screen is a positive allowlist, so these names are deliberately NOT drawn from any list of
# rejected projects: config/architecture/zw3rk-node-runtime-allowed-modules.tsv enumerates only what
# MAY ship, and everything else fails on one of the two ways a JAR can be unaccounted for.
#
# 1. A module JAR that carries this project's namespace under a name the allowlist does not hold. A
#    name-based denylist could only ever have caught the names somebody enumerated; this fails for a
#    module name that has never existed anywhere in this repository.
out_of_family_bundle=$(fresh_bundle forbidden-out-of-family)
write_fixture_jar "$out_of_family_bundle/lib/never-enumerated-module-1.0.jar" \
  com/zw3rk/bean/example/NeverEnumerated.class
expect_failure "out-of-family module closure" \
  "out-of-family node module JAR: never-enumerated-module-1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$out_of_family_bundle"

# 2. A dependency JAR that carries no first-party namespace and that the pinned third-party ledger in
#    gradle/verification-metadata.xml does not account for. The old denylist let every such JAR
#    through unless its name happened to be enumerated.
unaccounted_bundle=$(fresh_bundle forbidden-unaccounted)
write_fixture_jar "$unaccounted_bundle/lib/unpinned-dependency-1.0.jar" \
  org/example/Unpinned.class
expect_failure "unaccounted dependency closure" \
  "unaccounted runtime JAR: unpinned-dependency-1.0.jar" \
  "$CLOSURE_CHECKER" --bundle "$unaccounted_bundle"

# 3. An impostor that borrows an allowed module name but does not carry the namespace that name
#    promises. A denylist of out-of-family names could not express this case at all.
impostor_bundle=$(fresh_bundle forbidden-impostor)
write_fixture_jar "$impostor_bundle/lib/storage-9.9.9.jar" org/example/Impostor.class
expect_failure "allowlisted-name impostor closure" \
  "allowlisted module JAR carries no com.zw3rk.bean namespace: storage-9.9.9.jar" \
  "$CLOSURE_CHECKER" --bundle "$impostor_bundle"

forkoracle_bundle=$(fresh_bundle forbidden-forkoracle)
write_fixture_jar "$forkoracle_bundle/lib/fork-utility.jar" \
  com/zw3rk/bean/node/forkoracle/ChainDag.class
expect_failure "forkoracle package closure" "forbidden fork utility package" \
  "$CLOSURE_CHECKER" --bundle "$forkoracle_bundle"

network_fork_bundle=$(fresh_bundle forbidden-network-fork)
write_fixture_jar "$network_fork_bundle/lib/network-fork.jar" \
  com/zw3rk/bean/node/relay/NetworkForkMain.class
expect_failure "NetworkForkMain closure" "forbidden NetworkForkMain class" \
  "$CLOSURE_CHECKER" --bundle "$network_fork_bundle"

provider_bundle=$(fresh_bundle forbidden-provider)
write_fixture_jar "$provider_bundle/lib/optional-provider.jar" \
  META-INF/services/com.zw3rk.bean.observability.tip.TipEventSinkProviderV1
expect_failure "optional provider closure" "forbidden optional observability provider" \
  "$CLOSURE_CHECKER" --bundle "$provider_bundle"

mutable_bundle=$(fresh_bundle mutable)
printf 'mutable\n' >"$mutable_bundle/lib/dependency-SNAPSHOT.jar"
mutable_repository="$TMP/mutable-repository"
mkdir "$mutable_repository"
expect_failure "mutable payload" "mutable distribution path is forbidden" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$mutable_bundle" --repository "$mutable_repository"

existing_target="$TMP/existing-stage-target"
mkdir "$existing_target"
expect_failure "stage non-overwrite" "output target already exists" \
  "$STAGER" --source-sha "$SOURCE_SHA" --output "$existing_target"
expect_failure "stage source-tree output" "output target must be outside the source repository" \
  "$STAGER" --source-sha "$SOURCE_SHA" --output "$ROOT/build/forbidden-node-distribution"

# A -standalone sibling is the portable bundle plus its own README and a jlink runtime/: both
# archives land in the repository ledger, and the verifier accepts the pair.
standalone_bundle=$(fresh_bundle standalone-portable)
standalone_sibling="$TMP/standalone-sibling"
cp -R "$standalone_bundle" "$standalone_sibling"
mkdir -p "$standalone_sibling/runtime/bin" "$standalone_sibling/runtime/lib"
printf '#!/usr/bin/env bash\nexit 0\n' >"$standalone_sibling/runtime/bin/java"
chmod 0555 "$standalone_sibling/runtime/bin/java"
printf 'fake runtime image\n' >"$standalone_sibling/runtime/lib/modules"
printf '# cardano-bean node distribution, standalone edition\n' >"$standalone_sibling/README.md"
standalone_repository="$TMP/standalone-repository"
mkdir "$standalone_repository"
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$standalone_bundle" --repository "$standalone_repository" \
  --standalone-bundle "$standalone_sibling" --standalone-modules 'java.base,java.logging' >/dev/null
STANDALONE_NAME="cardano-bean-node-$VERSION-$OS-$ARCH-standalone"
[[ -f "$standalone_repository/$STANDALONE_NAME.tar.gz" ]] \
  || fail "the standalone sibling archive is missing"
[[ -f "$standalone_repository/standalone-contents.sha256.tsv" ]] \
  || fail "the standalone payload checksum ledger is missing"
grep -Fxq "standalone_archive=$STANDALONE_NAME.tar.gz" "$standalone_repository/provenance.properties" \
  || fail "provenance does not name the standalone archive"
grep -Fxq 'standalone_java_runtime=BUNDLED_JLINK_JAVA_25_RUNTIME_IMAGE' \
  "$standalone_repository/provenance.properties" \
  || fail "provenance does not name the bundled runtime"
grep -Fxq 'standalone_java_modules=java.base,java.logging' \
  "$standalone_repository/provenance.properties" \
  || fail "provenance does not record the standalone module list"
[[ $(grep -c '' "$standalone_repository/sha256sums.tsv") -eq 7 ]] \
  || fail "the repository ledger does not record both archives"
standalone_output=$("$VERIFIER" --source-sha "$SOURCE_SHA" "$standalone_repository" 2>&1) \
  || fail "standalone distribution failed verification: $standalone_output"
assert_contains "standalone distribution" "$standalone_output" \
  "PASS: verified pinned local node distribution"
second_standalone_repository="$TMP/standalone-second-repository"
mkdir "$second_standalone_repository"
"$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$standalone_bundle" --repository "$second_standalone_repository" \
  --standalone-bundle "$standalone_sibling" --standalone-modules 'java.base,java.logging' >/dev/null
cmp -s "$standalone_repository/$STANDALONE_NAME.tar.gz" \
  "$second_standalone_repository/$STANDALONE_NAME.tar.gz" \
  || fail "repeated standalone archives are not byte-identical"

missing_modules_repository="$TMP/standalone-missing-modules-repository"
mkdir "$missing_modules_repository"
expect_failure "standalone without modules" "--standalone-modules is required" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$standalone_bundle" --repository "$missing_modules_repository" \
  --standalone-bundle "$standalone_sibling"

jdk_standalone_sibling="$TMP/jdk-standalone-sibling"
cp -R "$standalone_sibling" "$jdk_standalone_sibling"
mkdir "$jdk_standalone_sibling/jdk"
jdk_standalone_repository="$TMP/jdk-standalone-repository"
mkdir "$jdk_standalone_repository"
expect_failure "standalone with JDK" "must not bundle a JDK" \
  "$GENERATOR" --write --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
  --bundle "$standalone_bundle" --repository "$jdk_standalone_repository" \
  --standalone-bundle "$jdk_standalone_sibling" --standalone-modules 'java.base'

missing_standalone_archive="$TMP/missing-standalone-archive"
cp -R "$standalone_repository" "$missing_standalone_archive"
rm "$missing_standalone_archive/$STANDALONE_NAME.tar.gz"
expect_failure "missing standalone archive" "missing standalone node distribution archive" \
  "$VERIFIER" --source-sha "$SOURCE_SHA" "$missing_standalone_archive"

printf 'PASS: pinned local node distribution fixtures\n'
