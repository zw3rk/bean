#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
RUN_ID="test-$(date -u +%Y%m%dT%H%M%SZ)-$$"
OUT_BASE="$ROOT/lode/reports/bean-index-backend-profile-test/$RUN_ID"
trap 'rm -rf "$TMP" "$OUT_BASE"' EXIT

hash_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

NODE_BIN="${NODE_BIN:-}"
if [ -z "$NODE_BIN" ]; then
  if command -v node >/dev/null 2>&1; then
    NODE_BIN="$(command -v node)"
  else
    echo "node is required for bean-index backend profile fake runtime test" >&2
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
  for (const server of servers) server.close();
})().catch((error) => {
  console.error(error);
  process.exit(1);
});
JS
}

read -r LSM_KUPO LSM_OGMIOS LSM_WS LSM_UTXORPC LSM_RICH \
  ROCKS_KUPO ROCKS_OGMIOS ROCKS_WS ROCKS_UTXORPC ROCKS_RICH < <(pick_ports)

lsm="$TMP/lsm"
immutable="$TMP/immutable"
mkdir -p "$lsm/projections" "$immutable"
printf 'projection-state\n' >"$lsm/projections/handle.cbor"
projection_hash="$(hash_file "$lsm/projections/handle.cbor")"
cat >"$lsm/bean-index-lsm.properties" <<EOF
schemaVersion=1
network=preview
tipSlot=42
tipHash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
projection.count=1
projection.0.name=handle
projection.0.version=1
projection.0.tipSlot=42
projection.0.tipHash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
projection.0.sha256=$projection_hash
projection.0.path=handle.cbor
EOF
cp "$lsm/bean-index-lsm.properties" "$lsm/projections/bean-index-projections.properties"
printf 'immutable-segment\n' >"$immutable/00000.chunk"

fake_bin="$TMP/fake-bean-index"
capture="$TMP/capture"
mkdir -p "$capture"
cat >"$fake_bin" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

mkdir -p "${FAKE_CAPTURE_DIR:-/tmp}"
{
  printf 'args='
  printf '%q ' "$@"
  printf '\n'
  printf 'BEAN_JAVA_OPTS=%s\n' "${BEAN_JAVA_OPTS:-}"
  printf 'JAVA_OPTS=%s\n' "${JAVA_OPTS:-}"
} >>"${FAKE_CAPTURE_DIR:-/tmp}/invocations.log"

backend=""
experimental=0
build=0
for arg in "$@"; do
  case "$arg" in
    --backend=*) backend="${arg#--backend=}" ;;
    --experimental-rocksdb) experimental=1 ;;
    --build) build=1 ;;
  esac
done

if [ "$backend" = "rocksdb" ] && [ "$experimental" -ne 1 ]; then
  echo "--backend=rocksdb requires --experimental-rocksdb until production soak is complete" >&2
  exit 37
fi

if [ "$build" -eq 1 ]; then
  echo "[bean-index] LSM build complete; tip=Optional[IndexPoint[slot=42, hash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa]]"
  exit 0
fi

exec "${FAKE_NODE_BIN:-node}" - "$@" <<'JS'
const http = require("http");
const net = require("net");

const values = {};
const flags = new Set();
for (const arg of process.argv.slice(2)) {
  if (arg.startsWith("--") && arg.includes("=")) {
    const index = arg.indexOf("=");
    values[arg.slice(2, index)] = arg.slice(index + 1);
  } else if (arg.startsWith("--")) {
    flags.add(arg.slice(2));
  }
}

const backend = values.backend || "unknown";
const host = values["bind-host"] || "127.0.0.1";
const tipHashHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const tipHash = Buffer.from(tipHashHex, "hex").toString("base64");
const tipSlot = 42;
const servers = [];

function send(res, status, body, contentType = "application/json") {
  const encoded = Buffer.isBuffer(body)
    ? body
    : Buffer.from(contentType === "application/json" ? JSON.stringify(body) : body);
  res.writeHead(status, {"Content-Type": contentType, "Content-Length": encoded.length});
  res.end(encoded);
}

