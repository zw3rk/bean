#!/usr/bin/env bash
# Produce deterministic local pending/filled DEX-order evidence without production node access.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/pending-order-local-evidence.sh [options]

Options:
  --out-dir=<dir>      Evidence directory (default: lode/reports/pending-order-local-<run-id>)
  --run-id=<id>        Evidence run id (default: UTC timestamp)
  --dry-run            Print the planned operation and exit
  -h, --help           Show this help

Environment:
  GRADLE_BIN           Gradle executable (default: gradle)

This is synthetic local evidence for the ingest pending-order path. It does not close the live
mainnet controlled-node mempool proof todo.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

require_line_pair() {
  local file="$1"
  local first="$2"
  local second="$3"
  local message="$4"
  awk -v first="$first" -v second="$second" \
    'index($0, first) && index($0, second) { found = 1; exit } END { exit found ? 0 : 1 }' \
    "$file" || fail "$message"
}

require_line_triple() {
  local file="$1"
  local first="$2"
  local second="$3"
  local third="$4"
  local message="$5"
  awk -v first="$first" -v second="$second" -v third="$third" \
    'index($0, first) && index($0, second) && index($0, third) { found = 1; exit }
     END { exit found ? 0 : 1 }' \
    "$file" || fail "$message"
}

require_summary_value() {
  local key="$1"
  local expected="$2"
  grep -Fx "$key=$expected" "$OUT_DIR/summary.properties" >/dev/null \
    || fail "summary.properties does not record $key=$expected"
}

summary_value() {
  local key="$1"
  awk -F= -v key="$key" '$1 == key { print substr($0, index($0, "=") + 1); found = 1; exit }
                         END { exit found ? 0 : 1 }' \
    "$OUT_DIR/summary.properties" || fail "summary.properties missing $key"
}

require_count() {
  local actual="$1"
  local expected="$2"
  local message="$3"
  [ "$actual" = "$expected" ] || fail "$message: expected $expected, got $actual"
}

require_tx_body_raw_object_keys() {
  local tx_file="$1"
  awk -F '"' '
    {
      network = ""
      tx = ""
      raw = ""
      for (i = 1; i <= NF; i++) {
        if ($i == "network") {
          network = $(i + 2)
        }
        if ($i == "tx_id") {
          tx = $(i + 2)
        }
        if ($i == "raw_object_key") {
          raw = $(i + 2)
        }
      }
      expected = "raw/" network "/tx/" tx
      if (network == "" || tx == "" || raw == "" || raw != expected) {
        bad = 1
      }
    }
    END { exit bad ? 1 : 0 }
  ' "$tx_file" || fail "tx-body-seen.jsonl raw_object_key fields do not match network/tx_id"
}

require_announced_body_fetches() {
  local tx_file="$1"
  local fetch_file="$2"
  local expected_paths
  expected_paths="$(
    awk -F '"' '
      {
        network = ""
        tx = ""
        raw = ""
        for (i = 1; i <= NF; i++) {
          if ($i == "network") {
            network = $(i + 2)
          }
          if ($i == "tx_id") {
            tx = $(i + 2)
          }
          if ($i == "raw_object_key") {
            raw = $(i + 2)
          }
        }
        if (network == "" || tx == "" || raw == "") {
          bad = 1
          next
        }
        suffix = raw
        sub(/^raw\//, "", suffix)
        print "/v1/bodies/" suffix
      }
      END { exit bad ? 1 : 0 }
    ' "$tx_file"
  )" || fail "tx-body-seen.jsonl lacks parseable network/tx_id/raw_object_key fields"

  while IFS= read -r expected_path; do
    [ -n "$expected_path" ] || continue
    awk -F '\t' -v expected="$expected_path" \
      'NR > 1 && $1 == "GET" && $2 == expected && $3 == "200" { found = 1; exit }
       END { exit found ? 0 : 1 }' \
    "$fetch_file" || fail "coordinator-fetches.tsv lacks successful fetch for announced tx body: $expected_path"
  done <<<"$expected_paths"
}

require_announced_body_artifacts() {
  local tx_file="$1"
  local fetch_file="$2"
  local body_dir="$3"
  node - "$tx_file" "$fetch_file" "$body_dir" <<'NODE'
const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

const [txPath, fetchPath, bodyDir] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function parseJson(line, label) {
  try {
    const parsed = JSON.parse(line);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      fail(`${label} is not a JSON object`);
    }
    return parsed;
  } catch (error) {
    fail(`${label} is not valid JSON: ${error.message}`);
  }
}

function requireString(row, field, label) {
  if (typeof row[field] !== "string" || row[field].length === 0) {
    fail(`${label} missing string ${field}`);
  }
  return row[field];
}

function requireUtcTimestamp(value, label) {
  if (
    typeof value !== "string" ||
    !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value) ||
    Number.isNaN(Date.parse(value))
  ) {
    fail(`${label} has invalid UTC timestamp`);
  }
}

function parseJsonLines(file, label) {
  return fs
    .readFileSync(file, "utf8")
    .split(/\r?\n/)
    .map((line, index) => ({ line, lineNo: index + 1 }))
    .filter(({ line }) => line.trim().length > 0)
    .map(({ line, lineNo }) => parseJson(line, `${label} line ${lineNo}`));
}

function parseFetches(file) {
  const lines = fs.readFileSync(file, "utf8").split(/\r?\n/).filter((line) => line.length > 0);
  if (lines.length < 2) {
    fail("coordinator-fetches.tsv has no fetch rows");
  }
  const header = lines[0].split("\t");
  const required = ["method", "path", "status", "body_bytes", "body_sha256", "fetched_at"];
  for (const column of required) {
    if (!header.includes(column)) {
      fail(`coordinator-fetches.tsv missing ${column} column`);
    }
  }
  return lines.slice(1).map((line, index) => {
    const values = line.split("\t");
    const row = {};
    header.forEach((name, column) => {
      row[name] = values[column] ?? "";
    });
    row._label = `coordinator-fetches.tsv row ${index + 2}`;
    return row;
  });
}

function sha256Hex(data) {
  return crypto.createHash("sha256").update(data).digest("hex");
}

const txRows = parseJsonLines(txPath, "tx-body-seen.jsonl");
const fetches = parseFetches(fetchPath);
const txNetworks = new Set();

