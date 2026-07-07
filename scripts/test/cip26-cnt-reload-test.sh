#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
SERVER_PID=
trap 'kill "$SERVER_PID" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT

make_repo() {
  local repo="$1"
  mkdir -p "$repo/mappings"
  printf '{"subject":"abcd","ticker":{"value":"ABCD"}}\n' >"$repo/mappings/abcd.json"
  git -C "$repo" init --quiet
  git -C "$repo" config user.email test@example.invalid
  git -C "$repo" config user.name test
  git -C "$repo" add mappings/abcd.json
  git -C "$repo" commit --quiet -m init
}

fake_bin="$TMP/fake-bean-index"
cat >"$fake_bin" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
out=""
mode="${FAKE_EXPORT_MODE:-metadata}"
for arg in "$@"; do
  case "$arg" in
    --out-dir=*) out="${arg#--out-dir=}" ;;
    --cnt-only|--network=*|--off-heap-index=*|--cip26-dir=*|--cnt-work-dir=*) ;;
    --rocksdb-index=*|--rocksdb-read-mode=*|--rocksdb-secondary-dir=*) ;;
    *) echo "unexpected arg: $arg" >&2; exit 2 ;;
  esac
done
[ -n "$out" ] || { echo "missing out dir" >&2; exit 2; }
mkdir -p "$out"
# Record the resolved export args + the block-cache env so the wrapper's source selection can be
# asserted (B4 RocksDB-primary flip).
printf '%s\n' "$@" >"$out/export-args.txt"
printf '%s\n' "${BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB:-}" >"$out/block-cache.txt"
case "$mode" in
  metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    ;;
  no_metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"","decimals":0,"name":""}\n' >"$out/cnt_asset.jsonl"
    ;;
  whitespace_metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"   ","decimals":0,"name":"   "}\n' >"$out/cnt_asset.jsonl"
    ;;
  wrong_network)
    printf '{"network":"preview","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    ;;
  mixed_network)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    printf '{"network":"preview","policy_id":"cc","asset_name":"dd","fingerprint":"asset1y","supply":2,"holder_count":2,"first_mint_slot":2,"ticker":"WXYZ","decimals":0,"name":"WXYZ Token"}\n' >>"$out/cnt_asset.jsonl"
    ;;
  dex_file)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    printf 'bad\n' >"$out/dex_swap.jsonl"
    ;;
  orderbook_file)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    printf 'bad\n' >"$out/dex_orderbook_fill.jsonl"
    ;;
  *) echo "bad fake mode: $mode" >&2; exit 2 ;;
esac
EOF
chmod +x "$fake_bin"

fake_ch="$TMP/clickhouse-client"
cat >"$fake_ch" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

query=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --query|--multiquery)
      if [ "$1" = "--query" ]; then
        shift
        query="${1:-}"
      fi
      ;;
    --input_format_defaults_for_omitted_fields=1) ;;
  esac
  shift || true
done

if [[ "$query" == *"count() AS rows"* && "$query" == *"uniqExact"* && "$query" == *"cip26_rows"* ]]; then
  printf '1\t1\t1\n'
elif [[ "$query" == *"core field"* ]]; then
  printf '0\n'
elif [[ "$query" == *"INNER JOIN"* && "$query" == *"holder_count"* ]]; then
  printf '0\n'
elif [[ "$query" == *"SELECT count() FROM sentry.cnt_asset WHERE network"* ]]; then
  printf '1\n'
elif [[ "$query" == *"trim(ticker) != '' OR trim(name) != '' OR decimals != 0"* && "$query" == *"SELECT count()"* ]]; then
  printf '1\n'
elif [[ "$query" == *"HAVING count() > 1"* ]]; then
  printf '0\n'
else
  printf 'ok\n'
fi
EOF
chmod +x "$fake_ch"

server_js="$TMP/server.mjs"
cat >"$server_js" <<'EOF'
import http from "node:http";

