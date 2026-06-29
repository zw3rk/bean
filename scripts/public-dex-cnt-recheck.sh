#!/usr/bin/env bash
# Capture no-secret public DEX/CNT drift evidence for the currently deployed Sentry API.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/public-dex-cnt-recheck.sh [options]

Options:
  --network=<net>                 Network to verify (default: $NETWORK or mainnet)
  --api-base=<url>                Public API base (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --out-dir=<dir>                 Evidence directory (default: lode/reports/public-dex-cnt-recheck-<run-id>)
  --run-id=<id>                   Evidence run id (default: UTC timestamp)
  --timeout=<seconds>             curl timeout per public route (default: 30)
  --require-dex=<DEX>             Require this DEX in public filtered label evidence; repeatable
  --no-default-dexes              Do not require the current mainnet public DEX set by default
  --require-dex-order-detail      Require populated /v1/dex/trades order-detail evidence (default)
  --no-require-dex-order-detail   Do not require populated order-detail evidence
  -h, --help                      Show this help

The command archives status, DEX coverage, CIP-26/CNT evidence, DEX pair-label evidence, and CNT
label evidence. It is for no-secret public drift checks only. Production reload/deploy acceptance
still belongs to scripts/dex-cnt-operational-evidence.sh.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)}"
OUT_DIR="${OUT_DIR:-}"
TIMEOUT="${PUBLIC_API_TIMEOUT:-30}"
USE_DEFAULT_DEXES=1
REQUIRE_DEX_ORDER_DETAIL=1
REQUIRED_DEXES=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --api-base=*) API_BASE="${1#--api-base=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --timeout=*) TIMEOUT="${1#--timeout=}" ;;
    --require-dex=*) REQUIRED_DEXES+=("${1#--require-dex=}") ;;
    --no-default-dexes) USE_DEFAULT_DEXES=0 ;;
    --require-dex-order-detail) REQUIRE_DEX_ORDER_DETAIL=1 ;;
    --no-require-dex-order-detail) REQUIRE_DEX_ORDER_DETAIL=0 ;;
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
case "$RUN_ID" in
  ""|*[!A-Za-z0-9_-]*) fail "run id must contain only letters, digits, underscores, or hyphens" ;;
esac
case "$TIMEOUT" in
  ""|*[!0-9]*) fail "timeout must be a positive integer" ;;
  0) fail "timeout must be positive" ;;
esac

if [ "$USE_DEFAULT_DEXES" = "1" ] && [ "$NETWORK" = "mainnet" ]; then
  REQUIRED_DEXES=("MINSWAP_V1" "MINSWAP_V2" "SUNDAESWAP_V3" "${REQUIRED_DEXES[@]}")
fi
for dex in "${REQUIRED_DEXES[@]}"; do
  case "$dex" in
    ""|*[!A-Z0-9_:-]*) fail "required DEX names must contain only uppercase letters, digits, underscores, colons, or hyphens" ;;
  esac
done

API_BASE="${API_BASE%/}"
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/public-dex-cnt-recheck-$RUN_ID"
fi

CURL_BIN="${CURL_BIN:-curl}"
CIP26_PUBLIC_EVIDENCE_BIN="${CIP26_PUBLIC_EVIDENCE_BIN:-$ROOT/scripts/cip26-public-evidence.sh}"
DEX_PAIR_LABEL_AUDIT_BIN="${DEX_PAIR_LABEL_AUDIT_BIN:-$ROOT/scripts/dex-pair-label-audit.sh}"
CNT_LABEL_AUDIT_BIN="${CNT_LABEL_AUDIT_BIN:-$ROOT/scripts/cnt-label-audit.sh}"

command -v "$CURL_BIN" >/dev/null || fail "curl is required"
[ -x "$CIP26_PUBLIC_EVIDENCE_BIN" ] || fail "CIP26_PUBLIC_EVIDENCE_BIN is not executable: $CIP26_PUBLIC_EVIDENCE_BIN"
[ -x "$DEX_PAIR_LABEL_AUDIT_BIN" ] || fail "DEX_PAIR_LABEL_AUDIT_BIN is not executable: $DEX_PAIR_LABEL_AUDIT_BIN"
[ -x "$CNT_LABEL_AUDIT_BIN" ] || fail "CNT_LABEL_AUDIT_BIN is not executable: $CNT_LABEL_AUDIT_BIN"

mkdir -p "$OUT_DIR"

"$CURL_BIN" -fsS --max-time "$TIMEOUT" "$API_BASE/v1/status" \
  -o "$OUT_DIR/status.json"
"$CURL_BIN" -fsS --max-time "$TIMEOUT" "$API_BASE/v1/dex/coverage?network=$NETWORK" \
  -o "$OUT_DIR/dex-coverage.json"

CIP26_ARGS=(--network="$NETWORK" --api-base="$API_BASE" --timeout="$TIMEOUT")
if [ "$REQUIRE_DEX_ORDER_DETAIL" = "1" ]; then
  CIP26_ARGS+=(--require-dex-order-detail)
fi
for dex in "${REQUIRED_DEXES[@]}"; do
  # cip26-public-evidence couples --require-dex with --require-dex-order-detail by proving
  # populated order-context rows for each required DEX. The public drift wrapper's default DEX set
  # includes AMM protocols that are valid public row coverage without populated order_ref rows, so keep
  # the order-detail proof global when it is enabled and leave per-DEX route coverage to the DEX label
  # audit below.
  if [ "$REQUIRE_DEX_ORDER_DETAIL" != "1" ]; then
    CIP26_ARGS+=(--require-dex="$dex")
  fi
done

DEX_LABEL_ARGS=(--network="$NETWORK" --api-base="$API_BASE" --timeout="$TIMEOUT" "--out=$OUT_DIR/dex-pair-label-audit.json")
for dex in "${REQUIRED_DEXES[@]}"; do
  DEX_LABEL_ARGS+=(--require-dex="$dex")
done

"$CIP26_PUBLIC_EVIDENCE_BIN" "${CIP26_ARGS[@]}" 2>&1 \
  | tee "$OUT_DIR/cip26-public-evidence.txt"
"$DEX_PAIR_LABEL_AUDIT_BIN" "${DEX_LABEL_ARGS[@]}" 2>&1 \
  | tee "$OUT_DIR/dex-pair-label-audit.txt"
"$CNT_LABEL_AUDIT_BIN" --network="$NETWORK" --api-base="$API_BASE" --timeout="$TIMEOUT" \
  "--out=$OUT_DIR/cnt-label-audit.json" 2>&1 \
  | tee "$OUT_DIR/cnt-label-audit.txt"

for artifact in \
  status.json \
  dex-coverage.json \
  cip26-public-evidence.txt \
  dex-pair-label-audit.txt \
  dex-pair-label-audit.json \
  cnt-label-audit.txt \
  cnt-label-audit.json
do
  [ -s "$OUT_DIR/$artifact" ] || fail "expected non-empty artifact: $OUT_DIR/$artifact"
done

echo "✓ public DEX/CNT recheck evidence: network=$NETWORK out_dir=$OUT_DIR"