for (const [index, tx] of txRows.entries()) {
  const label = `tx-body-seen.jsonl row ${index + 1}`;
  const network = requireString(tx, "network", label);
  txNetworks.add(network);
}
if (txNetworks.size !== 1) {
  fail("tx-body-seen.jsonl must contain exactly one network");
}

for (const [index, tx] of txRows.entries()) {
  const label = `tx-body-seen.jsonl row ${index + 1}`;
  const network = requireString(tx, "network", label);
  const txId = requireString(tx, "tx_id", label);
  const rawObjectKey = requireString(tx, "raw_object_key", label);
  requireUtcTimestamp(tx.observed_at, `${label} observed_at`);
  const suffix = rawObjectKey.replace(/^raw\//, "");
  const expectedPath = `/v1/bodies/${suffix}`;
  const matches = fetches.filter(
    (row) => row.method === "GET" && row.path === expectedPath && row.status === "200"
  );
  if (matches.length !== 1) {
    fail(`coordinator-fetches.tsv must contain exactly one successful body fetch for ${expectedPath}`);
  }
  const fetch = matches[0];
  if (!/^[1-9][0-9]*$/.test(fetch.body_bytes)) {
    fail(`${fetch._label} has non-positive body_bytes for ${expectedPath}`);
  }
  if (!/^[0-9a-f]{64}$/.test(fetch.body_sha256)) {
    fail(`${fetch._label} has invalid body_sha256 for ${expectedPath}`);
  }
  requireUtcTimestamp(fetch.fetched_at, `${fetch._label} fetched_at`);
  const bodyPath = path.join(bodyDir, network, `${txId}.cbor`);
  if (!fs.existsSync(bodyPath)) {
    fail(`missing body artifact: ${bodyPath}`);
  }
  const body = fs.readFileSync(bodyPath);
  if (body.length === 0) {
    fail(`empty body artifact: ${bodyPath}`);
  }
  if (String(body.length) !== fetch.body_bytes) {
    fail(`${bodyPath} byte count ${body.length} does not match coordinator fetch ${fetch.body_bytes}`);
  }
  const digest = sha256Hex(body);
  if (digest !== fetch.body_sha256) {
    fail(`${bodyPath} sha256 ${digest} does not match coordinator fetch ${fetch.body_sha256}`);
  }
}
NODE
}

require_pending_filled_correlation() {
  local file="$1"
  local message="$2"
  awk -F '"' '
    function string_field(name,    i) {
      for (i = 1; i <= NF; i++) {
        if ($i == name) {
          return $(i + 2)
        }
      }
      return ""
    }
    function numeric_field(name,    i, value) {
      for (i = 1; i <= NF; i++) {
        if ($i == name) {
          value = $(i + 1)
          sub(/^[^0-9-]*/, "", value)
          sub(/[^0-9-].*$/, "", value)
          return value
        }
      }
      return ""
    }
    {
      status = string_field("status")
      if (status != "pending" && status != "filled") {
        next
      }
      dex = string_field("dex")
      network = string_field("network")
      tx = string_field("tx_id")
      output = numeric_field("output_index")
      if (network == "" || dex == "" || tx == "" || output == "") {
        bad = 1
        next
      }
      key = network ":" dex ":" tx "#" output
      if (status == "pending") {
        pending_count++
        pending_key = key
      } else {
        filled_count++
        filled_key = key
      }
    }
    END {
      if (bad || pending_count != 1 || filled_count != 1 || pending_key != filled_key) {
        exit 1
      }
    }
  ' "$file" || fail "$message"
}

require_summary_evidence_correlation() {
  local summary_file="$1"
  local tx_file="$2"
  local posts_file="$3"
  local body_dir="$4"
  node - "$summary_file" "$tx_file" "$posts_file" "$body_dir" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");

const [summaryPath, txPath, postsPath, bodyDir] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function parseSummary(path) {
  const summary = {};
  for (const [index, line] of fs.readFileSync(path, "utf8").split(/\r?\n/).entries()) {
    if (line.trim().length === 0) continue;
    const equals = line.indexOf("=");
    if (equals <= 0) {
      fail(`summary.properties line ${index + 1} is not key=value`);
    }
    summary[line.slice(0, equals)] = line.slice(equals + 1);
  }
  return summary;
}

function parseJson(value, label) {
  try {
    const parsed = JSON.parse(value);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      fail(`${label} is not a JSON object`);
    }
    return parsed;
  } catch (error) {
    fail(`${label} is not valid JSON: ${error.message}`);
  }
}

function jsonLines(path, label) {
  return fs
    .readFileSync(path, "utf8")
    .split(/\r?\n/)
    .map((line, index) => ({ line, lineNo: index + 1 }))
    .filter(({ line }) => line.trim().length > 0)
    .map(({ line, lineNo }) => parseJson(line, `${label} line ${lineNo}`));
}

function requireSummaryString(summary, key) {
  const value = summary[key];
  if (typeof value !== "string" || value.trim().length === 0) {
    fail(`summary.properties missing ${key}`);
  }
  return value.trim();
}

function requireTxId(value, label) {
  if (!/^[0-9a-f]{64}$/.test(value)) {
    fail(`${label} is not a 64-byte hex transaction id`);
  }
}

function cborUint(value, label) {
  if (!Number.isSafeInteger(value) || value < 0) {
    fail(`${label} is not a non-negative safe integer`);
  }
  if (value < 24) {
    return Buffer.from([value]);
  }
  if (value <= 0xff) {
    return Buffer.from([0x18, value]);
  }
  if (value <= 0xffff) {
    const out = Buffer.alloc(3);
    out[0] = 0x19;
    out.writeUInt16BE(value, 1);
    return out;
  }
  if (value <= 0xffffffff) {
    const out = Buffer.alloc(5);
    out[0] = 0x1a;
    out.writeUInt32BE(value, 1);
    return out;
  }
  const out = Buffer.alloc(9);
  out[0] = 0x1b;
  out.writeBigUInt64BE(BigInt(value), 1);
  return out;
}

const summary = parseSummary(summaryPath);
const network = requireSummaryString(summary, "network");
const pendingTxId = requireSummaryString(summary, "pending_tx_id");
const spendingTxId = requireSummaryString(summary, "spending_tx_id");
requireTxId(pendingTxId, "summary.properties pending_tx_id");
requireTxId(spendingTxId, "summary.properties spending_tx_id");
if (pendingTxId === spendingTxId) {
  fail("summary.properties pending_tx_id and spending_tx_id must differ");
}

