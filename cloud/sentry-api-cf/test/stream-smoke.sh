#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Live integration smoke for the live-chain streaming hub (ChainHubDO, ADR-0026): drives the REAL
# Worker + Durable Object in the local workers runtime (wrangler dev / miniflare) and asserts the
# transport plumbing end-to-end:
#   1. GET  /v1/health                         → ok
#   1b. GET /v1/status                         → public deploy metadata
#   2. GET  /v1/stream?network=preview (SSE)   → emits `event: init`
#   3. POST /v1/stream/ingest (bearer) + block → the open SSE stream emits `event: update` (push fold)
#   3b. POST with a wrong bearer               → 401 (the push endpoint is gated)
#   4. WebSocket /v1/stream?network=preview    → receives an `init` message (the Hibernation transport)
#
# ClickHouse is NOT reachable from local dev (no sentry_ro password), so the DO's window query fails
# and `init` carries an EMPTY layout — by design (resilient init). We prove the PLUMBING here; live
# DATA is a post-deploy check (lode/runbooks/observatory-streaming-deploy.md).
#
# Run from the repo root:  nix develop -c make sentry-api-cf-smoke   (wrangler + node from nix).
set -euo pipefail
cd "$(dirname "$0")/.."

PORT=8787
TOKEN=smoke-token
trap 'kill ${WPID:-} 2>/dev/null || true' EXIT

echo "→ starting wrangler dev (local; STREAM_INGEST_TOKEN set)…"
wrangler dev --port "$PORT" --var STREAM_INGEST_TOKEN:"$TOKEN" >/tmp/sentry-api-wr.log 2>&1 &
WPID=$!

echo "→ waiting for readiness…"
for _ in $(seq 1 90); do
  curl -sf "http://localhost:$PORT/v1/health" >/dev/null 2>&1 && break
  sleep 1
done
curl -sf "http://localhost:$PORT/v1/health" >/dev/null || {
  echo "✗ worker never became ready"; tail -25 /tmp/sentry-api-wr.log; exit 1;
}
curl -sf "http://localhost:$PORT/v1/status" >/tmp/sentry-status.json || {
  echo "✗ status route failed"; tail -25 /tmp/sentry-api-wr.log; exit 1;
}
node -e '
const fs = require("node:fs");
const status = JSON.parse(fs.readFileSync("/tmp/sentry-status.json", "utf8"));
if (status.status !== "ok" || status.service !== "bean-sentry-api" || typeof status.worker_version !== "string" || status.worker_version.length === 0) {
  console.error("bad status payload", status);
  process.exit(1);
}
'
echo "✓ 1/5 health + status"

# 2. SSE init — open the stream briefly; it must announce `event: init`.
timeout 4 curl -Ns "http://localhost:$PORT/v1/stream?network=preview" >/tmp/sentry-sse1.out 2>/dev/null || true
grep -q "event: init" /tmp/sentry-sse1.out || { echo "✗ no init on the SSE stream"; cat /tmp/sentry-sse1.out; exit 1; }
echo "✓ 2/5 SSE init"

# 3. push → update — open a stream, push a block to the SAME network DO, expect an `update` frame.
( timeout 6 curl -Ns "http://localhost:$PORT/v1/stream?network=preview" >/tmp/sentry-sse2.out 2>/dev/null || true ) &
SPID=$!
sleep 1 # let it connect + receive its init before we push
BLOCK='{"block_hash":"aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00aa00","prev_hash":"0000000000000000000000000000000000000000000000000000000000000000","slot_no":1000,"block_no":500,"pool_id":"smoke","first_seen_ns":"1","sensors":1}'
code=$(curl -s -o /dev/null -w "%{http_code}" -X POST \
  -H "Authorization: Bearer $TOKEN" -H "content-type: application/json" \
  -d "$BLOCK" "http://localhost:$PORT/v1/stream/ingest?network=preview")
[ "$code" = "200" ] || { echo "✗ push not accepted (HTTP $code)"; tail -25 /tmp/sentry-api-wr.log; exit 1; }
wait "$SPID" 2>/dev/null || true
grep -q "event: update" /tmp/sentry-sse2.out || { echo "✗ push did not broadcast an update"; cat /tmp/sentry-sse2.out; exit 1; }
echo "✓ 3/5 push → update"

# 3b. push auth — a wrong bearer is rejected. The auth verdict is stably 401 (proven directly + the
# authMatches unit test); the local workers runtime occasionally answers a transient 503 under a rapid
# request sequence, so retry on 503 — but a 200 (a real auth bypass) fails immediately.
authok=
for _ in 1 2 3; do
  code=$(curl -s -o /dev/null -w "%{http_code}" -X POST -H "Authorization: Bearer wrong" \
    -d "$BLOCK" "http://localhost:$PORT/v1/stream/ingest?network=preview")
  case "$code" in
    401) authok=1; break ;;
    503) sleep 1 ;; # transient local-runtime hiccup — retry
    *)   echo "✗ bad-token push expected 401, got $code (auth bypass?)"; exit 1 ;;
  esac
done
[ -n "$authok" ] || { echo "✗ bad-token push never returned 401 (only transient 503s)"; exit 1; }
echo "✓ 4/5 push auth (bad token → 401)"

# 4. WebSocket init — Node 24 ships a global WebSocket; connect and expect an `init` message.
node -e '
const ws = new WebSocket("ws://localhost:'"$PORT"'/v1/stream?network=preview");
ws.addEventListener("message", (e) => {
  try { if (JSON.parse(e.data).event === "init") { console.log("ws init ok"); process.exit(0); } } catch {}
});
ws.addEventListener("error", () => process.exit(1));
setTimeout(() => process.exit(1), 6000);
' || { echo "✗ no init on the WebSocket transport"; tail -25 /tmp/sentry-api-wr.log; exit 1; }
echo "✓ 5/5 WebSocket init"

echo "✅ stream smoke passed (SSE init · push→update · push auth · WS init)"
