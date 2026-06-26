#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

hash_file() {
  sha256sum "$1" | awk '{print $1}'
}

safe_label() {
  printf '%s' "$1" | tr '/:?&= ' '_______'
}

write_json_capture() {
  local dir="$1" label="$2" body="$3" safe
  safe="$(safe_label "$label")"
  printf '%s\n' "$body" >"$dir/$safe.body"
  printf '{"type":"object"}\n' >"$dir/$safe.shape.json"
}

NODE_BIN="${NODE_BIN:-}"
if [ -z "$NODE_BIN" ]; then
  if command -v node >/dev/null 2>&1; then
    NODE_BIN="$(command -v node)"
  else
    echo "node is required for bean-index preview smoke stub runtime test" >&2
    exit 1
  fi
fi

pick_ports() {
  "$NODE_BIN" - <<'JS'
const net = require("net");

(async () => {
  const servers = [];
  for (let i = 0; i < 10; i += 1) {
    await new Promise((resolve, reject) => {
      const server = net.createServer();
      server.on("error", reject);
      server.listen(0, "127.0.0.1", () => {
        servers.push(server);
        resolve();
      });
    });
  }
  console.log(servers.map((server) => server.address().port).join(" "));
  for (const server of servers) {
    server.close();
  }
})().catch((error) => {
  console.error(error);
  process.exit(1);
});
JS
}

OUT_DIR="$TMP/report" \
PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" caddy-commands >/dev/null

cmd="$TMP/report/caddy-smoke-commands.sh"
[ -f "$cmd" ] || { echo "missing generated Caddy smoke command script" >&2; exit 1; }

grep -F 'https://preview.idx.kalxas.com/health' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/matches' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/rich/cnt/tokens' "$cmd" >/dev/null
grep -F 'limit=0' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/rich/dex/pools' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip' "$cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/ogmios' "$cmd" >/dev/null
head -1 "$TMP/report/README.md" | grep -F -- '---' >/dev/null

if grep -F 'https://preview.idx.kalxas.com/cnt/tokens' "$cmd" >/dev/null; then
  echo "public CNT route must include /rich prefix" >&2
  exit 1
fi

if grep -F 'https://preview.idx.kalxas.com/dex/pools' "$cmd" >/dev/null; then
  echo "public DEX route must include /rich prefix" >&2
  exit 1
fi

if OUT_DIR="$TMP/public-cutover-missing" "$ROOT/scripts/bean-index-preview-smoke.sh" record-public-cutover >/dev/null 2>&1; then
  echo "record-public-cutover must fail without command, revision, or service state evidence" >&2
  exit 1
fi
OUT_DIR="$TMP/public-cutover-record" \
PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
PUBLIC_CUTOVER_REVISION="rev-preview-lsm" \
PUBLIC_CUTOVER_OPERATOR="ci" \
PUBLIC_CUTOVER_NOTES="test record" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" record-public-cutover >/dev/null
grep -F 'verdict=pass' "$TMP/public-cutover-record/public-cutover.properties" >/dev/null
grep -F 'cutover_evidence=rev-preview-lsm' "$TMP/public-cutover-record/public-cutover.properties" >/dev/null
grep -F 'operator=ci' "$TMP/public-cutover-record/public-cutover.properties" >/dev/null

OUT_DIR="$TMP/report-overrides" \
PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
PUBLIC_MATCHES_PATH="/matches/addr_test1qpz" \
PUBLIC_TOKENS_PATH="/rich/cnt/tokens?ranking=top_supply&limit=1" \
PUBLIC_DEX_POOLS_PATH="/rich/dex/pools?limit=1" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" caddy-commands >/dev/null

override_cmd="$TMP/report-overrides/caddy-smoke-commands.sh"
grep -F 'https://preview.idx.kalxas.com/matches/addr_test1qpz' "$override_cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/rich/cnt/tokens' "$override_cmd" >/dev/null
grep -F 'https://preview.idx.kalxas.com/rich/dex/pools' "$override_cmd" >/dev/null
grep -F 'public_matches_path=/matches/addr_test1qpz' "$TMP/report-overrides/caddy-environment.properties" >/dev/null
grep -F 'public_tokens_path=/rich/cnt/tokens?ranking=top_supply&limit=1' "$TMP/report-overrides/caddy-environment.properties" >/dev/null
grep -F 'public_dex_pools_path=/rich/dex/pools?limit=1' "$TMP/report-overrides/caddy-environment.properties" >/dev/null

echo "bean-index-preview-smoke public route generation ok"

stop_evidence="$TMP/stop-runtimes"
mkdir -p "$stop_evidence/runtime"
sleep 60 &
stop_pid="$!"
printf '%s\n' "$stop_pid" >"$stop_evidence/runtime/fake.pid"
OUT_DIR="$stop_evidence" "$ROOT/scripts/bean-index-preview-smoke.sh" stop-started-runtimes >/dev/null
grep -F 'verdict=pass' "$stop_evidence/runtime/stop-evidence.properties" >/dev/null
set +e
wait "$stop_pid"
stop_rc="$?"
set -e
if [ "$stop_rc" -eq 0 ]; then
  echo "stop-started-runtimes did not stop captured pid" >&2
  exit 1
fi

lsm="$TMP/lsm"
mkdir -p "$lsm/projections"
printf 'handle-state\n' >"$lsm/projections/handle.cbor"
projection_hash="$(hash_file "$lsm/projections/handle.cbor")"
cat >"$lsm/bean-index-lsm.properties" <<EOF
schemaVersion=1
network=preview
tipSlot=100
tipHash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
projection.count=1
projection.0.name=handle
projection.0.version=1
projection.0.tipSlot=100
projection.0.tipHash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
projection.0.sha256=$projection_hash
projection.0.path=handle.cbor
EOF
cp "$lsm/bean-index-lsm.properties" "$lsm/projections/bean-index-projections.properties"

immutable="$TMP/immutabledb"
snapshot="$TMP/snapshot"
fake_bin="$TMP/fake-bean-index"
mkdir -p "$immutable" "$snapshot"
printf 'bean-immutable-segment\n' >"$immutable/seg-000000.dat"
cat >"$fake_bin" <<'EOF'
#!/usr/bin/env bash
if [ "${FAKE_BEAN_INDEX_SERVE:-0}" != "1" ]; then
  exit 0
fi
exec "${FAKE_NODE_BIN:-node}" - "$@" <<'JS'
const http = require("http");

const values = {};
for (const arg of process.argv.slice(2)) {
  if (arg.startsWith("--") && arg.includes("=")) {
    const index = arg.indexOf("=");
    values[arg.slice(2, index)] = arg.slice(index + 1);
  }
}