function httpServer(kind) {
  return http.createServer((req, res) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => {
      if (kind === "kupo") {
        if (req.method === "GET" && req.url === "/health") {
          send(res, 200, {most_recent_checkpoint: tipSlot, connection_status: "connected"});
        } else if (req.method === "GET" && req.url === "/checkpoints") {
          send(res, 200, [{slot_no: tipSlot, header_hash: tipHashHex}]);
        } else if (req.method === "GET" && req.url === "/patterns") {
          send(res, 200, ["*"]);
        } else if (req.method === "GET" && req.url === "/metrics") {
          send(res, 200, "bean_index_matches_total 1\n", "text/plain");
        } else if (req.method === "GET" && req.url.startsWith("/matches")) {
          send(res, 200, [{transaction_id: "tx1", output_index: 0}]);
        } else {
          send(res, 404, {error: "missing"});
        }
      } else if (kind === "ogmios") {
        if (req.method === "GET" && req.url === "/health") {
          send(res, 200, {connectionStatus: "connected", lastKnownTip: {slot: tipSlot, id: tipHashHex}});
        } else if (req.method === "POST") {
          send(res, 200, {jsonrpc: "2.0", method: "queryNetwork/tip", result: {slot: tipSlot, id: tipHashHex}, id: "fake"});
        } else {
          send(res, 404, {error: "missing"});
        }
      } else if (kind === "utxorpc") {
        if (req.method === "POST" && req.url.endsWith("/ReadTip")) {
          send(res, 200, {tip: {slot: tipSlot, hash: tipHash}});
        } else if (req.method === "POST" && req.url.endsWith("/FetchBlock")) {
          send(res, 200, Buffer.from([0x0a, 0x03, 0x82, 0x07, 0x80]), "application/proto");
        } else {
          send(res, 404, {code: "not_found"});
        }
      } else if (kind === "rich") {
        if (req.method === "GET" && req.url.startsWith("/cnt/tokens")) {
          send(res, 200, []);
        } else {
          send(res, 404, {error: "missing"});
        }
      }
    });
  });
}

async function listen(server, port) {
  await new Promise((resolve, reject) => {
    server.on("error", reject);
    server.listen(Number(port), host, resolve);
  });
  servers.push(server);
}

(async () => {
  await listen(httpServer("kupo"), values["kupo-port"]);
  await listen(httpServer("ogmios"), values["ogmios-port"]);
  await listen(httpServer("utxorpc"), values["utxorpc-port"]);
  await listen(httpServer("rich"), values["rich-port"]);
  const ws = net.createServer((socket) => socket.end());
  await listen(ws, values["ogmios-ws-port"]);
  if (values.immutabledb) {
    console.log(`[bean-index] backfilled 7 blocks; tip=Optional[IndexPoint[slot=${tipSlot}, hash=${tipHashHex}]]`);
  }
  const projectionState = backend === "rocksdb" ? "empty/degraded" : "seeded";
  console.log(`[bean-index] backend=${backend}; settledTip=Optional[IndexPoint[slot=${tipSlot}, hash=${tipHashHex}]]; projections=${projectionState}`);
  console.log(`[bean-index] serving Kupo http://${host}:${values["kupo-port"]}`);
})().catch((error) => {
  console.error(error);
  process.exit(1);
});

process.on("SIGTERM", () => {
  for (const server of servers) server.close();
  setTimeout(() => process.exit(0), 20);
});
JS
EOF
chmod +x "$fake_bin"

