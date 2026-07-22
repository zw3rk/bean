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
# RELAY-11 — guard against a raw NUL (0x00) byte in tracked *.java source. Java source is text; a
# 0x00 byte is never legitimate and usually means a corrupt merge or a bad editor write. One was once
# committed into TipWavefront.java (fixed in 3d6db51bc) with no gate to stop a recurrence — this is
# that gate, in the same mechanical-check family as shellcheck-check / native-access-check.
#
# By default it scans every git-tracked *.java file in this worktree. Optional path arguments override
# the file list (used by scripts/test/no-nul-bytes-test.sh to point the guard at a synthetic NUL file).
set -euo pipefail

cd "$(dirname "$0")/.."

# File list: explicit args (test seam) or every tracked text-source file where a 0x00 byte is never
# legitimate — Java sources PLUS the build/workflow text files (Makefile, *.mk, *.kts, *.sh). The
# Makefile earned its place: a stray NUL in a comment made grep/ripgrep treat the whole file as
# binary, silently blanking `make help`'s self-documenting listing for *every* target until it was
# found and stripped. Same grep-invisibility class as the original TipWavefront.java NUL.
if [ "$#" -gt 0 ]; then
  files=("$@")
else
  mapfile -t files < <(git ls-files '*.java' 'Makefile' '*.mk' '*.kts' '*.sh')
fi

fail=0
for f in "${files[@]}"; do
  [ -f "$f" ] || continue
  # Count NUL bytes portably: `tr -dc '\000'` (LC_ALL=C for byte semantics) deletes every byte that
  # is NOT a NUL, so wc -c on what remains is exactly the NUL count. No GNU-grep -P dependency, and
  # bash cannot hold a NUL in a variable so a `grep $'\0'` idiom would not work here.
  count=$(LC_ALL=C tr -dc '\000' <"$f" | wc -c)
  count=${count//[[:space:]]/}
  if [ "$count" -gt 0 ]; then
    printf '  \033[31m✗\033[0m %s — %s raw NUL byte(s)\n' "$f" "$count"
    fail=1
  fi
done

if [ "$fail" -ne 0 ]; then
  printf '\033[31m✗ raw NUL byte(s) in a tracked text source (RELAY-11)\033[0m\n'
  printf '   These files are text — a 0x00 byte means a corrupt merge/editor write (and hides the\n'
  printf '   file from grep/make help). Strip it and re-commit.\n'
  exit 1
fi
printf '\033[32m✓\033[0m no raw NUL bytes in %d tracked text-source file(s)\n' "${#files[@]}"
