# Mithril full signer support — implementation plan (2026-10-04)

**Status:** approved design, ready for implementation by parallel agents.
**Inputs:** `lode/research/mithril/2026-10-04-full-signer-plan-draft.md` (research + draft, "DRAFT"),
`lode/research/mithril/2026-10-04-full-signer-plan-review.md` (independent review, "REVIEW", verdict *sound with
changes*). Section references like "DRAFT §3.2" or "REVIEW H2" point into those files.
**Upstream pin:** Mithril `2630.1-hotfix`, commit `3f6cb73f491eb3195d02318643e40836fb093acc` (aggregator 0.9.22,
signer 1.1.9, openapi 0.1.68) — what `release-mainnet` and `release-preprod` run. pallas `v1.3.0`.

## 1. Goal and scope

Bean signs **every signed entity type the mainnet aggregator opens**:

| Entity | Today (node-1) | Target |
|---|---|---|
| MithrilStakeDistribution (MSD) | signing, accepted (e658, e659) | unchanged; seed-part fixes only |
| CardanoStakeDistribution (CSD) | not implemented | sign, once per epoch |
| CardanoTransactions (CTx) | not implemented | sign, every 30 blocks (`step 30`, `security_parameter 100`) |
| CardanoDatabase (CDB) | implemented, skipped (snapshot store lacks genesis) | sign, every sealed immutable file |

Out of scope: `CardanoImmutableFilesFull` (no longer signed on mainnet — closes OQ-2),
`CardanoBlocksTransactions` (preprod/preview only; the range store is versioned so a second leaf kind can be
added later), DMQ signature diffusion.

## 2. Owner decisions (2026-10-04)

1. **History for a snapshot-booted node:** one verified streaming pass over Mithril's own immutable archives
   (DRAFT §4 "Option A"), with REVIEW M1's additions: verify the `.chunk` hash chain from the **configured genesis
   hash** to bean's own snapshot anchor, and **reconstruct `.primary`/`.secondary` from the chunk bytes and compare**
   (closes OQ-1a with the Byron trios). Never sign the aggregator's digest list unverified (Option D off).
2. **Where:** the backfill runs **off-box**. node-1 keeps **digests only** (range-root table ≈37 MB + digest cache
   ≈0.9 MB); the two small stores are copied to node-1 and **verified there** against certified roots.
3. **Seed parts:** the certificate / aggregator-recorded values stay primary until the CSD shadow proves bean's
   mark for ≥ 2 epochs **and** the E+1/E+2 parameter bug (REVIEW M2) is fixed; then local computation is primary
   with the aggregator value as a cross-check — abstain and alert on mismatch.
4. **Rollout gates (REVIEW §6.7):** preprod — CSD ≥ 2 epochs byte-exact shadow, CTx ≥ 48 h (~300 certs) ≥ 99 %
   match with beacon-visible→POST p95 ≤ 30 s, CDB ≥ 4 beacons; then mainnet — one full epoch of byte-exact shadow
   per entity before enabling it. Zero MSD and forge-path regressions throughout.
5. **Wrong-message policy (REVIEW M8):** ≤ 3 attempts with backoff per (type, beacon); auto-disable an entity on a
   shadow MISMATCH or two consecutive 500s on it; re-enable manually or after N clean shadow matches. MSD and
   forging are never affected.

## 3. Requirements absorbed from the review

- **H1** CSD correctness rests on bean's `mark` == cardano-node's. **Hard gate before any CSD code:** an offline test
  that bean's mark for epoch 659 equals `mainnet-csd-658.json` (2,673 pools) and the root equals the certificate's.
- **H2** The CDB digest cache is a correctness requirement (open→seal ≈ 60 s; 232.8 GB cannot be hashed per
  attempt). The per-beacon ledger must also record lottery-lost and terminal outcomes so nothing is recomputed per
  tick.
- **H3** CTx is latency-bound (open→seal 48–114 s): event-driven arming on the volatile tip (≤ 5 s cadence),
  cached seed parts, and a beacon-visible→POST timer.
- **M2** Lottery params and local next-protocol-params must come from `/protocol-configuration/{E-1}` (aggregation
  epoch, E+1 semantics), not `/epoch-settings.signer_registration_protocol` (E+2).