common_env=(
  RUN_ID="$RUN_ID"
  BEAN_INDEX_BIN="$fake_bin"
  FAKE_NODE_BIN="$NODE_BIN"
  FAKE_CAPTURE_DIR="$capture"
  LSM_DIR="$lsm"
  IMMUTABLEDB="$immutable"
  ROCKSDB_DIR="$TMP/rocksdb"
  SKIP_BUILD=1
  LOAD_DURATION=1
  WARMUP_SECONDS=0
  LOAD_CONCURRENCY_LEVELS=1
  PROFILE_ORDER="lsm rocksdb"
  WAIT_TIMEOUT=20
  WAIT_INTERVAL=1
  RSS_INTERVAL=1
  LOAD_MAX_REQUESTS_PER_WORKER=2
  LSM_KUPO_PORT="$LSM_KUPO"
  LSM_OGMIOS_PORT="$LSM_OGMIOS"
  LSM_OGMIOS_WS_PORT="$LSM_WS"
  LSM_UTXORPC_PORT="$LSM_UTXORPC"
  LSM_RICH_PORT="$LSM_RICH"
  ROCKSDB_KUPO_PORT="$ROCKS_KUPO"
  ROCKSDB_OGMIOS_PORT="$ROCKS_OGMIOS"
  ROCKSDB_OGMIOS_WS_PORT="$ROCKS_WS"
  ROCKSDB_UTXORPC_PORT="$ROCKS_UTXORPC"
  ROCKSDB_RICH_PORT="$ROCKS_RICH"
  PREFLIGHT_REQUIRE_FREE_PORTS=0
)

plan_out="$OUT_BASE/plan"
env "${common_env[@]}" OUT_DIR="$plan_out" REPORT_FILE="$plan_out/report.md" \
  RUN_OPEN_PREFLIGHT=0 "$ROOT/scripts/bean-index-backend-profile.sh" plan >/dev/null

grep -F -- "--backend=lsm" "$plan_out/runtime/planned-lsm.command" >/dev/null
grep -F -- "--backend=rocksdb" "$plan_out/runtime/planned-rocksdb.command" >/dev/null
grep -F -- "--experimental-rocksdb" "$plan_out/runtime/planned-rocksdb.command" >/dev/null
grep -F -- "--bind-host=127.0.0.1" "$plan_out/runtime/planned-lsm.command" >/dev/null
grep -F -- "-XX:NativeMemoryTracking=summary" "$plan_out/runtime/planned-lsm.command" >/dev/null
grep -F -- "-XX:StartFlightRecording=" "$plan_out/runtime/planned-rocksdb.command" >/dev/null

case "$plan_out" in
  "$ROOT/lode/reports"/*) ;;
  *) echo "plan OUT_DIR must be under lode/reports" >&2; exit 1 ;;
esac

if grep -R -- '/matches' "$plan_out/load" >/dev/null 2>&1; then
  echo "full /matches must not be loaded by default" >&2
  exit 1
fi

profile_out="$OUT_BASE/profile"
env "${common_env[@]}" OUT_DIR="$profile_out" REPORT_FILE="$profile_out/report.md" \
  SKIP_COLD=1 "$ROOT/scripts/bean-index-backend-profile.sh" profile >/dev/null

[ -s "$profile_out/report.md" ] || { echo "missing profile report" >&2; exit 1; }
[ -s "$profile_out/parity/parity-summary.tsv" ] || { echo "missing parity summary" >&2; exit 1; }
[ -s "$profile_out/load/load-summary.tsv" ] || { echo "missing load summary" >&2; exit 1; }

grep -F -- "--experimental-rocksdb" \
  "$profile_out/runtime/serve-02-rocksdb/serve-02-rocksdb.command" >/dev/null
grep -F -- "-XX:NativeMemoryTracking=summary" "$capture/invocations.log" >/dev/null
grep -F 'kupo-health' "$profile_out/load/load-summary.tsv" >/dev/null
grep -F 'utxorpc-fetchblock' "$profile_out/parity/serve-01-lsm/statuses.tsv" >/dev/null

awk -F'\t' 'NR == 1 && NF == 8 {ok=1} END {exit ok ? 0 : 1}' \
  "$profile_out/parity/parity-summary.tsv"
awk -F'\t' 'NR == 1 && NF == 12 {ok=1} END {exit ok ? 0 : 1}' \
  "$profile_out/load/load-summary.tsv"

if grep -R -- '/matches' "$profile_out/load" >/dev/null 2>&1; then
  echo "profile load routes must not include /matches by default" >&2
  exit 1
fi

echo "bean-index backend profile harness fake-runtime test ok"
