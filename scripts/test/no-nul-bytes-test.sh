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
# Self-test for check-no-nul-bytes.sh (RELAY-11): a clean .java passes (exit 0), a NUL-bearing one
# fails (exit 1). Proves the guard BITES without ever committing a NUL file — the offending byte is
# written into a scratch temp only at runtime.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="$HERE/../check-no-nul-bytes.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fails=0

# A clean Java file must pass.
printf 'class Clean {}\n' >"$TMP/Clean.java"
if "$CHECK" "$TMP/Clean.java" >/dev/null 2>&1; then
  printf '  ✓ clean .java passes\n'
else
  printf '  ✗ clean .java should pass but the guard failed\n'
  fails=$((fails + 1))
fi

# A file with a raw NUL byte must fail (exit 1) — the guard bites.
{
  printf 'class Nul {'
  printf '\000'
  printf '}\n'
} >"$TMP/Nul.java"
if "$CHECK" "$TMP/Nul.java" >/dev/null 2>&1; then
  printf '  ✗ NUL-bearing .java should fail but the guard passed\n'
  fails=$((fails + 1))
else
  printf '  ✓ NUL-bearing .java fails (guard bites)\n'
fi

if [ "$fails" -ne 0 ]; then
  printf '\033[31m✗ no-nul-bytes self-test: %d failure(s)\033[0m\n' "$fails"
  exit 1
fi
printf '\033[32m✓ no-nul-bytes self-test passed\033[0m\n'
