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
# Draft portability check for darwin native libraries: no /nix/store byte
# string, Mach-O load commands (including the LC_ID_DYLIB self-description)
# limited to @rpath/@loader_path plus the system libraries, LC_RPATH limited
# to @loader_path/@executable_path, and minimum macOS at or below the 11.0
# distribution baseline. The byte scan and load-command rules are enforced by
# scripts/check-distribution-portable.py; this wrapper pins --max-macos 11.0
# and asserts every dylib's install name is @rpath explicitly.
#
# The -O optimisation guard is enforced at build time by
# scripts/build-portable-natives.sh (build_autotools refuses a configured
# Makefile without an -O level; CFLAGS_BASE carries the explicit -O2), so it
# is not re-checked here: a dylib on disk no longer carries its Makefile.
#
# usage: scripts/check-darwin-natives.sh <libdir> [--max-macos 11.0]
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ $# -ge 1 ]] || fail "usage: scripts/check-darwin-natives.sh <libdir> [--max-macos 11.0]"
DIR=$1
shift
[[ -d "$DIR" ]] || fail "not a directory: $DIR"

"$HERE/check-distribution-portable.sh" "$DIR" --max-macos 11.0 "$@"

for dylib in "$DIR"/*.dylib; do
  id=$(otool -D "$dylib" | tail -n 1)
  case "$id" in
    @rpath/*) ;;
    *) fail "$dylib: install name is not @rpath: $id" ;;
  esac
done
printf 'PASS: darwin natives check (%s)\n' "$DIR"
