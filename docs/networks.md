# Running Bean on each network

This guide shows how to run Bean as a relay or a block producer on mainnet, preprod, preview and
the Leios testnet (network magic 164). The examples use the pre-built distribution
(`bin/cardano-bean`), which runs on a system-installed Java 25 (see the
[README](../README.md#pre-built-distribution) for the install commands). The walkthrough notebook
[`notebooks/mithril-sync.nb`](../notebooks/mithril-sync.nb/) runs the snapshot boot and a following
relay end to end on preprod, preview or mainnet. From a source checkout, run the same flags with
`nix develop -c gradle :node-app:fullNode -PnodeArgs="<flags>"` (use absolute paths: the task runs
in `node-app/`).

Every flag is listed in [USAGE.md](../USAGE.md) and the man pages in [man/](man/). Most flags also
read a `BEAN_*` environment variable as their default (for example `BEAN_METRICS_PORT`); a flag on
the command line wins.

## The networks

| `--network` | Magic | Default upstream peer | Mithril aggregator | Snapshot boot |
|---|---|---|---|---|
| `mainnet` | 764824073 | `backbone.cardano.iog.io:3001` | `release-mainnet` | yes |
| `preprod` | 1 | `preprod-node.play.dev.cardano.org:3001` | `release-preprod` | yes |
| `preview` | 2 | `preview-node.play.dev.cardano.org:3001` | `pre-release-preview` | yes |
| `leios` | 164 | `leios-node.play.dev.cardano.org:3001` | none | no: boots from genesis |

`--network` also names the default state directory (`db/<network>`). Use `--db-dir` to put it
somewhere else; one directory per node. Two nodes on one host need two different `--db-dir`
values and two different ports.

## Configuration files

Bean takes one file on the command line, the Shelley genesis (`--shelley-genesis <file>`). It reads
the other files it needs from the **same directory**, by their standard names:

| File | Read for |
|---|---|
| `shelley-genesis.json` | system start, epoch length, network magic; the initial UTxO and stake on a chain with no snapshot |
| `config.json` | node settings Bean honours: `TxSubmissionLogicVersion`, `TxSubmissionInitDelay`, `EgressBudgetMbps`, `LeiosAdaptiveEndorsements`. `--node-config <file>` points elsewhere |
| `conway-genesis.json` | the governance seed (committee, thresholds, `govActionLifetime`) |
| `alonzo-genesis.json` | the Alonzo parameters, on a chain born in the Dijkstra era |
| `dijkstra-genesis.json` | `--leios` only: the Dijkstra parameters and the Leios generation. Required with `--leios` |

Download the published files for your network:

```sh
NET=preprod            # mainnet | preprod | preview
mkdir -p config/$NET
for f in config.json byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json; do
  curl -fsSL -o config/$NET/$f "https://book.play.dev.cardano.org/environments/$NET/$f"
done
```

For the Leios testnet the files are under `environments-pre/leios/`, and you also need
`dijkstra-genesis.json`:

```sh
mkdir -p config/leios
for f in config.json byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json dijkstra-genesis.json; do
  curl -fsSL -o config/leios/$f "https://book.play.dev.cardano.org/environments-pre/leios/$f"
done
```

Bean does **not** read `topology.json`. Give peers on the command line (see [Peers](#peers)).

## Ports and sockets

| Flag | Default | Use |
|---|---|---|
| `--listen <port>` | off | Accept inbound N2N connections and serve the chain. A relay needs it; open the port in your firewall |
| `--socket <path>` | `<db-dir>/node.socket` | The N2C Unix socket for `cardano-cli` and other local clients |
| `--metrics-port <port>` | off | Prometheus metrics on `/metrics` |
| `--metrics-bind <addr>` | loopback | The interface `/metrics` listens on. Name an address only for an off-box scraper |

`/metrics` has no authentication. By default it listens on loopback only. With `--metrics-bind
<addr>` the startup line names the real address and warns that the endpoint is open. The `/peers`
JSON (the node's peer graph) is served on a loopback bind only. To serve it on an off-box bind as
well, add `--peers-expose`. Do not do this on a block producer unless you mean to.

`cardano-cli` works for queries and transaction submission on mainnet, preprod and preview:

```sh
CARDANO_NODE_SOCKET_PATH=<db-dir>/node.socket cardano-cli query tip --testnet-magic 1   # or --mainnet
```

`cardano-cli` cannot query a Dijkstra ledger, so it does not work against the Leios testnet.

## Peers

- `--peers host:port[,host:port…]` makes Bean follow several peers and choose between their chains
  itself (Praos fork choice). Give one or more bootstrap peers.
- `--ledger-peers <n>` adds `n` stake-weighted relays of registered pools, taken from the ledger.
  It needs `--snapshot`, or a genesis boot on the Leios testnet. The production nodes use 20.
- `--peer-sharing-discovery` also asks connected peers for more peers. It is off by default.

Without `--peers` Bean follows the single default upstream peer of the network.

## Start from a Mithril snapshot

On mainnet, preprod and preview, start a node from a Mithril snapshot. Download it once:

```sh
bin/cardano-bean mithril-download --network $NET --db snapshots/$NET
ls snapshots/$NET/ledger        # one directory, named by its slot
```

Then start with `--snapshot snapshots/$NET/ledger/<slot>`. Bean verifies the snapshot against
Mithril's certificate chain and its bundled trust roots at every start. Pass the same `--snapshot`
on later starts too; the node resumes from its own state under `--db-dir`. Details, trust roots and
`--insecure-snapshot`: [mithril.md](mithril.md).

## Run a relay

A relay follows the chain, validates it and serves it. It does not forge.

```sh
BEAN_JAVA_OPTS="-Xmx5g -XX:+ExitOnOutOfMemoryError" bin/cardano-bean \
  --network $NET \
  --shelley-genesis config/$NET/shelley-genesis.json \
  --snapshot snapshots/$NET/ledger/<slot> \
  --db-dir /var/lib/bean/$NET \
  --peers <bootstrap peer from the table> --ledger-peers 20 \
  --listen 3001 \
  --metrics-port 12798
```

Use the heap size for your network from [Memory](#memory). Run the node under a supervisor
(systemd, launchd) that restarts it; `-XX:+ExitOnOutOfMemoryError` makes an out-of-memory error
end the process instead of leaving it half-alive. Raise the open-file limit (for example
`ulimit -n 8192`).

## Run a block producer

A block producer is a relay that also forges blocks for one or more registered stake pools.

### Keys

Bean reads the cardano-cli key files ("TextEnvelope" format). Put each pool in its own directory:

| File | Needed | Notes |
|---|---|---|
| `kes.skey` | yes | the hot KES signing key |
| `vrf.skey` | yes | the VRF signing key |
| `opcert.cert` | yes | the operational certificate, signed by the cold key |
| `vrf.vkey` | no | derived from `vrf.skey` when absent; checked against it when present |
| `cold.vkey` | no | derived from `opcert.cert` when absent; checked against it when present |

The **cold signing key never goes on the producer**. Create keys, register the pool and issue
operational certificates on an offline machine with `cardano-cli`, and copy only the files above.
At start Bean checks that `kes.skey` matches the certificate's hot key and that the cold signature
verifies; it refuses a pool whose keys do not match, instead of forging blocks nobody accepts.

An operational certificate is valid for `maxKESEvolutions × slotsPerKESPeriod` slots from its KES
period: 62 × 129,600 slots, about 93 days, with the mainnet genesis values. Issue a new KES key and
certificate (with the next counter) before it expires. At start Bean logs one `🔑 [kes]` line per
pool with the periods left, and a warning when the certificate is close to expiry or expired.
`cardano-cli query kes-period-info` also works against Bean's socket. Put the renewal date in your
calendar: an expired certificate only shows as missed blocks.

### Flags

```sh
BEAN_JAVA_OPTS="-Xmx5g -XX:+ExitOnOutOfMemoryError" bin/cardano-bean \
  --network $NET \
  --shelley-genesis config/$NET/shelley-genesis.json \
  --snapshot snapshots/$NET/ledger/<slot> \
  --db-dir /var/lib/bean/$NET \
  --producer --pool-keys /var/lib/bean/keys/pool1 \
  --peers <your relays and a bootstrap peer> --ledger-peers 20 \
  --listen 3001 \
  --metrics-port 12798 \
  --leadership-ical /var/lib/bean/$NET/leadership-next.ics
```

- `--producer` turns forging on. `--snapshot` is required.
- `--pool-keys` takes one or more key directories (comma-separated, or repeat the flag). Each pool
  forges with its own stake and keys over one shared chain database.
- `--leadership-ical <file>` writes the pool's leader slots for the next epoch as an iCalendar
  file, refreshed every epoch. It needs `--producer` and `--ledger-peers`.
- Do not pass `--protocol-major` on a public network. Bean takes the protocol version from the
  ledger, and refuses an explicit value on a public producer.

The production producers also use `--forge-spin-to-boundary --forge-spin-pre-boundary-ms 25`, which
wakes the forge loop precisely at the slot boundary at the cost of a short busy spin. See USAGE.md
for the forge veto flags (`--forge-veto`, `--forge-veto-ahead-fork`, `--forge-no-delivery-veto`
with `--forge-no-delivery-window-ms`); they are off by default.

A producer reaches the network through its relays: list your relays in `--peers`, and have your
relays list the producer. `--relay`, `--relay-auth-skey` and `--relay-auth-cert` connect a producer
behind NAT out to a Bean relay fleet. That relay software is not part of this repository.

## Memory

Set the heap with `-Xmx` (`BEAN_JAVA_OPTS` with the distribution launcher). These are the sizes the
production nodes run with today (2026-11); the mainnet row is measured (below):

| Network | Heap | Notes |
|---|---|---|
| preview | `-Xmx4g` | |
| preprod | `-Xmx5g` | 3 GB ran out of memory in the restart replay |
| Leios testnet | `-Xmx6g` | |
| mainnet | `-Xmx8g` on a 16 GB host | live heap at most 5.0 GB (measured, below); with `-Dcardano.bean.ledger.checkpoint=true` use `-Xmx14g` and 24 GB of RAM. The ZW3RK producer runs `-Xmx24g` |

After a restart, Bean replays the recent part of its own chain to rebuild its in-memory state. On
preview and preprod this replay takes about 30 to 45 seconds with the current build. Too small a
heap shows up here first: the node exits during the replay. Give the host free memory beyond the
heap for the off-heap UTxO store and the page cache.

Mainnet, measured 2026-11-22 (16 GB host, Temurin 25 and GraalVM 25, the live heap after a full GC,
a node started from a Mithril snapshot of epoch 666 and caught up across the 667, 668 and 669
boundaries, then stopped and restarted on the same database):

| Phase | Default | `-Dcardano.bean.ledger.checkpoint=true` |
|---|---|---|
| boot from a fresh snapshot to the tip | 4.5 GB | not measured |
| catch-up across three epoch boundaries | 5.0 GB | 8.9 GB |
| restart, replaying 53,000 local blocks | 4.3 GB | 10.1 GB (out of memory at `-Xmx10g`) |
| restart resuming from the checkpoint (`...checkpoint.trust=true`) | n/a | 10.5 GB (out of memory at `-Xmx10g`) |

The checkpoint feature keeps a second copy of the ledger's stake tracker, which doubles the
largest structure on the heap. It is off by default.

## Mainnet

Use the relay or producer commands above with `NET=mainnet` and `-Xmx8g`: a 16 GB host is enough to
boot from a Mithril snapshot, cross epoch boundaries and restart (see the measurements above). `cardano-cli` needs
`--mainnet` instead of `--testnet-magic`. Plan for a few hundred GB of disk if you keep the full
chain: the mainnet immutable chain alone is over 200 GB.

## Preprod and preview

Use the commands above with `NET=preprod` (magic 1) or `NET=preview` (magic 2). Preview uses
`-Xmx4g`, preprod `-Xmx5g`.

## Leios testnet (magic 164)

The Leios testnet runs the Dijkstra era and the Leios prototype. In Bean both are behind one flag,
`--leios`. Without it Bean is a Conway node and stops when the chain enacts protocol version 12.
With it, Bean refuses to start on a public network magic (mainnet, preprod, preview).

There is no Mithril aggregator for magic 164, so the node starts from the genesis files and syncs
from the network. Do not pass `--snapshot`.

Relay:

```sh
BEAN_JAVA_OPTS="-Xmx6g -XX:+ExitOnOutOfMemoryError" bin/cardano-bean \
  --network leios \
  --shelley-genesis config/leios/shelley-genesis.json \
  --db-dir /var/lib/bean/leios \
  --leios --leios-wire demo --leios-min-offer-lead 1200 \
  --peers leios-node.play.dev.cardano.org:3001 --ledger-peers 20 \
  --listen 3001 \
  --metrics-port 12798
```

Producer: add these flags.

```sh
  --producer --pool-keys /var/lib/bean/keys/pool1 \
  --leios-produce --protocol-major 12
```

- `--leios-wire demo` speaks the testnet's Leios mini-protocols. `cip` (the default with `--leios`)
  is for Bean-to-Bean networks; `none` follows and forges ranking blocks only.
- `--leios-min-offer-lead 1200` is the testnet's `LeiosMinOfferLead` from its `config.json`. Bean's
  default is 3600, and Bean does not read this setting from `config.json`, so pass it.
- `--leios-produce` forges endorser blocks, votes and certificates as well as ranking blocks.
- The testnet producer also runs with `--ledger-peer-min-distinct 5` and
  `--abandon-equal-height-fork`; see USAGE.md.
- To vote, a pool registers a Leios voting key: `make leios-key-cert POOL_KEYS=<dir>
  DIJKSTRA_GENESIS=config/leios/dijkstra-genesis.json` prints the certificate. You build, sign and
  submit the transaction yourself.

More Leios settings (`-Dcardano.bean.leios.*`) are in
[USAGE.md](../USAGE.md#leios-prototype-flag-and-mempool-capacity-fullnodemain).

## Metrics

With `--metrics-port <port>`, Bean serves Prometheus text on `http://<bind>:<port>/metrics`: chain
tip, block propagation and adoption, peer liveness, forge results, Mithril signer state, and JVM
resources. The node also prints a one-line summary to its log at intervals. For an off-box
Prometheus, bind a private interface with `--metrics-bind <addr>` and firewall the port.

`bean_blocks_adopted_total` counts the blocks this process adopted since it started, on every path
(follow, catch-up after a snapshot, fork switches, forged blocks). `bean_last_adopted_slot` is the
slot of the most recent of them. After a start or restart they read `0` and `-1` until the first
block is adopted, as cardano-node's `slotNum`/`blockNum` stay unset until its first chain change;
`cardano-cli query tip` shows the resumed tip meanwhile. Blocks the node already holds are not
adopted again: after a fresh snapshot a single-peer (`--target`) node re-follows blocks its store
already has while its ledger catches up, and those do not count (earlier versions counted them).
