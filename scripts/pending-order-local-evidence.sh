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

require_line_pair() {
  local file="$1"
  local first="$2"
  local second="$3"
  local message="$4"
  awk -v first="$first" -v second="$second" \
    'index($0, first) && index($0, second) { found = 1; exit } END { exit found ? 0 : 1 }' \
    "$file" || fail "$message"
}

require_line_triple() {
  local file="$1"
  local first="$2"
  local second="$3"
  local third="$4"
  local message="$5"
  awk -v first="$first" -v second="$second" -v third="$third" \
    'index($0, first) && index($0, second) && index($0, third) { found = 1; exit }
     END { exit found ? 0 : 1 }' \
    "$file" || fail "$message"
}

require_summary_value() {
  local key="$1"
  local expected="$2"
  grep -Fx "$key=$expected" "$OUT_DIR/summary.properties" >/dev/null \
    || fail "summary.properties does not record $key=$expected"
}

require_count() {
  local actual="$1"
  local expected="$2"
  local message="$3"
  [ "$actual" = "$expected" ] || fail "$message: expected $expected, got $actual"
}

require_announced_body_fetches() {
  local tx_file="$1"
  local fetch_file="$2"
  local expected_paths
  expected_paths="$(
    awk -F '"' '
      {
        network = ""
        tx = ""
        for (i = 1; i <= NF; i++) {
          if ($i == "network") {
            network = $(i + 2)
          }
          if ($i == "tx_id") {
            tx = $(i + 2)
          }
        }
        if (network == "" || tx == "") {
          bad = 1
          next
        }
        print "/v1/bodies/" network "/tx/" tx
      }
      END { exit bad ? 1 : 0 }
    ' "$tx_file"
  )" || fail "tx-body-seen.jsonl lacks parseable network/tx_id fields"

  while IFS= read -r expected_path; do
    [ -n "$expected_path" ] || continue
    awk -F '\t' -v expected="$expected_path" \
      'NR > 1 && $1 == "GET" && $2 == expected && $3 == "200" { found = 1; exit }
       END { exit found ? 0 : 1 }' \
      "$fetch_file" || fail "coordinator-fetches.tsv lacks successful fetch for announced tx body: $expected_path"
  done <<<"$expected_paths"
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
require_summary_value "coordinator_fetches" "2"
require_summary_value "pending_order_posts" "2"
require_count "$(awk 'END { print NR + 0 }' "$OUT_DIR/tx-body-seen.jsonl")" "2" \
  "tx-body-seen.jsonl row count mismatch"
require_count \
  "$(awk -F '\t' 'NR > 1 && $1 == "GET" && $2 ~ /^\/v1\/bodies\// && $3 == "200" { count++ }
                  END { print count + 0 }' "$OUT_DIR/coordinator-fetches.tsv")" \
  "2" \
  "coordinator-fetches.tsv successful body-fetch count mismatch"
require_announced_body_fetches "$OUT_DIR/tx-body-seen.jsonl" "$OUT_DIR/coordinator-fetches.tsv"
require_count "$(awk 'END { print NR + 0 }' "$OUT_DIR/pending-order-posts.jsonl")" "2" \
  "pending-order-posts.jsonl row count mismatch"
grep -F '"status":"pending"' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks a pending event"
grep -F '"status":"filled"' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks a filled event"
grep -F '"intent":' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks decoded intent"
require_line_pair "$OUT_DIR/pending-order-posts.jsonl" '"status":"pending"' '"intent":' \
  "pending-order-posts.jsonl lacks decoded pending intent"
require_line_pair "$OUT_DIR/pending-order-posts.jsonl" '"status":"filled"' '"intent":' \
  "pending-order-posts.jsonl lacks decoded filled intent"
grep -F 'event: pending_order' "$OUT_DIR/stream-frames.txt" >/dev/null \
  || fail "stream-frames.txt lacks pending_order frames"
require_count \
  "$(awk '$0 == "event: pending_order" { count++ } END { print count + 0 }' \
    "$OUT_DIR/stream-frames.txt")" \
  "2" \
  "stream-frames.txt pending_order frame count mismatch"
require_line_triple "$OUT_DIR/stream-frames.txt" 'data: ' '"status":"pending"' '"intent":' \
  "stream-frames.txt lacks decoded pending_order pending frame"
require_line_triple "$OUT_DIR/stream-frames.txt" 'data: ' '"status":"filled"' '"intent":' \
  "stream-frames.txt lacks decoded pending_order filled frame"

echo "✓ pending-order local evidence: $OUT_DIR"
