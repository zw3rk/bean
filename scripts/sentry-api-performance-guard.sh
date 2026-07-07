#!/usr/bin/env bash
# Public sentry-api route performance guard with first/second request evidence.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/sentry-api-performance-guard.sh [options]

Options:
  --network=<net>           Network to probe (default: $NETWORK or mainnet)
  --api-base=<url>          Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --out-dir=<dir>           Evidence directory (default: lode/reports/sentry-api-performance-<run-id>)
  --run-id=<id>             Evidence run id (default: UTC timestamp)
  --timeout=<seconds>       Curl timeout per transfer (default: 10)
  --max-ttfb-ms=<ms>        Fail enforced passes above this TTFB (default: 100)
  --max-total-ms=<ms>       Fail enforced passes above this total time (default: 200)
  --enforce-pass=<which>    first, second, or both (default: second)
  --dry-run                 Print resolved options and exit
  -h, --help                Show this help

Environment:
  CURL_BIN                  Optional curl path (default: curl)
  PUBLIC_API_AUTH           Optional HTTP basic auth (user:password), used for beta-gated API probes

The guard records DNS/connect/TLS/TTFB/total/bytes plus cache headers for two identical requests in one
curl process. The default enforcement pass is the second request so connection reuse and short-lived edge
caches are measured separately from this workstation's DNS/TCP/TLS distance to Cloudflare.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

ts_utc() {
  date -u +%Y%m%dT%H%M%SZ
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
RUN_ID="${RUN_ID:-$(ts_utc)}"
OUT_DIR="${OUT_DIR:-}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-10}"
MAX_TTFB_MS="${MAX_TTFB_MS:-100}"
MAX_TOTAL_MS="${MAX_TOTAL_MS:-200}"
ENFORCE_PASS="${ENFORCE_PASS:-second}"
DRY_RUN=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --max-ttfb-ms=*) MAX_TTFB_MS="${1#--max-ttfb-ms=}" ;;
    --max-total-ms=*) MAX_TOTAL_MS="${1#--max-total-ms=}" ;;
    --enforce-pass=*) ENFORCE_PASS="${1#--enforce-pass=}" ;;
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

case "$NETWORK" in
  ""|*[!a-z0-9_-]*) fail "NETWORK must contain only lowercase letters, digits, underscores, or hyphens" ;;
esac
for n in "$TIMEOUT" "$MAX_TTFB_MS" "$MAX_TOTAL_MS"; do
  case "$n" in
    ""|*[!0-9]*) fail "timeouts and limits must be positive integers" ;;
    0) fail "timeouts and limits must be positive" ;;
  esac
done
case "$ENFORCE_PASS" in
  first|second|both) ;;
  *) fail "--enforce-pass must be first, second, or both" ;;
esac

API_BASE="${API_BASE%/}"
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/sentry-api-performance-$RUN_ID"
fi
CURL_BIN="${CURL_BIN:-curl}"
PUBLIC_API_AUTH="${PUBLIC_API_AUTH:-}"

print_plan() {
  cat <<EOF
network=$NETWORK
api_base=$API_BASE
run_id=$RUN_ID
out_dir=$OUT_DIR
timeout=$TIMEOUT
max_ttfb_ms=$MAX_TTFB_MS
max_total_ms=$MAX_TOTAL_MS
enforce_pass=$ENFORCE_PASS
curl_bin=$CURL_BIN
EOF
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
  exit 0
fi

command -v "$CURL_BIN" >/dev/null || fail "curl binary not found: $CURL_BIN"
mkdir -p "$OUT_DIR"

TIMINGS="$OUT_DIR/route-performance.tsv"
PROPS="$OUT_DIR/evidence.properties"
printf 'route\tpass\thttp_code\tdns_ms\tconnect_ms\ttls_ms\tttfb_ms\ttotal_ms\tbytes\tcf_cache_status\tage\tcache_control\turl\n' >"$TIMINGS"

header_value() {
  local file="$1"
  local header="$2"
  awk -v h="$header" 'BEGIN { IGNORECASE = 1 } index($0, h ":") == 1 {
    sub(/^[^:]+:[[:space:]]*/, "");
    gsub(/\r$/, "");
    value = $0
  } END { print value }' "$file"
}

should_enforce() {
  local pass="$1"
  [ "$ENFORCE_PASS" = "both" ] || [ "$ENFORCE_PASS" = "$pass" ]
}