const txRows = jsonLines(txPath, "tx-body-seen.jsonl");
const txIds = new Set();
const observedAtByTxId = new Map();
for (const [index, row] of txRows.entries()) {
  const label = `tx-body-seen.jsonl row ${index + 1}`;
  if (row.network !== network) {
    fail(`${label} network ${JSON.stringify(row.network)} does not match summary network ${JSON.stringify(network)}`);
  }
  if (typeof row.tx_id !== "string") {
    fail(`${label} missing tx_id`);
  }
  if (typeof row.observed_at !== "string" || row.observed_at.length === 0) {
    fail(`${label} missing observed_at`);
  }
  txIds.add(row.tx_id);
  observedAtByTxId.set(row.tx_id, row.observed_at);
}
if (txIds.size !== 2 || !txIds.has(pendingTxId) || !txIds.has(spendingTxId)) {
  fail("summary.properties pending/spending tx ids do not match tx-body-seen.jsonl");
}

const posts = jsonLines(postsPath, "pending-order-posts.jsonl");
let pendingPost = null;
let filledPost = null;
for (const [index, row] of posts.entries()) {
  const label = `pending-order-posts.jsonl row ${index + 1}`;
  if (row.network !== network) {
    fail(`${label} network ${JSON.stringify(row.network)} does not match summary network ${JSON.stringify(network)}`);
  }
  if (row.tx_id !== pendingTxId) {
    fail(`${label} tx_id ${JSON.stringify(row.tx_id)} does not match summary pending_tx_id`);
  }
  const expectedLastSeen = row.status === "filled" ? observedAtByTxId.get(spendingTxId) : observedAtByTxId.get(pendingTxId);
  if (row.last_seen !== expectedLastSeen) {
    fail(`${label} last_seen ${JSON.stringify(row.last_seen)} does not match ${row.status === "filled" ? "spending" : "pending"} tx-body observed_at ${JSON.stringify(expectedLastSeen)}`);
  }
  if (row.status === "pending") {
    pendingPost = row;
  }
  if (row.status === "filled") {
    filledPost = row;
  }
}
if (pendingPost === null || filledPost === null) {
  fail("pending-order-posts.jsonl must contain pending and filled rows");
}
if (pendingPost.output_index !== filledPost.output_index) {
  fail("pending and filled rows disagree on output_index");
}
const outputIndex = pendingPost.output_index;
const spendingBodyPath = path.join(bodyDir, network, `${spendingTxId}.cbor`);
if (!fs.existsSync(spendingBodyPath)) {
  fail(`missing spending body artifact for consumed-output proof: ${spendingBodyPath}`);
}
const spendingBody = fs.readFileSync(spendingBodyPath);
const consumedInputNeedle = Buffer.concat([
  Buffer.from([0x82, 0x58, 0x20]),
  Buffer.from(pendingTxId, "hex"),
  cborUint(outputIndex, "pending-order output_index"),
]);
if (spendingBody.indexOf(consumedInputNeedle) === -1) {
  fail(`${spendingBodyPath} does not consume pending order output ${pendingTxId}#${outputIndex}`);
}
NODE
}

require_minswap_v2_evidence() {
  local summary_file="$1"
  local tx_file="$2"
  local fetch_file="$3"
  local post_file="$4"
  local pool_pairs_file="$5"
  local body_dir="$6"
  node - "$summary_file" "$tx_file" "$fetch_file" "$post_file" "$pool_pairs_file" "$body_dir" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");

const [summaryPath, txPath, fetchPath, postPath, poolPairsPath, bodyDir] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function parseSummary(file) {
  const summary = {};
  for (const [index, line] of fs.readFileSync(file, "utf8").split(/\r?\n/).entries()) {
    if (line.trim().length === 0) continue;
    const equals = line.indexOf("=");
    if (equals <= 0) fail(`summary.properties line ${index + 1} is not key=value`);
    summary[line.slice(0, equals)] = line.slice(equals + 1);
  }
  return summary;
}

function parseJson(value, label) {
  try {
    const parsed = JSON.parse(value);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      fail(`${label} is not a JSON object`);
    }
    return parsed;
  } catch (error) {
    fail(`${label} is not valid JSON: ${error.message}`);
  }
}

function jsonLines(file, label) {
  return fs
    .readFileSync(file, "utf8")
    .split(/\r?\n/)
    .map((line, index) => ({ line, lineNo: index + 1 }))
    .filter(({ line }) => line.trim().length > 0)
    .map(({ line, lineNo }) => parseJson(line, `${label} line ${lineNo}`));
}

function requireTxId(value, label) {
  if (typeof value !== "string" || !/^[0-9a-f]{64}$/.test(value)) {
    fail(`${label} is not a 64-byte hex transaction id`);
  }
}

function requirePositiveAmount(value, label) {
  if (!(typeof value === "string" && /^[1-9][0-9]*$/.test(value))) {
    fail(`${label} is not a positive string amount`);
  }
}

function requireAsset(value, label) {
  if (!(typeof value === "string" && (value === "lovelace" || /^[0-9a-f]{56}\.[0-9a-f]{0,64}$/.test(value)))) {
    fail(`${label} is not a valid asset id`);
  }
}

function requireUtcTimestamp(value, label) {
  if (
    typeof value !== "string" ||
    !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value) ||
    Number.isNaN(Date.parse(value))
  ) {
    fail(`${label} has invalid UTC timestamp`);
  }
}

const summary = parseSummary(summaryPath);
const network = summary.network;
const minswapTxId = summary.minswap_v2_pending_tx_id;
requireTxId(minswapTxId, "summary.properties minswap_v2_pending_tx_id");
if (summary.minswap_v2_pending_seen !== "true") {
  fail("summary.properties does not prove Minswap V2 pending visibility");
}
if (summary.minswap_v2_decoded_intents !== "1") {
  fail("summary.properties does not prove one Minswap V2 decoded intent");
}

const txRows = jsonLines(txPath, "minswap-v2-tx-body-seen.jsonl");
if (txRows.length !== 1) fail("minswap-v2-tx-body-seen.jsonl must contain exactly one row");
const tx = txRows[0];
if (tx.network !== network) fail("Minswap V2 tx-body network does not match summary network");
if (tx.tx_id !== minswapTxId) fail("Minswap V2 tx-body tx_id does not match summary");
if (tx.raw_object_key !== `raw/${network}/tx/${minswapTxId}`) {
  fail("Minswap V2 raw_object_key does not match network/tx_id");
}
requireUtcTimestamp(tx.observed_at, "minswap-v2-tx-body-seen.jsonl observed_at");

