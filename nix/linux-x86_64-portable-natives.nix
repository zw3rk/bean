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
# Linux x86_64 portable natives as a Nix flake package
# (packages.x86_64-linux.portable-natives, wired in flake.nix).
#
# `pins` carries the component/version/url/sha256 rows of
# config/natives/native-sources.tsv (hex sha256, as listed there).
# The derivations mirror scripts/build-portable-natives.sh
# --platform linux-x86_64 exactly: same pinned sources, same configure
# flags, same explicit -O2 with the -O optimisation guard, no -march/-mcpu
# (the libraries select their SIMD paths at run time), blst build.sh -shared
# -D__BLST_PORTABLE__, and the same output layout (lib-native/*.so as
# regular files plus the versioned alias names as byte-identical copies,
# because the distribution archive forbids symlinks; natives.properties
# with the same keys, so scripts/stage-local-node-distribution.sh accepts
# it unchanged).
#
# Portability (measured 2026-11-23 on x86_64-linux-1.zw3rk.com against the
# flake.lock pins: nixpkgs 331800de5053, iohkNix 9de00113c11b):
#   * The Nix-built libraries need only old GLIBC symbols (libsodium 2.33,
#     libsecp256k1 2.4, blst 2.4 — all <= the 2.35 floor of ubuntu-22.04),
#     even though the stdenv glibc is 2.42. No older-glibc stdenv or zig-cc
#     rebuild is needed for these pins.
#   * Their only defect is the Nix RUNPATH (/nix/store/...-glibc-2.42/lib),
#     which this expression strips with patchelf --remove-rpath.
#   * scripts/check-natives-portable.sh --platform linux-x86_64 stays the
#     fail-closed gate: if a future nixpkgs bump introduces a GLIBC > 2.35
#     symbol, the gate goes red and the fallback is zig cc
#     -target x86_64-linux-gnu.2.35 (nixpkgs carries no glibc_2_35 package,
#     so an older-glibc stdenv is not available; zig is in nixpkgs).
#
# The canonical Linux x86_64 .so files still come from
# scripts/build-portable-natives.sh on ubuntu-22.04 (release-smoke `natives`
# job); this expression is the Nix equivalent for review, not yet the
# source of the release artifacts.
{ stdenv
, lib
, fetchurl
, autoreconfHook
, perl
, patchelf
, pins
}:

let
  # One autotools component (libsodium, libsecp256k1): autoreconf (the pinned
  # archives are git snapshots without ./configure), the script's configure
  # flags, explicit -O2 with the -O optimisation guard matching
  # build-portable-natives.sh, then install. The `check` phase runs the
  # upstream test suite: the binaries run natively on x86_64-linux.
  autotoolsSo = { pname, version, src, configureFlags }:
    stdenv.mkDerivation {
      inherit pname version src;
      nativeBuildInputs = [ autoreconfHook perl ];
      configureFlags = configureFlags;
      CFLAGS = "-O2";
      # The gate forbids any /nix/store byte string, and patchelf
      # --remove-rpath leaves the dead .dynstr bytes behind, so suppress
      # the wrapper-generated RPATH at link time instead. The libraries
      # link only the system libc, so no RUNPATH is needed at runtime.
      NIX_DONT_SET_RPATH = 1;
      preConfigure = ''
        # Fail closed on an unoptimised (-O0) build: correct but up to an order
        # of magnitude slower (see build-portable-natives.sh).
        case "$CFLAGS" in *-O[123s]*) ;; *) echo "refusing unoptimised CFLAGS: $CFLAGS" >&2; exit 1 ;; esac
      '';
      doCheck = true;
    };

  libsodiumSo = autotoolsSo {
    pname = "bean-libsodium-linux";
    version = pins.libsodium.version;
    src = fetchurl { url = pins.libsodium.url; sha256 = pins.libsodium.sha256; };
    configureFlags = [ "--enable-static" ];
  };

  libsecp256k1So = autotoolsSo {
    pname = "bean-libsecp256k1-linux";
    version = pins.libsecp256k1.version;
    src = fetchurl { url = pins.libsecp256k1.url; sha256 = pins.libsecp256k1.sha256; };
    configureFlags = [ "--enable-benchmark=no" "--enable-module-recovery" ];
  };

  blstSo = stdenv.mkDerivation {
    pname = "bean-blst-linux";
    version = pins.blst.version;
    src = fetchurl { url = pins.blst.url; sha256 = pins.blst.sha256; };
    # Same link-time RPATH suppression as the autotools leaves above: the
    # gate forbids any /nix/store byte string, and patchelf leaves dead
    # .dynstr bytes behind.
    NIX_DONT_SET_RPATH = 1;
    dontConfigure = true;
    buildPhase = ''
      CC=gcc ./build.sh -shared -D__BLST_PORTABLE__
    '';
    installPhase = ''
      mkdir -p "$out/lib"
      install -m 0755 libblst.so "$out/lib/libblst.so"
    '';
  };