const tipHash = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
const tipSlot = Number(process.env.FAKE_TIP_SLOT || "101");
const kupoSlot = Number(process.env.FAKE_KUPO_SLOT || tipSlot);
const ogmiosSlot = Number(process.env.FAKE_OGMIOS_SLOT || tipSlot);
const utxorpcSlot = Number(process.env.FAKE_UTXORPC_SLOT || tipSlot);

function send(res, status, body, contentType = "application/json") {
  const encoded = Buffer.from(contentType === "application/json" ? JSON.stringify(body) : body);
  res.writeHead(status, {
    "Content-Type": contentType,
    "Content-Length": encoded.length,
  });
  res.end(encoded);
}

function serverFor(kind) {
  return http.createServer((req, res) => {
    req.on("data", () => {});
    req.on("end", () => {
      if (kind === "kupo" && req.method === "GET") {
        if (req.url === "/health") {
          send(res, 200, { most_recent_checkpoint: kupoSlot, connection_status: "connected" });
        } else if (req.url.startsWith("/matches")) {
          send(res, 200, [{ transaction_id: "tx1", output_index: 0 }]);
        } else if (req.url === "/metrics") {
          send(res, 200, "bean_index_stub 1\n", "text/plain");
        } else {
          send(res, 404, { error: "missing" });
        }
      } else if (kind === "ogmios" && req.method === "GET" && req.url === "/health") {
        send(res, 200, { status: "ok" });
      } else if (kind === "ogmios" && req.method === "POST") {
        send(res, 200, { jsonrpc: "2.0", result: { slot: ogmiosSlot, id: tipHash }, id: "stub" });
      } else if (kind === "utxorpc" && req.method === "POST") {
        send(res, 200, { tip: { slot: utxorpcSlot, hash: tipHash } });
      } else if (kind === "rich" && req.method === "GET" && req.url.startsWith("/cnt/tokens")) {
        send(res, 200, []);
      } else if (kind === "rich" && req.method === "GET" && req.url.startsWith("/dex/pools")) {
        if (process.env.FAKE_DEX_DISABLED === "1") {
          send(res, 200, { error: "DEX disabled; use --immutabledb + --from-genesis" });
        } else {
          send(res, 200, []);
        }
      } else {
        send(res, 404, { error: "missing" });
      }
    });
  });
}

const servers = [];
for (const [kind, key] of [
  ["kupo", "kupo-port"],
  ["ogmios", "ogmios-port"],
  ["utxorpc", "utxorpc-port"],
  ["rich", "rich-port"],
]) {
  if (values[key]) {
    const server = serverFor(kind);
    server.listen(Number(values[key]), "127.0.0.1");
    servers.push(server);
  }
}

function shutdown() {
  let remaining = servers.length;
  if (remaining === 0) {
    process.exit(0);
  }
  for (const server of servers) {
    server.close(() => {
      remaining -= 1;
      if (remaining === 0) {
        process.exit(0);
      }
    });
  }
}

process.on("SIGTERM", shutdown);
process.on("SIGINT", shutdown);
setInterval(() => {}, 1000);
JS
exit 0
EOF
chmod +x "$fake_bin"
todo_hash_before="$(hash_file "$ROOT/lode/plan/configurable-backend-bean-index-todos.md")"
OUT_DIR="$TMP/preflight-pass" \
LSM_DIR="$lsm" \
IMMUTABLEDB="$immutable" \
SNAPSHOT_DIR="$snapshot" \
BEAN_INDEX_BIN="$fake_bin" \
PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
PUBLIC_MATCHES_PATH="/matches/addr_test1qpz" \
PREFLIGHT_REQUIRE_FREE_PORTS=0 \
  "$ROOT/scripts/bean-index-preview-smoke.sh" preflight >/dev/null
grep -F 'verdict=pass' "$TMP/preflight-pass/preflight.properties" >/dev/null
grep -F 'PREFLIGHT_REQUIRE_FREE_PORTS=0' "$TMP/preflight-pass/preflight/preflight.tsv" >/dev/null
grep -F 'bean ImmutableDb segment store' "$TMP/preflight-pass/preflight/preflight.tsv" >/dev/null
[ ! -d "$TMP/preflight-pass/runtime" ] || { echo "preflight must not start runtimes" >&2; exit 1; }
todo_hash_after="$(hash_file "$ROOT/lode/plan/configurable-backend-bean-index-todos.md")"
[ "$todo_hash_after" = "$todo_hash_before" ] || { echo "preflight must not edit todo file" >&2; exit 1; }

cardano_node_immutable="$TMP/cardano-node-immutabledb"
mkdir -p "$cardano_node_immutable"
printf 'cardano-node-chunk\n' >"$cardano_node_immutable/00000.chunk"
if OUT_DIR="$TMP/preflight-cardano-node-immutabledb" \
  LSM_DIR="$lsm" \
  IMMUTABLEDB="$cardano_node_immutable" \
  SNAPSHOT_DIR="$snapshot" \
  BEAN_INDEX_BIN="$fake_bin" \
  PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
  PUBLIC_MATCHES_PATH="/matches/addr_test1qpz" \
  PREFLIGHT_REQUIRE_FREE_PORTS=0 \
    "$ROOT/scripts/bean-index-preview-smoke.sh" preflight >/dev/null 2>&1; then
  echo "preflight must fail for cardano-node ImmutableDB layout" >&2
  exit 1
fi
grep -F 'verdict=fail' "$TMP/preflight-cardano-node-immutabledb/preflight.properties" >/dev/null
grep -F 'looks like cardano-node ImmutableDB' "$TMP/preflight-cardano-node-immutabledb/preflight/preflight.tsv" >/dev/null

if OUT_DIR="$TMP/preflight-missing-snapshot" \
  LSM_DIR="$lsm" \
  IMMUTABLEDB="$immutable" \
  SNAPSHOT_DIR="$TMP/missing-snapshot" \
  BEAN_INDEX_BIN="$fake_bin" \
  PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
  PUBLIC_MATCHES_PATH="/matches/addr_test1qpz" \
  PREFLIGHT_REQUIRE_FREE_PORTS=0 \
    "$ROOT/scripts/bean-index-preview-smoke.sh" preflight >/dev/null 2>&1; then
  echo "preflight must fail when required snapshot dir is missing" >&2
  exit 1
fi
grep -F 'verdict=fail' "$TMP/preflight-missing-snapshot/preflight.properties" >/dev/null

