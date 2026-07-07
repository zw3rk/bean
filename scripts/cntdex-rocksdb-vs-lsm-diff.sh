#!/usr/bin/env bash
# On-demand tip-aligned RocksDB-vs-LSM CNT/DEX export consistency check (ADR-0039 §5.2, B3 option
# (a)). Given a FROZEN RocksDB checkpoint dir (created by the node-side trigger,
# POST /admin/rocksdb/checkpoint) and the from-genesis LSM dir at the SAME tip, it runs the export
# against each store, sorts every emitted table by its key, and diffs them byte-for-byte — with a
# settled-vs-tail breakdown for any RocksDB-only cnt_asset rows.
#
# This is a CONSISTENCY check, not a correctness proof: both stores are our own implementations, so
# byte-identity confirms the two backends agree — it does not by itself prove either is right. The
# correctness anchors are the synthetic RocksDbVsLsmCntExportTest (hand-computable ground truth) and
# a node self-check / external oracle (Koios, cardanoscan) to adjudicate any real divergence.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() {
  cat >&2 <<'EOF'
usage: scripts/cntdex-rocksdb-vs-lsm-diff.sh [options]

Runs the CNT export against a frozen RocksDB checkpoint AND the LSM at the same tip, then diffs the
emitted JSONEachRow tables (sorted by key). Reports per-table divergence; for cnt_asset it splits any
RocksDB-only rows into SETTLED (first_mint_slot <= --lsm-tip-slot: a real divergence) vs TAIL
(first_mint_slot > tip: benign catch-up delta) when --lsm-tip-slot is given.

Required:
  --network=<net>              Network (e.g. mainnet, preview, preprod)
  --checkpoint-dir=<dir>       Frozen RocksDB Checkpoint dir (opened read-only)
  --off-heap-index=<dir>       LSM index dir at the same tip (the correctness oracle)

Options:
  --cip26-dir=<dir>            CIP-26 registry mappings dir (else ticker/name/decimals degrade)
  --out-dir=<dir>              Work/output root (default: mktemp under $TMPDIR)
  --token-metadata             Also export + diff cnt_asset_metadata
  --lsm-tip-slot=<slot>        LSM build-tip slot, for the cnt_asset settled-vs-tail breakdown
  --block-cache-mb=<n>         RocksDB read block cache MB (default: 256)
  --dry-run                    Print the planned exports and exit
  -h, --help                   Show this help

Environment:
  BEAN_INDEX_BIN               Optional installed bean-index launcher; else uses Gradle.

Example:
  scripts/cntdex-rocksdb-vs-lsm-diff.sh \
    --network=mainnet \
    --checkpoint-dir=/srv/bean-index/scratch/checkpoint-slot123-... \
    --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
    --cip26-dir=/srv/bean-index/cip26-registry/mappings \
    --lsm-tip-slot=123456789
EOF
}

fail() {
  echo "error: $*" >&2
  exit 1
}

NETWORK=""
CHECKPOINT_DIR=""
OFF_HEAP_INDEX=""
CIP26_DIR=""
OUT_DIR=""
TOKEN_METADATA=0
LSM_TIP_SLOT=""
BLOCK_CACHE_MB="256"
DRY_RUN=0

for arg in "$@"; do
  case "$arg" in
    --network=*) NETWORK="${arg#*=}" ;;
    --checkpoint-dir=*) CHECKPOINT_DIR="${arg#*=}" ;;
    --off-heap-index=*) OFF_HEAP_INDEX="${arg#*=}" ;;
    --cip26-dir=*) CIP26_DIR="${arg#*=}" ;;
    --out-dir=*) OUT_DIR="${arg#*=}" ;;
    --token-metadata) TOKEN_METADATA=1 ;;
    --lsm-tip-slot=*) LSM_TIP_SLOT="${arg#*=}" ;;
    --block-cache-mb=*) BLOCK_CACHE_MB="${arg#*=}" ;;
    --dry-run) DRY_RUN=1 ;;
    -h | --help)
      usage
      exit 0
      ;;
    *) fail "unknown argument: $arg (see --help)" ;;
  esac
done

[ -n "$NETWORK" ] || fail "missing --network=<net>"
[ -n "$CHECKPOINT_DIR" ] || fail "missing --checkpoint-dir=<dir>"
[ -n "$OFF_HEAP_INDEX" ] || fail "missing --off-heap-index=<dir>"
[ -d "$CHECKPOINT_DIR" ] || fail "checkpoint dir does not exist: $CHECKPOINT_DIR"
[ -d "$OFF_HEAP_INDEX" ] || fail "off-heap (LSM) index dir does not exist: $OFF_HEAP_INDEX"

if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$(mktemp -d "${TMPDIR:-/tmp}/cntdex-rocks-vs-lsm-XXXXXX")"
fi
ROCKS_OUT="$OUT_DIR/rocks"
LSM_OUT="$OUT_DIR/lsm"
mkdir -p "$ROCKS_OUT" "$LSM_OUT"

# Assemble the common CNT-only export flags; add metadata when requested.
common_args=("--network=$NETWORK" "--cnt-only")
[ -n "$CIP26_DIR" ] && common_args+=("--cip26-dir=$CIP26_DIR")
[ "$TOKEN_METADATA" -eq 1 ] && common_args+=("--token-metadata")

rocks_args=("${common_args[@]}"
  "--rocksdb-read-mode=checkpoint"
  "--rocksdb-checkpoint-dir=$CHECKPOINT_DIR"
  "--out-dir=$ROCKS_OUT")
