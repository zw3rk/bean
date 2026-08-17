#!/usr/bin/env bash
# `make secret-scan` — gitleaks is provisioned in flake.nix but was run by nothing, and
# .gitleaksignore.sha256 had zero consumers (governance-tooling audit, 2026-08-17). This wires
# both up:
#
#   1. Runs gitleaks over the git-TRACKED working tree ONLY (never build output, dist/, or
#      other untracked residue — a plain `gitleaks detect --no-git --source .` walks the whole
#      filesystem regardless of .gitignore and is both slow and noisy on this repo; see the
#      tracked-only export below).
#   2. For every finding, requires it to be listed in .gitleaksignore AND for the exact
#      "Secret" text gitleaks reports at that fingerprint to sha256-match the recorded row in
#      .gitleaksignore.sha256 — so an allow-list entry can't silently keep suppressing a finding
#      whose underlying content has since changed (key rotated, file edited) without a human
#      re-reviewing it and refreshing the digest.
#      Digest formula: sha256(exact bytes of the gitleaks "Secret" field, no trailing newline).
#      There was no committed generator for the pre-existing .gitleaksignore.sha256 (it had zero
#      consumers), so this formula is newly established here — see --write-digests below.
#   3. Fails on any finding that is NOT in .gitleaksignore at all (new/unreviewed secret).
#
# Usage:
#   scripts/secret-scan.sh                 verify (default; used by `make secret-scan`)
#   scripts/secret-scan.sh --write-digests  regenerate .gitleaksignore.sha256 from the CURRENT
#                                           tree for every fingerprint already listed in
#                                           .gitleaksignore, then verify. Use this only after a
#                                           human has reviewed a new/changed allow-list entry —
#                                           it is what turns "I looked at this and it's fine"
#                                           into a durable, drift-detecting record.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
cd "$ROOT"

MODE=verify
case "${1-}" in
  --write-digests) MODE=write ;;
  "") ;;
  *)
    printf 'usage: %s [--write-digests]\n' "$0" >&2
    exit 2
    ;;
esac

for tool in gitleaks jq shasum git; do
  command -v "$tool" >/dev/null 2>&1 \
    || { printf '✗ secret-scan requires %s on PATH (run inside `nix develop`)\n' "$tool" >&2; exit 1; }
done

IGNORE_FILE="$ROOT/.gitleaksignore"
DIGEST_FILE="$ROOT/.gitleaksignore.sha256"
[ -f "$IGNORE_FILE" ] || { printf '✗ missing %s\n' "$IGNORE_FILE" >&2; exit 1; }
[ -f "$DIGEST_FILE" ] || { printf '✗ missing %s\n' "$DIGEST_FILE" >&2; exit 1; }

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-secret-scan.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
TRACKED="$TMP/tracked-tree"
mkdir -p "$TRACKED"
# Deliberately not `rsync --files-from=-`: a listed-but-currently-deleted tracked file (staged
# or unstaged `git rm`/plain `rm` still pending commit — an ordinary state in a live working
# tree, not just a test artifact) makes rsync abort the whole copy. A file that no longer exists
# on disk can't leak a secret going forward, so skip it rather than fail the scan over it.
#
# `git ls-files -z` is written to a real file, not fed through a `< <(...)` process
# substitution: a failing `git ls-files` inside process substitution runs in a background
# subshell whose exit status `set -e` never inspects, so it would silently hand the loop below
# zero files and this script would report a false-clean scan (same class of bug fixed in
# check-native-access.sh for A-MED-03).
FILE_LIST="$TMP/tracked-files.lst"
if ! git ls-files -z >"$FILE_LIST"; then
  printf '✗ git ls-files failed while exporting the tracked tree\n' >&2
  exit 1
fi
while IFS= read -r -d '' relative; do
  src="$ROOT/$relative"
  [ -f "$src" ] || continue
  dest="$TRACKED/$relative"
  mkdir -p "$(dirname "$dest")"
  cp "$src" "$dest"
done <"$FILE_LIST"

REPORT="$TMP/report.json"
# `--gitleaks-ignore-path "$TMP"` (a directory with no .gitleaksignore of its own) deliberately
# gets us the RAW, unfiltered findings — we apply the real .gitleaksignore ourselves below so we
# can distinguish "suppressed and the digest matches" from "suppressed but drifted" from
# "not suppressed at all". gitleaks writes $REPORT (as `[]` when clean) and exits 0 (no leaks)
# or 1 (leaks found) in the ordinary case; anything else means gitleaks itself failed to run, and
# that must NOT be read as "no findings" — swallowing it would be exactly the fail-open shape
# this script exists to prevent.
set +e
# --config: the repository ruleset (.gitleaks.toml) extends gitleaks' defaults with a rule for a
# UUID used as an API key. The default ruleset cannot match a bare UUID, so without this the scan is
# blind to the exact secret this repository is on record as having leaked. A missing config must
# fail the scan rather than silently fall back to the defaults, because that fallback would restore
# the blind spot while still printing a green.
CONFIG="$ROOT/.gitleaks.toml"
if [[ ! -f "$CONFIG" ]]; then
  printf '✗ missing %s — refusing to scan with the default ruleset alone\n' "$CONFIG" >&2
  exit 1