- **M3** Backfill↔own-store handover happens at a **15-block range boundary**, not a chunk boundary.
- **M4** The CTx tail must be read from one fork-consistent view of the selected chain.
- **M5** Keep the full range table; `rebuildPeaksAt(prefixEnd)` lets the shadow verify any past certificate.
- **M6** CDB/backfill on a node with history truncation (ADR-0020) requires `holdsGenesis()` or the digest cache.
- **M7** The aggregator buffers `insert or replace` per (type, party): never run two beacons ahead.
- **M9** Allowed types and CTx config are read per epoch from `/protocol-configuration/{E-1}`.
- REVIEW §3: per-beacon ledger keyed on the **full beacon** (CDB re-signs `(658,9224)` then `(659,9224)`); one
  open message at a time in enum order; KES/Mithril key use unchanged (state it in docs).

## 4. Architecture

New code lives in `node-app/src/main/java/com/zw3rk/bean/node/mithril/` unless stated. Each type below is owned
by exactly one workstream after the interface freeze (§5, S0), so parallel agents never edit the same file.

```
                      ┌──────────────────────── MithrilSignerLoop (tick / event arm) ───────────────┐
                      │  for type in enum order: allowed? → beacon? → ledger.handled? → build → sign │
                      └───────┬───────────────┬──────────────────┬──────────────────┬───────────────┘
                              │               │                  │                  │
                MsdMessageBuilder   CsdMessageBuilder   CtxMessageBuilder   CdbMessageBuilder   (EntityMessageBuilder)
                              │               │                  │                  │
                         SeedPartsProvider  CsdStakeSource   TxRangeRootStore    ImmutableDigestCache
                              │               │              + VolatileTxTail     + IncrementalTrioDigester
                    SignerAggregatorClient    │                  │                  │
                  (+protocolConfiguration,    │                  └──── HistoryBackfill (off-box tool) ────┘
                    certificates, cert)       │                          ↑ BlockSource (archives | own store)
                              │               │
                       ShadowComparator ──── BeaconLedger (per full beacon: outcome, attempts)
```

Frozen interfaces (S0):

- **I1** `EntityMessageBuilder` — `SignedEntityKind kind()`, `Optional<Beacon> beaconFor(TimePoint)`,
  `ProtocolMessage entityParts(Beacon)` (seed parts merged by the loop via `SeedPartsProvider`). New
  `TickOutcome` values per entity (`*_UNAVAILABLE`, `*_DISABLED`, `SHADOW_ONLY`). `BeaconLedger`:
  `handled(kind, beaconKey)`, `record(kind, beaconKey, outcome, attempt)`, persisted under `<db>/mithril/ledger`.
- **I2** `TxRangeRootStore` v1 — file format `ctx-ranges.bin` + `ctx-ranges.ckpt` (DRAFT §7.3; header carries a
  leaf-kind version), API `append(start, root)`, `peaks()`, `settledEnd()`, `rootWithTail(List<RangeRoot>)`,
  `rebuildPeaksAt(prefixEnd)`.
- **I3** `ImmutableDigestCache` v1 — `cdb-digests.bin` (per chunk 3 × SHA-256 at `chunkNo × 96`), API
  `digest(fileNo, kind)`, `append(chunkNo, trio)`, `contiguousFrom0()`, `merkleRoot(upTo)`.
- **I4** `SignerAggregatorClient` additions — `protocolConfiguration(epoch)`, `certificates()`,
  `certificate(hash)`; DTOs for the four entity beacons (wire shapes DRAFT §2.6).
- **I5** `BlockSource` record `(blockNo, slot, hash, prevHash, List<byte[]> txHashes, byte[] rawBlock)` and a
  `BlockSourceStream` interface, produced by both the archive streamer and bean's own stores.
