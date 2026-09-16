#!/usr/bin/env bash
# Rule 8 hygiene ratchet: main-source `System.out` / `System.err` call sites may only go DOWN.
#
# WHY A RATCHET AND NOT A BAN. Bean writes its operational log to stdout on purpose (ADR-0035's
# console logger, the `📊 mem:` soak line, the CLI mains under node-app that ARE a command-line
# program). A flat ban would be wrong and would simply be switched off. What is actually harmful is
# the drift: a direct `System.out.println` in library code is an untestable, unroutable,
# unstructured sink that bypasses `System.Logger` / the injected `Consumer<String>` seam the rest of
# the tree uses, and nothing stopped the count from creeping up one debug line at a time. This gate
# freezes the count at a committed number and fails when it is exceeded, so the only direction is
# down. Removing sites is always allowed; run with `--update` to ratchet the baseline after you do.
#
# WHAT IS COUNTED. Occurrences of the member-access forms `System.out.` and `System.err.` in the
# tracked main Java sources — `System.out.println(x)`, `System.err.printf(...)`, `System.out.flush()`.
# Two nearby spellings are deliberately NOT counted:
#   * the method-reference form (`System.out::println`, `System.err::println`) — that is a sink being
#     PASSED IN to a seam that takes a `Consumer<String>`, which is the migration target this gate
#     wants more of, not less;
#   * javadoc mentions (`{@code System.err}`) — prose, not a call site.
# Both spellings lack the trailing `.`, which is why the pattern carries one. The consequence worth
# knowing: rewriting a call site into a method reference lowers the number without removing the
# write. That is a pointless way to game a gate nobody is scored on, and the review that sees the
# diff will see it; it is called out here so the number is not mistaken for "stdout writes".
#
# Test sources are out of scope: a test printing to stdout is how a test reports, and test code is
# not what ships.
set -euo pipefail

cd "$(dirname "$0")/.."

BASELINE_FILE="config/stdio-println-baseline.txt"
PATTERN='System\.(out|err)\.'

update=0
case "${1:-}" in
  --update) update=1 ;;
  "") : ;;
  *) echo "usage: $(basename "$0") [--update]" >&2; exit 2 ;;
esac

# Tracked files only, via `git ls-files` rather than a filesystem walk — the same discipline as
# scripts/check-native-access.sh, for the same reasons: a raw walk descends into nested linked
# worktrees under .claude/worktrees/<branch>/ and would count THEIR sources too, and an unquoted
# glob that matches nothing expands to the literal pattern string, which grep then fails to open
# with `2>/dev/null` swallowing the failure. Capturing the command into a variable (not running it
# inside a `< <(...)` process substitution, whose exit status `set -e` never inspects) means a real
# git failure aborts here instead of reporting a count of zero — which would look like a clean pass.
# The pathspec is '*/src/main/java/*.java', NOT '*/src/main/java/**/*.java'. In git's wildmatch a
# plain `*` already crosses `/`, whereas the `**/` form requires at least one directory between
# `java/` and the file — so the `**` spelling silently SKIPS any main source in the default
# package. Today every main source sits in a package, so both spellings select the same 791
# files and the same count; the `*` spelling is used so that stays true if one ever does not.
if ! sources=$(git ls-files '*/src/main/java/*.java'); then
  echo "✗ git ls-files failed while collecting main Java sources" >&2
  exit 1
fi
if [ -z "$sources" ]; then
  echo "✗ no tracked main Java sources found — the scan did not run (fail-closed)" >&2
  exit 1
fi

# `|| true` is load-bearing, not defensive noise. When the count reaches ZERO — the state this
# whole gate is driving towards — grep exits 1, xargs turns that into 123, and under the
# `set -o pipefail` above the command substitution fails, so `set -e` would kill the script
# with no output at all on the one run that should be the celebration. `wc -l` has already
# written "0" to the captured stdout by then, so swallowing the status loses nothing; the two
# failure modes that matter (a broken git, an empty source list) are checked explicitly above,
# and the numeric guard below catches anything else.
count=$(printf '%s\n' "$sources" | xargs grep -o -E "$PATTERN" 2>/dev/null | wc -l | tr -d '[:space:]' || true)
if ! printf '%s' "$count" | grep -qE '^[0-9]+$'; then
  echo "✗ could not count call sites (got: '$count')" >&2
  exit 1
fi

# The baseline file allows `#` comments and blank lines so it can explain itself; the first
# remaining line is the number.
if [ ! -f "$BASELINE_FILE" ]; then
  echo "✗ missing baseline $BASELINE_FILE" >&2
  exit 1
fi
baseline=$(grep -v -E '^[[:space:]]*(#|$)' "$BASELINE_FILE" | head -1 | tr -d '[:space:]')
if ! printf '%s' "$baseline" | grep -qE '^[0-9]+$'; then
  echo "✗ baseline $BASELINE_FILE does not hold a non-negative integer (read: '$baseline')" >&2
  exit 1
fi

per_module() {
  printf '%s\n' "$sources" | xargs grep -o -E "$PATTERN" 2>/dev/null \
    | awk -F: '{print $1}' | awk -F/ '{print $1}' | sort | uniq -c | sort -rn | sed 's/^/    /' || true
}

if [ "$count" -gt "$baseline" ]; then
  echo "✗ System.out/System.err in main sources went UP: $count (baseline $baseline, +$((count - baseline)))"
  echo "  This gate only ratchets down. Route the new output through System.Logger or an injected"
  echo "  Consumer<String> sink instead of writing to stdout directly. Current distribution:"
  per_module
  echo "  If the increase is genuinely justified, raise $BASELINE_FILE in the same commit and say why."
  exit 1
fi

if [ "$count" -lt "$baseline" ]; then
  if [ "$update" -eq 1 ]; then
    tmp=$(mktemp "${TMPDIR:-/tmp}/println-baseline.XXXXXX")
    # Keep the file's explanatory header; replace only the number.
    awk -v n="$count" 'BEGIN{done=0}
      /^[[:space:]]*(#|$)/ { print; next }
      { if (!done) { print n; done=1 } else { print } }' "$BASELINE_FILE" >"$tmp"
    mv "$tmp" "$BASELINE_FILE"
    echo "✓ ratcheted $BASELINE_FILE down: $baseline → $count"
    exit 0
  fi
  echo "✓ System.out/System.err in main sources: $count (baseline $baseline, -$((baseline - count)))"
  echo "  Below the baseline — ratchet it with: scripts/check-println-trend.sh --update"
  exit 0
fi

if [ "$update" -eq 1 ]; then
  echo "✓ nothing to ratchet: already at the baseline ($count)"
  exit 0
fi
echo "✓ System.out/System.err in main sources: $count (at baseline, may only go down)"
