{
  description = "cardano-bean — zw3rk bean node development and distribution shell";

  nixConfig = {
    extra-substituters = [ "https://cache.iog.io" ];
    extra-trusted-public-keys = [ "hydra.iohk.io:f/Ea+s+dFdN+3Y/G+FDgSq+a5NEWhJGzdjvKNGv0/EQ=" ];
  };

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
    iohkNix = {
      url = "github:input-output-hk/iohk-nix";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs = { nixpkgs, flake-utils, iohkNix, ... }:
    flake-utils.lib.eachDefaultSystem
      (system:
        let
          pkgs = import nixpkgs {
            inherit system;
            overlays = [ iohkNix.overlays.crypto ];
          };
          jdk = pkgs.temurin-bin-25;
          # Pinned native-library sources, mirrored from
          # config/natives/native-sources.tsv (hex sha256, as listed there).
          # The hand script and the Nix expressions consume the same tree.
          nativePins = {
            blst = {
              version = "0.3.16";
              url = "https://github.com/supranational/blst/archive/refs/tags/v0.3.16.tar.gz";
              sha256 = "e04805b7d6ef9e1d89b7f511a5b86136c57b455d97924d7324da2305a864673f";
            };
            libsecp256k1 = {
              version = "0.3.2";
              url = "https://github.com/bitcoin-core/secp256k1/archive/acf5c55ae6a94e5ca847e07def40427547876101.tar.gz";
              sha256 = "e8b6e9ea5a6b8020025335a22940ddca60d565bd42163fc8390eefba3163d41c";
            };
            libsodium = {
              version = "1.0.18";
              url = "https://github.com/input-output-hk/libsodium/archive/dbb48cce5429cb6585c9034f002568964f1ce567.tar.gz";
              sha256 = "e4f29ae3c16037e484bb69e3fa22a5565c42adf497f8f88e61ff8d9486ab863e";
            };
          };
          portableNatives =
            if system == "aarch64-darwin" then
              pkgs.callPackage ./nix/portable/darwin.nix { }
            else if system == "x86_64-linux" then
              pkgs.callPackage ./nix/linux-x86_64-portable-natives.nix { pins = nativePins; }
            else if system == "aarch64-linux" then
              import ./nix/linux-aarch64-portable-natives.nix { }
            else null;
          # The pinned distribution release (work-order A1): nix/bean-release.json
          # carries url + sha256 only (no `local` keys — they would break every other
          # machine at eval time). Absent until the first scripts/make-bean-dist-tarball.sh
          # run writes it; the devShell below must keep evaluating either way. Local test
          # overrides come from $BEAN_RELEASE_LOCAL — a same-shaped JSON fragment
          # ({systems = {<system> = {local = "path:/abs/tarball";};};}, conventionally the
          # untracked, gitignored nix/bean-release.local.json) merged over the tracked pins
          # when the variable is set, so testing never dirties the committed file. Reading
          # the variable needs --impure; plain pure evaluation without it sees the tracked
          # pins only (and stays lazy/offline). The flake-tarball builder keeps stripping
          # `local` as a safety net (a no-op now that the tracked file carries none).
          release =
            if builtins.pathExists ./nix/bean-release.json then
              let
                base = builtins.fromJSON (builtins.readFile ./nix/bean-release.json);
                localPath = builtins.getEnv "BEAN_RELEASE_LOCAL";
                local =
                  if localPath != "" then
                    builtins.fromJSON (builtins.readFile localPath)
                  else
                    { systems = { }; };
                localSystems = local.systems or { };
              in
              base
              // {
                systems =
                  builtins.mapAttrs
                    (name: spec: spec // (localSystems.${name} or { }))
                    (base.systems or { });
              }
            else
              null;
          distPackages =
            if release == null || !(release.systems or { } ? ${system}) then
              { }
            else
              import ./nix/bean-packages.nix {
                inherit pkgs release portableNatives;
                lib = nixpkgs.lib;
              };
        in
        {
          packages = (pkgs.lib.optionalAttrs (portableNatives != null) {
              portable-natives = portableNatives;
            } // pkgs.lib.optionalAttrs (system == "x86_64-linux") {
              # The Windows cross build is served from x86_64-linux (see the
              # release-smoke matrix contract in docs/nix-natives-ci.md).
              portable-natives-windows-x86_64 =
                pkgs.pkgsCross.mingwW64.callPackage ./nix/windows-mingw-natives.nix { pins = nativePins; };
            }) // distPackages;

          devShells.default = pkgs.mkShell {
            name = "zw3rk-cardano-bean-node";
            packages = [
              jdk
              pkgs.gradle_9
              pkgs.jextract
              pkgs.libsodium-vrf
              pkgs.secp256k1
              pkgs.blst
              pkgs.git
              pkgs.gitleaks
              pkgs.gnumake
              pkgs.gnutar
              pkgs.gzip
              pkgs.google-java-format
              pkgs.checkstyle
              pkgs.shellcheck
              pkgs.nixpkgs-fmt
              pkgs.jq
              pkgs.curl
              pkgs.cddl
              pkgs.rubyPackages.base64
              pkgs.python3
            ];
            shellHook = ''
              export JAVA_HOME="${jdk}"
              export PATH="${jdk}/bin:$PATH"
              export GRADLE_OPTS="-Dorg.gradle.daemon=false"
              export JDK25="${jdk}"
              export CARDANO_BEAN_LIBSODIUM="${pkgs.libsodium-vrf}/lib"
              export CARDANO_BEAN_LIBSECP256K1="${pkgs.secp256k1}/lib"
              export CARDANO_BEAN_LIBBLST="${pkgs.blst}/lib"
              export CARDANO_BEAN_LIBSTDCXX="${pkgs.stdenv.cc.cc.lib}/lib"
            '' + (
              if pkgs.stdenv.isDarwin then ''
                export DYLD_FALLBACK_LIBRARY_PATH="$CARDANO_BEAN_LIBSODIUM:$CARDANO_BEAN_LIBSECP256K1:$CARDANO_BEAN_LIBBLST''${DYLD_FALLBACK_LIBRARY_PATH:+:$DYLD_FALLBACK_LIBRARY_PATH}"
              '' else ''
                export LD_LIBRARY_PATH="$CARDANO_BEAN_LIBSODIUM:$CARDANO_BEAN_LIBSECP256K1:$CARDANO_BEAN_LIBBLST:$CARDANO_BEAN_LIBSTDCXX''${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
              ''
            ) + ''
              echo "🫘 zw3rk bean node  ·  $(java -version 2>&1 | head -1)  ·  $(gradle --version 2>/dev/null | sed -n 's/^Gradle //p' | head -1 | xargs echo Gradle)"
            '';
          };
        });
}
