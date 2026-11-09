#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# Fetch (or verify) every pinned NDC input. NETWORK, and only when run explicitly: `make ndc-fetch`.
# No other ndc-* target, and nothing in `make check`, touches the network.
#
#   fetch.sh            fetch all pins into the gitignored cache, then verify them
#   fetch.sh --verify   no network: check the cache holds exactly the pins
#
# Git sources are verified by commit id plus a clean checkout (the same argument as
# conformance/cbor-dataset/fetch.sh); the turbo tarball by SHA-256. The CBOR dataset reuses
# conformance/cbor-dataset/fetch.sh and its own pin.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
# shellcheck source=/dev/null
. "$here/pins.env"
cache=${NDC_CACHE_DIR:-$repo/.cache/ndc}

die() { echo "ndc-fetch: $*" >&2; exit 1; }

verify_git() { # name dir pin
  local name=$1 dir=$2 pin=$3 head
  [ -d "$dir/.git" ] && [ -f "$dir/.verified-commit" ] \
    || die "no fetched $name at $dir; run \`make ndc-fetch\` (no other target fetches)"
  head=$(git -C "$dir" rev-parse HEAD 2>/dev/null || true)
  [ "$head" = "$pin" ] && [ "$(tr -d '[:space:]' < "$dir/.verified-commit")" = "$pin" ] \
    || die "$name at $dir is at ${head:-nothing}, the pin is $pin; run \`make ndc-fetch\`"
  [ -z "$(git -C "$dir" status --porcelain --untracked-files=all)" ] \
    || die "$name at $dir differs from commit $pin; run \`make ndc-fetch\`"
}

ndc_zstd() {
  local bin
  if command -v zstd >/dev/null 2>&1; then
    bin=zstd
  else
    bin=$(cd "$repo" && nix develop -c sh -c 'command -v zstd' 2>/dev/null | tail -1)
    [ -x "$bin" ] || die "no zstd on PATH or in the dev shell"
  fi
  "$bin" "$@"
}

verify_uplc() {
  local d=$cache/uplc-conformance f=$cache/uplc-conformance/uplc-conformance.tar.zst
  [ -f "$f" ] && [ -d "$d/cost-models" ] || die "no uplc-conformance corpus at $d; run \`make ndc-fetch\`"
  [ -f "$d/.verified-sha256" ] \
    && [ "$(tr -d '[:space:]' < "$d/.verified-sha256")" = "$UPLC_SHA256" ] \
    || die "uplc-conformance corpus at $d is not verified against the pin; run \`make ndc-fetch\`"
}

verify_turbo() {
  local f=$cache/turbo/turbo.tar.zst
  [ -f "$f" ] || die "no turbo corpus at $f; run \`make ndc-fetch\`"
  [ -f "$cache/turbo/.verified-sha256" ] \
    && [ "$(tr -d '[:space:]' < "$cache/turbo/.verified-sha256")" = "$TURBO_SHA256" ] \
    || die "turbo corpus at $f is not verified against the pin; run \`make ndc-fetch\`"
}

verify_all() {
  "$repo/conformance/cbor-dataset/fetch.sh" --verify >/dev/null
  verify_git pragma "$cache/pragma" "$PRAGMA_PIN"
  verify_git amaru-common "$cache/amaru-common" "$AMARU_SCENARIOS_PIN"
  verify_uplc
  if [ "${NDC_SKIP_TURBO:-0}" != 1 ]; then verify_turbo; fi
}

# A cache directory is replaced only when this script made it (absent, empty, or marked).
guard() { # dir marker
  if [ -e "$1" ] && [ ! -f "$1/$2" ] && [ -n "$(ls -A "$1" 2>/dev/null || echo unreadable)" ]; then
    die "refusing to replace $1: not empty and holds no $2, so this script did not create it"
  fi
}