const fetchLines = fs.readFileSync(fetchPath, "utf8").split(/\r?\n/).filter((line) => line.length > 0);
if (fetchLines.length !== 2) fail("minswap-v2-coordinator-fetches.tsv must contain header plus one fetch");
const fetchHeader = fetchLines[0].split("\t");
const fetchValues = fetchLines[1].split("\t");
const fetch = Object.fromEntries(fetchHeader.map((name, index) => [name, fetchValues[index] ?? ""]));
if (
  fetch.method !== "GET" ||
  fetch.path !== `/v1/bodies/${network}/tx/${minswapTxId}` ||
  fetch.status !== "200"
) {
  fail("minswap-v2-coordinator-fetches.tsv does not prove a successful body fetch");
}
if (!/^[1-9][0-9]*$/.test(fetch.body_bytes) || !/^[0-9a-f]{64}$/.test(fetch.body_sha256)) {
  fail("minswap-v2-coordinator-fetches.tsv has invalid body size or digest");
}
requireUtcTimestamp(fetch.fetched_at, "minswap-v2-coordinator-fetches.tsv fetched_at");

const bodyPath = path.join(bodyDir, network, `${minswapTxId}.cbor`);
if (!fs.existsSync(bodyPath)) fail(`missing Minswap V2 body artifact: ${bodyPath}`);
if (String(fs.statSync(bodyPath).size) !== fetch.body_bytes) {
  fail("Minswap V2 body artifact size does not match coordinator fetch");
}

const poolPairs = parseJson(fs.readFileSync(poolPairsPath, "utf8"), "minswap-v2-pool-pairs.json");
if (!poolPairs.tip || typeof poolPairs.tip !== "object" || !Array.isArray(poolPairs.pairs)) {
  fail("minswap-v2-pool-pairs.json must contain tip and pairs");
}
if (poolPairs.pair_count !== 1 || poolPairs.pairs.length !== 1) {
  fail("minswap-v2-pool-pairs.json must contain exactly one pair");
}
const pair = poolPairs.pairs[0];
if (typeof pair.pool_id !== "string" || !/^[0-9a-f]{64}$/.test(pair.pool_id)) {
  fail("minswap-v2-pool-pairs.json pair has invalid pool_id");
}

const posts = jsonLines(postPath, "minswap-v2-pending-order-post.jsonl");
if (posts.length !== 1) fail("minswap-v2-pending-order-post.jsonl must contain exactly one row");
const post = posts[0];
if (post.network !== network || post.status !== "pending" || post.dex !== "MINSWAP_V2") {
  fail("Minswap V2 pending-order post has wrong network/status/dex");
}
if (post.tx_id !== minswapTxId || post.last_seen !== tx.observed_at) {
  fail("Minswap V2 pending-order post does not match tx-body evidence");
}
if (!post.intent || typeof post.intent !== "object" || Array.isArray(post.intent)) {
  fail("Minswap V2 pending-order post lacks decoded intent");
}
if (post.intent.pool_id !== pair.pool_id) {
  fail("Minswap V2 decoded intent pool_id does not match pool-pair snapshot");
}
requireAsset(post.intent.offer && post.intent.offer.asset, "Minswap V2 decoded intent offer asset");
requirePositiveAmount(post.intent.offer && post.intent.offer.amount, "Minswap V2 decoded intent offer amount");
if (!post.intent.minimum_receive || post.intent.minimum_receive.asset !== "lovelace") {
  fail("Minswap V2 decoded intent minimum_receive must be lovelace for this fixture");
}
requirePositiveAmount(post.intent.minimum_receive.amount, "Minswap V2 decoded intent minimum_receive amount");
NODE
}

write_timestamp_age_evidence() {
  local tx_file="$1"
  local fetch_file="$2"
  local posts_file="$3"
  local frames_file="$4"
  local out_file="$5"
  node - "$tx_file" "$fetch_file" "$posts_file" "$frames_file" "$out_file" <<'NODE'
const fs = require("node:fs");

const [txPath, fetchPath, postsPath, framesPath, outPath] = process.argv.slice(2);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function parseJson(value, label) {
  try {
    const parsed = JSON.parse(value);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      fail(`${label} is not a JSON object`);
    }
    return parsed;
  } catch (error) {
    fail(`${label} is not valid JSON: ${error.message}`);
  }
}

function jsonLines(path, label) {
  return fs
    .readFileSync(path, "utf8")
    .split(/\r?\n/)
    .map((line, index) => ({ line, lineNo: index + 1 }))
    .filter(({ line }) => line.trim().length > 0)
    .map(({ line, lineNo }) => parseJson(line, `${label} line ${lineNo}`));
}

function requireUtcTimestamp(value, label) {
  if (
    typeof value !== "string" ||
    !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value) ||
    Number.isNaN(Date.parse(value))
  ) {
    fail(`${label} has invalid UTC timestamp`);
  }
  return Date.parse(value);
}

function parseFetches(file) {
  const lines = fs.readFileSync(file, "utf8").split(/\r?\n/).filter((line) => line.length > 0);
  if (lines.length < 2) {
    fail("coordinator-fetches.tsv has no fetch rows");
  }
  const header = lines[0].split("\t");
  const required = ["method", "path", "status", "fetched_at"];
  for (const column of required) {
    if (!header.includes(column)) {
      fail(`coordinator-fetches.tsv missing ${column} column`);
    }
  }
  return lines.slice(1).map((line, index) => {
    const values = line.split("\t");
    const row = {};
    header.forEach((name, column) => {
      row[name] = values[column] ?? "";
    });
    row._label = `coordinator-fetches.tsv row ${index + 2}`;
    return row;
  });
}

function pendingOrderFrames(file) {
  const rows = [];
  const blocks = fs
    .readFileSync(file, "utf8")
    .split(/\r?\n\r?\n/)
    .filter((block) => block.trim().length > 0);
  let pendingOrderFrameNo = 0;
  for (const block of blocks) {
    const lines = block.split(/\r?\n/);
    if (!lines.some((line) => line === "event: pending_order")) {
      continue;
    }
    pendingOrderFrameNo += 1;
    const dataLine = lines.find((line) => line.startsWith("data: "));
    if (!dataLine) {
      fail(`stream-frames.txt pending_order frame ${pendingOrderFrameNo} has no data line`);
    }
    rows.push(
      parseJson(
        dataLine.slice("data: ".length),
        `stream-frames.txt pending_order frame ${pendingOrderFrameNo} data`
      )
    );
  }
  return rows;
}

