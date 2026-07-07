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
  cat >"$dir/sundae-v3-fast-backfill.properties" <<'EOF'
pool_candidates=2
pool_rows=1
pool_spending_txs=1
order_candidates=1
swap_order_rows=1
spent_order_rows=1
candidate_txs=1
candidate_blocks=1
decoded_blocks=1
swap_rows=1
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
grep -F 'fast_candidate_blocks=1' "$filtered/sundae-v3-backfill.properties" >/dev/null
grep -F 'fast_decoded_blocks=1' "$filtered/sundae-v3-backfill.properties" >/dev/null

missing_summary_raw="$TMP/missing-summary-raw"
write_raw_export "$missing_summary_raw"
rm "$missing_summary_raw/sundae-v3-fast-backfill.properties"
if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$missing_summary_raw" \
  --filtered-dir="$TMP/missing-summary-filtered" \
  --run-id=test_missing_summary \
  --filter-only >"$TMP/missing-summary.out" 2>"$TMP/missing-summary.err"; then
  echo "expected missing fast summary to fail" >&2
  exit 1
fi
grep -F 'missing fast backfill summary' "$TMP/missing-summary.err" >/dev/null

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
cat >"$out_dir/sundae-v3-fast-backfill.properties" <<'EOF_SUMMARY'
pool_candidates=0
pool_rows=0
pool_spending_txs=1
order_candidates=1
swap_order_rows=1
spent_order_rows=1
candidate_txs=1
candidate_blocks=1
decoded_blocks=1
swap_rows=1
EOF_SUMMARY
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
grep -Fx -- '--sundae-v3-fast-backfill' "$TMP/fake.args" >/dev/null
# Passing --off-heap-index selects the LSM source and passes it through, no RocksDB flags.
grep -Fx -- "--off-heap-index=$TMP/offheap" "$TMP/fake.args" >/dev/null
if grep -F -- '--rocksdb-index=' "$TMP/fake.args" >/dev/null; then
  echo "expected the LSM source to omit --rocksdb-index" >&2
  exit 1
fi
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
grep -F 'fast_pool_rows=0' "$fake_filtered/sundae-v3-backfill.properties" >/dev/null
grep -F 'fast_swap_rows=1' "$fake_filtered/sundae-v3-backfill.properties" >/dev/null

fake_curl_dir="$TMP/fake-curl"
mkdir -p "$fake_curl_dir"
cat >"$fake_curl_dir/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
dir="${FAKE_CURL_DIR:?}"
count_file="$dir/count"
count=0
[ -f "$count_file" ] && count="$(cat "$count_file")"
count=$((count + 1))
printf '%s' "$count" >"$count_file"
body="$dir/body-$count"
data_arg=""
url=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --data-binary)
      data_arg="$2"
      shift 2
      ;;
    --max-time)
      shift 2
      ;;
    -*)
      shift
      ;;
    *)
      url="$1"
      shift
      ;;
  esac
done
printf '%s\n' "$url" >>"$dir/urls"
if [ "$data_arg" = "@-" ]; then
  cat >"$body"
else
  printf '%s' "$data_arg" >"$body"
fi
if grep -Fq "SELECT" "$body" \
  && grep -Fq "LEFT JOIN sentry.dex_pool_state AS c" "$body"; then
  case "${FAKE_CURL_RECONCILE:-ok}" in
    missing_swap) printf '0\t1\t0\t0\n' ;;
    duplicate_pool) printf '0\t0\t1\t0\n' ;;
    *) printf '0\t0\t0\t0\n' ;;
  esac
elif grep -Fq "SELECT" "$body" \
  && grep -Fq "(SELECT count() FROM sentry.dex_pool_state_sundae_v3_test_http)" "$body"; then
  printf '1\t1\t0\t0\n'
fi
EOF
chmod +x "$fake_curl_dir/curl"
http_filtered="$TMP/http-filtered"
FAKE_CURL_DIR="$fake_curl_dir" \
PATH="$fake_curl_dir:$PATH" \
CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
"$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$http_filtered" \
  --run-id=test_http \
  --apply-schema >"$TMP/http-load.out"
grep -F 'OK staged Sundae load complete:' "$TMP/http-load.out" >/dev/null
grep -F 'pools=1 swaps=1' "$TMP/http-load.out" >/dev/null
grep -F 'target_missing=0 target_duplicates=0' "$TMP/http-load.out" >/dev/null
if grep -F 'multiquery=1' "$fake_curl_dir/urls" >/dev/null; then
  echo "HTTP mode must split multi-statements instead of using unsupported multiquery=1" >&2
  exit 1
