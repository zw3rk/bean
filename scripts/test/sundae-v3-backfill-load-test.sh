#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

write_raw_export() {
  local dir="$1"
  mkdir -p "$dir"
  cat >"$dir/dex_pool_state.jsonl" <<'EOF'
{"network":"mainnet","dex":"MINSWAP_V1","pool_id":"min","asset_a":"lovelace","reserve_a":1,"asset_b":"aa.4d494e","reserve_b":2,"fee_numerator":3,"fee_denominator":1000,"slot_no":10,"block_no":1,"tx_id":"01"}
{"network":"mainnet","dex":"SUNDAESWAP_V3","pool_id":"sun","asset_a":"aa.4e49474854","reserve_a":10,"asset_b":"bb.5553444d","reserve_b":20,"fee_numerator":5,"fee_denominator":10000,"bid_fee_numerator":5,"bid_fee_denominator":10000,"ask_fee_numerator":7,"ask_fee_denominator":10000,"slot_no":20,"block_no":2,"tx_id":"02"}
EOF
  cat >"$dir/dex_swap.jsonl" <<'EOF'
{"network":"mainnet","dex":"MINSWAP_V1","pool_id":"min","pair":"SUNDAESWAP_V3_TEST|aa.4d494e","asset_in":"lovelace","amount_in":1,"asset_out":"aa.4d494e","amount_out":2,"ada_volume":1,"slot_no":10,"block_no":1,"tx_id":"01","order_ref":"","order_gross_input":0,"order_gross_output":0,"order_min_output":0,"order_payout":0,"order_fee_side":""}
{"network":"mainnet","dex":"SUNDAESWAP_V3","pool_id":"sun","pair":"aa.4e49474854|bb.5553444d","asset_in":"aa.4e49474854","amount_in":100,"asset_out":"bb.5553444d","amount_out":90,"ada_volume":0,"slot_no":20,"block_no":2,"tx_id":"02","order_ref":"abcd#0","order_gross_input":100,"order_gross_output":90,"order_min_output":80,"order_payout":90,"order_fee_side":"symmetric"}
EOF
}

raw="$TMP/raw"
filtered="$TMP/filtered"
write_raw_export "$raw"

"$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$filtered" \
  --run-id=test_run \
  --filter-only >"$TMP/filter.out"

grep -F 'OK filtered Sundae rows: pools=1 swaps=1' "$TMP/filter.out" >/dev/null
grep -F '"dex":"SUNDAESWAP_V3"' "$filtered/dex_pool_state.jsonl" >/dev/null
grep -F '"ask_fee_numerator":7' "$filtered/dex_pool_state.jsonl" >/dev/null
grep -F '"dex":"SUNDAESWAP_V3"' "$filtered/dex_swap.jsonl" >/dev/null
if grep -F '"dex":"MINSWAP_V1"' "$filtered/dex_pool_state.jsonl" "$filtered/dex_swap.jsonl" >/dev/null; then
  echo "filtered output leaked Minswap rows" >&2
  exit 1
fi
grep -F 'filtered_pool_rows=1' "$filtered/sundae-v3-backfill.properties" >/dev/null
grep -F 'raw_swap_other_dex_rows=1' "$filtered/sundae-v3-backfill.properties" >/dev/null

fake_bin="$TMP/fake-bean-index"
cat >"$fake_bin" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$@" >"${FAKE_ARGS_FILE:?}"
out_dir=""
for arg in "$@"; do
  case "$arg" in
    --out-dir=*) out_dir="${arg#--out-dir=}" ;;
  esac
done
[ -n "$out_dir" ] || exit 1
mkdir -p "$out_dir"
cat >"$out_dir/dex_swap.jsonl" <<'JSON'
{"network":"mainnet","dex":"SUNDAESWAP_V3","pool_id":"sun","pair":"aa.4e49474854|bb.5553444d","asset_in":"aa.4e49474854","amount_in":100,"asset_out":"bb.5553444d","amount_out":90,"ada_volume":0,"slot_no":20,"block_no":2,"tx_id":"02","order_ref":"abcd#0","order_gross_input":100,"order_gross_output":90,"order_min_output":80,"order_payout":90,"order_fee_side":"symmetric"}
JSON
EOF
chmod +x "$fake_bin"
mkdir -p "$TMP/immutable" "$TMP/offheap"
fake_raw="$TMP/raw-dex-only"
fake_filtered="$TMP/filtered-dex-only"
FAKE_ARGS_FILE="$TMP/fake.args" BEAN_INDEX_BIN="$fake_bin" "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --raw-out-dir="$fake_raw" \
  --filtered-dir="$fake_filtered" \
  --immutabledb="$TMP/immutable" \
  --off-heap-index="$TMP/offheap" \
  --allow-empty-pools \
  --run-id=test_dex_only \
  --filter-only >"$TMP/fake-filter.out"
