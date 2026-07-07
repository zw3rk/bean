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
{"network":"mainnet","dex":"WINGRIDERS_V2","pool_id":"wing","asset_a":"lovelace","reserve_a":100,"asset_b":"026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.57696e67526964657273","reserve_b":200,"fee_numerator":35,"fee_denominator":10000,"bid_fee_numerator":35,"bid_fee_denominator":10000,"ask_fee_numerator":35,"ask_fee_denominator":10000,"slot_no":20,"block_no":2,"tx_id":"02"}
EOF
  cat >"$dir/dex_swap.jsonl" <<'EOF'
{"network":"mainnet","dex":"MINSWAP_V1","pool_id":"min","pair":"lovelace|aa.4d494e","asset_in":"lovelace","amount_in":1,"asset_out":"aa.4d494e","amount_out":2,"ada_volume":1,"slot_no":10,"block_no":1,"tx_id":"01","order_ref":"","order_gross_input":0,"order_gross_output":0,"order_min_output":0,"order_payout":0,"order_fee_side":""}
{"network":"mainnet","dex":"WINGRIDERS_V2","pool_id":"wing","pair":"lovelace|026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.57696e67526964657273","asset_in":"lovelace","amount_in":100,"asset_out":"026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570.57696e67526964657273","amount_out":90,"ada_volume":100,"slot_no":20,"block_no":2,"tx_id":"02","order_ref":"","order_gross_input":0,"order_gross_output":0,"order_min_output":0,"order_payout":0,"order_fee_side":""}
EOF
}

raw="$TMP/raw"
filtered="$TMP/filtered"
write_raw_export "$raw"

"$ROOT/scripts/wingriders-v2-backfill-load.sh" --help >"$TMP/help.out" 2>&1
grep -F 'public_row_dexes plus filtered WingRiders route rows' "$TMP/help.out" >/dev/null
grep -F 'required DEX/CNT label evidence' "$TMP/help.out" >/dev/null

"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --run-id=test_dry_run \
  --dry-run >"$TMP/dry-run.out"
grep -F 'public_row_dexes_required=WINGRIDERS_V2' "$TMP/dry-run.out" >/dev/null
grep -F 'required_public_evidence=scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2' \
  "$TMP/dry-run.out" >/dev/null
grep -F 'required_label_evidence=dex-pair-label-audit,cnt-label-audit' \
  "$TMP/dry-run.out" >/dev/null

"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$filtered" \
  --run-id=test_run \
  --filter-only >"$TMP/filter.out"

grep -F 'OK filtered WingRiders rows: pools=1 swaps=1' "$TMP/filter.out" >/dev/null
grep -F '"dex":"WINGRIDERS_V2"' "$filtered/dex_pool_state.jsonl" >/dev/null
grep -F '"fee_numerator":35' "$filtered/dex_pool_state.jsonl" >/dev/null
grep -F '"dex":"WINGRIDERS_V2"' "$filtered/dex_swap.jsonl" >/dev/null
grep -F '"order_ref":""' "$filtered/dex_swap.jsonl" >/dev/null
if grep -F '"dex":"MINSWAP_V1"' "$filtered/dex_pool_state.jsonl" "$filtered/dex_swap.jsonl" >/dev/null; then
  echo "filtered output leaked Minswap rows" >&2
  exit 1
fi
grep -F 'filtered_pool_rows=1' "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'filtered_swap_rows=1' "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'raw_swap_other_dex_rows=1' "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_row_dexes_required=WINGRIDERS_V2' \
  "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'required_public_evidence=scripts/dex-cnt-operational-evidence.sh --require-dex=WINGRIDERS_V2' \
  "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'required_label_evidence=dex-pair-label-audit,cnt-label-audit' \
  "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_coverage_ready=false' "$filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_coverage_blocker=clickhouse_load_not_run' "$filtered/wingriders-v2-backfill.properties" >/dev/null

