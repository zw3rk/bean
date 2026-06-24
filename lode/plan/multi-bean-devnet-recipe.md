---
type: Plan
title: "T1.4 — multi-bean Conway→Dijkstra devnet recipe (reuse ouroboros-leios proto-devnet)"
---

# Multi-bean Dijkstra devnet (M9 T1.4)

Stand up a local devnet where N bean instances are the **entire stake** (the only
producers), so we test bean forging Dijkstra ranking blocks without the magic-164
relay→producer gap. Upstream artifacts: `input-output-hk/ouroboros-leios` @ master
(fetched 2026-06-24). bean sources: branch `leios-m8`.

## A. Reuse the upstream genesis (don't reinvent)
`demo/proto-devnet/config/` IS a 3-pool, Dijkstra-from-genesis, magic-164 devnet.
(Use `demo/proto-devnet/`, NOT `testnet/config/` — the latter's config.json omits
`TestDijkstraHardForkAtEpoch`.) File set: `config.yaml`, `genesis/{byron,shelley,
alonzo,conway,dijkstra}-genesis.json`, `topology.template.json`, `pools-keys/pool{1,2,3}/`,
`stake-delegators/`, `utxo-keys/`, `run.sh`, `run-node.sh`.

Key shelley-genesis params: `networkMagic 164`, `networkId Testnet`, `slotLength 1`,
`epochLength 432000`, `securityParam 2160`, `activeSlotsCoeff 0.05`, **`genDelegs {}`**,
**`decentralisationParam 0`**, `extraEntropy NeutralNonce`, `protocolVersion {major 10,
minor 0}`. The `genDelegs:{} + d=0` combo ⇒ **every block is Praos-elected from the
registered pools** — so N bean pools = entire stake ⇒ bean produces every block.

config.yaml: all `Test*HardForkAtEpoch: 0` incl. `TestDijkstraHardForkAtEpoch: 0`
(Dijkstra from genesis); `LastKnownBlockVersion-Major 3` is the experimental Leios
remap (NOT bean's `--protocol-major`; bean's `--protocol-major` tracks the enacted
ledger major — start 10/12, confirm on the wire vs the oracle).

