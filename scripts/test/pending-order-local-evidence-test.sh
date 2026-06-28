#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_gradle="$TMP/gradle"
cat >"$fake_gradle" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

out=""
for arg in "$@"; do
  case "$arg" in
    -PpendingOrderEvidenceOut=*) out="${arg#-PpendingOrderEvidenceOut=}" ;;
  esac
done

[ "$1" = ":sentry-ingest:pendingOrderEvidence" ] || {
  echo "unexpected task: $1" >&2
  exit 2
}
[ -n "$out" ] || {
  echo "missing pendingOrderEvidenceOut property" >&2
  exit 2
}

mkdir -p "$out"
printf '{"network":"mainnet","tx_id":"aa","raw_object_key":"raw/mainnet/tx/aa"}\n{"network":"mainnet","tx_id":"bb","raw_object_key":"raw/mainnet/tx/bb"}\n' \
  >"$out/tx-body-seen.jsonl"
printf 'method\tpath\tstatus\nGET\t/v1/bodies/mainnet/tx/aa\t200\nGET\t/v1/bodies/mainnet/tx/bb\t200\n' \
  >"$out/coordinator-fetches.tsv"

case "${FAKE_GRADLE_MODE:-good}" in
  bad_summary)
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=false\ndecoded_intents=1\n' >"$out/summary.properties"
    ;;
  bad_fetch_count)
    printf 'method\tpath\tstatus\nGET\t/v1/bodies/mainnet/tx/aa\t200\n' \
      >"$out/coordinator-fetches.tsv"
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
  mismatched_fetch_path)
    printf 'method\tpath\tstatus\nGET\t/v1/bodies/mainnet/tx/aa\t200\nGET\t/v1/bodies/mainnet/tx/cc\t200\n' \
      >"$out/coordinator-fetches.tsv"
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
  filled_no_intent)
    printf '{"status":"pending","intent":{}}\n{"status":"filled"}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled"}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
  missing_filled_frame)
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
  extra_post)
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n{"status":"pending","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
  extra_frame)
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
  *)
    printf '{"status":"pending","intent":{}}\n{"status":"filled","intent":{}}\n' \
      >"$out/pending-order-posts.jsonl"
    printf 'event: pending_order\ndata: {"status":"pending","intent":{}}\n\nevent: pending_order\ndata: {"status":"filled","intent":{}}\n\n' \
      >"$out/stream-frames.txt"
    printf 'coordinator_fetches=2\npending_order_posts=2\npending_seen=true\nfilled_seen=true\ndecoded_intents=2\n' >"$out/summary.properties"
    ;;
esac
EOF
chmod +x "$fake_gradle"

GRADLE_BIN="$fake_gradle" "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=test_run \
  --out-dir="$TMP/evidence" >"$TMP/good.out"

grep -F '✓ pending-order local evidence:' "$TMP/good.out" >/dev/null
grep -F 'pending_seen=true' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'filled_seen=true' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'decoded_intents=2' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'coordinator_fetches=2' "$TMP/evidence/summary.properties" >/dev/null
grep -F 'pending_order_posts=2' "$TMP/evidence/summary.properties" >/dev/null

GRADLE_BIN="$fake_gradle" "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=dry_run \
  --out-dir="$TMP/dry" \
  --dry-run >"$TMP/dry.out"
grep -F 'task=:sentry-ingest:pendingOrderEvidence' "$TMP/dry.out" >/dev/null
[ ! -e "$TMP/dry/summary.properties" ]

if GRADLE_BIN="$fake_gradle" "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id='bad/run' \
  --out-dir="$TMP/bad-run" >/dev/null 2>&1; then
  echo "expected invalid run id to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=bad_summary GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=bad_summary \
  --out-dir="$TMP/bad-summary" >/dev/null 2>&1; then
  echo "expected missing filled proof to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=filled_no_intent GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=filled_no_intent \
  --out-dir="$TMP/filled-no-intent" >/dev/null 2>&1; then
  echo "expected filled post without intent to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=bad_fetch_count GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=bad_fetch_count \
  --out-dir="$TMP/bad-fetch-count" >/dev/null 2>&1; then
  echo "expected bad successful fetch count to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=mismatched_fetch_path GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=mismatched_fetch_path \
  --out-dir="$TMP/mismatched-fetch-path" >/dev/null 2>"$TMP/mismatched-fetch-path.err"; then
  echo "expected mismatched body fetch path to fail" >&2
  exit 1
fi
grep -F 'lacks successful fetch for announced tx body: /v1/bodies/mainnet/tx/bb' \
  "$TMP/mismatched-fetch-path.err" >/dev/null

if FAKE_GRADLE_MODE=missing_filled_frame GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=missing_filled_frame \
  --out-dir="$TMP/missing-filled-frame" >/dev/null 2>&1; then
  echo "expected missing filled stream frame to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=extra_post GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=extra_post \
  --out-dir="$TMP/extra-post" >/dev/null 2>&1; then
  echo "expected extra pending-order post to fail" >&2
  exit 1
fi

if FAKE_GRADLE_MODE=extra_frame GRADLE_BIN="$fake_gradle" \
  "$ROOT/scripts/pending-order-local-evidence.sh" \
  --run-id=extra_frame \
  --out-dir="$TMP/extra-frame" >/dev/null 2>&1; then
  echo "expected extra stream frame to fail" >&2
  exit 1
fi

echo "✓ pending-order-local-evidence wrapper tests passed"