if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$TMP/dry-claim-filtered" \
  --run-id=test_dry_claim \
  --claim-public-coverage \
  --dry-run >"$TMP/dry-claim.out" 2>"$TMP/dry-claim.err"; then
  echo "expected public coverage claim dry-run to require route evidence" >&2
  exit 1
fi
grep -F 'missing --public-route-evidence for --claim-public-coverage' "$TMP/dry-claim.err" >/dev/null

public_evidence="$TMP/wing-public-evidence.txt"
cat >"$public_evidence" <<'EOF'
public CNT evidence: network=mainnet rows=1 cip26_rows=1
public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2 public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2
public required DEX evidence: dex=WINGRIDERS_V2 pools=1 pairs=1 volume=1
EOF

"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$TMP/dry-good-filtered" \
  --run-id=test_dry_good \
  --public-route-evidence="$public_evidence" \
  --claim-public-coverage \
  --dry-run >"$TMP/dry-good.out"
grep -F "public_route_evidence_file=$public_evidence" "$TMP/dry-good.out" >/dev/null
grep -F 'claim_public_coverage=1' "$TMP/dry-good.out" >/dev/null

raw_shared_pool="$TMP/raw-shared-pool"
filtered_shared_pool="$TMP/filtered-shared-pool"
write_raw_export "$raw_shared_pool"
shared_pool_second_swap="$(
  grep -F '"dex":"WINGRIDERS_V2"' "$raw_shared_pool/dex_swap.jsonl" \
    | sed 's/"order_ref":""/"order_ref":"second-order"/'
)"
printf '%s\n' "$shared_pool_second_swap" >>"$raw_shared_pool/dex_swap.jsonl"
"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_shared_pool" \
  --filtered-dir="$filtered_shared_pool" \
  --run-id=test_shared_pool \
  --filter-only >"$TMP/shared-pool-filter.out"
grep -F 'OK filtered WingRiders rows: pools=1 swaps=2' \
  "$TMP/shared-pool-filter.out" >/dev/null
grep -F 'filtered_swap_rows=2' \
  "$filtered_shared_pool/wingriders-v2-backfill.properties" >/dev/null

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
cat >"$out_dir/dex_pool_state.jsonl" <<'JSON'
{"network":"mainnet","dex":"WINGRIDERS_V2","pool_id":"wing","asset_a":"lovelace","reserve_a":100,"asset_b":"aa.575254","reserve_b":200,"fee_numerator":35,"fee_denominator":10000,"slot_no":20,"block_no":2,"tx_id":"02"}
JSON
cat >"$out_dir/dex_swap.jsonl" <<'JSON'
{"network":"mainnet","dex":"WINGRIDERS_V2","pool_id":"wing","pair":"lovelace|aa.575254","asset_in":"lovelace","amount_in":100,"asset_out":"aa.575254","amount_out":90,"ada_volume":100,"slot_no":20,"block_no":2,"tx_id":"02","order_ref":"","order_gross_input":0,"order_gross_output":0,"order_min_output":0,"order_payout":0,"order_fee_side":""}
JSON
EOF
chmod +x "$fake_bin"
mkdir -p "$TMP/immutable"
mkdir -p "$TMP/offheap-index"
fake_raw="$TMP/raw-dex-only"
fake_filtered="$TMP/filtered-dex-only"
FAKE_ARGS_FILE="$TMP/fake.args" BEAN_INDEX_BIN="$fake_bin" "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --raw-out-dir="$fake_raw" \
  --filtered-dir="$fake_filtered" \
  --immutabledb="$TMP/immutable" \
  --off-heap-index="$TMP/offheap-index" \
  --run-id=test_dex_only \
  --filter-only >"$TMP/fake-filter.out"
