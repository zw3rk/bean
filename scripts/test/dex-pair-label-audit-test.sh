#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
SERVER_PID=
trap 'kill "$SERVER_PID" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT

REAL_CURL="$(command -v curl)"
mkdir -p "$TMP/bin" "$TMP/script-tmp"
cat >"$TMP/bin/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
out=""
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
  esac
done
if [ -n "${FAKE_CURL_OUTPUT_LOG:-}" ] && [ -n "$out" ]; then
  printf '%s\n' "$out" >>"$FAKE_CURL_OUTPUT_LOG"
fi
exec "$REAL_CURL" "$@"
EOF
chmod +x "$TMP/bin/curl"
export FAKE_CURL_OUTPUT_LOG="$TMP/curl-outputs.log"
export PATH="$TMP/bin:$PATH"
export REAL_CURL
export TMPDIR="$TMP/script-tmp"

mode_file="$TMP/mode"
printf 'good\n' >"$mode_file"
server_js="$TMP/server.mjs"
cat >"$server_js" <<'EOF'
import fs from "node:fs";
import http from "node:http";

const modeFile = process.env.FAKE_API_MODE_FILE;
const requestLog = process.env.FAKE_API_REQUEST_LOG;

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
const shortenedFingerprintPair = {
  network: "mainnet",
  dex: "VYFINANCE",
  asset_a: "lovelace",
  asset_b: "asset1abcd0000000000000000000000000000000000wxyz",
  asset_a_label: "ADA",
  asset_b_label: "asset1abcd…00wxyz",
  pair_label: "ADA/asset1abcd…00wxyz",
};
const shortenedFallback = {
  network: "mainnet",
  dex: "SUNDAESWAP_V3",
  asset_a: "lovelace",
  asset_b: "000de1406b3f5bb4fae5dbd157876f649aec5f9d7840fbb479dfa167f05752b1",
  asset_a_label: "ADA",
  asset_b_label: "000de14...7f05752b1",
  pair_label: "ADA/000de14...7f05752b1",
};
const nightUsdm = {
  network: "mainnet",
  dex: "SUNDAESWAP_V3",
  asset_a: "aa.4e49474854",
  asset_b: "bb.5553444d",
  asset_a_label: "NIGHT",
  asset_b_label: "USDM",
  pair_label: "NIGHT/USDM",
};
const volumeRow = {
  network: "mainnet",
  pair: "aa.4e49474854|bb.5553444d",
  ada_volume: "123456",
  trades: 42,
  pair_label: "NIGHT/USDM",
};
const tradeRow = {
  network: "mainnet",
  dex: "SUNDAESWAP_V3",
  pool_id: "sun",
  pair: "aa.4e49474854|bb.5553444d",
  asset_in: "aa.4e49474854",
  asset_in_label: "NIGHT",
  asset_out: "bb.5553444d",
  asset_out_label: "USDM",
  pair_label: "NIGHT/USDM",
};
const reversedTradeRow = {
  ...tradeRow,
  asset_in: "bb.5553444d",
  asset_in_label: "USDM",
  asset_out: "aa.4e49474854",
  asset_out_label: "NIGHT",
  pair_label: "NIGHT/USDM",
};
const orderbookFill = {
  network: "mainnet",
  dex: "GENIUSYIELD",
  tx_id: "ecbc105be75abe9c8bb6925943a5ff0e973bec30ccd7feaa001dc4f9e8a9606f",
  order_ref: "11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0",
  fill_index: 0,
  pair: "aa.4e49474854|bb.55534441",
  asset_in: "aa.4e49474854",
  asset_in_label: "NIGHT",
  amount_in: "9660600159",
  asset_out: "bb.55534441",
  asset_out_label: "USDA",
  amount_out: "299818735",
  pair_label: "NIGHT/USDA",
};
const wingPool = {
  network: "mainnet",
  dex: "WINGRIDERS_V2",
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
  ada_volume: "987654",
  trades: 3,
  pair_label: "ADA/WRT",
};
const wingTrade = {
  network: "mainnet",
  dex: "WINGRIDERS_V2",
  pool_id: "wing",
  pair: "ada|af2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254",
  asset_in: "lovelace",
  asset_in_label: "ADA",
  asset_out: "af2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254",
  asset_out_label: "WRT",
  pair_label: "ADA/WRT",
};

