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
    *) echo "unexpected arg: $arg" >&2; exit 2 ;;
  esac
done
[ -n "$out" ] || { echo "missing out dir" >&2; exit 2; }
mkdir -p "$out"
case "$mode" in
  metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    ;;
  no_metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"","decimals":0,"name":""}\n' >"$out/cnt_asset.jsonl"
    ;;
  dex_file)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    printf 'bad\n' >"$out/dex_swap.jsonl"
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
elif [[ "$query" == *"ticker != '' OR name != '' OR decimals != 0"* && "$query" == *"SELECT count()"* ]]; then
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
const coverage = {
  network: "mainnet",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
};

function response(pathname) {
  if (pathname === "/v1/cnt/tokens") return [hosky];
  if (pathname === "/v1/cnt/token") return [hosky];
  if (pathname === "/v1/dex/pools") return [pawChicoin];
  if (pathname === "/v1/dex/pairs") return [aggregatePair];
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
test -f "$TMP/out-good/cnt_asset.jsonl"
test ! -e "$TMP/out-good/dex_swap.jsonl"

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

if "$ROOT/scripts/cip26-cnt-reload.sh" --network='mainnet;drop' --dry-run >/dev/null 2>&1; then
  echo "expected bad network to fail" >&2
  exit 1
fi

echo "✓ cip26-cnt-reload smoke"