grep -Fx -- '--dex-only' "$TMP/fake.args" >/dev/null
grep -Fx -- '--dex=SUNDAESWAP_V3' "$TMP/fake.args" >/dev/null
grep -Fx -- '--experimental-sundae-v3-context-trades' "$TMP/fake.args" >/dev/null
grep -F 'OK filtered Sundae rows: pools=0 swaps=1' "$TMP/fake-filter.out" >/dev/null
[ -f "$fake_filtered/dex_pool_state.jsonl" ] || {
  echo "expected empty filtered pool file" >&2
  exit 1
}
[ ! -s "$fake_filtered/dex_pool_state.jsonl" ] || {
  echo "expected empty filtered pool file for context-only export" >&2
  exit 1
}
grep -F 'raw_pool_other_dex_rows=0' "$fake_filtered/sundae-v3-backfill.properties" >/dev/null
grep -F 'raw_swap_other_dex_rows=0' "$fake_filtered/sundae-v3-backfill.properties" >/dev/null

raw_no_sundae="$TMP/raw-no-sundae"
mkdir -p "$raw_no_sundae"
grep -F '"dex":"MINSWAP_V1"' "$raw/dex_pool_state.jsonl" >"$raw_no_sundae/dex_pool_state.jsonl"
grep -F '"dex":"MINSWAP_V1"' "$raw/dex_swap.jsonl" >"$raw_no_sundae/dex_swap.jsonl"
if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_no_sundae" \
  --filtered-dir="$TMP/filtered-no-sundae" \
  --allow-empty-pools \
  --run-id=test_no_sundae \
  --filter-only >/dev/null 2>&1; then
  echo "expected no-Sundae export to fail" >&2
  exit 1
fi

raw_empty_order="$TMP/raw-empty-order"
write_raw_export "$raw_empty_order"
sed 's/"order_ref":"abcd#0"/"order_ref":""/' "$raw_empty_order/dex_swap.jsonl" >"$raw_empty_order/dex_swap.jsonl.new"
mv "$raw_empty_order/dex_swap.jsonl.new" "$raw_empty_order/dex_swap.jsonl"
if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_empty_order" \
  --filtered-dir="$TMP/filtered-empty-order" \
  --run-id=test_empty_order \
  --filter-only >/dev/null 2>&1; then
  echo "expected empty order_ref Sundae export to fail" >&2
  exit 1
fi

raw_duplicate="$TMP/raw-duplicate"
write_raw_export "$raw_duplicate"
grep -F '"dex":"SUNDAESWAP_V3"' "$raw_duplicate/dex_swap.jsonl" >"$raw_duplicate/duplicate-row"
cat "$raw_duplicate/duplicate-row" >>"$raw_duplicate/dex_swap.jsonl"
if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_duplicate" \
  --filtered-dir="$TMP/filtered-duplicate" \
  --run-id=test_duplicate \
  --filter-only >/dev/null 2>&1; then
  echo "expected duplicate Sundae swap keys to fail" >&2
  exit 1
fi

raw_tmp="$TMP/raw-tmp"
write_raw_export "$raw_tmp"
printf 'partial\n' >"$raw_tmp/dex_swap.jsonl.tmp"
if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_tmp" \
  --filtered-dir="$TMP/filtered-tmp" \
  --run-id=test_tmp \
  --filter-only >/dev/null 2>&1; then
  echo "expected tmp leftover export to fail" >&2
  exit 1
fi

if "$ROOT/scripts/sundae-v3-backfill-load.sh" --network='mainnet;drop' --dry-run >/dev/null 2>&1; then
  echo "expected bad network to fail" >&2
  exit 1
fi

echo "OK sundae-v3-backfill-load smoke"
