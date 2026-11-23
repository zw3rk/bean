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
# Windows x86_64 portable natives as a Nix flake package
# (packages.x86_64-linux.portable-natives-windows-x86_64, wired in
# flake.nix via pkgsCross.mingwW64 — see docs/windows-mingw-natives.md).
#
# `pins` carries the component/version/url/sha256 rows of
# config/natives/native-sources.tsv (hex sha256, as listed there).
# The derivations mirror scripts/build-portable-natives.sh
# --platform windows-x86_64 exactly: same pinned sources, same configure
# flags, same MinGW notes (-fno-stack-protector, no _FORTIFY_SOURCE,
# -static-libgcc, blst flavour=mingw64 -D__BLST_PORTABLE__), and the same
# output layout (lib-native/*.dll as regular files + natives.properties
# with the same keys, so scripts/stage-local-node-distribution.sh accepts
# it unchanged).
#
# The canonical Windows DLLs still come from
# scripts/build-portable-natives.sh on ubuntu-22.04 with MinGW-w64
# (release-smoke `natives` job); this expression is the Nix equivalent for
# review, not yet the source of the release artifacts.
{ stdenv
, lib
, fetchurl
, autoreconfHook
, perl
, pins
}:

let
  stripHost = stdenv.cc.targetPrefix;

  # One autotools component (libsodium, libsecp256k1): autoreconf (the pinned
  # archives are git snapshots without ./configure), the script's configure
  # flags, an -O optimisation guard matching build-portable-natives.sh, then
  # install. No `check`: the test binaries cannot run on the build host.
  autotoolsDll = { pname, version, src, configureFlags, dllName }:
    stdenv.mkDerivation {
      inherit pname version src;
      nativeBuildInputs = [ autoreconfHook perl ];
      configureFlags = configureFlags;
      CFLAGS = "-O2 -fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0";
      LDFLAGS = "-static-libgcc";
      preConfigure = ''
        # Fail closed on an unoptimised (-O0) build: correct but up to an order
        # of magnitude slower (see build-portable-natives.sh).
        case "$CFLAGS" in *-O[12s]*) ;; *) echo "refusing unoptimised CFLAGS: $CFLAGS" >&2; exit 1 ;; esac
      '';
      postInstall = ''
        dll=$(find "$out/bin" -name '*.dll' | head -n 1)
        test -n "$dll" || { echo "no DLL installed for ${pname}" >&2; exit 1; }
        mkdir -p "$out/lib-native"
        install -m 0755 "$dll" "$out/lib-native/${dllName}"
      '';
    };

  libsodiumDll = autotoolsDll {
    pname = "bean-libsodium-mingw";
    version = pins.libsodium.version;
    src = fetchurl { url = pins.libsodium.url; sha256 = pins.libsodium.sha256; };
    configureFlags = [ "--enable-static" ];
    dllName = "libsodium.dll";
  };

  libsecp256k1Dll = autotoolsDll {
    pname = "bean-libsecp256k1-mingw";
    version = pins.libsecp256k1.version;
    src = fetchurl { url = pins.libsecp256k1.url; sha256 = pins.libsecp256k1.sha256; };
    configureFlags = [ "--enable-benchmark=no" "--enable-module-recovery" ];
    dllName = "libsecp256k1.dll";
  };

  blstDll = stdenv.mkDerivation {
    pname = "bean-blst-mingw";
    version = pins.blst.version;
    src = fetchurl { url = pins.blst.url; sha256 = pins.blst.sha256; };
    dontConfigure = true;
    buildPhase = ''
      ./build.sh -shared -D__BLST_PORTABLE__ flavour=mingw64 CC=${stripHost}gcc
    '';
    installPhase = ''
      mkdir -p "$out/lib-native"
      install -m 0755 blst.dll "$out/lib-native/libblst.dll"
      ${stripHost}strip --strip-debug "$out/lib-native/libblst.dll"
      chmod 0555 "$out/lib-native/libblst.dll"
    '';
  };

  dllOf = drv: name: "${drv}/lib-native/${name}";
in
assert stdenv.targetPlatform.isWindows
  || throw "windows-mingw-natives: build with pkgsCross.mingwW64 stdenv";
stdenv.mkDerivation {
  pname = "bean-portable-natives-windows-x86_64";
  version = "0.0.0";
  src = null;
  dontUnpack = true;
  dontBuild = true;
  installPhase = ''
    mkdir -p "$out/lib-native"
    install -m 0755 "${dllOf libsodiumDll "libsodium.dll"}" "$out/lib-native/libsodium.dll"
    install -m 0755 "${dllOf libsecp256k1Dll "libsecp256k1.dll"}" "$out/lib-native/libsecp256k1.dll"
    install -m 0755 "${dllOf blstDll "libblst.dll"}" "$out/lib-native/libblst.dll"
    for dll in libsodium.dll libsecp256k1.dll libblst.dll; do
      test -f "$out/lib-native/$dll" || { echo "missing $dll" >&2; exit 1; }
      ${stripHost}strip --strip-debug "$out/lib-native/$dll"
      chmod 0555 "$out/lib-native/$dll"
    done
    {
      echo "platform=windows-x86_64"
      echo "build_host=Nix x86_64-linux cross (nix pkgsCross.mingwW64)"
      echo "cc=${stripHost}gcc (nix pkgsCross.mingwW64)"
      echo "native.blst.version=${pins.blst.version}"
      echo "native.blst.source=${pins.blst.url}"
      echo "native.blst.source_sha256=${pins.blst.sha256}"
      echo "native.blst.build=build.sh -shared -D__BLST_PORTABLE__ flavour=mingw64"
      echo "native.libsecp256k1.version=${pins.libsecp256k1.version}"
      echo "native.libsecp256k1.source=${pins.libsecp256k1.url}"
      echo "native.libsecp256k1.source_sha256=${pins.libsecp256k1.sha256}"
      echo "native.libsecp256k1.build=configure --enable-benchmark=no --enable-module-recovery CFLAGS=-O2"
      echo "native.libsodium.version=${pins.libsodium.version}"
      echo "native.libsodium.source=${pins.libsodium.url}"
      echo "native.libsodium.source_sha256=${pins.libsodium.sha256}"
      echo "native.libsodium.build=configure --enable-static CFLAGS=-O2 -fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0"
    } > "$out/natives.properties"
    chmod 0444 "$out/natives.properties"
  '';

  meta = with lib; {
    description = "Portable Windows x86_64 native crypto DLLs (libsodium-vrf, blst, libsecp256k1)";
    # Built on x86_64-linux for the MinGW host platform (stdenv hostPlatform
    # is x86_64-windows under pkgsCross.mingwW64).
    platforms = platforms.windows;
    license = licenses.asl20;
  };
}