function eventsByStatus(rows, label) {
  const pending = rows.filter((row) => row.status === "pending");
  const filled = rows.filter((row) => row.status === "filled");
  if (pending.length !== 1 || filled.length !== 1) {
    fail(`${label} must contain exactly one pending and one filled event`);
  }
  return { pending: pending[0], filled: filled[0] };
}

function requireNonNegativeAge(lastSeen, label, captureMs, captureAt) {
  const lastSeenMs = requireUtcTimestamp(lastSeen, `${label} last_seen`);
  const ageMs = captureMs - lastSeenMs;
  if (ageMs < 0) {
    fail(`${label} last_seen age is negative at evidence capture time ${JSON.stringify(captureAt)}`);
  }
  return ageMs;
}

const txRows = jsonLines(txPath, "tx-body-seen.jsonl");
const fetches = parseFetches(fetchPath);
const bodyFetchAgeMsByTxId = new Map();
let captureMs = Number.NEGATIVE_INFINITY;
let captureAt = "";

for (const [index, tx] of txRows.entries()) {
  const label = `tx-body-seen.jsonl row ${index + 1}`;
  const observedMs = requireUtcTimestamp(tx.observed_at, `${label} observed_at`);
  if (typeof tx.raw_object_key !== "string" || tx.raw_object_key.length === 0) {
    fail(`${label} missing raw_object_key`);
  }
  if (typeof tx.tx_id !== "string" || tx.tx_id.length === 0) {
    fail(`${label} missing tx_id`);
  }
  const expectedPath = `/v1/bodies/${tx.raw_object_key.replace(/^raw\//, "")}`;
  const matches = fetches.filter(
    (row) => row.method === "GET" && row.path === expectedPath && row.status === "200"
  );
  if (matches.length !== 1) {
    fail(`coordinator-fetches.tsv must contain exactly one successful body fetch for ${expectedPath}`);
  }
  const fetch = matches[0];
  const fetchedMs = requireUtcTimestamp(fetch.fetched_at, `${fetch._label} fetched_at`);
  if (fetchedMs < observedMs) {
    fail(
      `coordinator-fetches.tsv ${expectedPath} fetched_at ${JSON.stringify(fetch.fetched_at)} is before tx-body-seen observed_at ${JSON.stringify(tx.observed_at)}`
    );
  }
  bodyFetchAgeMsByTxId.set(tx.tx_id, fetchedMs - observedMs);
  if (fetchedMs > captureMs) {
    captureMs = fetchedMs;
    captureAt = fetch.fetched_at;
  }
}

const postEvents = eventsByStatus(jsonLines(postsPath, "pending-order-posts.jsonl"), "pending-order-posts.jsonl");
const frameEvents = eventsByStatus(pendingOrderFrames(framesPath), "stream-frames.txt");
const pendingTxId = postEvents.pending.tx_id;
const spendingTxIds = txRows.map((row) => row.tx_id).filter((txId) => txId !== pendingTxId);
if (spendingTxIds.length !== 1) {
  fail("tx-body-seen.jsonl must contain exactly one spending tx id distinct from the pending order tx id");
}

const lines = [
  `evidence_captured_at=${captureAt}`,
  `pending_last_seen=${postEvents.pending.last_seen}`,
  `pending_last_seen_age_ms=${requireNonNegativeAge(postEvents.pending.last_seen, "pending-order-posts.jsonl pending", captureMs, captureAt)}`,
  `filled_last_seen=${postEvents.filled.last_seen}`,
  `filled_last_seen_age_ms=${requireNonNegativeAge(postEvents.filled.last_seen, "pending-order-posts.jsonl filled", captureMs, captureAt)}`,
  `stream_pending_last_seen_age_ms=${requireNonNegativeAge(frameEvents.pending.last_seen, "stream-frames.txt pending", captureMs, captureAt)}`,
  `stream_filled_last_seen_age_ms=${requireNonNegativeAge(frameEvents.filled.last_seen, "stream-frames.txt filled", captureMs, captureAt)}`,
  `pending_body_fetch_age_ms=${bodyFetchAgeMsByTxId.get(pendingTxId)}`,
  `spending_body_fetch_age_ms=${bodyFetchAgeMsByTxId.get(spendingTxIds[0])}`,
];
fs.writeFileSync(outPath, `${lines.join("\n")}\n`);
NODE
}

require_json_evidence_shapes() {
  local tx_file="$1"
  local posts_file="$2"
  local frames_file="$3"
  node - "$tx_file" "$posts_file" "$frames_file" <<'NODE'
const fs = require("node:fs");

const [txPath, postsPath, framesPath] = process.argv.slice(2);

const pendingOrderDexes = new Set([
  "MINSWAP_V1",
  "MINSWAP_V2",
  "SUNDAESWAP_V3",
  "WINGRIDERS_V2",
  "MUESLISWAP_AMM",
  "MUESLISWAP_ORDERBOOK",
  "GENIUSYIELD",
  "SPECTRUM_LEGACY_CFMM",
  "SPLASH_CURRENT_CFMM",
  "SPLASH_WEIGHTED_V2",
]);

function fail(message) {
  console.error(`error: ${message}`);
  process.exit(1);
}

function parseJson(value, label) {
  try {
    const parsed = JSON.parse(value);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      fail(`${label} is not a JSON object`);
    }
    return parsed;
  } catch (error) {
    fail(`${label} is not valid JSON: ${error.message}`);
  }
}

function jsonLines(path, label) {
  return fs
    .readFileSync(path, "utf8")
    .split(/\r?\n/)
    .map((line, index) => ({ line, lineNo: index + 1 }))
    .filter(({ line }) => line.trim().length > 0)
    .map(({ line, lineNo }) => parseJson(line, `${label} line ${lineNo}`));
}

function requireString(row, field, label) {
  if (typeof row[field] !== "string" || row[field].length === 0) {
    fail(`${label} missing string ${field}`);
  }
  return row[field];
}

function requireDex(row, label) {
  const dex = requireString(row, "dex", label);
  if (!pendingOrderDexes.has(dex)) {
    fail(`${label} has invalid dex`);
  }
  return dex;
}

