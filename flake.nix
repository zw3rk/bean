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

    # wrangler ONLY (the coordinator-cf devShell): nixos-25.11 ships wrangler 4.62, the most recent
    # official channel that BUILDS on darwin (unstable's 4.93 fails an EBADF in its bundled tsup
    # build). Builds from source the first time, then local. The Worker has no npm runtime deps.
    nixpkgs-wrangler.url = "github:NixOS/nixpkgs/nixos-25.11";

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

  outputs = { self, nixpkgs, nixpkgs-wrangler, flake-utils, iohkNix }:
    flake-utils.lib.eachDefaultSystem
      (system:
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

          # R environment for bean-index profile report rendering.
          rProfileReports = pkgs.rWrapper.override {
            packages = with pkgs.rPackages; [
              dplyr
              ggplot2
              patchwork
              scales
              tidyr
            ];
          };

          # --- Cross-build Linux node bundles (Raspberry-Pi / RockPi aarch64-linux,
          # and x86_64-linux fleet boxes such as the ZW3RK colmena hosts) from ANY
          # host whose nix-daemon can build the target (e.g. an Apple-Silicon Mac
          # with the nix-darwin linux-builder). The application jars are
          # architecture-NEUTRAL (gradle builds them on the host); only the JDK and
          # the native crypto libs are arch-specific, and those come from nixpkgs.
          # See lode/runbooks/sbc-deployment.md.
          #
          # Factored as a function over the target `linuxSystem` ("aarch64-linux" /
          # "x86_64-linux") so both bundles share one recipe instead of two
          # copy-pasted derivations.
          mkBeanRuntimeLinux = linuxSystem:
            let
              linuxPkgs = import nixpkgs {
                system = linuxSystem;
                overlays = [ iohkNix.overlays.crypto ];
              };

              # Unzip-and-run launcher (Linux). Loads the bundled JDK + native libs by
              # absolute path; BEAN_JAVA_OPTS forwards JVM opts (e.g. heap on a small
              # board). `#!/usr/bin/env bash` keeps it relocatable (no /nix/store shebang).
              beanLinuxLauncher = linuxPkgs.writeText "cardano-bean" ''
                #!/usr/bin/env bash
                set -euo pipefail
                HERE="$(cd "$(dirname "$0")/.." && pwd)"
                # The JDK's own libs are resolved here (make-dist-cross.sh repoints the ELF
                # loader to the system ld-linux and strips the /nix/store rpaths, so the JVM
                # finds libjli/libjvm via this path; system glibc satisfies GLIBC<=2.33).
                export LD_LIBRARY_PATH="$HERE/jdk/lib:$HERE/jdk/lib/server''${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
                MAIN="''${BEAN_MAIN:-com.zw3rk.bean.node.FullNodeMain}"
                exec "$HERE/jdk/bin/java" --enable-native-access=ALL-UNNAMED \
                  ''${BEAN_JAVA_OPTS:-} \
                  -Dcardano.bean.libsodium.path="$HERE/lib-native/libsodium.so" \
                  -Dcardano.bean.libblst.path="$HERE/lib-native/libblst.so" \
                  -Dcardano.bean.libsecp256k1.path="$HERE/lib-native/libsecp256k1.so" \
                  -cp "$HERE/lib/*" "$MAIN" "$@"
              '';

              # libsodium-vrf WITHOUT the -debug output for the bundle. Two reasons: a
              # deployment bundle never needs debug symbols, AND the -debug source overlay's
              # read-only install-sh (0444) trips `patch-shebangs` on the nix-linux-builder's
              # virtiofs `/nix/store` — Apple virtiofs does not honor DAC_OVERRIDE, so the
              # uid-0 build cannot rewrite a read-only file in $out (root-caused 2026-06-19;
              # see lode/research/deployment/single-board-computer.md). The compiled VRF code
              # is unchanged; blst/secp256k1 have no -debug output, so they need no override.
              libsodiumVrfBundle = linuxPkgs.libsodium-vrf.overrideAttrs (_: { separateDebugInfo = false; });
            in
            # The architecture-specific runtime layer: the target linux JDK + the three
              # native crypto libs (deref'd to canonical names) + the launcher. The
              # arch-neutral jars are layered on top by `make dist-linux-<arch>`.
            linuxPkgs.runCommand "bean-runtime-linux-${linuxPkgs.stdenv.hostPlatform.parsed.cpu.name}" { } ''
              mkdir -p $out/jdk $out/lib-native $out/bin
              # Relocatable JDK: copy (not a /nix/store symlink) so it runs off this host.
              cp -RL ${linuxPkgs.temurin-bin-25}/. $out/jdk/
              # Real (deref'd) shared objects under the names the launcher points at —
              # sidesteps soname/version suffixes and dev-output split.
              install -m444 "$(find -L ${libsodiumVrfBundle}/lib -name 'libsodium.so*'   -type f | head -1)" $out/lib-native/libsodium.so
              install -m444 "$(find -L ${linuxPkgs.blst}/lib          -name 'libblst.so*'      -type f | head -1)" $out/lib-native/libblst.so
              install -m444 "$(find -L ${linuxPkgs.secp256k1}/lib     -name 'libsecp256k1.so*' -type f | head -1)" $out/lib-native/libsecp256k1.so
              install -m555 ${beanLinuxLauncher} $out/bin/cardano-bean
            '';

          beanRuntimeLinuxAarch64 = mkBeanRuntimeLinux "aarch64-linux";
          # x86_64-linux twin: the ZW3RK fleet's colmena hosts (e.g. node-1) are plain
          # x86_64-linux, so `colmena build` can consume this directly instead of the
          # ad-hoc `/root/bean-rt` runtime hand-built on node-1 during the 2026-07-19
          # cutover (see lode/handoff/2026-07-19-zw3rk-mainnet-bean-cutover.md).
          beanRuntimeLinuxX86_64 = mkBeanRuntimeLinux "x86_64-linux";
        in
        {
          packages.bean-runtime-linux-aarch64 = beanRuntimeLinuxAarch64;
          packages.bean-runtime-linux-x86_64 = beanRuntimeLinuxX86_64;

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
              # Relocate the cross-built Pi bundle's ELFs off /nix/store
              # (`make dist-linux-aarch64`; see scripts/make-dist-cross.sh).
              pkgs.patchelf


              # VCS + project tooling.
              pkgs.git
              # CUT-06 history rehearsal and secret scanning. Both versions are pinned by this
              # flake's nixpkgs lock (git-filter-repo 2.47.0; gitleaks 8.30.1 at the cut-engine
              # implementation SHA), so history mappings and scan behavior do not float with a
              # user's registry or host installation.
              pkgs.git-filter-repo
              pkgs.gitleaks
              pkgs.gh
              pkgs.gnumake
              # CUT-04 node distributions use the pinned GNU implementations for
              # sorted, fixed-mtime/owner tar archives and header-free gzip streams.
              pkgs.gnutar
              pkgs.gzip

              # Formatting / linting, driven by `make format` / `make lint`.
              pkgs.google-java-format
              pkgs.checkstyle
              pkgs.shellcheck
              pkgs.nixpkgs-fmt
              rProfileReports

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
              export CARDANO_BEAN_LIBSTDCXX="${pkgs.stdenv.cc.cc.lib}/lib"
            '' + (
              # macOS searches DYLD_*; Linux searches LD_LIBRARY_PATH.
              if pkgs.stdenv.isDarwin then ''
                export DYLD_FALLBACK_LIBRARY_PATH="$CARDANO_BEAN_LIBSODIUM:$CARDANO_BEAN_LIBSECP256K1:$CARDANO_BEAN_LIBBLST''${DYLD_FALLBACK_LIBRARY_PATH:+:$DYLD_FALLBACK_LIBRARY_PATH}"
              '' else ''
                export LD_LIBRARY_PATH="$CARDANO_BEAN_LIBSODIUM:$CARDANO_BEAN_LIBSECP256K1:$CARDANO_BEAN_LIBBLST:$CARDANO_BEAN_LIBSTDCXX''${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
              ''
            ) + ''
              echo "🫘 cardano-bean  ·  $(java -version 2>&1 | head -1)  ·  $(gradle --version 2>/dev/null | sed -n 's/^Gradle //p' | head -1 | xargs echo Gradle)"
            '';
          };

          formatter = pkgs.nixpkgs-fmt;

          # Tooling for the Cloudflare coordinator Worker (cloud/coordinator-cf): node + wrangler from
          # nix (no npm runtime deps, so deploy needs no node_modules). wrangler is pinned from
          # nixos-25.11 (4.62 — newest channel that builds on darwin). `make coordinator-cf-*`.
          devShells.coordinator-cf = pkgs.mkShell {
            name = "bean-sentry-coordinator-cf";
            packages = [ pkgs.nodejs nixpkgs-wrangler.legacyPackages.${system}.wrangler ];
            shellHook = ''
              echo "🧭 coordinator-cf  ·  node $(node --version)  ·  wrangler $(wrangler --version 2>/dev/null | head -1)"
            '';
          };

          # Tooling for deploying the edge agent to fly.io (cloud/sentry-fly): flyctl (a Go binary,
          # cached for darwin) + jq (scale.sh parses `fly machines list --json`). `make sentry-fly-*`.
          devShells.sentry-fly = pkgs.mkShell {
            name = "bean-sentry-fly";
            packages = [ pkgs.flyctl pkgs.jq ];
            shellHook = ''echo "✈️  sentry-fly  ·  flyctl $(fly version 2>/dev/null | head -1)"'';
          };

          # bean-sentry pipeline apps (ingest/enricher/fork-tracker/agent) — pure JDK, JRE bundled,
          # so importing systems need no JDK of their own. The NixOS module below runs these.
          #
          # Packaged as a FOD over the pre-built `make sentry-release` bundle, NOT by building gradle
          # in the nix sandbox (gradle can't TLS to the plugin portal there for its kotlin-dsl
          # buildSrc plugin). The bundle is built where gradle works — `nix develop -c make
          # sentry-release` (the .github workflow does this on a tag) — and published to a GitHub
          # release; here we just fetch + JRE-wrap it. Bump `version` + `hash` per release
          # (make sentry-release prints the hash). The bundle is platform-independent.
          packages.bean-sentry =
            let version = "4334ce13"; in
            pkgs.callPackage ./nix/bean-sentry.nix {
              inherit jdk;
              bundle = pkgs.fetchurl {
                url = "https://github.com/angerman/cardano-bean/releases/download/bean-sentry-${version}/bean-sentry-dist-${version}.tar.gz";
                hash = "sha256-VA1AyaI2vZn4XZtKe+1c1QvKZAZTEFXuhkqjqXvloEk=";
              };
            };

          # A minimal OCI image running one edge agent — for Fly.io / any container host. OCI images
          # are linux: build `.#packages.x86_64-linux.bean-sentry-image` → a loadable tarball
          # (`docker load < result`). On darwin this routes through the linux builder.
          packages.bean-sentry-image = pkgs.callPackage ./nix/bean-sentry-image.nix {
            inherit (self.packages.${system}) bean-sentry;
          };
        }) // {
      # System-independent output: the NixOS module an importing host wires in via
      #   imports = [ inputs.cardano-bean.nixosModules.bean-sentry ];
      #   services.bean-sentry.package = inputs.cardano-bean.packages.${system}.bean-sentry;
      nixosModules.bean-sentry = import ./nix/bean-sentry-module.nix;
    };
}
