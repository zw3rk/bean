# nix/bean-sentry-image.nix
#
# A minimal OCI image that runs ONE bean-sentry edge agent (one network per container — a single
# agent process speaks one N2N network). Built with nix `dockerTools.buildLayeredImage`: layered +
# reproducible, no Dockerfile. The image is package + a tiny userland (the gradle launcher is a bash
# script that calls coreutils; cacert for HTTPS to the ingest). The JRE is already bundled in the
# package, so there is no separate base image.
#
# Configure at runtime via the SENTRY_AGENT_OPTS env (the launcher forwards it as -D system props):
#   SENTRY_AGENT_OPTS="-Dsentry.network=mainnet -Dsentry.network.magic=764824073 \
#     -Dsentry.peers=relay1:3001,relay2:3001 -Dsentry.collector.url=https://intel.example \
#     -Dsentry.collector.token=… -Dsentry.profile=light-id -Dsentry.spool.dir=/data/spool \
#     -Dsentry.out.dir=/data/out"
# Mount an ephemeral volume/tmpfs at /data (the spool is just an upload buffer).
{ lib, dockerTools, buildEnv, bean-sentry, bashInteractive, coreutils, cacert }:

dockerTools.buildLayeredImage {
  name = "bean-sentry";
  tag = "latest";

  # Minimal userland on /bin + the CA bundle on /etc. `bean-sentry` (and its bundled JRE) is pulled
  # in automatically as the runtime closure of the Entrypoint store path.
  contents = buildEnv {
    name = "bean-sentry-image-root";
    paths = [ bashInteractive coreutils cacert ];
    pathsToLink = [ "/bin" "/etc" ];
  };

  config = {
    Entrypoint = [ "${bean-sentry}/sentry-agent/bin/sentry-agent" ];
    # Optional config file (config can come entirely from SENTRY_AGENT_OPTS); a missing file is fine.
    Cmd = [ "/data/sentry.properties" ];
    Env = [
      "PATH=/bin"
      "SSL_CERT_FILE=/etc/ssl/certs/ca-bundle.crt"
    ];
    WorkingDir = "/data";
  };
}
