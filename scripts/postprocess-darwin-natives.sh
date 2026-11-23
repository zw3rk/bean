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
# Post-process Nix-built macOS native libraries into shippable dylibs.
#
# The flake devShell libraries (libsodium-vrf, secp256k1, blst from the iohkNix
# overlay + nixpkgs) carry a /nix/store LC_ID_DYLIB install name, so they fail
# the portability gate (scripts/check-distribution-portable.py). Their only
# other dependency is /usr/lib/libSystem.B.dylib, so rewriting the install name
# to @rpath is sufficient: no LC_LOAD_DYLIB rewrite is needed.
#
# Known limit (measured 2026-11-23, nixpkgs toolchain): the Nix-built dylibs
# report minos 14.0, newer than the 11.0 distribution baseline. Post-processing
# cannot lower minos, so these dylibs are for local verification only; the
# shippable darwin-aarch64 libraries come from
# scripts/build-portable-natives.sh --platform darwin-aarch64
# (-mmacosx-version-min=11.0). This script fails closed when minos > 11.0.
#
# usage: scripts/postprocess-darwin-natives.sh <sodium-libdir> <secp-libdir> <blst-libdir> <new-output-dir>
set -euo pipefail

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ $# -eq 4 ]] || fail "usage: scripts/postprocess-darwin-natives.sh <sodium-libdir> <secp-libdir> <blst-libdir> <new-output-dir>"
SODIUM=$(cd "$1" && pwd -P)
SECP=$(cd "$2" && pwd -P)
BLST=$(cd "$3" && pwd -P)
OUT=${4%/}
[[ ! -e "$OUT" ]] || fail "output target already exists: $OUT"
[[ "$(uname -s)" == Darwin ]] || fail "darwin post-processing runs on macOS"
mkdir -p "$OUT"

# <source-file> <output-name> <install-name> [alias]: mirrors the darwin
# branch of scripts/build-portable-natives.sh -- the library is installed
# under the unversioned development name, the install name is the versioned
# @rpath name, and the versioned name (if distinct) is a byte-identical copy.
postprocess() {
  install -m 0755 "$1" "$OUT/$2"
  install_name_tool -id "@rpath/$3" "$OUT/$2"
  codesign --force --sign - "$OUT/$2" 2>/dev/null
  if [[ -n "${4-}" && "$4" != "$2" ]]; then
    cp "$OUT/$2" "$OUT/$4"
  fi
}

postprocess "$SODIUM/libsodium.23.dylib" libsodium.dylib libsodium.23.dylib libsodium.23.dylib
postprocess "$SECP/libsecp256k1.2.dylib" libsecp256k1.dylib libsecp256k1.2.dylib libsecp256k1.2.dylib
postprocess "$BLST/libblst.dylib" libblst.dylib libblst.dylib
chmod 0555 "$OUT"/*.dylib

exec "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/check-darwin-natives.sh" "$OUT"
