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
const requestLog = process.env.FAKE_API_REQUEST_LOG;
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
const registryToken = {
  network: "mainnet",
  policy_id: "1234567890abcdef1234567890abcdef1234567890abcdef12345678",
  asset_name: "524157",
  fingerprint: "asset1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqtfkpf6",
  supply: "42",
  holder_count: "7",
  first_mint_slot: "44584223",
  ticker: "RAW",
  decimals: 0,
  name: "Raw Label Regression Token",
  asset_name_label: "RAW",
  label: "RAW",
};
const printableToken = {
  network: "mainnet",
  policy_id: "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  asset_name: "5052494e54",
  fingerprint: "asset1print0000000000000000000000000000000000000",
  supply: "42",
  holder_count: "7",
  first_mint_slot: "44584224",
  ticker: "",
  decimals: 0,
  name: "",
  asset_name_label: "PRINT",
  label: "PRINT",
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
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
  current_production_rows:
    "Public DEX rows currently come from public_row_dexes after their operator-run export and ClickHouse backfill evidence passes.",
  next_decoders: ["MUESLISWAP", "GENIUSYIELD", "SPLASH_SPECTRUM", "VYFINANCE"],
};
const dexCoverageWithWing = {
  ...dexCoverage,
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
};
const dexCoverageWithOrderBook = {
  ...dexCoverage,
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "GENIUSYIELD"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "GENIUSYIELD"],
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
const volumeRow = {
  network: "mainnet",
  pair: "aa.4e49474854|bb.5553444d",
  ada_volume: "123456",
  trades: 42,
  pair_label: "NIGHT/USDM",
};
const sundaeVolume = {
  ...volumeRow,
  dex: "SUNDAESWAP_V3",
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
const sundaePool = {
  network: "mainnet",
  dex: "SUNDAESWAP_V3",
  pool_id: "sun",
  asset_a: "aa.4e49474854",
  asset_b: "bb.5553444d",
  asset_a_label: "NIGHT",
  asset_b_label: "USDM",
  pair_label: "NIGHT/USDM",
};
const wingPool = {
  network: "mainnet",
  dex: "WINGRIDERS_V2",
  pool_id: "wing",
  asset_a: "lovelace",
  asset_b: "af2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254",
  asset_a_label: "ADA",
  asset_b_label: "WRT",
  pair_label: "ADA/WRT",
};
const wingVolume = {
  network: "mainnet",
  dex: "WINGRIDERS_V2",
  pair: "ada|af2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254",
  ada_volume: "123456",
  trades: 7,
  pair_label: "ADA/WRT",
};
const wingShortenedFallback = {
  ...wingPool,
  asset_b: "000de1406b3f5bb4fae5dbd157876f649aec5f9d7840fbb479dfa167f05752b1",
  asset_b_label: "000de140...7f05752b1",
  pair_label: "ADA/000de140...7f05752b1",
};
const orderbookFill = {
  network: "mainnet",
  dex: "GENIUSYIELD",
  tx_id: "c25f91bf7f5e6fb3aac6d23c49fd06be113a64517cf829fded58a6f8ba82566a",
  order_ref: "11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0",
  fill_index: 0,
  pair: "aa.4e49474854|bb.55534441",
  pair_label: "NIGHT/USDA",
  asset_in: "aa.4e49474854",
  asset_in_label: "NIGHT",
  amount_in: "9660600159",
  asset_out: "bb.55534441",
  asset_out_label: "USDA",
  amount_out: "299818735",
};

function responseRows(url) {
  const pathname = url.pathname;
  const mode = modeFile ? fs.readFileSync(modeFile, "utf8").trim() : "good";
  const dex = url.searchParams.get("dex") ?? "";
  if (pathname === "/v1/cnt/tokens") {
    if (mode === "no-metadata") {
      return [{ ...hosky, ticker: "", name: "", label: "HOSKY" }];
    }
    if (mode === "whitespace-metadata") {
      return [{ ...registryToken, ticker: "   ", name: "   ", decimals: 0, label: "RAW" }];
    }
    if (mode === "raw-hosky") {
      return [{ ...hosky, ticker: "", name: "", label: hosky.fingerprint }];
    }
    if (mode === "raw-cnt-label-with-metadata") {
      return [{ ...registryToken, label: registryToken.fingerprint }];
    }
    if (mode === "raw-cnt-long-hex-label-with-metadata") {
      return [{ ...registryToken, label: "0123456789abcdef012345" }];
    }
    if (mode === "raw-cnt-asset-name-label-with-metadata") {
      return [{ ...registryToken, asset_name_label: "000de140" }];
    }
    if (mode === "raw-printable-cnt-label-with-asset-name-label") {
      return [registryToken, { ...printableToken, label: printableToken.fingerprint }];
    }
    if (mode === "raw-printable-cnt-label-with-full-asset-id") {
      return [registryToken, { ...printableToken, asset_name_label: "", label: `${printableToken.policy_id}.${printableToken.asset_name}` }];
    }
    if (mode === "raw-printable-cnt-label-with-printable-asset-name") {
      return [registryToken, { ...printableToken, asset_name_label: "", label: printableToken.asset_name }];
    }
    if (mode === "placeholder-printable-cnt-label") {
      return [registryToken, { ...printableToken, label: "unknown" }];
    }
    return [hosky];
  }
  if (pathname === "/v1/cnt/token") {
    const policy = url.searchParams.get("policy") ?? "";
    const name = url.searchParams.get("name") ?? "";
    if (policy !== hosky.policy_id || name !== hosky.asset_name) return [];
    if (mode === "missing-hosky-detail") return [];
    if (mode === "raw-hosky-detail") return [{ ...hosky, ticker: "", name: "", label: hosky.fingerprint }];
    if (mode === "hosky-detail-supply-drift") return [{ ...hosky, supply: "999" }];
    if (mode === "hosky-detail-decimals-drift") return [{ ...hosky, decimals: 6 }];
    if (mode === "hosky-detail-name-drift") return [{ ...hosky, name: "Wrong HOSKY" }];
    return [hosky];
  }
  if (pathname === "/v1/dex/pools") {
    if (dex === "SUNDAESWAP_V3") {
      return [sundaePool];
    }
    if (dex === "WINGRIDERS_V2") {
      if (mode === "wing-raw-pair-label") {
        return [{ ...wingPool, pair_label: "ADA/575254" }];
      }
      if (mode === "wing-raw-side-label") {
        return [{ ...wingPool, asset_b_label: "575254", pair_label: "ADA/WRT" }];
      }
      if (mode === "wing-shortened-fallback") {
        return [wingShortenedFallback];
      }
      if (mode === "wing") {
        return [wingPool];
      }
      if (mode.startsWith("wing-")) {
        return [wingPool];
      }
    }
    if (mode === "missing-paw-pools") {
      return [];
    }
    if (mode === "raw-dex-pools") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "be18c25cdb", pair_label: "7ccb5f1c63/be18c25cdb" }];
    }
    if (mode === "raw-long-dex-pools") {
      return [{ ...pawChicoin, asset_a_label: "0123456789abcdef012345", pair_label: "0123456789abcdef012345/CHICOIN" }];
    }
    if (mode === "malformed-shortened-pools") {
      return [{ ...pawChicoin, asset_b_label: "000de...7f057", pair_label: "PAW/000de...7f057" }];
    }
    if (mode === "cip67-pools") {
      return [pawChicoin, leakedCip67Pair];
    }
    return [pawChicoin];
  }
  if (pathname === "/v1/dex/pairs") {
    if (dex === "SUNDAESWAP_V3") {
      return [sundaePool];
    }
    if (dex === "WINGRIDERS_V2") {
      if (mode === "wing-raw-pair-label") {
        return [{ ...wingPool, pair_label: "ADA/575254" }];
      }
      if (mode === "wing-raw-side-label") {
        return [{ ...wingPool, asset_b_label: "575254", pair_label: "ADA/WRT" }];
      }
      if (mode === "wing-shortened-fallback") {
        return [wingShortenedFallback];
      }
      if (mode === "wing") {
        return [wingPool];
      }
      if (mode.startsWith("wing-")) {
        return [wingPool];
      }
    }
    if (mode === "raw-dex-pairs") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "be18c25cdb", pair_label: "7ccb5f1c63/be18c25cdb" }];
    }
    if (mode === "dex-pairs-side-mismatch") {
      return [{ ...topAggregatePair, asset_a_label: "ADA", asset_b_label: "MIN", pair_label: "ADA/WRT" }];
    }
    if (mode === "cip67-pairs") {
      return [pawChicoin, leakedCip67Pair];
    }
    return [topAggregatePair];
  }
  if (pathname === "/v1/dex/volume") {
    if (dex === "SUNDAESWAP_V3") {
      return [sundaeVolume];
    }
    if (dex === "WINGRIDERS_V2") {
      if (mode === "wing-raw-volume-label") {
        return [{ ...wingVolume, pair_label: "ADA/575254" }];
      }
      if (mode === "wing" || mode === "wing-shortened-fallback") {
        return [wingVolume];
      }
      if (mode.startsWith("wing-")) {
        return [wingVolume];
      }
    }
    if (mode === "raw-dex-volume") {
      return [{ ...volumeRow, pair_label: "ADA/50414c4d0a" }];
    }
    return [volumeRow];
  }
  if (pathname === "/v1/dex/coverage") {
    if (mode === "coverage-public-not-implemented") {
      return { ...dexCoverage, public_row_dexes: ["MINSWAP_V1", "BOGUS_DEX"] };
    }
    if (mode === "wing-no-coverage") {
      return dexCoverage;
    }
    if (mode === "wing" || mode === "coverage-wing" || mode.startsWith("wing-")) {
      return dexCoverageWithWing;
    }
    if (
      mode === "orderbook" ||
      mode === "coverage-orderbook" ||
      mode === "orderbook-raw-label" ||
      mode === "orderbook-pair-side-mismatch"
    ) {
      return dexCoverageWithOrderBook;
    }
    if (mode === "missing-minswap-v2") {
      return {
        ...dexCoverage,
        implemented_dexes: ["MINSWAP_V1", "SUNDAESWAP_V3"],
        public_row_dexes: ["MINSWAP_V1", "SUNDAESWAP_V3"],
      };
    }
    if (mode === "missing-sundae-v3") {
      return {
        ...dexCoverage,
        implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2"],
        public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2"],
      };
    }
    return dexCoverage;
  }
  if (pathname === "/v1/dex/trades") {
    const hasPair = url.searchParams.has("pair");
    if (!hasPair && mode === "bad-global-trades-route") {
      return { rows: [exactSundaeTrade] };
    }
    if (!hasPair && mode === "empty-global-trades") {
      return [];
    }
    if (!hasPair && mode === "wrong-network-global-trades") {
      return [{ ...exactSundaeTrade, network: "preview" }];
    }
    if (!hasPair && mode === "missing-field-global-trades") {
      const { tx_id: _txId, ...withoutTxId } = exactSundaeTrade;
      return [withoutTxId];
    }
    if (!hasPair && mode === "raw-global-trades-label") {
      return [{ ...exactSundaeTrade, asset_in_label: "4e49474854" }];
    }
    if (hasPair && mode === "no-order-detail") {
      return [{ ...exactSundaeTrade, order_ref: "" }];
    }
    if (hasPair && mode === "bad-order-detail-amount") {
      return [{ ...exactSundaeTrade, order_min_output: "0" }];
    }
    if (hasPair && mode === "order-payout-below-min") {
      return [{ ...exactSundaeTrade, order_payout: "298999999" }];
    }
    if (hasPair && mode === "missing-order-detail-fee") {
      return [{ ...exactSundaeTrade, order_fee_side: "" }];
    }
    if (hasPair && mode === "raw-order-detail-label") {
      return [{ ...exactSundaeTrade, asset_in_label: "aa4e49474854" }];
    }
    if (hasPair && mode === "raw-order-detail-short-label") {
      return [{ ...exactSundaeTrade, asset_out_label: "575254" }];
    }
    if (hasPair && mode === "raw-order-detail-fingerprint-label") {
      return [{ ...exactSundaeTrade, asset_out_label: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9" }];
    }
    if (hasPair && mode === "order-detail-pair-side-mismatch") {
      return [{ ...exactSundaeTrade, pair_label: "NIGHT/MIN" }];
    }
    return [exactSundaeTrade];
  }
  if (pathname === "/v1/dex/orderbook/fills") {
    if (dex === "GENIUSYIELD" && mode === "orderbook-raw-label") {
      return [{ ...orderbookFill, asset_in_label: "4e49474854" }];
    }
    if (dex === "GENIUSYIELD" && mode === "orderbook-pair-side-mismatch") {
      return [{ ...orderbookFill, pair_label: "NIGHT/MIN" }];
    }
    if (dex === "GENIUSYIELD" && mode === "orderbook") {
      return [orderbookFill];
    }
    return [];
  }
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  if (requestLog) fs.appendFileSync(requestLog, `${req.url}\n`);
  const body = responseRows(url);
  const notFound = !Array.isArray(body) && body && typeof body === "object" && "error" in body;
  res.writeHead(notFound ? 404 : 200, { "content-type": "application/json" });
  res.end(JSON.stringify(body));
});

