#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
SERVER_PID=
trap 'kill "$SERVER_PID" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT

fake_ch="$TMP/clickhouse-client"
cat >"$fake_ch" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

query=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --query)
      shift
      query="${1:-}"
      ;;
  esac
  shift || true
done

case "${FAKE_CH_MODE:-good}" in
  zero)
    if [[ "$query" == *"FORMAT TSV"* && "$query" == *"dex_pool_state"* && "$query" == *"cnt_asset"* ]]; then
      printf 'dex_pool_state\t0\n'
      printf 'dex_swap\t0\n'
      printf 'cnt_asset\t153340\n'
      printf 'cnt_cip26\t7450\n'
      exit 0
    fi
    ;;
  no_cip26)
    if [[ "$query" == *"FORMAT TSV"* && "$query" == *"dex_pool_state"* && "$query" == *"cnt_asset"* ]]; then
      printf 'dex_pool_state\t10\n'
      printf 'dex_swap\t20\n'
      printf 'cnt_asset\t153340\n'
      printf 'cnt_cip26\t0\n'
      exit 0
    fi
    ;;
esac

if [ "${FAKE_CH_REQUIRE_TRIM_CIP26:-0}" = "1" ] \
  && [[ "$query" == *"FORMAT TSV"* && "$query" == *"dex_pool_state"* && "$query" == *"cnt_asset"* ]] \
  && [[ "$query" != *"trim(ticker) != '' OR trim(name) != '' OR decimals != 0"* ]]; then
  echo "CIP-26 evidence query must trim ticker/name before counting registry rows" >&2
  exit 2
fi

if [[ "$query" == *"FROM sentry.dex_orderbook_fill"* && "$query" == *"GROUP BY dex"* && "$query" == *"ORDER BY dex"* ]]; then
  if [ "${FAKE_CH_MODE:-good}" = "with_orderbook" ]; then
    printf 'GENIUSYIELD\t4\n'
  fi
elif [[ "$query" == *"FROM sentry.dex_orderbook_fill"* && "$query" == *"FORMAT TSV"* ]]; then
  if [ "${FAKE_CH_MODE:-good}" = "with_orderbook" ]; then
    printf 'dex_orderbook_fill\t4\n'
  else
    printf 'dex_orderbook_fill\t0\n'
  fi
elif [[ "$query" == *"GROUP BY dex"* && "$query" == *"ORDER BY dex"* ]]; then
  printf 'MINSWAP_V1\t12\n'
  printf 'MINSWAP_V2\t8\n'
  printf 'SUNDAESWAP_V3\t5\n'
  if [ "${FAKE_CH_MODE:-good}" = "with_wing" ]; then
    printf 'WINGRIDERS_V2\t3\n'
  fi
elif [[ "$query" == *"FORMAT TSV"* && "$query" == *"dex_pool_state"* && "$query" == *"cnt_asset"* ]]; then
  printf 'dex_pool_state\t10\n'
  printf 'dex_swap\t20\n'
  printf 'cnt_asset\t30\n'
  printf 'cnt_cip26\t12\n'
else
  echo "unexpected query: $query" >&2
  exit 2
fi
EOF
chmod +x "$fake_ch"

mode_file="$TMP/mode"
printf 'good\n' >"$mode_file"
screenshot_mode_file="$TMP/screenshot-mode"
printf 'good\n' >"$screenshot_mode_file"
screenshot_log="$TMP/screenshot.log"
fake_screenshot="$TMP/fake-observatory-screenshot"
cat >"$fake_screenshot" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

url="$1"
out="$2"
mode="$(cat "$FAKE_SCREENSHOT_MODE_FILE")"
printf '%s\t%s\n' "$url" "$out" >>"$FAKE_SCREENSHOT_LOG"
case "$mode" in
  good)
    node - "$out" <<'NODE'
const fs = require("node:fs");
fs.writeFileSync(
  process.argv[2],
  Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
    "base64",
  ),
);
NODE
    ;;
  empty)
    : >"$out"
    ;;
  text)
    printf 'fake png screenshot for %s\n' "$url" >"$out"
    ;;
  signature-only)
    printf '\211PNG\r\n\032\nfake png screenshot for %s\n' "$url" >"$out"
    ;;
  fail)
    exit 7
    ;;
  *)
    echo "unknown fake screenshot mode: $mode" >&2
    exit 8
    ;;
esac
EOF
chmod +x "$fake_screenshot"
server_js="$TMP/server.mjs"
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
const aggregatePair = {
  network: "mainnet",
  asset_a: "lovelace",
  asset_b: "29d222ce763455e3d7a09a665ce554f00ac89d2e99a1a83d267170c6.4d494e",
  asset_a_label: "ADA",
  asset_b_label: "MIN",
  pair_label: "ADA/MIN",
  pair: "ada|29d222ce763455e3d7a09a665ce554f00ac89d2e99a1a83d267170c6.4d494e",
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
  pair_label: "ADA/WRT",
  ada_volume: "987654",
  trades: 3,
};
const wingTrade = {
  network: "mainnet",
  dex: "WINGRIDERS_V2",
  pool_id: "wing",
  pair: "ada|af2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254",
  pair_label: "ADA/WRT",
  asset_in: "lovelace",
  asset_in_label: "ADA",
  amount_in: "1000000",
  asset_out: "af2e27f580f7f08e93190a81f72462f153026d06450924726645891b.575254",
  asset_out_label: "WRT",
  amount_out: "42",
  tx_id: "aa",
  order_ref: "",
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
const orderbookFillRows = [];
const volumeRow = {
  network: "mainnet",
  pair: "aa.4e49474854|bb.5553444d",
  pair_label: "NIGHT/USDM",
  ada_volume: "123456",
  trades: 42,
};
const coverage = {
  network: "mainnet",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
};
const coverageWithWing = {
  network: "mainnet",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
};
const coverageWithOrderBook = {
  network: "mainnet",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "GENIUSYIELD"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "GENIUSYIELD"],
};
const status = {
  status: "ok",
  service: "bean-sentry-api",
  app_version: "0.1.0",
  worker_version: "test-worker-version",
  version_source: "env",
  git_sha: "188ae5b37",
  deployed_at: "2026-06-28T12:00:00Z",
  build_id: "test-build",
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
};
const statusWithWing = {
  ...status,
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
};
const statusWithOrderBook = {
  ...status,
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "GENIUSYIELD"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "GENIUSYIELD"],
};
const defaultStatus = {
  status: "ok",
  service: "bean-sentry-api",
  app_version: "0.1.0",
  worker_version: "0.1.0",
  version_source: "default",
  git_sha: null,
  deployed_at: null,
  build_id: null,
  implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3", "WINGRIDERS_V2"],
  public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"],
};
const requestCounts = new Map();
const observatoryHtml = `<!doctype html>
<html><body>
  <table id="mempool"></table>
  <table id="dexpools"></table>
  <table id="dextrades"></table>
  <table id="cnttokens"></table>
  <script>
    fetch("/v1/dex/pools");
    fetch("/v1/dex/trades");
    fetch("/v1/cnt/tokens");
  </script>
</body></html>`;
const badObservatoryHtml = `<!doctype html><html><body><table id="mempool"></table></body></html>`;

