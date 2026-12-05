#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Postprocess the linux-aarch64 portable natives (the output of
# scripts/build-portable-natives.sh --platform linux-aarch64): report the maximum
# GLIBC symbol version and any RPATH/RUNPATH on every shared library, drop the
# (R)PATH with patchelf, and fail closed when the GLIBC floor exceeds the
# baseline every supported host provides (ubuntu-22.04, glibc 2.35).
#
# The Nix aarch64-linux builder carries glibc 2.42, so a native gcc build there
# would ship libraries a 2.35 host cannot load. The linux-aarch64 derivation
# (nix/linux-aarch64-portable-natives.nix) therefore compiles with
# zig cc -target aarch64-linux-gnu.2.35 instead; this script is the gate that
# proves the floor held. It runs both inside that derivation and standalone on
# any Linux aarch64 host with binutils (readelf) and patchelf on PATH.
#
# usage: scripts/postprocess-linux-aarch64.sh <lib-native-dir> [--max-glibc 2.35]
set -euo pipefail

LIBDIR=
MAX_GLIBC=2.35

while (($#)); do
  case "$1" in
    --max-glibc) shift; MAX_GLIBC=${1-} ;;
    -h|--help)
      printf '%s\n' 'usage: scripts/postprocess-linux-aarch64.sh <lib-native-dir> [--max-glibc 2.35]'
      exit 0
      ;;
    -*) printf '✗ unknown argument: %s\n' "$1" >&2; exit 2 ;;
    *) [[ -z "$LIBDIR" ]] || { printf '✗ only one directory\n' >&2; exit 2; }; LIBDIR=$1 ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -n "$LIBDIR" ]] || fail "a lib-native directory is required"
[[ -d "$LIBDIR" ]] || fail "not a directory: $LIBDIR"
for tool in readelf patchelf; do
  command -v "$tool" >/dev/null 2>&1 || fail "required tool not found: $tool"
done

vercmp() {
  # vercmp A B: exit 0 iff version A is newer than version B (both NUM.NUM).
  local a_major=${1%%.*} a_minor=${1#*.} b_major=${2%%.*} b_minor=${2#*.}
  ((a_major > b_major || (a_major == b_major && a_minor > b_minor)))
}

problems=0
shopt -s nullglob
# Every shared object, including the versioned names the build stages as
# byte-identical copies (libsodium.so.23, libsecp256k1.so.2, …): an early
# version of this script globbed only *.so and let the copies keep a RUNPATH.
libs=("$LIBDIR"/lib*.so*)
(( ${#libs[@]} > 0 )) || fail "no shared libraries in $LIBDIR"

for lib in "${libs[@]}"; do
  [[ -f "$lib" && ! -L "$lib" ]] || fail "$lib: the distribution forbids symlinks"
  name=${lib##*/}
  # Any RPATH/RUNPATH must go: the launcher loads every library by absolute
  # path, so a search path can only pin a stale builder directory.
  # patchelf leaves the dead .dynstr bytes behind, so the byte scan below is
  # the real gate: the derivation suppresses Nix rpaths at link time, and
  # only libtool's build-tree rpath should ever reach this point.
  rpath=$(readelf -d "$lib" | awk '$2 ~ /\(RPATH|RUNPATH\)/ { print substr($0, index($0, "[")) }' || true)
  if [[ -n "$rpath" ]]; then
    printf '→ %s: removing RPATH/RUNPATH %s\n' "$name" "$rpath"
    patchelf --remove-rpath "$lib" 2>/dev/null || true
    rpath=$(readelf -d "$lib" | awk '$2 ~ /\(RPATH|RUNPATH\)/ { print substr($0, index($0, "[")) }' || true)
    if [[ -n "$rpath" ]]; then
      printf '✗ %s: RPATH/RUNPATH survived patchelf: %s\n' "$name" "$rpath" >&2
      problems=$((problems + 1))
    fi
  fi
  if grep -a -q /nix/store "$lib"; then
    printf '✗ %s: contains a /nix/store byte string (patchelf cannot expunge dead strings; suppress the rpath at link time)\n' "$name" >&2
    problems=$((problems + 1))
  fi
  # Maximum GLIBC_x.y symbol version the library needs at load time.
  top=
  while IFS= read -r version; do
    version=${version#GLIBC_}
    [[ "$version" =~ ^[0-9]+\.[0-9]+$ ]] || continue
    if [[ -z "$top" ]] || vercmp "$version" "$top"; then
      top=$version
    fi
  done < <(readelf -V "$lib" 2>/dev/null | grep -o 'GLIBC_[0-9][0-9.]*' | sort -u || true)
  needed=$(readelf -d "$lib" | awk '$2 == "(NEEDED)" { print substr($0, index($0, "[")) }' | tr '\n' ' ' || true)
  printf '  ELF %s: needed=%s glibc>=%s rpath=%s\n' \
    "$name" "${needed% }" "${top:-none}" "${rpath:-none}"
  if [[ -n "$top" ]] && vercmp "$top" "$MAX_GLIBC"; then
    printf '✗ %s: needs GLIBC_%s, newer than the %s baseline\n' "$name" "$top" "$MAX_GLIBC" >&2
    problems=$((problems + 1))
  fi
  for dep in $needed; do
    dep=${dep#[}; dep=${dep%]}
    case "$dep" in
      libc.so.6|libm.so.6|libpthread.so.0|libdl.so.2|librt.so.1|ld-linux-aarch64.so.1) ;;
      *) printf '✗ %s: DT_NEEDED outside the glibc base set: %s\n' "$name" "$dep" >&2
         problems=$((problems + 1)) ;;
    esac
  done
done

if ((problems > 0)); then
  fail "linux-aarch64 postprocess: $problems problem(s); libraries exceed the GLIBC $MAX_GLIBC baseline"
fi
printf 'PASS: linux-aarch64 postprocess (%d libraries, GLIBC <= %s, no RPATH/RUNPATH)\n' \
  "${#libs[@]}" "$MAX_GLIBC"