if OUT_DIR="$TMP/preflight-no-public" \
  LSM_DIR="$lsm" \
  IMMUTABLEDB="$immutable" \
  SNAPSHOT_DIR="$snapshot" \
  BEAN_INDEX_BIN="$fake_bin" \
  PREFLIGHT_REQUIRE_FREE_PORTS=0 \
    "$ROOT/scripts/bean-index-preview-smoke.sh" preflight >/dev/null 2>&1; then
  echo "preflight must fail when public URL is required but missing" >&2
  exit 1
fi
grep -F 'Public base URL' "$TMP/preflight-no-public/preflight/preflight.tsv" >/dev/null

if OUT_DIR="$TMP/preflight-duplicate-port" \
  LSM_DIR="$lsm" \
  IMMUTABLEDB="$immutable" \
  SNAPSHOT_DIR="$snapshot" \
  BEAN_INDEX_BIN="$fake_bin" \
  PUBLIC_BASE_URL="https://preview.idx.kalxas.com" \
  PUBLIC_MATCHES_PATH="/matches/addr_test1qpz" \
  LSM_KUPO_PORT=1542 \
  SNAPSHOT_KUPO_PORT=1542 \
  PREFLIGHT_REQUIRE_FREE_PORTS=0 \
    "$ROOT/scripts/bean-index-preview-smoke.sh" preflight >/dev/null 2>&1; then
  echo "preflight must fail when LSM and snapshot ports overlap" >&2
  exit 1
fi
grep -F 'Distinct LSM/snapshot ports' "$TMP/preflight-duplicate-port/preflight/preflight.tsv" >/dev/null

read -r lsm_kupo lsm_ogmios lsm_ogmios_ws lsm_utxorpc lsm_rich snapshot_kupo snapshot_ogmios snapshot_ogmios_ws snapshot_utxorpc snapshot_rich <<<"$(pick_ports)"
side_by_side="$TMP/side-by-side"
OUT_DIR="$side_by_side" \
LSM_DIR="$lsm" \
IMMUTABLEDB="$immutable" \
SNAPSHOT_DIR="$snapshot" \
BEAN_INDEX_BIN="$fake_bin" \
FAKE_NODE_BIN="$NODE_BIN" \
FAKE_BEAN_INDEX_SERVE=1 \
WAIT_TIMEOUT=15 \
WAIT_INTERVAL=1 \
LSM_KUPO_PORT="$lsm_kupo" \
LSM_OGMIOS_PORT="$lsm_ogmios" \
LSM_OGMIOS_WS_PORT="$lsm_ogmios_ws" \
LSM_UTXORPC_PORT="$lsm_utxorpc" \
LSM_RICH_PORT="$lsm_rich" \
SNAPSHOT_KUPO_PORT="$snapshot_kupo" \
SNAPSHOT_OGMIOS_PORT="$snapshot_ogmios" \
SNAPSHOT_OGMIOS_WS_PORT="$snapshot_ogmios_ws" \
SNAPSHOT_UTXORPC_PORT="$snapshot_utxorpc" \
SNAPSHOT_RICH_PORT="$snapshot_rich" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" start-side-by-side >/dev/null
grep -F 'verdict=pass' "$side_by_side/side-by-side.properties" >/dev/null
grep -F 'status.verdict=pass' "$side_by_side/comparison/comparison-verdict.properties" >/dev/null
grep -F 'shape.verdict=pass' "$side_by_side/comparison/comparison-verdict.properties" >/dev/null
grep -F 'count.verdict=pass' "$side_by_side/comparison/comparison-verdict.properties" >/dev/null
grep -F 'lsm_pid_alive_after_probe=pass' "$side_by_side/side-by-side.properties" >/dev/null
grep -F 'snapshot_pid_alive_after_probe=pass' "$side_by_side/side-by-side.properties" >/dev/null
kill -0 "$(cat "$side_by_side/runtime/lsm.pid")"
kill -0 "$(cat "$side_by_side/runtime/snapshot.pid")"
grep -F 'verdict=pass' "$side_by_side/lsm/tip-vs-manifest.properties" >/dev/null
grep -F 'verdict=pass' "$side_by_side/lsm/dex-route-evidence.txt" >/dev/null
grep -F 'body_status=available' "$side_by_side/lsm/dex-route-evidence.txt" >/dev/null
if grep -F 'kupo-metrics' "$side_by_side/lsm/statuses.tsv" >/dev/null; then
  echo "default side-by-side smoke must skip Kupo /metrics" >&2
  exit 1
fi
grep -F -- "--backend=lsm" "$side_by_side/runtime/lsm.command" >/dev/null
grep -F -- "--backend=snapshot" "$side_by_side/runtime/snapshot.command" >/dev/null
side_by_side_metrics="$TMP/side-by-side-metrics"
OUT_DIR="$side_by_side_metrics" \
LSM_DIR="$lsm" \
IMMUTABLEDB="$immutable" \
SNAPSHOT_DIR="$snapshot" \
BEAN_INDEX_BIN="$fake_bin" \
PROBE_METRICS=1 \
LSM_KUPO_PORT="$lsm_kupo" \
LSM_OGMIOS_PORT="$lsm_ogmios" \
LSM_UTXORPC_PORT="$lsm_utxorpc" \
LSM_RICH_PORT="$lsm_rich" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" smoke-direct >/dev/null
grep -F 'lsm-kupo-metrics	GET	200' "$side_by_side_metrics/lsm/statuses.tsv" >/dev/null
OUT_DIR="$side_by_side" "$ROOT/scripts/bean-index-preview-smoke.sh" stop-started-runtimes >/dev/null
grep -F 'verdict=pass' "$side_by_side/runtime/stop-evidence.properties" >/dev/null

