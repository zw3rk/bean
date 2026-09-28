#!/usr/bin/env bash
# Fetch one Mithril ledger ancillary plus the immutable chunks that follow it.
#
# Public aggregator CDN only (the cloud_storage URL Mithril publishes). Preview's
# hostname cdn.aggregator.pre-release-preview.api.mithril.network resolves to GCS but
# presents a *.storage.googleapis.com certificate, so the fetch uses the bucket URL
# storage.googleapis.com/cdn.aggregator.<network-host>/… — the same pattern as
# scratchpad par-fetch.sh. Nothing else is contacted. No ssh.
#
# Preview epochs are 86400 slots and recent immutable files land about once an hour,
# so --chunks 42 from a snapshot is more than one epoch of settled blocks.
#
#   scripts/fetch-mithril-epoch.sh \
#     --network preview --epoch 1432 --immutable 28640 --chunks 42 \
#     --out /path/to/data
set -euo pipefail

network=preview
epoch=
immutable=
chunks=42
out=

usage() {
  echo "usage: $0 --network preview|preprod|mainnet --epoch N --immutable N --chunks N --out DIR" >&2
  exit 2
}

while [ $# -gt 0 ]; do
  case "$1" in
    --network) network=$2; shift 2 ;;
    --epoch) epoch=$2; shift 2 ;;
    --immutable) immutable=$2; shift 2 ;;
    --chunks) chunks=$2; shift 2 ;;
    --out) out=$2; shift 2 ;;
    *) usage ;;
  esac
done

if [ -z "${epoch}" ] || [ -z "${immutable}" ] || [ -z "${out}" ]; then
  usage
fi

case "$network" in
  preview) host=cdn.aggregator.pre-release-preview.api.mithril.network ;;
  preprod) host=cdn.aggregator.release-preprod.api.mithril.network ;;
  mainnet) host=cdn.aggregator.release-mainnet.api.mithril.network ;;
  *) echo "unknown network: $network" >&2; exit 2 ;;
esac

if ! command -v zstd >/dev/null 2>&1; then
  echo "zstd is required" >&2
  exit 2
fi

base="https://storage.googleapis.com/${host}/cardano-database"
mkdir -p "$out/ancillary" "$out/immutable"
cd "$out"

anc="ancillary/${network}-e${epoch}-i${immutable}.ancillary.tar.zst"
if [ ! -f "$anc" ]; then
  echo "fetch $anc"
  curl -fL --retry 3 --retry-delay 2 --max-time 600 -o "$anc.partial" \
    "$base/ancillary/${network}-e${epoch}-i${immutable}.ancillary.tar.zst"
  mv "$anc.partial" "$anc"
fi
if ! find ancillary -name state -type f ! -name '*.tar.zst' | grep -q .; then
  echo "extract ancillary"
  zstd -dc "$anc" | tar -x -C ancillary
fi

# Chunk archives contain a top-level immutable/ directory. Flatten to <out>/immutable/NNNNN.chunk.
last=$((immutable + chunks - 1))
echo "fetch immutable ${immutable}..${last}"
for n in $(seq "$immutable" "$last"); do
  f=$(printf "%05d" "$n")
  if [ -f "immutable/${f}.chunk" ]; then
    continue
  fi
  tmp="immutable/${n}.tar.zst"
  stage="immutable/.stage-${n}"
  rm -rf "$stage"
  mkdir -p "$stage"
  curl -fL --retry 3 --retry-delay 2 --max-time 300 -o "$tmp" \
    "$base/immutable/${f}.tar.zst"
  zstd -dc "$tmp" | tar -x -C "$stage"
  find "$stage" -name '*.chunk' -o -name '*.primary' -o -name '*.secondary' | while read -r extracted; do
    mv "$extracted" "immutable/$(basename "$extracted")"
  done
  rm -rf "$stage" "$tmp"
done

python3 - << PY
import os
root = "${out}"
total = 0
files = 0
for dirpath, _, names in os.walk(root):
    for name in names:
        p = os.path.join(dirpath, name)
        if os.path.isfile(p):
            total += os.path.getsize(p)
            files += 1
print(f"bytes {total} files {files} root {root}")
PY