server.listen(0, "127.0.0.1", () => {
  console.log(server.address().port);
});
EOF

FAKE_API_MODE_FILE="$mode_file" FAKE_API_REQUEST_LOG="$TMP/requests.log" node "$server_js" >"$TMP/port" &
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
grep -F 'public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2' "$TMP/good.out" >/dev/null
grep -F 'public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3' "$TMP/good.out" >/dev/null
grep -F 'public DEX global trades evidence: rows=1' "$TMP/good.out" >/dev/null
grep -F 'public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=1000000000000001 holders=153340' "$TMP/good.out" >/dev/null
grep -F 'public mainnet HOSKY detail evidence: label=HOSKY ticker=HOSKY' "$TMP/good.out" >/dev/null
grep -F 'public mainnet DEX pools evidence: pair_label=PAW/CHICOIN' "$TMP/good.out" >/dev/null
grep -F 'public mainnet DEX pairs evidence: checked 1 aggregate row(s) for raw-label leaks' "$TMP/good.out" >/dev/null

"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >"$TMP/order-detail.out"

grep -F 'public DEX order-detail evidence: rows=1' "$TMP/order-detail.out" >/dev/null

: >"$TMP/requests.log"
"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex=SUNDAESWAP_V3 \
  --require-dex-order-detail >"$TMP/sundae-required.out"

