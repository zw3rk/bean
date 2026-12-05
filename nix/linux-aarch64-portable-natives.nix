# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0; see LICENSE at the repository root.
#
# Portable native libraries (libsodium-vrf, blst, libsecp256k1) for
# linux-aarch64, built on the Nix aarch64-linux builder (e.g. the nix-darwin
# linux-builder) from the same pinned sources as every other platform
# (config/natives/native-sources.tsv), verified by
# scripts/postprocess-linux-aarch64.sh and scripts/check-distribution-portable.py.
#
# Toolchain rationale (older-glibc, not the flake toolchain, not zig): the
# flake's nixpkgs carries glibc 2.42, while the portable baseline is glibc
# 2.35 (ubuntu-22.04, the oldest supported runner). A native gcc build with the
# flake toolchain would ship libraries a 2.35 host cannot load. The considered
# zig fallback (`zig cc -target aarch64-linux-gnu.2.35`) floors the GLIBC
# symbols correctly but emits INTERP /lib/ld-linux-aarch64.so.1, which does
# not exist in the Nix build sandbox, so configure's "can I run C compiled
# programs" check fails; repointing the loader is impossible because zig
# refuses --dynamic-linker for the shared-object links the same flags also
# drive. The derivation therefore compiles with the native gcc of the pinned
# older nixpkgs 22.11 (glibc 2.35, gcc 11) — the same glibc generation the
# x86_64 portable build gets from ubuntu-22.04. Shared objects carry no
# INTERP, so the only /nix/store references left are the executables'
# loaders, which are never shipped.
#
# The derivation is fully self-contained (it takes no inputs): the toolchain
# comes from the pinned nixpkgs tarball below, and the three source archives
# arrive as fetchurl inputs (hashes converted from native-sources.tsv),
# re-verified against the TSV in buildPhase (fail closed on drift), and fed
# to scripts/build-portable-natives.sh through its --cache reuse path, so the
# builder needs no sandbox network.
{ }:

let
  oldpkgs = import (builtins.fetchTarball {
    url = "https://github.com/NixOS/nixpkgs/archive/ea4c80b39be4c09702b0cb3b42eab59e2ba4f24b.tar.gz";
    sha256 = "sha256-lHrKvEkCPTUO+7tPfjIcb7Trk6k31rz18vkyqmkeJfY=";
  }) { system = "aarch64-linux"; };

  # Mirrors config/natives/native-sources.tsv (url + sha256 hex); the SRI hash
  # is `nix hash convert --hash-algo sha256 --to sri <hex>`. buildPhase
  # re-verifies each archive against the TSV before use.
  pins = {
    blst = {
      version = "0.3.16";
      url = "https://github.com/supranational/blst/archive/refs/tags/v0.3.16.tar.gz";
      sha256Hex = "e04805b7d6ef9e1d89b7f511a5b86136c57b455d97924d7324da2305a864673f";
      hash = "sha256-4EgFt9bvnh2Jt/URpbhhNsV7RV2Xkk1zJNojBahkZz8=";
    };
    libsecp256k1 = {
      version = "0.3.2";
      url = "https://github.com/bitcoin-core/secp256k1/archive/acf5c55ae6a94e5ca847e07def40427547876101.tar.gz";
      sha256Hex = "e8b6e9ea5a6b8020025335a22940ddca60d565bd42163fc8390eefba3163d41c";
      hash = "sha256-6Lbp6lprgCACUzWiKUDdymDVZb1CFj/IOQ7vujFj1Bw=";
    };
    libsodium = {
      version = "1.0.18";
      url = "https://github.com/input-output-hk/libsodium/archive/dbb48cce5429cb6585c9034f002568964f1ce567.tar.gz";
      sha256Hex = "e4f29ae3c16037e484bb69e3fa22a5565c42adf497f8f88e61ff8d9486ab863e";
      hash = "sha256-5PKa48FgN+SEu2nj+iKlVlxCrfSX+PiOYf+NlIarhj4=";
    };
  };

  fetch = component:
    oldpkgs.fetchurl { url = pins.${component}.url; hash = pins.${component}.hash; };

  src = oldpkgs.lib.cleanSourceWith {
    src = ../.;
    filter = path: type:
      let rel = oldpkgs.lib.removePrefix (toString ../. + "/") (toString path);
      in type == "directory"
        || rel == "scripts/build-portable-natives.sh"
        || rel == "scripts/postprocess-linux-aarch64.sh"
        || rel == "scripts/check-distribution-portable.py"
        || rel == "config/natives/native-sources.tsv";
  };