function response(url) {
  const pathname = url.pathname;
  const mode = modeFile ? fs.readFileSync(modeFile, "utf8").trim() : "good";
  const dex = url.searchParams.get("dex") ?? "";
  const countKey = `${mode}:${pathname}?dex=${dex}`;
  const requestCount = (requestCounts.get(countKey) ?? 0) + 1;
  requestCounts.set(countKey, requestCount);
  if (pathname === "/") return mode === "bad-observatory-html" ? badObservatoryHtml : observatoryHtml;
  if (pathname === "/v1/cnt/tokens") return [hosky];
  if (pathname === "/v1/cnt/token") {
    const policy = url.searchParams.get("policy");
    const name = url.searchParams.get("name");
    if (policy !== hosky.policy_id || name !== hosky.asset_name) return [];
    if (mode === "bad-cnt-token-route") return { rows: [hosky] };
    if (mode === "empty-cnt-token-detail") return [];
    if (mode === "mismatched-cnt-token-detail") return [{ ...hosky, label: hosky.fingerprint }];
    return [hosky];
  }
  if (pathname === "/v1/dex/pools") {
    if (dex === "GENIUSYIELD") return [];
    if (dex === "WINGRIDERS_V2" && mode === "wing-archive-empty" && requestCount === 1) return [];
    if (dex === "WINGRIDERS_V2" && (mode === "wing" || mode === "wing-no-coverage" || mode === "wing-raw-volume-label" || mode === "wing-archive-raw-volume-label")) return [wingPool];
    if (dex === "WINGRIDERS_V2" && mode === "wing-archive-empty") return [wingPool];
    return mode === "empty-pools" ? [] : [pawChicoin];
  }
  if (pathname === "/v1/dex/pairs") {
    if (dex === "GENIUSYIELD") return [];
    if (dex === "WINGRIDERS_V2" && mode === "wing-archive-empty" && requestCount === 1) return [];
    if (dex === "WINGRIDERS_V2" && (mode === "wing" || mode === "wing-no-coverage" || mode === "wing-raw-volume-label" || mode === "wing-archive-raw-volume-label")) return [wingPool];
    if (dex === "WINGRIDERS_V2" && mode === "wing-archive-empty") return [wingPool];
    return [aggregatePair];
  }
  if (pathname === "/v1/dex/volume") {
    if (dex === "GENIUSYIELD") return [];
    if (dex === "MINSWAP_V1") return [{ ...volumeRow, dex: "MINSWAP_V1" }];
    if (dex === "WINGRIDERS_V2" && mode === "wing-archive-raw-volume-label" && requestCount === 1) return [{ ...wingVolume, pair_label: "ADA/575254" }];
    if (dex === "WINGRIDERS_V2" && mode === "wing-raw-volume-label") return [{ ...wingVolume, pair_label: "ADA/575254" }];
    if (dex === "WINGRIDERS_V2" && (mode === "wing" || mode === "wing-no-coverage" || mode === "wing-archive-empty" || mode === "wing-archive-raw-volume-label")) return [wingVolume];
    if (mode === "bad-volume-route") return { rows: [volumeRow] };
    if (mode === "empty-volume") return [];
    return [volumeRow];
  }
  if (pathname === "/v1/dex/coverage") {
    if (mode === "coverage-public-not-implemented") {
      return { ...coverage, public_row_dexes: ["MINSWAP_V1", "BOGUS_DEX"] };
    }
    if (mode === "wing-no-coverage") {
      return coverage;
    }
    if (mode === "coverage-wing" || mode === "wing" || mode === "wing-raw-volume-label" || mode === "wing-archive-empty" || mode === "wing-archive-raw-volume-label") return coverageWithWing;
    if (mode === "coverage-orderbook" || mode === "orderbook" || mode === "orderbook-raw-label" || mode === "orderbook-archive-empty") return coverageWithOrderBook;
    return coverage;
  }
  if (pathname === "/v1/dex/trades") {
    const hasPair = url.searchParams.has("pair");
    if (!dex && !hasPair) {
      if (mode === "bad-global-trades-route") return { rows: [exactSundaeTrade] };
      if (mode === "empty-global-trades") return [];
      if (mode === "wrong-network-global-trades") return [{ ...exactSundaeTrade, network: "preview" }];
      if (mode === "missing-field-global-trades") {
        const { tx_id: _txId, ...tradeWithoutTxId } = exactSundaeTrade;
        return [tradeWithoutTxId];
      }
      if (mode === "missing-label-global-trades") {
        const { asset_out_label: _assetOutLabel, ...tradeWithoutAssetOutLabel } = exactSundaeTrade;
        return [tradeWithoutAssetOutLabel];
      }
      if (mode === "raw-global-trades-label") return [{ ...exactSundaeTrade, asset_in_label: "4e49474854" }];
      return [exactSundaeTrade];
    }
    if (dex === "GENIUSYIELD") return [];
    if (dex === "WINGRIDERS_V2" && (mode === "wing" || mode === "wing-no-coverage" || mode === "wing-raw-volume-label" || mode === "wing-archive-empty")) return [wingTrade];
    if (mode === "bad-trades-route") return { rows: [exactSundaeTrade] };
    if (mode === "empty-trades") return [];
    if (mode === "raw-trades-label") return [{ ...exactSundaeTrade, asset_out_label: "5553444d" }];
    if (mode === "trades-pair-side-mismatch") return [{ ...exactSundaeTrade, pair_label: "NIGHT/MIN" }];
    return [exactSundaeTrade];
  }
  if (pathname === "/v1/dex/orderbook/fills") {
    if (mode === "bad-orderbook-route") return { rows: orderbookFillRows };
    if (dex === "GENIUSYIELD" && mode === "orderbook-archive-empty" && requestCount === 1) return [];
    if (dex === "GENIUSYIELD" && mode === "orderbook-archive-empty") return [orderbookFill];
    if (dex === "GENIUSYIELD" && mode === "orderbook-raw-label") return [{ ...orderbookFill, asset_in_label: "4e49474854" }];
    if (dex === "GENIUSYIELD" && mode === "orderbook") return [orderbookFill];
    return orderbookFillRows;
  }
  if (pathname === "/v1/status") {
    if (mode === "default-status") return defaultStatus;
    if (mode === "coverage-orderbook" || mode === "orderbook" || mode === "orderbook-raw-label" || mode === "orderbook-archive-empty") {
      return statusWithOrderBook;
    }
    if (mode === "coverage-wing" || mode === "wing" || mode === "wing-raw-volume-label" || mode === "wing-archive-empty" || mode === "wing-archive-raw-volume-label") {
      return statusWithWing;
    }
    if (mode === "wing-no-coverage") {
      return status;
    }
    if (mode === "status-coverage-mismatch") {
      return { ...status, implemented_dexes: ["MINSWAP_V1", "MINSWAP_V2"] };
    }
    if (mode === "status-public-row-mismatch") {
      return { ...status, public_row_dexes: ["MINSWAP_V1", "MINSWAP_V2"] };
    }
    if (mode === "status-unknown-git-sha") {
      return { ...status, git_sha: "unknown" };
    }
    if (mode === "status-malformed-git-sha") {
      return { ...status, git_sha: "test-sha" };
    }
    if (mode === "status-malformed-deployed-at") {
      return { ...status, deployed_at: "2026-06-28 12:00:00" };
    }
    if (mode === "status-malformed-build-id") {
      return { ...status, build_id: "bad build" };
    }
    return status;
  }
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const body = response(url);
  if (typeof body === "string") {
    res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
    res.end(body);
    return;
  }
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

CLICKHOUSE_HTTP_URL='https://clickhouse:supersecret@clickhouse.example:8443/?password=othersecret&query=1' \
  "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/dry-run-http" \
  --run-id=dry_run_http \
  --worker-version=test-worker-version \
  --dry-run >"$TMP/dry-run-http.out"
grep -F 'clickhouse_http_url=https://<redacted>@clickhouse.example:8443/?password=<redacted>&query=1' \
  "$TMP/dry-run-http.out" >/dev/null
if grep -F 'supersecret' "$TMP/dry-run-http.out" >/dev/null || grep -F 'othersecret' "$TMP/dry-run-http.out" >/dev/null; then
  echo "expected dry-run output to redact credentials embedded in CLICKHOUSE_HTTP_URL" >&2
  exit 1
fi

"$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/dry-run-args" \
  --run-id=dry_run_args \
  --worker-version=test-worker-version \
  --dry-run \
  -- --password=supersecret --password othersecret --user default >"$TMP/dry-run-args.out"
grep -F 'clickhouse_args=--password=<redacted> --password <redacted> --user default' \
  "$TMP/dry-run-args.out" >/dev/null
if grep -F 'supersecret' "$TMP/dry-run-args.out" >/dev/null || grep -F 'othersecret' "$TMP/dry-run-args.out" >/dev/null; then
  echo "expected dry-run output to redact clickhouse-client password arguments" >&2
  exit 1
fi

FAKE_SCREENSHOT_MODE_FILE="$screenshot_mode_file" FAKE_SCREENSHOT_LOG="$screenshot_log" \
  CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/evidence" \
  --run-id=test_run \
  --worker-version=test-worker-version \
  --require-dex=MINSWAP_V1 \
  --require-dex-order-detail \
  --observatory-screenshot-cmd="$fake_screenshot" \
  --require-observatory-screenshot >"$TMP/good.out"

grep -F '✓ DEX/CNT operational evidence:' "$TMP/good.out" >/dev/null
grep -F 'required_dexes=MINSWAP_V1' "$TMP/good.out" >/dev/null
grep -F 'observatory_screenshot=1' "$TMP/good.out" >/dev/null
grep -F 'worker_version=test-worker-version' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_app_version=0.1.0' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_version=test-worker-version' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_version_source=env' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_git_sha=188ae5b37' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_deployed_at=2026-06-28T12:00:00Z' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_build_id=test-build' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'dex_pool_state_rows=10' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'dex_swap_rows=20' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'dex_orderbook_fill_rows=0' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'cnt_asset_rows=30' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'cnt_cip26_rows=12' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'clickhouse_protocol_set=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'clickhouse_orderbook_protocol_set=' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'worker_status_public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'required_dexes=MINSWAP_V1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'required_orderbook_dexes=' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_pools_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_pairs_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_volume_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_trades_global_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_trades_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_trades_pair=aa.4e49474854|bb.5553444d' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_dex_orderbook_fills_sample_rows=0' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_cnt_tokens_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_cnt_token_detail_sample_rows=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_cnt_token_detail_fingerprint=asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9' "$TMP/evidence/evidence.properties" >/dev/null
grep -E '^public_observatory_html_bytes=[1-9][0-9]*$' "$TMP/evidence/evidence.properties" >/dev/null
grep -E '^public_observatory_html_sha256=[0-9a-f]{64}$' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_observatory_screenshot_captured=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -E '^public_observatory_screenshot_bytes=[1-9][0-9]*$' "$TMP/evidence/evidence.properties" >/dev/null
grep -E '^public_observatory_screenshot_sha256=[0-9a-f]{64}$' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_observatory_screenshot_width=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'public_observatory_screenshot_height=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'require_observatory_screenshot=1' "$TMP/evidence/evidence.properties" >/dev/null
grep -F 'cnt_token_detail=1' "$TMP/evidence/evidence.md" >/dev/null
grep -F "public observatory screenshot: \`captured=1\`" "$TMP/evidence/evidence.md" >/dev/null
grep -F "\`width=1\`, \`height=1\`" "$TMP/evidence/evidence.md" >/dev/null
grep -F 'public DEX order-detail evidence: rows=1' "$TMP/evidence/public-route-evidence.txt" >/dev/null
grep -F 'public required DEX evidence: dex=MINSWAP_V1 pools=1 pairs=1' "$TMP/evidence/public-route-evidence.txt" >/dev/null
grep -F 'DEX pair-label audit: network=mainnet' "$TMP/evidence/dex-pair-label-audit.txt" >/dev/null
grep -F 'CNT label audit: network=mainnet' "$TMP/evidence/cnt-label-audit.txt" >/dev/null
grep -F '"MINSWAP_V1"' "$TMP/evidence/dex-pair-label-audit.json" >/dev/null
[ -s "$TMP/evidence/public-dex-pools.json" ]
[ -s "$TMP/evidence/public-dex-pairs.json" ]
[ -s "$TMP/evidence/public-dex-volume.json" ]
[ -s "$TMP/evidence/public-dex-trades-global.json" ]
[ -s "$TMP/evidence/public-dex-trades.json" ]
[ -s "$TMP/evidence/public-dex-orderbook-fills.json" ]
[ -s "$TMP/evidence/public-dex-coverage.json" ]
[ -s "$TMP/evidence/public-cnt-tokens.json" ]
[ -s "$TMP/evidence/public-cnt-token.json" ]
[ -s "$TMP/evidence/public-worker-status.json" ]
[ -s "$TMP/evidence/public-observatory-index.html" ]
[ -s "$TMP/evidence/public-observatory-screenshot.png" ]
[ -s "$TMP/evidence/clickhouse-row-counts.tsv" ]
[ -s "$TMP/evidence/dex-pair-label-audit.json" ]
[ -s "$TMP/evidence/cnt-label-audit.json" ]
grep -F "$API_BASE/" "$screenshot_log" >/dev/null

FAKE_CH_REQUIRE_TRIM_CIP26=1 CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/trim-cip26" \
  --run-id=trim_cip26 \
  --worker-version=test-worker-version >"$TMP/trim-cip26.out"
grep -F 'cnt_cip26_rows=12' "$TMP/trim-cip26/evidence.properties" >/dev/null

printf 'bad-cnt-token-route\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/bad-cnt-token-route" \
  --run-id=bad_cnt_token_route \
  --worker-version=test-worker-version >"$TMP/bad-cnt-token-route.out" 2>"$TMP/bad-cnt-token-route.err"; then
  echo "expected operational evidence to fail when CNT token detail route is not an array" >&2
  exit 1
fi
grep -F 'CNT token detail evidence returned object, expected array' "$TMP/bad-cnt-token-route.err" >/dev/null

printf 'empty-cnt-token-detail\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/empty-cnt-token-detail" \
  --run-id=empty_cnt_token_detail \
  --worker-version=test-worker-version >"$TMP/empty-cnt-token-detail.out" 2>"$TMP/empty-cnt-token-detail.err"; then
  echo "expected operational evidence to fail when CNT token detail route is empty" >&2
  exit 1
fi
grep -F 'public /v1/cnt/token sample is empty' "$TMP/empty-cnt-token-detail.err" >/dev/null

printf 'mismatched-cnt-token-detail\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/mismatched-cnt-token-detail" \
  --run-id=mismatched_cnt_token_detail \
  --worker-version=test-worker-version >"$TMP/mismatched-cnt-token-detail.out" 2>"$TMP/mismatched-cnt-token-detail.err"; then
  echo "expected operational evidence to fail when CNT token detail metadata differs from token list" >&2
  exit 1
fi
grep -F 'public /v1/cnt/token field label differs from /v1/cnt/tokens' "$TMP/mismatched-cnt-token-detail.err" >/dev/null

printf 'good\n' >"$mode_file"

if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/invalid-dex-name" \
  --run-id=invalid_dex_name \
  --worker-version=test-worker-version \
  --require-dex='wingriders;drop' >"$TMP/invalid-dex-name.out" 2>"$TMP/invalid-dex-name.err"; then
  echo "expected operational evidence to fail with invalid required DEX name" >&2
  exit 1
fi
grep -F 'required DEX names must contain only uppercase letters' "$TMP/invalid-dex-name.err" >/dev/null

if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-required-dex-clickhouse" \
  --run-id=missing_required_dex_clickhouse \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/missing-required-dex-clickhouse.out" 2>"$TMP/missing-required-dex-clickhouse.err"; then
  echo "expected operational evidence to fail when required DEX is missing from ClickHouse" >&2
  exit 1
fi
grep -F 'required DEX WINGRIDERS_V2 is missing from ClickHouse protocol set' "$TMP/missing-required-dex-clickhouse.err" >/dev/null

printf 'wing-no-coverage\n' >"$mode_file"
if FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-required-dex-coverage" \
  --run-id=missing_required_dex_coverage \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/missing-required-dex-coverage.out" 2>"$TMP/missing-required-dex-coverage.err"; then
  echo "expected operational evidence to fail when required DEX is missing from public coverage" >&2
  exit 1
fi
grep -F 'required DEX WINGRIDERS_V2 is missing from public /v1/dex/coverage public_row_dexes' "$TMP/missing-required-dex-coverage.err" >/dev/null

printf 'coverage-wing\n' >"$mode_file"
if FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-dex-wing-no-sample" \
  --run-id=required_dex_wing_no_sample \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/required-dex-wing-no-sample.out" 2>"$TMP/required-dex-wing-no-sample.err"; then
  echo "expected operational evidence to fail when required DEX coverage exists without filtered samples" >&2
  exit 1
fi
grep -F 'archived required DEX WINGRIDERS_V2 pools/pairs artifacts returned no matching dex rows' \
  "$TMP/required-dex-wing-no-sample.err" >/dev/null

printf 'wing-archive-empty\n' >"$mode_file"
if FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-dex-wing-archive-empty" \
  --run-id=required_dex_wing_archive_empty \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/required-dex-wing-archive-empty.out" 2>"$TMP/required-dex-wing-archive-empty.err"; then
  echo "expected operational evidence to fail when archived required DEX artifacts are empty" >&2
  exit 1
fi
grep -F 'archived required DEX WINGRIDERS_V2 pools/pairs artifacts are empty' \
  "$TMP/required-dex-wing-archive-empty.err" >/dev/null

printf 'wing-archive-raw-volume-label\n' >"$mode_file"
if FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-dex-wing-archive-raw-volume-label" \
  --run-id=required_dex_wing_archive_raw_volume_label \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/required-dex-wing-archive-raw-volume-label.out" 2>"$TMP/required-dex-wing-archive-raw-volume-label.err"; then
  echo "expected operational evidence to fail when archived required DEX artifacts leak raw labels" >&2
  exit 1
fi
grep -F 'archived required DEX WINGRIDERS_V2 volume row 0 pair_label[1] bare raw hex fragment' \
  "$TMP/required-dex-wing-archive-raw-volume-label.err" >/dev/null

printf 'wing\n' >"$mode_file"
if FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-dex-wing-good" \
  --run-id=required_dex_wing_good \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/required-dex-wing-good.out" 2>"$TMP/required-dex-wing-good.err"; then
  :
else
  cat "$TMP/required-dex-wing-good.err" >&2
  echo "expected operational evidence to pass with required WINGRIDERS_V2 coverage and filtered samples" >&2
  exit 1
fi
grep -F 'required_dexes=WINGRIDERS_V2' "$TMP/required-dex-wing-good/evidence.properties" >/dev/null
grep -F 'public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2' "$TMP/required-dex-wing-good/evidence.properties" >/dev/null
grep -F 'public required DEX evidence: dex=WINGRIDERS_V2 pools=1 pairs=1' "$TMP/required-dex-wing-good/public-route-evidence.txt" >/dev/null
grep -F '"WINGRIDERS_V2"' "$TMP/required-dex-wing-good/dex-pair-label-audit.json" >/dev/null
[ -s "$TMP/required-dex-wing-good/public-dex-pools-WINGRIDERS_V2.json" ]
[ -s "$TMP/required-dex-wing-good/public-dex-pairs-WINGRIDERS_V2.json" ]
[ -s "$TMP/required-dex-wing-good/public-dex-volume-WINGRIDERS_V2.json" ]

printf 'orderbook\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-required-orderbook-clickhouse" \
  --run-id=missing_required_orderbook_clickhouse \
  --worker-version=test-worker-version \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/missing-required-orderbook-clickhouse.out" 2>"$TMP/missing-required-orderbook-clickhouse.err"; then
  echo "expected operational evidence to fail when required order-book DEX is missing from ClickHouse" >&2
  exit 1
fi
grep -F 'required order-book DEX GENIUSYIELD is missing from ClickHouse order-book protocol set' \
  "$TMP/missing-required-orderbook-clickhouse.err" >/dev/null

printf 'good\n' >"$mode_file"
if FAKE_CH_MODE=with_orderbook CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-required-orderbook-coverage" \
  --run-id=missing_required_orderbook_coverage \
  --worker-version=test-worker-version \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/missing-required-orderbook-coverage.out" 2>"$TMP/missing-required-orderbook-coverage.err"; then
  echo "expected operational evidence to fail when required order-book DEX is missing from public coverage" >&2
  exit 1
fi
grep -F 'required order-book DEX GENIUSYIELD is missing from public /v1/dex/coverage public_row_dexes' \
  "$TMP/missing-required-orderbook-coverage.err" >/dev/null

printf 'coverage-orderbook\n' >"$mode_file"
if FAKE_CH_MODE=with_orderbook CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-orderbook-no-fills" \
  --run-id=required_orderbook_no_fills \
  --worker-version=test-worker-version \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/required-orderbook-no-fills.out" 2>"$TMP/required-orderbook-no-fills.err"; then
  echo "expected operational evidence to fail when required order-book DEX has no filtered fill rows" >&2
  exit 1
fi
grep -F 'archived required order-book DEX GENIUSYIELD fills artifact is empty' \
  "$TMP/required-orderbook-no-fills.err" >/dev/null

printf 'orderbook-archive-empty\n' >"$mode_file"
if FAKE_CH_MODE=with_orderbook CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-orderbook-archive-empty" \
  --run-id=required_orderbook_archive_empty \
  --worker-version=test-worker-version \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/required-orderbook-archive-empty.out" 2>"$TMP/required-orderbook-archive-empty.err"; then
  echo "expected operational evidence to fail when archived required order-book artifacts are empty" >&2
  exit 1
fi
grep -F 'archived required order-book DEX GENIUSYIELD fills artifact is empty' \
  "$TMP/required-orderbook-archive-empty.err" >/dev/null

printf 'orderbook\n' >"$mode_file"
if FAKE_CH_MODE=with_orderbook CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-orderbook-good" \
  --run-id=required_orderbook_good \
  --worker-version=test-worker-version \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/required-orderbook-good.out" 2>"$TMP/required-orderbook-good.err"; then
  :
else
  cat "$TMP/required-orderbook-good.err" >&2
  echo "expected operational evidence to pass with required GENIUSYIELD order-book coverage and filtered fills" >&2
  exit 1
fi
grep -F 'required_orderbook_dexes=GENIUSYIELD' "$TMP/required-orderbook-good/evidence.properties" >/dev/null
grep -F 'dex_orderbook_fill_rows=4' "$TMP/required-orderbook-good/evidence.properties" >/dev/null
grep -F 'clickhouse_orderbook_protocol_set=GENIUSYIELD' "$TMP/required-orderbook-good/evidence.properties" >/dev/null
grep -F 'public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,GENIUSYIELD' "$TMP/required-orderbook-good/evidence.properties" >/dev/null
grep -F 'public required order-book DEX evidence: dex=GENIUSYIELD fills=1' \
  "$TMP/required-orderbook-good/public-route-evidence.txt" >/dev/null
grep -F '"GENIUSYIELD"' "$TMP/required-orderbook-good/dex-pair-label-audit.json" >/dev/null
[ -s "$TMP/required-orderbook-good/public-dex-orderbook-fills-GENIUSYIELD.json" ]

printf 'orderbook-raw-label\n' >"$mode_file"
if FAKE_CH_MODE=with_orderbook CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-orderbook-raw-label" \
  --run-id=required_orderbook_raw_label \
  --worker-version=test-worker-version \
  --require-orderbook-dex=GENIUSYIELD >"$TMP/required-orderbook-raw-label.out" 2>"$TMP/required-orderbook-raw-label.err"; then
  echo "expected operational evidence to fail when required order-book DEX has a raw fill label" >&2
  exit 1
fi
grep -F 'archived required order-book DEX GENIUSYIELD fills row 0 asset_in_label bare raw hex fragment' \
  "$TMP/required-orderbook-raw-label.err" >/dev/null

printf 'good\n' >"$mode_file"

printf 'wing-raw-volume-label\n' >"$mode_file"
if FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-dex-wing-raw-volume-label" \
  --run-id=required_dex_wing_raw_volume_label \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 >"$TMP/required-dex-wing-raw-volume-label.out" 2>"$TMP/required-dex-wing-raw-volume-label.err"; then
  echo "expected operational evidence to fail when required DEX label audit finds a raw volume label" >&2
  exit 1
fi
grep -F 'pair_label[1] bare raw hex fragment' \
  "$TMP/required-dex-wing-raw-volume-label.err" >/dev/null

printf 'wing-raw-volume-label\n' >"$mode_file"
printf 'good\n' >"$screenshot_mode_file"
if FAKE_SCREENSHOT_MODE_FILE="$screenshot_mode_file" FAKE_SCREENSHOT_LOG="$screenshot_log" \
  FAKE_CH_MODE=with_wing CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-dex-wing-raw-volume-label-with-screenshot" \
  --run-id=required_dex_wing_raw_volume_label_with_screenshot \
  --worker-version=test-worker-version \
  --require-dex=WINGRIDERS_V2 \
  --observatory-screenshot-cmd="$fake_screenshot" \
  --require-observatory-screenshot >"$TMP/required-dex-wing-raw-volume-label-with-screenshot.out" 2>"$TMP/required-dex-wing-raw-volume-label-with-screenshot.err"; then
  echo "expected operational evidence screenshot capture to still fail on required DEX raw labels" >&2
  exit 1
fi
grep -F 'pair_label[1] bare raw hex fragment' \
  "$TMP/required-dex-wing-raw-volume-label-with-screenshot.err" >/dev/null
[ -s "$TMP/required-dex-wing-raw-volume-label-with-screenshot/public-observatory-screenshot.png" ]

printf 'good\n' >"$mode_file"

if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-worker" \
  --run-id=missing_worker >/dev/null 2>&1; then
  echo "expected operational evidence to fail without Worker version" >&2
  exit 1
fi

if FAKE_CH_MODE=zero CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/zero" \
  --run-id=zero_counts \
  --worker-version=test-worker-version >/dev/null 2>&1; then
  echo "expected operational evidence to fail with empty ClickHouse DEX counts" >&2
  exit 1
fi

if FAKE_CH_MODE=no_cip26 CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/no-cip26" \
  --run-id=no_cip26 \
  --worker-version=test-worker-version >/dev/null 2>&1; then
  echo "expected operational evidence to fail with empty ClickHouse CIP-26 metadata counts" >&2
  exit 1
fi

printf 'empty-pools\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/empty-public" \
  --run-id=empty_public \
  --worker-version=test-worker-version >/dev/null 2>&1; then
  echo "expected operational evidence to fail with empty public DEX pools sample" >&2
  exit 1
fi

printf 'default-status\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/default-status" \
  --run-id=default_status \
  --worker-version=test-worker-version >"$TMP/default-status.out" 2>"$TMP/default-status.err"; then
  echo "expected operational evidence to fail when /v1/status reports default deploy metadata" >&2
  exit 1
fi
grep -F 'expected "env"' "$TMP/default-status.err" >/dev/null

for mode in status-unknown-git-sha status-malformed-git-sha status-malformed-deployed-at status-malformed-build-id; do
  printf '%s\n' "$mode" >"$mode_file"
  if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
    --network=mainnet \
    --api-base="$API_BASE" \
    --out-dir="$TMP/$mode" \
    --run-id="${mode//-/_}" \
    --worker-version=test-worker-version >"$TMP/$mode.out" 2>"$TMP/$mode.err"; then
    echo "expected operational evidence to fail in status metadata mode $mode" >&2
    exit 1
  fi
  case "$mode" in
    status-unknown-git-sha|status-malformed-git-sha)
      grep -F 'Worker status git_sha is malformed' "$TMP/$mode.err" >/dev/null
      ;;
    status-malformed-deployed-at)
      grep -F 'Worker status deployed_at is malformed' "$TMP/$mode.err" >/dev/null
      ;;
    status-malformed-build-id)
      grep -F 'Worker status build_id is malformed' "$TMP/$mode.err" >/dev/null
      ;;
  esac
