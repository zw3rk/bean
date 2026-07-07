#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fake_curl="$TMP/curl"
cat >"$fake_curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

header=""
out=""
url_count=0
expect_header=0
expect_out=0
expect_write=0

for arg in "$@"; do
  if [ "$expect_header" = "1" ]; then
    header="$arg"
    expect_header=0
    continue
  fi
  if [ "$expect_out" = "1" ]; then
    out="$arg"
    expect_out=0
    continue
  fi
  if [ "$expect_write" = "1" ]; then
    expect_write=0
    continue
  fi
  case "$arg" in
    -D) expect_header=1 ;;
    -o) expect_out=1 ;;
    -w) expect_write=1 ;;
    http://*|https://*)
      url_count=$((url_count + 1))
      [ -n "$header" ] || { echo "missing header file" >&2; exit 2; }
      [ -n "$out" ] || { echo "missing output file" >&2; exit 2; }
      printf '%s\n' "$arg" >>"${FAKE_PERF_CURL_LOG:?}"
      printf 'HTTP/2 200\r\ncf-cache-status: %s\r\nage: %s\r\ncache-control: public, max-age=30\r\n\r\n' \
        "$([ "$url_count" = "1" ] && printf MISS || printf HIT)" \
        "$([ "$url_count" = "1" ] && printf 0 || printf 3)" >"$header"
      printf '[{"ok":true}]\n' >"$out"
      case "${FAKE_PERF_CURL_MODE:-good}:$url_count" in
        slow-second:2) printf 'second\t200\t0.001000\t0.002000\t0.003000\t0.150000\t0.220000\t13\n' ;;
        *:1) printf 'first\t200\t0.001000\t0.002000\t0.003000\t0.350000\t0.500000\t13\n' ;;
        *:2) printf 'second\t200\t0.000000\t0.000000\t0.000000\t0.050000\t0.080000\t13\n' ;;
        *) echo "unexpected URL count $url_count" >&2; exit 3 ;;
      esac
      ;;
  esac
done
EOF
chmod +x "$fake_curl"

out_dir="$TMP/good"
FAKE_PERF_CURL_LOG="$TMP/curl.log" \
CURL_BIN="$fake_curl" \
  "$ROOT/scripts/sentry-api-performance-guard.sh" \
    --network=mainnet --api-base=https://example.test --out-dir="$out_dir" --run-id=test_run \
    >"$TMP/good.out"

grep -F 'sentry-api performance guard passed: network=mainnet' "$TMP/good.out" >/dev/null
grep -F 'max_observed_ttfb_ms=50' "$out_dir/evidence.properties" >/dev/null
grep -F 'max_observed_total_ms=80' "$out_dir/evidence.properties" >/dev/null
grep -F $'cnt-tokens\tsecond\t200' "$out_dir/route-performance.tsv" >/dev/null
grep -F $'\tHIT\t3\tpublic, max-age=30\t' "$out_dir/route-performance.tsv" >/dev/null
grep -F 'https://example.test/v1/cnt/tokens?network=mainnet&limit=5' "$TMP/curl.log" >/dev/null
grep -F 'https://example.test/v1/dex/pools?network=mainnet&limit=5' "$TMP/curl.log" >/dev/null

if FAKE_PERF_CURL_LOG="$TMP/slow-curl.log" FAKE_PERF_CURL_MODE=slow-second CURL_BIN="$fake_curl" \
  "$ROOT/scripts/sentry-api-performance-guard.sh" \
    --network=mainnet --api-base=https://example.test --out-dir="$TMP/slow" \
    >/dev/null 2>"$TMP/slow.err"; then
  echo "expected slow second pass to fail" >&2
  exit 1
fi
grep -F 'route cnt-tokens second TTFB 150ms exceeds 100ms' "$TMP/slow.err" >/dev/null

if CURL_BIN="$fake_curl" "$ROOT/scripts/sentry-api-performance-guard.sh" \
  --network='mainnet;drop' --api-base=https://example.test --out-dir="$TMP/bad-network" \
  >/dev/null 2>"$TMP/bad-network.err"; then
  echo "expected invalid network to fail" >&2
  exit 1
fi
grep -F 'NETWORK must contain only lowercase letters' "$TMP/bad-network.err" >/dev/null

"$ROOT/scripts/sentry-api-performance-guard.sh" --network=preview --dry-run >"$TMP/dry-run.out"
grep -F 'network=preview' "$TMP/dry-run.out" >/dev/null
grep -F 'max_total_ms=200' "$TMP/dry-run.out" >/dev/null

echo "sentry-api-performance-guard-test: ok"
