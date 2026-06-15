{
  description = "cardano-bean — a high-performance Cardano node in Java 25 (FFM + nix)";

  # cache.iog.io serves prebuilt IOG crypto derivations (e.g. libsodium-vrf).
  # Optional: only honoured for trusted users / `--accept-flake-config`.
  nixConfig = {
    extra-substituters = [ "https://cache.iog.io" ];
    extra-trusted-public-keys = [ "hydra.iohk.io:f/Ea+s+dFdN+3Y/G+FDgSq+a5NEWhJGzdjvKNGv0/EQ=" ];
  };

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";

    # iohk-nix's `crypto` overlay provides `pkgs.libsodium-vrf`, built from
    # input-output-hk/libsodium @ dbb48cc — the Cardano VRF fork implementing
    # ECVRF-ED25519-SHA512-Elligator2 (crypto_vrf_ietfdraft13_*). This is the
    # ONLY unavoidable native crypto dependency: rule 10 forbids rolling our
    # own crypto, and no pure-JVM library implements this VRF construction.
    iohkNix = {
      url = "github:input-output-hk/iohk-nix";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs = { self, nixpkgs, flake-utils, iohkNix }:
    flake-utils.lib.eachDefaultSystem (system:
      let
        pkgs = import nixpkgs {
          inherit system;
          # -> pkgs.libsodium-vrf (+ libblst, secp256k1) for M5 Plutus phase-2.
          overlays = [ iohkNix.overlays.crypto ];
        };

        # Java 25 LTS (Temurin/Adoptium). The "latest Java" for this project:
        # virtual threads, the Foreign Function & Memory API, sealed types and
        # pattern matching are all finalized here (Valhalla is still preview and
        # deliberately not relied upon).
        jdk = pkgs.temurin-bin-25;

        # Gradle 9.4 runs natively on JDK 25, so a single JDK serves both the
        # build tool and the compile/test toolchain.
        gradle = pkgs.gradle_9;
      in
      {
        devShells.default = pkgs.mkShell {
          name = "cardano-bean";

          packages = [
            jdk
            gradle
            # FFM binding generator for libsodium-vrf. Needed from M3 (VRF);
            # harmless to provide now.
            pkgs.jextract
            # The Cardano VRF libsodium fork (loaded via FFM at runtime, M3+).
            pkgs.libsodium-vrf
            pkgs.secp256k1
            # supranational/blst — BLS12-381 for the Plutus bls12_381_* builtins
            # (loaded via FFM at runtime, M5). Same library Cardano + PluC use,
            # so results are byte-identical. Ships libblst.dylib/.so (shared).
            pkgs.blst


            # VCS + project tooling.
            pkgs.git
            pkgs.gh
            pkgs.gnumake

            # Formatting / linting, driven by `make format` / `make lint`.
            pkgs.google-java-format
            pkgs.checkstyle
            pkgs.shellcheck
            pkgs.nixpkgs-fmt

            # Fetching network config + ad-hoc CBOR/JSON inspection.
            pkgs.jq
            pkgs.curl

            # CDDL conformance gate (`make cddl-check`): validate bean's CBOR
            # against the vendored Cardano wire grammars (cddl/specs/). The cddl
            # gem requires base64, which Ruby 3.4 dropped from the default gems
            # (and the nixpkgs cddl derivation does not propagate) — supply it.
            pkgs.cddl
            pkgs.rubyPackages.base64
          ];

          shellHook = ''
            export JAVA_HOME="${jdk}"
            export PATH="${jdk}/bin:$PATH"

            # Run Gradle as a one-shot process; no lingering daemon in the
            # ephemeral nix shell (keeps the dev environment reproducible).
            export GRADLE_OPTS="-Dorg.gradle.daemon=false"

            # Gradle discovers the JDK 25 toolchain from this env var, wired via
            # `org.gradle.java.installations.fromEnv=JDK25` in gradle.properties.
            export JDK25="${jdk}"

            # FFM (Panama) resolves native libraries at runtime via dlopen().
            # Point the dynamic loader at the VRF libsodium fork (used from M3).
            export CARDANO_BEAN_LIBSODIUM="${pkgs.libsodium-vrf}/lib"
            export CARDANO_BEAN_LIBSECP256K1="${pkgs.secp256k1}/lib"
            export CARDANO_BEAN_LIBBLST="${pkgs.blst}/lib"
          '' + (
            # macOS searches DYLD_*; Linux searches LD_LIBRARY_PATH.
            if pkgs.stdenv.isDarwin then ''
              export DYLD_FALLBACK_LIBRARY_PATH="$CARDANO_BEAN_LIBSODIUM:$CARDANO_BEAN_LIBSECP256K1:$CARDANO_BEAN_LIBBLST''${DYLD_FALLBACK_LIBRARY_PATH:+:$DYLD_FALLBACK_LIBRARY_PATH}"
            '' else ''
              export LD_LIBRARY_PATH="$CARDANO_BEAN_LIBSODIUM:$CARDANO_BEAN_LIBSECP256K1:$CARDANO_BEAN_LIBBLST''${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
            ''
          ) + ''
            echo "🫘 cardano-bean  ·  $(java -version 2>&1 | head -1)  ·  $(gradle --version 2>/dev/null | sed -n 's/^Gradle //p' | head -1 | xargs echo Gradle)"
          '';
        };

        formatter = pkgs.nixpkgs-fmt;
      });
}
