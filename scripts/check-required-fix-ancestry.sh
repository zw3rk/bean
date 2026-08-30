#!/usr/bin/env bash
# Deploy-time ancestry guard: fail unless the staged source SHA contains every live-critical fix.
#
# Why this exists (2026-08-30 incident, process failure): the Leios closure fixes that prevent a
# body-only ledger divergence existed on an unmerged branch and were absent from at least five
# staged bundles across four days. Nothing checked that a --source-sha actually CONTAINED the
# commits known to be live-critical, so the bundles claimed a fixed node they did not carry.
#
# The list is scripts/required-fix-commits.txt: one '<40-hex-sha> <one-line reason>' per entry
# (comments with '#', blank lines allowed). Every entry must justify itself — the reason is
# printed whenever the commit is missing. Each entry is checked with
# `git merge-base --is-ancestor <required> <source-sha>`; an unknown object, a malformed entry,
# or an EMPTY list all fail closed.
#
# Escape hatch: --allow-missing. Deliberately building an old revision (bisecting a historical
# regression, benchmarking a pre-fix cut) is legitimate, and a guard with no bypass gets neutered
# by editing the checked-in list under deadline pressure — which is worse, because that edit can
# be committed. The bypass is therefore per-invocation only (never an environment variable that
# can linger in a shell profile), and it stays LOUD: every missing commit and its reason is still
# printed, prefixed BYPASSED. The default is to fail.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
REPO="$ROOT"
LIST="$ROOT/scripts/required-fix-commits.txt"
SOURCE_SHA=
ALLOW_MISSING=0

usage() {
  printf '%s\n' \
    'usage: scripts/check-required-fix-ancestry.sh --source-sha COMMIT' \
    '       [--repo DIR] [--list FILE] [--allow-missing]'
}

while (($#)); do
  case "$1" in
    --source-sha)
      shift
      SOURCE_SHA=${1-}
      ;;
    --repo)
      shift
      REPO=${1-}
      ;;
    --list)
      shift
      LIST=${1-}
      ;;
    --allow-missing)
      ALLOW_MISSING=1
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -n "$SOURCE_SHA" ]] || fail "--source-sha is required"
[[ -d "$REPO" ]] || fail "repository does not exist: $REPO"
[[ -f "$LIST" ]] || fail "required-fix commit list does not exist: $LIST"
git -C "$REPO" rev-parse --verify --quiet "$SOURCE_SHA^{commit}" >/dev/null \
  || fail "source SHA is not a commit in $REPO: $SOURCE_SHA"

entries=0
missing=0
while IFS= read -r line; do
  [[ -z "$line" || "$line" == \#* ]] && continue
  [[ "$line" =~ ^([0-9a-f]{40})[[:space:]]+([^[:space:]].*)$ ]] \
    || fail "malformed entry (need '<40-hex-sha> <one-line reason>'): $line"
  required=${BASH_REMATCH[1]}
  reason=${BASH_REMATCH[2]}
  entries=$((entries + 1))
  if ! git -C "$REPO" cat-file -e "$required^{commit}" 2>/dev/null; then
    # Fail closed: an unknown object can never be proven present. This also fires after a history
    # rewrite (rebase) renames a fix commit — the right response is to update the list with the
    # rewritten SHA, proving the fix is still present, not to wave the build through.
    printf '✗ required live-fix commit is UNKNOWN to %s: %s — %s\n' "$REPO" "$required" "$reason" >&2
    missing=$((missing + 1))
    continue
  fi
  if ! git -C "$REPO" merge-base --is-ancestor "$required" "$SOURCE_SHA"; then
    subject=$(git -C "$REPO" log -1 --format=%s "$required" 2>/dev/null || printf '?')
    printf '✗ required live-fix commit MISSING from %s: %s ("%s") — %s\n' \
      "$SOURCE_SHA" "$required" "$subject" "$reason" >&2
    missing=$((missing + 1))
  fi
done <"$LIST"

((entries > 0)) \
  || fail "the required-fix list is empty: $LIST — deleting all entries silently disables the guard; remove the guard from the stager explicitly if that is really intended"

if ((missing > 0)); then
  if ((ALLOW_MISSING)); then
    printf '⚠ BYPASSED: %d required live-fix commit(s) missing from %s — building anyway on explicit operator request. This bundle must NOT be deployed to a live producer.\n' \
      "$missing" "$SOURCE_SHA" >&2
    exit 0
  fi
  fail "$missing of $entries required live-fix commit(s) missing from $SOURCE_SHA (see above; --allow-missing bypasses for a deliberate historical build)"
fi

printf 'PASS: all %d required live-fix commit(s) are ancestors of %s\n' "$entries" "$SOURCE_SHA"