function rows(url) {
  const pathname = url.pathname;
  const dex = url.searchParams.get("dex") ?? "";
  const mode = modeFile ? fs.readFileSync(modeFile, "utf8").trim() : "good";
  if (mode === "empty") return [];
  if (mode === "object-response" && pathname === "/v1/dex/pools") return { rows: [pawChicoin] };
  if (pathname === "/v1/dex/pools") {
    if (mode === "wing-global-filter-empty") {
      if (dex === "WINGRIDERS_V2") return [];
      return [wingPool];
    }
    if (dex === "WINGRIDERS_V2") {
      if (mode === "wing-raw-pool-label") return [{ ...wingPool, asset_b_label: "575254", pair_label: "ADA/WRT" }];
      return [wingPool];
    }
    if (mode === "raw-fragment") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "be18c25cdb", pair_label: "7ccb5f1c63/be18c25cdb" }];
    }
    if (mode === "raw-long-fragment") {
      return [{ ...pawChicoin, asset_a_label: "0123456789abcdef012345", pair_label: "0123456789abcdef012345/CHICOIN" }];
    }
    if (mode === "cip67-prefix") {
      return [{ ...pawChicoin, asset_a_label: "000de140", asset_b_label: "0014df10", pair_label: "000de140/0014df10" }];
    }
    if (mode === "full-asset-id") {
      return [{ ...pawChicoin, asset_a_label: pawChicoin.asset_a, pair_label: `${pawChicoin.asset_a}/CHICOIN` }];
    }
    if (mode === "raw-fingerprint") {
      return [{ ...pawChicoin, asset_a_label: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9", pair_label: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9/CHICOIN" }];
    }
    if (mode === "raw-side-label") {
      return [{ ...pawChicoin, asset_a_label: "7ccb5f1c63", asset_b_label: "CHICOIN", pair_label: "PAW/CHICOIN" }];
    }
    if (mode === "pair-side-mismatch") {
      return [{ ...pawChicoin, asset_a_label: "PAW", asset_b_label: "CHICOIN", pair_label: "PAW/MIN" }];
    }
    if (mode === "wrong-network-pool") {
      return [{ ...pawChicoin, network: "preview" }];
    }
    if (mode === "missing-pair-label") {
      const row = { ...pawChicoin };
      delete row.pair_label;
      return [row];
    }
    if (mode === "malformed-pair-label") {
      return [{ ...pawChicoin, pair_label: "PAW/CHICOIN/EXTRA" }];
    }
    if (mode === "shortened-too-short") {
      return [{ ...pawChicoin, asset_b_label: "000de...7f057", pair_label: "PAW/000de...7f057" }];
    }
    if (mode === "shortened-too-long") {
      return [{ ...pawChicoin, asset_b_label: "000de1406b3f5...479dfa167f05752b1", pair_label: "PAW/000de1406b3f5...479dfa167f05752b1" }];
    }
    if (mode === "shortened-cip67-prefix") {
      return [shortenedFallback];
    }
    if (mode === "shortened-cross-route") {
      return [pawChicoin];
    }
    return [pawChicoin, shortenedFallback, nightUsdm];
  }
  if (pathname === "/v1/dex/pairs") {
    if (mode === "wing-global-filter-empty") {
      if (dex === "WINGRIDERS_V2") return [];
      return [wingPool];
    }
    if (dex === "WINGRIDERS_V2") return [wingPool];
    if (mode === "pairs-raw-side-label") {
      return [{ ...aggregatePair, asset_b_label: "4d494e", pair_label: "ADA/MIN" }];
    }
    if (mode === "shortened-cip67-prefix") return [aggregatePair];
    if (mode === "shortened-cross-route") return [shortenedFingerprintPair];
    return [aggregatePair, shortenedFingerprintPair];
  }
  if (pathname === "/v1/dex/volume") {
    if (mode === "wing-global-filter-empty") {
      if (dex === "WINGRIDERS_V2") return [];
      return [wingVolume];
    }
    if (dex === "WINGRIDERS_V2") {
      if (mode === "wing-raw-volume-label") return [{ ...wingVolume, pair_label: "ADA/575254" }];
      return [wingVolume];
    }
    if (mode === "volume-raw-fragment") return [{ ...volumeRow, pair_label: "ADA/50414c4d0a" }];
    if (mode === "volume-raw-side-label") {
      return [{ ...volumeRow, asset_a_label: "NIGHT", asset_b_label: "5553444d", pair_label: "NIGHT/USDM" }];
    }
    if (mode === "shortened-cross-route") {
      return [{ ...volumeRow, asset_b_label: "000de140…7f05752b1", pair_label: "NIGHT/000de140…7f05752b1" }];
    }
    return [volumeRow];
  }
  if (pathname === "/v1/dex/trades") {
    if (mode === "wing-global-filter-empty") {
      if (dex === "WINGRIDERS_V2") return [];
      return [wingTrade];
    }
    if (dex === "WINGRIDERS_V2") {
      if (mode === "wing-raw-trade-label") return [{ ...wingTrade, asset_out_label: "575254", pair_label: "ADA/WRT" }];
      if (mode === "wing-trade-pair-side-mismatch") return [{ ...wingTrade, pair_label: "ADA/MIN" }];
      return [wingTrade];
    }
    if (mode === "trades-raw-side-label") {
      return [{ ...tradeRow, asset_out_label: "5553444d", pair_label: "NIGHT/USDM" }];
    }
    if (mode === "trades-raw-label") {
      return [{ ...tradeRow, asset_in_label: "4e49474854", pair_label: "NIGHT/USDM" }];
    }
    if (mode === "trades-raw-pair-label") {
      return [{ ...tradeRow, pair_label: "4e49474854/USDM" }];
    }
    if (mode === "trades-pair-side-mismatch") {
      return [{ ...tradeRow, pair_label: "NIGHT/MIN" }];
    }
    if (mode === "wrong-network-trade") {
      return [{ ...tradeRow, network: "preview" }];
    }
    if (mode === "shortened-cross-route") {
      return [{ ...tradeRow, asset_out_label: "asset1abcd…00wxyz", pair_label: "NIGHT/asset1abcd…00wxyz" }];
    }
    return [tradeRow, reversedTradeRow];
  }
  if (pathname === "/v1/dex/orderbook/fills") {
    if (dex && dex !== "GENIUSYIELD") return [];
    if (mode === "empty-orderbook-fills") return [];
    if (mode === "orderbook-object-response") return { rows: [orderbookFill] };
    if (mode === "orderbook-raw-label") return [{ ...orderbookFill, asset_in_label: "4e49474854" }];
    if (mode === "orderbook-raw-pair-label") return [{ ...orderbookFill, pair_label: "4e49474854/USDA" }];
    if (mode === "orderbook-pair-side-mismatch") return [{ ...orderbookFill, pair_label: "NIGHT/MIN" }];
    if (mode === "wrong-network-orderbook") return [{ ...orderbookFill, network: "preview" }];
    if (mode === "geniusyield-raw-orderbook-label") return [{ ...orderbookFill, asset_in_label: "4e49474854" }];
    if (mode === "shortened-cross-route") {
      return [{ ...orderbookFill, asset_in_label: "000de140...7f05752b1", pair_label: "000de140...7f05752b1/USDA" }];
    }
    return [orderbookFill];
  }
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  if (requestLog) fs.appendFileSync(requestLog, `${req.url}\n`);
  const body = rows(url);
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

