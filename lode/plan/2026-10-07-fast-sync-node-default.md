---
type: Plan
title: "Fast sync as the node default — design, review and workstreams (2026-10-07)"
---

> **Owner directives, 2026-10-07:** "We should make sure the fast-path is always the default, the slow path only a
> backup." and "make turbo sync the node default too".
>
> **Status:** architect plan reviewed by an independent reviewer — verdict APPROVE WITH CHANGES. The section
> "Independent review" at the end is BINDING where it changes the plan (R1 no forging during the stage; R2 the
> settled boundary is confirmed by hash with a majority; R3 the ledger check is synchronous and never dropped;
> R4 the parity gate continues through the volatile tail and a rollback, on the production composition; and its
> Medium findings). Owner decision D1 is settled by the directive: re-found the settled catch-up, then make it the
> default; the existing turbo residue path is unsound and is made unreachable first (workstream W2).
> Open owner decisions: D3, D4, D5, D8, D9 (section 8 and the review's list). D6 and D7 follow the recommendations.

# Fast sync as the node default: design and implementation plan

Architect stage, read-only. Integration branch `fix/k-vrfbind-header-vrf-key-binding` at `8a96d94e4`
(the branch moved to `32affb8b7`, a documentation commit, during this work; no cited source file
changed). Date 2026-10-07. Probe branch `plan/turbo-default` (never merge), worktree
`/Users/angerman/Projects/iohk/bean-plan-turbo-default`, commits `56a8f4d6b` and `222415c56`.

Path short forms: `N/` = `node-app/src/main/java/com/zw3rk/bean/node/`,
`C/` = `consensus/src/main/java/com/zw3rk/bean/consensus/`, `G/` = `bean-agent-work/grok/`.
"Proven" means a saved probe or a saved measurement. "Read" means the code was read and is cited.
"Documented" means a repository note says so and I did not re-measure it.

## 0. Result

1. **The existing turbo residue path cannot become the default as it is.** It is not only unsoaked.
   It bypasses the composed follow sink. Two probes on the current head prove a wrong state after
   the follower's next block (section 2, V6 and V7). An operator who sets `BEAN_TURBO_RESIDUE=1`
   today gets, by these probes, a node with a wrong stake state and a wrong UTxO view (the probes
   use the production sink classes on a synthetic span, not a full node boot). Workstream W2
   closes that first.
2. **The fix is a re-foundation, not a rewrite.** Keep the turbo fetch engine. Replace the state
   advance by the composed core sink that the boot replay already drives, and add the follower's
   own header, body and ledger checks. A third probe proves the core of this: bulk store into the
   ChainDb only, then the existing parallel local replay, gives the same UTxO and stake state as a
   conventional catch-up.
3. **Row 3 is a pure default change.** Every live unit passes `--follow-pipeline-depth 16`. The
   code default is 1. Make 16 the default.
4. **A floor stays.** The bulk path may only cover the settled span. On mainnet the last k = 2160
   blocks are about 12 h of chain, and the follower takes about 28 to 36 min for them at its
   documented rate. The follower's phase split is not measured. W0 measures it before any design
   for it (W9).
5. Restart cost on the mainnet producer is dominated by the local re-fold from the snapshot
   (documented about 24 min, and it grows with the age of the snapshot). That is audit row 4, out
   of scope here, and the largest follow-up.

## 1. Current state

### 1.1 What the live units pass (read, deployment configuration, read-only)

| Network | Launcher | Follow topology | Boot source | Depth | Turbo |
|---|---|---|---|---|---|
| mainnet (node-1) | `zw3rk/nixops` `shared/services/bean-pool.nix:86-96` | multi-peer, `--peers` 3 relays (`:160-164`) | `--snapshot` = highest slot directory (`:73`, `:90`) | `--follow-pipeline-depth 16` (`:93`) | not set |
| preview | `bitgongjakso/bean-ops` `ops/darwin-2/bean-node.sh:105-107` | multi-peer, `--peers` + `--ledger-peers 20` | fixed snapshot `119084803` | 16 (`:107`) | not set |
| preprod | same file `:135-140` | multi-peer, `--peers` + `--ledger-peers 20` | fixed snapshot `128368853` | 16 (`:140`) | not set |
| Leios (magic 164) | same file `:175-176`; live launcher `leios-supervisor.sh:623` | multi-peer; `--target` is only a process marker | from genesis, `--shelley-genesis` | 16 | not applicable |

`BEAN_TURBO_RESIDUE` and `BEAN_FOLLOW_PIPELINE_DEPTH` occur in no launcher (grep of `zw3rk/nixops`
and `bitgongjakso/bean-ops`: no hit). `cardano-bean` has no `ops/` directory (retired by
`9b859c765`). No live unit uses the single-peer follow. Mainnet also runs
`BEAN_ENFORCE_VALIDATION=0` (`bean-pool.nix:313`), `-Dcardano.bean.peer.leadership.off=true`
(`:216`) and `-Dcardano.bean.ledger.checkpoint=true` in VERIFY mode (`:198`).

### 1.2 Situations

| Situation | What the node does today | Rate | Fast path | Slow path | Default today |
|---|---|---|---|---|---|
| (a) empty database, no snapshot, mainnet / preprod / preview | No usable sync. With `--shelley-genesis` on a Byron-prefix network the boot is refused (`N/FullNodeMain.java:889-918`). Without it the follow sink is null (`N/NodeBootstrap.java:251-253`); the single-peer follower throws on the first pre-Conway block (`N/NodeFollower.java:1685-1689`); the multi-peer follower skips pre-Conway headers (`N/MultiPeerFollower.java:4384-4392`) and its validator rejects them (`N/PeerHeaderValidator.java:405-407`). Read, not run. | none | none in the node | none in the node | a silent non-sync |
| (a) same, separate tools | `FromGenesisSyncMain` (peer turbo) and `TurboChunkSyncMain` (chunk turbo) build a standalone `ImmutableDb` file with witness, conservation and chain-link checks (`N/sync/ChainStore.java` class comment). They build no node ledger state. | mainnet to tip in 55 min at about 73 MB/s with a wide peer pool (documented, `lode/research/performance/from-genesis-network-sync.md:10-11`); preview 2.06 M blocks in about 10 min (`from-genesis-sync-timing.md:19`) | both tools default to parallel fetch | not applicable | not reachable from the node |
| (a) Leios | Follows from genesis with the multi-peer follower, seeded from `FromGenesisEpochNonce` (`N/FollowStage.java:200-204`). No Mithril aggregator exists for it (`N/SnapshotDownloader.java:55-60` lists three networks). | not measured | none | the follower | the follower |
| (b) snapshot boot, residue (S, T] | The follower fetches and applies every block in order. Multi-peer: one batched BlockFetch per selected run from one peer, single-flight, 4 s budget (`N/MultiPeerFollower.java:5412-5450`, `:443`), at most 512 blocks per adoption (`N/ChainDbReorgExecutor.java:168`). Single-peer: ChainSync pipelining 100 (`N/NodeFollower.java:1666`). | 8 to 33 slots/s (documented, `lode/plan/turbo-snapshot-residue.md:11-13`); about 20 to 23 slots/s (`lode/research/consensus/fast-restart-rca.md:178,200`); 26 times real time on mainnet on 2026-08-02, which is about 1.3 blocks/s (`bean-ops/ops/darwin-2/bean-node.sh:118-119`). Phase split not measured. | `TurboResidueBoot`, opt-in, unsound (section 2) | the follower | the follower |
| (c) restart with a database, snapshot path | Local replay of the stored chain from the snapshot through the composed core sink, parallel decode (`N/SnapshotBoot.java:90-106`, called at `N/FinishStage.java:147-148`). Then the follower fetches only the blocks made while the node was down. After a SIGKILL the last k blocks have no sidecar and come from the network (`fast-restart-rca.md`, Part 2, crash-safety scope). | replay: about 24 min on mainnet (documented in project notes, not verified); gap: the (b) rate, so 1 h down costs about 2.3 min, 1 day about 55 min, 9.5 days took 8.6 h (documented) | `ParallelSettledReplay` | `SettledSinkReplay` (`-Dcardano.bean.replay.parallel=false`, `SnapshotBoot.java:101`) | fast |
| (c) restart, Leios (from genesis) | Stake re-fold (`FromGenesisCertStateReplay`), nonce fold, serial UTxO window replay (`N/SnapshotBoot.java:113-135`). Audit row 5, out of scope. | not measured | none | serial | serial |
| (d) steady follow, multi-peer | Header intake: depth 1 is a synchronous `requestNext` loop; depth above 1 keeps a window of requests in flight (`N/MultiPeerFollower.java:4010-4027`). Default 1 (`N/NodeConfig.java:415-421`, bounds 1 to 1024 at `:603`). Catch-up cadence fast path default true (`N/CatchupCadence.java:59-62`). | not measured here | depth 16 | depth 1 | code default slow; every live unit fast |
| (d) steady follow, single-peer | Pipelining fixed at 100 (`N/NodeFollower.java:1666`). | not measured | built in | none | fast |

Checks of the supervisor's statements: all hold, with two corrections. (1) "experimental, must
clear a soak" understates the turbo residue path: it is structurally wrong for the present node.
(2) `N/sync/TurboResidueBoot.java:110` says a from-genesis boot "already turbos". That is false
(row (a)).

Measured here (2026-10-07, loaded development machine, single thread): the conventional offline
catch-up (`MonitoredRuleSoakMain`: production `BlockValidator` in count mode, stake tracker,
governance, RATIFY) over real mainnet blocks of epoch 658 runs at 5.9 blocks/s, about 117 slots/s
(section 5.4). That is 4 to 6 times the follower's documented network rate (20 to 26 slots/s, on
another machine). It suggests, and does not prove, that the ledger check and the fold are not the
follower's limit. W0 measures the split.

