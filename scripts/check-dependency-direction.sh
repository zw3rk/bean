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
# ADR-0009 dependency-direction gate.
#
# ADR-0009 states the module direction is "enforced at the build graph". Between split commit
# ee45c36b1 — which deleted the 1173-line checker, its test, and config/architecture/module-layers.tsv
# along with the 29-project tree — and this file, that sentence described nothing. This is the
# replacement, sized for the 18 modules settings.gradle.kts actually includes.
#
# It names no project. The publication split comes from config/architecture/zw3rk-artifact-family.tsv,
# the project set from settings.gradle.kts, and the layers from
# config/architecture/module-layers.tsv, whose `publication` column is diffed against the family
# table in both directions so the two cannot drift. Adding a module therefore means editing data,
# never this script — the failure mode that let the old hard-coded 29-project list rot.
#
# What it proves about the real build files:
#
#   R1  every project in settings.gradle.kts has exactly one layer row, and vice versa
#   R2  layer rows and the artifact-family table agree on who is published, both directions
#   R3  every project(":x") target is a project that exists
#   R4  every direct PRODUCTION edge descends strictly: layer(from) > layer(to)
#   R5  no published family module depends on a local-only module in production scope
#   R6  a `platform` project declares no project edges at all
#   R7  no edge, in any scope, hits a target the layer table forbids (ADR-0008/0009 native-free)
#   R8  the combined production+test graph is acyclic
#   R9  a bare project(":x") reference in a build script is also a declared dependency
#
# Usage: scripts/check-dependency-direction.sh [--print-edges] [REPOSITORY]
set -euo pipefail

PRINT_EDGES=0
ROOT=
while (($#)); do
  case "$1" in
    --print-edges) PRINT_EDGES=1 ;;
    -h|--help)
      printf 'usage: scripts/check-dependency-direction.sh [--print-edges] [REPOSITORY]\n'
      exit 0
      ;;
    -*)
      printf 'unknown option: %s\n' "$1" >&2
      exit 2
      ;;
    *)
      [[ -z "$ROOT" ]] || {
        printf 'only one repository argument is allowed\n' >&2
        exit 2
      }
      ROOT=$1
      ;;
  esac
  shift
