#!/usr/bin/env bash
# Generate or check one deterministic CUT-04 node archive plus provenance, SBOM, and checksums
# (with --standalone-bundle, the -standalone sibling archive holding the bundled jlink runtime
# too, and both archives land in the sha256sums ledger).
set -euo pipefail

case "${BASH_SOURCE[0]}" in
  /dev/fd/*)
    ROOT=${BEAN_SPLIT_SOURCE_DATA_ROOT:?bound source-data root is required}
    CLOSURE_CHECKER=${BEAN_SPLIT_TOOL_CHECK_NODE_CLOSURE:?bound node closure checker is required}
    NOTICES_CHECKER=${BEAN_SPLIT_TOOL_CHECK_NODE_NOTICES:?bound node notices checker is required}
    ;;
  *)
    ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
    CLOSURE_CHECKER="$ROOT/scripts/check-local-node-distribution-closure.sh"
    NOTICES_CHECKER="$ROOT/scripts/check-local-node-distribution-notices.sh"
    ;;
esac
MODE=
SOURCE_SHA=
VERSION_OVERRIDE=
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
OS=
ARCH=
BUNDLE=
REPOSITORY=
STANDALONE_BUNDLE=
STANDALONE_MODULES=

usage() {
  printf '%s\n' \
    'usage: scripts/generate-local-node-distribution-evidence.sh <--write|--check>' \
    '       --source-sha COMMIT --os <darwin|linux|windows> --arch <aarch64|x86_64>' \
    '       --bundle DISTRIBUTION_ROOT --repository OUTPUT_DIRECTORY [--version X.Y.Z[-suffix]]' \
    '       [--standalone-bundle STANDALONE_ROOT --standalone-modules MOD1,MOD2,...]'
}

while (($#)); do
  case "$1" in
    --write|--check)
      [[ -z "$MODE" ]] || {
        printf '✗ choose exactly one of --write or --check\n' >&2
        exit 2
      }
      MODE=${1#--}
      ;;
    --version)
      shift
      VERSION_OVERRIDE=${1-}
      ;;
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --os)
      shift
      OS=${1-}
      ;;
    --arch)
      shift
      ARCH=${1-}
      ;;
    --bundle)
      shift
      BUNDLE=${1-}
      ;;
    --repository)
      shift
      REPOSITORY=${1-}
      ;;
    --standalone-bundle)
      shift
      STANDALONE_BUNDLE=${1-}
      ;;
    --standalone-modules)
      shift
      STANDALONE_MODULES=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

remove_tree() {
  local path=$1
  [[ -d "$path" ]] || return 0
  chmod -R u+w "$path" 2>/dev/null || true
  rm -rf "$path"
}

sha256_file() {
  perl -MDigest::SHA=sha256_hex -0777 -ne 'print sha256_hex($_)' "$1"
}

TAR_VERSION=$(tar --version 2>/dev/null | sed -n '1s/^tar (GNU tar) /GNU tar /p')
GZIP_VERSION=$(gzip --version 2>/dev/null | sed -n '1s/^gzip //p')
[[ -n "$TAR_VERSION" ]] || fail "GNU tar is required for deterministic archives"
[[ -n "$GZIP_VERSION" ]] || fail "gzip is required for deterministic archives"

[[ "$MODE" == "write" || "$MODE" == "check" ]] || fail "--write or --check is required"
[[ "$SOURCE_SHA" =~ ^[0-9a-f]{40}$ ]] \
  || fail "--source-sha must be one exact lowercase 40-hex commit"
[[ "$OS" == "darwin" || "$OS" == "linux" || "$OS" == "windows" ]] \
  || fail "--os must be darwin, linux or windows"
[[ "$OS" != "windows" || "$ARCH" == "x86_64" ]] || fail "windows is x86_64 only"
[[ "$ARCH" == "aarch64" || "$ARCH" == "x86_64" ]] \
  || fail "--arch must be aarch64 or x86_64"
[[ -n "$BUNDLE" && -d "$BUNDLE" ]] || fail "--bundle must name an existing directory"
[[ -n "$REPOSITORY" && -d "$REPOSITORY" ]] \
  || fail "--repository must name an existing directory"
BUNDLE=$(cd "$BUNDLE" && pwd -P)
REPOSITORY=$(cd "$REPOSITORY" && pwd -P)

VERSION=${VERSION_OVERRIDE:-"0.1.0-cut.${SOURCE_SHA:0:12}"}
[[ -z "$VERSION_OVERRIDE" || "$VERSION_OVERRIDE" =~ $VERSION_PATTERN ]] \
  || fail "--version must match $VERSION_PATTERN"
NAME="cardano-bean-node-$VERSION-$OS-$ARCH"
case "$OS" in
  darwin) EXT=dylib ARCHIVE="$NAME.tar.gz" ;;
  linux) EXT=so ARCHIVE="$NAME.tar.gz" ;;
  windows) EXT=dll ARCHIVE="$NAME.zip" ;;
esac
STANDALONE_NAME="$NAME-standalone"
STANDALONE_ARCHIVE="$STANDALONE_NAME${ARCHIVE#"$NAME"}"
ZIP_TOOL="$ROOT/scripts/distribution-zip.py"
NATIVES_PROPERTIES="lib-native/natives.properties"

if [[ "$MODE" == "check" ]]; then
  TMP_CHECK=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-check.XXXXXX")
  trap 'remove_tree "$TMP_CHECK"' EXIT
  CHECK_STANDALONE_ARGS=()
  if [[ -n "$STANDALONE_BUNDLE" ]]; then
    CHECK_STANDALONE_ARGS=(--standalone-bundle "$STANDALONE_BUNDLE" --standalone-modules "$STANDALONE_MODULES")
  fi
  bash "$0" --write ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
    --bundle "$BUNDLE" --repository "$TMP_CHECK" ${CHECK_STANDALONE_ARGS[@]+"${CHECK_STANDALONE_ARGS[@]}"} >/dev/null
  if ! diff -r "$TMP_CHECK" "$REPOSITORY" >/dev/null; then
    diff -r "$TMP_CHECK" "$REPOSITORY" >&2 || true
    fail "node distribution evidence or archive is stale"
  fi
  printf 'PASS: deterministic node distribution evidence is fresh\n'
  exit 0
fi

if find "$REPOSITORY" -mindepth 1 -print -quit | grep -q .; then
  fail "--repository must be empty in --write mode"
fi

if [[ "$OS" == "windows" ]]; then
  LAUNCHER=bin/cardano-bean.ps1
  [[ -f "$BUNDLE/bin/cardano-bean.cmd" && -f "$BUNDLE/$LAUNCHER" ]] \
    || fail "missing Windows node launcher (bin/cardano-bean.cmd + bin/cardano-bean.ps1)"
else
  LAUNCHER=bin/cardano-bean
  [[ -x "$BUNDLE/$LAUNCHER" ]] || fail "missing executable node launcher"
fi
# The distribution runs on the host's Java 25+; a bundled runtime image is exactly what made the
# v0.1.0-alpha.1 packages unportable (a Nix wrapper script as jdk/bin/java).
[[ ! -e "$BUNDLE/jdk" ]] || fail "the distribution must not bundle a JDK (jdk/ is present)"
[[ -f "$BUNDLE/$NATIVES_PROPERTIES" && ! -L "$BUNDLE/$NATIVES_PROPERTIES" ]] \
  || fail "missing $NATIVES_PROPERTIES (the portable natives' source pins)"
if ! find "$BUNDLE/lib" -maxdepth 1 -type f -name 'node-app*.jar' -print -quit \
  | grep -q .; then
  fail "missing node-app runtime jar"
fi
for native in "libsodium.$EXT" "libblst.$EXT" "libsecp256k1.$EXT"; do
  [[ -f "$BUNDLE/lib-native/$native" ]] || fail "missing required native library: $native"
done
# Every shipped native library must still be a loadable shared object: a regular, non-empty file
# carrying the execute bit the pinned Nix libraries have upstream (0555). `install -m 0444` produced
# bundles whose libraries were mode -r--r--r--, and the mode is recorded in the contents ledger, so
# it is part of the evidence rather than an incidental filesystem detail.
#
# lib-native holds exactly the three required libraries plus, optionally, the versioned SONAME names
# a consumer may resolve by (libsodium.23.dylib, libsodium.so.23, …). The archive forbids symlinks,
# so an alias is shipped as its own regular file and must be byte-identical to the library it
# aliases; anything else in lib-native is unaccounted-for payload.
while IFS= read -r entry; do
  name=${entry##*/}
  [[ "$name" != natives.properties ]] || continue
  [[ -f "$entry" && ! -L "$entry" ]] || fail "native library is not a regular file: $name"
  [[ -s "$entry" ]] || fail "native library is empty: $name"
  mode=$(perl -e 'printf "%04o\n", (stat($ARGV[0]))[2] & 07777' "$entry")
  [[ "$mode" == 0555 ]] \
    || fail "native library is not executable: $name is mode $mode, expected 0555"
  base=
  for native in "libsodium.$EXT" "libblst.$EXT" "libsecp256k1.$EXT"; do
    # darwin: libfoo.dylib → libfoo.23.dylib · linux: libfoo.so → libfoo.so.23 / libfoo.so.23.3.0
    darwin_alias="^${native%".$EXT"}\.[0-9][0-9.]*\.$EXT\$"
    linux_alias="^$native\.[0-9][0-9.]*\$"
    if [[ "$name" == "$native" ]]; then
      base=$name
    elif [[ "$name" =~ $darwin_alias || "$name" =~ $linux_alias ]]; then
      base=$native
    else
      continue
    fi
    break
  done
  [[ -n "$base" ]] || fail "unallowlisted native library: $name"
  if [[ "$name" != "$base" ]]; then
    cmp -s "$entry" "$BUNDLE/lib-native/$base" \
      || fail "native alias $name does not match $base"
  fi
