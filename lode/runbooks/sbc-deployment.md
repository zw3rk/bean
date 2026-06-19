---
type: Runbook
title: "Runbook — deploy bean to a single-board computer (Raspberry Pi / RockPi)"
---

# Runbook — deploy bean to a single-board computer (Raspberry Pi / RockPi)

Step-by-step deployment to a 64-bit ARM SBC. For the *why* (feasibility,
per-network verdict, the memory limit), see
[../research/deployment/single-board-computer.md](../research/deployment/single-board-computer.md).

## Prerequisites (the board)

- **64-bit OS** — Pi OS 64-bit, Ubuntu arm64, or NixOS aarch64. (No 32-bit; no Pi 3 / Zero.)
- **8 GB+ RAM** for Preview validating; 4 GB is fine for follow-only.
- **NVMe SSD** (strongly preferred over SD — random block reads + SD write-wear).
- For Path A (or to *build* a bundle): the Nix package manager
  (`sh <(curl -L https://nixos.org/nix/install) --daemon`).

Two paths. **Path A** builds and runs on the board directly. **Path B** builds a
self-contained bundle once and ships it to one or many boards with no Nix/JDK
needed on them.

---

## Path A — build and run on the board with Nix

Nix supplies the correct aarch64 native crypto libs (libsodium-vrf, blst,
secp256k1) automatically, so there is nothing arch-specific to hand-manage.

```bash
git clone https://github.com/angerman/cardano-bean && cd cardano-bean
make build                          # nix develop -c gradle assemble
make snapshot NETWORK=preview       # fetch a Conway snapshot via Mithril
make node NETWORK=preview           # follow + diffuse mempool + serve N2C
```

- First run downloads the JDK/Gradle (binary fetches) and may build
  `libsodium-vrf` / `blst` / `secp256k1` from source — small C libs, one-time.
- `make node` resolves libsodium from the dev shell and passes its path to the
  fork (CRY-1). The node run path has **no heap cap** yet (see *Heap tuning*).

---

## Path B — build a self-contained bundle, ship it (no Nix/JDK on the board)

`make dist` (→ `scripts/make-dist.sh`) produces a relocatable bundle:
application jars + the **native crypto libs** + a **Temurin JDK** + a launcher,
zipped as `dist/cardano-bean-<version>-<os>-<arch>.zip`.

> **`make dist` builds for the *host* OS/arch** (`uname -m`). Run it **on an
> aarch64-linux machine** (the Pi, or any arm64 Linux box with Nix) to target a Pi.

**Cross-build a Pi bundle from any host (incl. an Apple-Silicon Mac):**

```bash
make dist-linux-aarch64             # → dist/cardano-bean-<ver>-linux-aarch64.zip
```