grep -F 'public required DEX evidence: dex=SUNDAESWAP_V3 pools=1 pairs=1 volume=1' "$TMP/sundae-required.out" >/dev/null
grep -F 'public DEX order-detail evidence: rows=1' "$TMP/sundae-required.out" >/dev/null
grep -F '/v1/dex/pools?network=mainnet&dex=SUNDAESWAP_V3&limit=200' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/pairs?network=mainnet&dex=SUNDAESWAP_V3&limit=200' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/volume?network=mainnet&dex=SUNDAESWAP_V3&limit=200' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/trades?network=mainnet&limit=5' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/trades?network=mainnet&pair=aa.4e49474854%7Cbb.5553444d&dex=SUNDAESWAP_V3&limit=100' "$TMP/requests.log" >/dev/null

printf 'wing\n' >"$mode_file"
"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex=WINGRIDERS_V2 >"$TMP/wing-required.out"

grep -F 'public required DEX evidence: dex=WINGRIDERS_V2 pools=1 pairs=1 volume=1' "$TMP/wing-required.out" >/dev/null
grep -F 'public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2' "$TMP/wing-required.out" >/dev/null

printf 'wing-shortened-fallback\n' >"$mode_file"
"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex=WINGRIDERS_V2 >"$TMP/wing-shortened-fallback.out"