done < <(find "$BUNDLE/lib-native" -mindepth 1 -maxdepth 1 | sort)
if find "$BUNDLE" -type l -print -quit | grep -q .; then
  fail "distribution payload must not contain symlinks"
fi
if find "$BUNDLE" -print \
  | grep -Ei '(^|/)(latest|[^/]*SNAPSHOT[^/]*|[^/]*[+][^/]*)($|/)' >/dev/null; then
  fail "mutable distribution path is forbidden"
fi

# The standalone sibling is the portable bundle plus its own README and the jlink runtime/: no
# other payload may differ, and the runtime image itself must be present and loadable.
if [[ -n "$STANDALONE_BUNDLE" ]]; then
  [[ -n "$STANDALONE_MODULES" ]] \
    || fail "--standalone-modules is required with --standalone-bundle"
  [[ "$STANDALONE_MODULES" =~ ^[a-z][a-z0-9._]*(,[a-z][a-z0-9._]*)*$ ]] \
    || fail "--standalone-modules must be a comma-separated Java module list"
  [[ -d "$STANDALONE_BUNDLE" ]] || fail "--standalone-bundle must name an existing directory"
  STANDALONE_BUNDLE=$(cd "$STANDALONE_BUNDLE" && pwd -P)
  if [[ "$OS" == "windows" ]]; then
    [[ -f "$STANDALONE_BUNDLE/bin/cardano-bean.cmd" && -f "$STANDALONE_BUNDLE/bin/cardano-bean.ps1" ]] \
      || fail "missing Windows standalone node launcher (bin/cardano-bean.cmd + bin/cardano-bean.ps1)"
    [[ -f "$STANDALONE_BUNDLE/runtime/bin/java.exe" ]] \
      || fail "missing standalone runtime java: runtime/bin/java.exe"
  else
    [[ -x "$STANDALONE_BUNDLE/bin/cardano-bean" ]] \
      || fail "missing executable standalone node launcher"
    [[ -x "$STANDALONE_BUNDLE/runtime/bin/java" ]] \
      || fail "missing executable standalone runtime java: runtime/bin/java"
  fi
  [[ -f "$STANDALONE_BUNDLE/runtime/lib/modules" ]] \
    || fail "missing standalone runtime image: runtime/lib/modules"
  [[ ! -e "$STANDALONE_BUNDLE/jdk" ]] \
    || fail "the standalone distribution must not bundle a JDK (jdk/ is present)"
  if find "$STANDALONE_BUNDLE" -type l -print -quit | grep -q .; then
    fail "standalone distribution payload must not contain symlinks"
  fi
  diff -r -x runtime -x README.md "$BUNDLE" "$STANDALONE_BUNDLE" >/dev/null \
    || fail "the standalone bundle is not the portable bundle plus runtime/"
