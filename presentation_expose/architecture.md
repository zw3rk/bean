# cardano-bean — Architecture & Block-Production Path

A high-performance **Cardano node in idiomatic Java 25 LTS**, built ground-up in
~2 weeks with Claude Code. Repo history: first commit `9135bb9a` (2026-06-07) →
tip `1eae7e00` (2026-06-20), **1185 commits** across 19 Gradle modules.

Design pillars (from the root `CLAUDE.md`):
- Bootstrap from a **Conway ledger snapshot** (Amaru's strategy); never implement Byron-as-consensus (a small `ledger-byron` exists only for genesis/multi-era *replay* cross-checks).
- Settled block bytes live **on disk** (`ImmutableDb` keeps only an offset index on heap); the UTxO is laddering **off-heap** via `MemorySegment`/mmap (`RawUtxoStore`).
- The many concurrent network mini-protocols run on **virtual threads**.
- We build our own CBOR/mux/storage; **crypto is only ever from vetted libraries** (BouncyCastle + native libsodium/blst via the Foreign Function & Memory API).

---

## Module-by-module table

Dependencies flow downward only (`cbor` is the leaf; `node-app` is the composition root). Mechanically gated by `make verify-rules` (native-access confinement, dependency-direction).

| Module | Purpose | Key classes | Why it mattered for the first block | Evidence (paths) |
|---|---|---|---|---|
| **cbor** | Hand-rolled CBOR codec. Zero-copy reads over `MemorySegment`; preserves original bytes for hashing (tag 24). | `CborReader`, `CborWriter`, `CborDecoder`, `CborDiagnostic` | Every wire message and every hashed structure is CBOR; the **tag-24 byte preservation** is what makes block/header hashes match a real node byte-for-byte. | `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:236` (`readCborInCbor`), `CborWriter.java:186` |
| **crypto** | Pure-JVM crypto over BouncyCastle. No native deps. | `Blake2b`, `Ed25519`, `Sum6Kes` (KES), `OperationalCert`, `Secp256k1`, `SchnorrBip340`, `Sha3` | KES `Sum6Kes` **signs the header_body**; `Blake2b` produces every hash (block id, body hash, pool id); `Ed25519` is the KES leaf + opcert authorization. | `crypto/src/main/java/com/zw3rk/bean/crypto/Sum6Kes.java:110`, `Blake2b.java`, `OperationalCert.java` |
| **crypto-ffi-sodium** | The **sole** native-downcall leaf (FFM). Confined here per ADR-0008. | `SodiumVrf` (libsodium-vrf, draft-03 80B proof), `Bls12381` (blst), `SchnorrBip340Native`, `Ed25519BatchNative`, `SodiumEd25519`, `SodiumLibrary` | The block's **VRF certificate** (`SodiumVrf.prove`/`proofToHash`) and the node-correct live Ed25519 verify (`SodiumEd25519`) come from here. Without the VRF there is no leadership and no header. | `crypto-ffi-sodium/.../SodiumVrf.java`, `Bls12381.java`, `SodiumEd25519.java` |
| **network-mux** | The 8-byte Ouroboros mux SDU framing + per-mini-protocol channel demux over a `MuxBearer`. | `SduHeader`, `Mux`, `MuxChannel`, `MuxBearer`, `StreamBearer`, `MiniProtocolId` | Multiplexes Handshake/ChainSync/BlockFetch/KeepAlive over one socket — the transport every byte of the first block travelled over. | `network-mux/.../SduHeader.java:53`, `MiniProtocolId.java:23` |
| **network-protocols** | All N2N + N2C mini-protocol codecs & client/server state machines. | `handshake/Handshake`, `chainsync/ChainSync(+Client)`, `blockfetch/BlockFetch(+Client)`, `txsubmission2/TxSubmission2`, `keepalive/KeepAlive`, `localstatequery/*`, `localtxsubmission/*`, `localchainsync/*`, `localtxmonitor/*`, `peerselection/*` | The handshake negotiates the version; ChainSync delivers the header; BlockFetch delivers the block bytes — the wire path that **found and pulled the chain we forge onto**. | `network-protocols/.../handshake/Handshake.java:65`, `chainsync/ChainSyncClient.java`, `blockfetch/BlockFetchClient.java` |
| **storage** | On-disk settled store + off-heap UTxO. | `ChainDb`, `ImmutableDb` (offset index on heap, bytes on disk), `VolatileDb`, `RawUtxoStore` (sorted mmap index over raw TxOut bytes), `IndexSegment` | `ChainDb.addBlock` is the tip-linking append the forge writes into; `ChainDb.tip()` gives the parent hash + block number for the new header. | `storage/.../ChainDb.java`, `ImmutableDb.java`, `RawUtxoStore.java` |
| **ledger-conway** | Conway phase-1 ledger: UTxO/UTXOW, mempool, snapshot loading, Praos nonces. | `LedgerState`, `LedgerValidator`, `Mempool`, `Phase2Validator`, `ProtocolParams`, `PraosNonces`, `SnapshotLoader`, `ConwayTx`, `ConwayOutputCodec`, `UtxoEntry`, `RawTx`, `BlockBody` | Supplies σ (relative stake) and η (epoch nonce) seeds from the snapshot, the mempool body the block carries, and `PraosNonces` evolution across epoch boundaries. | `ledger-conway/.../PraosNonces.java`, `Mempool.java`, `SnapshotLoader.java`, `ConwayOutputCodec.java:270` |
| **ledger-byron** | Byron genesis/era *replay* only (not consensus). Used for from-genesis multi-era cross-checks. | `ByronBlock`, `ByronTx`, `ByronGenesisUtxo`, `ByronObft`, `ByronAddress`, `Base58` | Not on the block-production path; lets the multi-era witness/UTxO replay validate against mainnet history. | `ledger-byron/.../ByronBlock.java`, `ByronGenesisUtxo.java` |
| **ledger-api** | Vestigial DIP seam (a single enum). | `BootstrapMode` | None directly; a thin boundary type. | `ledger-api/.../BootstrapMode.java` |
| **consensus** | Praos consensus: header validation, leader election, **block forging**. | `BlockForge`, `ForgeLoop`, `LeaderElection`, `HeaderValidator`, `NonIntegral`, `FixedPoint`, `SlotClock`, `ChainOrder`, `MultiPeerSelection`, `SegwitBlock` | **This is the forge.** `LeaderElection.isLeader` decides the slot; `BlockForge` builds + KES-signs the header_body; `ForgeLoop.forgeSlot` orchestrates VRF→KES→assemble→append. | `consensus/.../BlockForge.java:174`, `ForgeLoop.java:174`, `LeaderElection.java:73`, `SlotClock.java` |
| **plutus-uplc** | UPLC/CEK evaluator for phase-2 (999/999 conformance). | `CekMachine`, `Builtins`, `BuiltinCostModel`, `CostModel`, `CostingFun`, `ExBudget`, `UplcFlatDecoder`, `UplcFlatEncoder`, `UplcParser` | Not needed for the *first* (phase-1) block; required for phase-2 script enforcement. Notable: **1-based de Bruijn** end-to-end. | `plutus-uplc/.../CekMachine.java:128`, `UplcFlatDecoder.java` |
| **node-app** | The composition root + all entry points. | `FullNodeMain`, `Main`, `NodeFollower`, `HeaderMonitor`, `BlockValidator`, `forge/{ProducerService,BlockProducer,ForgeService,PoolKeys,ForgeServeMain}`, `localclient/NodeToClientServer`, `relay/RelayServer` | Wires snapshot + follow loop + mempool + producer + N2N diffusion + N2C server into one node — turns "talk & follow" into "produce & diffuse". | `node-app/.../FullNodeMain.java:309`, `NodeFollower.java`, `forge/ProducerService.java:159` |
| **bean-wallet** | A TUI wallet that talks to bean over N2C (submit/query). | `wallet/App` | Off the block path; an N2C client used to fund/register the pool. | `bean-wallet/.../wallet/App.java` |
| **bean-index** | Optional history/analytics indexer (ADR-0011) + an oracle cross-check soak. | `index/BeanIndexMain`, `index/OracleSoakMain` | Leaf consumer; the node never depends on it. | `bean-index/.../index/BeanIndexMain.java` |
| **tx-fuzzer** | Adversarial tx-admission fuzzer for the N2C/N2N mempool paths. | `fuzzer/FuzzerMain` | Hardening only; proves a strict mempool never admits a fundamentally invalid tx. | `tx-fuzzer/.../fuzzer/FuzzerMain.java` |
| **testkit** | Shared test fixtures/helpers (test-only). | (test support) | Underpins the TDD gate (rules 0/4/8). | `testkit/src/main/java/...` |
| **benchmark** | JMH micro-benchmarks + perf drivers. | `benchmark/.../perf/BeanPerfMain`, `perf/ClusterDiffusionMain` | Perf measurement of the forge/follow/diffuse paths. | `benchmark/.../perf/BeanPerfMain.java` |
| **buildSrc** | Gradle Kotlin-DSL build conventions (Java 25 toolchain, spotless, per-module `--enable-native-access`). | (convention plugins) | Builds everything; enforces the native-access grants. | `buildSrc/` |

---

## Entry points (`main` methods)

Found via `git grep -l 'static void main'`. The two that matter for a node:

| Entry class | Path | Role |
|---|---|---|
| **`FullNodeMain`** | `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:309` | **The production node** (`make node`). Follows the chain, diffuses the mempool over N2N TxSubmission2, serves N2C, and (with `--producer`) **forges blocks**. The single composition root. |
| `Main` | `node-app/src/main/java/com/zw3rk/bean/node/Main.java:34` | The original M1 "talk & follow" entry (`make run NETWORK=preview`): connect, follow the tip, persist raw blocks. |
| `forge/ForgeServeMain` | `node-app/.../forge/ForgeServeMain.java` | Standalone devnet forge driver (single static η, σ=1) — the M3.5 cross-check precursor; `FullNodeMain --producer` supersedes it with live η/σ. |
| `SnapshotMain` | `node-app/.../SnapshotMain.java` | `make snapshot`: download + verify a Mithril Conway snapshot. |
| `localclient/LocalNodeMain` | `node-app/.../localclient/LocalNodeMain.java` | N2C-only local node. |
| (others) | `node-app/.../{sync,replay,bench}/*`, `bean-wallet`, `bean-index`, `tx-fuzzer`, `benchmark` | Sync probes, replay/decode benchmarks, wallet, indexer, fuzzer, perf. |

---

## Flow diagram (real class/method names)

The generic node lifecycle mapped onto the actual code. Block production is the `--producer` branch that runs on a virtual thread *alongside* the follow loop, both writing the shared `ChainDb`.

```
  config (--network/--snapshot/--producer/--pool-keys ...)
    └─ FullNodeMain.parseArgs → NodeConfig                              [FullNodeMain.java:131]
         │
  node startup
    ├─ NativeCrypto.requireLibsodiumEd25519()  (CRY-1 accept set)      [FullNodeMain.java:322]
    ├─ ChainDb(new ImmutableDb(...), k=2160)                           [FullNodeMain.java:353]
    ├─ Mempool.witnessesValid → setFullValidation (after snapshot)     [FullNodeMain.java:357,425]
    ├─ loadSnapshotBundle → SnapshotLoader.{loadChainPoint,Nonces,
    │                         Epoch,PoolDistr,ProtocolParams}          [FullNodeMain.java:276]
    ├─ RawUtxoStore (off-heap UTxO) + SnapshotUtxo (live overlay)      [FullNodeMain.java:379,403]
    ├─ HeaderMonitor armed (Praos η, opcert, KES, leadership)          [FullNodeMain.java:464]
    └─ NodeToClientServer.start() (N2C socket)                         [FullNodeMain.java:523]
         │
  ── follow path (NodeFollower.follow on the main thread) ──
    ├─ N2N handshake     HandshakeClient.negotiate(HANDSHAKE)          [NodeFollower.java:190]
    │                    (Handshake.proposeVersions, initiatorOnly=false → "I also serve")
    ├─ chain-sync        ChainSyncClient.findIntersect / sendRequestNext / receiveNext
    │                    → RollForward(header) decoded by BlockHeader.decode   [NodeFollower.java:294-323]
    ├─ block-fetch       BlockFetchClient.fetchRange(from,to) (batched, pipelined)  [NodeFollower.java:436]
    ├─ ledger/UTxO       chainDb.addBlock(...) then ledger.applyBlock(point, raw)   [NodeFollower.java:742,764]
    │                    (BlockSink = SnapshotUtxo + mempool prune + governance + ledger-state tracker)
    └─ header monitor    HeaderMonitor.check(header) → evolves η across epochs       [HeaderMonitor.java:255]
         │
  ── producer path (ProducerService.start on a virtual thread, when --producer) ──
    ├─ slot/leader (VRF) ForgeLoop.forgeSlot: BlockForge.evaluateVrf(slot, η, vrfSk)
    │                                          + LeaderElection.isLeader(value, σ, f)   [ForgeLoop.java:178]
    ├─ block construction BlockForge.body(mempool txs) + bodyHash + headerBody(...)     [ForgeLoop.java:204-220]
    ├─ KES signing/CBOR  BlockForge.forgeHeader(headerBody, kesKey, period)
    │                    = Sum6Kes.sign(headerBody) ‖ [header_body, kes_signature]      [BlockForge.java:179]
    │                    BlockForge.assembleBlock → [7, conway_block] (ns8 header arm 6) [ForgeLoop.java:223-247]
    ├─ append            ChainDb.addBlock(new Block(...)) (tip-linked, synchronized)    [ForgeLoop.java:254]
    └─ submission/diffusion
                         RelayServer (inbound) + MultiPeerFollower duplex (outbound)
                         serve ChainDbChainReader → peers ChainSync/BlockFetch it back  [FullNodeMain.java:528,1032]
         │
  Preview observes block  ─ a stock cardano-node adopts it byte-for-byte (M3.5 gate)
```

---

## How a block gets born

The exact ordered code path from a led slot to an appended, diffusible block. The producer thread (`ProducerService.start`, `node-app/.../forge/ProducerService.java:217`) ticks once per slot; on a led slot it walks through `BlockProducer.produce` → `ForgeLoop.forgeSlot`.

| # | Step | Class/method (file:lines) | What it does | Why it matters |
|---|------|---------------------------|--------------|----------------|
| 0 | Per-slot tick | `ProducerService.start` loop (`forge/ProducerService.java:227-316`) | Each wall-clock slot: check `mayForge` (caught-up + tip-accepted + era-supported gate), capture the mempool body, call `producer.produce(clock)`, then drain + diffuse. | The slot-aligned driver; sleeps to the next slot boundary so the forge is on-time. |
| 1 | Pick η for the slot's epoch | `BlockProducer.produce` (`forge/BlockProducer.java:143-163`) | Resolves the epoch nonce η — from the **follow's live η** (`FollowEpochNonce`, the network's) on a real chain, or self-maintained `PraosNonces.tickEpoch` on a sole-producer devnet. Skips the slot if the follow hasn't reached this epoch yet. | A stale η produces a block the network rejects. The "two η sources" split is the G7 correctness fix. |
| 2 | Look up σ | `BlockProducer.produce` (`forge/BlockProducer.java:164`) via memoized `sigmaForEpoch` (`FullNodeMain.java:1426`) | This pool's relative active stake σ for the epoch, from the live `LedgerStateTracker` per-epoch frozen distribution (memoized once per epoch — ~649 pools else re-aggregated each slot). | σ is the leadership threshold input; σ=0 ⇒ leads nothing (correct before stake activation). |
| 3 | Evaluate the VRF | `ForgeLoop.forgeSlot` step 1 → `BlockForge.evaluateVrf` (`ForgeLoop.java:178`, `BlockForge.java:125`) | Computes VRF input `Blake2b256(word64BE(slot) ‖ η)`, then `SodiumVrf.prove` + `proofToHash` → the 80B proof + 64B output. | The cryptographic lottery ticket; deterministic per (slot, η, key). |
| 4 | Decide leadership | `BlockForge.isLeader` → `LeaderElection.isLeader` (`ForgeLoop.java:179`, `LeaderElection.java:73`) | `leaderValue = bytesToNatural(Blake2b256("L" ‖ vrfOutput))`; leads iff `leaderValue/2^256 < 1−(1−f)^σ`, decided exactly in `FixedPoint`/`NonIntegral.taylorExpCmp`. **σ≤0 guard precedes the f≥1 shortcut.** Not a leader ⇒ return empty. | Bit-for-bit agreement with `cardano-ledger checkLeaderNatValue`, even in the boundary band. |
| 5 | KES evolution window | `ForgeLoop.forgeSlot` step 2 + `evolveTo` (`ForgeLoop.java:189-194,277`) | Maps the slot to a KES period; if it's outside `[currentPeriod, maxKesEvolutions)` skip (a spent period can't re-sign; ≥62 ⇒ network rejects `KESAfterEndOCERT`). Otherwise evolve the key forward (consuming/zeroizing spent material). | Forward security: the KES key is the only mutable state, confined + synchronized. |
| 6 | Chain position | `ForgeLoop.forgeSlot` step 3 (`ForgeLoop.java:198-200`) | `chainDb.tip()` → next block number, parent hash (null at genesis) for the header's `prev_hash`. | A block must link onto the current tip or it orphans. |
| 7 | Build the body | `BlockForge.body(bodyTxs)` + `bodyHash` (`ForgeLoop.java:204-205`, `BlockForge.java:88,193`) | Assembles the 4 parallel segments (bodies, witness sets, aux map, invalid indices) byte-exactly from each tx's preserved raw CBOR; `bodyHash` = `Blake2b256` of the 4 segment hashes concatenated. | The header commits to this hash + size; must match `hashAlonzoTxSeq`. |
| 8 | Encode header_body | `BlockForge.headerBody(...)` (`ForgeLoop.java:208`, `BlockForge.java:140`) | CBOR-encodes the 10-field `header_body` array (block#, slot, prev, issuer vkey, vrf vkey, vrf_cert=[output,proof], body size, body hash, opcert=[hot vkey,seq,period,σ], [major,minor=67]). | These exact bytes are what KES signs and what the network re-hashes. |
| 9 | KES-sign + assemble header | `BlockForge.forgeHeader` → `Sum6Kes.sign` (`ForgeLoop.java:221`, `BlockForge.java:179`, `Sum6Kes.java:110`) | KES-signs the header_body CBOR (448B `Sum6KES Ed25519 Blake2b_256` sig); wraps `[header_body, kes_signature]`. | The signed representation is the M3.5 byte-exact cross-check. |
| 10 | Assemble + hash the block | `BlockForge.assembleBlock` + `Blake2b.hash256(header)` (`ForgeLoop.java:223,230`) | `[header, txBodies, txWitnessSets, aux, invalid]`; block identity hash = Blake2b-256 over the **full header CBOR** (not just header_body — else a real node's prev-hash linkage check trips). | Hashing the full header is the gotcha that made a stock node accept our blocks. |
| 11 | Era-wrap | `ForgeLoop.forgeSlot` (`ForgeLoop.java:231-247`) | ns8 header = `[6, #6.24(header)]` (Conway telescope arm); block = `[7, conway_block]` (HardFork union arm). | The HardFork envelope a peer's decoder expects. |
| 12 | Append | `ChainDb.addBlock(new ChainDb.Block(...))` (`ForgeLoop.java:254`) | Links on `prevHash == tip.hash()` (synchronized); returns false if the tip moved under us. | Atomic tip read + key evolve + append; concurrent pools race here, one wins. |
| 13 | Fold η forward | `BlockProducer.produce` (`forge/BlockProducer.java:167-180`) | On self-maintained η, folds the forged block's VRF output + prev-hash into `PraosNonces.applyBlock` — exactly as a follower derives η from the header. | Keeps η correct into the next epoch for sole producers. |
| 14 | Drain + diffuse | `onForged` consumer (`FullNodeMain.java:1458-1469`) | `diffusion.register(...)`, then `mempool.remove(included)` so the txs aren't re-forged. Peers pull the new block over the duplex N2N serve paths (`RelayServer` / `MultiPeerFollower` duplex). | The block reaches the network; a stock node adopts it (M3.5/M3.x). |

---

## Network layer & mini-protocol inventory

**Transport:** the 8-byte big-endian mux SDU header (`network-mux/.../SduHeader.java`) frames every payload: `u32 transmission_time(µs)` ‖ `u16 (M-bit<<15 | mini_protocol_id)` ‖ `u16 length`. `Mux`/`MuxChannel`/`MuxBearer` demux the conversation-id field onto per-protocol channels; each mini-protocol runs on its own **virtual thread**.

| Protocol | Mux id | Side | Implementing classes |
|---|---|---|---|
| **Handshake** | 0 | N2N | `handshake/Handshake`, `HandshakeClient`, `HandshakeServer`, `VersionData`, `HandshakeResult` |
| (TxSubmission) | 1 | N2C legacy | — (not used; N2C tx submit is via id 6) |
| **ChainSync** | 2 | N2N | `chainsync/ChainSync`, `ChainSyncClient`, `ChainSyncServer`, `ChainSyncResponder`, `BlockHeader`, `EraHeaderPoint` |
| **BlockFetch** | 3 | N2N | `blockfetch/BlockFetch`, `BlockFetchClient`, `BlockFetchServer`, `BlockFetchRequest`, `BlockView` |
| **TxSubmission2** | 4 | N2N | `txsubmission2/TxSubmission2`, `TxSubmission2Client`, `TxSubmission2Server`, `TxProvider`, `TxConsumer` |
| **LocalChainSync** | 5 | N2C | `localchainsync/LocalChainSyncServer` |
| **LocalTxSubmission** | 6 | N2C | `localtxsubmission/LocalTxSubmission`, `LocalTxSubmissionClient/Server`, `LocalTxSubmitHandler` |
| **LocalStateQuery** | 7 | N2C | `localstatequery/LocalStateQuery`, `LocalStateQueryServer/Handler`, `LocalStateQueryMessage` |
| **KeepAlive** | 8 | N2N | `keepalive/KeepAlive`, `KeepAliveClient`, `KeepAliveServer` |
| **LocalTxMonitor** | 9 | N2C | `localtxmonitor/LocalTxMonitor`, `LocalTxMonitorServer/Client/Handler` |
| **PeerSharing** | 10 | N2N | `peersharing/PeerSharing`, `PeerSharingClient/Server`, `PeerAddress` |

Mux ids are enumerated in `network-mux/.../MiniProtocolId.java:23` (the N2C ids are noted as comments there since they belong to the N2C bearer, not the N2N enum). Peer selection/governor (`peerselection/*`) curates a stake-weighted, DNS-resolved ledger-peer set for the multi-peer follow.

**Handshake facts** (`handshake/Handshake.java`): `propose=[0,{vn=>data}]`, `accept=[1,vn,data]`, `refuse=[2,reason]`, `queryReply=[3,table]`; `versionData (v≤10)=[magic, initiatorOnly]`, `(v≥11)=[magic, initiatorOnly, peerSharing, query]`. Map keys are written ascending (canonical). A diffusing outbound connection must propose `initiatorOnly=false` ("I also serve") or the peer never pulls our forged blocks (the DIFF-1 fix).

---

## Serialization / CBOR layer

`cbor` is a from-scratch codec (no library dependency). Highlights:

- **Zero-copy reads** over `java.lang.foreign.MemorySegment` (`CborReader.readByteString`/`readCborInCbor` return slices, not copies).
- **CBOR-in-CBOR tag 24 byte preservation** (`CborReader.java:236`, `CborWriter.java:186`): the inner bytes are returned/stored verbatim, never re-encoded — *essential* because Cardano block/header hashes are computed over exactly those bytes. This is "Cardano spec meets Java reality": a re-encode would change the hash.
- **Indefinite-length containers**: the reader returns negative counts for indefinite arrays/maps and callers loop on `tryReadBreak()` (e.g. `Handshake.decodeProposal`, `readVersionList`).
- **Iterative `skipValue()` with a heap work-stack** (`CborReader.java:275`): a recursive skip blew the JVM stack on hostile deeply-nested input — a `StackOverflowError` is an `Error` that escapes `catch (RuntimeException)` and could kill the node. The work-stack lives on the heap, bounded by input size; `MAX_NESTING_DEPTH = 65536` clears all real Cardano nesting while still tripping a nesting bomb with a clean `CborException`.
- **Decode leniency to match the Haskell ledger, not the CDDL** (`ConwayOutputCodec.java:270`): a value encoded as `[coin, {}]` (empty multiasset) is decoded as ada-only because such outputs are *on-chain* (Preview slot 114551628) and cardano-node accepts them — rejecting would wedge the follower. Conversely Conway is kept strict where the ledger is strict (0-quantity output assets rejected).

---

## Crypto layer

Split across two modules to confine native access (ADR-0008). **No primitive is ever hand-rolled** (rule 10).

**`crypto` (pure-JVM, BouncyCastle):**
- `Blake2b` — Blake2b-256 (hashes) + Blake2b-224 (addresses, pool ids).
- `Ed25519` — sign/verify (KES leaf + opcert).
- `Sum6Kes` — `Sum6KES Ed25519 Blake2b_256`, **our composition** over BouncyCastle Ed25519 (the documented MMM scheme, *not* a primitive). Recursive sum-tree (level 0 = Ed25519 leaf); 448B signature; forward-secure `update` consumes/zeroizes spent key material; `serialize`/`deserialize` match cardano-base's `rawSerialiseSignKeyKES` so a `cardano-cli`-generated `kes.skey` loads directly.
- `OperationalCert` — the opcert `[hot vkey, seq, kes period, cold sig]`.
- `Secp256k1` (ECDSA, canonical low-S) + `SchnorrBip340` (BIP340) — Plutus builtins, BC composition.
- `Sha3`, `Blake2s` — auxiliary hashes.

**`crypto-ffi-sodium` (native via FFM, the only native leaf):**
- `SodiumVrf` — `crypto_vrf_ietfdraft03_*` (proof **80B**, output 64B), what StandardCrypto's `PraosVRF` puts on the wire (verified vs a live Conway node). The block's VRF certificate.
- `SodiumEd25519` — cofactorless, node-correct live verify (libsodium); the live volatile-window accept set (CRY-1).
- `Bls12381` — G1/G2 + pairing + hash-to-curve via supranational/blst (`libblst`), byte-identical to cardano-base by construction. Plutus `bls12_381_*`.
- `SchnorrBip340Native`, `Ed25519BatchNative` — native libsecp256k1 Schnorr; ed25519-dalek `verify_batch` for settled-history replay (2–3× faster, identical accept set, never on the live window).

---

## Notes / unknowns

- `testkit`/`benchmark`/`buildSrc` are infrastructure (test fixtures, JMH, Gradle conventions); not on the runtime block path.
- The phase-1 *enforcement* flip (CONS-2 G3) and Praos header-validation *enforcement* (G3) are gated on divergence-clean soaks; the live default is monitor-mode (`HeaderMonitor`/`BlockValidator` log divergences without rejecting) — see `lode/roadmap.md`.
- Exact `Mux`/`MuxBearer` internal frame-pump line numbers were not transcribed here (the SDU header codec at `SduHeader.java` is the load-bearing part for the presentation).
