---
type: Plan
title: "Staking ledger from genesis — the RATIFY-certification slice of M8.7"
status: In progress (Increment 1)
---
# Staking ledger from genesis — to certify recurring RATIFY

> **Queryable counterpart.** `lode/plan/bean-index-from-genesis.md` (on `master`) is the
> indexer-side mirror — the **same all-era decoders projected (not validated)** into the
> queryable index. This plan is the *validating* consumer; that one is the *queryable*
> consumer ("one decoder set, two consumers"). This plan's from-genesis replay is the oracle
> that plan's UTxO cross-check diffs against. *(Inline-code, not a link: cross-branch until
> both land on master.)*

## Why this exists

The one consensus-critical flip left in the honest-enforcing node is **HE-B1
recurring RATIFY** ([honest-enforcing-node.md](honest-enforcing-node.md) §9; the
flip applies enacted pparams at every boundary and removes the
`ProposalDepositIncorrect` carve-out). It is gated on certifying
**live-distribution-driven real enactment at a boundary beyond E+1**.

Preview soaked clean twice (e1335, e1336) but enacted **0 actions** both times —
the *enact-a-real-change* path was never exercised. Preview is structurally too
quiet to certify the flip.

The robust way to hit a **real** enactment beyond E+1 is to replay a real chain
(Preprod / mainnet) through the boundary where a real gov action enacted (e.g.
Preprod PV10→PV11, plus any historical `ParameterChange`). That needs bean to
hold the correct **per-credential stake + DRep/SPO distribution + governance
state** at that Conway boundary — which today it only gets from a **snapshot
seed**, never from genesis.

### Verified blocker (two Explore passes, evidence-backed)

- The from-genesis sync (`FromGenesisSync`/`MultiEraReplay`/`CoinUtxoMap`) builds
  **UTxO only** (a coin map). `LiveRatifyInputs.assemble()` blocks on
  `snapshots == null`. So a from-genesis replay validates the UTxO chain to
  Conway e294 but produces **no stake/gov state** → RATIFY cannot run.
- This is the deferred **M8.7 staking-ledger "long pole"**
  ([sync-from-genesis.md](sync-from-genesis.md) §3, M8.7/M8.8).

### The good news — most of the machinery already exists

This is **not** a from-scratch build. `LedgerState` already holds the entire
staking ledger and folds it with era-agnostic logic:

- `delegations` / `registeredStake` / `registeredPools` / `poolParams` /
  retirement scheduling, and `applyStakeCerts(TxStakeCerts)` —
  `LedgerState.java:163` — **no Conway-specific logic** (register → delegate →
  pool-reg → pool-retire → dereg).
- `StakeDelegationCerts` decodes the stake/pool certs **era-agnostically** (tags
  0-4 pre-Conway, 7-13 Conway; tags 5/6 = genesis-deleg/MIR skipped today).
- `IncrementalStake` (per-credential UTxO stake), `StakeSnapshots` (mark/set/go
  rotation — **fully era-agnostic**, `StakeSnapshots.java:47`), block counting
  (`recordBlock`, `BlockHeader.issuerPoolId` — Blake2b-224 of header field 3,
  identical TPraos/Praos), and the reward calc (`RewardsCalculator`/`Rewards`)
  are present and Conway-validated (rewards byte-exact vs `nesRu`).
- `TPraosHeader` (Shelley-Babbage header decode) and the full `Era` registry
  already exist.

**The only thing stopping pre-Conway folding** is the driver gate
`LedgerStateTracker.java:114` — `if (!block.isConway()) return;` — plus the
state being snapshot-seeded rather than genesis-seeded, and a few era-gating
items in the reward path.

## Scope — the ledger staking state, not full M8

This slice deliberately **excludes** TPraos/Byron header *validation* (consensus).
We replay **trusting the chain's structure** (as `FromGenesisSync` already does);
we only **decode** headers to attribute each block to its producing pool (reward
block-counts). Header *validation* stays a separate concern (the other M8 long
pole). That scoping is what makes this tractable in increments.

## Era-gating risks (from the reward-calc Explore pass)

| Risk | Severity | What | Where |
|---|---|---|---|
| **d-parameter / overlay** | 🔴 critical | Reward formula hardcodes `d=0` (Conway). Shelley-Babbage ran `d>0` with a BFT overlay: a fraction of blocks are genesis-delegate (not pool) and `efficiency` carries a `(1−d)` factor. | add `d` to `RewardParams`; read from pre-Conway pparams; gate `Rewards.efficiency()`; overlay blocks attribute to non-pool issuers (earn no pool reward) |
| **MIR payouts** | 🟡 medium | tag-6 MIR moves reserves/treasury → reward accounts; decoded but not applied. Changes pots before the reward calc. | apply pending MIR at the epoch boundary in `tickEpoch` before `compute()` |
| **pre-Conway pool-param CBOR** | 🟡 medium | Shelley pool_params CBOR layout may differ from Conway; verify the field indices `StakeDelegationCerts` reads. | `StakeDelegationCerts.decodeCertificates` tag 3 |
| **header issuer era-dispatch** | 🟢 low | TPraos (15-field) vs Praos (10-field) header; issuer is field 3 in both. Mechanical dispatch. | `LedgerStateTracker:150` → switch on `Era` |
| **stake-distribution exactness vs RATIFY thresholds** | — | RATIFY outcome depends on yes/total stake ratios crossing coarse thresholds; small reward errors *may* not flip outcomes, but we certify against an oracle per epoch to be watertight. | Increment 9 |

