---
type: Report
title: "bean-index LSM infra module update"
---

# bean-index LSM Infra Module Update

Date: 2026-06-26

External repository: `/Users/angerman/Projects/zw3rk/infra`

Commit:

- `b959471 feat(bean-index): default services to lsm backend`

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