`make dist-linux-aarch64` (→ `scripts/make-dist-cross.sh`) builds the
architecture-neutral jars on the host, pulls the **aarch64-linux** JDK + native crypto
libs from the flake's `packages.bean-runtime-linux-aarch64` derivation, then
**patchelf-relocates the ELFs off `/nix/store`** (system loader, `LD_LIBRARY_PATH` for
the JDK libs) so the zip runs on a **stock, no-nix Pi**. Requirements: the host's
nix-daemon must be able to build aarch64-linux (an Apple-Silicon Mac with the
nix-darwin / IOG `nix-linux-builder`), and the target Pi OS must be 64-bit with
glibc ≥ 2.36 (the binaries need ≤ 2.33). Statically verified; **do one on-device boot
smoke-test the first time** (the build host can't run aarch64-Linux binaries). See the
feasibility note for the `separateDebugInfo` / virtiofs root-cause that this resolves.

**First run on the board (no nix/JDK needed there).** The bundle carries the JDK +
all native libs; you still provide two things at runtime — the network config and a
Conway snapshot — both fetchable on the board:

```bash
scp dist/cardano-bean-*-linux-aarch64.zip  pi@board:~
ssh pi@board
unzip cardano-bean-*-linux-aarch64.zip && cd cardano-bean-*-linux-aarch64

# 1. network config (genesis/topology) — magic + system-start live in shelley-genesis.
#    Simplest: copy config/<net>/ from the build host (it has it from `make node`):
#       scp -r buildhost:cardano-bean/config/preview ./config/preview
#    Or fetch it on the board (static JSON from the IOG mirror — what
#    scripts/fetch-network-config.sh does): config.json names the genesis files.
mkdir -p config/preview && cd config/preview
for f in config.json topology.json; do curl -fsSLO "https://book.world.dev.cardano.org/environments/preview/$f"; done
for f in $(jq -r 'to_entries[]|select(.key|endswith("File"))|.value|select(type=="string" and endswith(".json") and (contains("/")|not))' config.json); do curl -fsSLO "https://book.world.dev.cardano.org/environments/preview/$f"; done
cd ../..

# 2. download a Conway snapshot in-node (Mithril; no mithril-client binary needed):
BEAN_MAIN=com.zw3rk.bean.node.SnapshotMain ./bin/cardano-bean --network preview
#    → db/preview/db/...  (ledger snapshot under db/preview/db/ledger/<slot>)

# 3. run the node (cap the heap for the board; runs from this dir — config/ + db/ are CWD-relative):
BEAN_JAVA_OPTS="-Xmx3g" ./bin/cardano-bean --network preview \
  --snapshot "$(ls -dt db/preview/db/ledger/* | head -1)"
```

To **produce** blocks, also pass `--producer --pool-keys <dir>` (the pool keys are
yours, not bundled). On boot, CRY-1 must NOT print a libsodium error.

---

## Heap tuning (the key SBC knob)

The UTxO/ledger state is **on-heap** today, so heap is the gating resource, and
the JVM default (¼ of RAM) is tight on a small board.

| Run path | How to cap the heap |
|---|---|
| `make dist` bundle (`bin/cardano-bean`) | `BEAN_JAVA_OPTS="-Xmx3g"` (forwarded to the JVM) |
| `make node` (Nix/dev run) | no knob yet — JVM default applies (planned hardening will add `-Xmx`/ZGC; see [java-hardening-toolchain.md](../research/tooling/java-hardening-toolchain.md)) |

- **Preview, 8 GB board:** start with `-Xmx3g`–`-Xmx4g`, leaving RAM for the OS +
  page cache (block reads come off disk).
- Watch RSS during the first full sync and adjust; record findings back into the
  feasibility note's open-items.
- **Mainnet validating is not supported on small boards yet** — the on-heap UTxO
  needs ~24 GB until [ADR-0010](../decisions/0010-off-heap-ledger-storage.md) lands.

---

## Verify it is working

```bash
# tip should advance and match a public explorer / a cardano-node oracle
cardano-cli query tip --testnet-magic 2 --socket-path <bean-socket>
```

`make node` serves the N2C socket, so `cardano-cli` (and `make soak`) cross-checks
apply unchanged. See [m6-soak-crosscheck.md](m6-soak-crosscheck.md) for the
oracle-diff harness.

## Run as a service (systemd)

For an always-on board, run the bundle under systemd. Install the unzipped bundle at
a fixed path (e.g. `/opt/bean`) with its `config/` and `db/` beside `bin/`, then:

```ini
# /etc/systemd/system/cardano-bean.service
[Unit]
Description=cardano-bean node
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=bean
WorkingDirectory=/opt/bean
Environment=BEAN_JAVA_OPTS=-Xmx3g
# The snapshot is the bootstrap point; after the first sync the node resumes from db/.
ExecStart=/bin/sh -c '/opt/bean/bin/cardano-bean --network preview --snapshot "$(ls -dt /opt/bean/db/preview/db/ledger/* | head -1)"'
Restart=on-failure
RestartSec=10
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload && sudo systemctl enable --now cardano-bean
journalctl -u cardano-bean -f          # follow logs (watch for the tip advancing)
```

Put `db/` on the NVMe; size `-Xmx` to the board (see *Heap tuning*).

## Troubleshooting

- **CRY-1 libsodium error at boot / `sodium_init` fails** — wrong or missing
  libsodium. It must be the IOG **VRF fork** (has `crypto_vrf_*`) for the **aarch64**
  arch (`file libsodium*.so`). Stock distro libsodium loads but lacks the VRF
  symbols *and* the consensus path needs it — the node will not start. The Path-B
  bundle carries the right one; Path A gets it from Nix.
- **`OutOfMemoryError` during sync** — heap too small; raise `BEAN_JAVA_OPTS=-Xmx…`,
  or you are on a 4 GB board attempting Preview validating (see verdict table).
- **Sync crawls** — you are on an SD card. Move `db/` to NVMe.
- **`UnsatisfiedLinkError` for blst/secp256k1** — only on the Plutus phase-2 path;
  the Path-B bundle includes them. Not needed to follow/validate phase-1.
- **Missing/cannot-read genesis or "no config" at boot** — the `config/<network>/`
  dir (esp. `shelley-genesis.json`, which carries the magic + system start) is not in
  the run dir. It is CWD-relative: run from the dir that holds `config/<network>/`
  (step 1 above), or copy it from the build host.
- **`bad interpreter` / `cannot execute: required file not found`** — a 32-bit OS, or
  a bundle built for the wrong arch. Confirm `uname -m` is `aarch64` and the OS is
  64-bit; the loader `/lib/ld-linux-aarch64.so.1` must exist.