const hosky = {
  network: "mainnet",
  policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
  asset_name: "484f534b59",
  fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
  supply: "1000000000000001",
  holder_count: "153340",
  first_mint_slot: "44584222",
  ticker: "HOSKY",
  decimals: 6,
  name: "HOSKY Token",
  asset_name_label: "HOSKY",
  label: "HOSKY",
};
const pawChicoin = {
  network: "mainnet",
  dex: "MINSWAP_V1",
  asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
  asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
  asset_a_label: "PAW",
  asset_b_label: "CHICOIN",
  pair_label: "PAW/CHICOIN",
};
const aggregatePair = {
  network: "mainnet",
  dex: "MINSWAP_V2",
  asset_a: "lovelace",
  asset_b: "29d222ce763455e3d7a09a665ce554f00ac89d2e99a1a83d267170c6.4d494e",
  asset_a_label: "ADA",
  asset_b_label: "MIN",
  pair_label: "ADA/MIN",
};
const volumeRow = {
  network: "mainnet",
  dex: "MINSWAP_V2",
  pair: "ada|29d222ce763455e3d7a09a665ce554f00ac89d2e99a1a83d267170c6.4d494e",
  pair_label: "ADA/MIN",
  ada_volume: "123456",
  trades: 42,
};
const exactSundaeTrade = {
  network: "mainnet",
  dex: "SUNDAESWAP_V3",
  pool_id: "sun",
  pair: "aa.4e49474854|bb.5553444d",
  pair_label: "NIGHT/USDM",
  asset_in: "aa.4e49474854",
  asset_in_label: "NIGHT",
  amount_in: "9660600159",
  asset_out: "bb.5553444d",
  asset_out_label: "USDM",
  amount_out: "299818735",
  tx_id: "ecbc105be75abe9c8bb6925943a5ff0e973bec30ccd7feaa001dc4f9e8a9606f",
  order_ref: "11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0",
  order_gross_input: "9660600159",
  order_gross_output: "299818735",
  order_min_output: "299000000",
  order_payout: "299818735",
  order_fee_side: "symmetric",
};
const coverage = {
  network: "mainnet",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
};

function response(pathname) {
  if (pathname === "/v1/cnt/tokens") return [hosky];
  if (pathname === "/v1/cnt/token") return [hosky];
  if (pathname === "/v1/dex/pools") return [pawChicoin];
  if (pathname === "/v1/dex/pairs") return [aggregatePair];
  if (pathname === "/v1/dex/volume") return [volumeRow];
  if (pathname === "/v1/dex/trades") return [exactSundaeTrade];
  if (pathname === "/v1/dex/coverage") return coverage;
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const body = response(url.pathname);
  const notFound = !Array.isArray(body) && body && typeof body === "object" && "error" in body;
  res.writeHead(notFound ? 404 : 200, { "content-type": "application/json" });
  res.end(JSON.stringify(body));
});

server.listen(0, "127.0.0.1", () => {
  console.log(server.address().port);
});
EOF

repo="$TMP/registry"
make_repo "$repo"
off_heap="$TMP/offheap"
mkdir -p "$off_heap"

BEAN_INDEX_BIN="$fake_bin" \
EXPECTED_CNT_ROWS=1 \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --registry-repo="file://$repo" \
  --registry-ref=HEAD \
  --off-heap-index="$off_heap" \
  --out-dir="$TMP/out-good" \
  --run-id=test_run \
  --export-only >"$TMP/good.out"

