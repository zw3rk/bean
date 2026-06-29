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
printf '%s\n' "$url" >>"${FAKE_PUBLIC_RECHECK_CURL_LOG:?}"
case "$url" in
  */v1/status)
    printf '{"status":"ok","worker_version":"test","public_row_dexes":["MINSWAP_V1","MINSWAP_V2","SUNDAESWAP_V3"]}\n' >"$out"
    ;;
  */v1/dex/coverage?network=mainnet|*/v1/dex/coverage?network=preview)
    printf '{"implemented_dexes":["MINSWAP_V1","MINSWAP_V2","SUNDAESWAP_V3"],"public_row_dexes":["MINSWAP_V1","MINSWAP_V2","SUNDAESWAP_V3"]}\n' >"$out"
    ;;
  *)
    echo "unexpected URL: $url" >&2
    exit 3
    ;;
esac
EOF
chmod +x "$fake_curl"

fake_cip26="$TMP/cip26-public-evidence.sh"
cat >"$fake_cip26" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
args="$*"
printf 'cip26 %s\n' "$*" >>"${FAKE_PUBLIC_RECHECK_ARG_LOG:?}"
if [[ "$args" == *"--require-dex-order-detail"* && "$args" == *"--require-dex=MINSWAP_V1"* ]]; then
  echo "cip26 order-detail evidence must not be scoped to default AMM DEXes" >&2
  exit 14
fi
case "${FAKE_PUBLIC_RECHECK_FAIL:-}" in
  cip26) echo "cip26 failed" >&2; exit 11 ;;
esac
echo "✓ public CNT evidence: network=mainnet rows=1 cip26_rows=1"
EOF
chmod +x "$fake_cip26"

fake_dex="$TMP/dex-pair-label-audit.sh"
cat >"$fake_dex" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
out=""
for arg in "$@"; do
  case "$arg" in
    --out=*) out="${arg#--out=}" ;;
  esac
done
printf 'dex %s\n' "$*" >>"${FAKE_PUBLIC_RECHECK_ARG_LOG:?}"
case "${FAKE_PUBLIC_RECHECK_FAIL:-}" in
  dex) echo "dex failed" >&2; exit 12 ;;
esac
[ -n "$out" ] || { echo "missing --out" >&2; exit 2; }
if [ "${FAKE_PUBLIC_RECHECK_EMPTY_DEX_JSON:-0}" != "1" ]; then
  printf '{"status":"ok","network":"mainnet"}\n' >"$out"
fi
echo "✓ DEX pair-label audit: network=mainnet pools=1 pairs=1 volume=1 orderbook_fills=0 trades=1 labels=2 shortened_raw_fallbacks=0"
EOF
chmod +x "$fake_dex"

fake_cnt="$TMP/cnt-label-audit.sh"
cat >"$fake_cnt" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
out=""
for arg in "$@"; do
  case "$arg" in
    --out=*) out="${arg#--out=}" ;;
  esac
done
printf 'cnt %s\n' "$*" >>"${FAKE_PUBLIC_RECHECK_ARG_LOG:?}"
case "${FAKE_PUBLIC_RECHECK_FAIL:-}" in
  cnt) echo "cnt failed" >&2; exit 13 ;;
esac
[ -n "$out" ] || { echo "missing --out" >&2; exit 2; }
printf '{"status":"ok","network":"mainnet"}\n' >"$out"
echo "✓ CNT label audit: network=mainnet tokens=1 detail_rows=1 registry_rows=1 labels=1 shortened_raw_fallbacks=0"
EOF
chmod +x "$fake_cnt"

run_recheck() {
  FAKE_PUBLIC_RECHECK_CURL_LOG="$TMP/curl.log" \
  FAKE_PUBLIC_RECHECK_ARG_LOG="$TMP/args.log" \
  CURL_BIN="$fake_curl" \
  CIP26_PUBLIC_EVIDENCE_BIN="$fake_cip26" \
  DEX_PAIR_LABEL_AUDIT_BIN="$fake_dex" \
  CNT_LABEL_AUDIT_BIN="$fake_cnt" \
    "$ROOT/scripts/public-dex-cnt-recheck.sh" "$@"
}

