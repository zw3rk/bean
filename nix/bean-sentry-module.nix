# nix/bean-sentry-module.nix
#
# NixOS module for the bean-sentry pipeline. Exposed by the flake as
# `nixosModules.bean-sentry`; an importing host sets `services.bean-sentry.package` to the flake's
# `packages.<system>.bean-sentry` (which bundles its own JRE 25, so the host needs no JDK).
#
#   • CENTRAL pipeline (the intelligence box): ingest → enricher → fork-tracker.
#     ingest receives batched observations over HTTP (loopback; front with caddy/nginx for TLS/mTLS)
#     and writes a content-addressed object store + events.jsonl + events.cbor.log; enricher decodes
#     captured blocks/txs to tx-ids; fork-tracker replays the event feed into a per-network DAG. The
#     JSONL loads straight into ClickHouse (config/sentry-clickhouse/).
#
#   • EDGE agents: `services.bean-sentry.agents.<name>` — ONE systemd unit per network. A single
#     agent process speaks exactly ONE N2N network (one tag + one magic, stamped on every event), so
#     to collect preview AND mainnet AND leios you run one agent each, all uploading to the same
#     multi-network ingest, which keeps them apart by the per-event `network` tag.
{ config, lib, pkgs, ... }:

let
  cfg = config.services.bean-sentry;
  inherit (lib) mkOption mkEnableOption mkIf types literalExpression mapAttrs' nameValuePair;

  # The gradle installDist launcher honours JAVA_HOME and a per-app <APP>_OPTS for JVM flags.
  # applicationName "sentry-ingest" → SENTRY_INGEST_OPTS (uppercase, '-'→'_').
  optsEnvVar = app: (lib.toUpper (builtins.replaceStrings [ "-" ] [ "_" ] app)) + "_OPTS";

  # The app overlays -Dsentry.<key>=<value> over its (optional) .properties file. All non-secret
  # config goes through here.
  dProps = props:
    lib.concatStringsSep " "
      (lib.mapAttrsToList (k: v: "-Dsentry.${k}=${toString v}")
        (lib.filterAttrs (_: v: v != null && v != "") props));

  # The package's launchers already bake in a JRE (--set-default JAVA_HOME). Only override it if the
  # operator explicitly set jrePackage.
  jreEnv = lib.optionalAttrs (cfg.jrePackage != null) { JAVA_HOME = "${cfg.jrePackage}"; };

  hardening = {
    User = cfg.user;
    Group = cfg.group;
    StateDirectory = baseNameOf cfg.stateDir;
    NoNewPrivileges = true;
    ProtectSystem = "strict";
    ProtectHome = true;
    PrivateTmp = true;
    ReadWritePaths = [ cfg.stateDir ];
    Restart = "on-failure";
    RestartSec = 5;
  };

  mkPipelineService = { app, description, props, extraOpts ? "", execStartPre ? null }: {
    inherit description;
    wantedBy = [ "multi-user.target" ];
    after = [ "network.target" ];
    environment = jreEnv // { "${optsEnvVar app}" = "${dProps props} ${extraOpts}"; };
    serviceConfig = hardening // {
      ExecStart = "${cfg.package}/${app}/bin/${app} ${cfg.stateDir}/${app}.properties";
    } // lib.optionalAttrs (execStartPre != null) { ExecStartPre = execStartPre; };
  };

  agentService = name: a:
    let
      agentDir = "${cfg.stateDir}/agents/${name}";
      props = {
        "sensor.id" = if a.sensorId != null then a.sensorId else "${config.networking.hostName}-${name}";
        "network" = a.network;
        "network.magic" = a.magic; # null for preview/preprod/mainnet (auto-resolved)
        "profile" = a.profile;
        "peers" = lib.concatStringsSep "," a.peers;
        "spool.dir" = "${agentDir}/spool";
        "out.dir" = "${agentDir}/out";
        "collector.url" = a.collectorUrl;
        "target.peers" = a.targetPeers;
      } // a.extraSettings;
    in
    nameValuePair "bean-sentry-agent-${name}" {
      description = "bean-sentry edge agent — ${a.network} (magic ${if a.magic != null then toString a.magic else "auto"})";
      wantedBy = [ "multi-user.target" ];
      after = [ "network-online.target" ];
      wants = [ "network-online.target" ];
      preStart = "mkdir -p ${agentDir}/spool ${agentDir}/out";
      environment = jreEnv // { SENTRY_AGENT_OPTS = dProps props; };
      serviceConfig = hardening // {
        ExecStart = "${cfg.package}/sentry-agent/bin/sentry-agent ${agentDir}/sentry.properties";
      };
    };

  # The deep dry-run validator — ONE systemd unit per network (ADR-0025): it bootstraps a live UTxO +
  # pparams from that network's snapshot, evolves it along the winning chain, judges captured txs, and
  # writes tx_validation_result.jsonl (loaded by config/sentry-clickhouse/load.sh).
  validatorService = name: v:
    let
      vdir = "${cfg.stateDir}/validated/${name}";
      props = {
        "validator.network" = v.network;
        "validator.network.id" = v.networkId;
        "validator.snapshot.dir" = v.snapshotDir;
        "validator.lsm.dir" = "${vdir}/utxo";
        "validator.data.dir" = cfg.stateDir;
        "validator.out.dir" = vdir;
        "validator.coordinator.url" = v.coordinatorUrl;
        "validator.node.id" = if v.nodeId != null then v.nodeId else "${config.networking.hostName}-${name}";
        "validator.interval.millis" = v.intervalMillis;
      } // v.extraSettings;
    in
    nameValuePair "bean-sentry-validator-${name}" {
      description = "bean-sentry deep dry-run validator — ${v.network}";
      wantedBy = [ "multi-user.target" ];
      after = [ "network-online.target" ];
      wants = [ "network-online.target" ];
      preStart = "mkdir -p ${vdir}/utxo";
      environment = jreEnv // { SENTRY_VALIDATOR_OPTS = dProps props; };
      serviceConfig = hardening // {
        ExecStart = "${cfg.package}/sentry-validator/bin/sentry-validator ${vdir}/sentry-dryrun.properties";
      };
    };

  validatorOpts = { name, ... }: {
    options = {
      network = mkOption { type = types.str; example = "preview"; description = "Network tag (matches the agents' tag) — the analytics partition + the feed filter."; };
      networkId = mkOption { type = types.int; default = 0; description = "0 testnet (preview/preprod) / 1 mainnet."; };
      snapshotDir = mkOption { type = types.str; example = "/var/lib/bean/preview/snapshot"; description = "A bean/Mithril snapshot dir (state + tables), kept fresh by a co-located node — bootstraps the UTxO + pparams and is re-read for pparams currency (§3b). A path string (NOT a store path — it is large + operator-managed)."; };
      coordinatorUrl = mkOption { type = types.str; example = "https://sentry-coordinator.example"; description = "Coordinator base URL where block + tx bodies are fetched (R2)."; };
      nodeId = mkOption { type = types.nullOr types.str; default = null; description = "validator_node_id stamped on verdicts; defaults to <hostname>-<name>."; };
      intervalMillis = mkOption { type = types.int; default = 30000; description = "Poll cadence (0 = one-shot backfill)."; };
      extraSettings = mkOption { type = types.attrsOf (types.either types.str types.int); default = { }; description = "Extra validator.<key> overrides for this network."; };
    };
  };

  agentOpts = { name, ... }: {
    options = {
      network = mkOption {
        type = types.str;
        example = "leios";
        description = "Network tag (the analytics partition key): preview/preprod/mainnet/leios/any.";
      };
      magic = mkOption {
        type = types.nullOr types.int;
        default = null;
        example = 164;
        description = "Handshake magic. Leave null for preview/preprod/mainnet; REQUIRED for any other tag.";
      };
      peers = mkOption {
        type = types.listOf types.str;
        default = [ ];
        example = literalExpression ''[ "preview-node.world.dev.cardano.org:30002" ]'';
        description = "Seed peers (host:port); PeerSharing discovers the rest.";
      };
      profile = mkOption {
        type = types.enum [ "light-body" "light-id" ];
        default = "light-body";
        description = "Capture profile (light-body = ids+bodies+headers; light-id = ids+headers only).";
      };
      collectorUrl = mkOption {
        type = types.str;
        default = "http://127.0.0.1:${toString cfg.ingest.port}";
        description = "bean-sentry-ingest base URL this agent uploads to.";
      };
      sensorId = mkOption {
        type = types.nullOr types.str;
        default = null;
        description = "Stable sensor id; defaults to <hostname>-<name>.";
      };
      targetPeers = mkOption {
        type = types.int;
        default = 10;
        description = "How many peers to follow concurrently on this network.";
      };
      extraSettings = mkOption {
        type = types.attrsOf (types.either types.str types.int);
        default = { };
        description = "Extra sentry.<key> overrides for this agent.";
      };
    };
  };