> **Coordinate — the projection-side `d`/MIR feed already landed (task #20).** The *bean-index*
> ledger-accounting projection now threads a per-epoch `d` into the reward calc and applies MIR, via a
> minimal, journaled `ledger-conway` seam that does **not** fork this plan's reward formula:
> `LedgerState.setDecentralisation(Ratio d)` (+ `RewardParams.withDecentralisation`) and
> `LedgerState.applyMir` / `StakeDelegationCerts.MirMove` (tag-6 decode, both forms). #20 supplies the
> *plumbing* + a **known** `DecentralisationSchedule` (step/constant); this plan (#42/#44) still owns
> **sourcing the enacted per-epoch `d` from the on-chain update-proposal fold** — which can back the
> same `DecentralisationSchedule` interface with no projection change — plus the exact `d`-vs-epoch
> alignment, MIR-at-boundary timing, and BFT-overlay issuer attribution. See
> [from-genesis-accounting-and-checkpoint.md](from-genesis-accounting-and-checkpoint.md)
> §W1-scope-decision (task #20 delivered) for the precise residual/handoff.

## Increments (TDD, each commits; tracked as tasks #39-#47)

| # | Increment | Task |
|---|---|---|
| 1 | Prove `applyStakeCerts` folds a pre-Conway cert sequence (decode+apply era-agnostic); regression-guard. | #39 |
| 2 | Per-credential UTxO stake from genesis (all eras): drive `IncrementalStake` from the genesis-seeded UTxO; join the delegation map. | #40 |
| 3 | Block-producer extraction per block, all eras: era-dispatch the header issuer (TPraos/Praos) → per-pool block counts. | #41 |
| 4 | **Reward calc from the first Shelley epoch** — the d-parameter/overlay + MIR era-gating. Verify reward balances per epoch vs an oracle. | #42 |
| 5 | Stake snapshots (mark/set/go) driven from genesis at each boundary (not snapshot-seeded). | #43 |
| 6 | Conway gov + vote-deleg + DRep state folded from genesis (`GovernanceTracker` from `EMPTY`). | #44 |
| 7 | Era-boundary state transitions (Byron→Shelley init from Shelley genesis; AVVM cleanup; carry-over). | #45 |
| 8 | Wire it all — from-genesis replay builds the full staking+gov state; arm `RatifyMonitor`/`LiveRatifyInputs` from genesis (no `snapshots==null` block). | #46 |
| 9 | **CERTIFY** — replay the real Preprod `ImmutableDb` (have it; 5852 chunks) to a real historical enactment beyond E+1; compare reward balances + the RATIFY candidate to a `cardano-node` oracle per epoch. A clean real-change boundary unblocks the flip (#34). | #47 |

## Revised shape (Increment-1/2 finding — 2026-06-22)

Inspecting `LedgerStateTest` shows the staking **computation** is *already built and
tested*: `registersDelegatesAndRegistersPool`,
`applyTransactionAddsOutputStakeToTheStakingCredential` /
`…ConsumesSpentInputStake`, `seedUtxoSeedsStake`, `tickEpochRotatesSetFromOldMark`,
`tickEpochFreezesLiveDelegatedStakeIntoTheFutureDistribution`. So the per-credential
UTxO stake + delegation join + snapshot rotation (the old Increments 1/2/5
*computation*) need no new code — they are regression-guarded (Increment 1 added
the pre-Conway tag-0 decode + era-neutrality framing, `MultiEraStakeFoldTest`).

**The genuine remaining work, re-scoped:**

1. **Integration driver (keystone, was Incr 2+3)** — a from-genesis driver that
   drives **`LedgerState`** (UTxO+stake via `applyTransaction`, certs via
   `applyStakeCerts`, per-pool block counts via era-dispatched header issuer →
   `recordBlock`, epoch boundaries via `tickEpoch`) over multi-era blocks from an
   **empty seed**. Today the from-genesis replay drives the **coin-only
   `CoinUtxoMap`** (no stake credential) — so per-credential stake cannot come
   from it; `LedgerState`'s on-heap `IncrementalStake` must be driven instead.
   Reuses `ConwayTx.decodeBodies(…, preConway)` (multi-era) + `MultiEraReplay`'s
   block iteration. (On-heap stake scale: fine for Preprod; mainnet wants the
   ADR-0006 off-heap ladder — out of scope for the cert.)
2. **Reward era-gating (Incr 4)** — the 🔴 d-parameter/overlay + 🟡 MIR (above).
3. **Gov-from-genesis (Incr 6)** + **era boundaries (Incr 7)**.
4. **Certification (Incr 9)**.

## Certification method (Increment 9)

Chain-as-oracle, the same discipline used for G1/phase-1: drive the from-genesis
staking ledger over the real Preprod `ImmutableDb`; at each Conway epoch boundary
compare (a) reward balances / pots and (b) the `RatifyMonitor` candidate pparams
to a stock `cardano-node` on the same db (`query protocol-parameters` per epoch,
the boundary-1/2 decoder). The boundary where a real action enacts, compared
clean, is the evidence the flip needs.

## References

- [sync-from-genesis.md](sync-from-genesis.md) §3-4, M8.7/M8.8 (the parent plan).
- [conway-governance-pparam-enactment.md](conway-governance-pparam-enactment.md) §6 (the flip procedure).
- `LedgerState.java` / `StakeDelegationCerts.java` / `RewardsCalculator.java` /
  `Rewards.java` / `StakeSnapshots.java` / `TPraosHeader.java` (the existing machinery).