done

printf 'status-coverage-mismatch\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/status-coverage-mismatch" \
  --run-id=status_coverage_mismatch \
  --worker-version=test-worker-version >"$TMP/status-coverage-mismatch.out" 2>"$TMP/status-coverage-mismatch.err"; then
  echo "expected operational evidence to fail when /v1/status and /v1/dex/coverage disagree" >&2
  exit 1
fi
grep -F 'public /v1/status implemented_dexes differ from /v1/dex/coverage' "$TMP/status-coverage-mismatch.err" >/dev/null

printf 'coverage-public-not-implemented\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/coverage-public-not-implemented" \
  --run-id=coverage_public_not_implemented \
  --worker-version=test-worker-version >"$TMP/coverage-public-not-implemented.out" 2>"$TMP/coverage-public-not-implemented.err"; then
  echo "expected operational evidence to fail when public_row_dexes is not implemented" >&2
  exit 1
fi
grep -F 'public /v1/dex/coverage public_row_dexes is not a subset of implemented_dexes' \
  "$TMP/coverage-public-not-implemented.err" >/dev/null

printf 'status-public-row-mismatch\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/status-public-row-mismatch" \
  --run-id=status_public_row_mismatch \
  --worker-version=test-worker-version >"$TMP/status-public-row-mismatch.out" 2>"$TMP/status-public-row-mismatch.err"; then
  echo "expected operational evidence to fail when /v1/status and /v1/dex/coverage public rows disagree" >&2
  exit 1