function isPositiveInteger(value) {
  if (typeof value === "number") {
    return Number.isSafeInteger(value) && value > 0;
  }
  return typeof value === "string" && /^[1-9][0-9]*$/.test(value);
}

function isAssetId(value) {
  return typeof value === "string" && (value === "lovelace" || /^[0-9a-f]{56}\.[0-9a-f]{0,64}$/.test(value));
}

function requireIntentAmount(value, label) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) {
    fail(`${label} is not an object`);
  }
  if (!isAssetId(value.asset)) {
    fail(`${label} has invalid asset`);
  }
  if (!isPositiveInteger(value.amount)) {
    fail(`${label} has invalid amount`);
  }
}

function requireIntent(value, label) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) {
    fail(`${label} missing decoded intent object`);
  }
  if (value.kind !== "swap_exact_in" && value.kind !== "swap_exact_out") {
    fail(`${label} has invalid intent kind`);
  }
  if (value.pool_id !== undefined && (typeof value.pool_id !== "string" || !/^[0-9a-f]+$/.test(value.pool_id))) {
    fail(`${label} has invalid intent pool_id`);
  }
  requireIntentAmount(value.offer, `${label} offer`);
  requireIntentAmount(value.minimum_receive, `${label} minimum_receive`);
  if (value.direction !== undefined && typeof value.direction !== "string") {
    fail(`${label} has invalid intent direction`);
  }
}

function requirePendingOrderEvent(row, label) {
  requireString(row, "network", label);
  if (row.status !== "pending" && row.status !== "filled") {
    fail(`${label} has invalid status`);
  }
  const dex = requireDex(row, label);
  const txId = requireString(row, "tx_id", label);
  if (!/^[0-9a-f]{64}$/.test(txId)) {
    fail(`${label} has invalid tx_id`);
  }
  if (!Number.isSafeInteger(row.output_index) || row.output_index < 0) {
    fail(`${label} has invalid output_index`);
  }
  if (!isPositiveInteger(row.coin)) {
    fail(`${label} has invalid coin`);
  }
  requireIntent(row.intent, label);
  return `${row.network}:${dex}:${txId}#${row.output_index}`;
}

function eventsByStatus(rows, label, expectedNetwork) {
  let pending = null;
  let filled = null;
  const events = {};
  rows.forEach((row, index) => {
    const rowLabel = `${label} row ${index + 1}`;
    const key = requirePendingOrderEvent(row, rowLabel);
    if (row.network !== expectedNetwork) {
      fail(`${rowLabel} network ${JSON.stringify(row.network)} does not match tx-body network ${JSON.stringify(expectedNetwork)}`);
    }
    if (row.status === "pending") {
      if (pending !== null) fail(`${label} has more than one pending event`);
      pending = key;
      events.pending = row;
    } else if (row.status === "filled") {
      if (filled !== null) fail(`${label} has more than one filled event`);
      filled = key;
      events.filled = row;
    }
  });
  if (pending === null || filled === null || pending !== filled) {
    fail(`${label} pending and filled events do not reference the same order`);
  }
  return events;
}

function canonicalJson(value) {
  if (Array.isArray(value)) {
    return `[${value.map(canonicalJson).join(",")}]`;
  }
  if (value !== null && typeof value === "object") {
    return `{${Object.keys(value)
      .sort()
      .map((key) => `${JSON.stringify(key)}:${canonicalJson(value[key])}`)
      .join(",")}}`;
  }
  return JSON.stringify(value);
}

function requireMatchingFramePayloads(posts, frames) {
  for (const status of ["pending", "filled"]) {
    if (canonicalJson(posts[status]) !== canonicalJson(frames[status])) {
      fail(`stream-frames.txt ${status} payload does not match pending-order-posts.jsonl`);
    }
  }
}

const txRows = jsonLines(txPath, "tx-body-seen.jsonl");
const txNetworks = new Set();
txRows.forEach((row, index) => {
  const label = `tx-body-seen.jsonl row ${index + 1}`;
  const network = requireString(row, "network", label);
  txNetworks.add(network);
  const txId = requireString(row, "tx_id", label);
  if (!/^[0-9a-f]{64}$/.test(txId)) {
    fail(`${label} has invalid tx_id`);
  }
  const rawObjectKey = requireString(row, "raw_object_key", label);
  const expected = `raw/${network}/tx/${txId}`;
  if (rawObjectKey !== expected) {
    fail(`${label} raw_object_key does not match network/tx_id`);
  }
});
if (txNetworks.size !== 1) {
  fail("tx-body-seen.jsonl must contain exactly one network");
}
const [expectedNetwork] = txNetworks;

const postRows = jsonLines(postsPath, "pending-order-posts.jsonl");
const postEvents = eventsByStatus(postRows, "pending-order-posts.jsonl", expectedNetwork);

const frameRows = [];
const blocks = fs
  .readFileSync(framesPath, "utf8")
  .split(/\r?\n\r?\n/)
  .filter((block) => block.trim().length > 0);
let pendingOrderFrameNo = 0;
for (const block of blocks) {
  const lines = block.split(/\r?\n/);
  if (!lines.some((line) => line === "event: pending_order")) {
    continue;
  }
  pendingOrderFrameNo += 1;
  const dataLine = lines.find((line) => line.startsWith("data: "));
  if (!dataLine) {
    fail(`stream-frames.txt pending_order frame ${pendingOrderFrameNo} has no data line`);
  }
  frameRows.push(
    parseJson(
      dataLine.slice("data: ".length),
      `stream-frames.txt pending_order frame ${pendingOrderFrameNo} data`
    )
  );
}
const frameEvents = eventsByStatus(frameRows, "stream-frames.txt", expectedNetwork);
requireMatchingFramePayloads(postEvents, frameEvents);
NODE
}

run_browser_ui_replay() {
  local replay_dir="$ROOT/cloud/sentry-api-cf"
  local replay_test="$replay_dir/test/pending-order-evidence-replay.test.ts"
  local log="$OUT_DIR/browser-ui-replay.log"

  [ -f "$replay_test" ] || fail "missing browser/UI replay test: $replay_test"
  (
    cd "$replay_dir"
    PENDING_ORDER_EVIDENCE_DIR="$OUT_DIR" \
      node --test --experimental-transform-types test/pending-order-evidence-replay.test.ts
  ) >"$log" 2>&1 || {
    sed -n '1,200p' "$log" >&2
    fail "browser/UI evidence replay failed; see $log"
  }
  grep -F 'replays generated pending-order local evidence bundle' "$log" >/dev/null \
    || fail "browser-ui-replay.log does not prove the generated evidence bundle was replayed"
}