- **I6** `MithrilEntityFlags` — per-entity mode `OFF | SHADOW | SIGN` from system properties
  (`cardano.bean.mithril.<entity>.mode`), default `OFF` for CSD/CTx/CDB, `SIGN` for MSD (today's behaviour).

## 5. Work plan — stages and parallel workstreams

All implementation workstreams run on **Sonnet 5** under `CLAUDE-AGENT-RULES.md` (worktree per WS, red first,
saved logs, one commit per fix, never edit an existing test without owner approval, full suite before FF-READY).
Byte-exactness is gated by real-data vectors, never by agent claims.

### S0 — interface freeze (1 agent, sequential, small)
Create I1–I6 as interfaces, records, file-format constants and no-op/`UNAVAILABLE` implementations wired
nowhere new; MSD keeps working unchanged. Tests: format round-trips, wire-shape goldens for all four beacons
(DRAFT §2.6), `TickOutcome` ordering. **Exit:** merged; every later WS starts from it.

### S1 — parallel workstreams (6 agents, concurrently, after S0)

| WS | Scope | Owns (files) | Key tests / gates |
|---|---|---|---|
| **MW1 Shadow + ledger + metrics** (M0) | `BeaconLedger` impl; `ShadowComparator` (fetch sealed certs, recompute parts, MATCH/MISMATCH, first differing part); per-entity counters 201/202/410/400/404/5xx; timers: tail build, map root, digest, mark read, **beacon-visible→POST**; auto-disable + ≤ 3-attempt backoff policy (REVIEW M8) | `BeaconLedger*`, `ShadowComparator*`, `MithrilMetrics*`, `EntityPolicy*` | Shadow MSD MATCH on the 22 saved mainnet certificates (offline); policy state machine unit tests; ledger survives restart |
| **MW2 CSD** (M1) | **First** the H1 gate test (bean mark e659 vs `mainnet-csd-658.json`); only if green: `CsdStakeSource.markSnapshot(epoch)` (read under the fold's monitor), `CsdMessageBuilder` (leaf encoding, beacon = previous epoch) | `CsdStakeSource*`, `CsdMessageBuilder*` | H1 gate; root == `64cf7a69…` for 658; STOP and report if H1 is red |
| **MW3 CTx** (M2) | `TxRangeRootStore` impl (append-only, checkpoint, CRC, `rebuildPeaksAt`); `VolatileTxTail` (fork-consistent snapshot of the selected chain, M4); beacon from the volatile tip with `security_parameter`/`step` from `protocolConfiguration(E-1)`; `CtxMessageBuilder`; **event-driven arm** (tip listener, ≤ 5 s) with cached seed parts (H3) | `TxRangeRootStore*`, `VolatileTxTail*`, `CtxMessageBuilder*`, `CtxArm*` | Real ranges `[14022495,14022510)` and Byron `[1500000,1500015)` reproduce the published sub-roots; `is_valid=false` txs included (real-tx regression, REVIEW L3); crash-truncate tests |
| **MW4 History backfill** (M3) | Off-box CLI tool `MithrilHistoryBackfillMain`: download Mithril immutable archives, verify each against the certified digest list, hash-chain `.chunk` from the configured genesis hash to the anchor, **reconstruct `.primary/.secondary` and compare** (OQ-1a), extract per-block tx hashes, fill `ctx-ranges.bin` + `cdb-digests.bin`, resumable `backfill.cursor`, handover at a 15-block range boundary (M3); disk pre-flight; bounded memory (one archive at a time) | `history/*` (new package), `MithrilHistoryBackfillMain` | Byron trio fixture (files 00000–00207) reconstruct byte-exact; offline run over a sampled range reproduces published digests; **measure** parse throughput (REVIEW §5) before any full run |
| **MW5 CDB cache + incremental** (M4) | `ImmutableDigestCache` impl; `IncrementalTrioDigester` (reconstruct each newly sealed chunk's trio from bean's own blocks, append 3 digests); `CdbMessageBuilder` reads the cache, never re-hashes history; `holdsGenesis()` / cache-contiguity gate (M6); beacon = last sealed file below bean's settled tip | `ImmutableDigestCache*`, `IncrementalTrioDigester*`, `CdbMessageBuilder*` | CDB root == published for beacon (659, 9233) from the saved digest list; incremental append == published digest for the next files; per-attempt cost measured (timer) |
| **MW6 Real-data vectors + seed-part fix** (W6 + W7) | Turn the saved responses into committed test vectors (CSD 658, CDB 9233, two CTx ranges incl. Byron, 22 signed messages); fix lottery params + local next-protocol-params to `protocolConfiguration(E-1)` (M2) | `src/test/resources/mithril/vectors/*`, `SeedPartsProvider` impl | Vectors load and match recomputation; M2 regression (E+1 vs E+2) red→green |

Rules for parallel safety: each WS edits **only** the files it owns plus new tests; nobody edits
`MithrilSignerLoop`, `LiveSignerContext`, `MithrilSignerService` or `BootServices` in S1 — those change only in S2.
Shared test vectors come from MW6; until merged, WSs read the saved responses directly from the scratchpad copy.

### S2 — integration (1 agent, sequential, after S1 merges)
Wire builders into `MithrilSignerLoop` behind `MithrilEntityFlags` (enum order, one open message at a time, never
two beacons ahead — M7); pass the volatile tip and `ChainDb` into `MithrilSignerService` (`BootServices`); allowed
types per epoch from `protocolConfiguration(E-1)` (M9); CTx event arm; shadow comparator on for every entity in
`SHADOW`; isolation: every entity on the existing per-tick isolation, backfill never in-node. Tests: end-to-end with
a fake aggregator (201/202/410/400/500 paths, auto-disable, restart with ledger), MSD regression, forge-path timer
unchanged. **Exit:** full suite green; `make policy-check` green.

### S3 — verification on real data (owner-authorized runs)
1. **Offline (no live systems):** shadow every entity against saved/public certificates — CSD 658+, CTx a range of
   recent certificates, CDB recent beacons.
2. **Backfill (off-box host):** full mainnet run → stores verified: CDB merkle root == certified
   `cardano_database_merkle_root`; full CTx root == a live certificate at the same block number.
3. **Preprod shadow → preprod sign** (a bean preprod node with the new build — a deploy, owner-gated), gates §2.4.
4. **Mainnet shadow → mainnet sign on node-1**, per entity, gates §2.4 (deploy + store copy, owner-gated; away
   from node-1's leader slots).

## 6. Resource bounds (mainnet)

Range table ≈ 37.1 MB, +57 KB/epoch; digest cache ≈ 0.9 MB, +96 B per sealed file; CTx tail per signature ≈ 12.6 k
hashes (sub-second); backfill download ≈ 56 GB, 232.8 GB decompressed, 14.0 M blocks, 124.3 M tx hashes — run
off-box; Java CBOR parse throughput is the unknown and is **measured first** (MW4). CTx adds ~700 signatures/epoch;
no new key exposure (registration is once per epoch, unchanged).

## 7. Risks and re-pin trigger

- H1 (mark parity) — gated in MW2 before code; if red, CSD waits for a σ RCA.
- Beacon parity of bean's settled frontier with cardano-node's immutable tip (CDB) — the shadow detects drift.
- API drift: `testing-preview` already runs 0.1.71 (additive). **Re-pin trigger:** `aggregator_node_version` on
  release-mainnet changes → re-diff before signing continues.
- Signature diffusion moving to DMQ (future).

## 8. Round-2 architect decisions (2026-10-04, after S0 + MW6 merged; MW1–MW5 reviewed)

Binding for all round-2 work. Found by MW3, MW4 and the Fable reviews.

1. **TxRangeRootStore format v2 (S0b).** Upstream at `3f6cb73f`: an MKTree with ONE leaf has the raw leaf as its root
   (64 bytes, unhashed); a real case is mainnet range [3300,3315). v1's fixed 32-byte root slot cannot hold it.
   v2 records carry a root length (32 or 64). The header version moves to 2; a v1 file is refused loudly (none deployed).
   The MMR master leaf hashes the root bytes exactly as upstream (verify against the single-tx range).
2. **Empty ranges.** Add an explicit primitive to advance `settledEnd()` across windows with no transactions without an
   append (mainnet blocks 0–3299 are 220 consecutive empty windows). Empty windows are not leaves (as upstream).
3. **One implementation per store.** `TxRangeRootStore`: MW3's implementation is canonical. `ImmutableDigestCache`: MW5's
   is canonical, adopting a whole-region CRC32 sidecar checked on open (fail closed). MW4 consumes both through the
   interfaces and deletes its own copies.
4. **Corruption policy: fail closed.** A missing/CRC-invalid checkpoint or a record count that disagrees with the data
   file is refused loudly (self-heal masks data loss). Recovery is an explicit, logged `rebuild` operation.
5. **Public incremental MMR seam (S0b).** `MithrilMmr` gains a public `Peak` and `appendLeaves`/`bag` helpers with a
   real-data test reproducing the published cdb-9233 root; `TxRangeRootStore` and the digest cache use it (no duplicate
   merge/bag loops).
6. **Aggregator client (S0b).** `GET /certificates` returns only the 20 newest and its items lack `multi_signature`:
   parse the listing shape correctly, and locate MSD/CSD/CTx/CDB certificates through the per-entity artifact listings +
   `certificate(hash)`.
7. **Signer policy (MW1).** Only HTTP 500 counts toward the two-consecutive auto-disable (502/503/504 are counted for
   metrics only). N = 3 clean shadow matches re-enable an AUTOMATIC disable; a MANUAL disable is lifted only manually.
   The policy state (disabled flags, consecutive counts) is persisted beside the ledger under `<db>/mithril`. The ledger's
   `record()` is one critical section. MW1's MSD gate substitute (real MSD-659/652 MATCH + CSD-658 injected-mismatch
   detection + 22-certificate round-trip) replaces the unmeetable "22 MSD certificates" wording.
8. **MSD never honours OFF.** `cardano.bean.mithril.msd.mode=off` is logged and ignored (plan §2.5: MSD and forging are
   never affected). New TickOutcome values get explicit ranks (`*_UNAVAILABLE` = 3 like CARDANO_DATABASE_UNAVAILABLE).
9. **Test data.** No large real-data blobs in the repo (project rule: no databases/captures/raw evidence). Committed
   fixtures are small excerpts (the existing 7.7 KB chunk-excerpt precedent); larger real-data checks may run as
   additional local-only gates, never as the only gate. MW4 rewrites its unmerged branch to drop the ~35 MB chunk files.
10. **H1 (MW2), owner 2026-10-04: offline replay with the current code.** Snapshot-boot the current build from a public
    Mithril mainnet snapshot before the 658→659 boundary and replay public Mithril immutable chunks across it (the
    `sigma-oracle-soak` path); bean's mark entering 659 must equal `mainnet-csd-658.json` and its root the certificate's.
    No live system. CSD code only after H1 is green.

## 9. S1 result and S2 scope (2026-10-05)

**S1 is complete and merged (local integration branch, tip `b869f6893`):** S0 `50d99a750`, MW6 `ff19d890b`,
S0b `0c27d01fe`, MW1 `dea206394`, MW2 `898895d93`, MW3 `4adfe49f9`, MW5 `efb04a7ba`, MW4 `b869f6893`. Each merge was
gated by a full suite at the merged tree (last: 11,118+ tests, 0 failures, 0 cached), an Opus supervisor check and an
independent Fable review. **H1 is GREEN (MW2):** an offline replay with the current code across the 658→659 boundary
gives a mark equal to the published CardanoStakeDistribution 658, pool for pool, and the certificate root.
Carried Low follow-ups and design notes: `lode/research/mithril/2026-10-05-s1-followups.md`.

Rulings on carried questions:
- HTTP policy (§8.7): 502/503/504 are inert (neither counted nor resetting); `500, 503, 500` disables. A 500 is the
  aggregator's verdict on bean's message and an intervening proxy error does not weaken it.
- The §5 MW1 gate wording "22 MSD certificates" is replaced by MW1's substitute evidence (real MSD-659/652 MATCH,
  CSD-658 injected-mismatch detection, 22-certificate round-trip).
- Per-kind retry: 3 attempts per beacon for every kind; backoff CTx 5/10/20 s, CDB 10/20/40 s, CSD and MSD 60/300/900 s
  (their open windows are 10 min, 10 min, 30 min, 60 min). Only real submission attempts are recorded as attempts.
- CSD timing: parity with upstream (sign at the tick after the boundary) plus a small guard — the tip must be at least
  5 blocks past the first block of the new epoch (configurable) — so a shallow rollback across the boundary cannot
  revise the mark after a signature was posted.
- Seed parts: `SeedPartsProvider` (MW6) is the ONLY source; `CtxArm.cachedSeedParts` is removed or delegates to it.

**S2 scope (three workstreams):**

| WS | Scope | Owns |
|---|---|---|
| **S2a Store maintainers** | (1) `SettledRangeAppender` — the plan gap found in MW3's review: nothing appends to `TxRangeRootStore` as ranges settle, so CTx could never produce a root in production. For each newly settled 15-block window call `append(start, root)` or `appendEmpty(start)` from bean's own settled blocks (`VolatileTxTail.leavesFor` + `MithrilMmr`), in order, crash-safe, resuming from `settledEnd()`; handover from a backfilled store at a 15-block boundary. (2) `CdbCacheExtender` — calls `IncrementalTrioDigester.extend(db, cache, 1..2)` per tick, reopens the cache after a closed-channel error, logs `gateClosedReason()` once at WARNING. Both as standalone components with tests; not wired into the loop. | new files only |
| **S2c Follow-ups** | The code-level Low follow-ups in the follow-ups file that touch S1-owned files: `TxRangeRootStoreFile` (bulk read on open, checkpoint-vs-records cross-check, directory fsync), `CsdStakeSource` (aggregate outside the fold monitor; measure the hold before/after), `CtxMessageBuilder` (back off after a failed config fetch), history tool (retry transient 5xx, close bodies, plain error reporting, pre-flight sized on the largest chunk, directory fsync), `FileBeaconLedger`/`EntityPolicy` (per-kind backoff per the ruling, compaction, corrupt file quarantined at WARNING instead of failing construction, Javadoc), manifest entry for `bean-mark-659-excerpt.json`, style nits. | the S1 files named |
| **S2b Loop integration** (after S2a + S2c merge) | Plan §5 S2 as written, plus: wire `SettledRangeAppender` and `CdbCacheExtender`; `SeedPartsProvider` as the only seed source; ledger + policy constructed inside the Mithril service isolation; explicit `TickOutcome` ranks; the CSD 5-block guard; H1 check added to the sigma-oracle soak when it crosses a boundary with a published CSD; MSD byte-for-byte unchanged with every new entity `OFF`; end-to-end tests against a fake aggregator; `make policy-check` green. | `MithrilSignerLoop`, `LiveSignerContext`, `MithrilSignerService`, `BootServices`, `CtxArm` seed parts |

S3 (real runs: the off-box backfill — its seed must include `chunkNoOfSlot(db.firstSlot())` inclusive —, preprod and
mainnet shadow, then signing) stays owner-gated.

## 10. S2 status and rulings (2026-10-05)

S2a (`550b284c2`: `SettledRangeAppender`, `CdbCacheExtender`) and S2c (`6185cbfd9`: the S1 follow-ups) are merged. S2b
(loop integration) passed its first implementation and one supervisor round; the Supervisor's suite at `40a4f38ba`
is green (11,356 tests, 0 failures). Rulings on S2b's open questions:

1. **CDB `OFF`** keeps today's legacy CardanoDatabase path in the loop unchanged (default behaviour stays as deployed).
   The legacy path is removed in the S3 cleanup, once the cache-backed entity signs on mainnet.
2. **Lottery / local seed part** prefer `protocol-configuration`, with the `/epoch-settings` value as a logged fallback
   (a 404 is logged once per epoch at WARNING). Accepted: identical on mainnet unless a parameter change is scheduled.
3. **/metrics export**: the entity counters, response buckets, shadow verdicts, hold counters and timer quantiles are
   exported on Prometheus `/metrics` (additive registration; S2b owns that wiring). The rollout gates read them.
4. **Makefile**: `make sigma-oracle-soak` forwards `CSD_VECTOR=` / `CSD_ROOT=` to `--csd-vector` / `--csd-root`.
5. **`CtxArm.cachedSeedParts`** is removed; its three `CtxArmTest` cases change through the Fable test-edit review.
6. **Errors in the entity worker**: an `OutOfMemoryError` (or other `VirtualMachineError` except `StackOverflowError`)
   follows the node-wide policy (WS78, halt). Any other `Throwable` in opt-in entity code disables the non-MSD
   entities (persisted, loud ERROR) and never touches MSD or forging.
7. **SIGN-mode post-seal check**: after a beacon bean signed is sealed, bean compares its own signed message with the
   sealed certificate's; a MISMATCH auto-disables that entity exactly like a shadow MISMATCH (a wrong message that is
   answered 202 and silently dropped must not stay invisible).
