---
type: Plan
title: "From-genesis ledger accounting for bean-index + a settled accounting checkpoint"
status: Scoped (not started)
---

# From-genesis ledger accounting for bean-index + a settled checkpoint — scoping

## Context

The cardanoscan-compat surface ([ADR-0033](../decisions/0033-cardanoscan-compat-surface.md)) serves
its accounting-derived fields — pool live/active stake + saturation, network ada-pots, epoch σ,
reward balances — from a `LedgerAccountingProjection` that drives `ledger-conway`'s `LedgerState` as
the index folds blocks. Today that projection is **only seeded from a Conway snapshot**
(`--backend=snapshot` + `--snapshot`). But bean's **default** sync is **from genesis**
([ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md)); the snapshot is a
fast-bootstrap *fallback*. So on the default path the accounting `LedgerState` is never seeded
(`currentEpoch() == -1`), the epoch-boundary tick loop never runs, and **all accounting-derived
cardanoscan fields are stubbed**. (The index-derived fields — block, transaction, address, asset,
pool-*registry* — work fully from genesis; only the accounting half is affected.)

Two problems to solve:
1. **From-genesis accounting** — build the σ / rewards / pots state from genesis, so the accounting
   fields are real on the default path.
2. **Settled checkpoint** — persist the accounting state at settled epoch boundaries so a restart on
   a persistent backend does **not** re-derive it from genesis every start.

**Key reframe (from the scoping research):** bean-index **already owns the accounting driver**
(`LedgerAccountingProjection`), and it is genesis-seed-agnostic. This is **not** a lift of node-app's
governance-heavy `GenesisStakingReplay`. The σ-rotation / cert / pots / reward *fold loop* exists and
is Conway-validated; what's missing is (a) a bean-index-reachable **genesis seed**, (b) the **block
producer id on the from-genesis fold path**, and (c) the **checkpoint**. The governance-ratification
half of `GenesisStakingReplay` (`RatifyMonitor`, `VoteTally`, served-pparams, committee) is fully
separable and **out of scope** for this surface.

## Module-boundary constraint (governs the design)

`scripts/check-dependency-direction.sh` ranks: `ledger-conway`=3, `storage`=4, **`consensus`=5**,
**`bean-index`=6**, **`node-app`=6**. Equal ranks are forbidden edges, so **bean-index cannot depend
on node-app** (where `ShelleyGenesis`/`ByronGenesis`/`MultiEraStakingReplay` live). But the accounting
state machine (`LedgerState`, `RewardsCalculator`, `StakeSnapshots`, `Pots`, `RewardParams`,
`StakeDelegationCerts`) is all in `ledger-conway` (3) — already a dep. The only new edge needed is
**bean-index → consensus** (5 < 6, legal; bean-index has 0 consensus deps today) for the pre-Babbage
`TPraosHeader` producer-id decode. **No node-app dependency is required.**

---

## Workstream 1 — from-genesis accounting seed + driver inputs

The driver (`bean-index/.../LedgerAccountingProjection.java`) already exists. Close its two inputs:

### W1a — Genesis seed reachable from bean-index (effort **S–M**)
Reproduce the node's Byron→Shelley boundary seed (`node-app/.../replay/GenesisStakingReplayMain.java`
L107-126), but reachable from bean-index:
- `reserves = maxLovelaceSupply − byron.totalGenesisLovelace()` → `seedPots(new Pots(0, reserves, 0))`
  (treasury 0, fees 0); the Byron bootstrap UTxO carries no stake, so start with empty σ.
- `ledger.seedSnapshots(EMPTY, EMPTY, EMPTY, 0)` at epoch 0; `seedRewardParams(shelley.rewardParams())`.
- The seed *sinks* (`LedgerState.seedSnapshots/seedPots/seedRewardParams`) are **ledger-conway —
  already reachable**. Only the **genesis constants** (`ShelleyGenesis`: `rewardParams` = rho/tau/a0/
  nOpt/d, `maxLovelaceSupply`, `epochLength`, `slotCoeffInverse`; `ByronGenesis.totalGenesisLovelace`)
  come from node-app.