fi
grep -F 'input_format_defaults_for_omitted_fields=1' "$fake_curl_dir/urls" >/dev/null
grep -R -F 'CREATE TABLE sentry.dex_pool_state_sundae_v3_test_http' "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'INSERT INTO sentry.dex_pool_state' "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'INSERT INTO sentry.dex_swap' "$fake_curl_dir"/body-* >/dev/null
grep -R -F "WHERE c.tx_id = '' OR c.tx_id IS NULL" "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'LEFT JOIN sentry.dex_pool_state AS c' "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'INNER JOIN sentry.dex_swap AS c' "$fake_curl_dir"/body-* >/dev/null

if FAKE_CURL_DIR="$fake_curl_dir" \
  FAKE_CURL_RECONCILE=missing_swap \
  PATH="$fake_curl_dir:$PATH" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$TMP/http-missing-swap-filtered" \
  --run-id=test_http \
  >/dev/null 2>"$TMP/http-missing-swap.err"; then
  echo "expected missing canonical Sundae swap key to fail" >&2
  exit 1
fi
grep -F 'canonical dex_swap missing staged Sundae keys: 1' \
  "$TMP/http-missing-swap.err" >/dev/null

if FAKE_CURL_DIR="$fake_curl_dir" \
  FAKE_CURL_RECONCILE=duplicate_pool \
  PATH="$fake_curl_dir:$PATH" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$TMP/http-duplicate-pool-filtered" \
  --run-id=test_http \
  >/dev/null 2>"$TMP/http-duplicate-pool.err"; then
  echo "expected duplicate canonical Sundae pool key to fail" >&2
  exit 1
fi
grep -F 'canonical dex_pool_state has duplicate staged Sundae keys: 1' \
  "$TMP/http-duplicate-pool.err" >/dev/null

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

raw_duplicate_pool="$TMP/raw-duplicate-pool"
write_raw_export "$raw_duplicate_pool"
grep -F '"dex":"SUNDAESWAP_V3"' "$raw_duplicate_pool/dex_pool_state.jsonl" >"$raw_duplicate_pool/duplicate-pool-row"
cat "$raw_duplicate_pool/duplicate-pool-row" >>"$raw_duplicate_pool/dex_pool_state.jsonl"
awk '{ if ($0 == "pool_rows=1") print "pool_rows=2"; else print }' \
  "$raw_duplicate_pool/sundae-v3-fast-backfill.properties" \
  >"$raw_duplicate_pool/sundae-v3-fast-backfill.properties.new"
mv "$raw_duplicate_pool/sundae-v3-fast-backfill.properties.new" "$raw_duplicate_pool/sundae-v3-fast-backfill.properties"
if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_duplicate_pool" \
  --filtered-dir="$TMP/filtered-duplicate-pool" \
  --run-id=test_duplicate_pool \
  --filter-only >"$TMP/duplicate-pool.out" 2>"$TMP/duplicate-pool.err"; then
  echo "expected duplicate Sundae pool keys to fail" >&2
  exit 1
fi
grep -F 'filtered Sundae duplicate pool keys detected: 1' "$TMP/duplicate-pool.err" >/dev/null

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

# --- B4 (#97): RocksDB-primary source selection for the Sundae fast backfill ---

# Default (no source signal) => RocksDB by-policy scan, network-aware primary dir, secondary mode,
# capped block cache: the export gets the RocksDB flags and never --off-heap-index.
fake_rocks="$TMP/rocks-primary"
mkdir -p "$fake_rocks"
FAKE_ARGS_FILE="$TMP/fake-rocks.args" BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --raw-out-dir="$TMP/raw-rocks" \
  --filtered-dir="$TMP/filtered-rocks" \
  --immutabledb="$TMP/immutable" \
  --rocksdb-index="$fake_rocks" \
  --rocksdb-secondary-dir="$TMP/rocks-secondary" \
  --allow-empty-pools \
  --run-id=test_rocks \
  --filter-only >"$TMP/fake-rocks.out"
grep -Fx -- "--rocksdb-index=$fake_rocks" "$TMP/fake-rocks.args" >/dev/null
grep -Fx -- '--rocksdb-read-mode=secondary' "$TMP/fake-rocks.args" >/dev/null
grep -Fx -- "--rocksdb-secondary-dir=$TMP/rocks-secondary" "$TMP/fake-rocks.args" >/dev/null
grep -Fx -- '--sundae-v3-fast-backfill' "$TMP/fake-rocks.args" >/dev/null
if grep -F -- '--off-heap-index=' "$TMP/fake-rocks.args" >/dev/null; then
  echo "expected the RocksDB source to omit --off-heap-index" >&2
  exit 1
