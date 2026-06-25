---
type: Report
title: "bean-index LSM infra module update"
---

# bean-index LSM Infra Module Update

Date: 2026-06-26

External repository: `/Users/angerman/Projects/zw3rk/infra`

Commit:

- `b959471 feat(bean-index): default services to lsm backend`
- `bd12677 test(bean-index): check generated backend commands`

## Summary

Updated `ops/modules/bean-index.nix` in the external infra repository so the three per-network
`bean-index-*` services default to the production LSM backend while retaining snapshot rollback
mode.

The change preserves the existing public ports, Caddy domains, service user, firewall ports, and
restart policy.

## Runtime Defaults

- `BEAN_BACKEND=lsm`
- `BEAN_LSM_DIR=/srv/bean-index/lsm/<net>/current`
- `BEAN_IMMUTABLEDB=/srv/bean-index/fg/<net>-fg.db`

The service command now emits backend-specific flags:

- LSM mode: `--backend="$BEAN_BACKEND" --lsm-dir="$BEAN_LSM_DIR" --immutabledb="$BEAN_IMMUTABLEDB"`
- Snapshot mode: `--backend=snapshot --snapshot=<latest snapshot under BEAN_SNAPSHOT_DIR>`

Added operator-started build services named `bean-index-lsm-build-<net>`. Each service builds a
new LSM generation under `/srv/bean-index/lsm/<net>/generations/<timestamp>` from the configured
ImmutableDB, then atomically publishes it by moving a prepared `.current.next` symlink into
`/srv/bean-index/lsm/<net>/current`.

## Snapshot Rollback

To roll a network service back to snapshot mode, set:

```nix
services.bean-index.backend = "snapshot";
```

The service will select the newest snapshot under:

```text
/home/angerman/cardano-bean/db/<net>/db/ledger
```

The existing public endpoint and port mappings remain unchanged, so rollback should not require DNS,
Caddy, firewall, or client changes.

## Validation

Evaluated the default preview service environment:

- `BEAN_BACKEND=lsm`
- `BEAN_LSM_DIR=/srv/bean-index/lsm/preview/current`
- `BEAN_IMMUTABLEDB=/srv/bean-index/fg/preview-fg.db`

Evaluated the same defaults for preprod and mainnet.

Evaluated snapshot override mode with:

```bash
nix eval --impure --json --expr 'let flake = builtins.getFlake "path:/Users/angerman/Projects/zw3rk/infra/ops"; cfg = flake.nixosConfigurations.idx.extendModules { modules = [{ services.bean-index.backend = "snapshot"; }]; }; in cfg.config.systemd.services.bean-index-preview.environment'
```

Verified the development-only missing-projection bypass assertion rejects
`services.bean-index.allowMissingProjections = true` unless
`services.bean-index.developmentAllowMissingProjections = true`.

Built generated-command checks:

```bash
nix build .#checks.x86_64-linux.bean-index-generated-command-lsm --no-link -L
nix build .#checks.x86_64-linux.bean-index-generated-command-snapshot --no-link -L
```

Evaluated preview build-service wiring:

- `ExecStart=/nix/store/...-bean-index-lsm-build/bin/bean-index-lsm-build`
- `Type=oneshot`
- `BEAN_LSM_ROOT=/srv/bean-index/lsm`
- `BEAN_IMMUTABLEDB=/srv/bean-index/fg/preview-fg.db`

## Preview Public Surface Recheck

Rechecked the generated preview service and Caddy public surface on 2026-06-26 before public
cutover.

Commands:

```bash
nix eval --impure --json --expr 'let flake = builtins.getFlake "path:/Users/angerman/Projects/zw3rk/infra/ops"; cfg = flake.nixosConfigurations.idx; in cfg.config.systemd.services.bean-index-preview.environment'
nix eval --impure --json --expr 'let flake = builtins.getFlake "path:/Users/angerman/Projects/zw3rk/infra/ops"; cfg = flake.nixosConfigurations.idx.extendModules { modules = [{ services.bean-index.backend = "snapshot"; }]; }; in cfg.config.systemd.services.bean-index-preview.environment'
nix eval --impure --raw --expr 'let flake = builtins.getFlake "path:/Users/angerman/Projects/zw3rk/infra/ops"; cfg = flake.nixosConfigurations.idx; in cfg.config.services.caddy.virtualHosts."preview.idx.kalxas.com".extraConfig'
nix eval --impure --raw --expr 'let flake = builtins.getFlake "path:/Users/angerman/Projects/zw3rk/infra/ops"; cfg = flake.nixosConfigurations.idx.extendModules { modules = [{ services.bean-index.backend = "snapshot"; }]; }; in cfg.config.services.caddy.virtualHosts."preview.idx.kalxas.com".extraConfig'
nix eval --impure --json --expr 'let flake = builtins.getFlake "path:/Users/angerman/Projects/zw3rk/infra/ops"; cfg = flake.nixosConfigurations.idx; in cfg.config.networking.firewall.allowedTCPPorts'
```

Result:

- LSM default has `BEAN_BACKEND=lsm`.
- Snapshot override has `BEAN_BACKEND=snapshot`.
- Both modes keep preview listener env values unchanged:
  - `BEAN_KUPO=1442`
  - `BEAN_OGMIOS=1337`
  - `BEAN_WS=1338`
  - `BEAN_UTXORPC=50051`
  - `BEAN_RICH=1443`
- Both modes keep the public virtual host `preview.idx.kalxas.com`.
- Both modes keep the same Caddy reverse proxies:
  - `/ogmios` WebSocket to `127.0.0.1:1338`
  - `/ogmios` HTTP to `127.0.0.1:1337`
  - `/utxorpc` to `127.0.0.1:50051`
  - `/rich` to `127.0.0.1:1443`
  - catch-all Kupo route to `127.0.0.1:1442`
- Firewall public ports remain `[22,80,443,5201]`; no bean-index backend port is newly exposed.