fi
grep -F 'public /v1/status public_row_dexes differ from /v1/dex/coverage' "$TMP/status-public-row-mismatch.err" >/dev/null

printf 'good\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/required-screenshot-missing-cmd" \
  --run-id=required_screenshot_missing_cmd \
  --worker-version=test-worker-version \
  --require-observatory-screenshot >"$TMP/required-screenshot-missing-cmd.out" 2>"$TMP/required-screenshot-missing-cmd.err"; then
  echo "expected operational evidence to fail when screenshot is required without a command" >&2
  exit 1
fi
grep -F 'set --observatory-screenshot-cmd or OBSERVATORY_SCREENSHOT_CMD' "$TMP/required-screenshot-missing-cmd.err" >/dev/null

printf 'empty\n' >"$screenshot_mode_file"
if FAKE_SCREENSHOT_MODE_FILE="$screenshot_mode_file" FAKE_SCREENSHOT_LOG="$screenshot_log" \
  CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/empty-screenshot" \
  --run-id=empty_screenshot \
  --worker-version=test-worker-version \
  --observatory-screenshot-cmd="$fake_screenshot" >"$TMP/empty-screenshot.out" 2>"$TMP/empty-screenshot.err"; then
  echo "expected operational evidence to fail when screenshot command writes an empty artifact" >&2
  exit 1
