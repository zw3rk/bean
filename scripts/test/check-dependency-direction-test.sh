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
# Fixtures for the ADR-0009 dependency-direction gate.
#
# The gate this exercises replaces one that was deleted, not one that was wrong — so the property
# worth proving is not "it passes today" (an `exit 0` passes today) but that it REJECTS every shape
# of violation it claims to catch. Half of these fixtures are synthetic six-module repositories, one
# violation apiece, so the diagnostic can be read; the last three are the REAL module graph, copied
# build file for build file, passing as-is and then failing the moment one bad edge is injected into
# it. A gate that only ever sees a clean tree has never been shown to fail.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-dependency-direction.sh"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/bean-dependency-direction-test.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

failures=0

# --- expectation harness -------------------------------------------------------------------------
# expect WANT DESCRIPTION REPOSITORY [SUBSTRING]
# SUBSTRING, when given, must appear in the gate's output — so a fixture cannot pass by being
# rejected for an unrelated reason (the classic way a "negative" test rots into a tautology).
expect() {
  local want=$1 what=$2 repo=$3 needle=${4:-}
  local got
  if "$GATE" "$repo" >"$WORK/out" 2>&1; then got=ACCEPT; else got=REJECT; fi
  if [[ "$got" != "$want" ]]; then
    printf 'FAIL  %-58s wanted %s got %s\n' "$what" "$want" "$got"
    sed 's/^/        /' "$WORK/out"
    failures=$((failures + 1))
    return
  fi
  if [[ -n "$needle" ]] && ! grep -Fq "$needle" "$WORK/out"; then
    printf 'FAIL  %-58s %s, but never said %q\n' "$what" "$got" "$needle"
    sed 's/^/        /' "$WORK/out"
    failures=$((failures + 1))
    return
  fi
  printf 'ok    %-58s %s\n' "$what" "$got"
}

# --- a synthetic six-module repository ------------------------------------------------------------
#
#   app(3, local-only) -> high(2) -> mid(1) -> low(0)          production
#   low(0) ..test..> tool(1, local-only)                       a deliberate layer inversion, exempt
#   plat(0, platform)                                          no edges at all
#
# It mirrors the shapes the real tree has: an unpublished application on top, a published library
# chain below it, a test-scoped edge that runs UP the layers (storage -> testkit), and a constraint
# platform with nothing attached.
base() {
  local repo=$1
  rm -rf "$repo"
  mkdir -p "$repo/config/architecture" "$repo"/{app,high,low,mid,plat,tool}
  printf 'include("app", "high", "low", "mid", "plat", "tool")\n' >"$repo/settings.gradle.kts"
  {
    printf 'project\tartifact_id\tkind\tstatus\tacceptance_basis\n'
    printf 'high\thigh\tlibrary\taccepted\tFIXTURE\n'
    printf 'low\tlow\tlibrary\taccepted\tFIXTURE\n'
    printf 'mid\tmid\tlibrary\taccepted\tFIXTURE\n'
    printf 'plat\tplat\tplatform\taccepted\tFIXTURE\n'
  } >"$repo/config/architecture/zw3rk-artifact-family.tsv"
  {
    printf '# fixture layer table\n'
    printf 'project\tlayer\ttarget_owner\tpublication\tforbidden_targets\tbasis\n'
    printf 'app\t3\tzw3rk\tlocal-only\t-\tFIXTURE\n'
    printf 'high\t2\tzw3rk\tfamily\t-\tFIXTURE\n'
    printf 'low\t0\tzw3rk\tfamily\t-\tFIXTURE\n'
    printf 'mid\t1\tzw3rk\tfamily\t-\tFIXTURE\n'
    printf 'plat\t0\tzw3rk\tfamily\t-\tFIXTURE\n'
    printf 'tool\t1\tzw3rk\tlocal-only\t-\tFIXTURE\n'
  } >"$repo/config/architecture/module-layers.tsv"
  printf 'dependencies {\n    implementation(project(":high"))\n}\n' >"$repo/app/build.gradle.kts"
  printf 'dependencies {\n    api(project(":mid"))\n}\n' >"$repo/high/build.gradle.kts"
  printf 'dependencies {\n    testImplementation(project(":tool"))\n}\n' >"$repo/low/build.gradle.kts"
  printf 'dependencies {\n    implementation(project(":low"))\n}\n' >"$repo/mid/build.gradle.kts"
  printf 'plugins {\n    `java-platform`\n}\n' >"$repo/plat/build.gradle.kts"
  printf 'dependencies {\n}\n' >"$repo/tool/build.gradle.kts"
  printf '%s' "$repo"
}

