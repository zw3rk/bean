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
# Assert the STRUCTURE of the node-diagnostics published surface, not just a manifest diff.
#
# The manifest gates next door answer "does the declared coupling match the real coupling". They
# cannot answer the question that made the API boundary an open item: the published jar ships every
# `public` class, so a type nobody outside this module was ever meant to use is still bindable by an
# external consumer, and no amount of package naming detects it. This gate makes every `public` type
# in the module account for itself:
#
#   V1  A `public` top-level type must appear in one of the three manifests — the external facade
#       allowlist, the node-app coupling manifest, or the module-private list. A `public` type in
#       none of them has no stated consumer and must become package-private.
#   V2  The module-private list is exact: each entry must be `public`, must have a caller in another
#       package of this module (else the modifier buys nothing), and must have NO reference from
#       outside the module (else it is API wearing the wrong label).
#   V3  A type declared in the external or node-app manifests must actually be `public`, and must not
#       also sit on the module-private list. The three lists state different things about a type.
#   V4  Nothing outside node-diagnostics may name `…diagnostics.internal.` at all. That is what makes
#       the package name a fact rather than a wish.
#
# Usage: scripts/check-node-diagnostics-type-visibility.sh [REPOSITORY]
set -euo pipefail

if (($# > 1)); then
  printf 'usage: scripts/check-node-diagnostics-type-visibility.sh [REPOSITORY]\n' >&2
  exit 2
fi

if (($#)); then
  ROOT=$(cd "$1" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi

MODULE="node-diagnostics"
MAIN="$ROOT/$MODULE/src/main/java"
PREFIX="com.zw3rk.bean.diagnostics"
FACADES="$ROOT/config/architecture/node-diagnostics-supported-api.txt"
CONSUMERS="$ROOT/config/architecture/node-diagnostics-internal-consumers.txt"
PRIVATES="$ROOT/config/architecture/node-diagnostics-module-private-types.txt"

fail() {
  printf 'DIAGNOSTICS_TYPE_VISIBILITY_FAILED: %s\n' "$1" >&2
  exit 1
}

[[ -d "$MAIN" ]] || fail "module sources missing: $MODULE/src/main/java"
for manifest in "$FACADES" "$CONSUMERS" "$PRIVATES"; do
  [[ -f "$manifest" ]] || fail "manifest missing: ${manifest#"$ROOT"/}"
done

# Strip comments and blanks. A manifest that parses to nothing is never a vacuous pass: an empty
# facade or consumer list would make V1 reject everything, and an empty module-private list is only
# legitimate when the module genuinely has no such type, which V1 then proves.
read_manifest() {
  sed -e 's/#.*$//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e '/^$/d' "$1" | sort -u
}

# A manifest may name a nested member (`…SnapshotUtxoStores.RawBaseFactory`). Visibility is declared
# on the top-level type, so fold every entry down to it: keep segments up to and including the first
# one that starts with an upper-case letter.
top_level() {
  sed -E 's/^(([a-z][A-Za-z0-9_]*\.)*[A-Z][A-Za-z0-9_]*).*$/\1/'
}

facades=$(read_manifest "$FACADES")
consumers=$(read_manifest "$CONSUMERS" | top_level | sort -u)
privates=$(read_manifest "$PRIVATES")
[[ -n "$facades" ]] || fail "facade allowlist declares nothing"
[[ -n "$consumers" ]] || fail "node-app coupling manifest declares nothing"

# Enumerate the module's top-level types and their visibility straight from the sources. The file's
# path gives the package, so a type cannot hide by disagreeing with its directory.
public_types=""
package_private_types=""
while IFS= read -r source; do
  relative=${source#"$MAIN"/}
  package=$(dirname "$relative" | tr '/' '.')
  name=$(basename "$source" .java)
  [[ "$name" == "package-info" ]] && continue
  if grep -Eq "^public ([a-z]+ )*(class|record|enum|interface) $name\b" "$source"; then
    public_types+="$package.$name"$'\n'
  else
    package_private_types+="$package.$name"$'\n'
  fi
done < <(find "$MAIN" -type f -name '*.java' | sort)

public_types=$(printf '%s' "$public_types" | sed '/^$/d' | sort -u)
package_private_types=$(printf '%s' "$package_private_types" | sed '/^$/d' | sort -u)
[[ -n "$public_types" ]] || fail "found no public types under $MODULE — refusing to pass vacuously"

# Every reference to this module from anywhere else in the repository, as fully-qualified names. Only
# tracked files, so untracked scratch or another agent's worktree cannot change the verdict.
if ! outside=$(cd "$ROOT" && git ls-files '*.java' ":!$MODULE" 2>/dev/null); then
  fail "git ls-files failed — cannot enumerate consumers outside $MODULE"
fi
external_refs=""
if [[ -n "$outside" ]]; then
  external_refs=$(cd "$ROOT" && printf '%s\n' "$outside" | tr '\n' '\0' \
    | xargs -0 grep -ho -E "\b${PREFIX//./\\.}(\.[A-Za-z0-9_]+)+" 2>/dev/null \
    | top_level | sort -u || true)
fi

status=0
note() {
  printf '%s\n' "$1" >&2
  shift
  printf '  %s\n' "$@" >&2
  status=1
}

# ---- V1: every public type has a stated consumer -----------------------------------------------
undeclared=$(comm -23 <(printf '%s\n' "$public_types") \
  <(printf '%s\n%s\n%s\n' "$facades" "$consumers" "$privates" | sed '/^$/d' | sort -u) || true)
if [[ -n "$undeclared" ]]; then
  note "public types with no declared consumer:" $undeclared
  printf '%s\n' \
    "Make them package-private, or declare why they are public in one of:" \
    "  config/architecture/node-diagnostics-supported-api.txt        (external facade)" \
    "  config/architecture/node-diagnostics-internal-consumers.txt   (node-app couples to it)" \
    "  config/architecture/node-diagnostics-module-private-types.txt (same-module, other package)" >&2
fi

# ---- V2: the module-private list is exact ------------------------------------------------------
while IFS= read -r type; do
  [[ -n "$type" ]] || continue
  if ! printf '%s\n' "$public_types" | grep -Fxq "$type"; then
    if printf '%s\n' "$package_private_types" | grep -Fxq "$type"; then
      note "declared module-private but already package-private:" "$type" \
        "Drop the entry; the list is only for types Java forces to be public."
    else
      note "declared module-private but not found in $MODULE main sources:" "$type"
    fi
    continue
  fi
  package=${type%.*}
  name=${type##*.}
  callers=$(grep -rl "\b$name\b" --include='*.java' "$MAIN" | while IFS= read -r other; do
    other_package=$(dirname "${other#"$MAIN"/}" | tr '/' '.')
    if [[ "$other_package" != "$package" ]]; then printf '%s\n' "$other_package"; fi
  done | sort -u)
  if [[ -z "$callers" ]]; then
    note "declared module-private but no other package in $MODULE references it:" "$type" \
      "Nothing needs the modifier — make it package-private."
  fi
  if printf '%s\n' "$external_refs" | grep -Fxq "$type"; then
    note "declared module-private but referenced from outside $MODULE:" "$type" \
      "It is real API: move it to a package that says so and declare it in the coupling manifest."
  fi
done < <(printf '%s\n' "$privates")

# ---- V3: the lists disagree about no type ------------------------------------------------------
overlap=$(comm -12 <(printf '%s\n' "$privates" | sed '/^$/d') \
  <(printf '%s\n%s\n' "$facades" "$consumers" | sed '/^$/d' | sort -u) || true)
if [[ -n "$overlap" ]]; then
  note "declared both module-private and externally consumed:" $overlap \
    "A type cannot have no consumer outside the module and also be one."
fi
declared_public=$(printf '%s\n%s\n' "$facades" "$consumers" | sed '/^$/d' | sort -u \
  | grep -F "$PREFIX." || true)
not_public=$(comm -12 <(printf '%s\n' "$declared_public") \
  <(printf '%s\n' "$package_private_types") || true)
if [[ -n "$not_public" ]]; then
  note "declared as consumable surface but not public:" $not_public
fi

# ---- V4: `internal` means internal -------------------------------------------------------------
internal_leaks=$(printf '%s\n' "$external_refs" | grep -F "$PREFIX.internal." || true)
if [[ -n "$internal_leaks" ]]; then
  note "referenced from outside $MODULE despite living in an \`internal\` package:" $internal_leaks \
    "Promote the type into a package that names what it is, or drop the dependency."
fi

[[ $status -eq 0 ]] || fail "the published type surface is not the declared one"

printf 'PASS: node-diagnostics type visibility (%s public types: %s facade, %s node-app, %s module-private)\n' \
  "$(printf '%s\n' "$public_types" | grep -c .)" \
  "$(printf '%s\n' "$facades" | grep -c .)" \
  "$(comm -12 <(printf '%s\n' "$public_types") <(printf '%s\n' "$consumers") | grep -c . || true)" \
  "$(printf '%s\n' "$privates" | grep -c . || true)"