fi
grep -F 'observatory screenshot command did not create a non-empty public-observatory-screenshot.png' "$TMP/empty-screenshot.err" >/dev/null

printf 'text\n' >"$screenshot_mode_file"
if FAKE_SCREENSHOT_MODE_FILE="$screenshot_mode_file" FAKE_SCREENSHOT_LOG="$screenshot_log" \
  CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/text-screenshot" \
  --run-id=text_screenshot \
  --worker-version=test-worker-version \
  --observatory-screenshot-cmd="$fake_screenshot" >"$TMP/text-screenshot.out" 2>"$TMP/text-screenshot.err"; then
  echo "expected operational evidence to fail when screenshot command writes a non-PNG artifact" >&2
  exit 1
fi
grep -F 'observatory screenshot artifact is not a PNG file' "$TMP/text-screenshot.err" >/dev/null

printf 'signature-only\n' >"$screenshot_mode_file"
if FAKE_SCREENSHOT_MODE_FILE="$screenshot_mode_file" FAKE_SCREENSHOT_LOG="$screenshot_log" \
  CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/signature-only-screenshot" \
  --run-id=signature_only_screenshot \
  --worker-version=test-worker-version \
  --observatory-screenshot-cmd="$fake_screenshot" >"$TMP/signature-only-screenshot.out" 2>"$TMP/signature-only-screenshot.err"; then
  echo "expected operational evidence to fail when screenshot command writes only a PNG signature" >&2
  exit 1
