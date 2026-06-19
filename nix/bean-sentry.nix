# nix/bean-sentry.nix
#
# STATUS: the NixOS module (nix/bean-sentry-module.nix) is verified and ready. This gradle FOD
# build is NOT yet green: inside the nix sandbox gradle fails to resolve its bundled `kotlin-dsl`
# plugin for buildSrc (it only searches the plugin portal and 404s). Ruled out: TLS/cacert, HOME,
# JDK version (9.4.1 ↔ kotlin-dsl 6.5.2 match). The dev shell resolves it fine. Needs the project's
# gradle-in-nix approach (e.g. gradle2nix, or a populated offline plugin cache) or a build on the
# x86_64-linux target. Interim build path: `make sentry-dist`. Pin depsHash on the first green build.
#
# The four bean-sentry apps (ingest / enricher / fork-tracker / agent) built from this repo as
# gradle `installDist` bundles, laid out like `make sentry-dist`:
#
#   $out/sentry-ingest/bin/sentry-ingest      (+ lib/*.jar)
#   $out/sentry-enricher/bin/sentry-enricher
#   $out/sentry-forktracker/bin/sentry-forktracker
#   $out/sentry-agent/bin/sentry-agent
#
# All four are PURE JDK (no native — none link crypto-ffi-sodium), so this is self-contained: the
# JDK is BUNDLED into each launcher (wrapProgram --set-default JAVA_HOME), and the apps run on any
# Linux without a JDK in the importing system's nixpkgs. The NixOS module just runs the launchers.
#
# Gradle's dependencies are fetched once into a fixed-output derivation (`deps`); pin `depsHash` on
# the first `nix build` (leave lib.fakeHash → build → copy the printed `got:` hash). The deps are
# platform-independent jars, so the hash is shared across systems.
{ lib
, stdenv
, gradle              # gradle_9 (runs on JDK 25)
, jdk                 # temurin-bin-25 — build toolchain AND the bundled runtime JRE
, makeWrapper
, cacert              # CA bundle: gradle needs it for HTTPS to the plugin portal / maven central
, src
, depsHash ? lib.fakeHash
}:

let
  apps = [ "sentry-ingest" "sentry-enricher" "sentry-forktracker" "sentry-agent" ];
  installTasks = lib.concatMapStringsSep " " (a: ":${a}:installDist") apps;

  # Common gradle invocation: offline-friendly, no daemon, JDK 25 toolchain via the JDK25 env var
  # (cardano-bean's gradle.properties sets org.gradle.java.installations.fromEnv=JDK25).
  # Make every JVM (gradle AND its workers, which do plugin resolution) trust the portal/maven CA.
  # JAVA_TOOL_OPTIONS is inherited by subprocesses; GRADLE_OPTS only reaches the main JVM.
  trustStore = "-Djavax.net.ssl.trustStore=${jdk}/lib/security/cacerts -Djavax.net.ssl.trustStorePassword=changeit";

  gradleSetup = ''
    export HOME="$NIX_BUILD_TOP"
    export JDK25=${jdk}
    export JAVA_HOME=${jdk}
    export GRADLE_USER_HOME="$NIX_BUILD_TOP/.gradle"
    export SSL_CERT_FILE=${cacert}/etc/ssl/certs/ca-bundle.crt
    export JAVA_TOOL_OPTIONS="${trustStore}"
    gradleFlags="--no-daemon --console=plain --offline -x test -x spotlessCheck -x checkstyleMain"
  '';

  deps = stdenv.mkDerivation {
    pname = "bean-sentry-deps";
    version = "0";
    inherit src;
    nativeBuildInputs = [ gradle jdk cacert ];
    buildPhase = ''
      runHook preBuild
      export HOME="$NIX_BUILD_TOP"
      export JDK25=${jdk} JAVA_HOME=${jdk}
      export GRADLE_USER_HOME="$NIX_BUILD_TOP/.gradle"
      export SSL_CERT_FILE=${cacert}/etc/ssl/certs/ca-bundle.crt
      export JAVA_TOOL_OPTIONS="${trustStore}"
      # Resolve every dependency the installDist tasks need (network allowed in an FOD).
      gradle --no-daemon --console=plain -x test ${installTasks}
      runHook postBuild
    '';
    installPhase = ''
      runHook preInstall
      mkdir -p $out
      cp -r "$GRADLE_USER_HOME/caches/modules-2" $out/
      # Drop volatile, machine-specific bits so the output hash is reproducible.
      find $out -type f \( -name '*.lock' -o -name '*.bin' -o -name 'gc.properties' \) -delete
      runHook postInstall
    '';
    outputHashMode = "recursive";
    outputHashAlgo = "sha256";
    outputHash = depsHash;
  };
in
stdenv.mkDerivation {
  pname = "bean-sentry";
  version = "0";
  inherit src;

  nativeBuildInputs = [ gradle jdk makeWrapper cacert ];

  buildPhase = ''
    runHook preBuild
    ${gradleSetup}
    mkdir -p "$GRADLE_USER_HOME/caches"
    cp -r ${deps}/modules-2 "$GRADLE_USER_HOME/caches/"
    chmod -R u+w "$GRADLE_USER_HOME"
    gradle $gradleFlags ${installTasks}
    runHook postBuild
  '';

  installPhase = ''
    runHook preInstall
    mkdir -p $out
    for a in ${lib.concatStringsSep " " apps}; do
      cp -r "$a/build/install/$a" "$out/$a"
      # Bundle the JRE so the launcher is self-contained (overridable: --set-default).
      wrapProgram "$out/$a/bin/$a" --set-default JAVA_HOME ${jdk}
    done
    runHook postInstall
  '';

  meta = {
    description = "bean-sentry pipeline apps (ingest, enricher, fork-tracker, agent) — pure JDK, JRE bundled";
    platforms = lib.platforms.unix;
  };
}
