#!/usr/bin/env bash
#
# Synthetic Leios RocksDB object-store profiler.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

ts_utc() { date -u +"%Y%m%dT%H%M%SZ"; }
log() { printf '[bean-index-leios-profile] %s\n' "$*" >&2; }
die() { printf '[bean-index-leios-profile] ERROR: %s\n' "$*" >&2; exit 1; }

RUN_ID="${RUN_ID:-$(ts_utc)}"
REPORT_ROOT="${REPORT_ROOT:-$ROOT/lode/reports/bean-index-leios-profile}"
OUT_DIR="${OUT_DIR:-$REPORT_ROOT/$RUN_ID}"
GRADLE_BIN="${GRADLE_BIN:-gradle}"
EBS="${EBS:-500}"
VOTES_PER_EB="${VOTES_PER_EB:-8}"
TX_REFS_PER_EB="${TX_REFS_PER_EB:-2}"
DUPLICATES="${DUPLICATES:-3}"
QUERY_SAMPLES="${QUERY_SAMPLES:-500}"

mkdir -p "$OUT_DIR"

{
  printf 'run_id=%s\n' "$RUN_ID"
  printf 'created_utc=%s\n' "$(date -u +"%Y-%m-%dT%H:%M:%SZ")"
  printf 'git_commit=%s\n' "$(git rev-parse --short HEAD 2>/dev/null || printf unknown)"
  printf 'git_dirty=%s\n' "$(if git diff --quiet --ignore-submodules HEAD -- 2>/dev/null; then printf false; else printf true; fi)"
  printf 'java=%s\n' "$(java -version 2>&1 | head -1)"
  printf 'ebs=%s\n' "$EBS"
  printf 'votes_per_eb=%s\n' "$VOTES_PER_EB"
  printf 'tx_refs_per_eb=%s\n' "$TX_REFS_PER_EB"
  printf 'duplicate_factor=%s\n' "$DUPLICATES"
  printf 'query_samples=%s\n' "$QUERY_SAMPLES"
} >"$OUT_DIR/environment.properties"
git status --short >"$OUT_DIR/git-status.txt" 2>/dev/null || true

log "writing Leios profile report to $OUT_DIR"
"$GRADLE_BIN" :bean-index:leiosIndexProfile \
  "-PleiosProfileOutDir=$OUT_DIR" \
  "-PleiosProfileEbs=$EBS" \
  "-PleiosProfileVotesPerEb=$VOTES_PER_EB" \
  "-PleiosProfileTxRefsPerEb=$TX_REFS_PER_EB" \
  "-PleiosProfileDuplicates=$DUPLICATES" \
  "-PleiosProfileQuerySamples=$QUERY_SAMPLES"

[ -s "$OUT_DIR/operation-samples.tsv" ] || die "missing operation-samples.tsv"
[ -s "$OUT_DIR/operation-summary.tsv" ] || die "missing operation-summary.tsv"
[ -s "$OUT_DIR/summary.properties" ] || die "missing summary.properties"

awk -F'\t' '
  NR == 1 { next }
  $1 == "putEb" { putEb = 1 }
  $1 == "putVotes" { putVotes = 1 }
  $1 == "query.ebByHash" { ebByHash = 1 }
  $1 == "query.votesByEb" { votesByEb = 1 }
  $1 == "query.voterParticipation" { participation = 1 }
  $1 == "reopen" { reopen = 1 }
  NR > 1 && ($2 + 0) <= 0 { bad = "non-positive sample count for " $1 }
  NR > 1 && ($3 + 0) <= 0 { bad = "non-positive p50 for " $1 }
  NR > 1 && ($4 + 0) <= 0 { bad = "non-positive p95 for " $1 }
  END {
    if (bad) { print bad > "/dev/stderr"; exit 1 }
    if (!putEb || !putVotes || !ebByHash || !votesByEb || !participation || !reopen) {
      print "missing required Leios profile operations" > "/dev/stderr"; exit 1
    }
  }
' "$OUT_DIR/operation-summary.tsv" || die "invalid operation-summary.tsv"

grep -Fxq 'errors=0' "$OUT_DIR/summary.properties" || die "profile reported errors"
log "Leios profile complete: $OUT_DIR"
