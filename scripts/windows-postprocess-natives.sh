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
# Postprocess + verify the Windows x86_64 portable natives (the
# scripts/build-portable-natives.sh --platform windows-x86_64 output, or the
# nix/windows-mingw-natives.nix output): strip debug info, dump every DLL's
# imports with objdump -p, and fail closed unless each DLL imports only
# Windows system DLLs, no DLL carries a /nix/store byte string, and the
# build was compiled with optimisation (-O guard on natives.properties).
#
# The import allow-list matches scripts/check-distribution-portable.py
# (PE_ALLOWED); the full distribution gate still runs there
# (release-smoke runs it on windows-2022 with shell: bash).
#
# usage: scripts/windows-postprocess-natives.sh <natives-dir>
set -euo pipefail

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ $# -eq 1 ]] || fail "usage: scripts/windows-postprocess-natives.sh <natives-dir>"
DIR=${1%/}
[[ -d "$DIR/lib-native" && -f "$DIR/natives.properties" ]] \
  || fail "$DIR is not a portable-natives output (lib-native/, natives.properties)"

PLATFORM=$(sed -n 's/^platform=//p' "$DIR/natives.properties")
[[ "$PLATFORM" == windows-x86_64 ]] \
  || fail "natives.properties names platform '${PLATFORM:-<none>}': need windows-x86_64"

for dll in libsodium.dll libsecp256k1.dll libblst.dll; do
  [[ -f "$DIR/lib-native/$dll" ]] || fail "missing $dll in $DIR/lib-native"
  [[ -L "$DIR/lib-native/$dll" ]] && fail "symlink in a distribution: $dll"
done

if command -v x86_64-w64-mingw32-objdump >/dev/null 2>&1; then
  OBJDUMP=x86_64-w64-mingw32-objdump
  STRIP=x86_64-w64-mingw32-strip
elif command -v objdump >/dev/null 2>&1; then
  OBJDUMP=objdump
  STRIP=strip
else
  fail "no objdump found (need mingw-w64 binutils or binutils)"
fi

# Strip debug info the way the Nix build strips: debug sections only, so the
# export table the JVM loads through stays intact.
"$STRIP" --strip-debug "$DIR"/lib-native/*.dll
chmod 0555 "$DIR"/lib-native/*.dll

IMPORTS="$DIR/dll-imports.txt"
: >"$IMPORTS"

# Windows system DLLs only. MinGW links libgcc statically
# (-static-libgcc), so no libgcc_s_seh-1.dll import may ship; the set below
# is exactly PE_ALLOWED in scripts/check-distribution-portable.py.
allowed='^(kernel32|ntdll|msvcrt|ucrtbase|advapi32|bcrypt|ws2_32|user32|api-ms-win-(crt|core)-[a-z0-9-]+)\.dll$'

problems=0
for dll in "$DIR"/lib-native/*.dll; do
  name=${dll##*/}
  # No /nix/store byte string anywhere in a shipped DLL.
  if grep -q -a -F '/nix/store' "$dll"; then
    printf '✗ %s: contains a /nix/store reference\n' "$name" >&2
    problems=$((problems + 1))
  fi
  dump=$("$OBJDUMP" -p "$dll")
  printf '== %s ==\n%s\n' "$name" "$dump" >>"$IMPORTS"
  while IFS= read -r import; do
    printf '  %s: imports %s\n' "$name" "$import" >>"$IMPORTS"
    if ! printf '%s' "$import" | grep -qiE "$allowed"; then
      printf '✗ %s: PE import outside the Windows system DLLs: %s\n' "$name" "$import" >&2
      problems=$((problems + 1))
    fi
  done < <(printf '%s\n' "$dump" | sed -n 's/^[[:space:]]*DLL Name: //p' | sort -u)
done

# -O guard: every recorded component build line must carry an optimisation
# level, so an -O0 build (correct but up to ~10x slower) cannot ship.
while IFS= read -r line; do
  case "$line" in
    native.*.build=*)
      if ! printf '%s' "$line" | grep -q -- '-O[12s]'; then
        printf '✗ %s: built without an optimisation level\n' "$line" >&2
        problems=$((problems + 1))
      fi
      ;;
  esac
done <"$DIR/natives.properties"

if ((problems > 0)); then
  fail "windows natives are not portable: $problems problem(s)"
fi

printf 'PASS: windows-x86_64 natives are system-import-only, /nix/store-free, optimised\n'
cat "$IMPORTS"