read -r disabled_lsm_kupo disabled_lsm_ogmios disabled_lsm_ogmios_ws disabled_lsm_utxorpc disabled_lsm_rich disabled_snapshot_kupo disabled_snapshot_ogmios disabled_snapshot_ogmios_ws disabled_snapshot_utxorpc disabled_snapshot_rich <<<"$(pick_ports)"
disabled_dex="$TMP/disabled-dex"
OUT_DIR="$disabled_dex" \
LSM_DIR="$lsm" \
IMMUTABLEDB="$immutable" \
SNAPSHOT_DIR="$snapshot" \
BEAN_INDEX_BIN="$fake_bin" \
FAKE_NODE_BIN="$NODE_BIN" \
FAKE_BEAN_INDEX_SERVE=1 \
FAKE_DEX_DISABLED=1 \
WAIT_TIMEOUT=15 \
WAIT_INTERVAL=1 \
LSM_KUPO_PORT="$disabled_lsm_kupo" \
LSM_OGMIOS_PORT="$disabled_lsm_ogmios" \
LSM_OGMIOS_WS_PORT="$disabled_lsm_ogmios_ws" \
LSM_UTXORPC_PORT="$disabled_lsm_utxorpc" \
LSM_RICH_PORT="$disabled_lsm_rich" \
SNAPSHOT_KUPO_PORT="$disabled_snapshot_kupo" \
SNAPSHOT_OGMIOS_PORT="$disabled_snapshot_ogmios" \
SNAPSHOT_OGMIOS_WS_PORT="$disabled_snapshot_ogmios_ws" \
SNAPSHOT_UTXORPC_PORT="$disabled_snapshot_utxorpc" \
SNAPSHOT_RICH_PORT="$disabled_snapshot_rich" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" start-side-by-side >/dev/null
grep -F 'body_status=disabled-or-error' "$disabled_dex/lsm/dex-route-evidence.txt" >/dev/null
grep -F 'verdict=fail-disabled' "$disabled_dex/lsm/dex-route-evidence.txt" >/dev/null
OUT_DIR="$disabled_dex" "$ROOT/scripts/bean-index-preview-smoke.sh" stop-started-runtimes >/dev/null

read -r low_tip_lsm_kupo low_tip_lsm_ogmios low_tip_lsm_ogmios_ws low_tip_lsm_utxorpc low_tip_lsm_rich low_tip_snapshot_kupo low_tip_snapshot_ogmios low_tip_snapshot_ogmios_ws low_tip_snapshot_utxorpc low_tip_snapshot_rich <<<"$(pick_ports)"
low_tip="$TMP/low-ogmios-tip"
OUT_DIR="$low_tip" \
LSM_DIR="$lsm" \
IMMUTABLEDB="$immutable" \
SNAPSHOT_DIR="$snapshot" \
BEAN_INDEX_BIN="$fake_bin" \
FAKE_NODE_BIN="$NODE_BIN" \
FAKE_BEAN_INDEX_SERVE=1 \
FAKE_KUPO_SLOT=101 \
FAKE_OGMIOS_SLOT=90 \
FAKE_UTXORPC_SLOT=101 \
WAIT_TIMEOUT=15 \
WAIT_INTERVAL=1 \
LSM_KUPO_PORT="$low_tip_lsm_kupo" \
LSM_OGMIOS_PORT="$low_tip_lsm_ogmios" \
LSM_OGMIOS_WS_PORT="$low_tip_lsm_ogmios_ws" \
LSM_UTXORPC_PORT="$low_tip_lsm_utxorpc" \
LSM_RICH_PORT="$low_tip_lsm_rich" \
SNAPSHOT_KUPO_PORT="$low_tip_snapshot_kupo" \
SNAPSHOT_OGMIOS_PORT="$low_tip_snapshot_ogmios" \
SNAPSHOT_OGMIOS_WS_PORT="$low_tip_snapshot_ogmios_ws" \
SNAPSHOT_UTXORPC_PORT="$low_tip_snapshot_utxorpc" \
SNAPSHOT_RICH_PORT="$low_tip_snapshot_rich" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" start-side-by-side >/dev/null
grep -F 'served.kupo.most_recent_checkpoint=101' "$low_tip/lsm/tip-vs-manifest.properties" >/dev/null
grep -F 'served.ogmios.tip.slot=90' "$low_tip/lsm/tip-vs-manifest.properties" >/dev/null
grep -F 'served.utxorpc.tip.slot=101' "$low_tip/lsm/tip-vs-manifest.properties" >/dev/null
grep -F 'verdict=fail' "$low_tip/lsm/tip-vs-manifest.properties" >/dev/null
OUT_DIR="$low_tip" "$ROOT/scripts/bean-index-preview-smoke.sh" stop-started-runtimes >/dev/null

read -r restart_kupo restart_ogmios restart_ogmios_ws restart_utxorpc restart_rich _ _ _ _ _ <<<"$(pick_ports)"
restart_evidence="$TMP/restart-lsm"
OUT_DIR="$restart_evidence" \
LSM_DIR="$lsm" \
IMMUTABLEDB="$immutable" \
BEAN_INDEX_BIN="$fake_bin" \
FAKE_NODE_BIN="$NODE_BIN" \
FAKE_BEAN_INDEX_SERVE=1 \
WAIT_TIMEOUT=15 \
WAIT_INTERVAL=1 \
LSM_KUPO_PORT="$restart_kupo" \
LSM_OGMIOS_PORT="$restart_ogmios" \
LSM_OGMIOS_WS_PORT="$restart_ogmios_ws" \
LSM_UTXORPC_PORT="$restart_utxorpc" \
LSM_RICH_PORT="$restart_rich" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" restart-lsm >/dev/null
grep -F 'manifest_same_after_restart=pass' "$restart_evidence/restart-evidence.properties" >/dev/null
grep -F 'projection_bundle_same_after_restart=pass' "$restart_evidence/restart-evidence.properties" >/dev/null
grep -F 'rebuild_requested=false' "$restart_evidence/restart-evidence.properties" >/dev/null
grep -F 'lsm-after-kupo-health	GET	200' "$restart_evidence/lsm-after/statuses.tsv" >/dev/null
grep -F 'lsm-after-kupo-matches	GET	200' "$restart_evidence/lsm-after/statuses.tsv" >/dev/null
grep -F 'lsm-after-rich-cnt-tokens	GET	200' "$restart_evidence/lsm-after/statuses.tsv" >/dev/null
grep -F 'lsm-after-rich-dex-pools	GET	200' "$restart_evidence/lsm-after/statuses.tsv" >/dev/null
grep -F 'lsm-after-ogmios-tip	POST	200' "$restart_evidence/lsm-after/statuses.tsv" >/dev/null
grep -F 'lsm-after-utxorpc-readtip	POST	200' "$restart_evidence/lsm-after/statuses.tsv" >/dev/null
grep -F -- "--backend=lsm" "$restart_evidence/runtime/lsm-before.command" >/dev/null
grep -F -- "--backend=lsm" "$restart_evidence/runtime/lsm-after.command" >/dev/null

OUT_DIR="$TMP/generation-pass" LSM_DIR="$lsm" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" inspect-generation >/dev/null
grep -F 'verdict=pass' "$TMP/generation-pass/generation/projection-consistency.properties" >/dev/null
grep -F 'verdict=pass' "$TMP/generation-pass/generation/projection-manifest-consistency.properties" >/dev/null