grep -Fx -- '--dex-only' "$TMP/fake.args" >/dev/null
grep -Fx -- '--dex=WINGRIDERS_V2' "$TMP/fake.args" >/dev/null
# Passing --off-heap-index selects the LSM source and passes it through, no RocksDB flags.
grep -Fx -- "--off-heap-index=$TMP/offheap-index" "$TMP/fake.args" >/dev/null
if grep -F -- '--rocksdb-index=' "$TMP/fake.args" >/dev/null; then
  echo "expected the LSM source to omit --rocksdb-index" >&2
  exit 1
fi
grep -F 'OK filtered WingRiders rows: pools=1 swaps=1' "$TMP/fake-filter.out" >/dev/null
grep -F 'raw_pool_other_dex_rows=0' "$fake_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'raw_swap_other_dex_rows=0' "$fake_filtered/wingriders-v2-backfill.properties" >/dev/null

# B4 (#97) default: no source flags => RocksDB primary, network-aware dir, secondary mode, capped
# cache — the export gets the RocksDB flags and never --off-heap-index.
fake_rocks="$TMP/rocks-primary"
mkdir -p "$fake_rocks"
FAKE_ARGS_FILE="$TMP/fake-rocks.args" BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --raw-out-dir="$TMP/raw-rocks" \
  --filtered-dir="$TMP/filtered-rocks" \
  --immutabledb="$TMP/immutable" \
  --rocksdb-index="$fake_rocks" \
  --rocksdb-secondary-dir="$TMP/rocks-secondary" \
  --run-id=test_rocks \
  --filter-only >"$TMP/fake-rocks.out"
grep -Fx -- "--rocksdb-index=$fake_rocks" "$TMP/fake-rocks.args" >/dev/null
grep -Fx -- '--rocksdb-read-mode=secondary' "$TMP/fake-rocks.args" >/dev/null
grep -Fx -- "--rocksdb-secondary-dir=$TMP/rocks-secondary" "$TMP/fake-rocks.args" >/dev/null
if grep -F -- '--off-heap-index=' "$TMP/fake-rocks.args" >/dev/null; then
  echo "expected the RocksDB source to omit --off-heap-index" >&2
  exit 1
fi

# A missing RocksDB primary dir fails loudly (default source).
if BEAN_INDEX_BIN="$fake_bin" "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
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
if BEAN_INDEX_BIN="$fake_bin" "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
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

# Source-selection plan (dry-run): default => rocksdb, network-aware; --off-heap-index => lsm;
# --source=lsm => lsm; both indexes without --source => ambiguous; invalid --source rejected.
"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet --dry-run >"$TMP/wr-dry-default.out"
grep -F 'export_source=rocksdb' "$TMP/wr-dry-default.out" >/dev/null
grep -F 'rocksdb_index=/srv/bean-index/rocksdb/mainnet/current' "$TMP/wr-dry-default.out" >/dev/null
grep -F 'rocksdb_read_mode=secondary' "$TMP/wr-dry-default.out" >/dev/null
grep -F 'rocksdb_secondary_dir=/srv/bean-index/scratch/rocks-secondary-mainnet' "$TMP/wr-dry-default.out" >/dev/null
grep -F 'rocksdb_block_cache_mb=256' "$TMP/wr-dry-default.out" >/dev/null

"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=preview --source=rocksdb --dry-run >"$TMP/wr-dry-preview.out"
grep -F 'rocksdb_index=/srv/bean-index/rocksdb/preview/current' "$TMP/wr-dry-preview.out" >/dev/null
grep -F 'rocksdb_secondary_dir=/srv/bean-index/scratch/rocks-secondary-preview' "$TMP/wr-dry-preview.out" >/dev/null

BEAN_EXPORT_SOURCE=lsm "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet --dry-run >"$TMP/wr-dry-lsm-env.out"
grep -F 'export_source=lsm' "$TMP/wr-dry-lsm-env.out" >/dev/null
grep -F 'off_heap_index=/srv/bean-index/fg/mainnet-lsm-idx' "$TMP/wr-dry-lsm-env.out" >/dev/null

