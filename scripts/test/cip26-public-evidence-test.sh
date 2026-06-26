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
    if (mode === "raw-dex") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "be18c25cdb", pair_label: "7ccb5f1c63/be18c25cdb" }];
    }
    return [pawChicoin];
  }
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const body = responseRows(url.pathname);
  res.writeHead(Array.isArray(body) ? 200 : 404, { "content-type": "application/json" });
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
grep -F 'public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=1000000000000001 holders=153340' "$TMP/good.out" >/dev/null
grep -F 'public mainnet DEX evidence: pair_label=PAW/CHICOIN' "$TMP/good.out" >/dev/null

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

printf 'raw-dex\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with raw DEX pair label" >&2
  exit 1
fi

echo "✓ cip26-public-evidence smoke"
