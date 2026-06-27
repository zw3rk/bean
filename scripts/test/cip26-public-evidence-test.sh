#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'kill "$SERVER_PID" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT

SERVER_PID=
server_js="$TMP/server.mjs"
mode_file="$TMP/mode"
printf 'good\n' >"$mode_file"
cat >"$server_js" <<'EOF'
import fs from "node:fs";
import http from "node:http";

const modeFile = process.env.FAKE_API_MODE_FILE;
const hosky = {
  network: "mainnet",
  policy_id: "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
  asset_name: "484f534b59",
  fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
  supply: "1000000000000001",
  holder_count: "153340",
  first_mint_slot: "44584222",
  ticker: "HOSKY",
  decimals: 0,
  name: "HOSKY Token",
  asset_name_label: "HOSKY",
  label: "HOSKY",
};
const pawChicoin = {
  network: "mainnet",
  dex: "MINSWAP_V1",
  pool_id: "0aa457ab6be1e3087b802f0e2455f051c1feea8a75244dc7ba1d51e376ab7684",
  asset_a: "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157",
  asset_b: "be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
  asset_a_label: "PAW",
  asset_b_label: "CHICOIN",
  pair_label: "PAW/CHICOIN",
};
const dexCoverage = {
  network: "mainnet",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
  current_production_rows: "Production DEX rows currently come from Minswap V1/V2 and SundaeSwap V3 decoders.",
  next_decoders: ["WINGRIDERS"],
};
const leakedCip67Pair = {
  network: "mainnet",
  asset_a: "000de140f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0.504f4f4c",
  asset_b: "0014df10aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.5553444d",
  asset_a_label: "000de140",
  asset_b_label: "0014df10",
  pair_label: "000de140/0014df10",
};
const topAggregatePair = {
  network: "mainnet",
  asset_a: "lovelace",
  asset_b: "29d222ce763455e3d7a09a665ce554f00ac89d2e99a1a83d267170c6.4d494e",
  asset_a_label: "ADA",
  asset_b_label: "MIN",
  pair_label: "ADA/MIN",
  pool_count: 4,
  reserve_a: "4101270290161",
  reserve_b: "211151890809440",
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
  ada_volume: "0",
  slot_no: "123",
  block_no: "456",
  tx_id: "ecbc105be75abe9c8bb6925943a5ff0e973bec30ccd7feaa001dc4f9e8a9606f",
  order_ref: "11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0",
  order_gross_input: "9660600159",
  order_gross_output: "299818735",
  order_min_output: "299000000",
  order_payout: "299818735",
  order_fee_side: "symmetric",
};

function responseRows(pathname) {
  const mode = modeFile ? fs.readFileSync(modeFile, "utf8").trim() : "good";
  if (pathname === "/v1/cnt/tokens") {
    if (mode === "no-metadata") {
      return [{ ...hosky, ticker: "", name: "", label: "HOSKY" }];
    }
    if (mode === "raw-hosky") {
      return [{ ...hosky, ticker: "", name: "", label: hosky.fingerprint }];
    }
    return [hosky];
  }
  if (pathname === "/v1/dex/pools") {
    if (mode === "missing-paw-pools") {
      return [];
    }
    if (mode === "raw-dex-pools") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "be18c25cdb", pair_label: "7ccb5f1c63/be18c25cdb" }];
    }
    if (mode === "cip67-pools") {
      return [pawChicoin, leakedCip67Pair];
    }
    return [pawChicoin];
  }
  if (pathname === "/v1/dex/pairs") {
    if (mode === "raw-dex-pairs") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "be18c25cdb", pair_label: "7ccb5f1c63/be18c25cdb" }];
    }
    if (mode === "cip67-pairs") {
      return [pawChicoin, leakedCip67Pair];
    }
    return [topAggregatePair];
  }
  if (pathname === "/v1/dex/coverage") {
    if (mode === "missing-minswap-v2") {
      return { ...dexCoverage, implemented_dexes: ["MINSWAP_V1", "SUNDAESWAP_V3"] };
    }
    if (mode === "missing-sundae-v3") {
      return { ...dexCoverage, implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2"] };
    }
    return dexCoverage;
  }
  if (pathname === "/v1/dex/trades") {
    if (mode === "no-order-detail") {
      return [{ ...exactSundaeTrade, order_ref: "" }];
    }
    if (mode === "bad-order-detail-amount") {
      return [{ ...exactSundaeTrade, order_min_output: "0" }];
    }
    if (mode === "missing-order-detail-fee") {
      return [{ ...exactSundaeTrade, order_fee_side: "" }];
    }
    if (mode === "raw-order-detail-label") {
      return [{ ...exactSundaeTrade, asset_in_label: "aa4e49474854" }];
    }
    return [exactSundaeTrade];
  }
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const body = responseRows(url.pathname);
  const notFound = !Array.isArray(body) && body && typeof body === "object" && "error" in body;
  res.writeHead(notFound ? 404 : 200, { "content-type": "application/json" });
  res.end(JSON.stringify(body));
});