"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet --off-heap-index="$TMP/offheap-index" --dry-run >"$TMP/wr-dry-lsm-flag.out"
grep -F 'export_source=lsm' "$TMP/wr-dry-lsm-flag.out" >/dev/null
grep -F "off_heap_index=$TMP/offheap-index" "$TMP/wr-dry-lsm-flag.out" >/dev/null

if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet --off-heap-index="$TMP/offheap-index" --rocksdb-index="$fake_rocks" \
  --dry-run >/dev/null 2>"$TMP/wr-dry-ambig.err"; then
  echo "expected ambiguous source (both indexes) to fail" >&2
  exit 1
fi
grep -F 'ambiguous source' "$TMP/wr-dry-ambig.err" >/dev/null

if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet --source=bogus --dry-run >/dev/null 2>"$TMP/wr-dry-bad-source.err"; then
  echo "expected invalid --source to fail" >&2
  exit 1
fi
grep -F "source must be 'rocksdb' or 'lsm'" "$TMP/wr-dry-bad-source.err" >/dev/null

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
  && grep -Fq "FORMAT TSV" "$body" \
  && grep -Fq "FROM sentry.dex_pool_state FINAL" "$body"; then
  case "${FAKE_CURL_RECONCILE:-ok}" in
    missing_swap) printf '0\t1\t0\t0\n' ;;
    duplicate_pool) printf '0\t0\t1\t0\n' ;;
    *) printf '0\t0\t0\t0\n' ;;
  esac
elif grep -Fq "SELECT" "$body" \
  && grep -Fq "(SELECT count() FROM sentry.dex_pool_state_wingriders_v2_" "$body"; then
  printf '1\t1\t0\t0\t0\n'
fi
EOF
chmod +x "$fake_curl_dir/curl"
http_filtered="$TMP/http-filtered"
FAKE_CURL_DIR="$fake_curl_dir" \
PATH="$fake_curl_dir:$PATH" \
CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$http_filtered" \
  --run-id=test_http \
  --apply-schema >"$TMP/http-load.out"
grep -F 'OK staged WingRiders load complete:' "$TMP/http-load.out" >/dev/null
grep -F 'pools=1 swaps=1' "$TMP/http-load.out" >/dev/null
grep -F 'target_missing=0 target_duplicates=0' "$TMP/http-load.out" >/dev/null
if grep -F 'multiquery=1' "$fake_curl_dir/urls" >/dev/null; then
  echo "HTTP mode must split multi-statements instead of using unsupported multiquery=1" >&2
  exit 1
fi
grep -F 'input_format_defaults_for_omitted_fields=1' "$fake_curl_dir/urls" >/dev/null
grep -R -F 'CREATE TABLE sentry.dex_pool_state_wingriders_v2_test_http' "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'INSERT INTO sentry.dex_pool_state' "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'INSERT INTO sentry.dex_swap' "$fake_curl_dir"/body-* >/dev/null
grep -R -F "WHERE c.tx_id = '' OR c.tx_id IS NULL" "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'FROM sentry.dex_pool_state FINAL' "$fake_curl_dir"/body-* >/dev/null
grep -R -F 'INNER JOIN sentry.dex_swap AS c' "$fake_curl_dir"/body-* >/dev/null
grep -F 'public_coverage_ready=false' "$http_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_coverage_blocker=missing_public_route_evidence' \
  "$http_filtered/wingriders-v2-backfill.properties" >/dev/null

http_public_filtered="$TMP/http-public-filtered"
FAKE_CURL_DIR="$fake_curl_dir" \
PATH="$fake_curl_dir:$PATH" \
CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
"$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$http_public_filtered" \
  --run-id=test_http_public \
  --public-route-evidence="$public_evidence" \
  --claim-public-coverage >"$TMP/http-public-load.out"
