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
# Portability gate for a portable-natives directory, Nix-built or script-built.
#
# A portable-natives directory is the input (--natives) the stager accepts: lib-native/ with the
# shared libraries as regular files plus natives.properties. Both producers must emit the same
# metadata:
#   scripts/build-portable-natives.sh  the pinned-source build (FALLBACK until the Nix build
#                                     is green, then deprecated)
#   flake packages.<system>.portable-natives
#                                     the Nix build (see docs/nix-natives-ci.md for the wiring)
#
# This gate fails the release-smoke natives job (fail closed) unless:
#   * natives.properties carries the same metadata the script emits (platform, build_host, cc,
#     and per component native.<name>.{version,source,source_sha256,build});
#   * the optimisation guard: the autotools builds (libsodium, libsecp256k1) name an -O
#     level in their recorded build flags (an -O0 build is correct but up to an order of
#     magnitude slower, so the script refuses to ship it and this gate refuses to accept
#     it), and the blst build string carries the __BLST_PORTABLE__ marker;
#   * the libraries pass scripts/check-distribution-portable.sh: no /nix/store byte string
#     anywhere, ELF with a system loader / glibc-base DT_NEEDED / GLIBC <= 2.35, Mach-O with
#     system/@rpath-only loads, PE with Windows-system-only imports.
#
# usage: scripts/check-natives-portable.sh <natives-dir> --platform PLATFORM [--max-glibc 2.35]
#        [--max-macos 11.0]
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

DIR=
PLATFORM=
MAX_GLIBC=2.35
MAX_MACOS=11.0
while (($#)); do
  case "$1" in
    --platform) shift; PLATFORM=${1-} ;;
    --max-glibc) shift; MAX_GLIBC=${1-} ;;
    --max-macos) shift; MAX_MACOS=${1-} ;;
    -h|--help)
      printf '%s\n' 'usage: scripts/check-natives-portable.sh <natives-dir> --platform PLATFORM [--max-glibc 2.35] [--max-macos 11.0]'
      exit 0
      ;;
    -*) fail "unknown argument: $1" ;;
    *) [[ -z "$DIR" ]] || fail "only one natives directory is accepted"; DIR=$1 ;;
  esac
  shift
done
[[ -n "$DIR" ]] || fail "a natives directory is required"
[[ -n "$PLATFORM" ]] || fail "--platform is required"
case "$PLATFORM" in
  linux-x86_64|linux-aarch64|darwin-aarch64|windows-x86_64) ;;
  *) fail "unknown platform: $PLATFORM" ;;
esac

PROPS="$DIR/natives.properties"
LIBDIR="$DIR/lib-native"
[[ -f "$PROPS" ]] || fail "$DIR has no natives.properties (not a portable-natives output)"
[[ -d "$LIBDIR" ]] || fail "$DIR has no lib-native/ (not a portable-natives output)"

# Same metadata the script emits: platform, build_host, cc, and per component version, source,
# source_sha256 and build (darwin additionally macosx_deployment_target).
prop() {
  sed -n "s/^$1=//p" "$PROPS" | head -n 1
}
[[ "$(prop platform)" == "$PLATFORM" ]] \
  || fail "natives.properties platform '$(prop platform)' does not match --platform $PLATFORM"
[[ -n "$(prop build_host)" ]] || fail "natives.properties lacks build_host"
[[ -n "$(prop cc)" ]] || fail "natives.properties lacks cc"
for component in blst libsecp256k1 libsodium; do
  for field in version source source_sha256 build; do
    [[ -n "$(prop "native\\.$component\\.$field")" ]] \
      || fail "natives.properties lacks native.$component.$field"
  done
  build=$(prop "native\\.$component\\.build")
  # Optimisation guard: the autotools components record the configure CFLAGS in the build
  # string, so they must name an -O level (the script refuses an -O0 Makefile the same way).
  # blst uses its own build.sh with internal flags instead, so it carries no -O level; its
  # guard is the __BLST_PORTABLE__ marker (without it build.sh bakes in the build host's ADX
  # and the library dies with SIGILL on a CPU without it).
  case "$component" in
    libsodium|libsecp256k1)
      case "$build" in
        *-O[1-3s]*) ;;
        *) fail "native.$component.build names no optimisation level (-O1/-O2/-O3/-Os): $build" ;;
      esac
      ;;
    blst)
      case "$build" in
        *__BLST_PORTABLE__*) ;;
        *) fail "native.blst.build lacks the __BLST_PORTABLE__ marker: $build" ;;
      esac
      ;;
  esac
  sha=$(prop "native\\.$component\\.source_sha256")
  [[ "$sha" =~ ^[0-9a-f]{64}$ ]] \
    || fail "native.$component.source_sha256 is not a 64-hex digest: $sha"
done

case "$PLATFORM" in
  linux-*) ext=so ;;
  darwin-*) ext=dylib ;;
  windows-*) ext=dll ;;
esac
for native in libsodium libsecp256k1 libblst; do
  [[ -f "$LIBDIR/$native.$ext" && ! -L "$LIBDIR/$native.$ext" ]] \
    || fail "$LIBDIR lacks $native.$ext as a regular file"
done

# The binary gate: no /nix/store string, system-only dependencies, GLIBC/macOS baselines.
"$HERE/check-distribution-portable.sh" "$LIBDIR" --max-glibc "$MAX_GLIBC" --max-macos "$MAX_MACOS"

printf 'PASS: portable natives for %s carry script-identical metadata and pass the binary gate\n' \
  "$PLATFORM"