record_line() {
  local label="$1"
  local pass="$2"
  local http_code="$3"
  local dns="$4"
  local connect="$5"
  local tls="$6"
  local ttfb="$7"
  local total="$8"
  local bytes="$9"
  local headers="${10}"
  local url="${11}"
  local dns_ms connect_ms tls_ms ttfb_ms total_ms cf_cache age cache_control

  dns_ms="$(awk -v s="$dns" 'BEGIN { printf "%.0f", s * 1000 }')"
  connect_ms="$(awk -v s="$connect" 'BEGIN { printf "%.0f", s * 1000 }')"
  tls_ms="$(awk -v s="$tls" 'BEGIN { printf "%.0f", s * 1000 }')"
  ttfb_ms="$(awk -v s="$ttfb" 'BEGIN { printf "%.0f", s * 1000 }')"
  total_ms="$(awk -v s="$total" 'BEGIN { printf "%.0f", s * 1000 }')"
  cf_cache="$(header_value "$headers" "cf-cache-status")"
  age="$(header_value "$headers" "age")"
  cache_control="$(header_value "$headers" "cache-control")"

  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$label" "$pass" "$http_code" "$dns_ms" "$connect_ms" "$tls_ms" "$ttfb_ms" "$total_ms" \
    "$bytes" "$cf_cache" "$age" "$cache_control" "$url" >>"$TIMINGS"

  [ "$http_code" = "200" ] || fail "route $label $pass returned HTTP $http_code: $url"
  if should_enforce "$pass"; then
    [ "$ttfb_ms" -le "$MAX_TTFB_MS" ] \
      || fail "route $label $pass TTFB ${ttfb_ms}ms exceeds ${MAX_TTFB_MS}ms"
    [ "$total_ms" -le "$MAX_TOTAL_MS" ] \
      || fail "route $label $pass total ${total_ms}ms exceeds ${MAX_TOTAL_MS}ms"
  fi
}

fetch_route() {
  local label="$1"
  local url="$2"
  local body1="$OUT_DIR/$label-first.json"
  local body2="$OUT_DIR/$label-second.json"
  local headers1="$OUT_DIR/$label-first.headers"
  local headers2="$OUT_DIR/$label-second.headers"
  local stats="$OUT_DIR/$label.curl.tsv"
  local auth_args=()
  local status
  [ -n "$PUBLIC_API_AUTH" ] && auth_args=(--user "$PUBLIC_API_AUTH")

  set +e
  "$CURL_BIN" -sS --max-time "$TIMEOUT" ${auth_args[@]+"${auth_args[@]}"} \
    -D "$headers1" -o "$body1" \
    -w "first\t%{http_code}\t%{time_namelookup}\t%{time_connect}\t%{time_appconnect}\t%{time_starttransfer}\t%{time_total}\t%{size_download}\n" \
    "$url" \
    -D "$headers2" -o "$body2" \
    -w "second\t%{http_code}\t%{time_namelookup}\t%{time_connect}\t%{time_appconnect}\t%{time_starttransfer}\t%{time_total}\t%{size_download}\n" \
    "$url" >"$stats"
  status=$?
  set -e
  [ "$status" = "0" ] || fail "curl failed for route $label with status $status: $url"

  while IFS=$'\t' read -r pass http_code dns connect tls ttfb total bytes; do
    case "$pass" in
      first) record_line "$label" "$pass" "$http_code" "$dns" "$connect" "$tls" "$ttfb" "$total" "$bytes" "$headers1" "$url" ;;
      second) record_line "$label" "$pass" "$http_code" "$dns" "$connect" "$tls" "$ttfb" "$total" "$bytes" "$headers2" "$url" ;;
      *) fail "unexpected curl stats pass for $label: $pass" ;;
    esac
  done <"$stats"
}

fetch_route cnt-tokens "${API_BASE}/v1/cnt/tokens?network=${NETWORK}&limit=5"
fetch_route cnt-token "${API_BASE}/v1/cnt/token?network=${NETWORK}&policy=a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235&name=484f534b59"
fetch_route dex-pairs "${API_BASE}/v1/dex/pairs?network=${NETWORK}&limit=5"
fetch_route dex-pools "${API_BASE}/v1/dex/pools?network=${NETWORK}&limit=5"
fetch_route dex-trades "${API_BASE}/v1/dex/trades?network=${NETWORK}&limit=5"

max_observed_ttfb_ms="$(awk -F '\t' -v pass="$ENFORCE_PASS" 'NR > 1 && ($2 == "second" || pass == "both") && $7 > max { max = $7 } END { print max + 0 }' "$TIMINGS")"
max_observed_total_ms="$(awk -F '\t' -v pass="$ENFORCE_PASS" 'NR > 1 && ($2 == "second" || pass == "both") && $8 > max { max = $8 } END { print max + 0 }' "$TIMINGS")"

{
  printf 'network=%s\n' "$NETWORK"
  printf 'run_id=%s\n' "$RUN_ID"
  printf 'api_base=%s\n' "$API_BASE"
  printf 'max_ttfb_ms=%s\n' "$MAX_TTFB_MS"
  printf 'max_total_ms=%s\n' "$MAX_TOTAL_MS"
  printf 'enforce_pass=%s\n' "$ENFORCE_PASS"
  printf 'max_observed_ttfb_ms=%s\n' "$max_observed_ttfb_ms"
  printf 'max_observed_total_ms=%s\n' "$max_observed_total_ms"
} >"$PROPS"

echo "sentry-api performance guard passed: network=$NETWORK out_dir=$OUT_DIR enforce_pass=$ENFORCE_PASS"