grep -F 'OK WingRiders public coverage evidence:' "$TMP/http-public-load.out" >/dev/null
grep -F 'public_coverage_ready=true' "$http_public_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'clickhouse_load_verified=true' "$http_public_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_evidence_public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2' \
  "$http_public_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_evidence_filtered_pools=1' "$http_public_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_evidence_filtered_pairs=1' "$http_public_filtered/wingriders-v2-backfill.properties" >/dev/null
grep -F 'public_evidence_filtered_volume=1' "$http_public_filtered/wingriders-v2-backfill.properties" >/dev/null

bad_coverage_evidence="$TMP/wing-public-evidence-missing-coverage.txt"
cat >"$bad_coverage_evidence" <<'EOF'
public CNT evidence: network=mainnet rows=1 cip26_rows=1
public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2 public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3
public required DEX evidence: dex=WINGRIDERS_V2 pools=1 pairs=1 volume=1
EOF
if FAKE_CURL_DIR="$fake_curl_dir" \
  PATH="$fake_curl_dir:$PATH" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
    --network=mainnet \
    --export-dir="$raw" \
    --filtered-dir="$TMP/http-public-missing-coverage-filtered" \
    --run-id=test_http_public_missing_coverage \
    --public-route-evidence="$bad_coverage_evidence" \
    --claim-public-coverage >"$TMP/http-public-missing-coverage.out" 2>"$TMP/http-public-missing-coverage.err"; then
  echo "expected WingRiders public claim to fail without coverage public_row_dexes evidence" >&2
  exit 1
fi
grep -F 'public route evidence does not list WINGRIDERS_V2 in public_row_dexes' \
  "$TMP/http-public-missing-coverage.err" >/dev/null

bad_route_evidence="$TMP/wing-public-evidence-missing-route.txt"
cat >"$bad_route_evidence" <<'EOF'
public CNT evidence: network=mainnet rows=1 cip26_rows=1
public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2 public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2
EOF
if FAKE_CURL_DIR="$fake_curl_dir" \
  PATH="$fake_curl_dir:$PATH" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
    --network=mainnet \
    --export-dir="$raw" \
    --filtered-dir="$TMP/http-public-missing-route-filtered" \
    --run-id=test_http_public_missing_route \
    --public-route-evidence="$bad_route_evidence" \
    --claim-public-coverage >"$TMP/http-public-missing-route.out" 2>"$TMP/http-public-missing-route.err"; then
  echo "expected WingRiders public claim to fail without filtered route evidence" >&2
  exit 1
fi
grep -F 'public route evidence is missing filtered WINGRIDERS_V2 route proof' \
  "$TMP/http-public-missing-route.err" >/dev/null

if FAKE_CURL_DIR="$fake_curl_dir" \
  FAKE_CURL_RECONCILE=missing_swap \
  PATH="$fake_curl_dir:$PATH" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$TMP/http-missing-swap-filtered" \
  --run-id=test_http \
  >/dev/null 2>"$TMP/http-missing-swap.err"; then
  echo "expected missing canonical WingRiders swap key to fail" >&2
  exit 1
fi
grep -F 'canonical dex_swap missing staged WingRiders keys: 1' \
  "$TMP/http-missing-swap.err" >/dev/null

if FAKE_CURL_DIR="$fake_curl_dir" \
  FAKE_CURL_RECONCILE=duplicate_pool \
  PATH="$fake_curl_dir:$PATH" \
  CLICKHOUSE_HTTP_URL="http://clickhouse.example:8123/" \
  "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw" \
  --filtered-dir="$TMP/http-duplicate-pool-filtered" \
  --run-id=test_http \
  >/dev/null 2>"$TMP/http-duplicate-pool.err"; then
  echo "expected duplicate canonical WingRiders pool key to fail" >&2
  exit 1
fi
grep -F 'canonical dex_pool_state FINAL has duplicate WingRiders pools: 1' \
  "$TMP/http-duplicate-pool.err" >/dev/null

