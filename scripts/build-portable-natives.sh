#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Build the three native libraries the node distribution bundles (libsodium-vrf, blst,
# libsecp256k1) portably, WITHOUT Nix, from the pinned source archives in
# config/natives/native-sources.tsv.
#
# The Nix dev shell's libraries carry /nix/store install names, RUNPATHs and a glibc newer than most
# hosts, so they cannot ship. This builds the same sources with the same configure flags on a stock
# toolchain instead:
#   linux-x86_64 / linux-aarch64  native gcc on the oldest supported runner (ubuntu-22.04 → glibc 2.35)
#   darwin-aarch64                Apple clang, -mmacosx-version-min (default 11.0), @rpath install names
#   windows-x86_64                MinGW-w64 cross compiler (x86_64-w64-mingw32-gcc) on Linux, .dll
#
# Configure flags (from the flake's derivations, iohk-nix overlays/crypto and nixpkgs#blst):
#   libsodium-vrf  --enable-static  (+ -fno-stack-protector -D_FORTIFY_SOURCE=0 on MinGW)
#   both autotools components get an explicit CFLAGS=-O2: autoconf adds its "-g -O2" default only
#   while CFLAGS is unset, so the Nix build (CFLAGS unset) is -O2, and any CFLAGS without an -O level
#   compiles at -O0. build_autotools refuses a configured Makefile without an optimisation level.
#   No -march/-mcpu: the libraries run on the release's minimum CPU (x86-64 baseline, ARMv8.0-A;
#   Apple M1 on macOS) and libsodium and blst select their faster code paths at run time.
#   libsecp256k1   --enable-benchmark=no --enable-module-recovery  (ecdh/extrakeys/schnorrsig are
#                  on by default in 0.3.2, so the modules are ecdh, extrakeys, schnorrsig, recovery)
#   blst           build.sh -shared, plus -D__BLST_PORTABLE__: build.sh otherwise bakes in ADX when the
#                  BUILD host has it, and the library then dies with SIGILL on a CPU without it.
#                  Portable mode picks the fast path at run time instead.
#
# Output (a NEW directory, installed atomically):
#   lib-native/        the shared libraries, regular files only; on Linux/macOS also the versioned
#                      names a consumer may resolve by (libsodium.so.23, libsodium.23.dylib, …) as
#                      byte-identical copies, because the distribution archive forbids symlinks
#   natives.properties platform, toolchain, and per component: version, source url, source sha256,
#                      build flags — the stager copies these into provenance and the SBOM
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
PINS="$ROOT/config/natives/native-sources.tsv"
PLATFORM=
OUTPUT=
CACHE=

usage() {
  printf '%s\n' \
    'usage: scripts/build-portable-natives.sh --platform PLATFORM --output NEW_DIRECTORY [--cache DIR]' \
    '  PLATFORM: linux-x86_64 | linux-aarch64 | darwin-aarch64 | windows-x86_64' \
    '  --cache DIR keeps the verified source archives between runs (default: a temporary directory)'
}

while (($#)); do
  case "$1" in
    --platform) shift; PLATFORM=${1-} ;;
    --output) shift; OUTPUT=${1-} ;;
    --cache) shift; CACHE=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) printf '✗ unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -n "$PLATFORM" ]] || fail "--platform is required"
[[ -n "$OUTPUT" ]] || fail "--output is required"
OUTPUT=${OUTPUT%/}
[[ ! -e "$OUTPUT" ]] || fail "output target already exists: $OUTPUT"
parent=$(dirname "$OUTPUT")
[[ -d "$parent" ]] || fail "output parent does not exist: $parent"
parent=$(cd "$parent" && pwd -P)
OUTPUT="$parent/$(basename "$OUTPUT")"

host_os=$(uname -s)
host_arch=$(uname -m)
case "$host_arch" in arm64) host_arch=aarch64 ;; amd64) host_arch=x86_64 ;; esac

