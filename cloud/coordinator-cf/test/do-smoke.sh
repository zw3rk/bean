#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Live integration smoke test for the incremental bloom: drives the REAL Worker + BloomDO in the
# local workers runtime (wrangler dev / miniflare). PUT a body → the DO folds its id into the bloom →
# the debounced alarm mirrors it to KV → GET /known.bloom returns a bloom that contains the id.
#
# Run from cloud/coordinator-cf:  ../../  →  make coordinator-cf-smoke   (wrangler/node from nix).
set -euo pipefail
cd "$(dirname "$0")/.."

PORT=8787
ID=$(printf 'ab%.0s' $(seq 1 32)) # 64 hex chars = a 32-byte id
cleanup() { [ -n "${WPID:-}" ] && kill "$WPID" 2>/dev/null || true; }
trap cleanup EXIT

echo "→ starting wrangler dev (local; 300 ms flush)…"
# Local mode emulates R2 + KV + the DO; short BLOOM_FLUSH_MS so the alarm fires quickly. No
# AUTH_TOKEN in dev ⇒ the PUT capability check is skipped — but after the D1 hardening the no-token
# path is fail-closed unless ALLOW_INSECURE_DEV=1 is set explicitly (this local smoke opts in).
wrangler dev --port "$PORT" --var BLOOM_FLUSH_MS:300 --var BLOOM_M:65536 --var ALLOW_INSECURE_DEV:1 >/tmp/wr-dev.log 2>&1 &
WPID=$!

echo "→ waiting for readiness…"
for _ in $(seq 1 90); do
  curl -sf "http://localhost:$PORT/v1/health" >/dev/null 2>&1 && break
  sleep 1
done
curl -sf "http://localhost:$PORT/v1/health" >/dev/null || { echo "✗ worker never became ready"; tail -20 /tmp/wr-dev.log; exit 1; }

echo "→ HEAD /v1/health mirrors GET (200, not 404)…"
hc=$(curl -s -o /dev/null -w '%{http_code}' -I "http://localhost:$PORT/v1/health")
[ "$hc" = "200" ] || { echo "✗ HEAD /v1/health = $hc (want 200)"; exit 1; }

echo "→ PUT a body (key raw/preview/tx/$ID)…"
curl -sf -X PUT "http://localhost:$PORT/v1/bodies/put?key=raw/preview/tx/$ID&exp=0&sig=dev" --data-binary 'hello' >/dev/null

echo "→ waiting for the DO alarm to mirror the bloom to KV…"
sleep 2

echo "→ GET /v1/known.bloom and check the id is present…"
curl -sf "http://localhost:$PORT/v1/known.bloom?network=preview&have=0" -o /tmp/known.bloom
node --experimental-transform-types -e '
  import("./src/bloom.ts").then(async ({ BloomFilter }) => {
    const fs = await import("node:fs");
    const bytes = new Uint8Array(fs.readFileSync("/tmp/known.bloom"));
    const bloom = BloomFilter.fromBytes(bytes);
    const id = Uint8Array.from("'"$ID"'".match(/../g).map((h) => parseInt(h, 16)));
    const ok = bloom.mightContain(id);
    console.log(`   bloom generation=${bloom.generation} mightContain(id)=${ok}`);
    process.exit(ok ? 0 : 1);
  });
'
echo "✓ DO smoke test passed: body PUT → bloom contains its id (incremental path live)"