grep -F 'public required DEX evidence: dex=WINGRIDERS_V2 pools=1 pairs=1 volume=1' "$TMP/wing-shortened-fallback.out" >/dev/null

for mode in wing-raw-pair-label wing-raw-side-label wing-raw-volume-label; do
  printf '%s\n' "$mode" >"$mode_file"
  if "$ROOT/scripts/cip26-public-evidence.sh" \
    --network=mainnet \
    --api-base="$API_BASE" \
    --require-mainnet-samples \
    --require-dex=WINGRIDERS_V2 >"$TMP/${mode}.out" 2>"$TMP/${mode}.err"; then
    echo "expected public evidence to fail with required WINGRIDERS_V2 raw labels in mode $mode" >&2
    exit 1
  fi
  case "$mode" in
    wing-raw-pair-label) grep -F 'DEX pools for WINGRIDERS_V2 row 0 pair_label[1] bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
    wing-raw-side-label) grep -F 'DEX pools for WINGRIDERS_V2 row 0 asset_b_label bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
    wing-raw-volume-label) grep -F 'DEX volume for WINGRIDERS_V2 row 0 pair_label[1] bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
  esac
done

printf 'wing-no-coverage\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex=WINGRIDERS_V2 >"$TMP/missing-wing-coverage.out" 2>"$TMP/missing-wing-coverage.err"; then
  echo "expected public evidence to fail without required WINGRIDERS_V2 coverage" >&2
  exit 1
