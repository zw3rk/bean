#!/usr/bin/env bash
# Recurring production operation: refresh CIP-26 metadata, export CNT-only rows, and staged-swap
# sentry.cnt_asset in ClickHouse.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/cip26-cnt-reload.sh [options] [-- clickhouse-client args...]

Source selection (ADR-0039 / Track B4): the CNT export reads the live serving node's RocksDB store
by DEFAULT (its ASSET_HOLDER_COUNT / ASSET_SUPPLY / ASSET_FIRST_MINT projections are precomputed, so
there is no holder sort-merge and no 487 GB LSM). The LSM (--off-heap-index) stays as the explicit,
reversible FALLBACK + byte-identical oracle. Revert to it with one signal: BEAN_EXPORT_SOURCE=lsm,
--source=lsm, or simply passing --off-heap-index=<dir>.

Options:
  --network=<net>              Network to refresh (default: $NETWORK or mainnet)
  --registry-mirror=<dir>      CIP-26 mirror root (default: /srv/bean-index/cip26-registry)
  --registry-repo=<url>        Registry git repo passed to cip26-registry-refresh.sh
  --registry-ref=<ref>         Registry git ref passed to cip26-registry-refresh.sh
  --source=<rocksdb|lsm>       Export source (default: rocksdb; ADR-0039 B4). lsm = fallback/oracle.
  --rocksdb-index=<dir>        Live node RocksDB store (default: /srv/bean-index/rocksdb/<net>/current)
  --rocksdb-read-mode=<mode>   secondary (default; no writer-lock contention) | readonly | checkpoint
  --rocksdb-secondary-dir=<d>  Secondary info-log scratch (default: /srv/bean-index/scratch/rocks-secondary-<net>)
  --off-heap-index=<dir>       LSM fallback/oracle index (default: /srv/bean-index/fg/<net>-lsm-idx);
                               passing it selects the LSM source
  --out-dir=<dir>              Export directory (default: sentry-cnt-<net>-cip26-<run-id>)
  --cnt-work-dir=<dir>         Export work directory (default: <out-dir>.work)
  --run-id=<id>                SQL-safe run id (default: UTC timestamp)
  --public-api-base=<url>      Public API base for post-reload evidence (default: $PUBLIC_API_BASE or https://sentry-api.kalxas.com)
  --skip-registry-refresh      Reuse existing <registry-mirror>/mappings
  --skip-public-evidence       Do not query public /v1/cnt/* and /v1/dex/* after the ClickHouse swap
  --export-only                Stop after export artifact validation; do not touch ClickHouse
  --dry-run                    Print the planned operation and exit
  -h, --help                   Show this help

Environment:
  BEAN_INDEX_BIN               Optional installed bean-index launcher. When unset, uses Gradle.
  EXPECTED_CNT_ROWS            Optional exact cnt_asset.jsonl row count guard.
  REQUIRE_CIP26_METADATA       Require non-zero ticker/name/decimals rows (default: 1).
  BEAN_EXPORT_SOURCE           rocksdb (default) | lsm. The one-env fallback to the LSM oracle.
  ROCKSDB_INDEX                Override the RocksDB primary dir (default /srv/bean-index/rocksdb/<net>/current).
  ROCKSDB_READ_MODE            Override the RocksDB read mode (default secondary).
  ROCKSDB_SECONDARY_DIR        Override the secondary scratch dir.
  BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB  Secondary block cache cap in MB (default: 256; keeps the export
                               from pressuring the live node's heap on the shared box).

Default operator cadence: run weekly after refreshing the registry mirror, and also after any
urgent token-registry metadata fix that needs public observatory correction.
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK="${NETWORK:-mainnet}"
RUN_ID="${RUN_ID:-$(date -u +%Y%m%d_%H%M%S)}"
REGISTRY_MIRROR="${REGISTRY_MIRROR:-/srv/bean-index/cip26-registry}"
REGISTRY_REPO="${REGISTRY_REPO:-}"
REGISTRY_REF="${REGISTRY_REF:-}"
OFF_HEAP_INDEX="${OFF_HEAP_INDEX:-}"
EXPORT_SOURCE="${BEAN_EXPORT_SOURCE:-}"
ROCKSDB_INDEX="${ROCKSDB_INDEX:-}"
ROCKSDB_READ_MODE="${ROCKSDB_READ_MODE:-}"
ROCKSDB_SECONDARY_DIR="${ROCKSDB_SECONDARY_DIR:-}"
ROCKSDB_BLOCK_CACHE_MB="${BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB:-256}"
OUT_DIR="${OUT_DIR:-}"
CNT_WORK_DIR="${CNT_WORK_DIR:-}"
REQUIRE_CIP26_METADATA="${REQUIRE_CIP26_METADATA:-1}"
EXPECTED_CNT_ROWS="${EXPECTED_CNT_ROWS:-}"
PUBLIC_API_BASE="${PUBLIC_API_BASE:-https://sentry-api.kalxas.com}"
SKIP_REGISTRY_REFRESH=0
SKIP_PUBLIC_EVIDENCE=0
EXPORT_ONLY=0
DRY_RUN=0
CH_ARGS=()
SOURCE_REPO=""
SOURCE_REF=""
SOURCE_COMMIT=""
SOURCE_REFRESHED_AT=""
SOURCE_MAPPING_COUNT=""
SOURCE_MAPPINGS_SHA256=""
SOURCE_CIP26_DIR=""
PUBLIC_ROUTE_EVIDENCE_FILE=""
CNT_LABEL_AUDIT_FILE=""
CNT_LABEL_AUDIT_JSON_FILE=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --network=*) NETWORK="${1#--network=}" ;;
    --registry-mirror=*) REGISTRY_MIRROR="${1#--registry-mirror=}" ;;
    --registry-repo=*) REGISTRY_REPO="${1#--registry-repo=}" ;;
    --registry-ref=*) REGISTRY_REF="${1#--registry-ref=}" ;;
    --source=*) EXPORT_SOURCE="${1#--source=}" ;;
    --rocksdb-index=*) ROCKSDB_INDEX="${1#--rocksdb-index=}" ;;
    --rocksdb-read-mode=*) ROCKSDB_READ_MODE="${1#--rocksdb-read-mode=}" ;;
    --rocksdb-secondary-dir=*) ROCKSDB_SECONDARY_DIR="${1#--rocksdb-secondary-dir=}" ;;
    --off-heap-index=*) OFF_HEAP_INDEX="${1#--off-heap-index=}" ;;
    --out-dir=*) OUT_DIR="${1#--out-dir=}" ;;
    --cnt-work-dir=*) CNT_WORK_DIR="${1#--cnt-work-dir=}" ;;
    --run-id=*) RUN_ID="${1#--run-id=}" ;;
    --public-api-base=*) PUBLIC_API_BASE="${1#--public-api-base=}" ;;
    --skip-registry-refresh) SKIP_REGISTRY_REFRESH=1 ;;
    --skip-public-evidence) SKIP_PUBLIC_EVIDENCE=1 ;;
    --export-only) EXPORT_ONLY=1 ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      CH_ARGS=("$@")
      break
      ;;
    *)
      usage
      fail "unknown argument: $1"
      ;;
  esac
  shift
done

case "$NETWORK" in
  ""|*[!a-z0-9_-]*) fail "NETWORK must contain only lowercase letters, digits, underscores, or hyphens" ;;
esac
case "$RUN_ID" in
  ""|*[!A-Za-z0-9_]*) fail "run id must contain only letters, digits, and underscores" ;;
esac
case "$REQUIRE_CIP26_METADATA" in
  0|1) ;;
  *) fail "REQUIRE_CIP26_METADATA must be 0 or 1" ;;
esac

# Source selection (ADR-0039 / Track B4). RocksDB is the DEFAULT; the LSM is the reversible fallback.
# Precedence: (1) --source / BEAN_EXPORT_SOURCE (explicit) wins; (2) otherwise an LSM signal
# (--off-heap-index or OFF_HEAP_INDEX) => lsm; (3) otherwise => rocksdb. Passing both index flags
# without --source is ambiguous and rejected. Reverting to the LSM is one flag/env change.
if [ -z "$EXPORT_SOURCE" ]; then
  if [ -n "$OFF_HEAP_INDEX" ] && [ -n "$ROCKSDB_INDEX" ]; then
    fail "ambiguous source: set only one of --off-heap-index / --rocksdb-index, or pass --source=<rocksdb|lsm>"
  elif [ -n "$OFF_HEAP_INDEX" ]; then
    EXPORT_SOURCE="lsm"
  else
    EXPORT_SOURCE="rocksdb"
  fi
fi
case "$EXPORT_SOURCE" in
  rocksdb|lsm) ;;
  *) fail "source must be 'rocksdb' or 'lsm', got: $EXPORT_SOURCE" ;;
esac

if [ "$EXPORT_SOURCE" = "rocksdb" ]; then
  if [ -z "$ROCKSDB_INDEX" ]; then
    ROCKSDB_INDEX="/srv/bean-index/rocksdb/${NETWORK}/current"
  fi
  if [ -z "$ROCKSDB_READ_MODE" ]; then
    ROCKSDB_READ_MODE="secondary"
  fi
  if [ -z "$ROCKSDB_SECONDARY_DIR" ]; then
    ROCKSDB_SECONDARY_DIR="/srv/bean-index/scratch/rocks-secondary-${NETWORK}"
  fi
else
  if [ -z "$OFF_HEAP_INDEX" ]; then
    OFF_HEAP_INDEX="/srv/bean-index/fg/${NETWORK}-lsm-idx"
  fi
fi
if [ -z "$OUT_DIR" ]; then
  OUT_DIR="sentry-cnt-${NETWORK}-cip26-${RUN_ID}"
fi
if [ -z "$CNT_WORK_DIR" ]; then
  CNT_WORK_DIR="${OUT_DIR}.work"
fi
CIP26_MAPPINGS_DIR="${REGISTRY_MIRROR}/mappings"

redact_clickhouse_args() {
  local redacted=()
  local redact_next=0
  local arg
  for arg in "$@"; do
    if [ "$redact_next" = "1" ]; then
      redacted+=("<redacted>")
      redact_next=0
      continue
    fi
    case "$arg" in
      --password|--pass|--token|--access_key|--secret_key|--secret|--api_key)
        redacted+=("$arg")
        redact_next=1
        ;;
      --password=*|--pass=*|--token=*|--access_key=*|--secret_key=*|--secret=*|--api_key=*)
        redacted+=("${arg%%=*}=<redacted>")
        ;;
      *)
        redacted+=("$arg")
        ;;
    esac
  done
  local IFS=' '
  printf '%s' "${redacted[*]}"
}

print_plan() {
  local clickhouse_args
  clickhouse_args="$(redact_clickhouse_args "${CH_ARGS[@]}")"
  cat <<EOF
network=$NETWORK
run_id=$RUN_ID
registry_mirror=$REGISTRY_MIRROR
cip26_mappings_dir=$CIP26_MAPPINGS_DIR
export_source=$EXPORT_SOURCE
rocksdb_index=$ROCKSDB_INDEX
rocksdb_read_mode=$ROCKSDB_READ_MODE
rocksdb_secondary_dir=$ROCKSDB_SECONDARY_DIR
rocksdb_block_cache_mb=$ROCKSDB_BLOCK_CACHE_MB
off_heap_index=$OFF_HEAP_INDEX
out_dir=$OUT_DIR
cnt_work_dir=$CNT_WORK_DIR
require_cip26_metadata=$REQUIRE_CIP26_METADATA
expected_cnt_rows=$EXPECTED_CNT_ROWS
public_api_base=$PUBLIC_API_BASE
export_only=$EXPORT_ONLY
skip_registry_refresh=$SKIP_REGISTRY_REFRESH
skip_public_evidence=$SKIP_PUBLIC_EVIDENCE
bean_index_bin=${BEAN_INDEX_BIN:-}
clickhouse_args=$clickhouse_args
EOF
}

source_property() {
  local file="$1"
  local key="$2"
  awk -F= -v key="$key" '
    $1 == key {
      sub(/^[^=]*=/, "")
      print
      found = 1
      exit
    }
    END {
      if (!found) {
        exit 1
      }
    }
  ' "$file"
}

clear_success_provenance() {
  if [ -d "$OUT_DIR" ]; then
    rm -f -- "$OUT_DIR/cip26-source.properties" "$OUT_DIR/cnt-reload-evidence.properties"
  fi
}

write_cip26_source_provenance() {
  local out="$OUT_DIR/cip26-source.properties"
  local tmp="${out}.tmp.$$"
  {
    printf 'repo=%s\n' "$SOURCE_REPO"
    printf 'ref=%s\n' "$SOURCE_REF"
    printf 'commit=%s\n' "$SOURCE_COMMIT"
    printf 'refreshed_at=%s\n' "$SOURCE_REFRESHED_AT"
    printf 'mapping_count=%s\n' "$SOURCE_MAPPING_COUNT"
    printf 'mappings_sha256=%s\n' "$SOURCE_MAPPINGS_SHA256"
    printf 'cip26_dir=%s\n' "$SOURCE_CIP26_DIR"
  } >"$tmp"
  mv "$tmp" "$out"
}

write_cnt_reload_evidence() {
  local mode="$1"
  local out="$OUT_DIR/cnt-reload-evidence.properties"
  local tmp="${out}.tmp.$$"
  {
    printf 'network=%s\n' "$NETWORK"
    printf 'run_id=%s\n' "$RUN_ID"
    printf 'mode=%s\n' "$mode"
    printf 'export_source=%s\n' "$EXPORT_SOURCE"
    if [ "$EXPORT_SOURCE" = "rocksdb" ]; then
      printf 'rocksdb_index=%s\n' "$ROCKSDB_INDEX"
      printf 'rocksdb_read_mode=%s\n' "$ROCKSDB_READ_MODE"
      printf 'rocksdb_block_cache_mb=%s\n' "$ROCKSDB_BLOCK_CACHE_MB"
    else
      printf 'off_heap_index=%s\n' "$OFF_HEAP_INDEX"
    fi
    printf 'registry_mirror=%s\n' "$REGISTRY_MIRROR"
    printf 'cip26_source_file=%s\n' "$OUT_DIR/cip26-source.properties"
    printf 'output_file_path=%s\n' "$cnt_file"
    printf 'exported_rows=%s\n' "$file_rows"
    printf 'exported_cip26_rows=%s\n' "$metadata_rows"
    printf 'expected_cnt_rows=%s\n' "$EXPECTED_CNT_ROWS"
    printf 'require_cip26_metadata=%s\n' "$REQUIRE_CIP26_METADATA"
    printf 'export_only=%s\n' "$EXPORT_ONLY"
    if [ "$mode" = "full-reload" ]; then
      printf 'clickhouse_stage_table=%s\n' "$STAGE"
      printf 'clickhouse_backup_table=%s\n' "$BACKUP"
      printf 'stage_rows=%s\n' "$stage_rows"
      printf 'stage_distinct_key_count=%s\n' "$stage_keys"
      printf 'stage_cip26_rows=%s\n' "$stage_cip26_rows"
      if [ -n "$PUBLIC_ROUTE_EVIDENCE_FILE" ]; then
        printf 'public_route_evidence_file=%s\n' "$PUBLIC_ROUTE_EVIDENCE_FILE"
      fi
      if [ -n "$CNT_LABEL_AUDIT_FILE" ]; then
        printf 'cnt_label_audit_file=%s\n' "$CNT_LABEL_AUDIT_FILE"
      fi
      if [ -n "$CNT_LABEL_AUDIT_JSON_FILE" ]; then
        printf 'cnt_label_audit_json_file=%s\n' "$CNT_LABEL_AUDIT_JSON_FILE"
      fi
    fi
  } >"$tmp"
  mv "$tmp" "$out"
}

write_success_provenance() {
  local mode="$1"
  write_cip26_source_provenance
  write_cnt_reload_evidence "$mode"
}

compute_cip26_mappings_sha256() {
  local mappings_dir="$1"
  node - "$mappings_dir" <<'NODE'
const fs = require("node:fs");
const crypto = require("node:crypto");
const path = require("node:path");

const root = process.argv[2];

function fail(message) {
  console.error(message);
  process.exit(1);
}

function relativeName(file) {
  return path.relative(root, file).split(path.sep).join("/");
}

function mappingFiles(dir) {
  const entries = fs.readdirSync(dir, { withFileTypes: true })
    .sort((a, b) => a.name.localeCompare(b.name));
  const files = [];
  for (const entry of entries) {
    const fullPath = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      files.push(...mappingFiles(fullPath));
    } else if (entry.isFile() && entry.name.endsWith(".json")) {
      files.push(fullPath);
    }
  }
  return files;
}

const files = mappingFiles(root);
if (files.length === 0) {
  fail(`registry mappings directory is empty: ${root}`);
}

const digest = crypto.createHash("sha256");
for (const file of files) {
  const rel = relativeName(file);
  const bytes = fs.readFileSync(file);
  digest.update(rel, "utf8");
  digest.update("\0");
  digest.update(bytes);
  digest.update("\0");
}
console.log(digest.digest("hex"));
NODE
}

validate_cip26_mirror_source() {
  local source_file="$REGISTRY_MIRROR/source.properties"
  [ -f "$source_file" ] || fail "missing CIP-26 registry source metadata: $source_file"

  local actual_count actual_sha256
  SOURCE_REPO="$(source_property "$source_file" repo || true)"
  SOURCE_REF="$(source_property "$source_file" ref || true)"
  SOURCE_COMMIT="$(source_property "$source_file" commit || true)"
  SOURCE_REFRESHED_AT="$(source_property "$source_file" refreshed_at || true)"
  SOURCE_MAPPING_COUNT="$(source_property "$source_file" mapping_count || true)"
  SOURCE_MAPPINGS_SHA256="$(source_property "$source_file" mappings_sha256 || true)"
  SOURCE_CIP26_DIR="$(source_property "$source_file" cip26_dir || true)"

  [ -n "$SOURCE_REPO" ] || fail "CIP-26 registry source metadata has no repo: $source_file"
  [ -n "$SOURCE_REF" ] || fail "CIP-26 registry source metadata has no ref: $source_file"
  [ -n "$SOURCE_REFRESHED_AT" ] || fail "CIP-26 registry source metadata has no refreshed_at: $source_file"
  [ -n "$SOURCE_COMMIT" ] || fail "CIP-26 registry source metadata has no commit: $source_file"
  case "$SOURCE_COMMIT" in
    *[!0-9a-f]*) fail "CIP-26 registry source metadata has invalid commit: $SOURCE_COMMIT" ;;
  esac
  [ "${#SOURCE_COMMIT}" -eq 40 ] || fail "CIP-26 registry source metadata has invalid commit: $SOURCE_COMMIT"
  case "$SOURCE_MAPPING_COUNT" in
    ""|*[!0-9]*) fail "CIP-26 registry source metadata has invalid mapping_count: ${SOURCE_MAPPING_COUNT:-<empty>}" ;;
    0) fail "CIP-26 registry source metadata has zero mapping_count: $source_file" ;;
  esac
  case "$SOURCE_MAPPINGS_SHA256" in
    ""|*[!0-9a-f]*) fail "CIP-26 registry source metadata has invalid mappings_sha256: ${SOURCE_MAPPINGS_SHA256:-<empty>}" ;;
  esac
  [ "${#SOURCE_MAPPINGS_SHA256}" -eq 64 ] \
    || fail "CIP-26 registry source metadata has invalid mappings_sha256: $SOURCE_MAPPINGS_SHA256"
  [ "$SOURCE_CIP26_DIR" = "$CIP26_MAPPINGS_DIR" ] \
    || fail "CIP-26 registry source metadata cip26_dir mismatch: recorded=${SOURCE_CIP26_DIR:-<empty>} expected=$CIP26_MAPPINGS_DIR"

  actual_count="$(find "$CIP26_MAPPINGS_DIR" -type f -name '*.json' | wc -l | tr -d ' ')"
  [ "$actual_count" = "$SOURCE_MAPPING_COUNT" ] \
    || fail "CIP-26 registry source metadata mapping_count mismatch: recorded=$SOURCE_MAPPING_COUNT actual=$actual_count"
  actual_sha256="$(compute_cip26_mappings_sha256 "$CIP26_MAPPINGS_DIR")"
  [ "$actual_sha256" = "$SOURCE_MAPPINGS_SHA256" ] \
    || fail "CIP-26 registry source metadata mappings_sha256 mismatch: recorded=$SOURCE_MAPPINGS_SHA256 actual=$actual_sha256"
}

if [ "$DRY_RUN" = "1" ]; then
  print_plan
  exit 0
fi

clear_success_provenance

if [ "$SKIP_REGISTRY_REFRESH" = "0" ]; then
  refresh_args=("$REGISTRY_MIRROR")
  [ -n "$REGISTRY_REPO" ] && refresh_args+=("--repo=$REGISTRY_REPO")
  [ -n "$REGISTRY_REF" ] && refresh_args+=("--ref=$REGISTRY_REF")
  "$ROOT/scripts/cip26-registry-refresh.sh" "${refresh_args[@]}"
fi

[ -d "$CIP26_MAPPINGS_DIR" ] || fail "missing CIP-26 mappings dir: $CIP26_MAPPINGS_DIR"
command -v node >/dev/null || fail "node is required for CIP-26 mirror validation"
validate_cip26_mirror_source
export_args=(
  "--network=$NETWORK"
  "--cnt-only"
)
if [ "$EXPORT_SOURCE" = "rocksdb" ]; then
  # RocksDB primary (ADR-0039): read the live serving node's store as a secondary follower — no
  # writer-lock contention, near-zero extra disk. Cap the block cache so the export never pressures
  # the node's heap on the shared indexer box.
  [ -d "$ROCKSDB_INDEX" ] || fail "missing rocksdb index dir: $ROCKSDB_INDEX"
  export BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB="$ROCKSDB_BLOCK_CACHE_MB"
  export_args+=(
    "--rocksdb-index=$ROCKSDB_INDEX"
    "--rocksdb-read-mode=$ROCKSDB_READ_MODE"
    "--rocksdb-secondary-dir=$ROCKSDB_SECONDARY_DIR"
  )
else
  # LSM fallback/oracle (ADR-0030): the 487 GB from-genesis off-heap index.
  [ -d "$OFF_HEAP_INDEX" ] || fail "missing off-heap index dir: $OFF_HEAP_INDEX"
  export_args+=("--off-heap-index=$OFF_HEAP_INDEX")
fi
export_args+=(
  "--cip26-dir=$CIP26_MAPPINGS_DIR"
  "--cnt-work-dir=$CNT_WORK_DIR"
  "--out-dir=$OUT_DIR"
)

if [ -n "${BEAN_INDEX_BIN:-}" ]; then
  BEAN_MAIN=com.zw3rk.bean.index.CntDexExportMain "$BEAN_INDEX_BIN" "${export_args[@]}"
else
  for arg in "${export_args[@]}"; do
    case "$arg" in
      *[[:space:]]*)
        fail "Gradle cntDexExport args cannot contain whitespace; set BEAN_INDEX_BIN for this path: $arg"
        ;;
    esac
  done
  gradle_arg_string="${export_args[*]}"
  nix develop -c gradle :bean-index:cntDexExport -PcntDexExportArgs="$gradle_arg_string"
fi

cnt_file="$OUT_DIR/cnt_asset.jsonl"
[ -f "$cnt_file" ] || fail "missing final CNT export: $cnt_file"

tmp_left="$(find "$OUT_DIR" -type f -name '*.tmp' -print -quit)"
[ -z "$tmp_left" ] || fail "partial tmp export left behind: $tmp_left"
for dex_file in \
  dex_pool_state.jsonl \
  dex_swap.jsonl \
  dex_orderbook_fill.jsonl \
  dex_pool_state.jsonl.tmp \
  dex_swap.jsonl.tmp \
  dex_orderbook_fill.jsonl.tmp; do
  [ ! -e "$OUT_DIR/$dex_file" ] || fail "--cnt-only export unexpectedly wrote $OUT_DIR/$dex_file"
done

command -v node >/dev/null || fail "node is required for CNT export JSON validation"
read -r file_rows metadata_rows < <(
  node - "$cnt_file" "$NETWORK" <<'NODE'
const fs = require("node:fs");
const file = process.argv[2];
const expectedNetwork = process.argv[3];
let rows = 0;
let metadata = 0;
for (const [index, line] of fs.readFileSync(file, "utf8").split(/\r?\n/).entries()) {
  if (line.trim().length === 0) continue;
  let row;
  try {
    row = JSON.parse(line);
  } catch (error) {
    console.error(`error: invalid CNT export JSON at line ${index + 1}: ${error.message}`);
    process.exit(1);
  }
  rows += 1;
  const rowNetwork = String(row?.network ?? "").trim();
  if (rowNetwork !== expectedNetwork) {
    console.error(
      `error: CNT export row ${index + 1} network ${JSON.stringify(rowNetwork)} differs from requested network ${JSON.stringify(expectedNetwork)}`,
    );
    process.exit(1);
  }
  const ticker = String(row?.ticker ?? "").trim();
  const name = String(row?.name ?? "").trim();
  const decimals = Number(row?.decimals ?? 0);
  if (ticker || name || decimals !== 0) metadata += 1;
}
console.log(`${rows} ${metadata}`);
NODE
)

[ "$file_rows" != "0" ] || fail "CNT export has zero rows: $cnt_file"
if [ -n "$EXPECTED_CNT_ROWS" ] && [ "$file_rows" != "$EXPECTED_CNT_ROWS" ]; then
  fail "CNT row count mismatch: file=$file_rows expected=$EXPECTED_CNT_ROWS"
fi
if [ "$REQUIRE_CIP26_METADATA" = "1" ] && [ "$metadata_rows" = "0" ]; then
  fail "CNT export has no CIP-26 metadata rows; refusing production reload"
fi

echo "✓ CNT export validated: rows=$file_rows cip26_rows=$metadata_rows out_dir=$OUT_DIR"

if [ "$EXPORT_ONLY" = "1" ]; then
  write_success_provenance "export-only"
  exit 0
fi

CH=(clickhouse-client "${CH_ARGS[@]}")
STAGE="sentry.cnt_asset_reload_${RUN_ID}_cip26"
BACKUP="sentry.cnt_asset_before_cip26_${RUN_ID}_cip26"

"${CH[@]}" --multiquery --query "
DROP TABLE IF EXISTS ${STAGE};
CREATE TABLE ${STAGE}
(
  network LowCardinality(String), policy_id String, asset_name String, fingerprint String,
  supply UInt256, holder_count UInt64, first_mint_slot UInt64,
  ticker String, decimals UInt32, name String, updated_at DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (network, policy_id, asset_name);
INSERT INTO ${STAGE}
SELECT * FROM sentry.cnt_asset FINAL WHERE network != '${NETWORK}';
"

"${CH[@]}" --input_format_defaults_for_omitted_fields=1 \
  --query "INSERT INTO ${STAGE} FORMAT JSONEachRow" < "$cnt_file"

read -r stage_rows stage_keys stage_cip26_rows < <(
  "${CH[@]}" --query "
SELECT count() AS rows,
       uniqExact(tuple(network, policy_id, asset_name)) AS keys,
       countIf(trim(ticker) != '' OR trim(name) != '' OR decimals != 0) AS cip26_rows
FROM ${STAGE} FINAL WHERE network='${NETWORK}'
FORMAT TSV"
)

core_mismatches="$("${CH[@]}" --query "
SELECT count()
FROM (SELECT * FROM sentry.cnt_asset FINAL WHERE network='${NETWORK}') o
INNER JOIN (SELECT * FROM ${STAGE} FINAL WHERE network='${NETWORK}') n
USING (network, policy_id, asset_name)
WHERE n.supply != o.supply OR n.holder_count != o.holder_count
   OR n.first_mint_slot != o.first_mint_slot
")"

[ "$stage_rows" = "$file_rows" ] || fail "stage row count mismatch: stage=$stage_rows file=$file_rows"
[ "$stage_keys" = "$file_rows" ] || fail "stage key count mismatch: keys=$stage_keys file=$file_rows"
if [ "$REQUIRE_CIP26_METADATA" = "1" ] && [ "$stage_cip26_rows" = "0" ]; then
  fail "stage has no CIP-26 metadata rows"
fi
[ "$core_mismatches" = "0" ] || fail "stage core field mismatches against current cnt_asset: $core_mismatches"

"${CH[@]}" --query "RENAME TABLE sentry.cnt_asset TO ${BACKUP}, ${STAGE} TO sentry.cnt_asset"

NETWORK="$NETWORK" CNTDEX="$OUT_DIR" REQUIRE_CIP26_METADATA="$REQUIRE_CIP26_METADATA" \
  "$ROOT/config/sentry-clickhouse/cnt-dex-verify.sh" -- "${CH_ARGS[@]}"

if [ "$SKIP_PUBLIC_EVIDENCE" = "0" ]; then
  PUBLIC_ROUTE_EVIDENCE_FILE="$OUT_DIR/public-route-evidence.txt"
  CNT_LABEL_AUDIT_FILE="$OUT_DIR/cnt-label-audit.txt"
  CNT_LABEL_AUDIT_JSON_FILE="$OUT_DIR/cnt-label-audit.json"
  "$ROOT/scripts/cip26-public-evidence.sh" --network="$NETWORK" --api-base="$PUBLIC_API_BASE" \
    | tee "$PUBLIC_ROUTE_EVIDENCE_FILE"
  "$ROOT/scripts/cnt-label-audit.sh" --network="$NETWORK" --api-base="$PUBLIC_API_BASE" \
    --out="$CNT_LABEL_AUDIT_JSON_FILE" \
    | tee "$CNT_LABEL_AUDIT_FILE"
fi

write_success_provenance "full-reload"

echo "✓ CIP-26 CNT reload complete: backup=${BACKUP}"
