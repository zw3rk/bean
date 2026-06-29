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
const hoskyPolicy = "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235";
const hosky = {
  network: "mainnet",
  policy_id: hoskyPolicy,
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
const printable = {
  network: "mainnet",
  policy_id: "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  asset_name: "5052494e54",
  fingerprint: "asset1print0000000000000000000000000000000000000",
  supply: "42",
  holder_count: "7",
  first_mint_slot: "44584223",
  ticker: "",
  decimals: 0,
  name: "",
  asset_name_label: "PRINT",
  label: "PRINT",
};
const shortened = {
  network: "mainnet",
  policy_id: "cccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
  asset_name: "",
  fingerprint: "asset1abcd0000000000000000000000000000000000wxyz",
  supply: "1",
  holder_count: "1",
  first_mint_slot: "44584224",
  ticker: "",
  decimals: 0,
  name: "",
  asset_name_label: "",
  label: "asset1abcd...00wxyz",
};

function rowsFor(mode) {
  if (mode === "empty") return [];
  if (mode === "no-registry") return [
    { ...printable },
    { ...shortened },
  ];
  if (mode === "raw-fingerprint") return [
    { ...hosky, label: hosky.fingerprint },
    { ...printable },
  ];
  if (mode === "full-asset-id") return [
    { ...hosky, label: `${hosky.policy_id}.${hosky.asset_name}` },
    { ...printable },
  ];
  if (mode === "raw-hex-label") return [
    { ...hosky, label: "7ccb5f1c63" },
    { ...printable },
  ];
  if (mode === "raw-long-hex-label") return [
    { ...hosky, label: "0123456789abcdef012345" },
    { ...printable },
  ];
  if (mode === "wrong-network") return [
    { ...hosky, network: "preview" },
    { ...printable },
  ];
  if (mode === "missing-holder-count") {
    const row = { ...hosky };
    delete row.holder_count;
    return [row, { ...printable }];
  }
  if (mode === "missing-first-mint-slot") {
    const row = { ...hosky };
    delete row.first_mint_slot;
    return [row, { ...printable }];
  }
  if (mode === "duplicate-token") return [
    { ...hosky },
    { ...hosky },
    { ...printable },
  ];
  return [hosky, printable, shortened];
}

function detailRows(mode, url) {
  const policy = url.searchParams.get("policy") ?? "";
  const name = url.searchParams.get("name") ?? "";
  const row = rowsFor("good").find((candidate) => candidate.policy_id === policy && candidate.asset_name === name);
  if (!row) return [];
  if (mode === "detail-raw-label" && row.fingerprint === hosky.fingerprint) {
    return [{ ...row, label: row.fingerprint }];
  }
  if (mode === "detail-mismatch" && row.fingerprint === hosky.fingerprint) {
    return [{ ...row, supply: "999" }];
  }
  if (mode === "detail-first-mint-slot-mismatch" && row.fingerprint === hosky.fingerprint) {
    return [{ ...row, first_mint_slot: "44584299" }];
  }
  if (mode === "detail-asset-name-label-mismatch" && row.fingerprint === hosky.fingerprint) {
    return [{ ...row, asset_name_label: "HOSKY_RAW" }];
  }
  if (mode === "detail-wrong-network" && row.fingerprint === hosky.fingerprint) {
    return [{ ...row, network: "preview" }];
  }
  if (mode === "duplicate-detail" && row.fingerprint === hosky.fingerprint) {
    return [{ ...row }, { ...row }];
  }
  return [row];
}

function response(url) {
  const mode = modeFile ? fs.readFileSync(modeFile, "utf8").trim() : "good";
  if (mode === "object-response" && url.pathname === "/v1/cnt/tokens") return { rows: rowsFor("good") };
  if (url.pathname === "/v1/cnt/tokens") return rowsFor(mode);
  if (url.pathname === "/v1/cnt/token") return detailRows(mode, url);
  return { error: "not found" };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const body = response(url);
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

"$ROOT/scripts/cnt-label-audit.sh" \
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

grep -F '✓ CNT label audit: network=mainnet tokens=3 detail_rows=3 registry_rows=2' "$TMP/good.out" >/dev/null
node - "$TMP/good.json" <<'NODE'
const fs = require("node:fs");
const summary = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
if (summary.status !== "ok") throw new Error(`unexpected status ${summary.status}`);
if (summary.token_rows !== 3) throw new Error(`expected three token rows, got ${summary.token_rows}`);
if (summary.detail_rows !== 3) throw new Error(`expected three detail rows, got ${summary.detail_rows}`);
if (summary.shortened_raw_fallbacks !== 2) {
  throw new Error(`expected two shortened fallback observations, got ${summary.shortened_raw_fallbacks}`);
}
const hosky = summary.required_fingerprints.find(
  (row) => row.fingerprint === "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
);
if (!hosky) throw new Error("missing HOSKY required-fingerprint evidence");
if (hosky.label !== "HOSKY" || hosky.ticker !== "HOSKY" || hosky.name !== "HOSKY Token") {
  throw new Error(`bad HOSKY label evidence ${JSON.stringify(hosky)}`);
}
if (hosky.raw_supply_display !== "1,000,000,000,000,001") {
  throw new Error(`bad raw supply display ${hosky.raw_supply_display}`);
}
if (hosky.adjusted_supply !== "1,000,000,000.000001") {
  throw new Error(`bad adjusted supply ${hosky.adjusted_supply}`);
}
if (summary.errors.length !== 0) throw new Error(`unexpected errors ${JSON.stringify(summary.errors)}`);
NODE

for mode in raw-fingerprint full-asset-id raw-hex-label raw-long-hex-label wrong-network missing-holder-count missing-first-mint-slot duplicate-token detail-raw-label detail-mismatch detail-first-mint-slot-mismatch detail-asset-name-label-mismatch detail-wrong-network duplicate-detail no-registry object-response; do
  printf '%s\n' "$mode" >"$mode_file"
  if "$ROOT/scripts/cnt-label-audit.sh" \
    --network=mainnet \
    --api-base="$API_BASE" \
    --out="$TMP/${mode}.json" >/dev/null 2>"$TMP/${mode}.err"; then
    echo "expected CNT label audit to fail in mode $mode" >&2
    exit 1
  fi
  if [ "$mode" != "object-response" ]; then
    grep -F '"status": "failed"' "$TMP/${mode}.json" >/dev/null
  fi
  case "$mode" in
    raw-fingerprint) grep -F 'raw asset fingerprint' "$TMP/${mode}.err" >/dev/null ;;
    full-asset-id) grep -F 'full raw asset id' "$TMP/${mode}.err" >/dev/null ;;
    raw-hex-label) grep -F 'bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
    raw-long-hex-label) grep -F 'bare raw hex fragment' "$TMP/${mode}.err" >/dev/null ;;
    wrong-network) grep -F 'cnt_tokens row 0 network row network differs from requested network: "preview" expected "mainnet"' "$TMP/${mode}.err" >/dev/null ;;
    missing-holder-count) grep -F 'cnt_tokens row 0 holder_count holder_count is required' "$TMP/${mode}.err" >/dev/null ;;
    missing-first-mint-slot) grep -F 'cnt_tokens row 0 first_mint_slot first_mint_slot is required' "$TMP/${mode}.err" >/dev/null ;;
    duplicate-token) grep -F 'cnt_tokens row 1 fingerprint duplicate token identity in route sample' "$TMP/${mode}.err" >/dev/null ;;
    detail-raw-label) grep -F 'raw asset fingerprint' "$TMP/${mode}.err" >/dev/null ;;
    detail-mismatch) grep -F 'detail route differs from leaderboard row' "$TMP/${mode}.err" >/dev/null ;;
    detail-first-mint-slot-mismatch) grep -F 'cnt_token row 0 first_mint_slot detail route differs from leaderboard row' "$TMP/${mode}.err" >/dev/null ;;
    detail-asset-name-label-mismatch) grep -F 'cnt_token row 0 asset_name_label detail route differs from leaderboard row' "$TMP/${mode}.err" >/dev/null ;;
    detail-wrong-network) grep -F 'cnt_token row 0 network row network differs from requested network: "preview" expected "mainnet"' "$TMP/${mode}.err" >/dev/null ;;
    duplicate-detail) grep -F 'cnt_token row 0 rows detail route returned multiple rows for leaderboard asset' "$TMP/${mode}.err" >/dev/null ;;
    no-registry) grep -F 'public CNT routes have no registry-enriched rows' "$TMP/${mode}.err" >/dev/null ;;
    object-response) grep -F 'CNT tokens route returned object, expected array' "$TMP/${mode}.err" >/dev/null ;;
  esac
done

printf 'good\n' >"$mode_file"
if "$ROOT/scripts/cnt-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --no-mainnet-samples \
  --require-fingerprint=asset1missing0000000000000000000000000000000000:MISS >/dev/null 2>"$TMP/missing-required.err"; then
  echo "expected CNT label audit to fail without a required fingerprint sample" >&2
  exit 1
fi
grep -F 'required fingerprint missing' "$TMP/missing-required.err" >/dev/null

printf 'empty\n' >"$mode_file"
if "$ROOT/scripts/cnt-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" >/dev/null 2>&1; then
  echo "expected CNT label audit to fail when token sample is empty" >&2
  exit 1
fi
"$ROOT/scripts/cnt-label-audit.sh" \
  --network=mainnet \
  --api-base="$API_BASE" \
  --no-mainnet-samples \
  --allow-empty \
  --allow-no-registry >"$TMP/empty-allowed.out"
grep -F 'tokens=0 detail_rows=0 registry_rows=0' "$TMP/empty-allowed.out" >/dev/null

echo "cnt-label-audit-test: ok"
