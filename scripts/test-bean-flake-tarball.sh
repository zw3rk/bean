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
# H1 regression: the published flake tarball must be self-contained — every
# file flake.nix reaches — and must evaluate standalone. Builds the tarball
# into scratch, asserts the staged file list, unpacks it, and evaluates the
# host system's cardano-node drvPath from the extracted copy (fail closed).
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)

fail() { printf '✗ %s\n' "$*" >&2; exit 1; }

VERSION=$(python3 -c 'import json; print(json.load(open("nix/bean-release.json"))["version"])')
[[ -n "$VERSION" ]] || fail "could not read version from nix/bean-release.json"

WORK=$(mktemp -d "${TMPDIR:-/tmp}/bean-flake-tarball-test.XXXXXX")
cleanup() { chmod -R u+w "$WORK" 2>/dev/null || true; rm -rf "$WORK"; }
trap cleanup EXIT
OUT="$WORK/out"
mkdir -p "$OUT"

"$ROOT/scripts/make-bean-flake-tarball.sh" --version "$VERSION" --output-dir "$OUT" \
  || fail "builder failed"
TARBALL="$OUT/bean-$VERSION.tar.gz"
[[ -f "$TARBALL" ]] || fail "no tarball at $TARBALL"

# Every file flake.nix reaches must be staged (H1: the natives .nix files and
# whatever they import were missing, so the published flake did not evaluate).
for f in \
  flake.nix flake.lock \
  nix/bean-release.json nix/bean-packages.nix nix/cardano-node-wrapper.sh \
  nix/portable/darwin.nix \
  nix/linux-x86_64-portable-natives.nix \
  nix/linux-aarch64-portable-natives.nix \
  nix/windows-mingw-natives.nix \
  nix/compat/cardano-node.sh nix/compat/wb-translate-lib.sh \
  scripts/build-portable-natives.sh scripts/postprocess-linux-aarch64.sh \
  scripts/check-distribution-portable.py \
  config/natives/native-sources.tsv; do
  tar -tzf "$TARBALL" | grep -qx "$f" || fail "staged flake lacks $f"
done

# The tarball must evaluate standalone, from an extracted copy (the workbench
# author's exact failure: nix/portable/darwin.nix did not exist).
UNPACK="$WORK/unpack"
mkdir -p "$UNPACK"
tar -xzf "$TARBALL" -C "$UNPACK"
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) SYSTEM=aarch64-darwin ;;
  Linux-x86_64) SYSTEM=x86_64-linux ;;
  Linux-aarch64|Linux-arm64) SYSTEM=aarch64-linux ;;
  *) fail "no system mapping for $(uname -s)-$(uname -m)" ;;
esac
command -v nix >/dev/null 2>&1 || fail "nix is required for the standalone eval check"
nix eval "path:$UNPACK#packages.$SYSTEM.cardano-node.drvPath" \
  || fail "staged flake does not evaluate standalone"
printf 'PASS: %s evaluates standalone (%s)\n' "$TARBALL" "$SYSTEM"
