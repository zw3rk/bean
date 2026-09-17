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
        in
        {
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
