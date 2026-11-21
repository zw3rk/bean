<p align="center">
  <img src="docs/images/bean.svg" alt="The bean logo: an orange coffee bean" width="140">
</p>

<h1 align="center">cardano-bean</h1>

<p align="center"><b>zw3rk's Cardano full node in Java 25</b> · <a href="https://bean.zw3rk.com">bean.zw3rk.com</a></p>

Bean is a Cardano full node written in Java 25 by zw3rk. It follows the chain, validates every
block, serves other nodes and local clients, and forges blocks as a stake pool.

- **Ledgers:** Byron through Conway, plus the Dijkstra era behind `--leios`.
- **Consensus:** Ouroboros Praos: VRF leader election, KES, operational certificates, fork choice.
- **Networking:** the node-to-node (N2N) and node-to-client (N2C) mini-protocols over the Cardano
  multiplexer. `cardano-cli` talks to Bean through its N2C socket.
- **Plutus:** its own UPLC evaluator for Plutus V1, V2 and V3, with exact CPU and memory budgets.
- **Mithril:** boots from a verified Mithril snapshot, downloaded by the node itself, and can run as
  a Mithril signer inside the node process.
- **Leios:** an Ouroboros Leios prototype (endorser blocks, votes, certificates), off unless you
  pass `--leios`.

Website and conformance scoreboard: <https://bean.zw3rk.com>.

## Conformance