done
if [[ -n "$ROOT" ]]; then
  ROOT=$(cd "$ROOT" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi

SETTINGS="$ROOT/settings.gradle.kts"
FAMILY="$ROOT/config/architecture/zw3rk-artifact-family.tsv"
LAYERS="$ROOT/config/architecture/module-layers.tsv"

fail() {
  printf 'DEPENDENCY_DIRECTION_FAILED: %s\n' "$1" >&2
  exit 1
}

for authority in "$SETTINGS" "$FAMILY" "$LAYERS"; do
  [[ -f "$authority" && ! -L "$authority" ]] \
    || fail "missing authoritative input: ${authority#"$ROOT"/}"
done

# --- the project set, from settings.gradle.kts ---------------------------------------------------
# Comments are stripped first so prose naming a project cannot become one. Derived rather than
# re-listed here: a second copy of the module list is the thing this gate exists to prevent.
projects=$(perl -0777 -ne '
  s{/\*.*?\*/}{}gs;
  s{//[^\n]*}{}g;
  while (/\binclude\s*\(([^)]*)\)/gs) {
    my $body = $1;
    while ($body =~ /"([^"]+)"/g) { print "$1\n"; }
  }
' "$SETTINGS" | sort -u)
[[ -n "$projects" ]] || fail "settings.gradle.kts declares no projects; refusing a vacuous pass"

declare -A IS_PROJECT=()
while IFS= read -r p; do
  [[ -n "$p" ]] || continue
  [[ "$p" =~ ^[a-z][a-z0-9-]*$ ]] || fail "settings.gradle.kts: implausible project name: $p"
  IS_PROJECT[$p]=1
done <<<"$projects"

# --- the publication split, from the artifact-family table ---------------------------------------
declare -A FAMILY_KIND=()
line_number=1
header_seen=0
while IFS= read -r line || [[ -n "$line" ]]; do
  ((line_number += 1))
  [[ -n "$line" ]] || continue
  if ((header_seen == 0)); then
    header_seen=1
    continue
  fi
  # shellcheck disable=SC2034  # `artifact` is read to consume the column, not used
  IFS=$'\t' read -r project artifact kind status basis extra <<<"$line"
  [[ -z "${extra:-}" && -n "${basis:-}" ]] \
    || fail "$FAMILY:$line_number: expected 5 tab-separated fields"
  [[ "$status" == "accepted" ]] || fail "$FAMILY:$line_number: unexpected status: $status"
  FAMILY_KIND[$project]=$kind
done <"$FAMILY"
((${#FAMILY_KIND[@]} > 0)) || fail "$FAMILY parsed to no rows; refusing a vacuous pass"

# --- the layers ----------------------------------------------------------------------------------
declare -A LAYER=()
declare -A PUBLICATION=()
declare -A FORBIDDEN=()
previous=
line_number=0
header_seen=0
while IFS= read -r line || [[ -n "$line" ]]; do
  ((line_number += 1))
  [[ "$line" == \#* ]] && continue
  [[ -n "$line" ]] || continue
  if ((header_seen == 0)); then
    [[ "$line" == $'project\tlayer\ttarget_owner\tpublication\tforbidden_targets\tbasis' ]] \
      || fail "$LAYERS:$line_number: unexpected header: $line"
    header_seen=1
    continue
  fi
  IFS=$'\t' read -r project layer owner publication forbidden basis extra <<<"$line"
  [[ -z "${extra:-}" && -n "${basis:-}" ]] \
    || fail "$LAYERS:$line_number: expected 6 tab-separated fields"
  [[ "$owner" == "zw3rk" ]] \
    || fail "$LAYERS:$line_number: retained modules are zw3rk-owned; got target_owner=$owner"
  [[ "$project" =~ ^[a-z][a-z0-9-]*$ ]] || fail "$LAYERS:$line_number: invalid project: $project"
  [[ "$layer" =~ ^(0|[1-9][0-9]*)$ ]] || fail "$LAYERS:$line_number: invalid layer: $layer"
  [[ "$publication" == "family" || "$publication" == "local-only" ]] \
    || fail "$LAYERS:$line_number: invalid publication: $publication"
  [[ -z "$previous" || "$previous" < "$project" ]] \
    || fail "$LAYERS:$line_number: rows are not strictly sorted and unique ($project)"
  previous=$project
  LAYER[$project]=$layer
  PUBLICATION[$project]=$publication
  FORBIDDEN[$project]=$forbidden
done <"$LAYERS"
((header_seen == 1)) || fail "$LAYERS: header row missing"

status=0
report() {
  printf '  %s\n' "$1" >&2
  status=1
}

# --- R1 / R2: the three authorities describe the same modules ------------------------------------
for p in "${!IS_PROJECT[@]}"; do
  [[ -n "${LAYER[$p]:-}" ]] \
    || report "R1 settings.gradle.kts includes '$p' but ${LAYERS#"$ROOT"/} gives it no layer"
done
for p in "${!LAYER[@]}"; do
  [[ -n "${IS_PROJECT[$p]:-}" ]] \
    || report "R1 ${LAYERS#"$ROOT"/} has a layer for '$p', which settings.gradle.kts does not include"
done
for p in "${!FAMILY_KIND[@]}"; do
  if [[ -z "${IS_PROJECT[$p]:-}" ]]; then
    report "R2 artifact family accepts '$p', which settings.gradle.kts does not include"
    continue
  fi
  [[ "${PUBLICATION[$p]:-}" == "family" ]] \
    || report "R2 artifact family accepts '$p' but its layer row says '${PUBLICATION[$p]:-<none>}'"
done
for p in "${!PUBLICATION[@]}"; do
  [[ "${PUBLICATION[$p]}" == "family" ]] || continue
  [[ -n "${FAMILY_KIND[$p]:-}" ]] \
    || report "R2 layer row claims '$p' is published, but the artifact family has no such row"
done

# --- the real edges, from each module's build.gradle.kts -----------------------------------------
# Emits "<configuration>\t<target>" per project(":x") occurrence; "-" when the reference is bare
# (not the argument of a dependency configuration), which R9 then holds to a declared dependency.
read_edges() {
  perl -0777 -ne '
    s{/\*.*?\*/}{}gs;
    s{//[^\n]*}{}g;
    my $source = $_;
    while ($source =~ /project\s*\(\s*"(:[A-Za-z0-9._-]+)"/g) {
      my $target = $1;
      my $before = substr($source, 0, $-[0]);
      my $configuration = "-";
      if ($before =~ /(?:"([A-Za-z][A-Za-z0-9]*)"|([A-Za-z][A-Za-z0-9]*))\s*\(\s*$/) {
        $configuration = defined $1 ? $1 : $2;
      }
      print "$configuration\t$target\n";
    }
  ' "$1"
}

edge_count=0
production_count=0
test_count=0
declare -A DECLARED=()   # "from>to" for any scope, used by R9
graph_edges=()           # "from to" for the R8 cycle scan

for from in $(printf '%s\n' "${!IS_PROJECT[@]}" | sort); do
  build="$ROOT/$from/build.gradle.kts"
  [[ -f "$build" ]] || {
    report "R1 project '$from' has no build.gradle.kts"
    continue
  }
  while IFS=$'\t' read -r configuration target; do
    [[ -n "$configuration" ]] || continue
    to=${target#:}
    ((edge_count += 1))

    if [[ -z "${IS_PROJECT[$to]:-}" ]]; then
      report "R3 $from/build.gradle.kts depends on project '$to', which settings.gradle.kts does not include"
      continue
    fi

    if [[ "$configuration" == "-" ]]; then
      # Recorded, verified after the loop: the declaration may appear later in the same file.
      DECLARED["$from>$to>bare"]=1
      continue
    fi
    DECLARED["$from>$to"]=1
    graph_edges+=("$from $to")

    scope='production'
    case "$configuration" in *[Tt]est*) scope='test' ;; esac
    if [[ "$scope" == "test" ]]; then
      ((test_count += 1))
    else
      ((production_count += 1))
    fi

    # R6 — a constraint platform ships no code and must couple to nothing.
    if [[ "${FAMILY_KIND[$from]:-}" == "platform" ]]; then
      report "R6 platform project '$from' declares a project edge to '$to' ($configuration)"
    fi

    # R7 — an ADR-named prohibition outranks the layer order, in every scope.
    if [[ "${FORBIDDEN[$from]:--}" != "-" ]]; then
      while IFS= read -r banned; do
        [[ -n "$banned" ]] || continue
        [[ "$banned" == "$to" ]] || continue
        report "R7 $from must not depend on '$to' (${LAYERS#"$ROOT"/} forbids it; basis ${FORBIDDEN[$from]}) [$configuration]"
      done < <(printf '%s\n' "${FORBIDDEN[$from]}" | tr ',' '\n')
    fi

    [[ "$scope" == "production" ]] || continue

    # R4 — the direction itself.
    if ((${LAYER[$from]} <= ${LAYER[$to]})); then
      report "R4 upward or lateral production edge: $from (layer ${LAYER[$from]}) -> $to (layer ${LAYER[$to]}) via $configuration"
    fi

    # R5 — a published artifact may not drag an unpublished module into its runtime closure.
    if [[ "${PUBLICATION[$from]}" == "family" && "${PUBLICATION[$to]}" == "local-only" ]]; then
      report "R5 published module '$from' has a production dependency on local-only '$to' ($configuration)"
    fi
  done < <(read_edges "$build")
done

# --- R9: a bare project(":x") is a real coupling; it must also be declared ------------------------
for key in "${!DECLARED[@]}"; do
  [[ "$key" == *">bare" ]] || continue
  pair=${key%">bare"}
  [[ -n "${DECLARED[$pair]:-}" ]] \
    || report "R9 ${pair%%>*}/build.gradle.kts references project ':${pair##*>}' without declaring a dependency on it"
done

# --- R8: no cycles, counting test edges too -------------------------------------------------------
# Kahn's algorithm over the combined graph. Test edges are exempt from the layer order (storage's
# tests use testkit, which is above it) but a cycle there would still deadlock the build.
if ((${#graph_edges[@]} > 0)); then
  cycle=$(printf '%s\n' "${graph_edges[@]}" | sort -u | tsort >/dev/null 2>&1 || printf 'cycle\n')
  if [[ -n "$cycle" ]]; then
    report "R8 the combined production+test project graph has a cycle:"
    printf '%s\n' "${graph_edges[@]}" | sort -u | tsort 2>&1 >/dev/null | sed 's/^/      /' >&2
  fi
fi

if ((PRINT_EDGES == 1)); then
  printf '%s\n' "${graph_edges[@]}" | sort -u
fi

if ((status != 0)); then
  fail "the declared module graph violates ADR-0009 dependency direction"
fi

printf 'PASS: dependency direction (%s projects, %s edges: %s production, %s test) — ADR-0009\n' \
  "${#IS_PROJECT[@]}" "$edge_count" "$production_count" "$test_count"
