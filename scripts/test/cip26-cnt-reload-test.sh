#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

make_repo() {
  local repo="$1"
  mkdir -p "$repo/mappings"
  printf '{"subject":"abcd","ticker":{"value":"ABCD"}}\n' >"$repo/mappings/abcd.json"
  git -C "$repo" init --quiet
  git -C "$repo" config user.email test@example.invalid
  git -C "$repo" config user.name test
  git -C "$repo" add mappings/abcd.json
  git -C "$repo" commit --quiet -m init
}

fake_bin="$TMP/fake-bean-index"
cat >"$fake_bin" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
out=""
mode="${FAKE_EXPORT_MODE:-metadata}"
for arg in "$@"; do
  case "$arg" in
    --out-dir=*) out="${arg#--out-dir=}" ;;
    --cnt-only|--network=*|--off-heap-index=*|--cip26-dir=*|--cnt-work-dir=*) ;;
    *) echo "unexpected arg: $arg" >&2; exit 2 ;;
  esac
done
[ -n "$out" ] || { echo "missing out dir" >&2; exit 2; }
mkdir -p "$out"
case "$mode" in
  metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    ;;
  no_metadata)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"","decimals":0,"name":""}\n' >"$out/cnt_asset.jsonl"
    ;;
  dex_file)
    printf '{"network":"mainnet","policy_id":"aa","asset_name":"bb","fingerprint":"asset1x","supply":1,"holder_count":1,"first_mint_slot":1,"ticker":"ABCD","decimals":0,"name":"ABCD Token"}\n' >"$out/cnt_asset.jsonl"
    printf 'bad\n' >"$out/dex_swap.jsonl"
    ;;
  *) echo "bad fake mode: $mode" >&2; exit 2 ;;
esac
EOF
chmod +x "$fake_bin"

repo="$TMP/registry"
make_repo "$repo"
off_heap="$TMP/offheap"
mkdir -p "$off_heap"

BEAN_INDEX_BIN="$fake_bin" \
EXPECTED_CNT_ROWS=1 \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
  --network=mainnet \
  --registry-mirror="$TMP/mirror" \
  --registry-repo="file://$repo" \
  --registry-ref=HEAD \
  --off-heap-index="$off_heap" \
  --out-dir="$TMP/out-good" \
  --run-id=test_run \
  --export-only >"$TMP/good.out"

grep -F 'CNT export validated: rows=1 cip26_rows=1' "$TMP/good.out" >/dev/null
test -f "$TMP/mirror/source.properties"
test -f "$TMP/out-good/cnt_asset.jsonl"
test ! -e "$TMP/out-good/dex_swap.jsonl"

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=no_metadata \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-no-metadata" \
    --run-id=test_no_metadata \
    --export-only >/dev/null 2>&1; then
  echo "expected no-metadata export to fail" >&2
  exit 1
fi

if BEAN_INDEX_BIN="$fake_bin" FAKE_EXPORT_MODE=dex_file \
  "$ROOT/scripts/cip26-cnt-reload.sh" \
    --network=mainnet \
    --registry-mirror="$TMP/mirror" \
    --skip-registry-refresh \
    --off-heap-index="$off_heap" \
    --out-dir="$TMP/out-dex-file" \
    --run-id=test_dex_file \
    --export-only >/dev/null 2>&1; then
  echo "expected cnt-only export with dex file to fail" >&2
  exit 1
fi

if "$ROOT/scripts/cip26-cnt-reload.sh" --network='mainnet;drop' --dry-run >/dev/null 2>&1; then
  echo "expected bad network to fail" >&2
  exit 1
fi

echo "✓ cip26-cnt-reload smoke"