grep -F 'CNT export validated: rows=1 cip26_rows=1' "$TMP/good.out" >/dev/null
test -f "$TMP/mirror/source.properties"
grep -F "repo=file://$repo" "$TMP/mirror/source.properties" >/dev/null
grep -F 'ref=HEAD' "$TMP/mirror/source.properties" >/dev/null
grep -F "commit=" "$TMP/mirror/source.properties" >/dev/null
grep -E '^refreshed_at=[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$' "$TMP/mirror/source.properties" >/dev/null
grep -F "mapping_count=1" "$TMP/mirror/source.properties" >/dev/null
grep -E '^mappings_sha256=[0-9a-f]{64}$' "$TMP/mirror/source.properties" >/dev/null
grep -F "cip26_dir=$TMP/mirror/mappings" "$TMP/mirror/source.properties" >/dev/null
test -f "$TMP/out-good/cnt_asset.jsonl"
test ! -e "$TMP/out-good/dex_swap.jsonl"
test -f "$TMP/out-good/cip26-source.properties"
grep -F "repo=file://$repo" "$TMP/out-good/cip26-source.properties" >/dev/null
grep -F 'ref=HEAD' "$TMP/out-good/cip26-source.properties" >/dev/null
grep -E '^commit=[0-9a-f]{40}$' "$TMP/out-good/cip26-source.properties" >/dev/null
grep -E '^refreshed_at=[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$' "$TMP/out-good/cip26-source.properties" >/dev/null
grep -F 'mapping_count=1' "$TMP/out-good/cip26-source.properties" >/dev/null
grep -E '^mappings_sha256=[0-9a-f]{64}$' "$TMP/out-good/cip26-source.properties" >/dev/null
grep -F "cip26_dir=$TMP/mirror/mappings" "$TMP/out-good/cip26-source.properties" >/dev/null
test -f "$TMP/out-good/cnt-reload-evidence.properties"
grep -F 'network=mainnet' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'run_id=test_run' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'mode=export-only' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F "registry_mirror=$TMP/mirror" "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F "cip26_source_file=$TMP/out-good/cip26-source.properties" "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F "output_file_path=$TMP/out-good/cnt_asset.jsonl" "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'exported_rows=1' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'exported_cip26_rows=1' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'expected_cnt_rows=1' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'require_cip26_metadata=1' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
grep -F 'export_only=1' "$TMP/out-good/cnt-reload-evidence.properties" >/dev/null
valid_digest="$(awk -F= '$1 == "mappings_sha256" { print $2 }' "$TMP/mirror/source.properties")"

stale_mirror="$TMP/stale-mirror"
mkdir -p "$stale_mirror/mappings"
cp "$repo/mappings/abcd.json" "$stale_mirror/mappings/abcd.json"
mkdir -p "$TMP/out-stale-mirror"
printf 'commit=old-success\n' >"$TMP/out-stale-mirror/cip26-source.properties"
printf 'mode=full-reload\n' >"$TMP/out-stale-mirror/cnt-reload-evidence.properties"
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$stale_mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-stale-mirror" \
    --run-id=test_stale_mirror \
    --export-only >"$TMP/stale-mirror.out" 2>"$TMP/stale-mirror.err"; then
  echo "expected reused CIP-26 mirror without source metadata to fail" >&2
  exit 1
fi
grep -F 'missing CIP-26 registry source metadata' "$TMP/stale-mirror.err" >/dev/null
test ! -e "$TMP/out-stale-mirror/cnt_asset.jsonl"
test ! -e "$TMP/out-stale-mirror/cip26-source.properties"
test ! -e "$TMP/out-stale-mirror/cnt-reload-evidence.properties"

valid_commit=0123456789abcdef0123456789abcdef01234567

invalid_commit_mirror="$TMP/invalid-commit-mirror"
mkdir -p "$invalid_commit_mirror/mappings"
cp "$repo/mappings/abcd.json" "$invalid_commit_mirror/mappings/abcd.json"
cat >"$invalid_commit_mirror/source.properties" <<EOF
repo=file://test-registry
ref=HEAD
commit=abc123
refreshed_at=2026-06-29T00:00:00Z
mapping_count=1
mappings_sha256=$valid_digest
cip26_dir=$invalid_commit_mirror/mappings
EOF
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$invalid_commit_mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-invalid-commit-mirror" \
    --run-id=test_invalid_commit_mirror \
    --export-only >"$TMP/invalid-commit-mirror.out" 2>"$TMP/invalid-commit-mirror.err"; then
  echo "expected reused CIP-26 mirror with invalid source commit to fail" >&2
  exit 1
