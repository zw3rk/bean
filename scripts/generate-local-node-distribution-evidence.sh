#!/usr/bin/env bash
# Generate or check one deterministic CUT-04 node archive plus provenance, SBOM, and checksums.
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

usage() {
  printf '%s\n' \
    'usage: scripts/generate-local-node-distribution-evidence.sh <--write|--check>' \
    '       --source-sha COMMIT --os <darwin|linux> --arch <aarch64|x86_64>' \
    '       --bundle DISTRIBUTION_ROOT --repository OUTPUT_DIRECTORY [--version X.Y.Z[-suffix]]'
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
[[ "$OS" == "darwin" || "$OS" == "linux" ]] || fail "--os must be darwin or linux"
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
ARCHIVE="$NAME.tar.gz"
EXT=$([[ "$OS" == "darwin" ]] && printf dylib || printf so)

if [[ "$MODE" == "check" ]]; then
  TMP_CHECK=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-check.XXXXXX")
  trap 'remove_tree "$TMP_CHECK"' EXIT
  bash "$0" --write ${VERSION_OVERRIDE:+--version "$VERSION_OVERRIDE"} --source-sha "$SOURCE_SHA" --os "$OS" --arch "$ARCH" \
    --bundle "$BUNDLE" --repository "$TMP_CHECK" >/dev/null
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

[[ -x "$BUNDLE/bin/cardano-bean" ]] || fail "missing executable node launcher"
[[ -x "$BUNDLE/jdk/bin/java" ]] || fail "missing bundled JDK launcher"
[[ -f "$BUNDLE/jdk/release" ]] || fail "missing bundled JDK release metadata"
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
bash "$CLOSURE_CHECKER" --bundle "$BUNDLE" >/dev/null
bash "$NOTICES_CHECKER" --bundle "$BUNDLE" --version "$VERSION" >/dev/null

perl - "$BUNDLE" >"$REPOSITORY/contents.sha256.tsv" <<'PERL'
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

JDK_RELEASE_SHA=$(sha256_file "$BUNDLE/jdk/release")
JDK_JAVA_VERSION=$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$BUNDLE/jdk/release")
JDK_IMPLEMENTOR=$(sed -n 's/^IMPLEMENTOR="\(.*\)"$/\1/p' "$BUNDLE/jdk/release")
[[ -n "$JDK_JAVA_VERSION" ]] || fail "bundled JDK release omits JAVA_VERSION"
[[ -n "$JDK_IMPLEMENTOR" ]] || fail "bundled JDK release omits IMPLEMENTOR"
# The runtime-closure screen is positive: an allowlist of this project's shippable modules plus the
# pinned third-party dependency ledger. Both digests go into the evidence, because either one alone
# would leave half the screen unaccounted for.
CLOSURE_ALLOWLIST_SHA=$(
  sha256_file "$ROOT/config/architecture/zw3rk-node-runtime-allowed-modules.tsv"
)
CLOSURE_PINNED_LEDGER_SHA=$(sha256_file "$ROOT/gradle/verification-metadata.xml")
LAUNCHER_SHA=$(sha256_file "$BUNDLE/bin/cardano-bean")
JAR_COUNT=$(find "$BUNDLE/lib" -maxdepth 1 -type f -name '*.jar' | wc -l | tr -d ' ')
JDK_FILE_COUNT=$(find "$BUNDLE/jdk" -type f | wc -l | tr -d ' ')
{
  printf 'authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08\n'
  printf 'source_sha=%s\n' "$SOURCE_SHA"
  printf 'version=%s\n' "$VERSION"
  printf 'os=%s\n' "$OS"
  printf 'arch=%s\n' "$ARCH"
  printf 'archive=%s\n' "$ARCHIVE"
  printf 'archive_format=tar.gz:gnu-tar-ustar:gzip-n:mtime-0:uid-0:gid-0:sorted\n'
  printf 'tar_tool=%s\n' "$TAR_VERSION"
  printf 'gzip_tool=gzip %s\n' "$GZIP_VERSION"
  printf 'jdk_release_sha256=%s\n' "$JDK_RELEASE_SHA"
  printf 'jdk_java_version=%s\n' "$JDK_JAVA_VERSION"
  printf 'jdk_implementor=%s\n' "$JDK_IMPLEMENTOR"
  printf 'jdk_file_count=%s\n' "$JDK_FILE_COUNT"
  printf 'jar_count=%s\n' "$JAR_COUNT"
  printf 'launcher_sha256=%s\n' "$LAUNCHER_SHA"
  printf 'required_natives=libsodium.%s,libblst.%s,libsecp256k1.%s\n' "$EXT" "$EXT" "$EXT"
  printf 'platform_matrix=OPEN_D08_MACOS_AARCH64_LINUX_X86_64_LINUX_AARCH64\n'
  printf 'network_startup_smoke=LOCAL_N2C_ONLY_NO_EXTERNAL_NETWORK\n'
  printf 'runtime_closure=ZW3RK_NODE_ARTIFACT_FAMILY_ONLY_SCREENED_AGAINST_POSITIVE_ALLOWLIST\n'
  printf 'runtime_closure_allowlist_sha256=%s\n' "$CLOSURE_ALLOWLIST_SHA"
  printf 'runtime_closure_pinned_ledger_sha256=%s\n' "$CLOSURE_PINNED_LEDGER_SHA"
} >"$REPOSITORY/provenance.properties"

perl - "$REPOSITORY/contents.sha256.tsv" "$SOURCE_SHA" "$VERSION" "$OS" "$ARCH" \
  "$JDK_JAVA_VERSION" \
  >"$REPOSITORY/sbom.cdx.json" <<'PERL'
use strict;
use warnings;

my ($ledger_path, $source_sha, $version, $os, $arch, $jdk_version) = @ARGV;
open my $ledger, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
<$ledger>;
my @component;
while (my $line = <$ledger>) {
  chomp $line;
  my ($path, $sha) = split /\t/, $line, 3;
  my ($type, $name);
  if ($path =~ m{\Alib/([^/]+[.]jar)\z}) {
    ($type, $name) = ("library", $1);
  } elsif ($path =~ m{\Alib-native/([^/]+)\z}) {
    ($type, $name) = ("library", $1);
  } else {
    next;
  }
  push @component, [$type, $name, $sha];
}
close $ledger or die "cannot close $ledger_path: $!\n";

open my $again, "<:raw", $ledger_path or die "cannot read $ledger_path: $!\n";
<$again>;
my ($jdk_sha);
while (my $line = <$again>) {
  chomp $line;
  my ($path, $sha) = split /\t/, $line, 3;
  $jdk_sha = $sha if $path eq "jdk/release";
}
close $again or die "cannot close $ledger_path: $!\n";
die "JDK release is absent from contents ledger\n" unless defined $jdk_sha;
push @component, ["framework", "jdk", $jdk_sha, $jdk_version];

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
  return '{"expression":"GPL-2.0-only WITH Classpath-exception-2.0"}' if $name eq "jdk";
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
  my ($type, $name, $sha, $component_version) = @$entry;
  print $comma;
  print '{"type":' . json($type) . ',"name":' . json($name);
  print ',"version":' . json($component_version) if defined $component_version;
  print ',"licenses":[' . license_of($name) . ']';
  print ',"hashes":[{"alg":"SHA-256","content":' . json($sha) . '}]}';
  $comma = ",";
}
print "]}\n";
PERL

bash "$NOTICES_CHECKER" --bundle "$BUNDLE" --version "$VERSION" --sbom "$REPOSITORY/sbom.cdx.json" >/dev/null

TMP_ARCHIVE=$(mktemp -d "${TMPDIR:-/tmp}/bean-node-distribution-archive.XXXXXX")
trap 'remove_tree "$TMP_ARCHIVE"' EXIT
mkdir "$TMP_ARCHIVE/$NAME"
cp -R "$BUNDLE/." "$TMP_ARCHIVE/$NAME/"
(
  cd "$TMP_ARCHIVE"
  LC_ALL=C tar --sort=name --format=ustar --mtime='@0' --owner=0 --group=0 \
    --numeric-owner --hard-dereference -cf - "$NAME" \
    | gzip -n -9 >"$REPOSITORY/$ARCHIVE"
)

perl - "$REPOSITORY" "$ARCHIVE" >"$REPOSITORY/sha256sums.tsv" <<'PERL'
use strict;
use warnings;
use Digest::SHA;

my ($repository, $archive) = @ARGV;
my @paths = ($archive, qw(contents.sha256.tsv provenance.properties sbom.cdx.json));
print "path\tsha256\n";
for my $relative (sort @paths) {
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
