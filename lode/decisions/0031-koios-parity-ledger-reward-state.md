---
type: ADR
title: "ADR-0031: Koios ledger / reward / epoch-boundary endpoints — LSQ pass-through for current state, out-of-parity for deep history"
---

# ADR-0031: Serving the Koios ledger / reward / epoch-boundary endpoints

- **Status:** **Proposed** (2026-06-29).
- **Date:** 2026-06-29.
- **Grounding:** the Koios↔Kalxas coverage report
  [lode/reports/2026-06-29-koios-kalxas-parity.md](../reports/2026-06-29-koios-kalxas-parity.md)
  (the "not-feasible 22" set) and the parity roadmap
  [lode/plan/koios-parity-roadmap.md](../plan/koios-parity-roadmap.md) (Phase 4, tasks KP-7.x).
  This ADR **is** the task KP-7.1 asks for: choose the data source for the endpoints that need
  ledger epoch-boundary / reward / live-stake state.
- **Related:** [ADR-0011](0011-bean-index-component.md) (the Tier-1/2 model — bean-index keeps
  *history of the chain*, not *ledger accounting state*; Tier-2 already resolved to "piggyback via
  LSQ where the node serves it, indexer projection for the gap"),
  [ADR-0007](0007-node-to-client-interface.md) (the N2C LocalStateQuery transport this reuses).
- **Code anchors:**
  `bean-index/src/main/java/com/zw3rk/bean/index/node/LsqQueries.java` (the N2C
  LocalStateQuery tags the node can already be asked: `GET_CURRENT_PPARAMS`=3,
  `GET_STAKE_DISTRIBUTION`=5, `GET_FILTERED_DELEGATIONS_AND_REWARDS`=10, `GET_STAKE_POOLS`=16, …),
  `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SnapshotLoader.java` (proof the
  node already extracts every current ledger field this ADR needs — `loadProtocolParams`,
  `loadPots` treasury/reserves, mark/set/go stake snapshots, reward update `nesRu`, pool distr,
  reward balances, vote delegations, the VState committee authorisations).

## Context

`bean-index` indexes **chain history** — a rollback-aware, multi-key index over decoded blocks
(ADR-0011). It deliberately does **not** retain **ledger accounting state**: it has no per-epoch
stake distribution, no reward calculation, no epoch-boundary aggregates, no live voting power. That
boundary is on purpose (ADR-0011: a node tracks **state**, the index tracks **history**). The Tier-2
ADR-0011 decision already chose the resolution in principle: **piggyback the ledger state from a
co-located node over LSQ where the node serves it; project indexer-side only for the genuine gap.**

The parity report leaves **22** Koios endpoints unserved because they need this dropped state. They
split cleanly into two classes:

1. **Current-epoch ledger state** — `cli_protocol_params`, `era_summaries`, `pool_stake_snapshot`
   (mark/set/go *is* the three snapshots the ledger holds right now), current `totals`
   (treasury/reserves/reward pot), `committee_info`, `drep_delegators`, the *current*
   `drep_epoch_summary`, the *current* `account_rewards` balance, `pool_invalid_delegators`. **Every
   one lives in the live node process** — `SnapshotLoader` proves the node already decodes each from
   a Conway snapshot and keeps it current by folding blocks — and is reachable over N2C LSQ (several
   tags already encoded in `LsqQueries`).

2. **Deep per-epoch history (a time series)** — `account_reward_history`, `account_stake_history`,
   `epoch_info` (all past epochs), historical `epoch_params`, `pool_history`,
   `pool_delegators_history`, `drep_voting_power_history`, `pool_voting_power_history`,
   `pool_owner_history` (historical stake), `reserve_withdrawals`, `treasury_withdrawals`. The node
   holds **only** mark/set/go (3 snapshots) + the current reward update — **not** epoch 200's
   distribution. This lives in **no bean component**; only an external system of record (db-sync /
   Koios proper) has it, short of recomputing it by replaying settled history.

The decision is therefore not "one source for 22 endpoints" but "which source for *which class*".

## Options

### Option A — persist epoch-boundary snapshots in bean-index
Compute and persist reward / stake-distribution / pool / aggregate state at every boundary, building
a per-epoch time series (db-sync's `epoch_stake`/`reward`/`pool_history` in our off-heap format).
**Storage:** the largest cost by far — ~1.3M credential rows/epoch on mainnet × hundreds of epochs =
tens of GB, monotonically growing; against ADR-0011's minimal-state thesis. **Accuracy:** risks
drift — bean computes byte-exact reward/σ in the *node*; a second indexer-side projection either
re-implements that heavy logic (duplication) or diverges (cf. the #158 σ-undercount class).
**Complexity:** high (boundary engine + reward calculator + past-epoch backfill + cross-boundary
rollback). **Unlocks:** everything, including the deep time series.

### Option B — N2C / Ogmios LocalStateQuery pass-through to the live node
No new persisted state: proxy a read-only LSQ to a co-located node and reshape the reply — the
Ogmios `queryLedgerState/*` bridge already on the Phase-2 roadmap, extended with the reward / stake /
committee methods. **Storage:** zero. **Freshness:** best — always live-tip. **Accuracy:**
authoritative by construction (the node *is* the ledger; no re-derivation). **Complexity:** moderate
(finish the Ogmios wiring + reshape + a conformance golden); couples to node availability (degrades
to "unavailable", never wrong); cannot answer arbitrary past epochs. **Unlocks:** the current-epoch
slice only.

### Option C — declare out-of-Koios-parity, document the boundary
For the irreducible per-epoch time series, state plainly Kalxas does not serve them, classify them in
the manifest as *out-of-substrate by design* (not a TODO backlog item), and point integrators at
db-sync / Koios proper. **Complexity:** lowest. **Unlocks:** nothing — but stops the deep-history set
from masquerading as feasible backlog, which is the product-honest outcome (Kalxas's target is
TapTools-plus market intelligence, not a db-sync replacement).

## Decision

**Split B + C, with A rejected as the default and reserved only as a constrained, gated future
opt-in.**

- **Option B for the current-epoch ledger state** — serve it by a read-only LSQ pass-through to the
  co-located node, realised as the Phase-2 Ogmios `queryLedgerState` bridge extended with the
  reward / live-stake / committee methods. No new persisted state. This is exactly the mechanism
  ADR-0011's Tier-2 already chose.
- **Option C for the deep per-epoch history** — declare the per-epoch time-series endpoints
  out-of-Koios-parity, classify them *out-of-substrate by design*, document db-sync / Koios as the
  system of record. They leave the feasible-backlog count.
- **Option A is rejected as the default** (storage, duplication of the node's byte-exact reward
  engine, drift — all against ADR-0011). It is **reserved** as a narrow, separately-ADR'd future
  opt-in only if a concrete product need for the time series appears, and even then in its cheapest
  form: a **forward-only thin epoch-summary capture** (the bean node already crosses every boundary
  and already computes the reward update + mark/set/go, so appending a small per-epoch summary going
  forward is nearly free; only backfilling all past epochs is expensive).

### Rationale
- **Put the data on its natural surface.** Current ledger state's home is the node's LSQ; copying it
  into the index duplicates the one authoritative computation.
- **Authoritative-by-construction beats a re-derived projection.** bean's reward/σ math is byte-exact
  in the node; B reads that oracle directly. A would maintain a second computation to keep in sync.
- **Honest scorecard.** C stops the deep-history set from inflating the feasible backlog.
- **Smallest delta.** B is the Phase-2 Ogmios wiring already planned plus reshaping; C is a manifest
  classification. Neither adds a storage subsystem.

## Endpoint disposition

| Koios endpoint | Class | Source | Notes |
|---|---|---|---|
| `cli_protocol_params` | current | **B** | `GET_CURRENT_PPARAMS` (tag 3); `SnapshotLoader.loadProtocolParams`. |
| `era_summaries` | current | **B** | Era history / interpreter from the node. |
| `pool_stake_snapshot` | current | **B** | mark/set/go = the 3 live snapshots. Current only. |
| `totals` (current) | current | **B** | treasury / reserves / reward pot from live `AccountState`. History → C. |
| `committee_info` | current | **B** | Current committee membership from live VState. |
| `drep_delegators` | current | **B** | Current vote delegations + stake. |
| `drep_epoch_summary` (current) | current | **B** | Current DRep voting power. Historical → C. |
| `account_rewards` (current balance) | current | **B** | `GET_FILTERED_DELEGATIONS_AND_REWARDS` (tag 10). Full history → C. |
| `pool_invalid_delegators` | current | **B** | Epoch-boundary computation over *current* state. |
| `account_reward_history` | history | **C** | Per-epoch reward series — node holds only current `nesRu`. |
| `account_history` / `account_stake_history` | history | **C** | Active stake per past epoch. |
| `epoch_info` (all epochs) | history | **C** | Per-epoch aggregates across history. |
| historical `epoch_params` | history | **C** | Params at each *past* epoch (current → B). |
| `pool_history` | history | **C** | Per-epoch stake/blocks/reward series. |
| `pool_delegators_history` | history | **C** | Per-epoch delegator/stake series. |
| `drep_voting_power_history` | history | **C** | Per-epoch DRep power series. |
| `pool_voting_power_history` | history | **C** | Per-epoch pool power series. |
| `reserve_withdrawals` / `treasury_withdrawals` | history | **C** | Historical accounting events (a later cert-indexing task may surface some; not this ADR). |

Endpoints with *both* a current and a historical reading are served at the **current** reading via B
and explicitly labelled "current epoch; historical series out of parity" — never silently returning a
partial series as if complete.

## What this unblocks vs defers (KP-7.x)

- **KP-7.1 — resolved by this ADR** (the source-decision Phase 4 was gated behind).
- **KP-7.2 (rewards)** — current `account_rewards` balance via **B**; history → **C**.
- **KP-7.3 (totals/withdrawals)** — current `totals` via **B**; per-epoch + withdrawals history → **C**.
- **KP-7.4 (epoch aggregates)** — current epoch/params via **B** (overlaps KP-5.4/5.5); history → **C**.
- **KP-7.5 (pool history/snapshots)** — `pool_stake_snapshot`/`pool_invalid_delegators` current via **B**; history → **C**.
- **KP-7.6 (governance power/state)** — `committee_info`/`drep_delegators`/current `drep_epoch_summary` via **B**; history → **C**.
- **KP-7.7 (curated/off-chain)** — **out of scope of this ADR.** `pool_groups`, `pool_calidus_keys`,
  `asset_token_registry` (full GitHub registry) are curated off-chain datasets, not ledger
  reward/epoch state; a separate curated-import-vs-out-of-scope decision.
- **Realisation path:** Option B is delivered as **Phase-2 (KP-5.x) Ogmios `queryLedgerState`
  wiring extended** with `rewardAccountSummaries` / `liveStakeDistribution` / `stakePools` /
  `constitutionalCommittee` / `dRepStakeDistribution`, plus reshaping and the conformance golden
  (KP-5.9). No new module, no new store.

## Consequences

- **Node/index stay minimal** — no epoch-boundary store, no second reward engine; ADR-0011 preserved.
- **Current ledger state becomes serveable with zero new persisted state** — the B slice is a
  reshape over LSQ the node already answers; live-tip freshness, authoritative accuracy.
- **B couples to node availability** — when the node is down, B endpoints return "unavailable", never
  stale-or-wrong (acceptable: these are node-bridge queries by nature).
- **The deep-history set is honestly out of parity** — the scorecard's "needs ledger state" bucket
  shrinks to the genuine residue; those endpoints are classified out-of-substrate-by-design, not a
  TODO. Integrators needing the full series are pointed at db-sync / Koios proper.
- **A is not foreclosed** — a cheap forward-only thin per-epoch capture, with opt-in past-epoch
  backfill, under its own follow-up ADR, should the time series ever become an actual product goal.

## Status / next steps

Proposed. On acceptance: (1) extend the Ogmios `queryLedgerState` bridge with the B methods +
reshaping + conformance golden (Phase 2 / KP-5.x); (2) flip the B endpoints in the parity manifest to
served-via-bean-index and ratchet the scorecard floor; (3) reclassify the C endpoints as
out-of-substrate-by-design (not TODO backlog); (4) record the forward-only thin-epoch-capture path as
the gated future option.

<a id="addendum-2026-06-29-disposition-of-the-residual-feasible-backlog"></a>

## Addendum (2026-06-29) — disposition of the residual feasible backlog

Implementation closed the feasible backlog to **0/102**. Two findings refined this ADR's scope:

1. **The N2C LocalStateQuery surface already realises Option B's current-state slice.** bean-index is
   the node `cardano-cli` talks to (M4.3): `LocalStateQueryDispatcher` serves `GetCurrentPParams`
   (→ `cli_protocol_params`, current `epoch_params`), `GetInterpreter` (→ `era_summaries`),
   `GetSystemStart` (→ `genesis` system-start), `GetChainPoint`/`GetChainBlockNo` (→ `tip`),
   `GetCurrentEra`, `GetStakePools` — byte-cross-checked vs a stock cardano-node. The N2C LSQ server is
   therefore a **fifth bean-index parity surface** (added to the manifest as `n2c-lsq`); these
   endpoints are **served today**, no Ogmios-bridge extension required. (The Ogmios `queryLedgerState`
   wiring in KP-5.x remains a nice-to-have second route to the same data, not a prerequisite.)

2. **Six endpoints were out-of-substrate, now IMPLEMENTED (2026-06-29).** Each was chain-derivable in
   principle but needed a **new** index/iterator the substrate lacked. They were scoped in
   [koios-parity-out-of-substrate-increments.md](../plan/koios-parity-out-of-substrate-increments.md)
   and have all landed (increments A–E); the manifest entries are flipped from `feasible: "no"` to
   served:

   | Endpoint(s) | Built (Rich route) |
   |---|---|
   | `address_list`, `account_list` | A **paged distinct-key iterator** over the by-address / by-stake stores (heap-safe streaming on OffHeap), cursor-paged — `GET /addresses`, `/accounts` (increment B). |
   | `account_updates`, `account_update_history` | A **per-account cert-event index** (reg/dereg/deleg) fed by the first `BlockProjector` cert hook — `GET /account/{stake}/updates` (increment C). |
   | `epoch_block_protocols` | The **header protocol version** captured at ingest (both the live-follow N2N source and the from-genesis fold, via `BlockView.header`) + per-epoch aggregation — `GET /epoch/{e}/block-protocols` (increment D). |
   | `tx_outs_epoch` | A **by-slot output index** + epoch→slot range, cursor-paged — `GET /epoch/{e}/tx-outs` (increment E). |

   The epoch→slot map (`EpochSlots`) uses fixed per-network constants, accurate for Shelley+ epochs.
   The optional RocksDb backend sorts `address_list`/`account_list` in memory (the production OffHeap
   path streams). These are documented as-built limitations, not gaps.

Net: of 102 Koios endpoints, **81 served** (Worker ∪ Kupo/Ogmios/UtxoRPC/Rich/N2C-LSQ), the remainder
either out-of-scope by the read-only product boundary (`submittx`, `ogmios` write methods) or
out-of-substrate-by-design (the C deep-history reward-state set). Feasible backlog: **0**.