fi
grep -F 'invalid commit: abc123' "$TMP/invalid-commit-mirror.err" >/dev/null
test ! -e "$TMP/out-invalid-commit-mirror/cnt_asset.jsonl"

missing_digest_mirror="$TMP/missing-digest-mirror"
mkdir -p "$missing_digest_mirror/mappings"
cp "$repo/mappings/abcd.json" "$missing_digest_mirror/mappings/abcd.json"
cat >"$missing_digest_mirror/source.properties" <<EOF
repo=file://test-registry
ref=HEAD
commit=$valid_commit
refreshed_at=2026-06-29T00:00:00Z
mapping_count=1
cip26_dir=$missing_digest_mirror/mappings
EOF
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$missing_digest_mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-missing-digest-mirror" \
    --run-id=test_missing_digest_mirror \
    --export-only >"$TMP/missing-digest-mirror.out" 2>"$TMP/missing-digest-mirror.err"; then
  echo "expected reused CIP-26 mirror without mappings digest to fail" >&2
  exit 1
fi
grep -F 'invalid mappings_sha256: <empty>' "$TMP/missing-digest-mirror.err" >/dev/null
test ! -e "$TMP/out-missing-digest-mirror/cnt_asset.jsonl"

bad_source_mirror="$TMP/bad-source-mirror"
mkdir -p "$bad_source_mirror/mappings"
cp "$repo/mappings/abcd.json" "$bad_source_mirror/mappings/abcd.json"
cat >"$bad_source_mirror/source.properties" <<EOF
repo=file://test-registry
ref=HEAD
commit=$valid_commit
refreshed_at=2026-06-29T00:00:00Z
mapping_count=2
mappings_sha256=$valid_digest
cip26_dir=$bad_source_mirror/mappings
EOF
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$bad_source_mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-bad-source-mirror" \
    --run-id=test_bad_source_mirror \
    --export-only >"$TMP/bad-source-mirror.out" 2>"$TMP/bad-source-mirror.err"; then
  echo "expected reused CIP-26 mirror with stale source mapping_count to fail" >&2
  exit 1
fi
grep -F 'mapping_count mismatch: recorded=2 actual=1' "$TMP/bad-source-mirror.err" >/dev/null
test ! -e "$TMP/out-bad-source-mirror/cnt_asset.jsonl"

digest_mismatch_mirror="$TMP/digest-mismatch-mirror"
mkdir -p "$digest_mismatch_mirror/mappings"
cp "$repo/mappings/abcd.json" "$digest_mismatch_mirror/mappings/abcd.json"
cat >"$digest_mismatch_mirror/source.properties" <<EOF
repo=file://test-registry
ref=HEAD
commit=$valid_commit
refreshed_at=2026-06-29T00:00:00Z
mapping_count=1
mappings_sha256=0000000000000000000000000000000000000000000000000000000000000000
cip26_dir=$digest_mismatch_mirror/mappings
EOF
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$digest_mismatch_mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-digest-mismatch-mirror" \
    --run-id=test_digest_mismatch_mirror \
    --export-only >"$TMP/digest-mismatch-mirror.out" 2>"$TMP/digest-mismatch-mirror.err"; then
  echo "expected reused CIP-26 mirror with mismatched mappings digest to fail" >&2
  exit 1
fi
grep -F 'mappings_sha256 mismatch' "$TMP/digest-mismatch-mirror.err" >/dev/null
test ! -e "$TMP/out-digest-mismatch-mirror/cnt_asset.jsonl"

wrong_dir_mirror="$TMP/wrong-dir-mirror"
mkdir -p "$wrong_dir_mirror/mappings"
cp "$repo/mappings/abcd.json" "$wrong_dir_mirror/mappings/abcd.json"
cat >"$wrong_dir_mirror/source.properties" <<EOF
repo=file://test-registry
ref=HEAD
commit=$valid_commit
refreshed_at=2026-06-29T00:00:00Z
mapping_count=1
mappings_sha256=$valid_digest
cip26_dir=$TMP/other-mappings
EOF
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$wrong_dir_mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-wrong-dir-mirror" \
    --run-id=test_wrong_dir_mirror \
    --export-only >"$TMP/wrong-dir-mirror.out" 2>"$TMP/wrong-dir-mirror.err"; then
  echo "expected reused CIP-26 mirror with mismatched cip26_dir to fail" >&2
  exit 1
