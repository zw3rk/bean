#!/usr/bin/env bash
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
# Fixtures for the fold-l0 S4e LiveLedger-consumer gate.
#
# What is worth proving is that the gate REJECTS drift: a new direct `.ledgerState()`
# reader must fail, and a manifest left high after readers moved must fail too — a gate
# that only ever sees a clean tree has never been shown to fail.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-live-ledger-consumers.sh"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/bean-live-ledger-consumers-test.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

failures=0

# A minimal fake repository: a git work tree with tracked Java sources and a manifest.
fixture() {
  repo="$WORK/$1"
  body=$2
  manifest=$3
  rm -rf "$repo"
  mkdir -p "$repo/config/architecture" "$repo/node-app/src/main/java/x"
  {
    printf '%s\n' 'package x;'
    printf '%s\n' "$body"
  } >"$repo/node-app/src/main/java/x/C.java"
  printf '%s\n' "$manifest" >"$repo/config/architecture/live-ledger-consumers.txt"
  git -C "$repo" init -q
  git -C "$repo" add -A
  printf '%s' "$repo"
}

expect() {
  want=$1
  what=$2
  repo=$3
  needle=${4:-}
  if "$GATE" "$repo" >"$WORK/out" 2>&1; then
    got=ACCEPT
  else
    got=REJECT
  fi
  if [ "$got" = "$want" ]; then
    if [ -n "$needle" ] && ! grep -q "$needle" "$WORK/out"; then
      printf 'FAIL  %-52s right verdict, wrong reason (no %s)\n' "$what" "$needle"
      sed 's/^/        /' "$WORK/out"
      failures=$((failures + 1))
    else
      printf 'ok    %-52s %s\n' "$what" "$got"
    fi
  else
    printf 'FAIL  %-52s wanted %s got %s\n' "$what" "$want" "$got"
    sed 's/^/        /' "$WORK/out"
    failures=$((failures + 1))
  fi
}

MANIFEST='\.ledgerState\(\) 1
::ledgerState 0
readCore\( 1'

# Declared and actual agree: one direct read, one LiveLedger read site.
expect ACCEPT 'declared and actual agree' \
  "$(fixture agree 'class C { void m(com.zw3rk.bean.T t) { t.ledgerState(); v.readCore(x -> x); } }' "$MANIFEST")"

# The case the migration exists to catch: a NEW direct reader while the manifest is unchanged.
expect REJECT 'a new .ledgerState() use is rejected' \
  "$(fixture newuse 'class C { void m(com.zw3rk.bean.T t) { t.ledgerState(); t.ledgerState(); } }' "$MANIFEST")" \
  'drift'

# The other direction: readers moved through the LiveLedger, manifest left high.
expect REJECT 'a stale-high manifest is rejected' \
  "$(fixture stale 'class C { void m(com.zw3rk.bean.T t) { v.readCore(x -> x); } }' "$MANIFEST")" \
  'drift'

# The real tree passes as-is (counts pinned by the S4 series, manifest updated per step).
if "$GATE" "$ROOT" >"$WORK/real" 2>&1; then
  printf 'ok    %-52s %s\n' 'real tree matches the manifest' ACCEPT
else
  printf 'FAIL  %-52s wanted ACCEPT got REJECT\n' 'real tree matches the manifest'
  sed 's/^/        /' "$WORK/real"
  failures=$((failures + 1))
fi

if ((failures > 0)); then
  printf '%d fixture(s) failed\n' "$failures" >&2
  exit 1
fi
printf 'live-ledger-consumer gate fixtures: all pass\n'