fi
grep -F 'missing required production protocol(s): WINGRIDERS_V2' "$TMP/missing-wing-coverage.err" >/dev/null

printf 'coverage-public-not-implemented\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/coverage-public-not-implemented.out" 2>"$TMP/coverage-public-not-implemented.err"; then
  echo "expected public evidence to fail when public_row_dexes is not implemented" >&2
  exit 1
fi
grep -F 'DEX coverage route public_row_dexes is not a subset of implemented_dexes: BOGUS_DEX' \
  "$TMP/coverage-public-not-implemented.err" >/dev/null

printf 'good\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/missing-orderbook-coverage.out" 2>"$TMP/missing-orderbook-coverage.err"; then
  echo "expected public evidence to fail without required GENIUSYIELD order-book coverage" >&2
  exit 1
fi
grep -F 'missing required production protocol(s): GENIUSYIELD' "$TMP/missing-orderbook-coverage.err" >/dev/null

printf 'coverage-orderbook\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/missing-orderbook-fills.out" 2>"$TMP/missing-orderbook-fills.err"; then
  echo "expected public evidence to fail without filtered GENIUSYIELD order-book rows" >&2
  exit 1
fi
grep -F 'required order-book DEX GENIUSYIELD filtered orderbook fills route is empty' "$TMP/missing-orderbook-fills.err" >/dev/null

printf 'orderbook\n' >"$mode_file"
"$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/orderbook-required.out"

grep -F 'public required order-book DEX evidence: dex=GENIUSYIELD fills=1' "$TMP/orderbook-required.out" >/dev/null

printf 'orderbook-raw-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/orderbook-raw-label.out" 2>"$TMP/orderbook-raw-label.err"; then
  echo "expected public evidence to fail with required GENIUSYIELD raw order-book label" >&2
  exit 1
fi
grep -F 'DEX orderbook fills for GENIUSYIELD row 0 asset_in_label bare raw hex fragment' \
  "$TMP/orderbook-raw-label.err" >/dev/null

printf 'orderbook-pair-side-mismatch\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/orderbook-pair-side-mismatch.out" 2>"$TMP/orderbook-pair-side-mismatch.err"; then
  echo "expected public evidence to fail with required GENIUSYIELD stale order-book pair label" >&2
  exit 1
fi
grep -F 'DEX orderbook fills for GENIUSYIELD row 0 pair_label sides differ from decoded side labels' \
  "$TMP/orderbook-pair-side-mismatch.err" >/dev/null

if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-orderbook-dex='geniusyield;drop' >"$TMP/bad-required-orderbook-dex.out" 2>"$TMP/bad-required-orderbook-dex.err"; then
  echo "expected public evidence to fail with invalid required order-book DEX name" >&2
  exit 1
fi
grep -F 'required order-book DEX names must contain only uppercase letters' "$TMP/bad-required-orderbook-dex.err" >/dev/null

printf 'coverage-wing\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex=WINGRIDERS_V2 >"$TMP/missing-wing-rows.out" 2>"$TMP/missing-wing-rows.err"; then
  echo "expected public evidence to fail without filtered WINGRIDERS_V2 route rows" >&2
  exit 1
fi
grep -F 'required DEX WINGRIDERS_V2 filtered pools/pairs routes returned no matching dex rows' "$TMP/missing-wing-rows.err" >/dev/null

if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex='wingriders;drop' >"$TMP/bad-required-dex.out" 2>"$TMP/bad-required-dex.err"; then
  echo "expected public evidence to fail with invalid required DEX name" >&2
  exit 1
fi
grep -F 'required DEX names must contain only uppercase letters' "$TMP/bad-required-dex.err" >/dev/null

printf 'no-metadata\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail without registry metadata" >&2
  exit 1
fi