CROSS_HOST=
CFLAGS_EXTRA=
case "$PLATFORM" in
  linux-x86_64|linux-aarch64)
    [[ "$host_os" == Linux && "$host_arch" == "${PLATFORM#linux-}" ]] \
      || fail "$PLATFORM builds natively on Linux ${PLATFORM#linux-} (this host: $host_os $host_arch)"
    CC=${CC:-cc}
    ;;
  darwin-aarch64)
    [[ "$host_os" == Darwin && "$host_arch" == aarch64 ]] \
      || fail "darwin-aarch64 builds natively on macOS arm64 (this host: $host_os $host_arch)"
    CC=${CC:-cc}
    export MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-11.0}
    CFLAGS_EXTRA="-mmacosx-version-min=$MACOSX_DEPLOYMENT_TARGET"
    ;;
  windows-x86_64)
    [[ "$host_os" == Linux ]] || fail "windows-x86_64 cross-builds on Linux with MinGW-w64"
    CROSS_HOST=x86_64-w64-mingw32
    CC=${CC:-$CROSS_HOST-gcc}
    ;;
  *) fail "unknown platform: $PLATFORM" ;;
esac
command -v "$CC" >/dev/null 2>&1 || fail "C compiler not found: $CC"
for tool in curl tar make autoreconf perl; do
  command -v "$tool" >/dev/null 2>&1 || fail "required build tool not found: $tool"
done
if [[ "$host_os" == Darwin ]]; then
  JOBS=$(sysctl -n hw.ncpu)
else
  JOBS=$(nproc)
fi

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  else
    shasum -a 256 "$1" | cut -d' ' -f1
  fi
}

WORK=$(mktemp -d "$parent/.$(basename "$OUTPUT").work.XXXXXX")
installed=0
cleanup() {
  if ((installed == 0)); then
    chmod -R u+w "$WORK" 2>/dev/null || true
    rm -rf "$WORK"
  fi
}
trap cleanup EXIT
[[ -n "$CACHE" ]] || CACHE="$WORK/cache"
mkdir -p "$CACHE" "$WORK/src" "$WORK/prefix" "$WORK/out/lib-native"