sed "s/projection.0.sha256=$projection_hash/projection.0.sha256=0000/" \
  "$lsm/bean-index-lsm.properties" >"$lsm/projections/bean-index-projections.properties"
OUT_DIR="$TMP/projection-manifest-fail" LSM_DIR="$lsm" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" inspect-generation >/dev/null
grep -F 'verdict=pass' "$TMP/projection-manifest-fail/generation/projection-consistency.properties" >/dev/null
grep -F 'verdict=fail' "$TMP/projection-manifest-fail/generation/projection-manifest-consistency.properties" >/dev/null
cp "$lsm/bean-index-lsm.properties" "$lsm/projections/bean-index-projections.properties"

printf 'outside-projection\n' >"$TMP/outside.cbor"
outside_hash="$(hash_file "$TMP/outside.cbor")"
sed \
  -e "s#projection.0.sha256=$projection_hash#projection.0.sha256=$outside_hash#" \
  -e 's#projection.0.path=handle.cbor#projection.0.path=../outside.cbor#' \
  "$lsm/bean-index-lsm.properties" >"$lsm/bean-index-lsm.properties.tmp"
mv "$lsm/bean-index-lsm.properties.tmp" "$lsm/bean-index-lsm.properties"
cp "$lsm/bean-index-lsm.properties" "$lsm/projections/bean-index-projections.properties"
OUT_DIR="$TMP/projection-unsafe-path-fail" LSM_DIR="$lsm" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" inspect-generation >/dev/null
grep -F 'verdict=fail' "$TMP/projection-unsafe-path-fail/generation/projection-consistency.properties" >/dev/null
grep -F 'unsafe projection path ../outside.cbor' \
  "$TMP/projection-unsafe-path-fail/generation/projection-consistency.tsv" >/dev/null
sed \
  -e "s#projection.0.sha256=$outside_hash#projection.0.sha256=$projection_hash#" \
  -e 's#projection.0.path=../outside.cbor#projection.0.path=handle.cbor#' \
  "$lsm/bean-index-lsm.properties" >"$lsm/bean-index-lsm.properties.tmp"
mv "$lsm/bean-index-lsm.properties.tmp" "$lsm/bean-index-lsm.properties"
cp "$lsm/bean-index-lsm.properties" "$lsm/projections/bean-index-projections.properties"

printf 'corrupt\n' >"$lsm/projections/handle.cbor"
OUT_DIR="$TMP/generation-fail" LSM_DIR="$lsm" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" inspect-generation >/dev/null
grep -F 'verdict=fail' "$TMP/generation-fail/generation/projection-consistency.properties" >/dev/null

evidence="$TMP/evidence-pass"
mkdir -p "$evidence"/{preflight,generation,lsm,snapshot,snapshot-after,snapshot-intact,runtime,comparison,lsm-after,public,public-before,public-after,public-comparison,public-lsm-comparison,post-cutover,rollback}
cat >"$evidence/preflight.properties" <<'EOF'
verdict=pass
failures=0
warnings=1
rows=1
EOF
cat >"$evidence/preflight/preflight.tsv" <<'EOF'
PASS	Required command: curl	/usr/bin/curl	available
EOF
cat >"$evidence/generation/manifest-evidence.properties" <<'EOF'
manifest.sha256=abc
schemaVersion=1
network=preview
tipSlot=100
tipHash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
EOF
cat >"$evidence/generation/projection-file-sha256.tsv" <<'EOF'
abc	10	ok	projections/handle.cbor
EOF
cat >"$evidence/generation/projection-manifest-evidence.properties" <<'EOF'
projection_manifest.sha256=abc
EOF
cat >"$evidence/generation/projection-consistency.properties" <<'EOF'
verdict=pass
projection.count=1
EOF
cat >"$evidence/generation/projection-manifest-consistency.properties" <<'EOF'
verdict=pass
projection.count=1
EOF
cat >"$evidence/lsm/statuses.tsv" <<'EOF'
lsm-kupo-health	GET	200	http://127.0.0.1:1542/health
lsm-kupo-matches	GET	200	http://127.0.0.1:1542/matches
lsm-rich-cnt-tokens	GET	200	http://127.0.0.1:1543/cnt/tokens?limit=0
lsm-rich-dex-pools	GET	200	http://127.0.0.1:1543/dex/pools
lsm-utxorpc-readtip	POST	200	http://127.0.0.1:50151/utxorpc.v1alpha.sync.SyncService/ReadTip
lsm-ogmios-tip	POST	200	http://127.0.0.1:1537/
EOF
for label in \
  lsm-kupo-health \
  lsm-kupo-matches \
  lsm-rich-cnt-tokens \
  lsm-rich-dex-pools \
  lsm-utxorpc-readtip \
  lsm-ogmios-tip; do
  write_json_capture "$evidence/lsm" "$label" '{"ok":true}'
