#!/usr/bin/env bash
# Hygiene ratchet: `cardano.bean.*` tunables read in main sources but absent from the
# system-properties audit may only go DOWN.
#
# WHY A RATCHET AND NOT A BAN. Every one of these keys is a `-D` an operator can set, so the set of
# them IS an operational interface — and an undocumented one is a flag nobody but its author can
# use, or safely change. A flat "document everything" rule would fail on day one against 88 existing
# keys and be switched off within a week. What is actually harmful is the drift: the audit
# (lode/research/multi-network/system-properties.md) tabulated 96 bean-prefixed keys on 2026-08-30
# and the tree carries substantially more now, overwhelmingly `cardano.bean.leios.*`, added a flag
# at a time with nothing noticing. This gate freezes the undocumented count and fails when it grows,
# so the only direction is down. Documenting keys is always allowed; `--update` ratchets after you do.
#
# WHY THIS AND NOT `NodeConfig` ACCESSORS. The hardening plan's T10 proposed absorbing these reads
# into typed NodeConfig accessors. That was investigated and declined on evidence: NodeConfig lives
# in node-app, which the other modules do not depend on, so 71 of the sites cannot reference it
# without inverting the module graph; the audit itself rules the (ii)-class keys out of scope as an
# ops-interface change; and only five keys are read at more than one site, of which the one that
# differs — `cardano.bean.phase2.enforce`, posture-driven in FullNodeMain, always-on in Mempool —
# differs DELIBERATELY, so consolidating it would change live producer behaviour. The real decay was
# never the read style; it was that the surface grows undocumented. This gate is aimed at that.
#
# WHAT IS COUNTED. Distinct `cardano.bean.*` keys appearing as a double-quoted string literal in a
# tracked main Java source, minus those appearing anywhere in the audit document. Test and
# integrationTest sources are out of scope: a property a test sets to drive a fixture is not an
# operator-facing flag. A key built by concatenation is not seen by this gate and is not meant to be
# — the literal spelling is what an operator types on a command line.
set -euo pipefail

cd "$(dirname "$0")/.."

BASELINE_FILE="config/config-key-docs-baseline.txt"
AUDIT_FILE="lode/research/multi-network/system-properties.md"
KEY_PATTERN='"cardano\.bean\.[a-zA-Z0-9_.]+"'

update=0
case "${1:-}" in
  --update) update=1 ;;
  "") : ;;
  *) echo "usage: $(basename "$0") [--update]" >&2; exit 2 ;;
esac

if [ ! -f "$AUDIT_FILE" ]; then
  echo "✗ missing audit $AUDIT_FILE — the gate cannot tell documented from undocumented" >&2
  exit 1
fi

# Tracked files only, via `git ls-files` — same discipline as check-println-trend.sh: a filesystem
# walk descends into nested worktrees under .claude/worktrees/ and would scan THEIR sources too.
# The pathspec uses a plain `*`, which crosses `/` in git's wildmatch, rather than `**/`, which
# would silently skip a main source in the default package.
if ! sources=$(git ls-files '*/src/main/java/*.java'); then
  echo "✗ git ls-files failed while collecting main Java sources" >&2
  exit 1
fi
if [ -z "$sources" ]; then
  echo "✗ no tracked main Java sources found — the scan did not run (fail-closed)" >&2
  exit 1
fi

live=$(printf '%s\n' "$sources" | xargs grep -ho -E "$KEY_PATTERN" 2>/dev/null | tr -d '"' | sort -u || true)
if [ -z "$live" ]; then
  echo "✗ found no cardano.bean.* keys at all — the scan did not run (fail-closed)" >&2
  exit 1
fi
documented=$(grep -o -E 'cardano\.bean\.[a-zA-Z0-9_.]+' "$AUDIT_FILE" | sort -u || true)
undocumented=$(comm -23 <(printf '%s\n' "$live") <(printf '%s\n' "$documented") || true)
count=$(printf '%s' "$undocumented" | grep -c . || true)
if ! printf '%s' "$count" | grep -qE '^[0-9]+$'; then
  echo "✗ could not count undocumented keys (got: '$count')" >&2
  exit 1
fi

if [ ! -f "$BASELINE_FILE" ]; then
  echo "✗ missing baseline $BASELINE_FILE" >&2
  exit 1
fi
baseline=$(grep -v -E '^[[:space:]]*(#|$)' "$BASELINE_FILE" | head -1 | tr -d '[:space:]')
if ! printf '%s' "$baseline" | grep -qE '^[0-9]+$'; then
  echo "✗ baseline $BASELINE_FILE does not hold a non-negative integer (read: '$baseline')" >&2
  exit 1
fi

if [ "$count" -gt "$baseline" ]; then
  echo "✗ undocumented cardano.bean.* keys went UP: $count (baseline $baseline, +$((count - baseline)))"
  echo "  Every one of these is a -D an operator can set. Add a row to $AUDIT_FILE"
  echo "  naming the key, its read site, its freeze class and its category. New keys since baseline:"
  printf '%s\n' "$undocumented" | sed 's/^/    /' | head -40
  echo "  If a key is genuinely internal and must not be documented, say so in the audit anyway —"
  echo "  'deliberately undocumented, because X' is a row too, and it is what stops the next reader"
  echo "  from re-discovering it. Raise $BASELINE_FILE in the same commit only with a stated reason."
  exit 1
fi

if [ "$count" -lt "$baseline" ]; then
  if [ "$update" -eq 1 ]; then
    tmp=$(mktemp "${TMPDIR:-/tmp}/config-key-docs-baseline.XXXXXX")
    awk -v n="$count" 'BEGIN{done=0}
      /^[[:space:]]*(#|$)/ { print; next }
      { if (!done) { print n; done=1 } else { print } }' "$BASELINE_FILE" >"$tmp"
    mv "$tmp" "$BASELINE_FILE"
    echo "✓ ratcheted $BASELINE_FILE down: $baseline → $count"
    exit 0
  fi
  echo "✓ undocumented cardano.bean.* keys: $count (baseline $baseline, -$((baseline - count)))"
  echo "  Ratchet it in with: scripts/check-config-key-docs.sh --update"
  exit 0
fi

echo "✓ undocumented cardano.bean.* keys: $count (at baseline)"