fi
bash "$CLOSURE_CHECKER" --bundle "$BUNDLE" >/dev/null
bash "$NOTICES_CHECKER" --bundle "$BUNDLE" --version "$VERSION" >/dev/null
if [[ -n "$STANDALONE_BUNDLE" ]]; then
  bash "$CLOSURE_CHECKER" --bundle "$STANDALONE_BUNDLE" >/dev/null
  bash "$NOTICES_CHECKER" --bundle "$STANDALONE_BUNDLE" --version "$VERSION" >/dev/null
fi

write_contents_ledger() {
  local ledger_bundle=$1 ledger_out=$2
  perl - "$ledger_bundle" >"$ledger_out" <<'PERL'
use strict;
use warnings;
use Digest::SHA;
use File::Find;

my ($bundle) = @ARGV;
my @paths;
find(
  {
    no_chdir => 1,
    wanted => sub {
      push @paths, $File::Find::name if -f $_;
    },
  },
  $bundle,
);
print "path\tsha256\tmode\tsize\n";
for my $path (sort @paths) {
  (my $relative = $path) =~ s{\A\Q$bundle/\E}{};
  open my $fh, "<:raw", $path or die "cannot read $path: $!\n";
  my $digest = Digest::SHA->new(256);
  $digest->addfile($fh);
  close $fh or die "cannot close $path: $!\n";
  my @stat = stat $path;
  printf "%s\t%s\t%04o\t%d\n", $relative, $digest->hexdigest, $stat[2] & 07777, $stat[7];
}
PERL
}