raw_no_wing="$TMP/raw-no-wing"
mkdir -p "$raw_no_wing"
grep -F '"dex":"MINSWAP_V1"' "$raw/dex_pool_state.jsonl" >"$raw_no_wing/dex_pool_state.jsonl"
grep -F '"dex":"MINSWAP_V1"' "$raw/dex_swap.jsonl" >"$raw_no_wing/dex_swap.jsonl"
if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_no_wing" \
  --filtered-dir="$TMP/filtered-no-wing" \
  --run-id=test_no_wing \
  --filter-only >/dev/null 2>&1; then
  echo "expected no-WingRiders export to fail" >&2
  exit 1
fi

raw_wrong_network="$TMP/raw-wrong-network"
write_raw_export "$raw_wrong_network"
sed 's/"network":"mainnet","dex":"WINGRIDERS_V2"/"network":"preview","dex":"WINGRIDERS_V2"/g' \
  "$raw_wrong_network/dex_swap.jsonl" >"$raw_wrong_network/dex_swap.jsonl.new"
mv "$raw_wrong_network/dex_swap.jsonl.new" "$raw_wrong_network/dex_swap.jsonl"
if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_wrong_network" \
  --filtered-dir="$TMP/filtered-wrong-network" \
  --run-id=test_wrong_network \
  --filter-only >/dev/null 2>&1; then
  echo "expected wrong-network WingRiders export to fail" >&2
  exit 1
fi

raw_duplicate="$TMP/raw-duplicate"
write_raw_export "$raw_duplicate"
grep -F '"dex":"WINGRIDERS_V2"' "$raw_duplicate/dex_swap.jsonl" >"$raw_duplicate/duplicate-row"
cat "$raw_duplicate/duplicate-row" >>"$raw_duplicate/dex_swap.jsonl"
if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_duplicate" \
  --filtered-dir="$TMP/filtered-duplicate" \
  --run-id=test_duplicate \
  --filter-only >/dev/null 2>&1; then
  echo "expected duplicate WingRiders swap keys to fail" >&2
  exit 1
fi

raw_orphan_swap="$TMP/raw-orphan-swap"
write_raw_export "$raw_orphan_swap"
sed 's/"tx_id":"02","order_ref":""/"tx_id":"03","order_ref":""/g' \
  "$raw_orphan_swap/dex_swap.jsonl" >"$raw_orphan_swap/dex_swap.jsonl.new"
mv "$raw_orphan_swap/dex_swap.jsonl.new" "$raw_orphan_swap/dex_swap.jsonl"
if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_orphan_swap" \
  --filtered-dir="$TMP/filtered-orphan-swap" \
  --run-id=test_orphan_swap \
  --filter-only >/dev/null 2>"$TMP/orphan-swap.err"; then
  echo "expected WingRiders swap without matching pool state to fail" >&2
  exit 1
fi
grep -F 'filtered WingRiders dex_swap rows missing matching dex_pool_state rows: 1' \
  "$TMP/orphan-swap.err" >/dev/null

raw_tmp="$TMP/raw-tmp"
write_raw_export "$raw_tmp"
printf 'partial\n' >"$raw_tmp/dex_swap.jsonl.tmp"
if "$ROOT/scripts/wingriders-v2-backfill-load.sh" \
  --network=mainnet \
  --export-dir="$raw_tmp" \
  --filtered-dir="$TMP/filtered-tmp" \
  --run-id=test_tmp \
  --filter-only >/dev/null 2>&1; then
  echo "expected tmp leftover export to fail" >&2
  exit 1
fi

if "$ROOT/scripts/wingriders-v2-backfill-load.sh" --network='mainnet;drop' --dry-run >/dev/null 2>&1; then
  echo "expected bad network to fail" >&2
  exit 1
fi

echo "OK wingriders-v2-backfill-load smoke"