fi
grep -F 'cip26_dir mismatch' "$TMP/wrong-dir-mirror.err" >/dev/null
test ! -e "$TMP/out-wrong-dir-mirror/cnt_asset.jsonl"

node "$server_js" >"$TMP/port" &
SERVER_PID=$!
for _ in $(seq 1 100); do
  [ -s "$TMP/port" ] && break
  sleep 0.05
done
[ -s "$TMP/port" ] || { echo "fake API did not start" >&2; exit 1; }
API_BASE="http://127.0.0.1:$(cat "$TMP/port")"

BEAN_INDEX_BIN="$fake_bin" \
EXPECTED_CNT_ROWS=1 \
PATH="$TMP:$PATH" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --off-heap-index="$off_heap" \
  --out-dir="$TMP/out-reload" \
  --run-id=test_reload \
  --public-api-base="$API_BASE" >"$TMP/reload.out"

grep -F 'CIP-26 CNT reload complete' "$TMP/reload.out" >/dev/null
grep -F 'public mainnet HOSKY evidence: label=HOSKY' "$TMP/out-reload/public-route-evidence.txt" >/dev/null
grep -F 'CNT label audit: network=mainnet' "$TMP/out-reload/cnt-label-audit.txt" >/dev/null
test -s "$TMP/out-reload/cnt-label-audit.json"
test -f "$TMP/out-reload/cip26-source.properties"
grep -F "repo=file://$repo" "$TMP/out-reload/cip26-source.properties" >/dev/null
grep -F 'mapping_count=1' "$TMP/out-reload/cip26-source.properties" >/dev/null
grep -E '^mappings_sha256=[0-9a-f]{64}$' "$TMP/out-reload/cip26-source.properties" >/dev/null
test -f "$TMP/out-reload/cnt-reload-evidence.properties"
grep -F 'network=mainnet' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'run_id=test_reload' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'mode=full-reload' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'export_only=0' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'exported_rows=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'exported_cip26_rows=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'expected_cnt_rows=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'require_cip26_metadata=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'clickhouse_stage_table=sentry.cnt_asset_reload_test_reload_cip26' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'clickhouse_backup_table=sentry.cnt_asset_before_cip26_test_reload_cip26' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'stage_rows=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'stage_distinct_key_count=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F 'stage_cip26_rows=1' "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F "public_route_evidence_file=$TMP/out-reload/public-route-evidence.txt" "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F "cnt_label_audit_file=$TMP/out-reload/cnt-label-audit.txt" "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null
grep -F "cnt_label_audit_json_file=$TMP/out-reload/cnt-label-audit.json" "$TMP/out-reload/cnt-reload-evidence.properties" >/dev/null

mkdir -p "$TMP/out-wrong-network"
printf 'commit=old-success\n' >"$TMP/out-wrong-network/cip26-source.properties"
printf 'mode=export-only\n' >"$TMP/out-wrong-network/cnt-reload-evidence.properties"
if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=wrong_network \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-wrong-network" \
    --run-id=test_wrong_network \
    --export-only >"$TMP/wrong-network.out" 2>"$TMP/wrong-network.err"; then
  echo "expected wrong-network CNT export row to fail" >&2
  exit 1
fi
grep -F 'CNT export row 1 network "preview" differs from requested network "mainnet"' "$TMP/wrong-network.err" >/dev/null
test ! -e "$TMP/out-wrong-network/cip26-source.properties"
test ! -e "$TMP/out-wrong-network/cnt-reload-evidence.properties"

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=mixed_network EXPECTED_CNT_ROWS=2 \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-mixed-network" \
    --run-id=test_mixed_network \
    --export-only >"$TMP/mixed-network.out" 2>"$TMP/mixed-network.err"; then
  echo "expected mixed-network CNT export rows to fail" >&2
  exit 1
