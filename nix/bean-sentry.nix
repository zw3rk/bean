# nix/bean-sentry.nix
#
# The bean-sentry apps (ingest / enricher / fork-tracker / agent / validator), packaged from a
# PRE-BUILT `make sentry-dist` bundle rather than by building gradle inside the nix sandbox.
#
# Why fetch-and-wrap, not build-in-nix: gradle resolves its `kotlin-dsl` buildSrc plugin from the
# plugin portal, and gradle's JVM can't complete that TLS handshake inside the nix build sandbox
# (curl can; the JDK truststore flags don't take). So we build the bundle where gradle works
# (`nix develop -c make sentry-release`, i.e. the dev shell / CI), publish the tarball to a GitHub
# release, and here we just unpack it and bundle a JRE. This is the intended end-state: a FOD over
# the GitHub artifact — importers never rebuild gradle.
#
# The bundle is PLATFORM-INDEPENDENT (pure-JDK jars + a bash launcher); each system's package wraps
# it with that system's JDK 25 (wrapProgram --set-default JAVA_HOME), so one tarball serves all.
#
#   $out/sentry-ingest/bin/sentry-ingest   (+ lib/*.jar)   … and the other sentry apps
{ lib
, stdenv
, jdk                 # temurin-bin-25 — the bundled runtime JRE
, makeWrapper
, bundle              # the `make sentry-release` tarball: a fetchurl FOD (release) or a local path
}:

let
  apps = [
    "sentry-ingest"
    "sentry-enricher"
    "sentry-forktracker"
    "sentry-agent"
    "sentry-validator"
  ];
in
stdenv.mkDerivation {
  pname = "bean-sentry";
  version = "0";
  src = bundle;

  nativeBuildInputs = [ makeWrapper ];
  dontConfigure = true;
  dontBuild = true;

  # The tarball is `tar -C build/sentry-dist .`, so it unpacks to the <app>/ dirs at the root.
  sourceRoot = ".";

  installPhase = ''
    runHook preInstall
    mkdir -p $out
    for a in ${lib.concatStringsSep " " apps}; do
      cp -r "$a" "$out/$a"
      # Self-contained launcher: bundle the JRE (overridable via the environment).
      wrapProgram "$out/$a/bin/$a" --set-default JAVA_HOME ${jdk}
    done
    runHook postInstall
  '';

  meta = {
    description = "bean-sentry pipeline apps (ingest, enricher, fork-tracker, agent, validator) — pure JDK, JRE bundled";
    platforms = lib.platforms.unix;
  };
}