# Per-component values live in plain variables (pin_<field>_<component>), read back with `pin`:
# macOS ships bash 3.2, which has no associative arrays.
pin() {
  local name="pin_$1_$2"
  printf '%s' "${!name-}"
}
while IFS=$'\t' read -r component version url sha extra; do
  [[ -z "$component" || "$component" == \#* || "$component" == component ]] && continue
  [[ -z "${extra:-}" && "$sha" =~ ^[0-9a-f]{64}$ ]] || fail "$PINS: malformed row for $component"
  printf -v "pin_version_$component" '%s' "$version"
  printf -v "pin_url_$component" '%s' "$url"
  printf -v "pin_sha_$component" '%s' "$sha"
done <"$PINS"
for component in libsodium libsecp256k1 blst; do
  [[ -n "$(pin url "$component")" ]] || fail "$PINS has no pin for $component"
done

# Download (or reuse from the cache) one pinned archive, refuse it unless its SHA-256 matches, and
# unpack it into $WORK/src/<component>.
fetch() {
  local component=$1 archive actual
  archive="$CACHE/$component-$(pin sha "$component" | cut -c1-16).tar.gz"
  if [[ ! -f "$archive" ]]; then
    curl -fsSL --retry 3 --retry-delay 5 -o "$archive.part" "$(pin url $component)"
    mv "$archive.part" "$archive"
  fi
  actual=$(sha256_of "$archive")
  if [[ "$actual" != "$(pin sha $component)" ]]; then
    rm -f "$archive"
    fail "$component source archive sha256 mismatch: expected $(pin sha "$component"), got $actual"
  fi
  mkdir -p "$WORK/src/$component"
  tar -xzf "$archive" -C "$WORK/src/$component" --strip-components=1
}

# One autotools component: autoreconf (the archives are git snapshots without ./configure), the
# flake's configure flags, build, the upstream test suite when the binaries can run here, install.
build_autotools() {
  local component=$1
  shift
  local prefix="$WORK/prefix/$component"
  local host_args=()
  [[ -z "$CROSS_HOST" ]] || host_args=(--host="$CROSS_HOST")
  printf -v "pin_build_$component" '%s' "configure $* ${host_args[*]:-} CFLAGS=${CFLAGS_BASE} ${CFLAGS_COMPONENT:-}"
  (
    cd "$WORK/src/$component"
    autoreconf -fi >"$WORK/$component-autoreconf.log" 2>&1 \
      || { tail -40 "$WORK/$component-autoreconf.log"; exit 1; }
    CC="$CC" CFLAGS="${CFLAGS_BASE} ${CFLAGS_COMPONENT:-}" LDFLAGS="${LDFLAGS_BASE}" \
      ./configure --prefix="$prefix" --disable-dependency-tracking ${host_args[@]+"${host_args[@]}"} "$@" >/dev/null
    # An unoptimised (-O0) build is correct but up to an order of magnitude slower: refuse it instead
    # of shipping it. The top-level Makefile carries the CFLAGS every subdirectory uses.
    grep -Eq '^CFLAGS = (.* )?-O[1-3s]( |$)' Makefile \
      || { printf '✗ %s: configured without an optimisation level: %s\n' "$component" \
             "$(grep -E '^CFLAGS =' Makefile)" >&2; exit 1; }
    make -j"$JOBS" >/dev/null
    if [[ -z "$CROSS_HOST" ]]; then
      make -j"$JOBS" check >/dev/null || { cat test/default/test-suite.log 2>/dev/null | tail -40; exit 1; }
    fi
    make install >/dev/null
  )
}

CFLAGS_BASE="-O2 ${CFLAGS_EXTRA}"
LDFLAGS_BASE="${CFLAGS_EXTRA}"
# MinGW: link libgcc statically so no libgcc_s_seh-1.dll import ships.
[[ -z "$CROSS_HOST" ]] || LDFLAGS_BASE="$LDFLAGS_BASE -static-libgcc"

printf '→ fetching pinned sources\n'
for component in libsodium libsecp256k1 blst; do
  fetch "$component"
done

printf '→ libsodium-vrf %s\n' "$(pin version libsodium)"
# libsodium's configure adds NO optimisation level of its own: only autoconf's default "-g -O2", and
# only while CFLAGS is unset. Any CFLAGS (even the deployment target, or a single space) left it at
# -O0, which made VRF prove and Ed25519 verify ~13x slower than the Nix build on Apple M1 and ~3x on
# x86_64 (natives-perf, 2026-11-22). So CFLAGS_BASE keeps the explicit -O2 the Nix build ends up
# with; no -march, so the library stays portable (libsodium picks its SIMD paths at run time).
CFLAGS_COMPONENT=
# MinGW: no stack protector (as iohk-nix), and no _FORTIFY_SOURCE. The Ubuntu cross compiler
# fortifies optimised builds by default, and at -O2 mingw's string.h then calls __memcpy_chk,
# which lives in libssp and is not linked (release-smoke run 45009128708). Nix's mingw build has
# fortify off as well.
[[ -z "$CROSS_HOST" ]] || CFLAGS_COMPONENT="-fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0"
build_autotools libsodium --enable-static
CFLAGS_COMPONENT=

printf '→ libsecp256k1 %s\n' "$(pin version libsecp256k1)"
build_autotools libsecp256k1 --enable-benchmark=no --enable-module-recovery

printf '→ blst %s\n' "$(pin version blst)"
blst_args=(-shared -D__BLST_PORTABLE__)
[[ -z "$CFLAGS_EXTRA" ]] || blst_args+=("$CFLAGS_EXTRA")
[[ -z "$CROSS_HOST" ]] || blst_args+=(flavour=mingw64 CC="$CC")
pin_build_blst="build.sh ${blst_args[*]}"
(
  cd "$WORK/src/blst"
  if [[ -z "$CROSS_HOST" ]]; then
    CC="$CC" ./build.sh "${blst_args[@]}" >/dev/null
  else
    ./build.sh "${blst_args[@]}" >/dev/null
  fi
)

LIBDIR="$WORK/out/lib-native"
STRIP="strip"
[[ -z "$CROSS_HOST" ]] || STRIP="$CROSS_HOST-strip"

# Install one library as a regular file, debug info stripped (the Nix build strips too).
place() {
  local source=$1 name=$2
  install -m 0755 "$source" "$LIBDIR/$name"
  case "$PLATFORM" in
    darwin-*) strip -x "$LIBDIR/$name" ;;
    *) "$STRIP" --strip-debug "$LIBDIR/$name" ;;
  esac
}