8. **Test runtime (S2d)**: local-only real-data tests are strictly opt-in via an explicit property with no default
   path (one took 202 s per suite on the development machine and pointed at a session scratchpad by default);
   `TxRangeRootStoreFileCheckpointCrossCheckTest` is brought under ~5 s. Agents start the ~9-minute suite detached
   and poll it (a blocked agent is killed after 10 minutes without progress — the cause of the S2b interruption).
9. **Rulings on S2b's two remaining questions (2026-10-05):** (a) a disable caused by a `Throwable` in entity code is
   recorded with manual origin and is sticky — a code fault is not self-healing, so only an operator (or a restart with
   the flag set again) re-enables it; clean shadow matches never lift it. Accepted as implemented. (b) The SIGN-mode
   post-seal comparison keeps its pending beacons in memory only; beacons signed just before a restart are not compared
   afterwards. Accepted for S2 (every later beacon is compared); persisting the pending set is a Low follow-up.

## 11. S2 complete (2026-10-05) — what remains before S3

**S2 is merged (local integration branch, tip `42a11b9d9`):** S2a `550b284c2` (settled-range appender, digest-cache
extender), S2c `6185cbfd9` (S1 follow-ups), S2d `f3103c37f` (opt-in real-data tests, cross-check test 86.7 s → 0.3 s
with the >4096-record flush still covered), S2b `42a11b9d9` (the four entities wired into the signer loop behind
`cardano.bean.mithril.<entity>.mode`, shadow comparison, per-kind retry, CSD guard, SIGN-mode post-seal check, entity
faults isolated from MSD and forging, counters and timer quantiles on `/metrics`, H1 check in the sigma-oracle soak).
Last full suite at the merged tree: 11,365 tests, 0 failures, 0 cached. With every new entity `OFF` (the default) MSD
behaves as before. Carried Low follow-ups: `lode/research/mithril/2026-10-05-s2-followups.md`.

