#!/usr/bin/env bash
# Produce deterministic local pending/filled DEX-order evidence without production node access.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/pending-order-local-evidence.sh [options]

Options:
  --out-dir=<dir>      Evidence directory (default: lode/reports/pending-order-local-<run-id>)
  --run-id=<id>        Evidence run id (default: UTC timestamp)
  --dry-run            Print the planned operation and exit
  -h, --help           Show this help

Environment:
  GRADLE_BIN           Gradle executable (default: gradle)

This is synthetic local evidence for the ingest pending-order path. It does not close the live
mainnet controlled-node mempool proof todo.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)}"
OUT_DIR="${OUT_DIR:-}"
DRY_RUN=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$RUN_ID" in
  ""|*[!A-Za-z0-9_-]*) fail "run id must contain only letters, digits, underscores, or hyphens" ;;
esac

if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/pending-order-local-$RUN_ID"
fi

GRADLE_BIN="${GRADLE_BIN:-gradle}"

if [ "$DRY_RUN" = "1" ]; then
  cat <<EOF
run_id=$RUN_ID
out_dir=$OUT_DIR
gradle_bin=$GRADLE_BIN
task=:sentry-ingest:pendingOrderEvidence
EOF
  exit 0
fi

command -v "$GRADLE_BIN" >/dev/null || fail "Gradle binary not found: $GRADLE_BIN"
mkdir -p "$OUT_DIR"

"$GRADLE_BIN" :sentry-ingest:pendingOrderEvidence -PpendingOrderEvidenceOut="$OUT_DIR"

for file in \
  tx-body-seen.jsonl \
  coordinator-fetches.tsv \
  pending-order-posts.jsonl \
  stream-frames.txt \
  summary.properties; do
  [ -s "$OUT_DIR/$file" ] || fail "missing or empty evidence file: $OUT_DIR/$file"
done

grep -F 'pending_seen=true' "$OUT_DIR/summary.properties" >/dev/null \
  || fail "summary.properties does not prove a pending event"
grep -F 'filled_seen=true' "$OUT_DIR/summary.properties" >/dev/null \
  || fail "summary.properties does not prove a filled event"
grep -F 'decoded_intents=2' "$OUT_DIR/summary.properties" >/dev/null \
  || fail "summary.properties does not prove decoded pending/filled intents"
grep -F '"status":"pending"' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks a pending event"
grep -F '"status":"filled"' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks a filled event"
grep -F '"intent":' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks decoded intent"
grep -F 'event: pending_order' "$OUT_DIR/stream-frames.txt" >/dev/null \
  || fail "stream-frames.txt lacks pending_order frames"

echo "✓ pending-order local evidence: $OUT_DIR"