write_production_evidence_checklist() {
  local checklist="$OUT_DIR/production-evidence-checklist.md"
  local network
  local pending_tx_id
  local spending_tx_id
  local generated_at
  network="$(summary_value network)"
  pending_tx_id="$(summary_value pending_tx_id)"
  spending_tx_id="$(summary_value spending_tx_id)"
  generated_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

  cat >"$checklist" <<EOF
# Pending-Order Production Evidence Checklist

Run id: $RUN_ID
Evidence directory: $OUT_DIR
Generated at: $generated_at
Local fixture network: $network
Pending tx id: $pending_tx_id
Spending tx id: $spending_tx_id

This bundle proves local evidence readiness only. It does not close the production gates below.

## Local Readiness

- [x] Captured body bytes, SHA-256 digests, and UTC timestamps validated against body artifacts and coordinator fetches.
- [x] Body-route evidence validated with successful GET /v1/bodies/$network/tx/<tx_id> fetches.
- [x] pending_order stream frames validated against pending-order posts.
- [x] Decoded pending and filled order intents validated.
- [x] Minswap V2 cached pool-pair resolver path validated with a decoded local pending intent.
- [x] Consumed-output filled reconciliation validated: spending tx consumes the pending order output.
- [x] Browser/UI replay validated through cloud/sentry-api-cf/test/pending-order-evidence-replay.test.ts; see browser-ui-replay.log.

## Production Mainnet Gates

- [ ] Deterministic mainnet body-capture proof from the distributed sentry fleet plus Cloudflare collector/R2 artifacts, or from a controlled mainnet cardano-node peered to the sentry inbound port as a fallback harness.
- [ ] Captured production body bytes, SHA-256 digests, and UTC timestamps archived for the pending and spending transactions.
- [ ] Production body-route evidence archived for GET /v1/bodies/mainnet/tx/<tx_id> with status, byte count, digest, and fetched_at.
- [ ] Live mainnet pending_order stream frames archived for the pending and filled events.
- [ ] Live mainnet decoded pending order archived with dex, tx_id, output_index, coin, and intent fields.
- [ ] Live mainnet consumed-output filled reconciliation archived: filled event tied to the tx that spends the pending order output.
- [ ] Browser/UI proof archived for mainnet showing the pending/filled overlay, decoded intent, body captured state, and timestamps.
- [ ] Live pending/filled proof for a real mainnet DEX order captured end-to-end.
EOF
}

require_production_evidence_checklist() {
  local checklist="$OUT_DIR/production-evidence-checklist.md"
  [ -s "$checklist" ] || fail "missing or empty production evidence checklist: $checklist"
  grep -Fx -- "- [x] Captured body bytes, SHA-256 digests, and UTC timestamps validated against body artifacts and coordinator fetches." "$checklist" >/dev/null \
    || fail "production checklist lacks local body byte/digest/timestamp readiness"
  grep -Fx -- "- [x] Body-route evidence validated with successful GET /v1/bodies/$(summary_value network)/tx/<tx_id> fetches." "$checklist" >/dev/null \
    || fail "production checklist lacks local body-route readiness"
  grep -Fx -- "- [x] pending_order stream frames validated against pending-order posts." "$checklist" >/dev/null \
    || fail "production checklist lacks local pending_order stream readiness"
  grep -Fx -- "- [x] Decoded pending and filled order intents validated." "$checklist" >/dev/null \
    || fail "production checklist lacks local decoded-order readiness"
  grep -Fx -- "- [x] Minswap V2 cached pool-pair resolver path validated with a decoded local pending intent." "$checklist" >/dev/null \
    || fail "production checklist lacks local Minswap V2 resolver readiness"
  grep -Fx -- "- [x] Consumed-output filled reconciliation validated: spending tx consumes the pending order output." "$checklist" >/dev/null \
    || fail "production checklist lacks local consumed-output readiness"
  grep -Fx -- "- [x] Browser/UI replay validated through cloud/sentry-api-cf/test/pending-order-evidence-replay.test.ts; see browser-ui-replay.log." "$checklist" >/dev/null \
    || fail "production checklist lacks local browser/UI replay readiness"
  grep -Fx -- "- [ ] Deterministic mainnet body-capture proof from the distributed sentry fleet plus Cloudflare collector/R2 artifacts, or from a controlled mainnet cardano-node peered to the sentry inbound port as a fallback harness." "$checklist" >/dev/null \
    || fail "production checklist must leave deterministic mainnet body-capture proof unchecked"
  grep -Fx -- "- [ ] Live pending/filled proof for a real mainnet DEX order captured end-to-end." "$checklist" >/dev/null \
    || fail "production checklist must leave live pending/filled proof unchecked"
}

RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)}"
OUT_DIR="${OUT_DIR:-}"
DRY_RUN=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$RUN_ID" in
  ""|*[!A-Za-z0-9_-]*) fail "run id must contain only letters, digits, underscores, or hyphens" ;;
esac

if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$ROOT/lode/reports/pending-order-local-$RUN_ID"
fi

GRADLE_BIN="${GRADLE_BIN:-gradle}"

if [ "$DRY_RUN" = "1" ]; then
  cat <<EOF
run_id=$RUN_ID
out_dir=$OUT_DIR
gradle_bin=$GRADLE_BIN
task=:sentry-ingest:pendingOrderEvidence
EOF
  exit 0
fi

command -v "$GRADLE_BIN" >/dev/null || fail "Gradle binary not found: $GRADLE_BIN"
command -v node >/dev/null || fail "node is required for JSON evidence validation"
mkdir -p "$OUT_DIR"

"$GRADLE_BIN" :sentry-ingest:pendingOrderEvidence -PpendingOrderEvidenceOut="$OUT_DIR"

for file in \
  tx-body-seen.jsonl \
  coordinator-fetches.tsv \
  minswap-v2-coordinator-fetches.tsv \
  minswap-v2-pending-order-post.jsonl \
  minswap-v2-pool-pairs.json \
  minswap-v2-tx-body-seen.jsonl \
  pending-order-posts.jsonl \
  stream-frames.txt \
  summary.properties; do
  [ -s "$OUT_DIR/$file" ] || fail "missing or empty evidence file: $OUT_DIR/$file"