fi
gitleaks detect --no-banner --no-git --source "$TRACKED" \
  --config "$CONFIG" \
  --gitleaks-ignore-path "$TMP" \
  --report-format json --report-path "$REPORT" >/dev/null
gitleaks_status=$?
set -e
case "$gitleaks_status" in
  0 | 1) ;;
  *)
    printf '✗ gitleaks exited %s (expected 0=clean or 1=findings) — treating as a hard error, not a clean scan\n' \
      "$gitleaks_status" >&2
    exit 1
    ;;
esac

sha256_of() { printf '%s' "$1" | shasum -a 256 | awk '{print $1}'; }

# fingerprint (TAB) secret, one row per raw finding, canonicalized to repo-relative paths. No
# `|| true` here: a malformed/unreadable $REPORT must abort the script (via `set -e`), not be
# read as "zero findings".
findings=$(jq -r --arg prefix "$TRACKED/" \
  '.[] | [(.Fingerprint | sub("^" + ($prefix | gsub("\\."; "\\.")) ; "")), .Secret] | @tsv' \
  "$REPORT")

# fingerprint -> 1, from .gitleaksignore (blank lines ignored).
declare -A ignored=()
while IFS= read -r fp; do
  [ -n "$fp" ] || continue
  ignored["$fp"]=1
done <"$IGNORE_FILE"

# fingerprint -> recorded sha256, from .gitleaksignore.sha256 (header row skipped).
declare -A recorded=()
{
  read -r _header || true
  while IFS=$'\t' read -r fp digest; do
    [ -n "$fp" ] || continue
    recorded["$fp"]=$digest
  done
} <"$DIGEST_FILE"

if [ "$MODE" = write ]; then
  {
    printf 'fingerprint\tsha256\n'
    while IFS= read -r fp; do
      [ -n "$fp" ] || continue
      secret=""
      if [ -n "$findings" ]; then
        secret=$(printf '%s\n' "$findings" | awk -F'\t' -v fp="$fp" '$1 == fp { print $2; exit }')
      fi
      if [ -z "$secret" ]; then
        printf '✗ --write-digests: %s is in .gitleaksignore but gitleaks reports no current finding there — remove the stale row instead of writing a digest for nothing\n' "$fp" >&2
        exit 1
      fi
      printf '%s\t%s\n' "$fp" "$(sha256_of "$secret")"
    done <"$IGNORE_FILE"
  } >"$DIGEST_FILE"
  printf '\xe2\x9c\x93 wrote %s (%d rows)\n' "$DIGEST_FILE" "$(wc -l <"$IGNORE_FILE" | tr -d ' ')"
  # Reload what we just wrote and fall through to verification.
  recorded=()
  {
    read -r _header || true
    while IFS=$'\t' read -r fp digest; do
      [ -n "$fp" ] || continue
      recorded["$fp"]=$digest
    done
  } <"$DIGEST_FILE"
fi

fail=0
seen_fps=""

if [ -n "$findings" ]; then
  while IFS=$'\t' read -r fp secret; do
    [ -n "$fp" ] || continue
    seen_fps="$seen_fps
$fp"
    if [ -z "${ignored[$fp]+x}" ]; then
      printf '✗ NEW/UNREVIEWED secret finding: %s\n' "$fp" >&2
      fail=1
      continue
    fi
    digest=${recorded[$fp]+${recorded[$fp]}}
    if [ -z "${recorded[$fp]+x}" ]; then
      printf '✗ %s is allow-listed but has no .gitleaksignore.sha256 row (run --write-digests after reviewing it)\n' "$fp" >&2
      fail=1
      continue
    fi
    computed=$(sha256_of "$secret")
    if [ "$computed" != "${recorded[$fp]}" ]; then
      printf '✗ DRIFTED allow-list entry (content changed since the digest was recorded): %s\n' "$fp" >&2
      fail=1
    fi
  done <<<"$findings"
fi

# Structural check: every .gitleaksignore row must have a digest row, independent of whether
# gitleaks still finds anything there this run.
for fp in "${!ignored[@]}"; do
  if [ -z "${recorded[$fp]+x}" ]; then
    printf '✗ %s is in .gitleaksignore but .gitleaksignore.sha256 has no row for it\n' "$fp" >&2
    fail=1
  fi
  case "$seen_fps" in
    *$'\n'"$fp"*) : ;;
    *) printf '\xe2\x84\xb9 %s is allow-listed but gitleaks reports no current finding there (stale; safe to prune, not a failure)\n' "$fp" ;;
  esac
done

# Structural check: every digest row must correspond to a real .gitleaksignore row.
for fp in "${!recorded[@]}"; do
  if [ -z "${ignored[$fp]+x}" ]; then
    printf '✗ .gitleaksignore.sha256 has a row with no corresponding .gitleaksignore entry: %s\n' "$fp" >&2
    fail=1
  fi
done

if [ "$fail" -ne 0 ]; then
  printf '✗ secret-scan FAILED\n' >&2
  exit 1
fi
printf '\xe2\x9c\x93 secret-scan: tracked tree clean; every allow-listed finding digest-matches its recorded content\n'
