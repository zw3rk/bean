---
name: update-how-bean-works
description: >
  Refresh lode/visuals/how-bean-works.html so every claim matches the
  current cardano-bean sources. Use when the user asks to update the
  bean schematic, keep the how-bean-works page in sync with the code,
  refresh the lode visual, or runs /update-how-bean-works. Also use
  after edits to the composition root (Main/FullNodeMain), the boot
  stages, the block import pipeline, the ledger era engines, the Praos
  proposer, the storage stores, the network mux/protocols, or the
  Gradle module structure.
---

# Update the how-bean-works schematic

`lode/visuals/how-bean-works.html` is a snapshot of the code. Source wins. Other notes under `lode/` are context. When a markdown note and a Java type disagree, the page follows the type. Cite only ADRs that exist under `lode/decisions/`; ADR-0040 and ADR-0041 are deliberately unretained — never cite them.

## Procedure

1. Read `lode/visuals/how-bean-works.html`.
2. Re-read the source anchors below. If a named type has moved, search for it and use the new path. On a full refresh, read every anchor. When the user names a subsystem, read that subsystem's anchors and any page section that cites them.
3. Check each claim on the page: class, method, flag, boot-stage name, mini-protocol id, store, verdict, module edge, layer number, thread name, and KPI. Change the page where the source differs. Remove a claim you cannot find in source.
4. Keep the page self-contained. Preserve the section ids the page itself has (today: `overview`, `modules`, `boot`, `follow`, `import`, `eras`, `propose`, `storage`, `crypto`, `network`, `observability`, `auxiliary`, `threads`, `wiring` — however many/whatever they are when you edit), the existing CSS variables, and the requirement that the file works with no network and no script.
5. Set the snapshot stamp to today's date (`YYYY-MM-DD`) only when the page text changes.
6. Leave every other page and asset alone: `docs/images/`, anything else in `lode/visuals/`, and the rest of `lode/`.
7. Do not edit tests. Do not change production code so the page can stay as it is.
8. When the page changed and this session is making commits, commit with `docs(lode): refresh how-bean-works schematic`. Leave the tree uncommitted when the user said not to commit.

## Source anchors

Read these files. Take names and numbers from them. Do not copy numbers out of this skill.

### Composition root and boot

- `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java` — the composition root: boot-stage order, `BootHooks.onStage` markers, every constructed component (follower, reorg executor, adoption observer, servers, mempool), the blocking follow on `main`, and the isolated shutdown step order.
- `node-app/src/main/java/com/zw3rk/bean/node/Main.java` — the `make run` diagnostic follower: `--leios-follow` routing, `--once`, `--network`, `--history-retention`, the mainnet-k pin, the `follow-shutdown` hook.
- `node-app/src/main/java/com/zw3rk/bean/node/NodeConfig.java` — flag names and defaults.
- Same package: `BootConfigStage`, `StorageStage`, `LocalServicesStage`, `LedgerStage`, `PeerSelectionStage`, `ValidationStage`, `FoldSinkStage`/`FollowSinkStage`, `ProductionStage`, `FinishStage`, `FollowStage`, `BootHooks`/`BootProbe` — stage names and what each constructs.

### Follow and import

- `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`, `NodeFollower.java`, `CandidateRegistry.java` and `consensus/src/main/java/com/zw3rk/bean/consensus/MultiPeerSelection.java` — per-peer chain-sync, the candidate registry, the single synchronized selection fold.
- `node-app/src/main/java/com/zw3rk/bean/node/ChainDbReorgExecutor.java` — the only fork-switch driver.
- `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java` and `TPraosHeaderVerify.java` — the header trust chain steps (opcert, KES, VRF, leadership) and what stays a caller-supplied lookup.
- `consensus/src/main/java/com/zw3rk/bean/consensus/SelectView.java` — fork-choice order and tiebreaks; `storage/src/main/java/com/zw3rk/bean/storage/ChainExtension.java` — linkage and slot-order rules.
- `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java`, `MultiPeerBranchLedgerGate.java`, `AnchoredBranchLedger.java` — branch ledger gate verdicts and phase-1 apply; `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Phase2Validator.java` — phase-2 script validation.
- `node-app/src/main/java/com/zw3rk/bean/node/sync/` — the catch-up engines and their entry classes (`TurboChunkSync`, `FromGenesisSync`, `ChainStore`, `SettledCatchUpBoot`, `TurboResidueCatchUp`, `SettledCatchUpStore` and the `*Main` tools), including the `fastCatchUp` default.