done

grep -F 'pending_seen=true' "$OUT_DIR/summary.properties" >/dev/null \
  || fail "summary.properties does not prove a pending event"
grep -F 'filled_seen=true' "$OUT_DIR/summary.properties" >/dev/null \
  || fail "summary.properties does not prove a filled event"
grep -F 'decoded_intents=2' "$OUT_DIR/summary.properties" >/dev/null \
  || fail "summary.properties does not prove decoded pending/filled intents"
require_summary_value "minswap_v2_pending_seen" "true"
require_summary_value "minswap_v2_decoded_intents" "1"
require_summary_value "coordinator_fetches" "2"
require_summary_value "pending_order_posts" "2"
require_summary_value "stream_source" "local_sse"
require_summary_value "stream_frames" "2"
require_count "$(awk 'END { print NR + 0 }' "$OUT_DIR/tx-body-seen.jsonl")" "2" \
  "tx-body-seen.jsonl row count mismatch"
require_tx_body_raw_object_keys "$OUT_DIR/tx-body-seen.jsonl"
require_count \
  "$(awk -F '\t' 'NR > 1 && $1 == "GET" && $2 ~ /^\/v1\/bodies\// && $3 == "200" { count++ }
                  END { print count + 0 }' "$OUT_DIR/coordinator-fetches.tsv")" \
  "2" \
  "coordinator-fetches.tsv successful body-fetch count mismatch"
require_announced_body_fetches "$OUT_DIR/tx-body-seen.jsonl" "$OUT_DIR/coordinator-fetches.tsv"
require_announced_body_artifacts \
  "$OUT_DIR/tx-body-seen.jsonl" \
  "$OUT_DIR/coordinator-fetches.tsv" \
  "$OUT_DIR/bodies"
require_count "$(awk 'END { print NR + 0 }' "$OUT_DIR/minswap-v2-tx-body-seen.jsonl")" "1" \
  "minswap-v2-tx-body-seen.jsonl row count mismatch"
require_tx_body_raw_object_keys "$OUT_DIR/minswap-v2-tx-body-seen.jsonl"
require_count \
  "$(awk -F '\t' 'NR > 1 && $1 == "GET" && $2 ~ /^\/v1\/bodies\// && $3 == "200" { count++ }
                  END { print count + 0 }' "$OUT_DIR/minswap-v2-coordinator-fetches.tsv")" \
  "1" \
  "minswap-v2-coordinator-fetches.tsv successful body-fetch count mismatch"
require_announced_body_fetches \
  "$OUT_DIR/minswap-v2-tx-body-seen.jsonl" \
  "$OUT_DIR/minswap-v2-coordinator-fetches.tsv"
require_announced_body_artifacts \
  "$OUT_DIR/minswap-v2-tx-body-seen.jsonl" \
  "$OUT_DIR/minswap-v2-coordinator-fetches.tsv" \
  "$OUT_DIR/bodies"
require_minswap_v2_evidence \
  "$OUT_DIR/summary.properties" \
  "$OUT_DIR/minswap-v2-tx-body-seen.jsonl" \
  "$OUT_DIR/minswap-v2-coordinator-fetches.tsv" \
  "$OUT_DIR/minswap-v2-pending-order-post.jsonl" \
  "$OUT_DIR/minswap-v2-pool-pairs.json" \
  "$OUT_DIR/bodies"
require_count "$(awk 'END { print NR + 0 }' "$OUT_DIR/pending-order-posts.jsonl")" "2" \
  "pending-order-posts.jsonl row count mismatch"
grep -F '"status":"pending"' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks a pending event"
grep -F '"status":"filled"' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks a filled event"
grep -F '"intent":' "$OUT_DIR/pending-order-posts.jsonl" >/dev/null \
  || fail "pending-order-posts.jsonl lacks decoded intent"
require_line_pair "$OUT_DIR/pending-order-posts.jsonl" '"status":"pending"' '"intent":' \
  "pending-order-posts.jsonl lacks decoded pending intent"
require_line_pair "$OUT_DIR/pending-order-posts.jsonl" '"status":"filled"' '"intent":' \
  "pending-order-posts.jsonl lacks decoded filled intent"
require_pending_filled_correlation "$OUT_DIR/pending-order-posts.jsonl" \
  "pending-order-posts.jsonl pending and filled events do not reference the same order"
grep -F 'event: pending_order' "$OUT_DIR/stream-frames.txt" >/dev/null \
  || fail "stream-frames.txt lacks pending_order frames"
require_count \
  "$(awk '$0 == "event: pending_order" { count++ } END { print count + 0 }' \
    "$OUT_DIR/stream-frames.txt")" \
  "2" \
  "stream-frames.txt pending_order frame count mismatch"
require_line_triple "$OUT_DIR/stream-frames.txt" 'data: ' '"status":"pending"' '"intent":' \
  "stream-frames.txt lacks decoded pending_order pending frame"
require_line_triple "$OUT_DIR/stream-frames.txt" 'data: ' '"status":"filled"' '"intent":' \
  "stream-frames.txt lacks decoded pending_order filled frame"
require_pending_filled_correlation "$OUT_DIR/stream-frames.txt" \
  "stream-frames.txt pending and filled frames do not reference the same order"
require_json_evidence_shapes \
  "$OUT_DIR/tx-body-seen.jsonl" \
  "$OUT_DIR/pending-order-posts.jsonl" \
  "$OUT_DIR/stream-frames.txt"
require_summary_evidence_correlation \
  "$OUT_DIR/summary.properties" \
  "$OUT_DIR/tx-body-seen.jsonl" \
  "$OUT_DIR/pending-order-posts.jsonl" \
  "$OUT_DIR/bodies"
write_timestamp_age_evidence \
  "$OUT_DIR/tx-body-seen.jsonl" \
  "$OUT_DIR/coordinator-fetches.tsv" \
  "$OUT_DIR/pending-order-posts.jsonl" \
  "$OUT_DIR/stream-frames.txt" \
  "$OUT_DIR/timestamp-age.properties"
run_browser_ui_replay
write_production_evidence_checklist
require_production_evidence_checklist

echo "✓ pending-order local evidence: $OUT_DIR"
echo "  browser_ui_replay=$OUT_DIR/browser-ui-replay.log"
echo "  production_checklist=$OUT_DIR/production-evidence-checklist.md"