## 2. Validation equivalence

### 2.1 The reference: what the live follower runs on a catch-up block

| # | Check or fold | Multi-peer follow (every live unit) | Single-peer follow |
|---|---|---|---|
| 1 | Header decode | `BlockHeader.decode` at `N/MultiPeerFollower.java:4384` | same decoder |
| 2 | Header validation: VRF, KES, opcert, counter, leadership | `PeerHeaderValidator.verify` through `fragment.extend`, always enforced for structure (`N/MultiPeerFollower.java:4393-4396`, `N/EnforcementPosture.java:28-34`). Leadership is off on the live units by the kill switch. | `HeaderMonitor.check` (`N/NodeFollower.java:1263`), monitor unless enforce |
| 3 | Fetched block: point, era, header identity, header fields, body hash, declared and actual body size, wire strictness | `FetchedBlockVerifier.verify` on the fetch task (`network-protocols/.../blockfetch/FetchedBlockVerifier.java:56-255`, called from `N/MultiPeerFollower.java:5441-5449`) | `NodeFollower.validateFetchedBlock` (`:1682-1716`) |
| 4 | Phase-1 and phase-2 | `MultiPeerBranchLedgerGate`, property `cardano.bean.multipeer.ledgerGate`, default `monitor` (`N/MultiPeerBranchLedgerGate.java:141`). Monitor is asynchronous with a queue of k/4 blocks (`:160`); a catch-up chunk above the budget is dropped and counted, by design (class comment). Enforce is synchronous. | `BlockValidator.check` (`N/NodeFollower.java:1482`) |
| 5 | Store, then fold | `ChainDb.addBlock`, then the composed sink: UTxO (`MultiForkUtxoSink` with the collateral recorder), governance, enactors, stake tracker, mempool prune, RATIFY (`N/NodeBootstrap.java:254-321`), inside the settled bracket (`N/FollowSinkStage.java:118-120`) | same sink (`N/NodeFollower.java:1946-1968`) |
| 6 | Praos nonce | evolved in the per-peer validators; checkpoint by `SettledNonceCheckpointer` (`N/MultiPeerFollowBoot.java:229-238`) | `HeaderMonitor` |
| 7 | Census and readiness | `SigmaFoldCensus` counts every dropped body inside the tracker fold; `sigmaDependentStateReady` gates leadership and the mempool (`C/runtime/LedgerStateTracker.java:978`, `N/ProducerWiring.java:1236`) | same |
| 8 | Mithril and index sinks | pull from the ChainDb (`N/mithril/SettledRangeAppender.java:65-125`, `N/mithril/MithrilEntityRuntime.java:684-690`); the index reads the ImmutableDb (documented) | same |

### 2.2 Fast paths against that reference

**Row 3, pipelined header intake.** Each reply goes through the same `handle(...)`
(`N/MultiPeerFollower.java:4027-4030`). No check differs. No defect.

**Restart replay, `ParallelSettledReplay` against `SettledSinkReplay`.** Same sink, same order;
only the pure decode runs in parallel (`N/ParallelSettledReplay.java:46-55`).
`ParallelSettledReplayTest` pins UTxO, stake and nonce parity. Neither driver validates; the blocks
were validated when the follower first stored them. No defect.

**Turbo residue (`TurboResidueBoot` → `TurboResidueCatchUp` → `ResidueLedgerStore`).** Every
difference below is a defect. No decision record accepts any of them. The plan document lists the
conservation gap as an open item only (`lode/plan/turbo-snapshot-residue.md`, "Open items" 3).

| Id | Difference | Evidence |
|---|---|---|
| V1 | A second decoder. The witness pass decodes with `MultiEraReplay.decodeOne`, which is hand-maintained and has a known gap for Dijkstra sub-transactions (`N/replay/MultiEraReplay.java:66-80`). The follower's `BlockView` strictness and the decoder conformance rules of the T2 work do not apply to it. | read |
| V2 | No body commitment. A served range is bound by the header hash of its first and last block only (`N/sync/FromGenesisSync.java:1416-1420`); each block is then linked by `prev_hash` (`N/sync/ResidueLedgerStore.java:172-181`). No body hash, no body size, no wire check. A peer can keep the header and replace the body. | read |
| V3 | No header validation on the multi-peer path. The nonce checkpoint folds with a no-op crypto and `fastForwardThrough` (`N/TurboResidueNonceCheckpoint.java:72-73,147`). The header stream comes from one peer and is not validated (`N/sync/FromGenesisSync.java:80-82`). The settled boundary comes from peers' claimed tips (`N/sync/TurboResidueCatchUp.java:293-313`, `N/sync/SettledResidueSpan.java:96-108`). The single-peer path does run `HeaderMonitor.check` (`N/sync/TurboResidueBoot.java:130`). | read |
| V4 | Phase-1: only vkey witness signatures (`ResidueLedgerStore.java:154-161`). Conservation does not run because the replay map is not seeded (`:91-95`). No other rule runs. | read |
| V5 | Phase-2: none. | read |
| V6 | UTxO: the store calls `SnapshotUtxoLsm.applyBlock` directly (`ResidueLedgerStore.java:200`). The node's UTxO slot is the `MultiForkUtxoSink`, which publishes its own handle with `adoptHandle`; the two modes must not be mixed (`N/FoldSinkStage.java:118-141`, `C/utxo/SnapshotUtxoLsm.java:1100-1109`). The sink still stands at S (`N/MultiForkUtxoSink.java:138-139`). Its first publish drops the turbo layers that were not yet folded into the runs (fold cadence at `SnapshotUtxoLsm.java:850-858`: only the part deeper than `maxHistory`). | **proven**, probe 2: a base output spent inside the span reads live again (`live = 1001` against `0001`) |
| V7 | Stake, rewards, pots, governance, enactors, RATIFY, collateral record, settled bracket: none sees the span. The boot replay ran earlier (`N/FinishStage.java:147`, turbo runs at `N/FollowStage.java:134`), and the multi-peer follower resumes at the ChainDb tip (`N/MultiPeerFollower.java:4056-4090`). | **proven**, probe 1: pool registration and delegated stake are missing (`poolRegistered=false`, `delegatedStake=0` against `true`, `100`) |
| V8 | The census does not see V7. The drops never enter the tracker, so `sigmaDependentStateReady` stays true. | derived from V7 and `SigmaFoldCensus`; the census value was not probed |
| V9 | Single-peer: the composed sink reports the earliest sub-sink point, which is S (`C/runtime/CompositeBlockSink.java:194-203`), so the follower resumes at S and fetches the whole span again (`N/NodeFollower.java:608-612`, `:2031-2041`). Turbo gains nothing there. | derived; probe 2 shows the sink at S after turbo |
| V10 | The existing parity test compares the ChainDb tip, the UTxO point and the nonce only (`node-app/src/test/.../TurboResidueHandoffParitySoakTest.java:55,208-252`). It does not compare UTxO contents, stake or governance. | read |