done
cat >"$evidence/snapshot/statuses.tsv" <<'EOF'
snapshot-kupo-health	GET	200	http://127.0.0.1:1642/health
EOF
cat >"$evidence/snapshot-after/statuses.tsv" <<'EOF'
snapshot-after-kupo-health	GET	200	http://127.0.0.1:1642/health
EOF
cat >"$evidence/snapshot-intact/snapshot-intact.properties" <<'EOF'
status.verdict=pass
shape.verdict=pass
count.verdict=pass
EOF
cat >"$evidence/lsm/tip-vs-manifest.properties" <<'EOF'
verdict=pass
EOF
cat >"$evidence/lsm/dex-route-evidence.txt" <<'EOF'
verdict=pass
EOF
printf 'bean-index --backend=lsm --lsm-dir=/srv/bean-index/lsm/preview/current --immutabledb=/srv/bean-index/fg/preview-fg.db --network=preview\n' >"$evidence/runtime/lsm.command"
printf 'BEAN_JAVA_OPTS=-Xmx8g\n' >"$evidence/runtime/lsm.environment.properties"
printf 'bean-index --backend=snapshot --snapshot=/srv/bean-index/snapshots/preview/current --network=preview\n' >"$evidence/runtime/snapshot.command"
printf 'BEAN_JAVA_OPTS=-Xmx8g\n' >"$evidence/runtime/snapshot.environment.properties"
cat >"$evidence/comparison/status-comparison.tsv" <<'EOF'
lsm-kupo-health	200	snapshot-kupo-health	200
lsm-kupo-matches	200	snapshot-kupo-matches	200
lsm-rich-cnt-tokens	200	snapshot-rich-cnt-tokens	200
lsm-rich-dex-pools	200	snapshot-rich-dex-pools	200
lsm-ogmios-tip	200	snapshot-ogmios-tip	200
lsm-utxorpc-readtip	200	snapshot-utxorpc-readtip	200
EOF
cat >"$evidence/comparison/shape-comparison.tsv" <<'EOF'
lsm-kupo-health	shape-match
EOF
cat >"$evidence/comparison/count-comparison.tsv" <<'EOF'
lsm-kupo-matches	1	snapshot-kupo-matches	1
EOF
cat >"$evidence/comparison/comparison-verdict.properties" <<'EOF'
status.verdict=pass
shape.verdict=pass
count.verdict=pass
count.compared=1
EOF
cat >"$evidence/restart-evidence.properties" <<'EOF'
rebuild_requested=false
manifest_same_after_restart=pass
projection_bundle_same_after_restart=pass
EOF
cat >"$evidence/lsm-after/statuses.tsv" <<'EOF'
lsm-after-kupo-health	GET	200	http://127.0.0.1:1542/health
lsm-after-kupo-matches	GET	200	http://127.0.0.1:1542/matches
lsm-after-rich-cnt-tokens	GET	200	http://127.0.0.1:1543/cnt/tokens?limit=0
lsm-after-rich-dex-pools	GET	200	http://127.0.0.1:1543/dex/pools
lsm-after-ogmios-tip	POST	200	http://127.0.0.1:1537/
lsm-after-utxorpc-readtip	POST	200	http://127.0.0.1:50151/utxorpc.v1alpha.sync.SyncService/ReadTip
EOF
for label in \
  lsm-after-kupo-health \
  lsm-after-kupo-matches \
  lsm-after-rich-cnt-tokens \
  lsm-after-rich-dex-pools \
  lsm-after-ogmios-tip \
  lsm-after-utxorpc-readtip; do
  write_json_capture "$evidence/lsm-after" "$label" '{"ok":true}'