write_contents_ledger "$BUNDLE" "$REPOSITORY/contents.sha256.tsv"
if [[ -n "$STANDALONE_BUNDLE" ]]; then
  write_contents_ledger "$STANDALONE_BUNDLE" "$REPOSITORY/standalone-contents.sha256.tsv"
fi

# The portable natives' build record (scripts/build-portable-natives.sh): it must describe this
# platform and pin a source archive + sha256 for each of the three libraries.
native_property() {
  sed -n "s/^$1=//p" "$BUNDLE/$NATIVES_PROPERTIES" | head -n 1
}
[[ "$(native_property platform)" == "$OS-$ARCH" ]] \
  || fail "$NATIVES_PROPERTIES is for $(native_property platform), not $OS-$ARCH"
for component in blst libsecp256k1 libsodium; do
  [[ -n "$(native_property "native.$component.version")" \
    && "$(native_property "native.$component.source")" == https://* \
    && "$(native_property "native.$component.source_sha256")" =~ ^[0-9a-f]{64}$ ]] \
    || fail "$NATIVES_PROPERTIES does not pin the $component source archive"
done
# The runtime-closure screen is positive: an allowlist of this project's shippable modules plus the
# pinned third-party dependency ledger. Both digests go into the evidence, because either one alone
# would leave half the screen unaccounted for.
CLOSURE_ALLOWLIST_SHA=$(
  sha256_file "$ROOT/config/architecture/zw3rk-node-runtime-allowed-modules.tsv"
)
CLOSURE_PINNED_LEDGER_SHA=$(sha256_file "$ROOT/gradle/verification-metadata.xml")
LAUNCHER_SHA=$(sha256_file "$BUNDLE/$LAUNCHER")
JAR_COUNT=$(find "$BUNDLE/lib" -maxdepth 1 -type f -name '*.jar' | wc -l | tr -d ' ')
{
  printf 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08\n'
  printf 'source_sha=%s\n' "$SOURCE_SHA"
  printf 'version=%s\n' "$VERSION"
  printf 'os=%s\n' "$OS"
  printf 'arch=%s\n' "$ARCH"
  printf 'archive=%s\n' "$ARCHIVE"
  if [[ "$OS" == "windows" ]]; then
    printf 'archive_format=zip:deflate-9:mtime-1980-01-01:sorted\n'
  else
    printf 'archive_format=tar.gz:gnu-tar-ustar:gzip-n:mtime-0:uid-0:gid-0:sorted\n'
  fi
  printf 'tar_tool=%s\n' "$TAR_VERSION"
  printf 'gzip_tool=gzip %s\n' "$GZIP_VERSION"
  printf 'java_runtime=SYSTEM_JAVA_25_OR_NEWER_NOT_BUNDLED\n'
  if [[ -n "$STANDALONE_BUNDLE" ]]; then
    printf 'standalone_archive=%s\n' "$STANDALONE_ARCHIVE"
    printf 'standalone_java_runtime=BUNDLED_JLINK_JAVA_25_RUNTIME_IMAGE\n'
    printf 'standalone_java_modules=%s\n' "$STANDALONE_MODULES"
  fi
  printf 'jar_count=%s\n' "$JAR_COUNT"
  printf 'launcher=%s\n' "$LAUNCHER"
  printf 'launcher_sha256=%s\n' "$LAUNCHER_SHA"
  printf 'required_natives=libsodium.%s,libblst.%s,libsecp256k1.%s\n' "$EXT" "$EXT" "$EXT"
  printf 'natives_build=PORTABLE_NO_NIX_FROM_PINNED_SOURCE_ARCHIVES\n'
  printf 'natives_cc=%s\n' "$(native_property cc)"
  printf 'natives_build_host=%s\n' "$(native_property build_host)"
  [[ -z "$(native_property macosx_deployment_target)" ]] \
    || printf 'natives_macosx_deployment_target=%s\n' "$(native_property macosx_deployment_target)"
  for component in blst libsecp256k1 libsodium; do
    for key in version source source_sha256 build; do
      printf 'native_%s_%s=%s\n' "$component" "$key" "$(native_property "native.$component.$key")"
    done
  done
  printf 'platform_matrix=OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64_WINDOWS_X86_64\n'
  printf 'network_startup_smoke=LOCAL_N2C_ONLY_NO_EXTERNAL_NETWORK\n'
  printf 'runtime_closure=ZW3RK_NODE_ARTIFACT_FAMILY_ONLY_SCREENED_AGAINST_POSITIVE_ALLOWLIST\n'
  printf 'runtime_closure_allowlist_sha256=%s\n' "$CLOSURE_ALLOWLIST_SHA"
  printf 'runtime_closure_pinned_ledger_sha256=%s\n' "$CLOSURE_PINNED_LEDGER_SHA"
} >"$REPOSITORY/provenance.properties"