out_dir="$TMP/evidence"
run_recheck --network=mainnet --api-base=https://example.test --run-id=test-run \
  --out-dir="$out_dir" >"$TMP/good.out"

grep -F "✓ public DEX/CNT recheck evidence: network=mainnet out_dir=$out_dir" "$TMP/good.out" >/dev/null
for artifact in \
  status.json \
  dex-coverage.json \
  cip26-public-evidence.txt \
  dex-pair-label-audit.txt \
  dex-pair-label-audit.json \
  cnt-label-audit.txt \
  cnt-label-audit.json
do
  test -s "$out_dir/$artifact"
done
grep -F 'https://example.test/v1/status' "$TMP/curl.log" >/dev/null
grep -F 'https://example.test/v1/dex/coverage?network=mainnet' "$TMP/curl.log" >/dev/null
grep -F 'cip26 --network=mainnet --api-base=https://example.test --timeout=30 --require-dex-order-detail' "$TMP/args.log" >/dev/null
if grep -E '^cip26 .*--require-dex=MINSWAP_V1' "$TMP/args.log" >/dev/null; then
  echo "did not expect default AMM DEX requirements on the order-detail CIP-26 evidence path" >&2
  exit 1
fi
grep -F 'dex --network=mainnet --api-base=https://example.test --timeout=30 --out='"$out_dir"'/dex-pair-label-audit.json --require-dex=MINSWAP_V1 --require-dex=MINSWAP_V2 --require-dex=SUNDAESWAP_V3' "$TMP/args.log" >/dev/null

: >"$TMP/args.log"
custom_dir="$TMP/custom"
run_recheck --network=preview --api-base=https://example.test --out-dir="$custom_dir" \
  --no-default-dexes --no-require-dex-order-detail --require-dex=WINGRIDERS_V2 --timeout=9 \
  >"$TMP/custom.out"
grep -F 'cip26 --network=preview --api-base=https://example.test --timeout=9 --require-dex=WINGRIDERS_V2' "$TMP/args.log" >/dev/null
if grep -F -- '--require-dex-order-detail' "$TMP/args.log" >/dev/null; then
  echo "did not expect order-detail requirement when disabled" >&2
  exit 1
fi
if grep -F -- '--require-dex=MINSWAP_V1' "$TMP/args.log" >/dev/null; then
  echo "did not expect default mainnet DEXes for preview/no-default run" >&2
  exit 1
fi

if run_recheck --network='mainnet;drop' --out-dir="$TMP/bad-network" >/dev/null 2>"$TMP/bad-network.err"; then
  echo "expected invalid network to fail" >&2
  exit 1
fi
grep -F 'NETWORK must contain only lowercase letters, digits, underscores, or hyphens' "$TMP/bad-network.err" >/dev/null

if FAKE_PUBLIC_RECHECK_FAIL=dex run_recheck --out-dir="$TMP/fail-dex" >"$TMP/fail-dex.out" 2>"$TMP/fail-dex.err"; then
  echo "expected child script failure through tee to fail" >&2
  exit 1
fi
grep -F 'dex failed' "$TMP/fail-dex.out" >/dev/null

if FAKE_PUBLIC_RECHECK_EMPTY_DEX_JSON=1 run_recheck --out-dir="$TMP/empty-json" >/dev/null 2>"$TMP/empty-json.err"; then
  echo "expected missing dex-pair-label-audit.json to fail artifact check" >&2
  exit 1
fi
grep -F 'expected non-empty artifact' "$TMP/empty-json.err" >/dev/null

echo "public-dex-cnt-recheck-test: ok"
