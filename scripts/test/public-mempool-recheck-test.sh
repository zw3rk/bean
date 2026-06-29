#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_curl="$TMP/curl"
cat >"$fake_curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

out=""
url=""
expect_out=0
for arg in "$@"; do
  if [ "$expect_out" = "1" ]; then
    out="$arg"
    expect_out=0
    continue
  fi
  case "$arg" in
    -o|--output) expect_out=1 ;;
    -o*) out="${arg#-o}" ;;
    --output=*) out="${arg#--output=}" ;;
    http://*|https://*) url="$arg" ;;
  esac
done

[ -n "$out" ] || { echo "missing curl -o output" >&2; exit 2; }
[ -n "$url" ] || { echo "missing curl URL" >&2; exit 2; }
printf '%s\n' "$url" >>"${FAKE_MEMPOOL_CURL_LOG:?}"

case "${FAKE_MEMPOOL_FAIL:-}" in
  status)
    case "$url" in */v1/status) echo "forced status failure" >&2; exit 9 ;; esac
    ;;
  mempool)
    case "$url" in */v1/mempool*) echo "forced mempool failure" >&2; exit 9 ;; esac
    ;;
esac

case "$url" in
  */v1/status)
    printf '{"status":"ok","worker_version":"test-worker","git_sha":"abcdef"}\n' >"$out"
    ;;
  */v1/mempool?network=mainnet)
    case "${FAKE_MEMPOOL_MODE:-empty}" in
      empty)
        printf '[]\n' >"$out"
        ;;
      rows)
        printf '[{"tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","first_seen":"2026-06-30 00:00:00","last_seen":"2026-06-30 00:00:04","size_bytes":128,"sensors":2,"have_body":1},{"tx_id":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","first_seen":"2026-06-30T00:00:01Z","last_seen":"2026-06-30T00:00:02Z","size_bytes":0,"sensors":1,"have_body":0}]\n' >"$out"
        ;;
      rows_no_body)
        printf '[{"tx_id":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc","first_seen":"2026-06-30T00:00:00Z","last_seen":"2026-06-30T00:00:01Z","size_bytes":0,"sensors":1,"have_body":0}]\n' >"$out"
        ;;
      bad_json)
        printf '{not json}\n' >"$out"
        ;;
      bad_row)
        printf '[{"tx_id":"not-a-tx","first_seen":"2026-06-30T00:00:00Z","last_seen":"2026-06-30T00:00:01Z"}]\n' >"$out"
        ;;
      *)
        echo "unknown FAKE_MEMPOOL_MODE" >&2
        exit 4
        ;;
    esac
    ;;
  *)
    echo "unexpected URL: $url" >&2
    exit 3
    ;;
esac
EOF
chmod +x "$fake_curl"

run_recheck() {
  FAKE_MEMPOOL_CURL_LOG="$TMP/curl.log" \
  CURL_BIN="$fake_curl" \
    "$ROOT/scripts/public-mempool-recheck.sh" "$@"
}

out_empty="$TMP/empty"
run_recheck --network=mainnet --api-base=https://example.test --run-id=empty \
  --out-dir="$out_empty" --capture-at=2026-06-30T00:00:10Z >"$TMP/empty.out"
grep -F "✓ public mempool recheck evidence: network=mainnet rows=0 body_rows=0 out_dir=$out_empty" "$TMP/empty.out" >/dev/null
for artifact in status.json public-mempool.json public-mempool-summary.json; do
  test -s "$out_empty/$artifact"
done
jq -e '.row_count == 0 and .body_rows == 0 and .status_worker_version == "test-worker"' \
  "$out_empty/public-mempool-summary.json" >/dev/null
grep -F 'https://example.test/v1/mempool?network=mainnet' "$TMP/curl.log" >/dev/null

out_rows="$TMP/rows"
FAKE_MEMPOOL_MODE=rows run_recheck --network=mainnet --api-base=https://example.test \
  --run-id=rows --out-dir="$out_rows" --require-rows --require-body \
  --max-age-seconds=10 --capture-at=2026-06-30T00:00:10Z >"$TMP/rows.out"
jq -e '.row_count == 2 and .body_rows == 1 and .freshest_age_seconds == 6' \
  "$out_rows/public-mempool-summary.json" >/dev/null

if run_recheck --network='MAINNET' --out-dir="$TMP/bad-network" >/dev/null 2>"$TMP/bad-network.err"; then
  echo "expected invalid network to fail" >&2
  exit 1
fi
grep -F 'NETWORK must contain only lowercase letters, digits, underscores, or hyphens' "$TMP/bad-network.err" >/dev/null

if run_recheck --out-dir="$TMP/require-rows" --require-rows >/dev/null 2>"$TMP/require-rows.err"; then
  echo "expected empty mempool to fail --require-rows" >&2
  exit 1
fi
grep -F 'mempool route returned zero rows but --require-rows was set' "$TMP/require-rows.err" >/dev/null

if FAKE_MEMPOOL_MODE=rows_no_body run_recheck --out-dir="$TMP/require-body" --require-body \
  >/dev/null 2>"$TMP/require-body.err"; then
  echo "expected no-body mempool rows to fail --require-body" >&2
  exit 1
fi
grep -F 'mempool route returned no body-captured rows but --require-body was set' "$TMP/require-body.err" >/dev/null

if FAKE_MEMPOOL_MODE=rows run_recheck --out-dir="$TMP/stale" --max-age-seconds=1 \
  --capture-at=2026-06-30T00:00:10Z >/dev/null 2>"$TMP/stale.err"; then
  echo "expected stale mempool rows to fail max-age" >&2
  exit 1
fi
grep -F 'freshest mempool row age 6s exceeds 1s' "$TMP/stale.err" >/dev/null

if FAKE_MEMPOOL_MODE=bad_json run_recheck --out-dir="$TMP/bad-json" >/dev/null 2>"$TMP/bad-json.err"; then
  echo "expected invalid mempool JSON to fail" >&2
  exit 1
fi
grep -F 'mempool route did not contain valid JSON' "$TMP/bad-json.err" >/dev/null

if FAKE_MEMPOOL_MODE=bad_row run_recheck --out-dir="$TMP/bad-row" >/dev/null 2>"$TMP/bad-row.err"; then
  echo "expected invalid mempool row to fail" >&2
  exit 1
fi
grep -F 'mempool row 1 tx_id must be a 64-character hex string' "$TMP/bad-row.err" >/dev/null

if FAKE_MEMPOOL_FAIL=mempool run_recheck --out-dir="$TMP/curl-fail" >/dev/null 2>"$TMP/curl-fail.err"; then
  echo "expected curl failure to propagate" >&2
  exit 1
fi
grep -F 'forced mempool failure' "$TMP/curl-fail.err" >/dev/null

echo "public-mempool-recheck-test: ok"
