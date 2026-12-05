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
# Draft checks for a linux-x86_64 portable-natives directory (Nix-built via
# nix/linux-x86_64-portable-natives.nix, or script-built via
# scripts/build-portable-natives.sh --platform linux-x86_64):
#   * no /nix/store byte string anywhere (the script-built libraries never
#     had one; the Nix build strips its RUNPATH with patchelf);
#   * every ELF needs only the glibc base set with GLIBC <= 2.35
#     (ubuntu-22.04 floor);
#   * every recorded native.<name>.build names an optimisation level (-O
#     guard: an -O0 build is correct but an order of magnitude slower).
#
# The metadata and binary gates live in scripts/check-natives-portable.sh;
# this wrapper pins the linux-x86_64 arguments and then reports the measured
# maximum GLIBC version per library for the release notes.
#
# usage: scripts/linux-x86_64-check-natives.sh <natives-dir>
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ $# -eq 1 ]] || fail "usage: scripts/linux-x86_64-check-natives.sh <natives-dir>"
DIR=$1

"$HERE/check-natives-portable.sh" "$DIR" --platform linux-x86_64 --max-glibc 2.35

if command -v readelf >/dev/null 2>&1; then
  for so in "$DIR"/lib-native/*.so; do
    max=$(readelf -V "$so" 2>/dev/null | grep -oE 'GLIBC_[0-9.]+' | sort -Vu | tail -n 1)
    printf '  %-18s max %s\n' "$(basename "$so")" "${max:-<none>}"
  done
fi

printf 'PASS: linux-x86_64 natives carry -O builds, no /nix/store, GLIBC <= 2.35\n'