printf 'bad-global-trades-route\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/bad-global-trades-route.out" 2>"$TMP/bad-global-trades-route.err"; then
  echo "expected public evidence to fail when global DEX trades route is not an array" >&2
  exit 1
fi
grep -F 'DEX global trades route returned object, expected array' "$TMP/bad-global-trades-route.err" >/dev/null

printf 'empty-global-trades\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/empty-global-trades.out" 2>"$TMP/empty-global-trades.err"; then
  echo "expected public evidence to fail when global DEX trades route is empty" >&2
  exit 1
fi
grep -F 'DEX global trades route is empty for mainnet' "$TMP/empty-global-trades.err" >/dev/null

printf 'wrong-network-global-trades\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/wrong-network-global-trades.out" 2>"$TMP/wrong-network-global-trades.err"; then
  echo "expected public evidence to fail when global DEX trades route returns the wrong network" >&2
  exit 1
fi
grep -F 'DEX global trades row 0 network "preview" does not match "mainnet"' \
  "$TMP/wrong-network-global-trades.err" >/dev/null

printf 'missing-field-global-trades\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/missing-field-global-trades.out" 2>"$TMP/missing-field-global-trades.err"; then
  echo "expected public evidence to fail when global DEX trades route misses a required field" >&2
  exit 1
fi
grep -F 'DEX global trades row 0 is missing tx_id' "$TMP/missing-field-global-trades.err" >/dev/null

printf 'raw-global-trades-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/raw-global-trades-label.out" 2>"$TMP/raw-global-trades-label.err"; then
  echo "expected public evidence to fail when global DEX trades route leaks a raw label" >&2
  exit 1
fi
grep -F 'DEX global trades row 0 asset_in_label bare raw hex fragment' \
  "$TMP/raw-global-trades-label.err" >/dev/null

printf 'whitespace-metadata\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/whitespace-metadata.out" 2>"$TMP/whitespace-metadata.err"; then
  echo "expected public evidence to fail with whitespace-only registry metadata" >&2
  exit 1
fi
grep -F 'public CNT route has no registry-enriched rows for preview' "$TMP/whitespace-metadata.err" >/dev/null

printf 'raw-hosky\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >/dev/null 2>&1; then
  echo "expected public evidence to fail with raw HOSKY label" >&2
  exit 1
fi

printf 'raw-cnt-label-with-metadata\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/raw-cnt-label-with-metadata.out" 2>"$TMP/raw-cnt-label-with-metadata.err"; then
  echo "expected public evidence to fail with raw CNT label despite registry metadata" >&2
  exit 1
fi
grep -F 'CNT row 0 label raw asset fingerprint' "$TMP/raw-cnt-label-with-metadata.err" >/dev/null

printf 'raw-cnt-long-hex-label-with-metadata\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/raw-cnt-long-hex-label-with-metadata.out" 2>"$TMP/raw-cnt-long-hex-label-with-metadata.err"; then
  echo "expected public evidence to fail with long raw CNT hex label despite registry metadata" >&2
  exit 1
fi
grep -F 'CNT row 0 label bare raw hex fragment' "$TMP/raw-cnt-long-hex-label-with-metadata.err" >/dev/null

printf 'raw-cnt-asset-name-label-with-metadata\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/raw-cnt-asset-name-label-with-metadata.out" 2>"$TMP/raw-cnt-asset-name-label-with-metadata.err"; then
  echo "expected public evidence to fail with raw CNT asset_name_label despite registry metadata" >&2
  exit 1
fi
grep -F 'CNT row 0 asset_name_label bare raw hex fragment' \
  "$TMP/raw-cnt-asset-name-label-with-metadata.err" >/dev/null

printf 'raw-printable-cnt-label-with-asset-name-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/raw-printable-cnt-label-with-asset-name-label.out" 2>"$TMP/raw-printable-cnt-label-with-asset-name-label.err"; then
  echo "expected public evidence to fail with raw CNT label despite printable asset_name_label" >&2
  exit 1
fi
grep -F 'CNT row 1 label raw asset fingerprint' \
  "$TMP/raw-printable-cnt-label-with-asset-name-label.err" >/dev/null

printf 'raw-printable-cnt-label-with-full-asset-id\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/raw-printable-cnt-label-with-full-asset-id.out" 2>"$TMP/raw-printable-cnt-label-with-full-asset-id.err"; then
  echo "expected public evidence to fail with full raw CNT asset id despite printable asset name" >&2
  exit 1
