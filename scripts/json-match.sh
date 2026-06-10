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
# The cross-check diff core: canonicalise two JSON files (recursively sorted keys, via `jq -S`) and
# report whether they are equal. This is the heart of the zero-divergence harness — bean and the
# stock cardano-node oracle answer the same `cardano-cli query` and their JSON must match exactly,
# modulo key/array-map ordering, which canonicalisation removes.
#
# Usage:  json-match.sh <a.json> <b.json> [label]
# Exit:   0 = identical · 1 = differ (prints a unified diff of the canonical forms) · 2 = bad input
set -euo pipefail

A="${1:?usage: json-match.sh <a.json> <b.json> [label]}"
B="${2:?usage: json-match.sh <a.json> <b.json> [label]}"
LABEL="${3:-json}"

canon() {
  jq -S . "$1" 2>/dev/null || {
    echo "json-match: $LABEL: not valid JSON: $1" >&2
    exit 2
  }
}

ca="$(canon "$A")"
cb="$(canon "$B")"

if [ "$ca" = "$cb" ]; then
  exit 0
fi

# Differ: show a unified diff of the canonical forms (a = first/bean, b = second/oracle).
echo "✗ $LABEL diverges:"
diff -u <(printf '%s\n' "$ca") <(printf '%s\n' "$cb") | sed 's/^/    /' || true
exit 1