**S2e (before S3):**
1. Operator re-enable path. A fault or MANUAL disable is persisted under `<db>/mithril/policy` and nothing re-enables
   it (§10 item 9(a)'s "restart with the flag set" was wrong — the code is sticky across restarts, which is the safer
   behaviour). Add a one-shot boot property `cardano.bean.mithril.<entity>.reenable=true` that clears that entity's
   disable at wiring, logged at WARNING, documented in the system-properties audit; test both directions.
2. Runbook + USAGE: `lode/runbooks/mithril-full-signer.md` (modes and flags, the stores under `<db>/mithril`, the
   off-box backfill invocation and what it verifies, copying and verifying the two stores on the producer, the
   rollout gates and the metric names that measure them, disable / re-enable, troubleshooting) and a USAGE section.
3. The remaining Low follow-ups in the S2 follow-ups file that are code or test changes.

**S3 (owner-gated real runs), in order:** (1) the off-box backfill of mainnet history (≈56 GB download, verified,
nothing retained) producing `ctx-ranges.bin` and `cdb-digests.bin`, then their verification against certified roots;
(2) offline shadow of all four entities against published mainnet certificates using those stores; (3) preprod shadow,
then preprod signing; (4) mainnet shadow on node-1, then signing — each per the gates in §2.4. Steps 3–4 are deploys.