fi
grep -F 'CNT row 1 label full raw asset id' \
  "$TMP/raw-printable-cnt-label-with-full-asset-id.err" >/dev/null

printf 'raw-printable-cnt-label-with-printable-asset-name\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/raw-printable-cnt-label-with-printable-asset-name.out" 2>"$TMP/raw-printable-cnt-label-with-printable-asset-name.err"; then
  echo "expected public evidence to fail with raw CNT asset-name hex despite printable asset name" >&2
  exit 1
fi
grep -F 'CNT row 1 label raw asset name hex' \
  "$TMP/raw-printable-cnt-label-with-printable-asset-name.err" >/dev/null

printf 'placeholder-printable-cnt-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=preview \
  --api-base="$API_BASE" \
  --no-mainnet-samples >"$TMP/placeholder-printable-cnt-label.out" 2>"$TMP/placeholder-printable-cnt-label.err"; then
  echo "expected public evidence to fail with placeholder CNT label despite printable metadata" >&2
  exit 1
fi
grep -F 'CNT row 1 label placeholder label despite CNT metadata' \
  "$TMP/placeholder-printable-cnt-label.err" >/dev/null

printf 'missing-hosky-detail\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/missing-hosky-detail.out" 2>"$TMP/missing-hosky-detail.err"; then
  echo "expected public evidence to fail without HOSKY token detail row" >&2
  exit 1
fi
grep -F 'CNT token detail route is missing HOSKY' "$TMP/missing-hosky-detail.err" >/dev/null

printf 'raw-hosky-detail\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/raw-hosky-detail.out" 2>"$TMP/raw-hosky-detail.err"; then
  echo "expected public evidence to fail with raw HOSKY token detail label" >&2
  exit 1
fi
grep -F 'CNT token detail HOSKY field ticker differs from token list' "$TMP/raw-hosky-detail.err" >/dev/null

printf 'hosky-detail-supply-drift\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/hosky-detail-supply-drift.out" 2>"$TMP/hosky-detail-supply-drift.err"; then
  echo "expected public evidence to fail with HOSKY token detail supply drift" >&2
  exit 1
fi
grep -F 'CNT token detail HOSKY field supply differs from token list' "$TMP/hosky-detail-supply-drift.err" >/dev/null

printf 'hosky-detail-decimals-drift\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/hosky-detail-decimals-drift.out" 2>"$TMP/hosky-detail-decimals-drift.err"; then
  echo "expected public evidence to fail with HOSKY token detail decimals drift" >&2
  exit 1
fi
grep -F 'CNT token detail HOSKY decimals differ from token list' "$TMP/hosky-detail-decimals-drift.err" >/dev/null

printf 'hosky-detail-name-drift\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/hosky-detail-name-drift.out" 2>"$TMP/hosky-detail-name-drift.err"; then
  echo "expected public evidence to fail with HOSKY token detail metadata drift" >&2
  exit 1
fi
grep -F 'CNT token detail HOSKY field name differs from token list' "$TMP/hosky-detail-name-drift.err" >/dev/null

printf 'raw-dex-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/raw-dex-pools.out" 2>"$TMP/raw-dex-pools.err"; then
  echo "expected public evidence to fail with raw DEX pools pair label" >&2
  exit 1
fi
grep -F 'DEX pools row 0 leaked the reported raw PAW/CHICOIN label class' "$TMP/raw-dex-pools.err" >/dev/null

printf 'raw-long-dex-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/raw-long-dex-pools.out" 2>"$TMP/raw-long-dex-pools.err"; then
  echo "expected public evidence to fail with long raw DEX pools pair label" >&2
  exit 1
fi
grep -F 'DEX pools row 0 pair_label[0] bare raw hex fragment' "$TMP/raw-long-dex-pools.err" >/dev/null

printf 'malformed-shortened-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/malformed-shortened-pools.out" 2>"$TMP/malformed-shortened-pools.err"; then
  echo "expected public evidence to fail with malformed shortened DEX pools label" >&2
  exit 1