After a restart the boot replay folds the stored span through the composed sink, so the state
heals. The wrong state lives from the handoff to the next restart. On a producer that is the
window in which it forges.

**`FromGenesisSyncMain`, `TurboChunkSyncMain`.** Separate tools with the V1 to V5 properties.
They feed no node state. Out of this plan, except that their documentation must say so (W8).

Probe logs: `G/logs/turbo-default-probe1-red.log`, `turbo-default-probe2-red.log`, and the
re-run on the current head with probe 3, `turbo-default-probe3-green-and-1-2-red.log`
(3 tests, 2 failed as before, probe 3 passed).

## 3. Target

### 3.1 Rules

- T1. One path advances ledger state: the composed core sink. One set of checks: the follower's.
  A fast path changes only how blocks arrive and which pure work runs in parallel.
- T2. The fast path is the default. The conventional path takes over when the fast path cannot
  run or stops. Every such change logs one WARNING and counts one metric.
- T3. One documented switch forces the backup.

### 3.2 Per situation

| Situation | Default (fast) | Automatic fallback | Forced backup |
|---|---|---|---|
| (a) public network, empty database, no snapshot | Stop the boot with one line that names `make snapshot` and `--snapshot` (W6). With owner decision D3: download and verify the latest certified snapshot in the node (`SnapshotDownloader`), then (b). | none; the present silent non-sync is removed | not applicable |
| (a) Leios | the follower from genesis (the only path). The settled catch-up stage does not apply in the first cut (no snapshot seed; Endorser Block closures). | not applicable | not applicable |
| (b) snapshot boot | settled catch-up stage over (S, quorum tip − k], then the follower | the follower takes the rest from the last stored block | `-Dcardano.bean.sync.fastCatchUp=false` |
| (c) restart | local parallel replay (already the default); then the settled catch-up stage if the gap is larger than k plus one fetch unit; else the follower | the follower | same property; `-Dcardano.bean.replay.parallel=false` for the replay |
| (d) steady follow | `--follow-pipeline-depth 16` | none needed | `--follow-pipeline-depth 1` |

The switch, in the registry style of `lode/research/multi-network/system-properties.md`:

| Property | Read site | When read | Class | Notes |
|---|---|---|---|---|
| `cardano.bean.sync.fastCatchUp` | `N/sync/SettledCatchUpBoot.java` (new) | LIVE (boot, once) | (i) | default `true`; `false` skips the settled catch-up stage and the follower fetches the whole gap |

`BEAN_TURBO_RESIDUE`: no ops script sets it (section 1.1). Keep it for one release as a
deprecated alias: `0` or `false` acts as `fastCatchUp=false` with a WARNING; `1` logs a WARNING
and changes nothing. Remove it in the release after.

### 3.3 The settled catch-up stage

Kept: `SettledResidueSpan`, `TurboResidueCatchUp` (quorum tip, passes, fresh-peer filter),
`FromGenesisSync` (parallel fetch, reorder, hedge, header migration), the `SyncStore` seam,
`TurboResidueNonceCheckpoint`. Replaced: the body of `ResidueLedgerStore.applyAndStore`. Removed
from the node path: `MultiEraReplay` (it stays the gate of the two separate tools).

Per in-order batch, on the store thread:

1. Body check: `FetchedBlockVerifier.verify` against the header of the same block (closes V1, V2).
2. Header check: one `PeerHeaderValidator` seeded exactly as a follow validator
   (`N/MultiPeerFollowBoot.java:157-218`: resumable checkpoint, else the snapshot), with the
   production crypto and the live distribution; `verify` per header in order (closes V3). Single-peer:
   `HeaderMonitor.check`, as the follower does.
3. Ledger check: the configured gate. `enforce`: synchronous, a refusal stops the stage before the
   block is stored. `monitor`: the same judge, synchronous, logged and counted, never dropped. `off`:
   none. The stage therefore never checks less than the follower in the same posture (closes V4, V5).
4. Store and fold, block by block, in the follower's order: `ChainDb.addBlock`, then the composed
   core sink (`replaySink`, the sink the boot replay uses, `N/FollowSinkStage.java:126-142`), with
   the store rolled back to the parent when the apply throws (`N/NodeFollower.java:1946-1990`)
   (closes V6 to V9). Decode may run in parallel, apply never (`PreDecodedBlock`,
   `ParallelSettledReplay.decodeBatch`).

Probe 3 proves step 4 on a synthetic span with the production-shaped sink
(`MultiForkUtxoSink` over the LSM, then the tracker): UTxO liveness, pool registration, delegated
stake and the sink point equal the conventional run.

### 3.4 Handoff conditions

At the handoff block H (the last stored block, at or below quorum tip − k):

| State | Condition at H | How it is met |
|---|---|---|
| ChainDb | tip = H; each stored block has the network block number, slot, hash, parent hash, the ns8 header and the bare block bytes | `ResidueLedgerStore.java:186-187,253-272` already writes this form; `Regression_turbo_residue_stored_header_ns8_decodable` |
| Composed sink | `appliedPoint()` = H for every sub-sink | store and apply move together per block; the stage asserts it and aborts loudly otherwise |
| UTxO | the multi-fork sink holds the span; the periodic `persistUpTo(durable slot)` folds it as during any follow (`N/BootServices.java:244-246`, `N/ServeStage.java:225-228`) | same sink |
| Stake snapshots mark / set / go, rewards, pots, governance, enactors, pulser freeze, collateral records | equal to a conventional fold | same sink; proven by the parity gate (section 5) |
| Nonce, multi-peer | a `PraosNonceCheckpoint` at H with the nonce tuple, the epoch and the opcert counters; the candidate freezes at ⌈4k/f⌉ from genesis (`N/sync/TurboResidueBoot.java:278`). It seeds the per-peer validators and nothing else: H is k blocks above the settled tip, so it is not the seed of the settled nonce checkpointer (corrected 2026-10-13, FS-W4b; see "The nonce file and a restart" below) | `TurboResidueNonceCheckpoint.writeAtHandoff` re-folds from disk; the stage also compares it with its validating validator and refuses the write on a difference. `followMultiPeer` seeds every validator from it (`MultiPeerFollowBoot.snapshotSeed`). The settled nonce checkpointer gets its own seed, taken by `FollowStage` before the stage runs (`MultiPeerFollowBoot.settledSeed`: a checkpoint at or below the settled tip, else the snapshot); its first tick after the handoff rewrites the file at the settled tip. |
| Nonce, single-peer | the `HeaderMonitor` stands at H | folded per header; idempotent per slot (`N/HeaderMonitor.java:160`) |
| Checkpoints | the UTxO overlay checkpoint follows the sink. The settled nonce checkpoint, the settled ledger checkpoint and the pulser sidecar stand at the settled tip (H − k at the handoff) from the first checkpointer ticks after the handoff (nonce 15 s, ledger 60 s), as on a node that caught up conventionally. During the stage itself none of the three is written (corrected 2026-10-13, FS-W4b: this row said "follow the sink", which was true for the fold and false for the write for k blocks after H) | the settled bracket is inside the core sink (`N/FollowSinkStage.java:118-126`), so the settled pair folds the stage's blocks; the ledger checkpointer writes only when the nonce file names its own settled point (`SettledLedgerCheckpointer.advanceBounded`), which the row above now provides. Proven by the parity gate with the settled digest on and the stage's real handoff writer (`Regression_fs_w3_parity_harness_settled_handoff`; the real mainnet span). |
| Census | counts every drop of the span | the tracker folds the span |
| Forge readiness | no forge during the stage | the tip is more than 45 slots behind wall clock (`N/ForgeSyncGate.java:93`, `--forge-max-slots-behind 45`); the producer starts before the follow stage (`N/FullNodeMain.java:471-493`) |

