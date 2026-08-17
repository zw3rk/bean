#!/usr/bin/env bash
# Enforce the deliberately small, supported node-diagnostics facade surface.
set -euo pipefail

EMIT_SYMBOL_CLOSURE=0
if [[ "${1:-}" == "--emit-symbol-closure" ]]; then
  EMIT_SYMBOL_CLOSURE=1
  shift
fi
if (($# > 1)); then
  printf 'usage: scripts/check-node-diagnostics-supported-api.sh [--emit-symbol-closure] [REPOSITORY]\n' >&2
  exit 2
fi

if (($#)); then
  ROOT=$(cd "$1" && pwd -P)
else
  ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
fi

ALLOWLIST="$ROOT/config/architecture/node-diagnostics-supported-api.txt"
FACADE_DIR="$ROOT/node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics"
FIXTURE="$ROOT/architecture-tests/external-consumer-node-diagnostics"

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -f "$ALLOWLIST" ]] || fail "missing supported API allowlist: $ALLOWLIST"
[[ -d "$FACADE_DIR" ]] || fail "missing diagnostics facade directory: $FACADE_DIR"
[[ -f "$FIXTURE/build.gradle.kts" ]] || fail "missing external consumer build"
consumer=$(
  find "$FIXTURE/src/main/java" -type f -name '*.java' -print 2>/dev/null | sort
)
[[ -n "$consumer" ]] || fail "missing external consumer source"

if grep -Ev \
  '^com[.]zw3rk[.]bean[.]diagnostics[.][A-Z][A-Za-z0-9]*$' \
  "$ALLOWLIST" | grep -q .; then
  fail "allowlist may contain only direct diagnostics facade types"
fi
if ! LC_ALL=C sort -cu "$ALLOWLIST"; then
  fail "supported API allowlist must be unique and byte-sorted"
fi

declared=$(
  find "$FACADE_DIR" -maxdepth 1 -type f -name '*.java' -print \
    | sort \
    | while IFS= read -r source; do
        if grep -Eq '^public (final )?(class|record|enum|interface) ' "$source"; then
          leaf=${source##*/}
          printf 'com.zw3rk.bean.diagnostics.%s\n' "${leaf%.java}"
        fi
      done
)
allowlisted=$(cat "$ALLOWLIST")
[[ "$declared" == "$allowlisted" ]] \
  || fail "direct public facades differ from the supported API allowlist"

symbol_closure=$(
  {
    printf '%s\n' "$allowlisted"
    while IFS= read -r facade; do
      source="$FACADE_DIR/${facade##*.}.java"
      awk -v facade="$facade" '
        /^  public (final )?(class|record|enum|interface) [A-Z][A-Za-z0-9]*/ {
          name = $0
          sub(/^  public (final )?(class|record|enum|interface) /, "", name)
          sub(/[^A-Za-z0-9].*$/, "", name)
          print facade "." name
        }
      ' "$source"
    done <<<"$allowlisted"
  } | LC_ALL=C sort -u
)
if ((EMIT_SYMBOL_CLOSURE)); then
  printf '%s\n' "$symbol_closure"
  exit 0
fi

imports=$(
  grep -R -hE '^import com[.]zw3rk[.]bean[.]diagnostics[.]' \
    "$FIXTURE/src/main/java" \
    | sed -E 's/^import ([^;]+);$/\1/' \
    | LC_ALL=C sort -u
)
[[ "$imports" == "$allowlisted" ]] \
  || fail "external consumer imports a type outside the supported API allowlist"

dependency_lines=$(
  grep -E '^[[:space:]]*implementation[(]".*"([)])[[:space:]]*$' \
    "$FIXTURE/build.gradle.kts" || true
)
[[ $(printf '%s\n' "$dependency_lines" | grep -c .) -eq 1 ]] \
  || fail "external consumer must declare exactly one direct dependency"
[[ "$dependency_lines" == *':node-diagnostics:'* ]] \
  || fail "external consumer's sole dependency must be node-diagnostics"

# Any subpackage is out of bounds, named by shape rather than by a list. Enumerating the packages
# (checkpoint|internal|mithril) meant that adding one — as the json/phase2/snapshot split did — made it
# reachable by an external consumer with no gate objecting. A lower-case segment after `diagnostics.`
# is a package by Java convention; the supported facades are types, so they start upper-case.
if grep -R -nH -E \
  'com[.]zw3rk[.]bean[.]diagnostics[.][a-z][A-Za-z0-9_]*([.]|;)' \
  "$FIXTURE/src" 2>/dev/null; then
  fail "external consumer reaches a diagnostics subpackage; only the facade package is supported"
fi

printf 'PASS: node-diagnostics supported API allowlist and consumer policy\n'