**Owner decisions 2026-10-05/06 (S2e and S3):**
- A corrupt Mithril policy file starts CSD / CTx / CDB **disabled** (fail closed, loud WARNING); the operator re-enables
  each with `cardano.bean.mithril.<entity>.reenable=true`. MSD and forging are unaffected.
- S3 step 1 (history backfill) runs on the development machine after S2e merges; then the offline shadow against
  published mainnet certificates; any preprod or mainnet deploy is asked for separately.
- S2e also adds a read-only `MithrilStoreVerifyMain` (stores vs chain-verified certificates) and makes the backfill tool
  check its digest list against a chain-verified certificate before trusting any archive.

## 12. S2e complete (2026-10-06) — S3 step 1 started

S2e merged at `3ed1a8468` (27 commits; full suite 11,422 tests, 0 failures, 0 errors, 0 cached test tasks;
`make policy-check` exit 0). It delivered the one-shot re-enable property, the fail-closed policy file (owner decision),
the runbook `lode/runbooks/mithril-full-signer.md` and the USAGE section, `MithrilStoreVerifyMain`, the certified
digest-list check in the backfill tool, and the Low follow-ups. Carried follow-ups: the S2e section of
`lode/research/mithril/2026-10-05-s2-followups.md`.

**Defect found and fixed on the way (0c7124a82):** `MithrilStmVerifier.indexInRange` required `index >= 1`. Upstream
signers draw `for index in 0..m` (`mithril-stm` `proof_system/concatenation/signer.rs:82` @ 3f6cb73f) and the verifier
rejects only `index > m` (`single_signature.rs:64`). Bean's verifier therefore refused valid certificate chains (fail
closed; it never accepted an invalid one). Bean's own signing loop already drew from 0 (`MithrilBls.java:130`), so the
live MSD signer on node-1 was not affected. The existing regression test was edited with Fable approval
(owner-delegated).