Bean is measured with the
[node-diversity-conformance](https://github.com/pragma-org/node-diversity-conformance) suite.
Results as of 2026-11-09 (see <https://bean.zw3rk.com> for the current numbers and the raw JSON
reports):

| Scenario | Result |
|---|---|
| CBOR decoding (Conway CDDL samples) | 43,434 / 43,434 |
| Ledger rules (Phase-1, Phase-2, governance fixtures) | 368 / 368 |
| UPLC conformance (V1, V2, V3) | 1,064 / 1,064, with exact budget agreement |
| UPLC turbo (mainnet scripts, Temurin 25 and GraalVM 25) | 3,997 / 3,997 |

You can produce the same reports locally with `make ndc-fetch` and `make ndc-reports`
([docs/building.md](docs/building.md)).

## Status

Bean is **pre-release** software. The open-source release is planned for the end of November 2026.

What runs today:

- the ZW3RK block producer on **mainnet**;
- block producers on **preprod** and **preview**;
- a block producer on the **Leios testnet** (network magic 164), with `--leios`.

<p align="center">
  <img src="docs/images/four-networks.png" alt="Slide: running on four networks, mainnet included: Preview, Preprod, Mainnet (ZW3RK) and the Musashi Leios testnet. Bean-forged blocks stamp 67 as the protocol-version minor." width="720">
  <br><sub>From the Node Diversity Workshop, November 2026.</sub>
</p>

What is not done yet (open release items):

- A full **from-genesis mainnet sync** with full historical validation has not been verified. Use a
  Mithril snapshot to start a node. See [docs/turbo-sync.md](docs/turbo-sync.md).
- **History truncation** (running in constant disk space) is not verified. `--history-retention`
  exists, but treat it as experimental. The default keeps the full chain.
- The **Mithril** client and signer are not yet verified end to end on all three public networks.
  See [docs/mithril.md](docs/mithril.md).

Expect flags and defaults to change before the release. Read the release notes before you upgrade.

## Install

### Pre-built distribution

First install a **Java 25** runtime (or newer) with your system's package manager. The package
does not bundle one:

| Host | Command |
|---|---|
| Debian / Ubuntu | `sudo apt install openjdk-25-jre-headless` |
| Debian / Ubuntu releases without `openjdk-25` (Debian 12, Ubuntu 22.04) | `sudo apt install temurin-25-jre` from the [Adoptium apt repository](https://adoptium.net/installation/linux/) |
| macOS | `brew install openjdk@25`, then `export PATH="$(brew --prefix openjdk@25)/bin:$PATH"`; or `brew install --cask temurin@25` |
| Windows | `winget install EclipseAdoptium.Temurin.25.JRE` |

`bin/cardano-bean` uses `BEAN_JAVA` (a `java` executable) if set, else `$JAVA_HOME/bin/java`, else
`java` on `PATH`, and refuses anything older than Java 25 with these install commands.

Then download a package from the [Releases page](https://github.com/zw3rk/bean/releases). Each
release has one package per platform:

- `cardano-bean-node-<version>-linux-x86_64.tar.gz` (glibc 2.35 or newer: Ubuntu 22.04+, Debian 12+)
- `cardano-bean-node-<version>-linux-aarch64.tar.gz`
- `cardano-bean-node-<version>-darwin-aarch64.tar.gz` (macOS 11 or newer)
- `cardano-bean-node-<version>-windows-x86_64.zip` (Windows 10 or newer; see [Windows](#windows))

A package holds the jars, the native crypto libraries (libsodium with VRF, blst, libsecp256k1, built
from pinned source archives that `lib-native/natives.properties` names), the launcher, `LICENSE`,
`NOTICE` and `THIRD-PARTY-NOTICES.md`. You do not need Nix. Each release also has
`<platform>-sha256sums.tsv`, a CycloneDX SBOM (`<platform>-sbom.cdx.json`),
`<platform>-provenance.properties` and `<platform>-contents.sha256.tsv`, where `<platform>` is
`linux-x86_64`, `linux-aarch64`, `darwin-aarch64` or `windows-x86_64`.

Check the tarball against `<platform>-sha256sums.tsv` before you unpack it:

```sh
F=cardano-bean-node-<version>-linux-x86_64.tar.gz
awk -F'\t' -v f="$F" '$1 == f { print $2 "  " $1 }' <platform>-sha256sums.tsv | sha256sum -c -
# macOS: replace `sha256sum -c -` with `shasum -a 256 -c -`
```

The command must print `<file>: OK`. If it prints nothing, the file name is not in that
`<platform>-sha256sums.tsv`. Then unpack and check that the native libraries load:

```sh
tar -xzf "$F"
cd cardano-bean-node-<version>-linux-x86_64
bin/cardano-bean native-smoke
```

`bin/cardano-bean <flags>` runs the full node. Set JVM options, such as the heap size, with
`BEAN_JAVA_OPTS`, for example `BEAN_JAVA_OPTS="-Xmx5g"`. `bin/cardano-bean --version` prints the
version, and `bin/cardano-bean query-tip --socket <path> --magic <n>` asks a running node for its
tip over its N2C socket.

The runnable versions of these steps are the walkthrough notebooks
[`notebooks/install.nb`](notebooks/install.nb/) (install and verify) and
[`notebooks/mithril-sync.nb`](notebooks/mithril-sync.nb/) (boot from Mithril and follow preprod,
preview or mainnet). CI executes both against every release build. Run one with
`BEAN_PACKAGE=<dir with the release files> make notebook-run NB=install`; its Nix flake provides
only Jupyter, never Java.

#### Windows

The Windows package runs `bin\cardano-bean.cmd` (a wrapper around `bin\cardano-bean.ps1`) with the
same modes and the same Java lookup. Check it with `Get-FileHash -Algorithm SHA256` against
`windows-x86_64-sha256sums.tsv`, then `Expand-Archive`. `--help`, `--version`, `native-smoke`,
`local-n2c`, `query-tip` and `mithril-download` work. **Running a node (`run-node`, the default) does
not work on Windows yet**: the UTxO store needs POSIX directory handles (`SecureDirectoryStream`,
file keys, directory fsync) that Windows does not provide. Use Linux, macOS or WSL 2 for a node.
`local-n2c` uses an AF_UNIX socket, which Windows `cardano-cli` does not speak (it uses named
pipes).

### Build from source

You need [Nix](https://nixos.org) with flakes enabled. The dev shell provides JDK 25, Gradle and
the native libraries.

```sh
git clone https://github.com/zw3rk/bean.git && cd bean
nix develop -c gradle :node-app:installDist     # build
nix develop -c make check                       # unit and property tests
```

To build the same self-contained distribution as a release, see
[docs/building.md](docs/building.md#build-a-distribution).

## Quick start

These steps start a **relay** (a full node that does not forge) on preprod. Steps for mainnet,
preview, the Leios testnet and block producers are in [docs/networks.md](docs/networks.md). Run
the commands from the unpacked distribution directory.

1. Get the network's configuration files. Bean reads `config.json`, `alonzo-genesis.json` and
   `conway-genesis.json` from the directory of the Shelley genesis you pass.

   ```sh
   mkdir -p config/preprod && cd config/preprod
   for f in config.json byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json; do
     curl -fsSLO "https://book.play.dev.cardano.org/environments/preprod/$f"
   done
   cd ../..
   ```

2. Download and verify the latest Mithril snapshot. It holds the ledger state, so you do not have
   to replay the chain:

   ```sh
   bin/cardano-bean mithril-download --network preprod --db snapshots/preprod
   ls snapshots/preprod/ledger          # one directory, named by its slot
   ```

   From a source checkout use
   `nix develop -c gradle :node-app:downloadSnapshot -PsnapshotArgs="--network preprod --db $PWD/snapshots/preprod"`.

3. Start the node:

   ```sh
   BEAN_JAVA_OPTS="-Xmx5g" bin/cardano-bean \
     --network preprod \
     --shelley-genesis config/preprod/shelley-genesis.json \
     --snapshot snapshots/preprod/ledger/<slot> \
     --db-dir db/preprod \
     --socket db/preprod/node.socket \
     --peers preprod-node.play.dev.cardano.org:3001 --ledger-peers 20 \
     --listen 3001 \
     --metrics-port 12798
   ```

4. Check it from another shell:

   ```sh
   curl -s http://127.0.0.1:12798/metrics | head
   CARDANO_NODE_SOCKET_PATH=db/preprod/node.socket cardano-cli query tip --testnet-magic 1
   ```

<p align="center">
  <img src="docs/images/get-on-chain-fast.png" alt="Slide: get on the chain fast, stay lean: fast full sync from genesis, fast Mithril bootstrap from a snapshot, and history truncation once running." width="720">
  <br><sub>From the Node Diversity Workshop, November 2026. Full sync from genesis and history truncation are still
  release items; see <a href="#status">Status</a>.</sub>
</p>

## Documentation

| Guide | What it covers |
|---|---|
| [docs/networks.md](docs/networks.md) | Each network: config files, ports, peers, producer keys, metrics, memory, the Leios flag |
| [docs/mithril.md](docs/mithril.md) | Starting from a Mithril snapshot, trust roots, running the Mithril signer |
| [docs/turbo-sync.md](docs/turbo-sync.md) | Fast catch-up and from-genesis sync, and their limits |
| [docs/building.md](docs/building.md) | The dev shell, make targets, test suites, distributions, licence checks |
| [CONTRIBUTING.md](CONTRIBUTING.md) | How to contribute: commits, branches, checks, dependency rules |
| [USAGE.md](USAGE.md) | Reference for flags, `-D` properties, runtime paths and tools |
| [docs/man/](docs/man/) | Man pages for the node's command-line flags |
| [lode/runbooks/](lode/runbooks/) | Operator runbooks, such as the Mithril full signer |
| [PERF.md](PERF.md) | Performance work and benchmark results |

## Licence

Bean is licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE). The
third-party components in a distribution, with their licences, are listed in
[legal/THIRD-PARTY-NOTICES.md](legal/THIRD-PARTY-NOTICES.md).

Copyright 2026 zw3rk pte. ltd. and Moritz Angermann.
