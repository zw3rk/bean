#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
NIX_BIN="${NIX_BIN:-nix}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

expr="$TMP/bean-sentry-module-eval.nix"
cat >"$expr" <<'EOF'
let
  root = builtins.getEnv "ROOT";
  attr = builtins.getEnv "ATTR";
  poolPairsUrl = builtins.getEnv "POOL_PAIRS_URL";
  refreshMillis = builtins.getEnv "REFRESH_MILLIS";
  staleMillis = builtins.getEnv "STALE_MILLIS";
  flake = builtins.getFlake ("path:" + root);
  system = "x86_64-linux";
  lib = flake.inputs.nixpkgs.lib;
  pkgs = import flake.inputs.nixpkgs { inherit system; };
  fakePackage = pkgs.runCommand "bean-sentry-fake" {} ''
    mkdir -p \
      $out/sentry-ingest/bin \
      $out/sentry-enricher/bin \
      $out/sentry-forktracker/bin \
      $out/sentry-agent/bin \
      $out/sentry-validator/bin
  '';
  ingestOverrides =
    lib.optionalAttrs (poolPairsUrl != "") {
      minswapV2PoolPairsUrl = poolPairsUrl;
    }
    // lib.optionalAttrs (refreshMillis != "") {
      minswapV2PoolPairsRefreshMillis = lib.toInt refreshMillis;
    }
    // lib.optionalAttrs (staleMillis != "") {
      minswapV2PoolPairsStaleMillis = lib.toInt staleMillis;
    };
  eval = lib.nixosSystem {
    inherit system;
    modules = [
      flake.nixosModules.bean-sentry
      ({ ... }: {
        networking.hostName = "bean-test";
        services.bean-sentry = {
          package = fakePackage;
          ingest = {
            enable = true;
          } // ingestOverrides;
        };
      })
    ];
  };
  service = eval.config.systemd.services.bean-sentry-ingest;
in
if attr == "opts" then
  service.environment.SENTRY_INGEST_OPTS
else if attr == "execStart" then
  builtins.toString service.serviceConfig.ExecStart
else
  throw "unknown ATTR '${attr}'"
EOF

eval_attr() {
  ATTR="$1" \
  ROOT="$ROOT" \
  POOL_PAIRS_URL="${POOL_PAIRS_URL:-}" \
  REFRESH_MILLIS="${REFRESH_MILLIS:-}" \
  STALE_MILLIS="${STALE_MILLIS:-}" \
    "$NIX_BIN" eval --accept-flake-config --impure --raw --file "$expr"
}

assert_contains() {
  local haystack="$1"
  local needle="$2"
  if [[ "$haystack" != *"$needle"* ]]; then
    printf 'expected output to contain: %s\noutput: %s\n' "$needle" "$haystack" >&2
    exit 1
  fi
}

assert_not_contains() {
  local haystack="$1"
  local needle="$2"
  if [[ "$haystack" == *"$needle"* ]]; then
    printf 'expected output not to contain: %s\noutput: %s\n' "$needle" "$haystack" >&2
    exit 1
  fi
}

pool_pairs_url="http://bean-index:8080/dex/minswap-v2/pool-pairs"
configured_opts="$(
  POOL_PAIRS_URL="$pool_pairs_url" \
  REFRESH_MILLIS=12345 \
  STALE_MILLIS=67890 \
    eval_attr opts
)"

assert_contains "$configured_opts" "-Dsentry.dex.minswap.v2.pool.pairs.url=$pool_pairs_url"
assert_contains "$configured_opts" "-Dsentry.dex.minswap.v2.pool.pairs.refresh.millis=12345"
assert_contains "$configured_opts" "-Dsentry.dex.minswap.v2.pool.pairs.stale.millis=67890"
assert_contains "$configured_opts" "-Dsentry.ingest.data.dir=/var/lib/bean-sentry"

default_opts="$(eval_attr opts)"
assert_not_contains "$default_opts" "-Dsentry.dex.minswap.v2.pool.pairs.url="
assert_contains "$default_opts" "-Dsentry.dex.minswap.v2.pool.pairs.refresh.millis=60000"
assert_contains "$default_opts" "-Dsentry.dex.minswap.v2.pool.pairs.stale.millis=300000"

exec_start="$(eval_attr execStart)"
assert_contains "$exec_start" "/sentry-ingest/bin/sentry-ingest /var/lib/bean-sentry/sentry-ingest.properties"

echo "bean-sentry-module-test: ok"