lsm_args=("${common_args[@]}"
  "--off-heap-index=$OFF_HEAP_INDEX"
  "--out-dir=$LSM_OUT")

run_export() {
  # $1..: CntDexExportMain args
  if [ -n "${BEAN_INDEX_BIN:-}" ]; then
    BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB="$BLOCK_CACHE_MB" \
      BEAN_MAIN=com.zw3rk.bean.index.CntDexExportMain "$BEAN_INDEX_BIN" "$@"
  else
    for a in "$@"; do
      case "$a" in
        *[[:space:]]*) fail "Gradle export args cannot contain whitespace; set BEAN_INDEX_BIN: $a" ;;
      esac
    done
    BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB="$BLOCK_CACHE_MB" \
      nix develop -c gradle :bean-index:cntDexExport -PcntDexExportArgs="$*" --console=plain
  fi
}

if [ "$DRY_RUN" -eq 1 ]; then
  echo "[diff] would run RocksDB checkpoint export: ${rocks_args[*]}"
  echo "[diff] would run LSM oracle export:         ${lsm_args[*]}"
  echo "[diff] out-dir: $OUT_DIR"
  exit 0
fi

echo "[diff] RocksDB checkpoint export → $ROCKS_OUT"
(cd "$ROOT" && run_export "${rocks_args[@]}")
echo "[diff] LSM oracle export → $LSM_OUT"
(cd "$ROOT" && run_export "${lsm_args[@]}")

# Diff every JSONL table emitted on BOTH sides, sorted by key (whole-line sort is deterministic and
# key-complete for JSONEachRow). cnt_asset gets the settled-vs-tail breakdown.
tables=("cnt_asset")
[ "$TOKEN_METADATA" -eq 1 ] && tables+=("cnt_asset_metadata")

overall_diverged=0
for table in "${tables[@]}"; do
  rocks_file="$ROCKS_OUT/$table.jsonl"
  lsm_file="$LSM_OUT/$table.jsonl"
  if [ ! -f "$rocks_file" ] || [ ! -f "$lsm_file" ]; then
    echo "[diff] $table: SKIP (missing on one side: rocks=$([ -f "$rocks_file" ] && echo yes || echo no) lsm=$([ -f "$lsm_file" ] && echo yes || echo no))"
    continue
  fi
  rocks_sorted="$OUT_DIR/$table.rocks.sorted"
  lsm_sorted="$OUT_DIR/$table.lsm.sorted"
  LC_ALL=C sort "$rocks_file" >"$rocks_sorted"
  LC_ALL=C sort "$lsm_file" >"$lsm_sorted"

  rocks_n="$(wc -l <"$rocks_sorted" | tr -d ' ')"
  lsm_n="$(wc -l <"$lsm_sorted" | tr -d ' ')"

  if diff -q "$rocks_sorted" "$lsm_sorted" >/dev/null; then
    echo "[diff] $table: IDENTICAL ($rocks_n rows)"
    continue
  fi

  overall_diverged=1
  # Rows only on the RocksDB side (candidate divergences or benign tail) and only on the LSM side.
  rocks_only="$OUT_DIR/$table.rocks-only"
  lsm_only="$OUT_DIR/$table.lsm-only"
  LC_ALL=C comm -23 "$rocks_sorted" "$lsm_sorted" >"$rocks_only"
  LC_ALL=C comm -13 "$rocks_sorted" "$lsm_sorted" >"$lsm_only"
  rocks_only_n="$(wc -l <"$rocks_only" | tr -d ' ')"
  lsm_only_n="$(wc -l <"$lsm_only" | tr -d ' ')"
  echo "[diff] $table: DIVERGED (rocks=$rocks_n lsm=$lsm_n; rocks-only=$rocks_only_n lsm-only=$lsm_only_n)"
  echo "[diff]   rocks-only rows: $rocks_only"
  echo "[diff]   lsm-only rows:   $lsm_only"

  if [ "$table" = "cnt_asset" ] && [ -n "$LSM_TIP_SLOT" ] && [ "$rocks_only_n" -gt 0 ]; then
    # Settled (first_mint_slot <= tip) rocks-only rows are REAL divergences; tail (> tip) rows are
    # benign catch-up delta the checkpoint may carry if it froze slightly ahead of the LSM tip.
    settled=0
    tail=0
    while IFS= read -r line; do
      slot="$(printf '%s\n' "$line" | grep -oE '"first_mint_slot":[0-9]+' | head -n1 | grep -oE '[0-9]+' || true)"
      if [ -z "$slot" ]; then
        settled=$((settled + 1)) # no slot ⇒ treat conservatively as a real divergence
      elif [ "$slot" -le "$LSM_TIP_SLOT" ]; then
        settled=$((settled + 1))
      else
        tail=$((tail + 1))
      fi
    done <"$rocks_only"
    echo "[diff]   cnt_asset rocks-only breakdown: SETTLED(<=tip)=$settled (REAL divergence) TAIL(>tip)=$tail (benign catch-up)"
    if [ "$settled" -eq 0 ] && [ "$lsm_only_n" -eq 0 ]; then
      echo "[diff]   cnt_asset: settled subset is byte-identical (only tail catch-up rows differ) — CONSISTENT"
      overall_diverged=0
    fi
  fi
done

echo "[diff] out-dir: $OUT_DIR"
if [ "$overall_diverged" -ne 0 ]; then
  echo "[diff] RESULT: DIVERGENCE (inspect the *-only files above; adjudicate settled divergences with a node self-check / Koios / cardanoscan)"
  exit 1
fi
echo "[diff] RESULT: CONSISTENT (RocksDB checkpoint == LSM oracle at this tip)"