in
assert stdenv.hostPlatform.system == "x86_64-linux"
  || throw "linux-x86_64-portable-natives: build on x86_64-linux (native gcc)";
stdenv.mkDerivation {
  pname = "bean-portable-natives-linux-x86_64";
  version = "0.0.0";
  src = null;
  dontUnpack = true;
  dontBuild = true;
  nativeBuildInputs = [ patchelf ];
  installPhase = ''
    mkdir -p "$out/lib-native"
    # The versioned names a consumer may resolve by, staged as byte-identical
    # copies (cp -L dereferences the build-tree symlinks; the distribution
    # archive forbids symlinks).
    for lib in "${libsodiumSo}/lib" "${libsecp256k1So}/lib" "${blstSo}/lib"; do
      for candidate in "$lib"/*.so "$lib"/*.so.*; do
        [ -e "$candidate" ] || continue
        cp -L "$candidate" "$out/lib-native/$(basename "$candidate")"
      done
    done
    # Store copies are read-only; patchelf and strip rewrite in place.
    chmod -R u+w "$out/lib-native"
    for so in "$out/lib-native"/lib*.so*; do
      # Strip the Nix RUNPATH (/nix/store/...); the libraries need only the
      # system glibc after this (measured maxima: 2.33 / 2.4 / 2.4).
      patchelf --remove-rpath "$so"
      test -z "$(patchelf --print-rpath "$so")" \
        || { echo "RPATH survived on $so" >&2; exit 1; }
      strip --strip-debug "$so"
      chmod 0555 "$so"
    done
    for so in libsodium.so libsecp256k1.so libblst.so; do
      test -f "$out/lib-native/$so" || { echo "missing $so" >&2; exit 1; }
    done
    {
      echo "platform=linux-x86_64"
      echo "build_host=NixOS x86_64-linux (nix stdenv)"
      echo "cc=gcc -O2 (nix stdenv, x86_64-linux)"
      echo "native.blst.version=${pins.blst.version}"
      echo "native.blst.source=${pins.blst.url}"
      echo "native.blst.source_sha256=${pins.blst.sha256}"
      echo "native.blst.build=build.sh -shared -D__BLST_PORTABLE__"
      echo "native.libsecp256k1.version=${pins.libsecp256k1.version}"
      echo "native.libsecp256k1.source=${pins.libsecp256k1.url}"
      echo "native.libsecp256k1.source_sha256=${pins.libsecp256k1.sha256}"
      echo "native.libsecp256k1.build=configure --enable-benchmark=no --enable-module-recovery CFLAGS=-O2"
      echo "native.libsodium.version=${pins.libsodium.version}"
      echo "native.libsodium.source=${pins.libsodium.url}"
      echo "native.libsodium.source_sha256=${pins.libsodium.sha256}"
      echo "native.libsodium.build=configure --enable-static CFLAGS=-O2"
    } > "$out/natives.properties"
    chmod 0444 "$out/natives.properties"
  '';

  meta = with lib; {
    description = "Portable Linux x86_64 native crypto libraries (libsodium-vrf, blst, libsecp256k1)";
    platforms = [ "x86_64-linux" ];
    license = licenses.asl20;
  };
}