fi
grep -F 'observatory screenshot artifact is missing the PNG IHDR chunk' "$TMP/signature-only-screenshot.err" >/dev/null

printf 'good\n' >"$screenshot_mode_file"

printf 'bad-orderbook-route\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/bad-orderbook-route" \
  --run-id=bad_orderbook_route \
  --worker-version=test-worker-version >"$TMP/bad-orderbook-route.out" 2>"$TMP/bad-orderbook-route.err"; then
  echo "expected operational evidence to fail when orderbook fills route is not an array" >&2
  exit 1
fi
grep -F 'DEX orderbook fills evidence returned object, expected array' "$TMP/bad-orderbook-route.err" >/dev/null

printf 'bad-volume-route\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/bad-volume-route" \
  --run-id=bad_volume_route \
  --worker-version=test-worker-version >"$TMP/bad-volume-route.out" 2>"$TMP/bad-volume-route.err"; then
  echo "expected operational evidence to fail when DEX volume route is not an array" >&2
  exit 1
fi
grep -F 'DEX volume evidence returned object, expected array' "$TMP/bad-volume-route.err" >/dev/null

printf 'empty-volume\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/empty-volume" \
  --run-id=empty_volume \
  --worker-version=test-worker-version >"$TMP/empty-volume.out" 2>"$TMP/empty-volume.err"; then
  echo "expected operational evidence to fail with empty public DEX volume sample" >&2
  exit 1
