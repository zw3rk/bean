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
# Fixtures for the node-diagnostics consumer-boundary gate.
#
# The gate it exercises replaces one that could not fail for the reason it existed: it grepped a
# checked-in sample consumer, never the consumer this repository actually builds. So these fixtures
# care about one thing above all — that the gate REJECTS drift in both directions. A boundary check
# that cannot fail is worse than none, because it reports a boundary that is not being kept.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-node-diagnostics-internal-consumers.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

failures=0

# A minimal fake repository: a git work tree with one tracked consumer source and a manifest.
fixture() {
  repo="$WORK/$1"
  imports=$2
  manifest=$3
  body=${4:-}
  rm -rf "$repo"
  mkdir -p "$repo/config/architecture" "$repo/node-app/src/main/java/x"
  {
    printf '%s\n' 'package x;'
    printf '%s\n' "$imports"
    printf 'class C {%s}\n' "$body"
  } >"$repo/node-app/src/main/java/x/C.java"
  printf '%s\n' "$manifest" >"$repo/config/architecture/node-diagnostics-internal-consumers.txt"
  git -C "$repo" init -q
  git -C "$repo" add -A
  printf '%s' "$repo"
}

expect() {
  want=$1
  what=$2
  repo=$3
  if "$GATE" "$repo" >"$WORK/out" 2>&1; then
    got=ACCEPT
  else
    got=REJECT
  fi
  if [ "$got" = "$want" ]; then
    printf 'ok    %-56s %s\n' "$what" "$got"
  else
    printf 'FAIL  %-56s wanted %s got %s\n' "$what" "$want" "$got"
    sed 's/^/        /' "$WORK/out"
    failures=$((failures + 1))
  fi
}

D=com.zw3rk.bean.diagnostics

expect ACCEPT 'declared and actual agree' \
  "$(fixture agree "import $D.UtxoDiagnostics;" "$D.UtxoDiagnostics")"

# The case the old gate could not see at all: the node reaches a NEW internal type.
expect REJECT 'an undeclared internal import is rejected' \
  "$(fixture undeclared \
    "import $D.UtxoDiagnostics;
import $D.internal.SecretWiring;" \
    "$D.UtxoDiagnostics")"

# The other direction: a manifest nobody prunes stops describing the boundary.
expect REJECT 'a stale manifest entry is rejected' \
  "$(fixture stale "import $D.UtxoDiagnostics;" \
    "$D.UtxoDiagnostics
$D.internal.NoLongerUsed")"

# An empty manifest must not read as "nothing is allowed, and nothing is imported, so pass".
expect REJECT 'an empty manifest cannot vouch for anything' \
  "$(fixture empty "import $D.UtxoDiagnostics;" '# only a comment')"

# Comments and blank lines are ignored, not treated as declarations.
expect ACCEPT 'comments and blanks are ignored' \
  "$(fixture comments "import $D.UtxoDiagnostics;" \
    "# a comment

$D.UtxoDiagnostics
")"

# A static import of a nested member is still a coupling and must be accounted for.
expect REJECT 'a static import is not a blind spot' \
  "$(fixture staticimport "import static $D.internal.Sneaky.HELPER;" "$D.UtxoDiagnostics")"

# A fully-qualified use has no import line to grep, and a consumer only needs a simple-name clash to
# produce one. That is how a real coupling — node-app's own MithrilMerkle naming this module's — stayed
# undeclared while an import-only gate reported PASS.
expect REJECT 'a fully-qualified use is not a blind spot' \
  "$(fixture qualified "import $D.UtxoDiagnostics;" "$D.UtxoDiagnostics" \
    " Object o = $D.mithril.Undeclared.helper(); ")"

# The converse direction must not overcorrect: a type the node reaches ONLY by fully-qualified name is
# coupled, so declaring it must not then be reported as an entry nobody pruned.
expect ACCEPT 'a declared type reached only by qualified name is not stale' \
  "$(fixture qualifiedonly "import $D.UtxoDiagnostics;" \
    "$D.UtxoDiagnostics
$D.mithril.OnlyQualified" \
    " Object o = $D.mithril.OnlyQualified.helper(); ")"

# A qualified use of a nested member couples to its top-level type; it is not a separate fourth type
# that the manifest has to spell out twice.
expect ACCEPT 'a qualified nested member folds to its top-level type' \
  "$(fixture nested "import $D.UtxoDiagnostics;" \
    "$D.UtxoDiagnostics
$D.snapshot.Outer" \
    " $D.snapshot.Outer.Nested n = null; ")"

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "DIAGNOSTICS_CONSUMER_GATE_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: node-diagnostics consumer-boundary fixtures'