"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out="$TMP/good.json" >"$TMP/good.out"

node - "$FAKE_CURL_OUTPUT_LOG" "$TMPDIR" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");
const [logPath, tmpDir] = process.argv.slice(2);
const outputs = fs.readFileSync(logPath, "utf8").trim().split("\n").filter(Boolean);
if (outputs.length === 0) throw new Error("expected curl output log entries");
for (const out of outputs) {
  const relative = path.relative(tmpDir, out);
  if (relative.startsWith("..") || path.isAbsolute(relative)) {
    throw new Error(`curl output escaped TMPDIR: ${out}`);
  }
  if (!relative.includes(path.sep)) {
    throw new Error(`curl output was written directly under TMPDIR instead of script-owned mktemp dir: ${out}`);
  }
}
NODE

grep -F '✓ DEX pair-label audit: network=mainnet pools=3 pairs=2 volume=1 orderbook_fills=1 trades=' "$TMP/good.out" >/dev/null
node - "$TMP/good.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (summary.volume_rows !== 1) throw new Error(`expected one volume row, got ${summary.volume_rows}`);
if (summary.orderbook_fill_rows !== 1) throw new Error(`expected one orderbook fill row, got ${summary.orderbook_fill_rows}`);
if (summary.trade_rows < 2) throw new Error(`expected reversed-direction sampled trade rows, got ${summary.trade_rows}`);
if (summary.dex_samples.SUNDAESWAP_V3 === undefined) throw new Error("expected SUNDAESWAP_V3 sample count");
if (summary.dex_samples.GENIUSYIELD === undefined) throw new Error("expected GENIUSYIELD orderbook fill sample count");
if (summary.shortened_raw_fallbacks !== 4) {
  throw new Error(`expected four shortened fallback label observations, got ${summary.shortened_raw_fallbacks}`);
}
if (summary.errors.length !== 0) throw new Error(`unexpected errors ${JSON.stringify(summary.errors)}`);
NODE