fi
grep -F 'CNT export row 2 network "preview" differs from requested network "mainnet"' "$TMP/mixed-network.err" >/dev/null

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=no_metadata \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-no-metadata" \
    --run-id=test_no_metadata \
    --export-only >/dev/null 2>&1; then
  echo "expected no-metadata export to fail" >&2
  exit 1
fi

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=whitespace_metadata \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-whitespace-metadata" \
    --run-id=test_whitespace_metadata \
    --export-only >"$TMP/whitespace-metadata.out" 2>"$TMP/whitespace-metadata.err"; then
  echo "expected whitespace-only metadata export to fail" >&2
  exit 1
fi
grep -F 'CNT export has no CIP-26 metadata rows' "$TMP/whitespace-metadata.err" >/dev/null

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=dex_file \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-dex-file" \
    --run-id=test_dex_file \
    --export-only >/dev/null 2>&1; then
  echo "expected cnt-only export with dex file to fail" >&2
  exit 1
fi

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=orderbook_file \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-orderbook-file" \
    --run-id=test_orderbook_file \
    --export-only >"$TMP/orderbook-file.out" 2>"$TMP/orderbook-file.err"; then
  echo "expected cnt-only export with order-book fill file to fail" >&2
  exit 1
fi
grep -F -- '--cnt-only export unexpectedly wrote' "$TMP/orderbook-file.err" >/dev/null
grep -F 'dex_orderbook_fill.jsonl' "$TMP/orderbook-file.err" >/dev/null

"$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --off-heap-index="$off_heap" \
  --out-dir="$TMP/dry-run" \
  --run-id=dry_run \
  --dry-run \
  -- --password=supersecret --password othersecret --user default >"$TMP/dry-run.out"
grep -F 'clickhouse_args=--password=<redacted> --password <redacted> --user default' \
  "$TMP/dry-run.out" >/dev/null
if grep -F 'supersecret' "$TMP/dry-run.out" >/dev/null || grep -F 'othersecret' "$TMP/dry-run.out" >/dev/null; then
  echo "expected reload dry-run output to redact clickhouse-client password arguments" >&2
  exit 1
fi

if "$ROOT/scripts/cip26-cnt-reload.sh" --network='mainnet;drop' --dry-run >/dev/null 2>&1; then
  echo "expected bad network to fail" >&2
  exit 1
fi

# --- B4: RocksDB-primary source selection (ADR-0039) ---

# Default (no source signal) resolves to the live node's RocksDB store, network-aware primary dir,
# secondary read-mode, and a network-scoped scratch dir.
"$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --out-dir="$TMP/dry-default" \
  --run-id=dry_default \
  --dry-run >"$TMP/dry-default.out"
grep -F 'export_source=rocksdb' "$TMP/dry-default.out" >/dev/null
grep -F 'rocksdb_index=/srv/bean-index/rocksdb/mainnet/current' "$TMP/dry-default.out" >/dev/null
grep -F 'rocksdb_read_mode=secondary' "$TMP/dry-default.out" >/dev/null
grep -F 'rocksdb_secondary_dir=/srv/bean-index/scratch/rocks-secondary-mainnet' "$TMP/dry-default.out" >/dev/null
grep -F 'rocksdb_block_cache_mb=256' "$TMP/dry-default.out" >/dev/null

# Escape hatch 1: BEAN_EXPORT_SOURCE=lsm reverts to the LSM oracle/fallback.
BEAN_EXPORT_SOURCE=lsm "$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --out-dir="$TMP/dry-lsm-env" \
  --run-id=dry_lsm_env \
  --dry-run >"$TMP/dry-lsm-env.out"
grep -F 'export_source=lsm' "$TMP/dry-lsm-env.out" >/dev/null
grep -F 'off_heap_index=/srv/bean-index/fg/mainnet-lsm-idx' "$TMP/dry-lsm-env.out" >/dev/null

