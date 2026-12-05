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
# packages.aarch64-darwin.portable-natives (wired in flake.nix).
#
# Builds the three node native libraries (libsodium-vrf, libsecp256k1, blst)
# the way scripts/build-portable-natives.sh --platform darwin-aarch64 does --
# same pinned sources as config/natives/native-sources.tsv, same configure
# flags, same -mmacosx-version-min=11.0, same @rpath install names -- and
# emits the same natives.properties metadata, so the stager can copy the
# provenance and SBOM fields unchanged.
{
  lib,
  stdenv,
  fetchurl,
  autoconf,
  automake,
  libtool,
  perl,
}:

let
  # Mirrors config/natives/native-sources.tsv (2026-11-17 pins).
  sources = {
    libsodium = {
      version = "1.0.18";
      url = "https://github.com/input-output-hk/libsodium/archive/dbb48cce5429cb6585c9034f002568964f1ce567.tar.gz";
      sha256 = "e4f29ae3c16037e484bb69e3fa22a5565c42adf497f8f88e61ff8d9486ab863e";
    };
    libsecp256k1 = {
      version = "0.3.2";
      url = "https://github.com/bitcoin-core/secp256k1/archive/acf5c55ae6a94e5ca847e07def40427547876101.tar.gz";
      sha256 = "e8b6e9ea5a6b8020025335a22940ddca60d565bd42163fc8390eefba3163d41c";
    };
    blst = {
      version = "0.3.16";
      url = "https://github.com/supranational/blst/archive/refs/tags/v0.3.16.tar.gz";
      sha256 = "e04805b7d6ef9e1d89b7f511a5b86136c57b455d97924d7324da2305a864673f";
    };
  };
  minos = "11.0";
  cflags = "-O2 -mmacosx-version-min=${minos}";
in
stdenv.mkDerivation {
  pname = "bean-portable-natives-darwin-aarch64";
  version = "${sources.libsodium.version}_${sources.libsecp256k1.version}_${sources.blst.version}";

  srcs = [
    (fetchurl {
      inherit (sources.libsodium) url sha256;
      name = "libsodium.tar.gz";
    })
    (fetchurl {
      inherit (sources.libsecp256k1) url sha256;
      name = "libsecp256k1.tar.gz";
    })
    (fetchurl {
      inherit (sources.blst) url sha256;
      name = "blst.tar.gz";
    })
  ];
  sourceRoot = ".";

  # The subdirectories run ./autogen.sh themselves in buildPhase (there is
  # no top-level configure.ac), so this takes the autoconf programs directly
  # instead of autoreconfHook, whose own phase would fail at the top level.
  nativeBuildInputs = [
    autoconf
    automake
    libtool
    perl
  ];

  # Same flags as scripts/build-portable-natives.sh: explicit -O2 (autoconf
  # adds "-g -O2" only while CFLAGS is unset, so any CFLAGS without an -O
  # level compiles at -O0), no -march (Apple M1 baseline, run-time dispatch),
  # recovery module on, blst portable (run-time dispatch, no SIGILL on
  # CPUs without ADX).
  NIX_CFLAGS_COMPILE = cflags;

  buildPhase = ''
    # unpackPhase already extracted the three archives (srcs) into the
    # source root; just rename the versioned top directories and build.
    runHook preBuild
    mv libsodium-* sodium && (
      cd sodium
      ./autogen.sh
      ./configure --prefix=$out/libsodium --disable-dependency-tracking --enable-static
      grep -Eq '^CFLAGS = (.* )?-O[1-3]s?( |$)' Makefile
      make -j$NIX_BUILD_CORES
      make check
      make install
    )
    mv secp256k1-* secp && (
      cd secp
      ./autogen.sh
      ./configure --prefix=$out/secp256k1 --disable-dependency-tracking \
        --enable-benchmark=no --enable-module-recovery
      grep -Eq '^CFLAGS = (.* )?-O[1-3]s?( |$)' Makefile
      make -j$NIX_BUILD_CORES
      make check
      make install
    )
    mv blst-* blst && (
      cd blst
      CC=$CC ./build.sh -shared -D__BLST_PORTABLE__ -mmacosx-version-min=${minos}
    )
    runHook postBuild
  '';

  installPhase = ''
    runHook preInstall
    mkdir -p $out/lib-native
    install -m 0755 $out/libsodium/lib/libsodium.23.dylib $out/lib-native/libsodium.dylib
    install -m 0755 $out/secp256k1/lib/libsecp256k1.2.dylib $out/lib-native/libsecp256k1.dylib
    install -m 0755 blst/libblst.dylib $out/lib-native/libblst.dylib
    install_name_tool -id @rpath/libsodium.23.dylib $out/lib-native/libsodium.dylib
    install_name_tool -id @rpath/libsecp256k1.2.dylib $out/lib-native/libsecp256k1.dylib
    install_name_tool -id @rpath/libblst.dylib $out/lib-native/libblst.dylib
    strip -x $out/lib-native/*.dylib
    cp $out/lib-native/libsodium.dylib $out/lib-native/libsodium.23.dylib
    cp $out/lib-native/libsecp256k1.dylib $out/lib-native/libsecp256k1.2.dylib
    chmod 0555 $out/lib-native/*
    {
      echo "platform=darwin-aarch64"
      echo "build_host=Nix aarch64-darwin (nix stdenv)"
      echo "cc=clang ${cflags} (nix stdenv, aarch64-darwin)"
      echo "macosx_deployment_target=${minos}"
      echo "native.blst.version=${sources.blst.version}"
      echo "native.blst.source=${sources.blst.url}"
      echo "native.blst.source_sha256=${sources.blst.sha256}"
      echo "native.blst.build=build.sh -shared -D__BLST_PORTABLE__ -mmacosx-version-min=${minos}"
      echo "native.libsecp256k1.version=${sources.libsecp256k1.version}"
      echo "native.libsecp256k1.source=${sources.libsecp256k1.url}"
      echo "native.libsecp256k1.source_sha256=${sources.libsecp256k1.sha256}"
      echo "native.libsecp256k1.build=configure --enable-benchmark=no --enable-module-recovery CFLAGS=${cflags}"
      echo "native.libsodium.version=${sources.libsodium.version}"
      echo "native.libsodium.source=${sources.libsodium.url}"
      echo "native.libsodium.source_sha256=${sources.libsodium.sha256}"
      echo "native.libsodium.build=configure --enable-static CFLAGS=${cflags}"
    } > $out/natives.properties
    runHook postInstall
  '';

  meta = with lib; {
    description = "Portable darwin-aarch64 native libraries for the bean node distribution";
    platforms = [ "aarch64-darwin" ];
    license = licenses.asl20;
  };
}
