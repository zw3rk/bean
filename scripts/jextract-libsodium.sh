#!/usr/bin/env bash
# Generate Java FFM bindings for the Cardano VRF libsodium fork. Used from M3
# (VRF leader election / block production); not required for M1 (talk & follow).
#
# Must run inside `nix develop` so $CARDANO_BEAN_LIBSODIUM and jextract resolve.
set -euo pipefail

out="${1:-crypto-ffi-sodium/build/generated/jextract}"
lib_dir="${CARDANO_BEAN_LIBSODIUM:?run inside 'nix develop'}"
# Headers live in libsodium-vrf's `dev` output. flake.nix exports the include
# dir as CARDANO_BEAN_LIBSODIUM_INCLUDE; fall back to a sibling include/ guess.
inc_dir="${CARDANO_BEAN_LIBSODIUM_INCLUDE:-${lib_dir%/lib}/include}"

if ! command -v jextract >/dev/null 2>&1; then
  echo "jextract not found — it is provided by the nix dev shell" >&2
  exit 1
fi

mkdir -p "$out"
jextract --output "$out" \
  --target-package com.zw3rk.bean.crypto.sodium \
  --include-dir "$inc_dir" \
  --library sodium \
  "$inc_dir/sodium.h"

echo "✓ FFM bindings generated in $out"