for mode in raw-fragment raw-long-fragment cip67-prefix full-asset-id raw-fingerprint raw-side-label pair-side-mismatch wrong-network-pool pairs-raw-side-label volume-raw-fragment volume-raw-side-label trades-raw-side-label trades-raw-label trades-raw-pair-label trades-pair-side-mismatch wrong-network-trade orderbook-raw-label orderbook-raw-pair-label orderbook-pair-side-mismatch wrong-network-orderbook shortened-too-short shortened-too-long missing-pair-label malformed-pair-label object-response orderbook-object-response; do
  printf '%s\n' "$mode" >"$mode_file"
  if "$ROOT/scripts/dex-pair-label-audit.sh" \
    --network=mainnet \
    --api-base="$API_BASE" \
    --out="$TMP/${mode}.json" >/dev/null 2>"$TMP/${mode}.err"; then
    echo "expected DEX pair-label audit to fail in mode $mode" >&2
    exit 1
  fi
  if [ "$mode" != "object-response" ] && [ "$mode" != "orderbook-object-response" ]; then
    grep -F '"status": "failed"' "$TMP/${mode}.json" >/dev/null
  fi
  case "$mode" in
    raw-fragment) grep -F 'bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
    raw-long-fragment) grep -F 'dex_pools row 0 pair_label[0] bare raw hex fragment: "0123456789abcdef012345"' "$TMP/${mode}.err" >/dev/null ;;
    cip67-prefix) grep -F 'naked pool-NFT/CIP-67 prefix' "$TMP/${mode}.err" >/dev/null ;;
    full-asset-id) grep -F 'full raw asset id' "$TMP/${mode}.err" >/dev/null ;;
    raw-fingerprint) grep -F 'raw asset fingerprint' "$TMP/${mode}.err" >/dev/null ;;
    raw-side-label) grep -F 'asset_a_label bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
    pair-side-mismatch) grep -F 'dex_pools row 0 pair_label pair_label sides differ from decoded side labels: "PAW/MIN" expected "PAW/CHICOIN"' "$TMP/${mode}.err" >/dev/null ;;
    wrong-network-pool) grep -F 'dex_pools row 0 network row network differs from requested network: "preview" expected "mainnet"' "$TMP/${mode}.err" >/dev/null ;;
    pairs-raw-side-label) grep -F 'dex_pairs row 0 asset_b_label bare raw hex fragment: "4d494e"' "$TMP/${mode}.err" >/dev/null ;;
    volume-raw-fragment) grep -F 'dex_volume row 0 pair_label[1] bare raw hex fragment: "50414c4d0a"' "$TMP/${mode}.err" >/dev/null ;;
    volume-raw-side-label) grep -F 'dex_volume row 0 asset_b_label bare raw hex fragment: "5553444d"' "$TMP/${mode}.err" >/dev/null ;;
    trades-raw-side-label) grep -F 'dex_trades row 0 asset_out_label bare raw hex fragment: "5553444d"' "$TMP/${mode}.err" >/dev/null ;;
    trades-raw-label) grep -F 'dex_trades row 0 asset_in_label bare raw hex fragment: "4e49474854"' "$TMP/${mode}.err" >/dev/null ;;
    trades-raw-pair-label) grep -F 'dex_trades row 0 pair_label[0] bare raw hex fragment: "4e49474854"' "$TMP/${mode}.err" >/dev/null ;;
    trades-pair-side-mismatch) grep -F 'dex_trades row 0 pair_label pair_label sides differ from decoded side labels: "NIGHT/MIN" expected "NIGHT/USDM"' "$TMP/${mode}.err" >/dev/null ;;
    wrong-network-trade) grep -F 'dex_trades row 0 network row network differs from requested network: "preview" expected "mainnet"' "$TMP/${mode}.err" >/dev/null ;;
    orderbook-raw-label) grep -F 'dex_orderbook_fills row 0 asset_in_label bare raw hex fragment: "4e49474854"' "$TMP/${mode}.err" >/dev/null ;;
    orderbook-raw-pair-label) grep -F 'dex_orderbook_fills row 0 pair_label[0] bare raw hex fragment: "4e49474854"' "$TMP/${mode}.err" >/dev/null ;;
    orderbook-pair-side-mismatch) grep -F 'dex_orderbook_fills row 0 pair_label pair_label sides differ from decoded side labels: "NIGHT/MIN" expected "NIGHT/USDA"' "$TMP/${mode}.err" >/dev/null ;;
    wrong-network-orderbook) grep -F 'dex_orderbook_fills row 0 network row network differs from requested network: "preview" expected "mainnet"' "$TMP/${mode}.err" >/dev/null ;;
    shortened-too-short) grep -F 'dex_pools row 0 pair_label[1] malformed shortened raw fallback: "000de...7f057"' "$TMP/${mode}.err" >/dev/null ;;
    shortened-too-long) grep -F 'dex_pools row 0 pair_label[1] malformed shortened raw fallback: "000de1406b3f5...479dfa167f05752b1"' "$TMP/${mode}.err" >/dev/null ;;
    missing-pair-label) grep -F 'missing pair_label' "$TMP/${mode}.err" >/dev/null ;;
    malformed-pair-label) grep -F 'pair_label must have two sides' "$TMP/${mode}.err" >/dev/null ;;
    object-response) grep -F 'DEX pools route returned object, expected array' "$TMP/${mode}.err" >/dev/null ;;
    orderbook-object-response) grep -F 'DEX orderbook fills route returned object, expected array' "$TMP/${mode}.err" >/dev/null ;;
  esac