fi
grep -F 'DEX pools row 0 pair_label[1] malformed shortened raw fallback' "$TMP/malformed-shortened-pools.err" >/dev/null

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
  --require-mainnet-samples >"$TMP/raw-dex-pairs.out" 2>"$TMP/raw-dex-pairs.err"; then
  echo "expected public evidence to fail with raw DEX pairs pair label" >&2
  exit 1
fi
grep -F 'DEX pairs row 0 leaked the reported raw PAW/CHICOIN label class' "$TMP/raw-dex-pairs.err" >/dev/null

printf 'dex-pairs-side-mismatch\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/dex-pairs-side-mismatch.out" 2>"$TMP/dex-pairs-side-mismatch.err"; then
  echo "expected public evidence to fail with inconsistent DEX pair side labels" >&2
  exit 1
fi
grep -F 'DEX pairs row 0 pair_label sides differ from decoded side labels' \
  "$TMP/dex-pairs-side-mismatch.err" >/dev/null

printf 'raw-dex-volume\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/raw-dex-volume.out" 2>"$TMP/raw-dex-volume.err"; then
  echo "expected public evidence to fail with raw DEX volume pair label" >&2
  exit 1
fi
grep -F 'DEX volume row 0 pair_label[1] bare raw hex fragment' "$TMP/raw-dex-volume.err" >/dev/null

printf 'cip67-pools\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/cip67-pools.out" 2>"$TMP/cip67-pools.err"; then
  echo "expected public evidence to fail with leaked DEX pools CIP-67 prefix" >&2
  exit 1
fi
grep -F 'DEX pools row 1 pair_label[0] naked pool-NFT/CIP-67 prefix 000de140' "$TMP/cip67-pools.err" >/dev/null

printf 'cip67-pairs\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples >"$TMP/cip67-pairs.out" 2>"$TMP/cip67-pairs.err"; then
  echo "expected public evidence to fail with leaked DEX pairs CIP-67 prefix" >&2
  exit 1
fi
grep -F 'DEX pairs row 1 pair_label[0] naked pool-NFT/CIP-67 prefix 000de140' "$TMP/cip67-pairs.err" >/dev/null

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

printf 'order-payout-below-min\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >"$TMP/order-payout-below-min.out" 2>"$TMP/order-payout-below-min.err"; then
  echo "expected public evidence to fail with order payout below minimum output" >&2
  exit 1
fi
grep -F 'DEX trades order-detail row 0 order_payout is below order_min_output' \
  "$TMP/order-payout-below-min.err" >/dev/null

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
  --require-dex-order-detail >"$TMP/raw-order-detail-label.out" 2>"$TMP/raw-order-detail-label.err"; then
  echo "expected public evidence to fail with raw order-detail asset label" >&2
  exit 1
fi
grep -F 'no pair produced populated DEX order-detail evidence; last error: DEX trades order-detail row 0 has an undecoded asset_in_label' \
  "$TMP/raw-order-detail-label.err" >/dev/null

printf 'raw-order-detail-short-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >"$TMP/raw-order-detail-short-label.out" 2>"$TMP/raw-order-detail-short-label.err"; then
  echo "expected public evidence to fail with short raw order-detail asset label" >&2
  exit 1
fi
grep -F 'DEX trades order-detail row 0 asset_out_label bare raw hex fragment' "$TMP/raw-order-detail-short-label.err" >/dev/null

printf 'raw-order-detail-fingerprint-label\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >"$TMP/raw-order-detail-fingerprint-label.out" 2>"$TMP/raw-order-detail-fingerprint-label.err"; then
  echo "expected public evidence to fail with fingerprint order-detail asset label" >&2
  exit 1
fi
grep -F 'DEX trades order-detail row 0 asset_out_label raw asset fingerprint' "$TMP/raw-order-detail-fingerprint-label.err" >/dev/null

printf 'order-detail-pair-side-mismatch\n' >"$mode_file"
if "$ROOT/scripts/cip26-public-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-mainnet-samples \
  --require-dex-order-detail >"$TMP/order-detail-pair-side-mismatch.out" 2>"$TMP/order-detail-pair-side-mismatch.err"; then
  echo "expected public evidence to fail with stale order-detail pair label" >&2
  exit 1
fi
grep -F 'DEX trades order-detail row 0 pair_label sides differ from decoded side labels' \
  "$TMP/order-detail-pair-side-mismatch.err" >/dev/null

echo "✓ cip26-public-evidence smoke"
