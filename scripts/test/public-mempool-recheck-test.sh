#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
SERVER_PID=
trap 'kill "$SERVER_PID" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT

mode_file="$TMP/mode"
port_file="$TMP/port"
cat >"$TMP/server.mjs" <<'NODE'
import fs from "node:fs";
import http from "node:http";

const modeFile = process.env.MODE_FILE;
const portFile = process.env.PORT_FILE;
const txA = "a".repeat(64);
const txB = "b".repeat(64);

function mode() {
  return fs.readFileSync(modeFile, "utf8").trim();
}

const server = http.createServer((req, res) => {
  const current = mode();
  if (req.url.startsWith("/v1/mempool")) {
    res.setHeader("content-type", "application/json");
    if (current === "empty") {
      res.end("[]");
      return;
    }
    if (current === "nobody") {
      res.end(JSON.stringify([{ network: "mainnet", tx_id: txA, have_body: false }]));
      return;
    }
    if (current === "shortids") {
      res.end(JSON.stringify([
        { network: "mainnet", tx_id: "aa", have_body: true },
        { network: "mainnet", tx_id: "bb", have_body: 1 },
      ]));
      return;
    }
    res.end(JSON.stringify([
      { network: "mainnet", tx_id: txA, have_body: true },
      { network: "mainnet", tx_id: txB, have_body: 1 },
    ]));
    return;
  }
  if (req.url === `/v1/bodies/mainnet/tx/${txA}`) {
    res.end(Buffer.from("body-aa"));
    return;
  }
  if (req.url === `/v1/bodies/mainnet/tx/${txB}`) {
    res.end(Buffer.from("body-bb"));
    return;
  }
  res.statusCode = 404;
  res.end("missing");
});

server.listen(0, "127.0.0.1", () => {
  fs.writeFileSync(portFile, String(server.address().port));
});
NODE

printf 'good\n' >"$mode_file"
MODE_FILE="$mode_file" PORT_FILE="$port_file" node "$TMP/server.mjs" &
SERVER_PID="$!"
for _ in $(seq 1 50); do
  [ -s "$port_file" ] && break
  sleep 0.1
done
[ -s "$port_file" ] || { echo "test server did not start" >&2; exit 1; }
base="http://127.0.0.1:$(cat "$port_file")"

"$ROOT/scripts/public-mempool-recheck.sh" \
  --api-base="$base" \
  --network=mainnet \
  --out-dir="$TMP/good" \
  --run-id=test_good \
  --require-rows \
  --require-body \
  >"$TMP/good.out"
grep -F 'verdict=pass' "$TMP/good/summary.properties" >/dev/null
grep -F 'body_samples_ok=2' "$TMP/good/summary.properties" >/dev/null
grep -F $'GET\t/v1/bodies/mainnet/tx/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t200' "$TMP/good/tx-body-samples.tsv" >/dev/null
grep -F $'GET\t/v1/bodies/mainnet/tx/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\t200' "$TMP/good/tx-body-samples.tsv" >/dev/null

if "$ROOT/scripts/public-mempool-recheck.sh" \
  --api-base="$base" \
  --network=mainnet \
  --out-dir="$TMP/zero-body-samples" \
  --run-id=test_zero_body_samples \
  --require-body \
  --body-sample-count=0 \
  >"$TMP/zero-body-samples.out" 2>"$TMP/zero-body-samples.err"; then
  echo "expected --require-body --body-sample-count=0 to fail" >&2
  exit 1
fi
grep -F 'body sample count must be positive when --require-body is set' \
  "$TMP/zero-body-samples.err" >/dev/null

printf 'empty\n' >"$mode_file"
if "$ROOT/scripts/public-mempool-recheck.sh" \
  --api-base="$base" \
  --network=mainnet \
  --out-dir="$TMP/empty" \
  --run-id=test_empty \
  --require-rows \
  >"$TMP/empty.out" 2>"$TMP/empty.err"; then
  echo "expected empty mempool recheck to fail with --require-rows" >&2
  exit 1
fi
grep -F '/v1/mempool returned zero rows' "$TMP/empty.err" >/dev/null

printf 'nobody\n' >"$mode_file"
if "$ROOT/scripts/public-mempool-recheck.sh" \
  --api-base="$base" \
  --network=mainnet \
  --out-dir="$TMP/nobody" \
  --run-id=test_nobody \
  --require-rows \
  --require-body \
  >"$TMP/nobody.out" 2>"$TMP/nobody.err"; then
  echo "expected no-body mempool recheck to fail with --require-body" >&2
  exit 1
fi
grep -F 'body-backed mempool rows' "$TMP/nobody.err" >/dev/null

printf 'shortids\n' >"$mode_file"
if "$ROOT/scripts/public-mempool-recheck.sh" \
  --api-base="$base" \
  --network=mainnet \
  --out-dir="$TMP/shortids" \
  --run-id=test_shortids \
  --require-rows \
  --require-body \
  >"$TMP/shortids.out" 2>"$TMP/shortids.err"; then
  echo "expected short tx ids to fail with --require-body" >&2
  exit 1
fi
grep -F 'body-backed mempool rows' "$TMP/shortids.err" >/dev/null

echo "public-mempool-recheck test ok"