done

printf 'shortened-cip67-prefix\n' >"$mode_file"
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --allow-empty-trades \
  --out="$TMP/shortened-cip67-prefix.json" >"$TMP/shortened-cip67-prefix.out"
node - "$TMP/shortened-cip67-prefix.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (summary.shortened_raw_fallbacks !== 2) {
  throw new Error(`expected two shortened CIP-67 fallback observations, got ${summary.shortened_raw_fallbacks}`);
}
NODE

printf 'shortened-cross-route\n' >"$mode_file"
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --trade-pair-limit=1 \
  --out="$TMP/shortened-cross-route.json" >"$TMP/shortened-cross-route.out"
node - "$TMP/shortened-cross-route.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (summary.shortened_raw_fallbacks !== 8) {
  throw new Error(`expected eight shortened fallback observations, got ${summary.shortened_raw_fallbacks}`);
}
NODE

printf 'empty-orderbook-fills\n' >"$mode_file"
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out="$TMP/empty-orderbook-fills.json" >"$TMP/empty-orderbook-fills.out"
grep -F 'orderbook_fills=0' "$TMP/empty-orderbook-fills.out" >/dev/null
node - "$TMP/empty-orderbook-fills.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (summary.orderbook_fill_rows !== 0) throw new Error(`expected zero orderbook fill rows, got ${summary.orderbook_fill_rows}`);
if (summary.trade_rows === 0) throw new Error("expected normal DEX trade sampling to continue");
NODE

printf 'good\n' >"$mode_file"
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex=SUNDAESWAP_V3 >"$TMP/require-dex.out"
grep -F 'trades=' "$TMP/require-dex.out" >/dev/null

: >"$TMP/requests.log"
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex=WINGRIDERS_V2 \
  --out="$TMP/require-wing.json" >"$TMP/require-wing.out"
grep -F 'trades=' "$TMP/require-wing.out" >/dev/null
grep -F '/v1/dex/pools?network=mainnet&dex=WINGRIDERS_V2' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/pairs?network=mainnet&dex=WINGRIDERS_V2' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/volume?network=mainnet&dex=WINGRIDERS_V2' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/orderbook/fills?network=mainnet&dex=WINGRIDERS_V2' "$TMP/requests.log" >/dev/null
grep -F '/v1/dex/trades?network=mainnet&pair=ada%7Caf2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254&dex=WINGRIDERS_V2' "$TMP/requests.log" >/dev/null
node - "$TMP/require-wing.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (!summary.dex_samples.WINGRIDERS_V2) throw new Error("expected filtered WINGRIDERS_V2 sample");
NODE

: >"$TMP/requests.log"
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex=GENIUSYIELD \
  --allow-empty-trades \
  --out="$TMP/require-geniusyield.json" >"$TMP/require-geniusyield.out"