# fixture NAME [MUTATOR...] — build the base repository, then run the mutator with $repo bound.
fixture() {
  local name=$1
  shift
  local repo
  repo=$(base "$WORK/$name")
  if (($#)); then "$@" "$repo"; fi
  printf '%s' "$repo"
}

add_dependency() { # add_dependency MODULE LINE REPO
  local module=$1 line=$2 repo=$3
  printf 'dependencies {\n    %s\n}\n' "$line" >>"$repo/$module/build.gradle.kts"
}
appenddep() { local m=$1 l=$2; add_dependency "$m" "$l" "$3"; }

edit_layers() { # edit_layers SED_EXPRESSION REPO
  local expression=$1 repo=$2
  sed "$expression" "$repo/config/architecture/module-layers.tsv" >"$repo/layers.next"
  mv "$repo/layers.next" "$repo/config/architecture/module-layers.tsv"
}

printf -- '--- synthetic graph ------------------------------------------------------------------\n'

expect ACCEPT 'the well-formed base graph passes' "$(fixture base)"

expect REJECT 'an upward production edge is rejected' \
  "$(fixture upward appenddep mid 'implementation(project(":high"))')" \
  'R4 upward or lateral production edge: mid (layer 1) -> high (layer 2)'

expect REJECT 'a lateral production edge is rejected' \
  "$(fixture lateral appenddep tool 'implementation(project(":mid"))')" \
  'R4 upward or lateral production edge: tool (layer 1) -> mid (layer 1)'

expect REJECT 'a dependency on a nonexistent project is rejected' \
  "$(fixture ghost appenddep mid 'implementation(project(":ghost"))')" \
  "R3 mid/build.gradle.kts depends on project 'ghost'"

expect REJECT 'a module with no layer row is rejected' \
  "$(fixture nolayer edit_layers '/^tool\t/d')" \
  "R1 settings.gradle.kts includes 'tool'"

expect REJECT 'a layer row for a module nobody includes is rejected' \
  "$(fixture phantom bash -c '
     printf "zphantom\t9\tzw3rk\tlocal-only\t-\tFIXTURE\n" \
       >>"$1/config/architecture/module-layers.tsv"' _)" \
  "R1 config/architecture/module-layers.tsv has a layer for 'zphantom'"

expect REJECT 'a published module marked local-only is rejected' \
  "$(fixture mislabelled edit_layers 's/^high\t2\tzw3rk\tfamily/high\t2\tzw3rk\tlocal-only/')" \
  "R2 artifact family accepts 'high' but its layer row says 'local-only'"

expect REJECT 'an unpublished module marked family is rejected' \
  "$(fixture overclaimed edit_layers 's/^tool\t1\tzw3rk\tlocal-only/tool\t1\tzw3rk\tfamily/')" \
  "R2 layer row claims 'tool' is published, but the artifact family has no such row"

expect REJECT 'a constraint platform that declares an edge is rejected' \
  "$(fixture platedge appenddep plat 'api(project(":low"))')" \
  "R6 platform project 'plat' declares a project edge to 'low'"

expect REJECT 'a forbidden target is rejected even when the layers allow it' \
  "$(fixture forbidden edit_layers 's/^high\t2\tzw3rk\tfamily\t-/high\t2\tzw3rk\tfamily\tmid/')" \
  "R7 high must not depend on 'mid'"

expect REJECT 'a cycle formed only by test edges is rejected' \
  "$(fixture cycle appenddep tool 'testImplementation(project(":app"))')" \
  'R8 the combined production+test project graph has a cycle'

expect REJECT 'a bare project() reference with no declared dependency is rejected' \
  "$(fixture bare bash -c 'printf "val x = project(\":low\")\n" >>"$1/high/build.gradle.kts"' _)" \
  "R9 high/build.gradle.kts references project ':low' without declaring a dependency"

expect ACCEPT 'a bare project() reference to a declared dependency is fine' \
  "$(fixture baredeclared bash -c 'printf "val x = project(\":high\")\n" >>"$1/app/build.gradle.kts"' _)"

expect ACCEPT 'a commented-out upward edge is not an edge' \
  "$(fixture commented bash -c 'printf "// implementation(project(\":high\"))\n/* api(project(\":app\")) */\n" >>"$1/mid/build.gradle.kts"' _)"

expect REJECT 'a missing layer table fails closed' \
  "$(fixture nolayertable bash -c 'rm "$1/config/architecture/module-layers.tsv"' _)" \
  'missing authoritative input: config/architecture/module-layers.tsv'

expect REJECT 'a missing artifact-family table fails closed' \
  "$(fixture nofamily bash -c 'rm "$1/config/architecture/zw3rk-artifact-family.tsv"' _)" \
  'missing authoritative input: config/architecture/zw3rk-artifact-family.tsv'

expect REJECT 'settings that include nothing cannot pass vacuously' \
  "$(fixture nosettings bash -c 'printf "rootProject.name = \"x\"\n" >"$1/settings.gradle.kts"' _)" \
  'declares no projects'

expect REJECT 'a short layer row is rejected' \
  "$(fixture shortrow edit_layers 's/^mid\t1\tzw3rk\tfamily\t-\tFIXTURE/mid\t1\tzw3rk\tfamily\t-/')" \
  'expected 6 tab-separated fields'

expect REJECT 'a non-numeric layer is rejected' \
  "$(fixture badlayer edit_layers 's/^mid\t1\tzw3rk/mid\tone\tzw3rk/')" \
  'invalid layer: one'

expect REJECT 'unsorted layer rows are rejected' \
  "$(fixture unsorted bash -c '
     f=$1/config/architecture/module-layers.tsv
     { grep "^#" "$f"; head -n 1 "$(grep -v "^#" "$f" >"$1/rows"; printf %s "$1/rows")"; tail -n +2 "$1/rows" | sort -r; } >"$1/next"
     mv "$1/next" "$f"' _)" \
  'not strictly sorted'

expect REJECT 'a wrong layer-table header is rejected' \
  "$(fixture badheader edit_layers 's/^project\tlayer\ttarget_owner\tpublication\tforbidden_targets\tbasis/project\tlayer/')" \
  'unexpected header'

# --- the real module graph -------------------------------------------------------------------------
printf -- '--- real module graph ----------------------------------------------------------------\n'

# A build-file-only mirror of this repository: everything the gate reads, nothing else. Mutating it
# leaves the working tree — shared with other agents — untouched.
mirror() {
  local repo=$1
  rm -rf "$repo"
  mkdir -p "$repo/config/architecture"
  cp "$ROOT/settings.gradle.kts" "$repo/settings.gradle.kts"
  cp "$ROOT/config/architecture/zw3rk-artifact-family.tsv" \
    "$ROOT/config/architecture/module-layers.tsv" "$repo/config/architecture/"
  local module
  while IFS= read -r module; do
    [[ -n "$module" ]] || continue
    mkdir -p "$repo/$module"
    cp "$ROOT/$module/build.gradle.kts" "$repo/$module/build.gradle.kts"
  done < <(cut -f1 "$ROOT/config/architecture/module-layers.tsv" | grep -v '^#' | tail -n +2)
  printf '%s' "$repo"
}

real=$(mirror "$WORK/real")
expect ACCEPT 'the real 18-module graph passes as committed' "$real"

# The injection. `cbor` is the bottom of the real graph and `node-app` the top; one line makes the
# whole thing upside down, and the gate must name that exact edge.
inverted=$(mirror "$WORK/inverted")
printf '\ndependencies {\n    implementation(project(":node-app"))\n}\n' \
  >>"$inverted/cbor/build.gradle.kts"
expect REJECT 'one injected upward edge in the real graph is caught' "$inverted" \
  'R4 upward or lateral production edge: cbor (layer 0) -> node-app (layer 6)'
if ! grep -Fq "R5 published module 'cbor' has a production dependency on local-only 'node-app'" \
  "$WORK/out"; then
  printf 'FAIL  %-58s did not also report the R5 publication leak\n' 'injected edge R5'
  failures=$((failures + 1))
else
  printf 'ok    %-58s REJECT\n' 'injected edge also reported as an R5 publication leak'
fi

# The ADR-0009 invariant the layer order alone cannot express: ledger-conway sits above
# crypto-ffi-sodium, so nothing but the explicit prohibition stops this edge coming back.
native=$(mirror "$WORK/native")
printf '\ndependencies {\n    implementation(project(":crypto-ffi-sodium"))\n}\n' \
  >>"$native/ledger-conway/build.gradle.kts"
expect REJECT 'the ADR-0009 native-free ledger invariant still holds' "$native" \
  "R7 ledger-conway must not depend on 'crypto-ffi-sodium'"

printf -- '--------------------------------------------------------------------------------------\n'
if ((failures > 0)); then
  printf '✗ %d dependency-direction fixture(s) failed\n' "$failures" >&2
  exit 1
fi
printf '✓ dependency-direction gate: rejects every injected violation, passes the real graph\n'