perl - "$REPOSITORY/contents.sha256.tsv" "$SOURCE_SHA" "$VERSION" "$OS" "$ARCH" \
  "$BUNDLE/$NATIVES_PROPERTIES" \
  >"$REPOSITORY/sbom.cdx.json" <<'PERL'
use strict;
use warnings;

my ($ledger_path, $source_sha, $version, $os, $arch, $natives_path) = @ARGV;
my %native;
open my $np, "<:raw", $natives_path or die "cannot read $natives_path: $!\n";
while (my $line = <$np>) {
  chomp $line;
  $native{$1}{$2} = $3 if $line =~ /\Anative[.]([a-z0-9]+)[.]([a-z_0-9]+)=(.*)\z/;
}
close $np;
open my $ledger, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
<$ledger>;
my @component;
while (my $line = <$ledger>) {
  chomp $line;
  my ($path, $sha) = split /\t/, $line, 3;
  my ($type, $name);
  if ($path =~ m{\Alib/([^/]+[.]jar)\z}) {
    ($type, $name) = ("library", $1);
  } elsif ($path =~ m{\Alib-native/([^/]+)\z} && $1 ne "natives.properties") {
    ($type, $name) = ("library", $1);
  } else {
    next;
  }
  push @component, [$type, $name, $sha];
}
close $ledger or die "cannot close $ledger_path: $!\n";


# CycloneDX license choice per component, keyed on the shipped file name. An unmapped component is
# a hard error: a new dependency must be given a license (and a THIRD-PARTY-NOTICES.md entry)
# before a distribution can be generated.
sub license_of {
  my ($name) = @_;
  return '{"license":{"id":"Apache-2.0"}}'
    if $name =~ /\A[a-z][a-z0-9-]*-[0-9]+[.][0-9]+[.][0-9]+(?:-[0-9A-Za-z.]+)?[.]jar\z/
    || $name =~ /\Acommons-(?:codec|compress|io|lang3)-[0-9.]+[.]jar\z/
    || $name =~ /\Alibblst[.]/;
  return '{"license":{"name":"Bouncy Castle Licence"}}' if $name =~ /\Abcprov-jdk18on-[0-9.]+[.]jar\z/;
  return '{"license":{"id":"BSD-2-Clause"}}' if $name =~ /\Azstd-jni-[0-9.-]+[.]jar\z/;
  return '{"license":{"id":"MIT"}}' if $name =~ /\Alibsecp256k1[.]/;
  return '{"license":{"id":"ISC"}}' if $name =~ /\Alibsodium[.]/;
  die "no SBOM license is declared for shipped component: $name\n";
}

sub json {
  my ($value) = @_;
  $value =~ s/\\/\\\\/g;
  $value =~ s/"/\\"/g;
  return qq{"$value"};
}