**S3 step 1 (owner-approved 2026-10-05: development machine, then the offline shadow, then ask):** the mainnet history
backfill runs from the distribution built at `3ed1a8468` into a work directory outside the repository. The digest list
is certified against a chain of 122 certificates down to the bundled genesis key before any archive is trusted.

## 13. S3 backfill complete and verified (2026-10-07)

The full mainnet history backfill ran on the development machine with the distribution built at `b0fb3e193` (S3a:
8 fetch threads, one range-store commit per chunk), chunks 0..9242, into a work directory outside the repository.

- **Result:** `rangeStore.settledEnd()=14029575`, `digestCache.contiguousFrom0()=9243`; exit 0.
- **Verified against certified roots** (`MithrilStoreVerifyMain`, chain of 122 certificates to the bundled genesis key):
  - CardanoDatabase VERIFIED at immutable file 9242 (epoch 659): root `d82baefd…96c4c8` = certificate `f54cf3c6…98dce2`.
  - CardanoTransactions VERIFIED at block 14023799: root `f17d3ded…25fddd` = certificate `13e5ac75…3a0c50`; and at
    block 14022599: root `7ce8997a…63cd77` = certificate `1e3042d4…93394e`.
  The CTx root is the bagged MMR over every 15-block range root from genesis and the CDB root covers all 9,243
  immutable trios, so one match each proves the whole store.
