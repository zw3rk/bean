# Turbo sync: catching up fast

"Turbo" in Bean means fetching **settled** history in parallel, out of order, from many sources,
instead of one block at a time from one peer. Settled history is everything more than `k` blocks
below the tip (`k` = 2160 on mainnet and preprod, 432 on preview). It cannot roll back, so its
blocks can be fetched in any order and checked in parallel. The last `k` blocks always go through
the normal follower, one by one, with full header checks and rollback handling.

There are three tools. Pick by what you start from:

| You have | Use | Status |
|---|---|---|
| A Mithril snapshot that is hours behind the tip | the settled catch-up stage in the node | off by default |
| Nothing but peers, and want the chain from genesis | `fromGenesisSync` (peer turbo) | tool, not the node's start path |
| A cardano-node ImmutableDB on disk, or an HTTP chunk mirror | `turboSync` (chunk bulk) | tool, not the node's start path |

## Limits (read first)

- **Mainnet from genesis is not done.** A full from-genesis mainnet sync with full historical
  validation, and its final ledger state compared with the chain across epoch boundaries, is an
  open release item. To start a node on mainnet, preprod or preview, use a Mithril snapshot
  ([mithril.md](mithril.md)).
- **History truncation is not done.** Running in constant disk space is an open release item.
  `--history-retention` and `--immutable-chunk` exist in the node and in `fromGenesisSync`, but
  bounded disk use, and rollback, chain-sync and serving inside the kept window, are not yet
  verified over a long run. The default keeps the whole chain.
- The two standalone tools need a Mithril aggregator: every chunk is checked against the network's
  certified digest list. They refuse the Leios testnet (magic 164) and devnets.

## Settled catch-up after a snapshot boot

A Mithril snapshot is usually some hours behind the tip. Without help, the follower validates that
gap block by block on one thread. The settled catch-up stage fetches the settled part of the gap,
`(snapshot point, quorum tip − k]`, in parallel from the configured peers, then runs the
follower's own checks and the follower's own store and fold on each batch. One code path changes
the ledger state, and one set of checks applies, either way. The follower takes over at the
handoff block.

This stage replaces the older "turbo residue" boot (`TurboResidueBoot`, `BEAN_TURBO_RESIDUE=1`),
which advanced the chain and UTxO directly and checked less than the follower. That path is gone
from the node: `BEAN_TURBO_RESIDUE` now only logs a warning, except that `0` or `false` forces the
stage off.

Turn it on with a JVM property:

```sh
BEAN_JAVA_OPTS="-Xmx5g -Dcardano.bean.sync.fastCatchUp=true" bin/cardano-bean \
  --network preprod --snapshot snapshots/preprod/ledger/<slot> \
  --peers preprod-node.play.dev.cardano.org:3001 --ledger-peers 20 ...
```

| Property | Default | Meaning |
|---|---|---|
| `cardano.bean.sync.fastCatchUp` | `false` | run the stage at boot |
| `cardano.bean.sync.fastCatchUp.budgetMinutes` | `180` | wall-clock budget; on expiry the follower takes the rest |

What it guarantees:

- It opens no connection you did not configure: it uses `--peers`, or the `--ledger-peers` set.
- It needs at least two responding peers. The tip it works to is the one a strict majority of
  peers confirm, and every batch boundary is confirmed by a majority before it is stored.
- It stores no block above `quorum tip − k`.
- A producer cannot forge while the stage runs: the forge gate sees the node as behind.
- Any early end (a refusal, a peer fault, the budget) is a warning, a count in
  `bean_sync_fast_catchup_fallback_total{reason}`, and the follower continues from the last stored
  block.
