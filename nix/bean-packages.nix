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
# The bean node distribution packages (work-order A1).
#
#   bean-node     the installDist distribution (jars + cardano-bean launcher) wrapped with
#                 Temurin 25; native libraries (libsodium-vrf, secp256k1, blst) come from
#                 this flake's portable-natives for the system (the Nix-natives merge) and
#                 are linked into lib-native/, which the launcher passes to the JVM via
#                 -Dcardano.bean.*.path.
#   cardano-node  the cardano-node run compatibility shim (scripts/cardano-node-compat/,
#                 packaged verbatim — A2 owns its behavior) installed as bin/cardano-node.
#                 BEAN_BIN defaults to this flake's bean-node by absolute store path (no PATH
#                 lookup); python3 is prepended to PATH for the config/topology parsing.
#
# Distribution source: the `release` attrset this file receives — the tracked
# nix/bean-release.json pins {version, url, sha256} per system (the published
# https://bean.zw3rk.com/dist/ tarballs), merged in flake.nix with $BEAN_RELEASE_LOCAL
# when set (conventionally the untracked, gitignored nix/bean-release.local.json; needs
# --impure). A per-system "local" entry
# (path:/abs/tarball or file:///abs/tarball) overrides the URL for testing; the published
# bytes are deterministic, so uploading the same tarball keeps the pinned sha256 valid.
# The local file is fetched with builtins.fetchurl, which copies it into the store at
# evaluation time: unlike pkgs.fetchurl (a sandboxed build step that cannot read outside
# the sandbox), this also works under a sandboxed nix such as x86_64-linux. With no
# "local" entry the spec falls through to pkgs.fetchurl (lazy: plain evaluation needs no
# network). Only systems present in the merged release get packages.
{ pkgs, lib, release, portableNatives }:

let
  system = pkgs.stdenv.hostPlatform.system;
  spec = release.systems.${system} or (throw "bean release has no entry for system ${system}");
  distSrc =
    if spec ? local && spec.local != null then
      builtins.fetchurl {
        url = "file://" + lib.removePrefix "path:" (lib.removePrefix "file://" spec.local);
        sha256 = spec.sha256;
      }
    else
      pkgs.fetchurl { url = spec.url; sha256 = spec.sha256; };

  jdk = pkgs.temurin-bin-25;
  ext = if pkgs.stdenv.isDarwin then "dylib" else "so";
  libPathVar = if pkgs.stdenv.isDarwin then "DYLD_FALLBACK_LIBRARY_PATH" else "LD_LIBRARY_PATH";
  # The IOG-fork natives for this system (Nix-natives merge): $out/lib-native carries the
  # flat libsodium/libsecp256k1/libblst names on every platform (asserted by the portable
  # derivations' own installPhase). nixpkgs' libs are NOT used here.
  natives =
    if portableNatives == null then
      throw "bean packages need portable-natives for system ${system}"
    else
      portableNatives;
  nativeLibDirs = [ "${natives}/lib-native" ];

  # The published flake tarball (bean-<version>.tar.gz) vendors the shim under nix/compat/;
  # the worktree always has the live scripts, which win when present.
  compatDir =
    if builtins.pathExists ../scripts/cardano-node-compat/cardano-node.sh then
      ../scripts/cardano-node-compat
    else
      ./compat;

  bean-node = pkgs.stdenv.mkDerivation {
    pname = "bean-node";
    version = release.version;
    src = distSrc;
    nativeBuildInputs = [ pkgs.makeWrapper ];
    unpackPhase = "tar -xzf $src";
    installPhase = ''
      runHook preInstall
      mkdir -p $out/bin $out/lib $out/lib-native $out/share/doc/bean-node
      cp lib/*.jar $out/lib/
      install -m 0555 bin/cardano-bean $out/bin/bean-node
      for f in LICENSE NOTICE THIRD-PARTY-NOTICES.md README.md; do
        install -m 0444 "$f" "$out/share/doc/bean-node/$f"
      done
      for name in libsodium libblst libsecp256k1; do
        found=$(find ${lib.concatStringsSep " " nativeLibDirs} \
          -maxdepth 1 -name "$name.${ext}" | head -n 1)
        [[ -n "$found" ]] \
          || { echo "✗ native library $name.${ext} not found in portable natives" >&2; exit 1; }
        ln -s "$found" "$out/lib-native/$name.${ext}"
      done
      runHook postInstall
    '';
    postFixup = ''
      wrapProgram $out/bin/bean-node \
        --set JAVA_HOME "${jdk}" \
        --prefix ${libPathVar} : "${lib.concatStringsSep ":" nativeLibDirs}"
    '';
    meta = {
      description = "zw3rk bean node distribution (Temurin 25 + portable natives)";
      license = lib.licenses.asl20;
    };
  };

  cardano-node = pkgs.stdenv.mkDerivation {
    pname = "cardano-node";
    version = release.version;
    src = compatDir;
    buildInputs = [ bean-node ];
    installPhase = ''
      runHook preInstall
      mkdir -p $out/bin $out/share/cardano-compat
      for f in cardano-node.sh wb-translate-lib.sh; do
        [[ -f "$src/$f" ]] || { echo "✗ missing $f in $src" >&2; exit 1; }
        install -m 0555 "$src/$f" "$out/share/cardano-compat/$f"
      done
      substitute ${./cardano-node-wrapper.sh} $out/bin/cardano-node \
        --replace-fail @BEAN_NODE@ ${bean-node} \
        --replace-fail @PYTHON3@ ${pkgs.python3} \
        --replace-fail @OUT@ $out
      chmod 0555 $out/bin/cardano-node
      runHook postInstall
    '';
    meta = {
      description = "cardano-node run compatibility shim backed by the bean node";
      license = lib.licenses.asl20;
    };
  };
in
{
  inherit bean-node cardano-node;
}