# The versioned names a consumer may resolve a library by, staged as byte-identical copies.
alias_of() {
  local name=$1 alias=$2
  cp "$LIBDIR/$name" "$LIBDIR/$alias"
}

case "$PLATFORM" in
  linux-*)
    for component in libsodium libsecp256k1; do
      real=$(readlink -f "$WORK/prefix/$component/lib/$component.so")
      place "$real" "$component.so"
      while IFS= read -r candidate; do
        name=${candidate##*/}
        [[ "$name" == "$component.so" ]] && continue
        [[ "$(readlink -f "$candidate")" == "$real" ]] || continue
        alias_of "$component.so" "$name"
      done < <(find "$WORK/prefix/$component/lib" -maxdepth 1 -name "$component.so.*" | sort)
    done
    place "$WORK/src/blst/libblst.so" libblst.so
    ;;
  darwin-*)
    for component in libsodium libsecp256k1; do
      real=$(readlink -f "$WORK/prefix/$component/lib/$component.dylib")
      versioned=${real##*/}
      place "$real" "$component.dylib"
      # @rpath instead of the build prefix; the launcher loads every library by absolute path, and
      # nothing links against them, so @rpath is only the self-description.
      install_name_tool -id "@rpath/$versioned" "$LIBDIR/$component.dylib"
      codesign --force --sign - "$LIBDIR/$component.dylib" 2>/dev/null
      [[ "$versioned" == "$component.dylib" ]] || alias_of "$component.dylib" "$versioned"
    done
    place "$WORK/src/blst/libblst.dylib" libblst.dylib
    install_name_tool -id "@rpath/libblst.dylib" "$LIBDIR/libblst.dylib"
    codesign --force --sign - "$LIBDIR/libblst.dylib" 2>/dev/null
    ;;
  windows-*)
    place "$(find "$WORK/prefix/libsodium/bin" -name 'libsodium*.dll' | head -n 1)" libsodium.dll
    place "$(find "$WORK/prefix/libsecp256k1/bin" -name 'libsecp256k1*.dll' | head -n 1)" libsecp256k1.dll
    place "$WORK/src/blst/blst.dll" libblst.dll
    ;;
esac
chmod 0555 "$LIBDIR"/*

{
  printf 'platform=%s\n' "$PLATFORM"
  printf 'build_host=%s %s\n' "$host_os" "$host_arch"
  printf 'cc=%s\n' "$("$CC" --version 2>/dev/null | head -n 1)"
  [[ -z "${MACOSX_DEPLOYMENT_TARGET:-}" || "$PLATFORM" != darwin-* ]] \
    || printf 'macosx_deployment_target=%s\n' "$MACOSX_DEPLOYMENT_TARGET"
  for component in blst libsecp256k1 libsodium; do
    printf 'native.%s.version=%s\n' "$component" "$(pin version $component)"
    printf 'native.%s.source=%s\n' "$component" "$(pin url $component)"
    printf 'native.%s.source_sha256=%s\n' "$component" "$(pin sha $component)"
    printf 'native.%s.build=%s\n' "$component" "$(printf '%s' "$(pin build $component)" | tr -s ' ' | sed 's/ $//')"
  done
} >"$WORK/out/natives.properties"

mv "$WORK/out" "$OUTPUT"
installed=1
chmod -R u+w "$WORK" 2>/dev/null || true
rm -rf "$WORK"
printf 'PASS: built portable natives for %s: %s\n' "$PLATFORM" "$OUTPUT"
ls -l "$OUTPUT/lib-native"