server.listen(0, "127.0.0.1", () => {
  console.log(server.address().port);
});
EOF

FAKE_API_MODE_FILE="$mode_file" node "$server_js" >"$TMP/port" &
SERVER_PID=$!
for _ in $(seq 1 100); do
  [ -s "$TMP/port" ] && break
  sleep 0.05
done
[ -s "$TMP/port" ] || { echo "fake API did not start" >&2; exit 1; }
API_BASE="http://127.0.0.1:$(cat "$TMP/port")"

"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/good.out"

grep -F 'public CNT evidence: network=mainnet rows=1 cip26_rows=1' "$TMP/good.out" >/dev/null
grep -F 'public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3' "$TMP/good.out" >/dev/null
grep -F 'public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=1000000000000001 holders=153340' "$TMP/good.out" >/dev/null
grep -F 'public mainnet DEX pools evidence: pair_label=PAW/CHICOIN' "$TMP/good.out" >/dev/null
grep -F 'public mainnet DEX pairs evidence: checked 1 aggregate row(s) for raw-label leaks' "$TMP/good.out" >/dev/null

"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >"$TMP/order-detail.out"

grep -F 'public DEX order-detail evidence: rows=1' "$TMP/order-detail.out" >/dev/null

printf 'no-metadata\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail without registry metadata" >&2
  exit 1
fi

printf 'raw-hosky\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with raw HOSKY label" >&2
  exit 1
fi

printf 'raw-dex-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with raw DEX pools pair label" >&2
  exit 1
fi

printf 'missing-paw-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail without PAW/CHICOIN on DEX pools" >&2
  exit 1
fi

printf 'raw-dex-pairs\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with raw DEX pairs pair label" >&2
  exit 1
fi

printf 'cip67-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with leaked DEX pools CIP-67 prefix" >&2
  exit 1
fi

printf 'cip67-pairs\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with leaked DEX pairs CIP-67 prefix" >&2
  exit 1
fi

printf 'missing-minswap-v2\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail without MINSWAP_V2 coverage" >&2
  exit 1
fi

printf 'missing-sundae-v3\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail without SUNDAESWAP_V3 coverage" >&2
  exit 1
fi

printf 'no-order-detail\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >/dev/null 2>&1; then
  echo "expected public evidence to fail without populated order_ref" >&2
  exit 1
fi

printf 'bad-order-detail-amount\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >/dev/null 2>&1; then
  echo "expected public evidence to fail with invalid order-detail amount" >&2
  exit 1
fi

printf 'missing-order-detail-fee\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >/dev/null 2>&1; then
  echo "expected public evidence to fail without order-detail fee side" >&2
  exit 1
fi

printf 'raw-order-detail-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >/dev/null 2>&1; then
  echo "expected public evidence to fail with raw order-detail asset label" >&2
  exit 1
fi

echo "✓ cip26-public-evidence smoke"
