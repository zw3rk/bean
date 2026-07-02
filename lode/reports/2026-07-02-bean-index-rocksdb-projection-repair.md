---
type: Report
title: "bean-index preview RocksDB projection repair"
---

# bean-index preview RocksDB projection repair

Date: 2026-07-02

Host: `idx.kalxas.com`

Code revision: `5cc00bc1542f90a457b8e4f587071a8cdc2adf51`

Evidence directory on host:
`/srv/bean-index/leios-readiness/reports/rocksdb-projection-repair-5cc00bc15-20260702T011314Z`

## Local gates

- `nix develop --accept-flake-config -c gradle :bean-index:test` passed.
- `nix develop --accept-flake-config -c gradle :network-protocols:test` passed.
- `git diff --check` passed before commit.

## Remote repair

The live preview RocksDB projection manifest was stale:

- Before: slot `116256060`, hash
  `a3abc125b7c191f226d89b2812f6b7590041dd822ebe3ce37590ed0435f9b8de`.
- RocksDB index target: slot `116259761`, hash
  `bf6e5b815e26a06734e857cb27b9824dfb778e7d7c03f5d131c933ba498bec60`.

The first repair attempt failed closed because the configured
`/srv/bean-index/fg/preview-fg.db` ended at slot `115778452` and did not contain the
RocksDB target hash.

To avoid writing to the live service's ImmutableDB path, a Btrfs reflink clone was created:

`/srv/bean-index/leios-readiness/preview-fg-repair-5cc00bc15.db`

The clone was resumed with `:node-app:fromGenesisSync` and appended `15644` blocks with
`chainLinkViol=0` and `witnessViol=0`. After sync it contained both the manifest point and
the RocksDB target point.

The one-shot repair command then succeeded:

- Replayed from slot `116256060` to slot `116259761`.
- Applied `105` decoded blocks to the projection bundle.
- Wrote a fresh RocksDB projection manifest at slot `116259761`.

## Restart

The Linux bundle was built under:

`/srv/bean-index/leios-readiness/source-5cc00bc15/dist/cardano-bean-index-dev-linux-x86_64`

It was staged as the newest service bundle:

`/home/angerman/cardano-bean/dist/cardano-bean-index-5cc00bc15-linux-x86_64`

The temporary runtime drop-in was removed:

`/run/systemd/system/bean-index-preview.service.d/10-runtime-backend-lsm.conf`

`bean-index-preview.service` restarted with:

- `--backend=rocksdb`
- bundle `cardano-bean-index-5cc00bc15-linux-x86_64`
- `DropInPaths=` empty
- `projections=seeded`
- `RocksDB projection checkpoints enabled; slots=1000; seconds=60`

Post-restart checks returned HTTP `200`:

- local Kupo `/health`
- local Ogmios `/health`
- local Rich `/dex/pools`
- local UTxORPC `ReadTip`
- public `https://preview.idx.kalxas.com/health`
- public Rich `/rich/dex/pools`
- public Ogmios `queryNetwork/tip`
- public UTxORPC `ReadTip`