in
{
  options.services.bean-sentry = {
    package = mkOption {
      type = types.package;
      description = "The sentry bundle — the flake's packages.<system>.bean-sentry (JRE bundled).";
      example = literalExpression "inputs.cardano-bean.packages.\${system}.bean-sentry";
    };

    jrePackage = mkOption {
      type = types.nullOr types.package;
      default = null;
      description = "Override the JRE (the package already bundles one >= 25). If set, must be >= 25.";
    };

    stateDir = mkOption {
      type = types.path;
      default = "/var/lib/bean-sentry";
      description = "Shared state root (ingest object store + JSONL feeds + enriched/fork outputs).";
    };

    user = mkOption { type = types.str; default = "bean-sentry"; description = "Service user."; };
    group = mkOption { type = types.str; default = "bean-sentry"; description = "Service group."; };

    ingest = {
      enable = mkEnableOption "the central ingest collector";
      port = mkOption { type = types.port; default = 8666; description = "HTTP listen port (loopback)."; };
      host = mkOption { type = types.str; default = "127.0.0.1"; description = "Bind address (keep loopback; front with caddy)."; };
      maxBodyBytes = mkOption { type = types.int; default = 64 * 1024 * 1024; description = "Max request body."; };
      authTokenFile = mkOption {
        type = types.nullOr types.path;
        default = null;
        description = "File with the bearer token required on /v1/ingest/batch (e.g. an agenix secret). Rendered into a 0600 properties file at start — kept off the store and out of `ps`.";
      };
      clickhouseUrl = mkOption {
        type = types.str;
        default = "";
        example = "http://127.0.0.1:8123";
        description = "ClickHouse HTTP URL. Empty disables direct ingest-to-ClickHouse streaming.";
      };
      clickhouseDatabase = mkOption {
        type = types.str;
        default = "sentry";
        description = "ClickHouse database used by sentry-ingest when clickhouseUrl is set.";
      };
      clickhouseTable = mkOption {
        type = types.str;
        default = "events";
        description = "ClickHouse events table used by sentry-ingest when clickhouseUrl is set.";
      };
      clickhouseUser = mkOption {
        type = types.str;
        default = "";
        description = "ClickHouse user used by sentry-ingest when clickhouseUrl is set.";
      };
      clickhousePasswordFile = mkOption {
        type = types.nullOr types.path;
        default = null;
        description = "File containing the ClickHouse password. Rendered into the runtime properties file, not JVM args.";
      };
      chainhubUrl = mkOption {
        type = types.str;
        default = "";
        example = "https://sentry-api.kalxas.com";
        description = "Cloudflare Chain Hub base URL. Set with chainhubTokenFile to push live stream updates and pending-order overlays.";
      };
      chainhubTokenFile = mkOption {
        type = types.nullOr types.path;
        default = null;
        description = "File containing the Chain Hub bearer token. Rendered into the runtime properties file, not JVM args.";
      };
      coordinatorUrl = mkOption {
        type = types.str;
        default = "";
        example = "https://coordinator.kalxas.com";
        description = "Coordinator base URL used by sentry-ingest to fetch raw tx bodies for pending-order detection.";
      };
      minswapV2PoolPairsUrl = mkOption {
        type = types.str;
        default = "";
        example = "http://127.0.0.1:8080/dex/minswap-v2/pool-pairs";
        description = "bean-index Minswap V2 pool-pair snapshot endpoint. Empty keeps V2 pending orders visible without decoded pair intent.";
      };
      minswapV2PoolPairsRefreshMillis = mkOption {
        type = types.int;
        default = 60000;
        description = "Out-of-band refresh cadence for the sentry-ingest Minswap V2 pool-pair cache.";
      };
      minswapV2PoolPairsStaleMillis = mkOption {
        type = types.int;
        default = 300000;
        description = "Maximum age for a successful Minswap V2 pool-pair cache refresh before intent decoding fails closed.";
      };
    };

    enricher = {
      enable = mkEnableOption "the structural enricher (raw block/tx → tx-ids)";
      intervalMillis = mkOption { type = types.int; default = 5000; description = "Poll cadence (0 = one-shot)."; };
    };

    forktracker = {
      enable = mkEnableOption "the fork-tracker (per-network block DAG → fork_events.jsonl)";
      intervalMillis = mkOption { type = types.int; default = 5000; description = "Poll cadence (0 = one-shot)."; };
    };

    validators = mkOption {
      type = types.attrsOf (types.submodule validatorOpts);
      default = { };
      description = "Deep dry-run validators — ONE per network (ADR-0025); each needs a co-located snapshot + the coordinator URL.";
      example = literalExpression ''
        {
          preview = { network = "preview"; networkId = 0; snapshotDir = "/var/lib/bean/preview/snapshot"; coordinatorUrl = "https://sentry-coordinator.example"; };
        }
      '';
    };

    agents = mkOption {
      type = types.attrsOf (types.submodule agentOpts);
      default = { };
      description = "Edge capture agents — ONE per network (a single agent process = one network).";
      example = literalExpression ''
        {
          preview = { network = "preview"; peers = [ "preview-node.world.dev.cardano.org:30002" ]; };
          leios   = { network = "leios"; magic = 164; peers = [ "leios-node.play.dev.cardano.org:3001" ]; };
        }
      '';
    };
  };

  config = mkIf (cfg.ingest.enable || cfg.enricher.enable || cfg.forktracker.enable || cfg.agents != { } || cfg.validators != { }) {
    users.users.${cfg.user} = mkIf (cfg.user == "bean-sentry") {
      isSystemUser = true;
      group = cfg.group;
      home = cfg.stateDir;
      description = "bean-sentry pipeline";
    };
    users.groups.${cfg.group} = mkIf (cfg.group == "bean-sentry") { };

    systemd.tmpfiles.rules = [
      "d ${cfg.stateDir} 0750 ${cfg.user} ${cfg.group} - -"
      "d ${cfg.stateDir}/enriched 0750 ${cfg.user} ${cfg.group} - -"
      "d ${cfg.stateDir}/forks 0750 ${cfg.user} ${cfg.group} - -"
      "d ${cfg.stateDir}/agents 0750 ${cfg.user} ${cfg.group} - -"
      "d ${cfg.stateDir}/validated 0750 ${cfg.user} ${cfg.group} - -"
    ];

    systemd.services = lib.mkMerge [
      (mkIf cfg.ingest.enable {
        bean-sentry-ingest = mkPipelineService {
          app = "sentry-ingest";
          description = "bean-sentry central ingest collector";
          props = {
            "ingest.host" = cfg.ingest.host;
            "ingest.port" = cfg.ingest.port;
            "ingest.data.dir" = cfg.stateDir;
            "ingest.max.body.bytes" = cfg.ingest.maxBodyBytes;
            "clickhouse.url" = cfg.ingest.clickhouseUrl;
            "clickhouse.database" = cfg.ingest.clickhouseDatabase;
            "clickhouse.table" = cfg.ingest.clickhouseTable;
            "clickhouse.user" = cfg.ingest.clickhouseUser;
            "chainhub.url" = cfg.ingest.chainhubUrl;
            "coordinator.url" = cfg.ingest.coordinatorUrl;
            "dex.minswap.v2.pool.pairs.url" = cfg.ingest.minswapV2PoolPairsUrl;
            "dex.minswap.v2.pool.pairs.refresh.millis" = cfg.ingest.minswapV2PoolPairsRefreshMillis;
            "dex.minswap.v2.pool.pairs.stale.millis" = cfg.ingest.minswapV2PoolPairsStaleMillis;
          };
          execStartPre =
            if cfg.ingest.authTokenFile == null
              && cfg.ingest.clickhousePasswordFile == null
              && cfg.ingest.chainhubTokenFile == null then null
            else
              pkgs.writeShellScript "bean-sentry-ingest-pre" ''
                umask 077
                tmp="${cfg.stateDir}/sentry-ingest.properties.tmp"
                : > "$tmp"
                ${lib.optionalString (cfg.ingest.authTokenFile != null) ''
                  printf 'ingest.auth.token=%s\n' "$(cat ${cfg.ingest.authTokenFile})" >> "$tmp"
                ''}
                ${lib.optionalString (cfg.ingest.clickhousePasswordFile != null) ''
                  printf 'clickhouse.password=%s\n' "$(cat ${cfg.ingest.clickhousePasswordFile})" >> "$tmp"
                ''}
                ${lib.optionalString (cfg.ingest.chainhubTokenFile != null) ''
                  printf 'chainhub.token=%s\n' "$(cat ${cfg.ingest.chainhubTokenFile})" >> "$tmp"
                ''}
                mv "$tmp" ${cfg.stateDir}/sentry-ingest.properties
              '';
        };
      })

      (mkIf cfg.enricher.enable {
        bean-sentry-enricher = mkPipelineService {
          app = "sentry-enricher";
          description = "bean-sentry enricher (raw block/tx → tx-ids)";
          props = {
            "enricher.data.dir" = cfg.stateDir;
            "enricher.out.dir" = "${cfg.stateDir}/enriched";
            "enricher.interval.millis" = cfg.enricher.intervalMillis;
          };
        };
      })

      (mkIf cfg.forktracker.enable {
        bean-sentry-forktracker = mkPipelineService {
          app = "sentry-forktracker";
          description = "bean-sentry fork-tracker (per-network block DAG)";
          props = {
            "forktracker.data.dir" = cfg.stateDir;
            "forktracker.out.dir" = "${cfg.stateDir}/forks";
            "forktracker.interval.millis" = cfg.forktracker.intervalMillis;
          };
        };
      })

      (mapAttrs' agentService cfg.agents)

      (mapAttrs' validatorService cfg.validators)
    ];

    assertions = [
      {
        assertion = cfg.jrePackage == null || lib.versionAtLeast (cfg.jrePackage.version or "0") "25";
        message = "services.bean-sentry.jrePackage, if set, must be a JDK >= 25 (the apps are Java-25 bytecode).";
      }
    ] ++ lib.mapAttrsToList
      (name: a: {
        assertion = a.magic != null || builtins.elem a.network [ "preview" "preprod" "mainnet" ];
        message = "services.bean-sentry.agents.${name}: network '${a.network}' is not well-known — set its magic.";
      })
      cfg.agents;
  };
}