fi
grep -F 'public /v1/dex/volume sample is empty' "$TMP/empty-volume.err" >/dev/null

printf 'bad-global-trades-route\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/bad-global-trades-route" \
  --run-id=bad_global_trades_route \
  --worker-version=test-worker-version >"$TMP/bad-global-trades-route.out" 2>"$TMP/bad-global-trades-route.err"; then
  echo "expected operational evidence to fail when global DEX trades route is not an array" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades global evidence returned object, expected array' \
  "$TMP/bad-global-trades-route.err" >/dev/null

printf 'empty-global-trades\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/empty-global-trades" \
  --run-id=empty_global_trades \
  --worker-version=test-worker-version >"$TMP/empty-global-trades.out" 2>"$TMP/empty-global-trades.err"; then
  echo "expected operational evidence to fail with empty global DEX trades sample" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades global sample is empty' "$TMP/empty-global-trades.err" >/dev/null

printf 'wrong-network-global-trades\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/wrong-network-global-trades" \
  --run-id=wrong_network_global_trades \
  --worker-version=test-worker-version >"$TMP/wrong-network-global-trades.out" 2>"$TMP/wrong-network-global-trades.err"; then
  echo "expected operational evidence to fail when global DEX trades rows have the wrong network" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades global row 0 network "preview" does not match "mainnet"' \
  "$TMP/wrong-network-global-trades.err" >/dev/null