create-testnet-data invocation (README): `cardano-cli conway genesis
create-testnet-data --out-dir config --testnet-magic 164 --pools 3 --total-supply
2000000000000 --delegated-supply 240000000002 --stake-delegators 3 --utxo-keys 3`
(Dijkstra-genesis added by Leios's patched cli, not stock).

bean's `PoolKeys.loadFrom` (`node-app/.../forge/PoolKeys.java:53-70`) reads exactly
`kes.skey, vrf.skey, vrf.vkey, cold.vkey, opcert.cert` (cardano-cli TextEnvelope) —
**point `--pool-keys` at `poolN/` directly, no conversion.**

## B. Make N bean pools the entire stake (Path 1 — recommended)
Start from the pre-baked pools, swap in BEAN keys (`scripts/preview-pools/gen-pools.sh
TESTNET_MAGIC=164 SLOTS_PER_KES_PERIOD=<devnet>`, opcert kes_period 0 at genesis). In
`shelley-genesis.json`: `staking.pools[poolId]` (poolId = blake2b-224 of cold.vkey) →
set `publicKey`=poolId, `vrf`=blake2b-256 of the BEAN vrf.vkey, `cost/margin/pledge 0`;
`staking.stake[stakeCredHash] = poolId` (delegate stake); `initialFunds[hexAddr]=coin`
(base addresses embed the staking cred = the stake backing the pool; keep one enterprise
addr for fees). Simplest gate: **1 bean pool = 100% stake** + 1 stock cardano-node oracle
(M3.5-style adoption). N>1 to exercise fork-choice.

## C. bean launch args (per instance)
`bean --target <host>:<port>:164 --peers <h:p>,<h:p> --listen <port> --shelley-genesis
<dir>/shelley-genesis.json --db-dir <per-instance> --producer --pool-keys <poolDir>[,..]
--protocol-major <major> --insecure-snapshot`. Notes: magic comes from `--target ...:164`
(not `--network`, which is only a dir-label/era-config); `--shelley-genesis` → the
from-genesis UTxO bootstrap (already works, reads only `initialFunds`); for a mutual mesh
every bean `--listen`s AND `--peers` the others (duplex — blocks+txs flow both ways);
first bring-up `--monitor` (or `BEAN_ENFORCE_VALIDATION=0`) to avoid self-rejects.

## D. PRODUCER blockers (gate the forge test) — the real T1 work
1. **T1.5 (HARD) — from-genesis producer seeding.** Today everything consensus-relevant
   is snapshot-seeded:
   - `buildLedgerStateTracker` returns null w/o snapshot (`FullNodeMain.java:1275`) → no
     σ/stake distribution → σ=0 → leads nothing.
   - `ProducerWiring.startBlockProducer` calls `SnapshotLoader.loadNonces/loadEpoch`
     unconditionally (`ProducerWiring.java:444-445`) → throws on null snapshot.
   - `networkSystemStart(magic)` knows only magic 1/2 (`FullNodeMain.java:1233-1243`) →
     164 empty → `ProducerWiring.java:124-128` "producer disabled: no system start".
   - **T1.5 = derive σ/stake from `shelley-genesis.staking`, η from the genesis nonce
     (neutral/genesis-hash), system-start + epoch schedule (epochLength 432000,
     slotLength 1, f 0.05, k 2160) for magic 164** — into `networkSystemStart`,
     `EpochSchedule.forNetwork`, `epochLengthSlots` (`NetworkTarget.java:32-34`).
2. **T0/T1.1 (HARD) — live Dijkstra forge wiring.** `DijkstraBlock.encode`/`bodyHash`
   exist but are test-only; the live `ProducerService → BlockForge.assembleBlock`
   (`BlockForge.java:218-237`) builds only the Conway arm-7 block. Need an era-aware
   assemble emitting arm-8 6-segment + bodyHash over six (incl. the two 0xf6 certs); and
   `HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR` must cover the Dijkstra major (else
   `ProducerWiring.java:265-282` refuses). [In flight: task #47/#48.]
3. **T1.3 — `--db-dir`.** Db dir hardcoded `Path.of("db", network)` (`FullNodeMain.java:213`);
   N instances on one host collide without it.
4. dijkstra-genesis.json parser — optional (only ref-script pparams; irrelevant to a
   null-cert RB forge).

## E. Bring-up order
T1.3 + T0/T1.1 + T1.5 → copy `demo/proto-devnet/config/` + splice BEAN keys → single-pool
M3.5 gate (stock node adopts bean's Dijkstra RB) → multi-bean mesh (leadership rotates,
fork-choice converges) → later EB production (freeze-gated). Cite upstream `demo/proto-devnet/`
@ ouroboros-leios master.

## F. RESULT — T1.6 gate PASSED (2026-06-24, leios-m8)
A 2-pool magic-42 `create-testnet-data` genesis (`db/dev2bean/`, `d=0`, `genDelegs {}`)
+ `db/dev2bean-run.sh`: both beans **forge Dijkstra arm-8 RBs from genesis (no snapshot)**,
diffuse, decode+adopt each other's blocks (no decode/validation errors), fork-choice
converges (shared chain, 7+ forges each, tips advancing, forge ~11 ms).

**Topology that works:** each bean `--target localhost:PEER:42 --listen SELF` (a *mutual
mesh*: `--target` is the single-peer follow AND supplies magic 42, since `--network leios`
alone = magic 164; `--listen` relay-serves the peer). Use `--monitor` for bring-up.
`--protocol-major 12` → arm-8. **Do NOT use `--peers`** — that takes `followMultiPeer`,
which *requires a snapshot* (per-peer validators seeded from it) and so cannot bootstrap
from genesis. (If `--peers`-from-genesis is ever needed, the multi-peer η `seedIfUnset`
fix is already in place; the per-peer-validator snapshot dependency would still need work.)

**Five bugs the gate found (all fixed + regression-tested on leios-m8):**
1. σ live-seed `c6491713` — `GenesisStakeDistribution.seedInto` now also seeds the LIVE
   delegation + UTxO stake (was: frozen snapshots only → σ collapsed past epoch 1).
2. multi-peer η `ad14ad64` — `LiveEpochNonce.seedIfUnset` the genesis η (was: set only on
   adoption → none at genesis → `produce()` empty).
3. single-peer η `7896a824` — `ProducerWiring.resolveFollowEpochNonce` returns null when
   fromGenesis → `BlockProducer` self-maintains η (was: read the empty-at-genesis
   HeaderMonitor → `forEpoch(0)`=null every slot).
4. **THE blocker** `64edd9bb` — `ForgeSyncGate.caughtUp` fail-opens for the sole genesis
   producer (no tip + no *known* network tip), instead of vetoing because `beanTip<0` while
   wall-clock advanced.
5. warn-throttle underflow `7896a824` — `dueForSyncWarn` short-circuits the `Long.MIN_VALUE`
   sentinel; the old `wallClockSlot - MIN_VALUE` underflowed so the "catching up" veto
   warning never fired and *hid* bug #4.

**Follow-ups (not blocking T1):** automated N-producer devnet IT; stock-node Dijkstra-RB
adoption (the M3.5-equivalent inverse gate); T2 EB production/vote/cert.
