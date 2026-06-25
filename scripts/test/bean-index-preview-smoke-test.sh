#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

hash_file() {
  sha256sum "$1" | awk '{print $1}'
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

echo "bean-index-preview-smoke public route generation ok"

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
projection.0.path=projections/handle.cbor
EOF
cp "$lsm/bean-index-lsm.properties" "$lsm/projections/bean-index-projections.properties"

OUT_DIR="$TMP/generation-pass" LSM_DIR="$lsm" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" inspect-generation >/dev/null
grep -F 'verdict=pass' "$TMP/generation-pass/generation/projection-consistency.properties" >/dev/null

printf 'corrupt\n' >"$lsm/projections/handle.cbor"
OUT_DIR="$TMP/generation-fail" LSM_DIR="$lsm" \
  "$ROOT/scripts/bean-index-preview-smoke.sh" inspect-generation >/dev/null
grep -F 'verdict=fail' "$TMP/generation-fail/generation/projection-consistency.properties" >/dev/null

evidence="$TMP/evidence-pass"
mkdir -p "$evidence"/{generation,lsm,snapshot,runtime,comparison,lsm-after,public,public-comparison}
cat >"$evidence/generation/manifest-evidence.properties" <<'EOF'
manifest.sha256=abc
tipSlot=100
tipHash=aa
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
cat >"$evidence/lsm/statuses.tsv" <<'EOF'
lsm-kupo-health	GET	200	http://127.0.0.1:1542/health
lsm-kupo-matches	GET	200	http://127.0.0.1:1542/matches
lsm-rich-cnt-tokens	GET	200	http://127.0.0.1:1543/cnt/tokens?limit=0
lsm-rich-dex-pools	GET	200	http://127.0.0.1:1543/dex/pools
lsm-utxorpc-readtip	POST	200	http://127.0.0.1:50151/utxorpc.v1alpha.sync.SyncService/ReadTip
lsm-ogmios-tip	POST	200	http://127.0.0.1:1537/
EOF
cat >"$evidence/snapshot/statuses.tsv" <<'EOF'
snapshot-kupo-health	GET	200	http://127.0.0.1:1642/health
EOF
cat >"$evidence/lsm/tip-vs-manifest.properties" <<'EOF'
verdict=pass
EOF
cat >"$evidence/lsm/dex-route-evidence.txt" <<'EOF'
verdict=pass
EOF
printf 'bean-index --backend=lsm\n' >"$evidence/runtime/lsm.command"
printf 'BEAN_JAVA_OPTS=-Xmx8g\n' >"$evidence/runtime/lsm.environment.properties"
printf 'bean-index --backend=snapshot\n' >"$evidence/runtime/snapshot.command"
printf 'BEAN_JAVA_OPTS=-Xmx8g\n' >"$evidence/runtime/snapshot.environment.properties"
cat >"$evidence/comparison/status-comparison.tsv" <<'EOF'
lsm-kupo-health	200	snapshot-kupo-health	200
EOF
cat >"$evidence/comparison/shape-comparison.tsv" <<'EOF'
lsm-kupo-health	shape-match
EOF
cat >"$evidence/comparison/count-comparison.tsv" <<'EOF'
lsm-kupo-health	n/a	snapshot-kupo-health	n/a
EOF
cat >"$evidence/comparison/comparison-verdict.properties" <<'EOF'
status.verdict=pass
shape.verdict=pass
count.verdict=pass
EOF
cat >"$evidence/restart-evidence.properties" <<'EOF'
rebuild_requested=false
manifest_same_after_restart=pass
projection_bundle_same_after_restart=pass
EOF
cat >"$evidence/lsm-after/statuses.tsv" <<'EOF'
lsm-after-kupo-health	GET	200	http://127.0.0.1:1542/health
EOF
cat >"$evidence/live-follow-evidence.properties" <<'EOF'
verdict=pass
EOF
printf 'block\n' >"$evidence/lsm-utxorpc-fetchblock.body"
cat >"$evidence/lsm-utxorpc-fetchblock.properties" <<'EOF'
verdict=pass
EOF
cat >"$evidence/rollback-evidence.properties" <<'EOF'
rollback_observed=pass
overlay_reverted=pass
projection_reverted=pass
EOF
cat >"$evidence/public/statuses.tsv" <<'EOF'
public-kupo-health	GET	200	https://preview.idx.kalxas.com/health
public-rich-cnt-tokens	GET	200	https://preview.idx.kalxas.com/rich/cnt/tokens?limit=0
public-rich-dex-pools	GET	200	https://preview.idx.kalxas.com/rich/dex/pools
public-ogmios-tip	POST	200	https://preview.idx.kalxas.com/ogmios
EOF
cat >"$evidence/public-comparison/public-verdict.properties" <<'EOF'
status.verdict=pass
shape.verdict=pass
count.verdict=pass
EOF
cat >"$evidence/port-overlap.properties" <<'EOF'
verdict=pass
EOF
cat >"$evidence/side-by-side.properties" <<'EOF'
verdict=pass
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

sed -i.bak 's/shape.verdict=pass/shape.verdict=fail/' "$evidence/comparison/comparison-verdict.properties"
if OUT_DIR="$evidence" ALLOW_OUTSIDE_LODE_REPORT=1 "$ROOT/scripts/bean-index-preview-smoke.sh" validate-evidence >/dev/null 2>&1; then
  echo "validate-evidence must fail when shape verdict fails" >&2
  exit 1
fi

echo "bean-index-preview-smoke evidence validation ok"