done
cat >"$evidence/live-follow-evidence.properties" <<'EOF'
verdict=pass
EOF
cat >"$evidence/live-follow-after.json" <<'EOF'
{"result":{"slot":101,"id":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"}}
EOF
printf 'block\n' >"$evidence/lsm-utxorpc-fetchblock.body"
cat >"$evidence/lsm-utxorpc-fetchblock.properties" <<'EOF'
verdict=pass
mode=live
hash=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc
EOF
cat >"$evidence/rollback-evidence.properties" <<'EOF'
rollback_observed=pass
overlay_reverted=pass
projection_reverted=pass
rollback_source=synthetic
rollback_from_slot=102
rollback_to_slot=101
EOF
for rollback_file in \
  before-tip.json \
  after-tip.json \
  before-overlay.json \
  after-overlay.json \
  before-projection.json \
  after-projection.json \
  event.log; do
  printf '{"sample":"%s"}\n' "$rollback_file" >"$evidence/rollback/$rollback_file"
done
cat >"$evidence/public/statuses.tsv" <<'EOF'
public-kupo-health	GET	200	https://preview.idx.kalxas.com/health
public-kupo-matches	GET	200	https://preview.idx.kalxas.com/matches
public-rich-cnt-tokens	GET	200	https://preview.idx.kalxas.com/rich/cnt/tokens?limit=0
public-rich-dex-pools	GET	200	https://preview.idx.kalxas.com/rich/dex/pools
public-ogmios-tip	POST	200	https://preview.idx.kalxas.com/ogmios
public-utxorpc-readtip	POST	200	https://preview.idx.kalxas.com/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip
EOF
for label in \
  public-kupo-health \
  public-kupo-matches \
  public-rich-cnt-tokens \
  public-rich-dex-pools \
  public-ogmios-tip \
  public-utxorpc-readtip; do
  write_json_capture "$evidence/public" "$label" '{"ok":true}'
done
cat >"$evidence/public-before/statuses.tsv" <<'EOF'
public-before-kupo-health	GET	200	https://preview.idx.kalxas.com/health
public-before-kupo-matches	GET	200	https://preview.idx.kalxas.com/matches
public-before-rich-cnt-tokens	GET	200	https://preview.idx.kalxas.com/rich/cnt/tokens?limit=0
public-before-rich-dex-pools	GET	200	https://preview.idx.kalxas.com/rich/dex/pools
public-before-ogmios-tip	POST	200	https://preview.idx.kalxas.com/ogmios
public-before-utxorpc-readtip	POST	200	https://preview.idx.kalxas.com/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip
EOF
for label in \
  public-before-kupo-health \
  public-before-kupo-matches \
  public-before-rich-cnt-tokens \
  public-before-rich-dex-pools \
  public-before-ogmios-tip \
  public-before-utxorpc-readtip; do
  write_json_capture "$evidence/public-before" "$label" '{"ok":true}'
done
cat >"$evidence/public-after/statuses.tsv" <<'EOF'
public-after-kupo-health	GET	200	https://preview.idx.kalxas.com/health
public-after-kupo-matches	GET	200	https://preview.idx.kalxas.com/matches
public-after-rich-cnt-tokens	GET	200	https://preview.idx.kalxas.com/rich/cnt/tokens?limit=0
public-after-rich-dex-pools	GET	200	https://preview.idx.kalxas.com/rich/dex/pools
public-after-ogmios-tip	POST	200	https://preview.idx.kalxas.com/ogmios
public-after-utxorpc-readtip	POST	200	https://preview.idx.kalxas.com/utxorpc/utxorpc.v1alpha.sync.SyncService/ReadTip
EOF
for label in \
  public-after-kupo-health \
  public-after-kupo-matches \
  public-after-rich-cnt-tokens \
  public-after-rich-dex-pools \
  public-after-ogmios-tip \
  public-after-utxorpc-readtip; do
  write_json_capture "$evidence/public-after" "$label" '{"ok":true}'
done
cat >"$evidence/public-comparison/public-verdict.properties" <<'EOF'
status.verdict=pass
shape.verdict=pass
count.verdict=pass
url.verdict=pass
EOF
cat >"$evidence/public-lsm-comparison/public-lsm-verdict.properties" <<'EOF'
status.verdict=pass
shape.verdict=pass
tip.verdict=pass
public.ogmios.tip.slot=101
lsm.ogmios.tip.slot=101
EOF
cat >"$evidence/public-cutover.properties" <<'EOF'
verdict=pass
cutover_evidence=rev-preview-lsm
revision=rev-preview-lsm
EOF

mv "$evidence/lsm-utxorpc-fetchblock.body" "$evidence/lsm-utxorpc-fetchblock.body.tmp"
if OUT_DIR="$evidence" "$ROOT/scripts/bean-index-preview-smoke.sh" finalize-post-cutover >/dev/null 2>&1; then
  echo "finalize-post-cutover must fail without FetchBlock body evidence" >&2
  exit 1
fi
mv "$evidence/lsm-utxorpc-fetchblock.body.tmp" "$evidence/lsm-utxorpc-fetchblock.body"
OUT_DIR="$evidence" "$ROOT/scripts/bean-index-preview-smoke.sh" finalize-post-cutover >/dev/null
grep -F 'verdict=pass' "$evidence/post-cutover/evidence.properties" >/dev/null
cmp "$evidence/restart-evidence.properties" "$evidence/post-cutover/restart-evidence.properties" >/dev/null
cmp "$evidence/live-follow-evidence.properties" "$evidence/post-cutover/live-follow-evidence.properties" >/dev/null
cmp "$evidence/lsm-utxorpc-fetchblock.properties" "$evidence/post-cutover/lsm-utxorpc-fetchblock.properties" >/dev/null
cmp "$evidence/rollback-evidence.properties" "$evidence/post-cutover/rollback-evidence.properties" >/dev/null
[ -s "$evidence/post-cutover/rollback/after-projection.json" ] || {
  echo "finalize-post-cutover did not copy rollback artifacts" >&2
  exit 1
}
cat >"$evidence/port-overlap.properties" <<'EOF'
verdict=pass
EOF
cat >"$evidence/side-by-side.properties" <<'EOF'
verdict=pass
lsm_pid=123
snapshot_pid=456
lsm_pid_alive_after_probe=pass
snapshot_pid_alive_after_probe=pass
keep_started=true
EOF
cat >"$evidence/runtime/stop-evidence.properties" <<'EOF'
verdict=pass
stopped_pid_files=2
EOF
printf '# report\n' >"$evidence/README.md"

if ! OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null; then
  cat "$evidence/todo-evidence.md" >&2
  exit 1
fi

REPORT_FILE="$TMP/final-report.md" \
OUT_DIR="$evidence" \
ALLOW_OUTSIDE_LODE_REPORT=1 \
  "$ROOT/scripts/bean-index-preview-smoke.sh" write-lode-report >/dev/null
head -1 "$TMP/final-report.md" | grep -F -- '---' >/dev/null
grep -F 'The evidence validator passed' "$TMP/final-report.md" >/dev/null
grep -F 'todo-finalization.md' "$TMP/final-report.md" >/dev/null

bad_todo="$TMP/bad-todos.md"
cp "$ROOT/lode/plan/configurable-backend-bean-index-todos.md" "$bad_todo"
sed -i.bak '/Start the LSM runtime through/s/- \[x\]/- [ ]/' "$bad_todo"
sed -i.bak 's/count.compared=1/count.compared=0/' "$evidence/comparison/comparison-verdict.properties"
if TODO_FILE="$bad_todo" OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 \
    "$ROOT/scripts/bean-index-preview-smoke.sh" complete-validated-todos >/dev/null 2>&1; then
  echo "complete-validated-todos must fail when evidence validation fails" >&2
  exit 1
fi
grep -F -- "- [ ] Start the LSM runtime through \`scripts/bean-index-preview-smoke.sh start-side-by-side\`." \
  "$bad_todo" >/dev/null
mv "$evidence/comparison/comparison-verdict.properties.bak" "$evidence/comparison/comparison-verdict.properties"

missing_report_todo="$TMP/missing-report-todos.md"
cp "$ROOT/lode/plan/configurable-backend-bean-index-todos.md" "$missing_report_todo"
sed -i.bak '/Record preview smoke results in/s/- \[x\]/- [ ]/' "$missing_report_todo"
if TODO_FILE="$missing_report_todo" \
    REPORT_FILE="$TMP/missing-final-report.md" \
    OUT_DIR="$evidence" \
    ALLOW_OUTSIDE_LODE_REPORT=1 \
    "$ROOT/scripts/bean-index-preview-smoke.sh" complete-validated-todos >/dev/null 2>&1; then
  echo "complete-validated-todos must fail before the final lode report exists" >&2
  exit 1
fi
grep -F -- "- [ ] Record preview smoke results in \`lode/reports/\`." "$missing_report_todo" >/dev/null

todo_fixture="$TMP/todos.md"
cp "$ROOT/lode/plan/configurable-backend-bean-index-todos.md" "$todo_fixture"
TODO_FILE="$todo_fixture" \
REPORT_FILE="$TMP/final-report.md" \
OUT_DIR="$evidence" \
ALLOW_OUTSIDE_LODE_REPORT=1 \
  "$ROOT/scripts/bean-index-preview-smoke.sh" complete-validated-todos >/dev/null
grep -F -- '- [x] Build a complete preview LSM generation.' "$todo_fixture" >/dev/null
grep -F -- '- [x] Verify public cutover does not change public ports or domains.' "$todo_fixture" >/dev/null
grep -F -- "- [x] Choose one preview smoke \`OUT_DIR\` under \`lode/reports/preview-lsm-smoke/<timestamp>\`." "$todo_fixture" >/dev/null
grep -F -- "- [x] Start the LSM runtime through \`scripts/bean-index-preview-smoke.sh start-side-by-side\`." "$todo_fixture" >/dev/null
grep -F -- "- [x] Stop harness-started alternate-port runtimes with \`scripts/bean-index-preview-smoke.sh stop-started-runtimes\`." "$todo_fixture" >/dev/null
grep -F -- "- [x] Record preview smoke results in \`lode/reports/\`." "$todo_fixture" >/dev/null
if grep -F -- '- [ ] Build a complete preview LSM generation.' "$todo_fixture" >/dev/null; then
  echo "complete-validated-todos left validated generation todo unchecked" >&2
  exit 1
fi

fetch_evidence="$TMP/fetch-tip"
mkdir -p "$fetch_evidence"
cat >"$fetch_evidence/live-follow-after.json" <<'EOF'
{"result":{"slot":101,"id":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}
EOF
OUT_DIR="$fetch_evidence" FETCH_BLOCK_DRY_RUN=1 \
  "$ROOT/scripts/bean-index-preview-smoke.sh" fetch-tip-block >/dev/null
grep -F 'verdict=pass' "$fetch_evidence/lsm-utxorpc-fetchblock.properties" >/dev/null
grep -F '0a221220bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb' \
  "$fetch_evidence/lsm-utxorpc-fetchblock.request.hex" >/dev/null

sed -i.bak 's/mode=live/mode=dry-run/' "$evidence/lsm-utxorpc-fetchblock.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when FetchBlock evidence is dry-run" >&2
  exit 1
fi
mv "$evidence/lsm-utxorpc-fetchblock.properties.bak" "$evidence/lsm-utxorpc-fetchblock.properties"

sed -i.bak 's/count.compared=1/count.compared=0/' "$evidence/comparison/comparison-verdict.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when no numeric counts were compared" >&2
  exit 1
fi
mv "$evidence/comparison/comparison-verdict.properties.bak" "$evidence/comparison/comparison-verdict.properties"

sed -i.bak 's/schemaVersion=1/schemaVersion=/' "$evidence/generation/manifest-evidence.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when manifest schemaVersion is missing" >&2
  exit 1
fi
mv "$evidence/generation/manifest-evidence.properties.bak" "$evidence/generation/manifest-evidence.properties"

sed -i.bak 's/verdict=pass/verdict=fail/' "$evidence/preflight.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when preflight verdict fails" >&2
  exit 1
fi
mv "$evidence/preflight.properties.bak" "$evidence/preflight.properties"

sed -i.bak 's|--immutabledb=/srv/bean-index/fg/preview-fg.db ||' "$evidence/runtime/lsm.command"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when LSM runtime command misses immutabledb" >&2
  exit 1
fi
mv "$evidence/runtime/lsm.command.bak" "$evidence/runtime/lsm.command"

sed -i.bak 's/keep_started=true/keep_started=false/' "$evidence/side-by-side.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when side-by-side keep_started is not true" >&2
  exit 1
fi
mv "$evidence/side-by-side.properties.bak" "$evidence/side-by-side.properties"

sed -i.bak 's/lsm_pid_alive_after_probe=pass/lsm_pid_alive_after_probe=fail/' "$evidence/side-by-side.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when the captured LSM runtime is not alive after probes" >&2
  exit 1
fi
mv "$evidence/side-by-side.properties.bak" "$evidence/side-by-side.properties"

sed -i.bak $'s/public-utxorpc-readtip\tPOST\t200/public-utxorpc-readtip\tPOST\t500/' "$evidence/public/statuses.tsv"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when public UtxoRPC smoke fails" >&2
  exit 1
fi
mv "$evidence/public/statuses.tsv.bak" "$evidence/public/statuses.tsv"

missing_body="$evidence/lsm/$(safe_label lsm-kupo-health).body"
mv "$missing_body" "$missing_body.tmp"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when a required route body is missing" >&2
  exit 1
fi
mv "$missing_body.tmp" "$missing_body"

non_json_body="$evidence/public/$(safe_label public-rich-dex-pools).body"
non_json_shape="$evidence/public/$(safe_label public-rich-dex-pools).shape.json"
cp "$non_json_body" "$non_json_body.bak"
cp "$non_json_shape" "$non_json_shape.bak"
printf 'not-json\n' >"$non_json_body"
printf 'non-json-or-jq-unavailable\n' >"$non_json_shape"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when a required route body is not JSON" >&2
  exit 1
fi
mv "$non_json_body.bak" "$non_json_body"
mv "$non_json_shape.bak" "$non_json_shape"

sed -i.bak 's/count.verdict=pass/count.verdict=fail/' "$evidence/snapshot-intact/snapshot-intact.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when snapshot intact count verdict fails" >&2
  exit 1
fi
mv "$evidence/snapshot-intact/snapshot-intact.properties.bak" "$evidence/snapshot-intact/snapshot-intact.properties"

sed -i.bak 's/tip.verdict=pass/tip.verdict=fail/' "$evidence/public-lsm-comparison/public-lsm-verdict.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when public post-cutover evidence does not match direct LSM" >&2
  exit 1
fi
mv "$evidence/public-lsm-comparison/public-lsm-verdict.properties.bak" "$evidence/public-lsm-comparison/public-lsm-verdict.properties"

mv "$evidence/public-cutover.properties" "$evidence/public-cutover.properties.tmp"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail without public cutover command or revision evidence" >&2
  exit 1
fi
mv "$evidence/public-cutover.properties.tmp" "$evidence/public-cutover.properties"

mv "$evidence/rollback/after-overlay.json" "$evidence/rollback/after-overlay.json.tmp"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail without rollback overlay artifact" >&2
  exit 1
fi
mv "$evidence/rollback/after-overlay.json.tmp" "$evidence/rollback/after-overlay.json"

sed -i.bak 's/rollback_source=synthetic/rollback_source=garbage/' "$evidence/rollback-evidence.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when rollback source is not recognized" >&2
  exit 1
fi
mv "$evidence/rollback-evidence.properties.bak" "$evidence/rollback-evidence.properties"

sed -i.bak 's/rollback_to_slot=101/rollback_to_slot=103/' "$evidence/rollback-evidence.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when rollback target slot is not below source slot" >&2
  exit 1
fi
mv "$evidence/rollback-evidence.properties.bak" "$evidence/rollback-evidence.properties"

sed -i.bak 's/hash=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc/hash=dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd/' "$evidence/post-cutover/lsm-utxorpc-fetchblock.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when post-cutover FetchBlock hash does not match tip" >&2
  exit 1
fi
mv "$evidence/post-cutover/lsm-utxorpc-fetchblock.properties.bak" "$evidence/post-cutover/lsm-utxorpc-fetchblock.properties"

mv "$evidence/post-cutover/evidence.properties" "$evidence/post-cutover/evidence.properties.tmp"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail without distinct post-cutover evidence" >&2
  exit 1
fi
mv "$evidence/post-cutover/evidence.properties.tmp" "$evidence/post-cutover/evidence.properties"

sed -i.bak 's/url.verdict=pass/url.verdict=fail/' "$evidence/public-comparison/public-verdict.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when public URL verdict fails" >&2
  exit 1
fi
mv "$evidence/public-comparison/public-verdict.properties.bak" "$evidence/public-comparison/public-verdict.properties"

sed -i.bak 's/shape.verdict=pass/shape.verdict=fail/' "$evidence/snapshot-intact/snapshot-intact.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when snapshot intact verdict fails" >&2
  exit 1
fi
mv "$evidence/snapshot-intact/snapshot-intact.properties.bak" "$evidence/snapshot-intact/snapshot-intact.properties"

sed -i.bak 's/shape.verdict=pass/shape.verdict=fail/' "$evidence/comparison/comparison-verdict.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when shape verdict fails" >&2
  exit 1
fi

echo "bean-index-preview-smoke evidence validation ok"