grep -F '/v1/dex/orderbook/fills?network=mainnet&dex=GENIUSYIELD' "$TMP/requests.log" >/dev/null
node - "$TMP/require-geniusyield.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (!summary.dex_samples.GENIUSYIELD) throw new Error("expected filtered GENIUSYIELD orderbook sample");
if (summary.dex_samples.GENIUSYIELD < 2) {
  throw new Error(`expected global plus filtered GENIUSYIELD samples, got ${summary.dex_samples.GENIUSYIELD}`);
}
NODE
if "$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex=AXO >/dev/null 2>"$TMP/require-missing.err"; then
  echo "expected DEX pair-label audit to fail without a required AXO sample" >&2
  exit 1
fi
grep -F 'required DEX filtered sample missing' "$TMP/require-missing.err" >/dev/null

printf 'wing-global-filter-empty\n' >"$mode_file"
if "$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex=WINGRIDERS_V2 \
  --out="$TMP/wing-global-filter-empty.json" >/dev/null 2>"$TMP/wing-global-filter-empty.err"; then
  echo "expected DEX pair-label audit to fail when global rows exist but filtered WingRiders routes are empty" >&2
  exit 1
fi
grep -F 'required DEX filtered sample missing' "$TMP/wing-global-filter-empty.err" >/dev/null
node - "$TMP/wing-global-filter-empty.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "failed") throw new Error(`unexpected status ${summary.status}`);
if (!summary.dex_samples.WINGRIDERS_V2) throw new Error("expected unfiltered WINGRIDERS_V2 sample");
if (summary.required_dex_samples.WINGRIDERS_V2 !== 0) {
  throw new Error(`expected zero filtered WINGRIDERS_V2 samples, got ${summary.required_dex_samples.WINGRIDERS_V2}`);
}
NODE

for mode in wing-raw-pool-label wing-raw-volume-label wing-raw-trade-label wing-trade-pair-side-mismatch; do
  printf '%s\n' "$mode" >"$mode_file"
  if "$ROOT/scripts/dex-pair-label-audit.sh" \
    --network=mainnet \
    --api-base="$API_BASE" \
    --require-dex=WINGRIDERS_V2 >"$TMP/${mode}.out" 2>"$TMP/${mode}.err"; then
    echo "expected DEX pair-label audit to fail in required WingRiders mode $mode" >&2
    exit 1
  fi
  case "$mode" in
    wing-raw-pool-label) grep -F 'dex_pools:WINGRIDERS_V2 row 0 asset_b_label bare raw hex fragment: "575254"' "$TMP/${mode}.err" >/dev/null ;;
    wing-raw-volume-label) grep -F 'dex_volume:WINGRIDERS_V2 row 0 pair_label[1] bare raw hex fragment: "575254"' "$TMP/${mode}.err" >/dev/null ;;
    wing-raw-trade-label) grep -F 'dex_trades:WINGRIDERS_V2 row 0 asset_out_label bare raw hex fragment: "575254"' "$TMP/${mode}.err" >/dev/null ;;
    wing-trade-pair-side-mismatch) grep -F 'dex_trades:WINGRIDERS_V2 row 0 pair_label pair_label sides differ from decoded side labels: "ADA/MIN" expected "ADA/WRT"' "$TMP/${mode}.err" >/dev/null ;;
  esac
done

printf 'geniusyield-raw-orderbook-label\n' >"$mode_file"
if "$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --require-dex=GENIUSYIELD \
  --allow-empty-trades >"$TMP/geniusyield-raw-orderbook-label.out" 2>"$TMP/geniusyield-raw-orderbook-label.err"; then
  echo "expected DEX pair-label audit to fail with required GeniusYield raw orderbook label" >&2
  exit 1
fi
grep -F 'dex_orderbook_fills:GENIUSYIELD row 0 asset_in_label bare raw hex fragment: "4e49474854"' \
  "$TMP/geniusyield-raw-orderbook-label.err" >/dev/null

printf 'empty\n' >"$mode_file"
if "$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" >/dev/null 2>&1; then
  echo "expected DEX pair-label audit to fail when both samples are empty" >&2
  exit 1
fi
"$ROOT/scripts/dex-pair-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --allow-empty \
  --allow-empty-trades >"$TMP/empty-allowed.out"
grep -F 'pools=0 pairs=0 volume=0 orderbook_fills=0 trades=0' "$TMP/empty-allowed.out" >/dev/null

echo "dex-pair-label-audit-test: ok"