### Eras and proposer

- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/era/Era.java` — arm indices, protocol majors, codec/forge availability, `enableDijkstra` ceiling.
- `ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/ByronTxRules.java` + `ByronUtxoReplay.java`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java` + `Mempool.java`, `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java` — the era engine entry classes.
- `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java`, `BlockForge.java`, `BlockPacker.java`, `LeaderElection.java`, `SlotClock.java` — leadership math, block build, minor-version stamp, the linear clock claim.
- `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`, `DynamicMempoolCapacity.java`, `ForgeSyncGate.java`, `ForgeEmptyBodyStatus.java` — the forge gate, capacity defaults and overrides, veto modes.

### Storage, network, crypto

- `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java` — the adoption seam (`AdoptionObserver`, `addBlock`/`addBlockTimed`, `switchToForkGuarded`), rollback bound, k guard; plus `ImmutableDb`, `VolatileDb`, `LsmUtxoStore`/`RawUtxoStore`, `EbTxStore`, `SealPolicy`/`Segment`, `Pruner` in the same package, and `node-app/src/main/java/com/zw3rk/bean/node/HistoryRetention.java` for truncation defaults.
- `network-mux/src/main/java/com/zw3rk/bean/network/mux/` (`Mux`, `MuxBearer`, `MuxChannel`, `SduHeader`, `MiniProtocolId`, `EgressScheduler`) — SDU shape, M-bit, mini-protocol ids, egress priority.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/` — the `handshake/`, `chainsync/`, `blockfetch/` packages (version tables, `PraosHeaderCodec`, `decodeTolerant`, fetched-block verification) and `relay/RelayServer.java`; `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java` — N2C protocol ids and per-connection threading.
- `node-diffusion/src/main/java/com/zw3rk/bean/node/n2n/` and `NetworkTarget.java` — follow sessions, peer discovery, named-network resolution.
- `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/sodium/` (`SodiumLibrary`, `SodiumEd25519`, `SodiumVrf`, `Bls12381`, `SodiumBip32Ed25519`) — the sole FFM native leaf, its load path and accept set; `node-app/src/main/java/com/zw3rk/bean/node/NativeCrypto.java` — the boot requirement; `scripts/check-native-access.sh` and `scripts/jextract-libsodium.sh` — the allow-list and binding generation.

### Observability and modules

- `node-observability-api/src/main/java/com/zw3rk/bean/observability/jfr/BeanEventNames.java` — the JFR event vocabulary; `node-app/src/main/java/com/zw3rk/bean/node/perf/jfr/BlockAdoptionEvents.java` and `perf/MetricsServer.java` — the adoption observer and the metrics series; the `scripts/check-node-diagnostics-*.sh` trio — the diagnostics gates.
- `settings.gradle.kts` — the module list; `config/architecture/module-layers.tsv` + `scripts/check-dependency-direction.sh` — layer numbers and edge rules; each module's `build.gradle.kts` — the real `project(":x")` edges.

## Adoption seam

The `import` section's final step and the `wiring` section must describe what the chain store and `FullNodeMain` actually do: `ChainDb` fires its `AdoptionObserver` under the store's monitor from a linked public append (`addBlock`/`addBlockTimed`) or a committed fork switch (`switchToForkGuarded`), and the root installs it as `BlockAdoptionEvents.observer(magic)`. When that seam, its firing points, or the installed observer change, rewrite those passages from `ChainDb.java` and `FullNodeMain.java`, never from memory.

## Auxiliary mains

Name an auxiliary component on the page only while its class exists and is actually wired — routed or constructed by `Main.java`/`FullNodeMain.java`, or documented as used in `lode/runbooks/` (the usage map). Candidates live under `node-app/src/main/java/com/zw3rk/bean/node/`: `leios/LeiosFollowMain`, `sync/TurboChunkSyncMain`, `sync/FromGenesisSyncMain`, `forge/ForgeServeMain`, `localclient/LocalNodeMain`, `SnapshotMain`, the `mithril/` signer set, `replay/GenesisReplayMain`. An unwired class is deliberately dark or dead — say which, or drop it.

## Report

Name each claim that changed and the source file that justified it. Say whether you committed. When nothing drifted, say so and leave the stamp unchanged.
