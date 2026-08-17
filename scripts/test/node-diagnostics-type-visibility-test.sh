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
# Fixtures for the node-diagnostics type-visibility gate.
#
# The gate exists because the published jar ships every `public` class, so a type nobody outside the
# module was meant to use is still bindable by an external consumer. A gate for that is worth nothing
# unless it FAILS when a new one appears — the predecessor it replaces audited a sample consumer and
# so could not fail for the reason it existed. Every case below therefore pins a rejection, and the
# accepting cases exist only to prove the rejections are not blanket.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
GATE="$ROOT/scripts/check-node-diagnostics-type-visibility.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

failures=0
D=com.zw3rk.bean.diagnostics
PKG=com/zw3rk/bean/diagnostics

# A minimal fake repository shaped like the real one: a git work tree with node-diagnostics sources, a
# node-app consumer, and the three manifests.
#   $1 name  $2 extra node-diagnostics sources ("relpath|declaration" per line)
#   $3 consumer body lines  $4 facades  $5 consumers manifest  $6 module-private manifest
fixture() {
  repo="$WORK/$1"
  rm -rf "$repo"
  mkdir -p "$repo/config/architecture" "$repo/node-app/src/main/java/x" \
    "$repo/node-diagnostics/src/main/java/$PKG/internal" \
    "$repo/node-diagnostics/src/main/java/$PKG/mithril"

  # The baseline module: one facade, one type node-app couples to, and one module-private helper that
  # a second package inside the module calls. That is the real shape in miniature.
  cat >"$repo/node-diagnostics/src/main/java/$PKG/UtxoDiagnostics.java" <<EOF
package $D;

public final class UtxoDiagnostics {
  void use() {
    com.zw3rk.bean.diagnostics.internal.Helper.read();
  }
}
EOF
  cat >"$repo/node-diagnostics/src/main/java/$PKG/mithril/Wire.java" <<EOF
package $D.mithril;

public final class Wire {}
EOF
  cat >"$repo/node-diagnostics/src/main/java/$PKG/internal/Helper.java" <<EOF
package $D.internal;

public final class Helper {
  static void read() {}
}
EOF

  while IFS= read -r spec; do
    [[ -n "$spec" ]] || continue
    path=${spec%%|*}
    declaration=${spec#*|}
    mkdir -p "$repo/node-diagnostics/src/main/java/$PKG/$(dirname "$path")"
    package=$D
    [[ "$(dirname "$path")" != "." ]] && package="$D.$(dirname "$path" | tr '/' '.')"
    {
      printf 'package %s;\n\n' "$package"
      printf '%s\n' "$declaration"
    } >"$repo/node-diagnostics/src/main/java/$PKG/$path"
  done <<<"${2:-}"

  {
    printf '%s\n' 'package x;'
    printf '%s\n' "import $D.UtxoDiagnostics;"
    printf '%s\n' "import $D.mithril.Wire;"
    printf 'class C { %s }\n' "${3:-}"
  } >"$repo/node-app/src/main/java/x/C.java"

  printf '%s\n' "$4" >"$repo/config/architecture/node-diagnostics-supported-api.txt"
  printf '%s\n' "$5" >"$repo/config/architecture/node-diagnostics-internal-consumers.txt"
  printf '%s\n' "$6" >"$repo/config/architecture/node-diagnostics-module-private-types.txt"
  git -C "$repo" init -q
  git -C "$repo" add -A
  printf '%s' "$repo"
}

expect() {
  want=$1
  what=$2
  repo=$3
  if "$GATE" "$repo" >"$WORK/out" 2>&1; then got=ACCEPT; else got=REJECT; fi
  if [ "$got" = "$want" ]; then
    printf 'ok    %-60s %s\n' "$what" "$got"
  else
    printf 'FAIL  %-60s wanted %s got %s\n' "$what" "$want" "$got"
    sed 's/^/        /' "$WORK/out"
    failures=$((failures + 1))
  fi
}

FACADES="$D.UtxoDiagnostics"
CONSUMERS="$D.UtxoDiagnostics
$D.mithril.Wire"
PRIVATES="$D.internal.Helper"

expect ACCEPT 'the declared surface is the real one' \
  "$(fixture agree '' '' "$FACADES" "$CONSUMERS" "$PRIVATES")"

# THE case this gate exists for. Someone adds a public class in a non-API package; it ships in the jar
# and an external consumer can bind to it. Nothing in the module even calls it from another package,
# so the modifier buys nothing at all.
expect REJECT 'a newly public internal class with no caller is rejected' \
  "$(fixture newlypublic "internal/SecretWiring.java|public final class SecretWiring {}" \
    '' "$FACADES" "$CONSUMERS" "$PRIVATES")"

# The same class with a genuine cross-package caller is still rejected while undeclared: Java forces
# the modifier, but the module has to say so out loud.
expect REJECT 'a public internal class with a caller must still be declared' \
  "$(fixture undeclaredprivate \
    "internal/SecretWiring.java|public final class SecretWiring {}
mithril/Caller.java|final class Caller { void go() { $D.internal.SecretWiring.class.getName(); } }" \
    '' "$FACADES" "$CONSUMERS" "$PRIVATES")"

# …and once declared, it passes. Being public becomes a recorded, reviewable fact.
expect ACCEPT 'a declared module-private class with a caller passes' \
  "$(fixture declaredprivate \
    "internal/SecretWiring.java|public final class SecretWiring {}
mithril/Caller.java|final class Caller { void go() { $D.internal.SecretWiring.class.getName(); } }" \
    '' "$FACADES" "$CONSUMERS" "$PRIVATES
$D.internal.SecretWiring")"

# A module-private entry whose only justification has gone: nothing outside its own package calls it,
# so it must lose the modifier rather than keep a stale exemption.
expect REJECT 'a module-private entry with no cross-package caller is rejected' \
  "$(fixture uselessprivate "internal/Lonely.java|public final class Lonely {}" \
    '' "$FACADES" "$CONSUMERS" "$PRIVATES
$D.internal.Lonely")"

# The headline property: `internal` must mean internal. A consumer outside the module reaching in is
# the exact drift that left this item open, and it fails whether or not the type is declared.
expect REJECT 'an outside consumer reaching into internal is rejected' \
  "$(fixture leak '' "Object o = $D.internal.Helper.class; " \
    "$FACADES" "$CONSUMERS" "$PRIVATES")"

# A type cannot be both "no consumer outside the module" and "node-app couples to it".
expect REJECT 'a type on both the private and the coupling list is rejected' \
  "$(fixture bothlists '' '' "$FACADES" "$CONSUMERS
$D.internal.Helper" "$PRIVATES")"

# A manifest may not vouch for a type that is not public — that is a stale entry describing nothing.
expect REJECT 'a declared surface type that is not public is rejected' \
  "$(fixture notpublic "mithril/Hidden.java|final class Hidden {}" \
    '' "$FACADES" "$CONSUMERS
$D.mithril.Hidden" "$PRIVATES")"

# A module-private entry naming a type that does not exist is rot, not a pass.
expect REJECT 'a module-private entry for a missing type is rejected' \
  "$(fixture missingprivate '' '' "$FACADES" "$CONSUMERS" "$PRIVATES
$D.internal.Vanished")"

# An empty facade allowlist must not read as "nothing is declared, so nothing is checked".
expect REJECT 'an empty facade allowlist cannot vouch for anything' \
  "$(fixture emptyfacades '' '' '# only a comment' "$CONSUMERS" "$PRIVATES")"

# Comments and blank lines are ignored, not treated as declarations.
expect ACCEPT 'comments and blanks are ignored' \
  "$(fixture comments '' '' "# a facade

$FACADES
" "$CONSUMERS" "# helpers

$PRIVATES
")"

# A nested member in the coupling manifest declares its top-level type's visibility, not a type of its
# own, so it must not be read as an undeclared or non-public entry.
expect ACCEPT 'a nested manifest entry folds to its top-level type' \
  "$(fixture nestedentry '' '' "$FACADES" "$CONSUMERS
$D.mithril.Wire.Inner" "$PRIVATES")"

if [ "$failures" -ne 0 ]; then
  printf '%s\n' "DIAGNOSTICS_TYPE_VISIBILITY_SELFTEST_FAILED ($failures case(s))" >&2
  exit 1
fi
printf '%s\n' 'PASS: node-diagnostics type-visibility fixtures'