- It does nothing when the settled residue is below one fetch unit (1000 blocks), which is the case
  for a snapshot younger than about k + 1000 blocks (about 17.6 h on mainnet, 10.8 h on preview).
  The follower then starts from the snapshot point itself. On `v0.1.0-alpha.1` that start stalls in
  multi-peer mode; see [mithril.md, "If the first sync does not start"](mithril.md#if-the-first-sync-does-not-start-v010-alpha1).
  An older snapshot hid the stall, because the stage stored blocks first.

Before you rely on it, `make catch-up-parity` compares the stage with the normal follower on a real
span, offline, and fails on any difference in chain, UTxO, stake, governance or nonce state. See
[USAGE.md, catch-up parity gate](../USAGE.md#catch-up-parity-gate). Add
`-Dcardano.bean.sync.timers=true` to see where the time goes
([USAGE.md, sync timers](../USAGE.md#sync-timers)).

## From genesis over peers: `fromGenesisSync`

`FromGenesisSyncMain` builds a validated chain store from genesis over the N2N protocols. One
connection streams headers; many connections fetch block ranges in parallel; decoding and
validation run on all cores. The peers are the content source: no mirror is needed. Before it
contacts a peer, it certifies the network's digest list against a Mithril CardanoDatabase
certificate. Each chunk's files are rebuilt from the fetched blocks and must equal the certified
ones before its blocks are stored. The run ends at the certified tip.

```sh
nix develop -c gradle :node-app:fromGenesisSync -PsyncHeap=12g -PsyncArgs="\
  --magic 1 --peers preprod-node.play.dev.cardano.org:3001 --discover 20 \
  --db $PWD/work/preprod.immutabledb \
  --byron-genesis $PWD/config/preprod/byron-genesis.json \
  --shelley-genesis $PWD/config/preprod/shelley-genesis.json \
  --genesis-hash $(jq -r .ByronGenesisHash config/preprod/config.json)"
```

Gradle splits `-PsyncArgs` on spaces, so paths must not contain spaces.

Main options (the full list is in the class comment of `FromGenesisSyncMain`):

| Option | Meaning |
|---|---|
| `--host`, `--port`, `--magic` | one peer and the network (default: the mainnet backbone) |
| `--peers h:p,h:p` | seed the peer pool; `--discover n` grows it with PeerSharing |
| `--db <file>` | the store to build; a rerun resumes it |
| `--max <n>` | stop after `n` blocks |
| `--window <w>` | ChainSync pipeline and BlockFetch range size (default 1000) |
| `--byron-genesis`, `--shelley-genesis` | the genesis balances that start the UTxO fold |
| `--genesis-hash <hex>` | the Byron genesis hash (`ByronGenesisHash` in `config.json`); built in for mainnet. Without it, other networks check the chain start by shape only |
| `--digests-file`, `--digests-url`, `--aggregator` | where the digest list comes from (default: the network's public aggregator) |

Throughput is bound by the peers: seed many. A single peer is slow.

## From an ImmutableDB or a mirror: `turboSync`

`TurboChunkSyncMain` reads whole chunk files from a local cardano-node ImmutableDB (`--dir`) or an
HTTP mirror (`--mirror <baseUrl>`, files at `<baseUrl>/NNNNN.chunk`), in parallel. It checks every
chunk against the certified digest list before its blocks reach the store, seeds the genesis UTxO,
and folds the blocks with a sharded UTxO fold and a parallel witness check.

```sh
nix develop -c gradle :node-app:turboSync -PturboHeap=20g -PturboArgs="\
  --network mainnet --dir /data/cardano-node/db/immutable \
  --byron-genesis $PWD/config/mainnet/byron-genesis.json \
  --db $PWD/work/mainnet.immutabledb --fetch 8"
```

| Option | Meaning |
|---|---|
| `--dir <immutable>` or `--mirror <url>` | the chunk source; exactly one |
| `--network` | `mainnet`, `preprod` or `preview` (default `mainnet`): whose certified list applies |
| `--chunks <n>` | how many chunks (default: every certified chunk) |
| `--from-chunk <i>` | resume at chunk `i`; an empty `--db` must start at chunk 0 |
| `--fetch <n>` | parallel fetchers, 1 to 64 (default 8) |
| `--max-buffer-mb <n>` | memory the chunks in flight may hold (default 512, at most 4096) |
| `--fold-checkpoint <file>` | where the fold's UTxO is kept across runs (default `<db>.fold`) |
| `--genesis-hash <hex>` | check the first Byron boundary block against this hash |

## Phase-2 replay from genesis

To replay the chain from genesis with full Plutus (phase-2) validation, on a host that cannot hold
the whole ImmutableDB, use `GenesisReplayMain --mithril-stream`. It streams certified chunks from
the Mithril CDN, checks each against the digest list, and deletes it once read. Command and sizing:
[USAGE.md, Mithril full signer section](../USAGE.md#mithril-full-signer-optional-entities)
(the "From-genesis phase-2 replay, streaming" part).

## What these tools are not

They build and check a chain store. They do not start a full node. On mainnet, preprod and preview
the supported way to start a node is still a Mithril snapshot, with the settled catch-up stage as
an option for the gap.

Design notes: `lode/plan/turbo-p2p-sync.md`, `lode/plan/turbo-snapshot-residue.md`,
`lode/plan/sync-from-genesis.md`, `lode/plan/2026-10-07-fast-sync-node-default.md`.