fetch_git() { # name dir url pin [sparse paths...]
  local name=$1 dir=$2 url=$3 pin=$4; shift 4
  [[ "$pin" =~ ^[0-9a-f]{40}$ ]] || die "$name pin must be one full 40-hex commit id, got: $pin"
  guard "$dir" .verified-commit
  echo "ndc-fetch: fetching $name $pin from $url"
  rm -rf "$dir"; mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" config transfer.fsckObjects true
  if [ $# -gt 0 ]; then
    git -C "$dir" fetch -q --depth 1 --filter=blob:none "$url" "$pin"
    git -C "$dir" sparse-checkout set --no-cone "$@"
  else
    git -C "$dir" fetch -q --depth 1 "$url" "$pin"
  fi
  [ "$(git -C "$dir" rev-parse FETCH_HEAD)" = "$pin" ] || { rm -rf "$dir"; die "$name: fetched commit is not the pin $pin"; }
  git -C "$dir" -c advice.detachedHead=false checkout -q --detach "$pin"
  printf '%s\n' "$pin" > "$dir/.verified-commit"
  printf '.verified-commit\n' >> "$dir/.git/info/exclude"
  verify_git "$name" "$dir" "$pin"
}

fetch_uplc() {
  local d=$cache/uplc-conformance f=$cache/uplc-conformance/uplc-conformance.tar.zst got
  guard "$d" .verified-sha256
  mkdir -p "$d"
  if [ -f "$f" ] && [ "$(shasum -a 256 "$f" | cut -d' ' -f1)" = "$UPLC_SHA256" ]; then
    echo "ndc-fetch: uplc-conformance tarball already present"
  else
    echo "ndc-fetch: fetching the uplc-conformance corpus from $UPLC_URL"
    rm -rf "$d"; mkdir -p "$d"
    curl -sS -fL --retry 3 -o "$f.part" "$UPLC_URL"
    mv "$f.part" "$f"
  fi
  got=$(shasum -a 256 "$f" | cut -d' ' -f1)
  [ "$got" = "$UPLC_SHA256" ] || { rm -f "$f"; die "uplc-conformance corpus sha256 $got, pin $UPLC_SHA256"; }
  if [ ! -d "$d/cost-models" ]; then
    ndc_zstd -dc "$f" | tar -C "$d" -xf -
  fi
  printf '%s\n' "$UPLC_SHA256" > "$d/.verified-sha256"
}

fetch_turbo() {
  local d=$cache/turbo f=$cache/turbo/turbo.tar.zst got
  guard "$d" .verified-sha256
  mkdir -p "$d"
  if [ -f "$f" ] && [ "$(shasum -a 256 "$f" | cut -d' ' -f1)" = "$TURBO_SHA256" ]; then
    echo "ndc-fetch: turbo corpus already present"
  else
    echo "ndc-fetch: fetching the turbo corpus from $TURBO_URL"
    rm -f "$f" "$d/turbo.tar.xz" "$d/.verified-sha256"
    curl -sS -fL --retry 3 -o "$f.part" "$TURBO_URL"
    mv "$f.part" "$f"
  fi
  got=$(shasum -a 256 "$f" | cut -d' ' -f1)
  [ "$got" = "$TURBO_SHA256" ] || { rm -f "$f"; die "turbo corpus sha256 $got, pin $TURBO_SHA256"; }
  printf '%s\n' "$TURBO_SHA256" > "$d/.verified-sha256"
}

if [ "${1:-}" = "--verify" ]; then
  verify_all
  echo "ndc-fetch: cache verified (pragma $PRAGMA_PIN, amaru-common $AMARU_SCENARIOS_PIN, uplc ${UPLC_SHA256:0:12}, turbo ${TURBO_SHA256:0:12})"
  exit 0
fi

# Idempotent: a source already verified at its pin is not fetched again.
"$repo/conformance/cbor-dataset/fetch.sh" --verify >/dev/null 2>&1 || "$repo/conformance/cbor-dataset/fetch.sh"
( verify_git pragma "$cache/pragma" "$PRAGMA_PIN" ) 2>/dev/null \
  || fetch_git pragma "$cache/pragma" "$PRAGMA_URL" "$PRAGMA_PIN"
( verify_git amaru-common "$cache/amaru-common" "$AMARU_SCENARIOS_PIN" ) 2>/dev/null \
  || fetch_git amaru-common "$cache/amaru-common" "$AMARU_URL" "$AMARU_SCENARIOS_PIN" \
    crates/amaru-ledger/tests/data/transaction/common/
( verify_uplc ) 2>/dev/null || fetch_uplc
if [ "${NDC_SKIP_TURBO:-0}" != 1 ]; then fetch_turbo; fi
verify_all
echo "ndc-fetch: fetched and verified every pin"