fi

# A missing RocksDB primary dir fails loudly (default source).
if BEAN_INDEX_BIN="$fake_bin" "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --raw-out-dir="$TMP/raw-rocks-missing" \
  --filtered-dir="$TMP/filtered-rocks-missing" \
  --immutabledb="$TMP/immutable" \
  --rocksdb-index="$TMP/no-such-rocks" \
  --run-id=test_rocks_missing \
  --filter-only >/dev/null 2>"$TMP/rocks-missing.err"; then
  echo "expected missing rocksdb index dir to fail" >&2
  exit 1
fi
grep -F 'missing rocksdb index dir' "$TMP/rocks-missing.err" >/dev/null

# The LSM fallback still validates its dir.
if BEAN_INDEX_BIN="$fake_bin" "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet \
  --raw-out-dir="$TMP/raw-lsm-missing" \
  --filtered-dir="$TMP/filtered-lsm-missing" \
  --immutabledb="$TMP/immutable" \
  --source=lsm \
  --off-heap-index="$TMP/no-such-lsm" \
  --run-id=test_lsm_missing \
  --filter-only >/dev/null 2>"$TMP/lsm-missing.err"; then
  echo "expected missing off-heap index dir to fail" >&2
  exit 1
fi
grep -F 'missing off-heap index dir' "$TMP/lsm-missing.err" >/dev/null

# Source-selection plan (dry-run): default => rocksdb, network-aware; env / flag => lsm; both =>
# ambiguous; invalid => rejected.
"$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet --dry-run >"$TMP/sun-dry-default.out"
grep -F 'export_source=rocksdb' "$TMP/sun-dry-default.out" >/dev/null
grep -F 'rocksdb_index=/srv/bean-index/rocksdb/mainnet/current' "$TMP/sun-dry-default.out" >/dev/null
grep -F 'rocksdb_read_mode=secondary' "$TMP/sun-dry-default.out" >/dev/null
grep -F 'rocksdb_secondary_dir=/srv/bean-index/scratch/rocks-secondary-mainnet' "$TMP/sun-dry-default.out" >/dev/null
grep -F 'rocksdb_block_cache_mb=256' "$TMP/sun-dry-default.out" >/dev/null

"$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=preview --source=rocksdb --dry-run >"$TMP/sun-dry-preview.out"
grep -F 'rocksdb_index=/srv/bean-index/rocksdb/preview/current' "$TMP/sun-dry-preview.out" >/dev/null
grep -F 'rocksdb_secondary_dir=/srv/bean-index/scratch/rocks-secondary-preview' "$TMP/sun-dry-preview.out" >/dev/null

BEAN_EXPORT_SOURCE=lsm "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet --dry-run >"$TMP/sun-dry-lsm-env.out"
grep -F 'export_source=lsm' "$TMP/sun-dry-lsm-env.out" >/dev/null
grep -F 'off_heap_index=/srv/bean-index/fg/mainnet-lsm-idx' "$TMP/sun-dry-lsm-env.out" >/dev/null

"$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet --off-heap-index="$TMP/offheap" --dry-run >"$TMP/sun-dry-lsm-flag.out"
grep -F 'export_source=lsm' "$TMP/sun-dry-lsm-flag.out" >/dev/null
grep -F "off_heap_index=$TMP/offheap" "$TMP/sun-dry-lsm-flag.out" >/dev/null

if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet --off-heap-index="$TMP/offheap" --rocksdb-index="$fake_rocks" \
  --dry-run >/dev/null 2>"$TMP/sun-dry-ambig.err"; then
  echo "expected ambiguous source (both indexes) to fail" >&2
  exit 1
fi
grep -F 'ambiguous source' "$TMP/sun-dry-ambig.err" >/dev/null

if "$ROOT/scripts/sundae-v3-backfill-load.sh" \
  --network=mainnet --source=bogus --dry-run >/dev/null 2>"$TMP/sun-dry-bad-source.err"; then
  echo "expected invalid --source to fail" >&2
  exit 1
fi
grep -F "source must be 'rocksdb' or 'lsm'" "$TMP/sun-dry-bad-source.err" >/dev/null

echo "OK sundae-v3-backfill-load smoke"