in
oldpkgs.stdenv.mkDerivation {
  name = "bean-portable-natives-linux-aarch64";
  inherit src;

  nativeBuildInputs = with oldpkgs; [
    curl
    gnutar
    gnumake
    autoconf
    automake
    libtool
    perl
    binutils
    patchelf
    python3
  ];

  # Everything below runs on aarch64-linux (the toolchain tarball is
  # instantiated for aarch64-linux; from another host the build routes to the
  # configured aarch64-linux builder automatically).
  buildPhase = ''
    runHook preBuild

    # The Nix gcc wrapper bakes -rpath entries (its -L library directories
    # plus the derivation's own $out/lib) into every link. The portability
    # gate forbids any /nix/store byte string, and patchelf --remove-rpath
    # leaves the dead .dynstr bytes behind, so suppress the entries at link
    # time instead: NIX_DONT_SET_RPATH stops the wrapper-generated ones, and
    # the self -rpath is filtered from NIX_LDFLAGS (nothing links against
    # $out at build time — it does not exist yet). libtool may still add its
    # own build-tree rpath; postprocess-linux-aarch64.sh removes those.
    export NIX_DONT_SET_RPATH=1
    NIX_LDFLAGS=''${NIX_LDFLAGS/-rpath "$out"\/lib/}

    work=$TMPDIR/work
    mkdir -p "$work/cache"
    cp ${fetch "blst"} "$work/cache/blst-${builtins.substring 0 16 pins.blst.sha256Hex}.tar.gz"
    cp ${fetch "libsecp256k1"} "$work/cache/libsecp256k1-${builtins.substring 0 16 pins.libsecp256k1.sha256Hex}.tar.gz"
    cp ${fetch "libsodium"} "$work/cache/libsodium-${builtins.substring 0 16 pins.libsodium.sha256Hex}.tar.gz"

    # Fail closed when the Nix mirror drifts from the TSV source of truth.
    while IFS=$(printf '\t') read -r component version url sha extra; do
      case "$component" in ""|\#*|component) continue ;; esac
      case "$component" in
        blst) file="$work/cache/blst-${builtins.substring 0 16 pins.blst.sha256Hex}.tar.gz" ;;
        libsecp256k1) file="$work/cache/libsecp256k1-${builtins.substring 0 16 pins.libsecp256k1.sha256Hex}.tar.gz" ;;
        libsodium) file="$work/cache/libsodium-${builtins.substring 0 16 pins.libsodium.sha256Hex}.tar.gz" ;;
        *) echo "unexpected TSV component: $component" >&2; exit 1 ;;
      esac
      actual=$(sha256sum "$file" | cut -d' ' -f1)
      [[ "$actual" == "$sha" ]] \
        || { echo "pin drift for $component: TSV $sha, fetch $actual" >&2; exit 1; }
    done < "$src/config/natives/native-sources.tsv"

    bash "$src/scripts/build-portable-natives.sh" \
      --platform linux-aarch64 --output "$work/out" --cache "$work/cache"

    bash "$src/scripts/postprocess-linux-aarch64.sh" \
      "$work/out/lib-native" --max-glibc 2.35

    python3 -I "$src/scripts/check-distribution-portable.py" \
      "$work/out" --max-glibc 2.35

    mkdir -p "$out"
    cp -r "$work/out/." "$out/"
    runHook postBuild
  '';

  # buildPhase populates $out directly (the build script installs atomically
  # into $work/out, which is copied over); there is no Makefile to install.
  installPhase = ''
    runHook preInstall
    runHook postInstall
  '';

  # The build script already installs stripped, permission-fixed artifacts; the
  # default fixup must not rewrite them (in particular no RPATH sanitising
  # that could mask a postprocess failure, and no stray /nix/store rewriting
  # of honest provenance text).
  dontFixup = true;

  meta = with oldpkgs.lib; {
    description = "Portable bean native libraries (libsodium-vrf, blst, libsecp256k1) for linux-aarch64 (GLIBC <= 2.35)";
    platforms = [ "aarch64-linux" ];
    license = licenses.asl20;
  };
}