- **Two options** for the constants: (i) **reimplement a thin JSON parse** for the ~6 scalars in
  bean-index (the values are trivial; `ShelleyGenesis` already depends only on ledger-conway +
  network-protocols + node-app's `MithrilJson`), or (ii) **relocate `ShelleyGenesis`/`ByronGenesis`
  down** to a rank ≤ 5 module and decouple `MithrilJson`. Recommend (i) for a first cut (no cross-module
  moves, no node-app churn). Add `--shelley-genesis` / `--byron-genesis` options to `BeanIndexMain`
  (bean-index takes no genesis config today).
- `EpochSchedule` (node-app) is **not needed** — bean-index already has `EpochSlots.epochOfNetwork`.

### W1b — Block producer id on the from-genesis fold (effort **M**)
`MultiEraBlockDecoder.allEras()` (`bean-index/.../ingest/MultiEraBlockDecoder.java` L124-125) **drops
the header**, so `IngestBlock.issuerPoolId` is empty on the from-genesis path → `recordBlock` is never
called → the per-pool blocks-produced tally is empty → reward-evolution credits no pool rewards.
Populate the issuer, era-dispatched (mirror `MultiEraStakingReplay.issuerPoolId`):
- Praos (Babbage/Conway, major ≥ 7): `BlockHeader.issuerPoolId` (**network-protocols — reachable**).
- Pre-Babbage (Shelley→Alonzo, major 2-6): `TPraosHeader.decode(...).issuerVkey()` + `Blake2b.hash224`
  (**consensus — the new dep**). Add `implementation(project(":consensus"))` to
  `bean-index/build.gradle.kts`, or lift the ~6-line dispatch helper into consensus/network-protocols.

### W1c — Fold-path reach (already OK) + resume caveat
The **serve** path (`--immutabledb` + `--from-genesis`) already feeds accounting: `ImmutableDbBackfill.run`
→ `IndexIngestor.ingestBackfill` → `ChainEventBus` → the accounting projection subscribes
(`BeanIndexMain` bus subscription). The **LSM-build** path bypasses the bus (no accounting) — leave as
is (offline projection build). **Resume caveat:** on a persistent backend the fold resumes *after*
`index.tip()`, so an unseeded/empty accounting projection would only see the post-tip tail — which is
exactly why W2 (checkpoint) is required for persistent backends.

### W1 scope decision — rewards
The reward-bearing tick **is already wired** (`computeRewardUpdate` + `tickEpoch(update)` in the
projection; `RewardsCalculator` is byte-exact vs the node's `nesRu` for Conway). **σ / pots /
circulation / UTxO-stake are correct from genesis regardless of the `d` parameter** — so the pool-stake,
saturation, network-state and epoch surfaces are deliverable now. The residual is **byte-exact
pre-Conway reward *balances***, gated on the per-epoch `d`/overlay schedule + MIR — tracked as
**[staking-ledger-from-genesis.md](staking-ledger-from-genesis.md) #42** (🔴 `d`-parameter/overlay is
the long pole; 🟡 MIR tag-6 decoded-not-applied). **Coordinate with #42; do not duplicate it.** For a
first cut, serve from-genesis σ/pots/pool-stake and Conway-era reward balances, and keep pre-Conway
reward balances flagged until #42 lands.

#### W1-scope-decision — task #20 delivered (the projection-side `d`/MIR feed; coordinate, don't fork)
The **projection-side hook** for the per-epoch `d` feed + MIR application is **DONE** (task #20),
built as a *clean coordinate* with #42 — it does **not** touch or fork #42's reward **formula** (which
already applies `(1 − d)` in `Rewards.efficiency`, landed in commit `cd299ebe4`):

- **Per-epoch `d` feed.** A minimal `ledger-conway` seam — `LedgerState.setDecentralisation(Ratio d)`
  (+ `RewardParams.withDecentralisation`) — replaces *only* `d` on the seeded reward params, journaled
  for reorg-exactness. `LedgerAccountingProjection` threads the effective `d` for the just-completed
  epoch (from an installed `DecentralisationSchedule`) **before** each boundary `computeRewardUpdate`,
  in reward-evolution mode only. Absent schedule ⇒ the seeded genesis `d` is used unchanged (prior
  behaviour). **Sourcing (first cut, documented):** the projection takes a **known `d` step-schedule**
  (`DecentralisationSchedule.ofSteps` / `.constant`), *not* the on-chain-update-proposal fold — that
  update-folding is #42/#44's to own, and when it lands the enacted per-epoch `d` can back the same
  `DecentralisationSchedule` interface with **no projection change**.
- **MIR (tag 6).** `StakeDelegationCerts` now decodes the pre-Conway `move_instantaneous_reward`
  (both the `{stake_credential => delta_coin}` distribution and the cross-pot `coin` forms;
  Shelley→Alonzo CDDL), carried on `TxStakeCerts.mirMoves`, and `LedgerState.applyMir` moves the pots
  + credits reward balances (journaled). The projection reaches it through its existing
  `applyStakeCerts` fold — no fold-loop change. Conway bodies carry no tag-6 certs, so the live
  Conway path is unaffected.
- **Tests (synthetic ground truth, no oracle):** `SyntheticDecentralisationRewardTest`,
  `MoveInstantaneousRewardsTest`, `Regression_20_decentralisation_reward_feed` (ledger-conway);
  `DecentralisationScheduleTest`, `LedgerAccountingProjectionDecentralisationMirTest` (bean-index).

**Byte-exact-vs-#42 residual (the handoff):**
1. **`d` provenance** — this delivers the *plumbing* + a known step-schedule, not the chain-derived
   enacted `d`. Byte-exact pre-Conway rewards still need #42/#44's update-proposal fold to *source*
   the exact per-epoch `d` (and the actual Shelley→Alonzo ramp values); the schedule interface is the
   agreed handoff point.
2. **`d`-vs-epoch alignment** — the feed uses the *just-completed* epoch's `d`; cardano-ledger's
   `createRUpd` reads `es.curPParams` (the pparams in force in the epoch the update is *created* in,
   post-UPEC). A ≤ 1-epoch-boundary alignment residual on a monotone ramp; #42 to pin the exact
   selection.
3. **MIR timing** — bean applies MIR at **cert-fold time** (so a credit lands in the very next frozen
   `mark`); cardano-ledger accumulates it into `InstantaneousRewards` and applies it at the
   epoch-boundary MIR rule (after SNAP), one boundary later. On the low-MIR mainnet history this
   shifts a credit by ≤ 1 boundary; #42 to move it to the boundary if byte-exactness demands it.
4. **BFT-overlay block attribution** — pre-decentralisation, a `(1 − d)` fraction of blocks are
   genesis-delegate (non-pool) issuers that earn no pool reward; attributing those is #42's `header
   issuer era-dispatch` item (W1b), orthogonal to this `d`/MIR feed.

---

## Workstream 2 — settled accounting checkpoint (avoid re-fold from genesis)

So a restart on a persistent backend resumes accounting at (near) the tip instead of re-folding from
genesis.

### W2a — `LedgerState.snapshot()` / `restore()` (ledger-conway) (effort **L**)
`LedgerState` has **no serializer** today. Add a `record LedgerState.Snapshot(...)` + `snapshot()` +
`restore(Snapshot)`, mirroring the existing `seedX` seam, over the ~12 private maps that cannot be
re-derived from the current UTxO:
- `StakeSnapshots` mark/set/go (each = `{cred→coin}` + `{cred→pool}`) + `currentEpoch` — **frozen at
  past boundaries, irreducible, the bulk of the checkpoint**.
- `rewardBalances` (the non-UTxO half of σ), `pots`, `rewardParams`, `poolParams` + `registeredPools`
  (poolId→VRF), live `delegations` + `registeredStake`, `blocksThisEpoch`/`blocksPrevEpoch`,
  `pendingRetirements`, the tip.
- **Re-derivable, so excluded:** the incremental-stake (UTxO half) — see W2b.
Encode with the `cbor` `CborWriter`/`CborReader` (as `ProjectionBundleStore` does). Round-trip tests.
- **Size:** the three frozen σ snapshots dominate — mainnet ≈ **400–500 MB** raw CBOR (~1.3M stake
  creds × 3), preview/preprod **tens of MB**. Comparable to the node's own ledger snapshot; the σ
  snapshots are irreducible. Plan for atomic write + sha256 validation.

### W2b — Re-derive incremental stake from the persisted UTxO (effort **S**)
The UTxO half of active stake is a function of the *current* UTxO set, which the persisted index
already holds — so it does **not** go in the checkpoint. On restore, rebuild it:
`QueryIndex.pageDistinctStakeCredKeys` → per cred `sum(m.coin() for m in matchesByStakeCredential(cred)
if m.isUnspent())` → `LedgerState.seedIncrementalStakeByCredential(map)`. All three methods exist.

### W2c — Settled-boundary keyed checkpoint store + wiring (effort **M**)
Reuse `ProjectionBundleStore`'s per-file CBOR machinery (`ProjectionSnapshot` sha256/atomic-write/
`validateFile`), but as a **separate keyed store** (`accounting.cbor` + a manifest row), **not** a 5th
`Bundle` field — the Bundle enforces a single live tip and rewrites on every shutdown, whereas the
accounting checkpoint is large and only needs to be as fresh as the **last settled epoch boundary**.
- **Write** at each settled epoch tick (an epoch boundary ≥ k blocks deep ⇒ immutable under Praos, so
  the checkpoint never needs to be rolled back). Not every shutdown.
- **Restore** in `assembleRuntimeProjections`: `LedgerState.restore(checkpoint)` → W2b re-derive → then
  the from-genesis / backfill fold replays only **checkpoint-tip → index-tip** (≤ ~1 epoch of blocks).
  Bounds restart to O(checkpoint load + one-epoch tail), never genesis→tip.
- **Applies to:** the **rocksdb** (persistent live index) and **lsm** (persistent base) backends. Moot
  for the default **snapshot/in-memory** backend (always re-bootstraps).

---

## Sequencing & dependencies

1. **W1a** genesis seed → unblocks accounting on from-genesis (σ / pots / pool-stake correct). *S–M*
2. **W1b** issuer plumbing → unblocks the pool blocks-produced tally (pool rewards). *M*
3. **W2a+W2b+W2c** checkpoint → avoids re-fold on restart (needs W1 correct — it's the state being
   checkpointed). *L + S + M*
4. **#42 coordination** (pre-Conway `d`/overlay/MIR) → byte-exact pre-Conway reward balances. *M–L,
   separate plan, out of first-cut scope.*

## Effort roll-up

| Part | Effort | Blocker if skipped |
|---|---|---|
| W1a genesis seed (bean-index-reachable constants + seed) | **S–M** | accounting stubbed on from-genesis |
| W1b block-producer id on `allEras()` (+ consensus dep) | **M** | no pool reward tally from genesis |
| W2a `LedgerState.snapshot()/restore()` + CBOR codec | **L** | no checkpoint possible (~400 MB mainnet) |
| W2b re-derive incremental stake from UTxO | **S** | checkpoint would carry the redundant UTxO half |
| W2c settled keyed store + restore wiring | **M** | re-fold from genesis every restart |
| #42 pre-Conway reward balances (d/overlay/MIR) | **M–L** | pre-Conway reward *amounts* only; σ/pots/stake fine |

**Overall for the accounting surface** (σ / pots / pool-stake / circulation + Conway-era rewards, with
a bounded restart): **M + L** (the checkpoint serializer is the long pole). Byte-exact pre-Conway
reward balances is additional **L** and belongs to plan #42.

## Load-bearing gaps flagged by the research
1. `MultiEraBlockDecoder.allEras()` **drops the block issuer** → no pool reward tally from genesis (W1b).
2. The accounting projection is **absent from the persisted `Bundle`** → re-seeded from `--snapshot`
   each start, with no from-genesis or checkpoint path today (W2).
3. `ShelleyGenesis`/`ByronGenesis` **are node-app (unreachable) and `ShelleyGenesis` doesn't parse
   `initialFunds`**; mainnet reserves need byron-genesis (W1a).

## Task #73 — from-genesis boundary-crossing restart (delivered)

**Symptom.** W2c's restore (task #52) only accepted a checkpoint that either sat exactly at the index
tip or lagged it *within the current epoch*, because the checkpoint deliberately **excluded** the
incremental (UTxO) stake (W2b) and re-derived it from the persisted index at the end — which is only
safe when no σ `mark` is frozen mid-gap (i.e. same epoch). On the **from-genesis** mainnet path the
persisted index advances **across epoch boundaries** between restarts, so the lagging checkpoint's
gap crossed a boundary, the restore was rejected, and every restart re-seeded from genesis and
re-folded all ~13.58M settled ImmutableDB blocks (~65 min).

**Fix.** A **complete (v2) checkpoint** for the from-genesis path that additionally captures the
**full live incremental stake** (per-credential aggregate + per-output index) and the projection's
**monotone accumulators** (in-progress tx count + lifetime per-pool blocks/rewards). Because the
incremental stake is restored (not empty), a restart can fold the settled delta `(checkpointTip,
indexTip]` **directly from the ImmutableDB across any number of boundaries** — every σ mark it freezes
is correct — so it folds only the delta, never from genesis. The `AccountingCheckpointStore` reads
both `v1` (σ/pots-only, incremental stake re-derived — the snapshot path, unchanged) and `v2`.

- **Persist:** stage-1 (`AccountingBootstrapCatchup`) and stage-2 (`AccountingRelayCatchup`) write a
  complete checkpoint when the fold holds the whole UTxO (`captureCompleteStake`), via the shared
  `AccountingCheckpointWriter`.
- **Restore + delta (edge a):** a lagging complete checkpoint restores the full state and plans a
  delta catch-up from `checkpointTip`, `rebuildIncrementalStake=false`.
- **Absent/corrupt (edge b):** `loadOrEmpty` → full from-genesis fold (degrade-not-crash, #55).
- **Ahead of the settled tip (edge c):** a rebuilt/rolled-back index below the checkpoint **realigns**
  — restore at `cpTip` and skip the re-delivered settled `(indexTip, cpTip]` blocks the backfill
  replays (`positionAtRestoredCheckpointAheadOfIndex`) — never a genesis reset.
- **Full state (edge d):** the checkpoint carries cert state / σ / pots / incremental stake / lifetime
  accumulators, so the served surfaces do not restart from zero.

Seams added: `IncrementalStake.restore` + `LedgerState.restoreIncrementalStake`;
`LedgerAccountingProjection.restoreAccumulators` / `positionAtRestoredCheckpointAheadOfIndex`.
Tests: `Regression_73_from_genesis_accounting_checkpoint_delta` (restore+delta == continuous fold,
byte-exact, delta-only; the old incomplete checkpoint drifts), plus the store `v2` round-trip and the
wiring restore/realign/fallback cases in `AccountingCheckpointRestoreWiringTest`.

### W2c-followup — #81: the periodic/shutdown write must not downgrade the complete checkpoint

**Gap #73 left open.** #73 made only the *bootstrap* fold (`AccountingBootstrapCatchup` /
`AccountingRelayCatchup`) write a complete (v2) checkpoint. The **periodic + shutdown** write
(`BeanIndexMain.persistAccountingCheckpoint`) and the **offline LSM build** kept the incomplete (v1)
`AccountingCheckpointStore.write(dir, tip, snapshot)` form. So the first live-follow checkpoint (every
`--rocksdb-projection-checkpoint-sec`, default 60 s) **overwrote** the complete bootstrap checkpoint
with a v1 one — and a `DIVERGED` relay catch-up that hands off to the live follow writes **no**
bootstrap checkpoint at all, so its first (v1) periodic write is the only one. A next boundary-crossing
restart then found only a lagging **v1** checkpoint → the wiring fell back to a full genesis re-fold
(~90 min mainnet), re-manifesting #81 despite #73.

**Fix.** Carry `holdsCompleteStake` on `LedgerAccountingProjection`, set by the wiring (pure
`BeanIndexMain.holdsCompleteFromGenesisStake`) for exactly the two states that hold the full
from-genesis index — a **from-genesis seed** or a **complete-checkpoint restore** — matching #73's own
`captureCompleteStake` claim (so no new completeness claim, no new corruption risk).
`persistAccountingCheckpoint` (periodic, shutdown, LSM build) now routes through
`AccountingCheckpointWriter` and writes a **complete** (v2) checkpoint when the flag is set; a snapshot
seed / v1 restore keeps the v1 write (stake re-derived), unchanged. Tests:
`Regression_81_periodic_checkpoint_preserves_complete_stake` (periodic-write checkpoint carries the
complete stake; restore+delta == continuous fold byte-exact; an unmarked projection stays v1) + an
end-to-end wiring assertion and the pure decision matrix in `AccountingCheckpointRestoreWiringTest`.

**Residual (needs operator review before mainnet):** the v2 write adds the full incremental-stake
index (≈ the staked UTxO) to *every* periodic checkpoint, roughly doubling an already-heavy write
(~400–500 MB σ snapshot) at the 60 s cadence. Correct and crash-safe, but the I/O cost warrants either
tuning `--rocksdb-projection-checkpoint-sec/slots` or a follow-up two-tier cadence (frequent cheap v1 +
a coarser, e.g. per-epoch-boundary, complete v2 — a within-epoch v1 gap is already restorable by
re-derivation, so only boundary-straddling gaps strictly need the fresh complete stake).

## Related
- [staking-ledger-from-genesis.md](staking-ledger-from-genesis.md) — the *validating* from-genesis
  staking ledger (#42 reward correctness, #46 wire-up, #47 certify). This plan is the *queryable*
  counterpart for the cardanoscan surface; share the seed + reward math, coordinate #42.
- [bean-index-from-genesis.md](bean-index-from-genesis.md) — the from-genesis UTxO/projection indexer
  (landed); this adds the accounting layer on top.
- [ADR-0033](../decisions/0033-cardanoscan-compat-surface.md) · [ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md)