- **Measured time, whole of mainnet:** about 2 h 21 min of running time (99 min for chunks 0..5378, 42 min for
  5379..9242), not counting two stops. Last leg: 1,613 blocks/s, 24.7 MB/s uncompressed; download + unpack is the bound
  (15,985 s summed over 8 threads against 915 s of block decode and 99 s of fsync).
- **Measured heap:** live set after GC up to 2.9 GB, peaks at the 6 GB limit that was set. The runbook's `-Xmx3g` is
  too low for chunks 2,500 to 4,500; use `-Xmx6g` (runbook correction pending, after the scan-tool workstream merges).
- **Two stops, both operational:** (1) a second writer was started on the same work directory by mistake; the
  directory was retired and the run restarted from zero (the retired stores were later found byte-identical on the
  common prefix); (2) a `Connection reset` that the wrapper's retry loop did not classify as a network failure left the
  run stopped for 5.5 h. The tool needs its own work-directory lock and its own bounded retry of a fetch failure
  that outlasts `MithrilCdnClient.sendWithRetry` (follow-ups).
- A CTx certificate for the check must be saved when the backfill starts (the aggregator lists only the newest 20,
  always above a settled store); this run used hashes saved on 2026-10-05.

This completes plan section 5, S3 item 2. Next: S3 item 1 (offline shadow against saved and public certificates), then
the owner decides on preprod (item 3).

## 14. S3 offline shadow of the stores over a range of certificates (2026-10-07)

Plan section 5, S3 item 1, for the two store-backed entities. One `MithrilStoreVerifyMain` run per certificate, each
with its chain verified to the bundled genesis key:

- **CardanoTransactions:** 23 of 23 certificates VERIFIED, blocks 14,022,029 to 14,023,799 (hashes saved on
  2026-10-05). One run first ended `NOT VERIFIED: request timed out` (the aggregator); its re-run verified.
- **CardanoDatabase:** 16 of 16 listed certificates VERIFIED, immutable files 9227 to 9242.
- 0 MISMATCH.

Not covered here: the CardanoStakeDistribution entity beyond epoch 658 (the H1 gate compared bean's mark entering 659
with the published CSD 658, pool for pool; a second epoch needs another replay and is folded into the preprod shadow,
whose gate is two epochs byte-exact), and the full signed MESSAGE of each entity on a live beacon (root equality is
what is proven offline; the message and the seed parts are exercised by the committed vectors and by shadow mode on a
node). MSD is signed live on node-1.

Next is S3 item 3 (preprod shadow, then preprod signing): a deploy, owner-gated — not started.
