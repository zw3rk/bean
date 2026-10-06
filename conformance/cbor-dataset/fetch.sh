#!/usr/bin/env bash
# Fetch (or verify) the pinned CBOR conformance dataset. NETWORK, and only when run explicitly:
# `make cbor-dataset-fetch`. Nothing in `gradle test`, `make check` or `make policy-check` calls it.
#
#   fetch.sh            fetch the pinned commit into the cache, then verify it
#   fetch.sh --verify   no network: check the cache is exactly the pinned commit, untouched
#
# Verification is by git's own object ids. `git fetch <url> <full sha>` asks for exactly that commit;
# a git commit id is the SHA-1 of the commit object, which names its tree, which names every blob,
# so a corpus that checks out to the pinned id and whose working tree is clean IS the pinned
# content (barring a SHA-1 collision, which GitHub's collision-detecting SHA-1 refuses). That is
# the same assurance as a pinned SHA-256 of an archive, without a second pin to keep in step. With
# transfer.fsckObjects the received objects are also checked for well-formedness.
#
# The corpus has no licence file, so it lives only in the gitignored cache (default
# .cache/cbor-dataset) and is never copied into the repository.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
pin=$(tr -d '[:space:]' < "$here/pin")
cache=${CBOR_DATASET_DIR:-$repo/.cache/cbor-dataset}
url=${CBOR_DATASET_URL:-https://github.com/r2rationality/cardano-cbor-dataset.git}

if ! [[ "$pin" =~ ^[0-9a-f]{40}$ ]]; then
  echo "cbor-dataset: $here/pin must hold one full 40-hex commit id, got: $pin" >&2
  exit 2
fi

verify() {
  if [ ! -d "$cache/.git" ] || [ ! -f "$cache/.verified-commit" ]; then
    echo "cbor-dataset: no fetched corpus at $cache; run \`make cbor-dataset-fetch\` (the check never fetches)" >&2
    return 1
  fi
  local head
  head=$(git -C "$cache" rev-parse HEAD 2>/dev/null || true)
  if [ "$head" != "$pin" ] || [ "$(tr -d '[:space:]' < "$cache/.verified-commit")" != "$pin" ]; then
    echo "cbor-dataset: the cache at $cache is at ${head:-nothing}, the pin is $pin; run \`make cbor-dataset-fetch\`" >&2
    return 1
  fi
  if [ -n "$(git -C "$cache" status --porcelain --untracked-files=all)" ]; then
    echo "cbor-dataset: the cache at $cache differs from commit $pin; run \`make cbor-dataset-fetch\`" >&2
    return 1
  fi
  for d in dataset/conway dataset/dijkstra normalization-vectors; do
    if [ ! -d "$cache/$d" ]; then
      echo "cbor-dataset: $cache/$d is missing; run \`make cbor-dataset-fetch\`" >&2
      return 1
    fi
  done
}

if [ "${1:-}" = "--verify" ]; then
  verify
  echo "cbor-dataset: cache verified at $pin"
  exit 0
fi

# The fetch replaces the cache, so it must be a cache this script made: absent, empty, or holding
# .verified-commit. A user-supplied CBOR_DATASET_DIR that is anything else (an existing clone, a
# home directory) is refused, never deleted.
if [ -e "$cache" ] && [ ! -f "$cache/.verified-commit" ] \
  && [ -n "$(ls -A "$cache" 2>/dev/null || echo unreadable)" ]; then
  echo "cbor-dataset: refusing to replace $cache: it is not empty and holds no .verified-commit, so it is not a cache this script created" >&2
  exit 2
fi
echo "cbor-dataset: fetching $pin from $url into $cache"
rm -rf "$cache"
mkdir -p "$cache"
git -C "$cache" init -q
git -C "$cache" config transfer.fsckObjects true
git -C "$cache" fetch -q --depth 1 "$url" "$pin"
got=$(git -C "$cache" rev-parse FETCH_HEAD)
if [ "$got" != "$pin" ]; then
  echo "cbor-dataset: fetched $got, expected the pin $pin; refusing" >&2
  rm -rf "$cache"
  exit 1
fi
git -C "$cache" -c advice.detachedHead=false checkout -q --detach "$pin"
printf '%s\n' "$pin" > "$cache/.verified-commit"
printf '.verified-commit\n' >> "$cache/.git/info/exclude"
verify
echo "cbor-dataset: fetched and verified $pin"