print '{"bomFormat":"CycloneDX","specVersion":"1.5","version":1,';
print '"metadata":{"component":{"type":"application","group":"com.zw3rk.bean",';
print '"name":"cardano-bean-node","version":' . json($version) . ',';
print '"licenses":[{"license":{"id":"Apache-2.0"}}],';
print '"properties":[{"name":"cardano-bean:source-sha","value":' . json($source_sha) . '},';
print '{"name":"cardano-bean:platform","value":' . json("$os/$arch") . '}]}},';
print '"components":[';
my $comma = "";
for my $entry (sort { $a->[1] cmp $b->[1] } @component) {
  my ($type, $name, $sha) = @$entry;
  # A native library names the pinned source archive it was built from (url + sha256).
  my ($base) = $name =~ /\A(lib[a-z0-9]+)[.]/;
  $base = "blst" if defined $base && $base eq "libblst";
  my $src = defined $base ? $native{$base} : undef;
  die "no natives.properties source pin for shipped native: $name\n"
    if $name !~ /[.]jar\z/ && !(defined $src && $src->{source} && $src->{source_sha256});
  print $comma;
  print '{"type":' . json($type) . ',"name":' . json($name);
  print ',"version":' . json($src->{version}) if defined $src;
  print ',"licenses":[' . license_of($name) . ']';
  print ',"hashes":[{"alg":"SHA-256","content":' . json($sha) . '}]';
  if (defined $src) {
    print ',"externalReferences":[{"type":"source-distribution","url":' . json($src->{source});
    print ',"hashes":[{"alg":"SHA-256","content":' . json($src->{source_sha256}) . '}]}]';
  }
  print '}';
  $comma = ",";
}
print "]}\n";
PERL

bash "$NOTICES_CHECKER" --bundle "$BUNDLE" --version "$VERSION" --sbom "$REPOSITORY/sbom.cdx.json" >/dev/null

pack_bundle_archive() {
  local pack_bundle=$1 pack_name=$2 pack_out=$3
  mkdir "$TMP_ARCHIVE/$pack_name"
  cp -R "$pack_bundle/." "$TMP_ARCHIVE/$pack_name/"
  if [[ "$OS" == "windows" ]]; then
    python3 -I "$ZIP_TOOL" create "$TMP_ARCHIVE" "$pack_name" "$pack_out"
  else
    (
      cd "$TMP_ARCHIVE"
      LC_ALL=C tar --sort=name --format=ustar --mtime='@0' --owner=0 --group=0 \
        --numeric-owner --hard-dereference -cf - "$pack_name" \
        | gzip -n -9 >"$pack_out"
    )
  fi
}

TMP_ARCHIVE=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-archive.XXXXXX")
trap 'remove_tree "$TMP_ARCHIVE"' EXIT
pack_bundle_archive "$BUNDLE" "$NAME" "$REPOSITORY/$ARCHIVE"
if [[ -n "$STANDALONE_BUNDLE" ]]; then
  pack_bundle_archive "$STANDALONE_BUNDLE" "$STANDALONE_NAME" "$REPOSITORY/$STANDALONE_ARCHIVE"
fi

LEDGER_FILES=("$ARCHIVE" contents.sha256.tsv provenance.properties sbom.cdx.json)
if [[ -n "$STANDALONE_BUNDLE" ]]; then
  LEDGER_FILES+=("$STANDALONE_ARCHIVE" standalone-contents.sha256.tsv)
fi
perl - "$REPOSITORY" "${LEDGER_FILES[@]}" >"$REPOSITORY/sha256sums.tsv" <<'PERL'
use strict;
use warnings;
use Digest::SHA;

my ($repository, @files) = @ARGV;
print "path\tsha256\n";
for my $relative (sort @files) {
  my $path = "$repository/$relative";
  open my $fh, "<:raw", $path or die "cannot read $path: $!\n";
  my $digest = Digest::SHA->new(256);
  $digest->addfile($fh);
  close $fh or die "cannot close $path: $!\n";
  print "$relative\t" . $digest->hexdigest . "\n";
}
PERL

printf 'PASS: generated deterministic local node distribution: %s/%s\n' \
  "$REPOSITORY" "$ARCHIVE"
if [[ -n "$STANDALONE_BUNDLE" ]]; then
  printf 'PASS: generated deterministic standalone node distribution: %s/%s\n' \
    "$REPOSITORY" "$STANDALONE_ARCHIVE"
fi