# Escape hatch 2: an explicit --off-heap-index selects the LSM with no env.
"$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --off-heap-index="$off_heap" \
  --out-dir="$TMP/dry-lsm-flag" \
  --run-id=dry_lsm_flag \
  --dry-run >"$TMP/dry-lsm-flag.out"
grep -F 'export_source=lsm' "$TMP/dry-lsm-flag.out" >/dev/null
grep -F "off_heap_index=$off_heap" "$TMP/dry-lsm-flag.out" >/dev/null

# --source=rocksdb is network-aware for a non-mainnet network.
"$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=preview \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --source=rocksdb \
  --out-dir="$TMP/dry-preview" \
  --run-id=dry_preview \
  --dry-run >"$TMP/dry-preview.out"
grep -F 'export_source=rocksdb' "$TMP/dry-preview.out" >/dev/null
grep -F 'rocksdb_index=/srv/bean-index/rocksdb/preview/current' "$TMP/dry-preview.out" >/dev/null
grep -F 'rocksdb_secondary_dir=/srv/bean-index/scratch/rocks-secondary-preview' "$TMP/dry-preview.out" >/dev/null

# Ambiguous: both --off-heap-index and --rocksdb-index without --source must fail.
if "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --rocksdb-index="$TMP/rocks" \
    --out-dir="$TMP/dry-ambig" \
    --run-id=dry_ambig \
    --dry-run >/dev/null 2>"$TMP/dry-ambig.err"; then
  echo "expected ambiguous source (both indexes) to fail" >&2
  exit 1
fi
grep -F 'ambiguous source' "$TMP/dry-ambig.err" >/dev/null

# Invalid --source rejected.
if "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet --source=bogus --dry-run >/dev/null 2>"$TMP/dry-bad-source.err"; then
  echo "expected invalid --source to fail" >&2
  exit 1
fi
grep -F "source must be 'rocksdb' or 'lsm'" "$TMP/dry-bad-source.err" >/dev/null

# Real RocksDB export-only run: the wrapper passes the RocksDB flags, caps the block cache, records
# the source in the evidence, and never emits --off-heap-index.
rocks_dir="$TMP/rocks-primary"
mkdir -p "$rocks_dir"
BEAN_INDEX_BIN="$fake_bin" \
EXPECTED_CNT_ROWS=1 \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --skip-registry-refresh \
  --rocksdb-index="$rocks_dir" \
  --rocksdb-secondary-dir="$TMP/rocks-secondary" \
  --out-dir="$TMP/out-rocks" \
  --run-id=test_rocks \
  --export-only >"$TMP/rocks.out"
grep -F 'CNT export validated: rows=1 cip26_rows=1' "$TMP/rocks.out" >/dev/null
grep -F -- "--rocksdb-index=$rocks_dir" "$TMP/out-rocks/export-args.txt" >/dev/null
grep -F -- '--rocksdb-read-mode=secondary' "$TMP/out-rocks/export-args.txt" >/dev/null
grep -F -- "--rocksdb-secondary-dir=$TMP/rocks-secondary" "$TMP/out-rocks/export-args.txt" >/dev/null
if grep -F -- '--off-heap-index=' "$TMP/out-rocks/export-args.txt" >/dev/null; then
  echo "expected RocksDB export to omit --off-heap-index" >&2
  exit 1
fi
grep -Fx '256' "$TMP/out-rocks/block-cache.txt" >/dev/null
grep -F 'export_source=rocksdb' "$TMP/out-rocks/cnt-reload-evidence.properties" >/dev/null

# Missing RocksDB primary dir fails loudly.
if BEAN_INDEX_BIN="$fake_bin" \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --rocksdb-index="$TMP/no-such-rocks" \
    --out-dir="$TMP/out-rocks-missing" \
    --run-id=test_rocks_missing \
    --export-only >/dev/null 2>"$TMP/rocks-missing.err"; then
  echo "expected missing rocksdb index dir to fail" >&2
  exit 1
fi
grep -F 'missing rocksdb index dir' "$TMP/rocks-missing.err" >/dev/null

echo "✓ cip26-cnt-reload smoke"