printf 'missing-field-global-trades\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-field-global-trades" \
  --run-id=missing_field_global_trades \
  --worker-version=test-worker-version >"$TMP/missing-field-global-trades.out" 2>"$TMP/missing-field-global-trades.err"; then
  echo "expected operational evidence to fail when global DEX trades rows are missing fields" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades global row 0 is missing tx_id' \
  "$TMP/missing-field-global-trades.err" >/dev/null

printf 'missing-label-global-trades\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/missing-label-global-trades" \
  --run-id=missing_label_global_trades \
  --worker-version=test-worker-version >"$TMP/missing-label-global-trades.out" 2>"$TMP/missing-label-global-trades.err"; then
  echo "expected operational evidence to fail when global DEX trades rows are missing decoded labels" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades global row 0 is missing asset_out_label' \
  "$TMP/missing-label-global-trades.err" >/dev/null

printf 'raw-global-trades-label\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/raw-global-trades-label" \
  --run-id=raw_global_trades_label \
  --worker-version=test-worker-version >"$TMP/raw-global-trades-label.out" 2>"$TMP/raw-global-trades-label.err"; then
  echo "expected operational evidence to fail when global DEX trades rows leak raw labels" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades global row 0 asset_in_label bare raw hex fragment' \
  "$TMP/raw-global-trades-label.err" >/dev/null

printf 'bad-trades-route\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/bad-trades-route" \
  --run-id=bad_trades_route \
  --worker-version=test-worker-version >"$TMP/bad-trades-route.out" 2>"$TMP/bad-trades-route.err"; then
  echo "expected operational evidence to fail when DEX trades route is not an array" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades sample for pair aa.4e49474854|bb.5553444d evidence returned object, expected array' \
  "$TMP/bad-trades-route.err" >/dev/null

printf 'empty-trades\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/empty-trades" \
  --run-id=empty_trades \
  --worker-version=test-worker-version >"$TMP/empty-trades.out" 2>"$TMP/empty-trades.err"; then
  echo "expected operational evidence to fail with empty public DEX trades sample" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades sample for pair aa.4e49474854|bb.5553444d sample is empty' \
  "$TMP/empty-trades.err" >/dev/null

printf 'raw-trades-label\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/raw-trades-label" \
  --run-id=raw_trades_label \
  --worker-version=test-worker-version >"$TMP/raw-trades-label.out" 2>"$TMP/raw-trades-label.err"; then
  echo "expected operational evidence to fail when pair-scoped DEX trades rows leak raw labels" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades sample for pair aa.4e49474854|bb.5553444d row 0 asset_out_label bare raw hex fragment' \
  "$TMP/raw-trades-label.err" >/dev/null

printf 'trades-pair-side-mismatch\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/trades-pair-side-mismatch" \
  --run-id=trades_pair_side_mismatch \
  --worker-version=test-worker-version >"$TMP/trades-pair-side-mismatch.out" 2>"$TMP/trades-pair-side-mismatch.err"; then
  echo "expected operational evidence to fail when pair-scoped DEX trades labels mismatch" >&2
  exit 1
fi
grep -F 'public /v1/dex/trades sample for pair aa.4e49474854|bb.5553444d row 0 pair_label sides differ from decoded side labels' \
  "$TMP/trades-pair-side-mismatch.err" >/dev/null

printf 'bad-observatory-html\n' >"$mode_file"
if CLICKHOUSE_CLIENT_BIN="$fake_ch" "$ROOT/scripts/dex-cnt-operational-evidence.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --out-dir="$TMP/bad-observatory-html" \
  --run-id=bad_observatory_html \
  --worker-version=test-worker-version >"$TMP/bad-observatory-html.out" 2>"$TMP/bad-observatory-html.err"; then
  echo "expected operational evidence to fail when observatory HTML lacks panel markers" >&2
  exit 1
fi
grep -F 'public observatory HTML is missing marker id="dexpools"' "$TMP/bad-observatory-html.err" >/dev/null

echo "dex-cnt-operational-evidence-test: ok"
