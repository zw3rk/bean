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
# Unit tests for json-match.sh (the cross-check diff core). Pins the contract the soak harness
# relies on: equal-modulo-ordering => 0, any value difference => 1, invalid input => 2.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MATCH="$HERE/../json-match.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fails=0

# Run json-match on two contents; assert its exit code. ($1 expected code, $2 name, $3 a, $4 b)
expect() {
  local want="$1" name="$2"
  printf '%s' "$3" >"$TMP/a.json"
  printf '%s' "$4" >"$TMP/b.json"
  set +e
  "$MATCH" "$TMP/a.json" "$TMP/b.json" "$name" >/dev/null 2>&1
  local got=$?
  set -e
  if [ "$got" -eq "$want" ]; then
    printf '  ✓ %s (exit %d)\n' "$name" "$got"
  else
    printf '  ✗ %s: expected exit %d, got %d\n' "$name" "$want" "$got"
    fails=$((fails + 1))
  fi
}

# Identical content matches.
expect 0 "identical" '{"slot":42,"hash":"ab"}' '{"slot":42,"hash":"ab"}'
# Key order is irrelevant after canonicalisation (jq -S sorts recursively).
expect 0 "reordered-keys" '{"slot":42,"hash":"ab"}' '{"hash":"ab","slot":42}'
# A UTxO map with the same entries in a different order matches.
expect 0 "reordered-utxo-map" \
  '{"tx#1":{"value":{"lovelace":10}},"tx#0":{"value":{"lovelace":5}}}' \
  '{"tx#0":{"value":{"lovelace":5}},"tx#1":{"value":{"lovelace":10}}}'
# A differing value is a divergence.
expect 1 "differing-value" '{"slot":42}' '{"slot":43}'
# A missing UTxO entry on one side is a divergence (the gate's core failure mode).
expect 1 "missing-utxo-entry" \
  '{"tx#0":{"value":{"lovelace":5}},"tx#1":{"value":{"lovelace":10}}}' \
  '{"tx#0":{"value":{"lovelace":5}}}'
# Invalid JSON is a usage/error, not a silent match.
expect 2 "invalid-json" '{not json' '{"slot":1}'

if [ "$fails" -ne 0 ]; then
  printf '\033[31m✗ json-match: %d test(s) failed\033[0m\n' "$fails"
  exit 1
fi
printf '\033[32m✓ json-match: all tests passed\033[0m\n'