- **Crash or restart in the middle.** The ChainDb holds (S, x]. The next boot replays (S, x]
  through the composed sink (`N/SnapshotBoot.java:90-106`) and the stage resumes at x
  (`ResidueLedgerStore.java:139-147`; pass budget from the durable tip,
  `N/sync/TurboResidueCatchUp.java` `storeHeight` / `passBudget`). No own recovery code. A crash
  before the checkpoint write leaves the older checkpoint or the snapshot seed, as after any crash.
- **The nonce file and a restart (FS-W4b, 2026-10-13).** There is one `praos-nonce` file. What it
  names, and what a restart does with it:

  | Moment | The file names | A restart seeds the per-peer validators from |
  |---|---|---|
  | before and during the stage | what the last run left: nothing, or a checkpoint at a settled tip (a block of the immutable store). The stage writes only at the handoff, and the settled checkpointer's thread starts after it | the snapshot, or that checkpoint. A kill leaves the store at its immutable tip, which is at or above a settled checkpoint |
  | at the handoff, until the first tick of the settled checkpointer (it runs as soon as `followMultiPeer` has taken the validators' seed) | H, the chain tip, k blocks above the settled tip, with the state the stage compared with its validating validator | clean stop: the volatile part of the store is kept, the tip is H, the file is honoured (on the chain, not above the tip). Kill: the store comes back k blocks below H, the file is above the tip and is NOT honoured (`FullNodeMain.resumableCheckpoint`, one WARNING); the validators seed from the snapshot and fast-forward over the stored chain, and the stage runs again |
  | after the first tick | the settled tip, and from then on always a block of the immutable store | that block: on the stored chain and at or below the recovered tip after a clean stop and after a kill. The headers above it were checked with the follower's validator before they were stored |

  In the running node the validators keep the seed at H they took after the stage; the rewrite of
  the file does not touch them. The settled checkpointer never takes a checkpoint above the settled
  tip as its seed when a fold from the snapshot covers the stored chain (the boot stands at the
  snapshot's own point, and the store is empty, holds the snapshot's block, or starts right after
  it): it folds from the snapshot and writes at the settled tip on its first tick, also on the
  restart of the second row. Otherwise that checkpoint stays its seed and one WARNING says so. R2 holds
  for that write: every stored block was confirmed by (slot, hash) with a strict majority before
  the stage stored it, and the settled tip is a stored block. R1 is not touched: the forge gate's
  network-tip seam is as before. Not closed: a store that does not reach back to the snapshot
  (seeded from an older checkpoint) loses that checkpoint's file at the handoff; a kill between
  the handoff and the first tick then leaves a file above the recovered tip and no state to fold
  from, and the follower refuses to start (the #78 seed-gap guard, loud). Before FS-W4b that
  window was k blocks long; it is now the moment between the handoff and the first tick.
- **Rollback near the handoff.** The stage stops k blocks below the quorum tip. The last k stored
  blocks stay in the ChainDb's volatile part and in the sinks' volatile layers and undo frames, so
  a follower rollback up to k deep into the stored span runs normally (read, not probed; W4 has
  the test). The deep re-anchor guard is unchanged (`N/FollowStage.java:154-162`).
- **Peers unreachable or short.** No snapshot height or no tip quorum: skip (`TurboResidueCatchUp.java:111-118`,
  `SettledResidueSpan.java:144-148`). A short pass hands off what is stored
  (`TurboResidueCatchUp.java:192-194`). Today these log at INFO; the target logs a WARNING.
- **A check fails.** The stage stops before it stores the block. The follower continues from the
  last good block in its own posture.
- **Mithril source unreachable** (only with D4): fall back to peers for that span, WARNING.
- **No Mithril (Leios).** The stage logs one INFO line and does not run.

## 4. Mithril certified archives as the bulk block source

Facts.

- Recorded measurement (not re-run here): the whole of mainnet downloaded, SHA-256-checked against
  the certified digest list and decoded in about 2 h 21 min on the development machine; last leg 1,613 blocks/s and 24.7 MB/s
  uncompressed; download and unpack are the bound
  (`lode/plan/2026-10-04-mithril-full-signer-implementation.md:322`). Volume about 56 GB.
- Documented: the peer turbo reaches the mainnet tip in 55 min at about 73 MB/s with a wide peer
  pool on another machine; one peer gives about 3 to 4 MB/s
  (`from-genesis-network-sync.md:10-11`, `lode/research/genesis-sync/sync-and-fold-paths.md:32-33`).
  The two numbers come from different machines and links. They are not a comparison.
- Trust: the Mithril stake-threshold signature covers the immutable files; the ledger state is
  covered by a separate key (ADR-0013, context). The download is untrusted plumbing because bean
  verifies again (ADR-0014). The snapshot boot stays the default and a genesis mode is the
  trustless one (ADR-0018, decision 1). A snapshot boot already trusts this certificate chain for
  S, so the archives add no new trust root.
- Scope: a snapshot boot needs no block before S for its state. The archives can cover only
  (S, certified immutable tip]. In the local mainnet data the ledger state is at the end of chunk
  9219 (slot 199,151,949) and the certified tip was 9223 by the directory name, about one day of
  chain. Peers are needed above it in any case.
- Volume, measured on the local files: the mainnet chunks 9219 to 9235 are 6.7 to 15.8 MB each
  (about 1,080 blocks per chunk, so about 10 KB per block). One day of residue is about 45 MB. The
  follower's documented 1.3 blocks/s is therefore about 13 KB/s; bandwidth is not its limit.
- With the target of section 3 an archive block is only a body. It passes the same header, body
  and ledger checks as a block from a peer. Nothing is trusted for validity.

Recommendation (owner decision D4): **peers stay the default source for the node. The certified
archive becomes an optional second source in front of the peers for the span up to the certified
tip, off by default, and never the only source.** Reasons: the residue is 10³ to 10⁴ blocks and
tens of MB, so the download is not the bound (W0 finds what is); the archive adds an HTTPS and CDN dependency
to a producer boot; it cannot replace the peers. Alternative: archive first by default on the
three Mithril networks. It gives independence from the pool's own relays for about one day of
chain and costs the dependency. Full history before S in the ChainDb is a retention question
(ADR-0020) and a follow-up, not part of this plan.

## 5. The parity gate

### 5.1 Experiment

Run the conventional catch-up and the new stage from the same snapshot over the same real blocks,
offline, and compare state digests.

- Conventional driver: `N/bench/MonitoredRuleSoakMain.java` (`make monitored-soak`). It boots the
  snapshot UTxO, seeds the tracker, the governance tracker and RATIFY as the node does, and drives
  `NodeFollower.adoptDecodedBlock` block by block (class comment).
- New in W3: `--state-digest-out <file>` and `--driver bulk`. The bulk driver feeds the same
  chunk blocks through the new store seam in fetch-unit batches. A small in-process peer
  (the one the `Regression_200` tests use) covers the fetch engine.
- Compared at H, at every epoch boundary and at the candidate-freeze slot:
  1. ChainDb: tip slot, hash and block number; a running SHA-256 over every stored record.
  2. UTxO: count, total lovelace and a SHA-256 over the sorted live set
     (`SnapshotUtxoLsm.forEachLiveOutput`, `C/utxo/SnapshotUtxoLsm.java:1354`); the LSM point, the
     flushed frontier and the multi-fork sink point.
  3. Praos: epoch, the five nonces (epoch, evolving, candidate, lab, last epoch block), the opcert
     counters, and the bytes of the `PraosNonceCheckpoint` file.
  4. Stake and governance: the bytes of the ledger checkpoint (the form the #157 VERIFY mode
     already compares byte for byte), the `SigmaOracleCapture` rows per boundary (`--sigma-out`),
     the census counts, the pulser freeze sidecar bytes.
  5. Forge readiness: `sigmaDependentStateReady()`, and the leader schedule of a fixed test pool
     key for the next epoch computed from each run.
- Fault variants: kill the bulk driver at a random block and resume; one block with a changed
  body; one header with a bad KES signature. Pass: the bulk run stops before the bad block and
  equals the conventional state at the block before; the resumed run equals the uninterrupted one.

### 5.2 Spans and data

| Span | Data | On this machine | Covers |
|---|---|---|---|
| mainnet, epoch 658 into 659 | `G/data/mw2/mainnet-e658-i9223/ancillary` (ledger state at slot 199,151,949; state 657 MB, tables 2.0 GB) and `immutable` chunks 9219 to 9235 (185 MB; the MW2 run used 9219 to 9229 through `G/data/mw2/chunks-short`) | yes, 4.1 GB | the candidate freeze (slot 199,152,000, 51 slots after the snapshot) and the boundary 658 → 659 (slot 199,324,800). Oracle: the certified stake distribution `G/data/mithril/mainnet-csd-658.json` through `--csd-vector`. |
| preview, two boundaries | a current snapshot and its chunks from the public Mithril CDN | no; `G/data/preview-e1432-i28640/ancillary` is empty, only 18 MB of chunks remain | k = 432, two epoch boundaries in two days of chain |
| Leios, hard-fork boundary | `G/data/ws88/oracle-db/immutable` (661 chunks of the Haskell node), `G/data/ws88/ledger-states/ledger-state-e28..e33.json`, `G/data/ws93/genesis`, `G/data/ws98/db` | yes | the stage does not run on Leios in the first cut. Use this span for the replay drivers (parallel against serial) and for the stage's body and header checks in count mode. The epoch of the Conway → Dijkstra fork in this chain was not read. |

Several older data directories under `G/data/` are empty (cleaned on 2026-10-06). Check the size
before a run.

### 5.3 Pass

All digests equal at every comparison point on the mainnet span and the preview span. Zero header
and body refusals. Equal phase-1 and phase-2 divergence counters. The certified stake check passes
in both drivers. All fault variants pass.

### 5.4 Measured reference and limits

The conventional driver already ran over the mainnet span in the MW2 work: 10,845 blocks, 90,468
transactions, slots 199,152,018 to 199,367,999, 0 phase-1 divergences, census 0 / 0
(`G/data/mw2/out/h1-report.json`). A timed sample of the same run on 2026-10-07 is in
`G/logs/turbo-default-conventional-rate.log`: blocks 500 to 3000 in 423 s, which is 5.9 blocks/s
or about 117 slots/s (500-block windows between 4.2 and 13.5 blocks/s; load average 23 to 38 on
10 CPUs, niced, one thread; stopped at block 3000 on purpose). This is the cost of the full
ledger check plus the fold on this machine under load. It is not a producer number.

Not provable offline: the behaviour of real peers during the fetch; the first adoptions of the
multi-peer follower after the handoff; the rates on producer hardware; a forged block after the
handoff; CDN availability. Section 7 covers them.

## 6. Workstreams

Each workstream has its own worktree and branch. Red and green name a saved log under `G/logs/`.
Gates for all: targeted tests, `make policy-check`, the full suite through `run-full-suite.sh`.

| Id | Scope | Files owned | Red-first tests | Depends on |
|---|---|---|---|---|
| W2 | Make the unsound path unreachable now. `BEAN_TURBO_RESIDUE=1` logs a WARNING and does nothing while the node has a multi-fork sink or a stake tracker. | `N/sync/TurboResidueBoot.java`, `N/FollowStage.java:126-144,234-246` | probes 1 and 2 turned into regression tests with hand-built blocks; a test that the flag is refused | none |
| W1 | Row 3: default depth 16. Keep `MultiPeerConfig.Builder`'s own default at 1 (`N/MultiPeerConfig.java:216`); it is the library default of the unit tests. | `N/NodeConfig.java:415-421`, Javadoc, USAGE | `NodeConfigTest`: omitted flag gives 16; `--follow-pipeline-depth 1` gives the synchronous loop. **`NodeConfigTest.java:66` pins 1: this is an edit of an existing test and needs the Fable review.** | none |
| W0 | Instrument first. Per-phase timers, default off (`-Dcardano.bean.sync.timers=true`), in the multi-peer catch-up path (header intake, header check, body fetch, body check, gate, store, apply) and in the stage. Reuse `N/bench/StageTimer.java` and `N/MultiPeerGateTiming.java`. Then measure: offline on the mainnet span, and a preview catch-up from a stale snapshot off-box. Report the split. | new `N/sync/SyncTimers.java`; timer calls only in `N/MultiPeerFollower.java`, `N/ChainDbReorgExecutor.java` | timers off install the no-op recorder; timers on record each phase once per block | none |
| W3 | Parity harness (section 5): digests, the bulk driver, the fault variants. | `N/bench/MonitoredRuleSoakMain.java`, new `N/bench/StateDigest.java`, `Makefile` target `catch-up-parity` | digest of two conventional runs is equal; digest differs when one transaction is removed | conventional side: none; bulk side: W4 |
| W4 | The re-founded stage (section 3.3 and 3.4), default off. | `N/sync/ResidueLedgerStore.java` (replace), `N/sync/TurboResidueBoot.java` → `SettledCatchUpBoot`, `N/FollowStage.java` call sites, a read-only seam in `N/MultiPeerFollowBoot.java` for the seeded validator | state parity with the production-shaped sink (probe 3 as a regression); a changed body is refused before the store; a bad header is refused; an apply failure rolls the store back; a span longer than the fold window keeps UTxO parity; a follower rollback of fewer than k blocks into the stored span gives the conventional state; crash and resume; checkpoint refused when the two nonces differ | W2 |
| W5 | Parallel work inside the stage, only what W0 shows is needed: parallel decode (`PreDecodedBlock`); optional parallel phase-2 for the settled span behind `-Dcardano.bean.phase2.parallel=N`, default 1 (audit row 6, ADR-0029). | `N/sync/` stage files, `N/ParallelSettledReplay.java` (visibility only) | parallel result equals serial result, block for block, including a failing script | W0, W4 |
| W6 | Empty database on a public network: stop with one instruction line. With D3: download in the node. | `N/BootConfigStage.java` or `N/StorageStage.java`, `N/SnapshotDownloader.java` | boot without snapshot and without stored chain on mainnet, preprod, preview stops; Leios and devnets start | none |
| W7 | Flip the default to on; the property; the deprecated alias; remove "experimental" from the Javadoc. | `N/sync/SettledCatchUpBoot.java`, `system-properties.md` | default on; `false` skips; alias behaviour | W3 pass on both spans, W4, owner decision D1 |
| W8 | Documentation. `USAGE.md`: a "Sync and bootstrap" section (snapshot, restart, the switch, depth, the two separate tools and what they do not build). New `lode/runbooks/sync-and-catch-up.md`. Registry rows; correct the stale read site of `cardano.bean.replay.parallel` (now `SnapshotBoot.java:101`). Mark `lode/plan/turbo-snapshot-residue.md` superseded; remove the batch-verifier statements there and in `sync-and-fold-paths.md`; correct `TurboResidueBoot.java:110`. | the named documents | `make policy-check` | W1 for depth, W7 for the switch |
| W9 | Conditional. Parallel body fetch for the follower's catch-up over the last k blocks. Design only after W0 shows the follower is fetch-bound. | to be set after W0 | to be set | W0 |
| W10 | Conditional on D4. Certified archive as a second body source (`PrefetchingChunkSource` over `CertifiedDigestsSource` over `MithrilCdnClient`). | `N/sync/` source adapter | archive unreachable falls back to peers; a chunk with a wrong digest is refused | W4, D4 |

Order: W2, W1, W0, W3 (conventional side), W4, W3 (bulk side) and the gate, W5, W7, W8. W6 at any
time. W9 and W10 after their conditions.

Out of scope, named as follow-ups: audit row 4 (ledger checkpoint resume; the largest restart
cost), row 5 (serial restart replay on the from-genesis path and the deep re-anchor), row 7
(mempool shed at the cap).

## 7. Rollout after the merge

1. Preview producer, then preprod producer (one master bundle, a deploy tag each), never near a
   leader slot. Each must show one restart with a gap above k plus one unit, or a boot from a
   fresh snapshot.
2. Mainnet with the next full deploy, directly after a leader slot, with a fresh Mithril snapshot
   so that the stage has a real span.

Lines to read (the existing ones keep their text; new ones are marked):

| Event | Log line or metric |
|---|---|
| Stage ran | `[turbo-residue] … bulk catch-up over the settled residue from snapshot slot …` (`TurboResidueBoot.java:139-144,223-228`) and `settled catch-up done: snapshot block … → handoff block … (… blocks, chainLinkViol=0 witnessViol=0)` (`TurboResidueCatchUp.java:141-147`). New: header and body refusal counts in the same line; metric `bean_sync_fast_catchup_blocks_total`. |
| Handoff correct | `wrote the multi-peer nonce checkpoint at the handoff tip slot …` (`TurboResidueNonceCheckpoint.java:192-199`), then `↻ #78 resume: seeding per-peer Praos validators from the nonce checkpoint at slot …` (`MultiPeerFollowBoot.java:225`) at the same slot, then the first `[multipeer] adopted run … → tip block …` one block above H. No `[tracker] SKIP`, no `SEED GAP`, census alarm silent. |
| Fell back | `catch-up aborted (…) — no action needed: the follower takes over` (WARNING, `TurboResidueBoot.java:250-258`); `REFUSING the multi-peer nonce checkpoint` (`TurboResidueNonceCheckpoint.java:159-166`). New: metric `bean_sync_fast_catchup_fallback_total{reason}`. |
| Forced backup | new: one WARNING at boot that names the property. |
| Depth | new: the boot banner prints the pipeline depth. |

Pass for a unit: handoff within k of the freshest peer tip, zero violations, the first forged block
after the boot adopted, and for mainnet the certified stake distribution check of the next epoch
(the Mithril signer) unchanged.

## 8. Risks and owner decisions

### 8.1 Risks, ranked

| # | Risk | Mitigation or test |
|---|---|---|
| 1 | An operator enables the present turbo residue path. | W2, first to merge |
| 2 | The new stage leaves a state that differs from the follower's in a field the gate does not compare. | The gate compares the checkpoint bytes the VERIFY mode already uses, plus UTxO and nonce digests; the stage has no own fold code (T1) |
| 3 | The stage validates a block differently from the follower (order of header check and stake distribution at an epoch boundary). | Same validator and same distribution source; the mainnet span crosses a boundary; preview span crosses two |
| 4 | The stage is slower than expected because the synchronous ledger check dominates (measured about 6 blocks/s, one thread, loaded machine). | W0 measures on a quiet machine; W5 parallel phase-2 for the settled span only; decision D2 |
| 5 | The floor of the last k blocks keeps a fresh mainnet boot above 30 min. | W0, then W9 |
| 6 | A long span grows the volatile UTxO layers. | The periodic `persistUpTo` runs during the stage; W4 test with a span longer than the fold window |
| 7 | The depth default changes a test fixture's behaviour. | Only `NodeConfig` changes; the builder default stays |
| 8 | A peer feeds a wrong chain to the bulk stage. | Headers are validated before the store; the boundary still needs a majority of peer tips |
| 9 | The decoder work (T2) lands a new refusal. | The stage uses only the follower's decoders, so it refuses what the follower refuses |
| 10 | Local test data is cleaned again. | The gate documents the fetch of each data set; check sizes first |

### 8.2 Owner decisions

| Id | Decision | Options | Recommendation |
|---|---|---|---|
| D1 | The present turbo residue path. | (a) enable as it is; (b) re-found it as in section 3 and then make it the default | (b). (a) gives a wrong stake state and UTxO view (probes 1, 2). |
| D2 | Ledger check inside the stage under the `monitor` posture (the posture of every live unit). | (a) synchronous judge, logged, never dropped; (b) the follower's asynchronous queue with its drop rule, which is equal to the follower and not more | (a). It never checks less than the follower. Cost: the stage then runs at the rate of the full check, measured at about 6 blocks/s on the loaded development machine with one thread (section 5.4); (b) runs at the fold rate. W0 measures it on a quiet machine and W5 (parallel phase-2 for the settled span) raises it. |
| D3 | Empty database on a public network. | (a) stop with the instruction; (b) download the certified snapshot in the node | (a) now, (b) as a later step for non-producers. A producer boot should not start a multi-GB download by itself. |
| D4 | Mithril archives as a block source. | (a) peers only; (b) optional second source, off by default; (c) archive first by default | (b). Section 4. |
| D5 | The floor of the last k blocks. | (a) accept it until W0 has measured; (b) let the bulk stage enter the volatile window | (a). (b) needs chain selection inside the stage. |
| D6 | `BEAN_TURBO_RESIDUE`. | (a) deprecated alias for one release; (b) remove now | (a). No ops script uses it, so (b) is also safe. |
| D7 | Edit of `NodeConfigTest.java:66` for W1. | approve through the Fable review, or keep the default at 1 | approve. |

## 9. Not verified

- No live system was read. The live values come from the deployment repositories at their
  current local commits (`nixops` `476807c`, `bean-ops` `3d1e5d5`); a running unit can differ.
- The follower's catch-up rate and its phase split were not measured. All rates in section 1 are
  documented values unless marked measured.
- The restart re-fold time (about 24 min) comes from project notes.
- Situation (a) on the public networks was read in the code and not run.
- V8 and V9 are derived from the code and the probes; they have no own probe.
- The probes use synthetic Conway blocks and a fold window of 16. The production window is k.
- The hard-fork epoch of the Leios chain in `G/data/ws88` was not read.
- The index module's read path was not read.
- The rate of the new stage does not exist yet.

## Independent review

Adversarial review, read-only, 2026-10-07. Integration branch at `32affb8b7` (primary checkout,
not touched). I opened every cited line in sections 1 to 3 and 5, the probe test and its logs on
`plan/turbo-default` (`222415c56`), the deployment repositories (`nixops` `476807c`,
`bean-ops` `3d1e5d5`), decision records 0013, 0014, 0018, 0029, and the untracked `DEFECTS.md`
in the repository root. No live system was read. No gradle run was needed: every claim I checked
is a code or log fact.

**Verdict: APPROVE_WITH_CHANGES.** The main result holds: the present turbo residue path is
structurally wrong for the node (probes 1 and 2 are real and red on the current head), W2 must
land first, and the re-foundation on the composed core sink is the right shape (probe 3 is real
and green). The changes below are binding. Two of them (R1, R2) are correctness gaps in the
handoff that the plan states as met; one (R3) turns an owner decision into a requirement; one
(R4) is a gap in the parity gate that would have missed the very defects the probes found.

### What I verified as correct

- Section 1.2, every row: the cited lines say what the plan says. `NodeConfig.java:420`
  default 1, bounds 1 to 1024 at `:603`, `MultiPeerConfig.java:216` builder default 1,
  `NodeConfigTest.java:62-67` pins 1, `CatchupCadence.java:62` fast path default true,
  `ChainDbReorgExecutor.java:168` 512, `NodeFollower.java:1666` pipelining 100,
  `SnapshotBoot.java:101` the parallel replay default, `FinishStage.java:147`,
  `FullNodeMain.java:889-918` the from-genesis refusal, `MultiPeerFollower.java:4384-4392`,
  `NodeFollower.java:1685-1689`. The documented rates exist where cited
  (`turbo-snapshot-residue.md:11-13`, `fast-restart-rca.md:178,200`, `bean-node.sh:118-119`).
- Section 1.1: the four launchers pass `--follow-pipeline-depth 16`; no launcher sets
  `BEAN_TURBO_RESIDUE` or `BEAN_FOLLOW_PIPELINE_DEPTH`; mainnet runs
  `BEAN_ENFORCE_VALIDATION=0` (`:313`), `peer.leadership.off` (`:216`),
  `ledger.checkpoint=true` (`:198`). Preview and preprod also run `peer.leadership.off`
  (`bean-node.sh:98,127`). **Omitted from the table and load-bearing for R1:** every producer runs
  `--forge-veto monitor` (`bean-pool.nix:103`, `bean-node.sh:100,112,142`).
- Section 2.1, V1 to V7, V10: each cited line holds. `ResidueLedgerStore.java:154-161` (witness
  only), `:200` (direct LSM apply), `:172-181` (link check), `TurboResidueNonceCheckpoint.java:72-73,147`
  (no-op crypto), `TurboResidueBoot.java:130` (single-peer `HeaderMonitor.check`), `:219`
  (multi-peer no-op fold), `FromGenesisSync.java:1416-1420` (endpoint hashes only),
  `TurboResidueHandoffParitySoakTest.java:208-226` (tip, UTxO point, η only). The probe logs
  `turbo-default-probe1-red.log`, `probe2-red.log`, `probe3-green-and-1-2-red.log` show 2 failed
  of 3 at the asserted lines (`:190`, `:263`) and probe 3 passing.
- The handoff seams: a checkpoint at the ChainDb tip is honoured because `chainDb.get(hash)`
  resolves (`FullNodeMain.resumableCheckpoint`); the per-peer validators `fastForwardThrough` the
  stored headers with no crypto (`MultiPeerFollower.java:4235,4261`), so a header check before
  the store is load-bearing, as the plan has it; the multi-fork sink's rollback is layer
  truncation (`MultiForkUtxoSink.java:240-246`) over layers the periodic `persistUpTo` keeps above
  the immutable tip (`BootServices.java:241-246`), so a rollback of fewer than k blocks into the
  stored span is served the same way as into a boot-replayed span; the ChainDb settles
  asynchronously on `addBlock` (`ChainDb.java:43-50`), so the bulk store feeds the Mithril and
  index readers as the follower does.
- Section 5.4: `turbo-default-conventional-rate.log` shows block 500 at 15:14:52 and block 3000 at
  15:21:55, 423 s, 5.9 blocks/s over 49,427 slots (117 slots/s). The mainnet span data is on this
  machine (4.1 GB, 17 chunks 9219 to 9235, `mainnet-csd-658.json`); the preview span is not
  (18 MB).
- Section 4: ADR-0013 is superseded by ADR-0018, whose decision 1 keeps the verified snapshot as
  the default and names genesis as the trustless mode; the plan cites both correctly. A snapshot
  boot trusts the Mithril stake multisignature over the immutable files and the IOG ancillary key;
  an archive block relies on the first only, so the "no new trust root" statement is right. Under
  the section 3 target an archive block passes the same header, body and ledger checks. Sound,
  subject to R2 (the boundary hash) and L5 below.
- Workstream independence: W2, W1, W0, W3 (conventional side) and W6 share no files and can start
  together. W4 after W2 (same files). W3 bulk side and W5 after W4. W1's test edit is real and
  needs the Fable review. The red-first tests named for W2 and W4 are real tests, not traces.

### Required changes (binding)

**R1 (High) — the producer can forge during the stage on the live posture; the handoff row
"Forge readiness: no forge during the stage" is wrong.** `ProducerWiring.java:1879-1915` computes
`following = observedAt != Long.MIN_VALUE` from the follower's peer-tip observation. The stage
runs before `followMultiPeer` (`FollowStage.java:134,163`), so no peer tip has been observed,
`following` is false, `behindNetworkByHeight` is false, and `ForgeSyncGate.caughtUp`
(`ForgeSyncGate.java:302-316` and the 7-argument `caughtUp`) returns true: `LegacySkip.NONE`. The
unconditional 45-slot backstop `tipTooStaleToForge` is reached only from the ENFORCE late-spin
path (`ForgeSyncGate.java:647`); every producer runs `--forge-veto monitor`. The σ-readiness gate
passes (the census is clean). So a wall-clock leader slot that falls inside the stage forges on
the stage's current tip with the seed η: a born orphan, linked into the ChainDb from the forge
thread while the stage stores (`ForgeLoop` links outside the adoption lock,
`AdoptionSinkCoordinator` class comment), which breaks the stage's chain link on the next bulk
block and aborts it. Today's boot replay (`FinishStage.java:147`) has the same exposure for its
duration; the stage can extend the window to hours. On node-1 one slot per 5 days makes this
unlikely and still the only forge-side hazard this plan adds. Fix, in W4: before the first
store, the stage publishes its quorum tip and its observation time through the same seam the
follower uses for `networkTipSlot` / `networkTipObservedAtMillis`, so `following` is true and
`caughtUp` returns `BEHIND_NETWORK` (the existing "catching up before forging" WARNING fires);
alternatively a boot-level catching-up latch that `mayForge` consults. Red test: a producer with
a wall-clock leader slot during a stage does not forge; the same producer forges after the
handoff. Correct the table row in section 3.4 and record the FinishStage exposure in section 9.

**R2 (High) — the settled boundary is confirmed by height, not by hash.**
`SettledResidueSpan.quorumTip` (`:96-108`) sorts the peers' tips by block number and takes the
median; the header stream comes from one peer (`FromGenesisSync` header connection, migrating);
the checkpoint is written at whatever block that peer served at height T−k. No peer is asked
whether it holds that (slot, hash). The follower then seeds every validator at H and treats H as
the seed: a peer whose best common ancestor lies below H is refused (`MultiPeerFollower.java:4097-4100`),
and a trusted root recovers only through the deep re-anchor (`TrustedPeerReanchorPolicy`,
`DeepReanchorRederive`, which the project notes record as looking like a wedge for 23 minutes).
Praos bounds an honest fork by k, so with three honest relays this does not happen; a default-on
stage on a producer must not rest on that. Fix, in W4: before the handoff and before the
checkpoint write, `findIntersect` on each probed peer at the boundary block's (slot, hash) and
require `IntersectFound` from the same strict majority that chose the height; otherwise abort at
WARNING, write nothing, and let the follower take over. One round trip per peer. Red test: a
header peer on a fork the other two peers do not hold; the stage stores nothing past the fork
point's settled prefix, writes no checkpoint, and the follower starts from the last agreed block.

**R3 (High) — D2 is not an owner decision; (a) is required.** The follower's monitor queue holds
k/4 blocks and drops a catch-up chunk above that budget by design
(`MultiPeerBranchLedgerGate.java:160` and class comment; `DEFECTS.md` C5 records the consequence
on the default path). The drop rule was calibrated for the follower's rate. At the stage's rate
option (b) would drop most of the span: equal to the follower in rule, strictly less in effect,
which the task's own standard calls a blocker for a default. Bind (a): the same judge,
synchronous, never dropped. Add to the pass condition in 5.3: judged blocks equal stored blocks
in both drivers. Keep the rate consequence as risk 4 and let W0 and W5 answer it.

**R4 (High) — the parity gate compares at H; the proven defects appeared only after the
follower's next block.** V6 and V7 were invisible at H and visible after one follower adoption
(probes 1 and 2, "after the follower's next block"). Section 5.1 compares at H, at boundaries
and at the freeze slot, and stops. Fix, in W3: after H both drivers continue through the volatile
tail with the production follow apply (the probes' method), and the digests are compared again
after the first adoption and at the end of the tail; add a rollback variant (roll back r < k into
the stored span, re-apply, compare), which also covers the rollback case of question (3) that no
other test reaches. Second part of the same change: `MonitoredRuleSoakMain` builds a ChainDb, an
LSM UTxO, the trackers and RATIFY (`:215-259`) and drives `NodeFollower.adoptDecodedBlock`; it
has no `MultiForkUtxoSink`, no `PeerHeaderValidator` or nonce checkpoint, no settled bracket or
ledger checkpoint writer, no pulser sidecar. Digest items 2 (sink point), 3 (nonces, checkpoint
bytes) and 4 (ledger checkpoint bytes, sidecar) cannot be produced from the present harness. W3
must build both drivers from the production composition (`NodeBootstrap.composeFollowSink`,
`ledgerContext.settledBracket()`, the `MultiPeerFollowBoot` validator factory, the
`MultiForkUtxoSink` over the LSM) and not from a hand-built sink list, or risk 2 returns through
composition drift. W3's scope and its dependency on W4 are larger than the table says.

**R5 (Medium) — stall and shutdown inside the stage.** `probeTipsByPeer` and
`discoverSnapshotHeight` bound the connect and handshake only (`TurboResidueCatchUp.java:298,327`);
`findIntersect` and `requestNext` have no per-call deadline (`FromGenesisSync.run`'s own comment:
"findIntersect has no per-probe timeout, so a peer that connects then stalls blocks the whole
probe"). The stage runs on the main thread before the follower, does not read `running`, and
`FromGenesisSync.run`'s `stop` flag is internal. A half-open relay can hold the boot; a SIGTERM
during a long pass waits for the pass or ends in a SIGKILL mid-store (the crash path heals it,
but every deploy restart during a stage pays that). Not verified: whether the mux SDU read
timeout (`Mux.java:148`, 30 s) unblocks an idle receive. Fix, in W4: wrap every probe in the
existing `withDeadline` (A-HIGH-06); pass `running` into the stage and check it per batch and per
pass; bound the whole stage by a wall-clock budget property with a WARNING on expiry. Red tests:
a peer that accepts the handshake and never answers makes the stage abort within the deadline;
`running=false` mid-pass returns within one batch.

**R6 (Medium) — abort visibility and the fallback metric.** `runPass` logs an early end at INFO
(`TurboResidueCatchUp.java:248-255`), which the plan notes; make the WARNING and the
`bean_sync_fast_catchup_fallback_total{reason}` metric part of W4's acceptance, not W7's. Only
`RuntimeException` is caught (`TurboResidueBoot.java:146,235`); an `Error` ends the boot. That is
loud and acceptable; say so in section 3.4 so "the follower takes over" is not read as covering
it.

**R7 (Medium) — the stage's checks must be the follower's instances, not look-alikes.** Name
the construction sites in W4: the body verifier with the strict-wire posture
`StrictWireValidation.enforcementConfigured()` exactly as `checkOnFetchTask` passes it; the gate
from the same 5-argument `MultiPeerBranchLedgerGate.configure` with the network's k (the instance
behind `localServices.ledgerGateRef()`), so the phase-2 posture and the unavailable-state rule are
the same object; the epoch schedule and stability window from the seam `followMultiPeer` uses
(`followEpochSchedule`, `praos.randomnessStabilisationWindow()`), not re-derived
(`TurboResidueBoot.java:276-278` happens to agree today).

**R8 (Medium) — cross-reference `DEFECTS.md`.** It is untracked in the repository root and not
cited. C5 (`ChainDbReorgExecutor.java:643`) is the posture the stage inherits under monitor; C7
and C20 (`ChainStore.java:152,136`) are the separate tools' store the plan keeps for them, so W8's
"what they do not build" must say they do not validate bodies; D1 (`ResidueLedgerStore.java:172`,
nonce folded before the store refuses) is closed by W2 then W4 and should be named in both; C6
(`HeaderMonitor.java:743-821`, enforce admits an issuer with no stake) applies to the stage's
single-peer path, which keeps `HeaderMonitor.check`.

**R9 (Medium) — W0's off-box preview measurement needs authority.** It opens N2N connections to
public preview relays; the agent rules allow Koios and the Mithril CDN only. Either an owner
grant (D8 below) or the in-process peer the `Regression_200` tests use.

**L1 (Low)** `--forge-max-slots-behind 45` in section 3.4 is the code default (`NodeConfig.java:405-407`),
not a flag the mainnet unit passes; it is also not the gate in force (R1).
**L2 (Low)** D7 should quote the existing test's rationale (`NodeConfigTest.java:63-64`: "a deploy
is an explicit operator opt-in, so the default must never pipeline on its own") so the Fable
review sees the prior decision it reverses; the boot-banner depth line in section 7 belongs to W1.
**L3 (Low)** The metrics in section 7 are not in any workstream's files (`ServeStage` /metrics);
assign them to W4.
**L4 (Low)** The registry row for `cardano.bean.replay.parallel` is confirmed stale
(`system-properties.md:166` says `FullNodeMain.java:3142`); W8 has it.
**L5 (Low)** Section 4 does not say whether the archive supplies headers as well as bodies. With
D4(b) it should supply both (the certified chain) for the span up to the certified tip, and the
boundary block of that span passes the R2 hash check against the peers.
**L6 (Low)** Section 1.2 (c) "after a SIGKILL the last k blocks have no sidecar" and the index
read path were not verified by me either.

### Answers to the eight questions

1. Current state: right for every row and both topologies after the two additions above
   (`--forge-veto monitor` on every producer; the 45-slot value is a default). Nothing that already
   runs by default is mis-stated.
2. Validation equivalence: with R3 and R7 the stage checks what the follower checks in the same
   posture; I found no check the follower makes that the target skips. Decode gates: same decoders
   (T2 refusals apply). Headers: same validator, validated before the store, which is the point
   the follower trusts stored headers from. Phase 1 and 2: the same gate, synchronous. Folds,
   census, forge readiness: the same core sink. Mithril and index: pull from the ChainDb. The
   present path (V1 to V9) validates less and must stay unreachable (W2).
3. Handoff: a stale or wrong η is prevented by the validating validator and the refused checkpoint
   write; a wrong stake snapshot by the tracker folding the span; a UTxO hole by the multi-fork
   sink holding the span. Crash in the middle heals through the existing replay from S (the live
   tracker forces the fresh fold; the ChainDb is contiguous; the validators fast-forward from S).
   Rollback near T−k is served by layer truncation above the immutable tip and by the deep
   re-anchor below it; W4's test is required, not optional. Epoch boundary and freeze window: the
   same schedule and window as the follower. The two real gaps are R1 (a forge during the stage)
   and R2 (a boundary on the wrong chain).
4. Fallback: every abort is loud after R6; the follower starts from the last stored block whose
   sinks are at the same point (W4's per-block store-then-apply with the rollback-to-parent). No
   loop: one stage per boot, at most eight passes, the follower never hands back. A stall is
   possible before R5.
5. Parity gate: it compares the states that matter at H on real data that exists for mainnet
   (not yet for preview); it would not have caught V6 and V7 and does not cover the rollback or
   the forge-during-stage cases until R4. It cannot cover the first live adoptions, real peers
   or producer hardware; section 7 says so.
6. Mithril archive: trust argument sound against 0013 and 0018; every block stays fully
   validated under the target; L5 and R2 apply to it.
7. Workstreams: parallel enough; tests real and red-first; missing items are R1 (a forge latch),
   R2 (the hash quorum), the R4 harness build-out, the metrics owner (L3), the `DEFECTS.md`
   cross-references (R8). No nixops change is needed for the default flip; the unit's
   `--forge-veto monitor` must be recorded as the posture the rollout runs under.
8. Owner decisions: D3 to D6 are the right ones and stated neutrally. D1's option (a) is not an
   option (the probes refute it); restate D1 as "(a) keep the follower as the default and delete
   the turbo residue path, or (b) re-found it as in section 3". D2 is R3. D7 needs L2. Add:
   **D8** authority for W0's off-box measurement (R9), and **D9** the minimum number of distinct
   responding peers for the default-on stage (preview and preprod pass one configured root, so
   today their quorum is one peer and the R2 check is trivially the same peer; recommend two, with
   the stage staying off below that).

### What this review did not verify

The mux idle-receive behaviour (R5); the index read path; the single-peer path beyond the cited
lines (no live unit uses it); the ledger checkpoint TRUST resume interplay with a stage crash
(mainnet runs VERIFY); the probe tests' fixtures beyond their assertions and the saved logs.
