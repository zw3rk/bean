#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

idx="$TMP/index"
out="$TMP/out"
mkdir -p "$idx"

fake_gradle="$TMP/fake-gradle"
cat >"$fake_gradle" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

task=""
prop=""
for arg in "$@"; do
  case "$arg" in
    :bean-index:*) task="$arg" ;;
    -P*=*) prop="${arg#*=}" ;;
  esac
done
out=""
for word in $prop; do
  case "$word" in --out=*) out="${word#*=}" ;; esac
done
if [ -z "$out" ]; then
  echo "missing --out in fake gradle args" >&2
  exit 2
fi

case "$task" in
  :bean-index:muesliOrderBookAudit)
    cat >"$out" <<'JSON'
{"status":"complete","order_candidates":7,"spend_status":{"spent":5},"redeemers":{"full_match":0,"cancel":0,"malformed":5}}
JSON
    ;;
  :bean-index:muesliAmmOneSideDepositAudit)
    cat >"$out" <<'JSON'
{"status":"complete","batch_order_candidates":9,"spent_batch_orders":8,"malformed_batch_orders":9,"steps":{"one_side_deposit":0}}
JSON
    ;;
  :bean-index:geniusYieldOrderBookAudit)
    cat >"$out" <<'JSON'
{"status":"complete","config":{"decoded":3},"references":{"candidates":4},"orders":{"candidates":0},"order_redeemers":{"fill":0,"cancel":0,"malformed":0}}
JSON
    ;;
  :bean-index:splashSpectrumConsumedOrderAudit)
    case "$prop" in
      *--stop-after-requirements*--require-before-pool-context*--require-after-pool-context*) ;;
      *) echo "missing Splash requirement flags" >&2; exit 2 ;;
    esac
    cat >"$out" <<'JSON'
{"status":"complete","requirements_satisfied":true,"scan":{"complete":false,"stop_reason":"requirements_satisfied"},"pool_context":{"consumed_txs_with_before_and_after_pool_context":1,"requirements_satisfied_tx_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}
JSON
    ;;
  *)
    echo "unexpected fake gradle task: $task" >&2
    exit 2
    ;;
esac
printf 'fake stdout for %s\n' "$task"
EOF
chmod +x "$fake_gradle"

GRADLE_CMD="$fake_gradle" \
  "$ROOT/scripts/cnt-dex-full-index-audit.sh" \
    --off-heap-index="$idx" \
    --out-dir="$out" \
    --progress-every=1 \
    >"$TMP/script.out"

grep -F "wrote $out/audit-matrix.tsv" "$TMP/script.out" >/dev/null
for base in \
  muesli-orderbook \
  muesli-amm-one-side-deposit \
  geniusyield-orderbook \
  splash-spectrum-consumed-order; do
  test -s "$out/$base.stdout"
  test -f "$out/$base.stderr"
  test -s "$out/$base.command.txt"
  test -s "$out/$base.start_utc"
  test -s "$out/$base.end_utc"
done

grep -F $'muesli-orderbook\t0\tcomplete\tblocked_no_full_match_or_cancel_redeemer' \
  "$out/audit-matrix.tsv" >/dev/null
grep -F $'muesli-amm-one-side-deposit\t0\tcomplete\tblocked_no_one_side_deposit' \
  "$out/audit-matrix.tsv" >/dev/null
grep -F $'geniusyield-orderbook\t0\tcomplete\tblocked_no_order_candidate_or_redeemer' \
  "$out/audit-matrix.tsv" >/dev/null
grep -F $'splash-spectrum-consumed-order\t0\tcomplete\trequirements_satisfied' \
  "$out/audit-matrix.tsv" >/dev/null
grep -F 'same_tx_context=1' "$out/audit-matrix.tsv" >/dev/null

bad="$TMP/bad"
if GRADLE_CMD="$fake_gradle" \
  "$ROOT/scripts/cnt-dex-full-index-audit.sh" \
    --off-heap-index="$bad" \
    --out-dir="$TMP/bad-out" \
    >"$TMP/bad.out" 2>"$TMP/bad.err"; then
  echo "expected missing off-heap index to fail" >&2
  exit 1
fi
grep -F "off-heap index does not exist" "$TMP/bad.err" >/dev/null

echo "cnt-dex-full-index-audit test ok"
