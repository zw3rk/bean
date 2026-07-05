---
type: Plan
title: "Koios parity roadmap — bring Kalxas to full Koios API coverage"
---

# Koios parity roadmap — bring Kalxas to full Koios API coverage

**Status:** As-built roadmap plus historical task record; derived from the
[Koios↔Kalxas coverage gap analysis](../reports/2026-06-29-koios-kalxas-parity.md) and the
machine-checkable manifest `cloud/sentry-api-cf/test/koios-parity*.ts`.

**Date:** 2026-06-29

## Implementation status (updated 2026-06-29)

Combined stack coverage **47 → 81 / 102**; true feasible backlog **33 → 0** (cleared). The six
out-of-substrate endpoints (`address_list`, `account_list`, `account_updates`,
`account_update_history`, `epoch_block_protocols`, `tx_outs_epoch`) are now **implemented** —
increments A–E in
[koios-parity-out-of-substrate-increments.md](koios-parity-out-of-substrate-increments.md). Every
Koios endpoint the substrate can serve is served; the remainder are out-of-scope (read-only product
boundary) or out-of-substrate-by-design (the C deep-history reward-state set —
[ADR-0031 addendum](../decisions/0031-koios-parity-ledger-reward-state.md#addendum-2026-06-29-disposition-of-the-residual-feasible-backlog)).
Landed (all with +/- and regression tests; `make koios-parity` ratchets the floor each time):

- ✅ **WS-1 Pool registry** — Rich `/pools`, `/pool/{id}[/delegators|/updates]`, `/pools/retired`
  (`LedgerEntityApi` over `LedgerProjection`). 7 endpoints.
- ✅ **WS-2 Governance** — Rich `/gov/proposals|votes|dreps[/{id}[/votes]]|committee/votes|pool-votes`.
  12 endpoints.
- ✅ **WS-3 Asset mint history** — `assetMintHistory` indexed across all four backends (InMemory /
  OffHeap / LayeredLsm / RocksDb); Rich `/asset/{id}/history`, `/policy/{id}/mints`. 2 endpoints.
- ✅ **WS-4 Tx metadata labels** — `forEachMetadata` + `Cip25.labels`; Rich `/tx/metalabels`,
  `/tx/by-metalabel/{label}`. 2 endpoints.
- ✅ **Phase 4 / Phase 5 decisions** — [ADR-0031](../decisions/0031-koios-parity-ledger-reward-state.md)
  (LSQ pass-through for current ledger state, out-of-parity for deep history) +
  [ADR-0032](../decisions/0032-koios-shape-compat-facade.md) (Koios field names on Rich routes,
  decline a drop-in facade).

**Residual backlog — RESOLVED (0 remaining):**

| Endpoint(s) | Resolution |
|---|---|
| `cli_protocol_params`, `era_summaries`, `epoch_params` (current), `genesis` (system-start) | **SERVED** — bean-index's **N2C LocalStateQuery** server (the cardano-cli surface, M4.3) already answers `GetCurrentPParams` / `GetInterpreter` / `GetSystemStart`, byte-cross-checked vs a stock node. Credited in the manifest as the 5th surface `n2c-lsq`. No new code. |
| `address_list`, `account_list` | **SERVED/PARTIAL** — paged Rich `/addresses` and `/accounts` via the distinct-key iterator and `Page` helper. |
| `account_updates`, `account_update_history` | **SERVED/PARTIAL** — Rich `/account/{stake}/updates` backed by the account cert-event index. |
| `epoch_block_protocols` | **SERVED/PARTIAL** — Rich `/epoch/{e}/block-protocols` backed by header protocol-version capture and epoch slot mapping. |
| `tx_outs_epoch` | **SERVED/PARTIAL** — Rich `/epoch/{e}/tx-outs` backed by the by-slot output index and cursor paging. |

The out-of-substrate set is recorded formally in the
[ADR-0031 addendum](../decisions/0031-koios-parity-ledger-reward-state.md#addendum-2026-06-29-disposition-of-the-residual-feasible-backlog),
and reconciled as implemented in
[koios-parity-out-of-substrate-increments.md](koios-parity-out-of-substrate-increments.md). The
remaining open roadmap items are Phase 4 reward/epoch-boundary state and Phase 5 optional
Koios-shape compatibility, not these six endpoints.

## Goal

Make the Kalxas **stack** answer the full public Koios REST surface (102 endpoints, OpenAPI v1.4.0),
to the extent it is in-scope and feasible. "Stack" = the Cloudflare **Worker**
(`sentry-api.kalxas.com`) **∪** the **bean-index** interop servers (Kupo / Ogmios / UtxoRPC / Rich).
Parity is measured by `make koios-parity`; every task below should move the combined scorecard up and
flip a manifest entry from gap → served.

Starting point (2026-06-29): **47/102 served** by the stack (19 Worker, +28 bean-index), **33** feasible
endpoints unserved, **22** need ledger epoch/reward state, **2** out of scope.

## Principles (read before adding any endpoint)

1. **Don't duplicate a surface.** If a bean-index server already serves a Koios endpoint, do **not**
   re-route it through the Worker. Record coverage in `bean-index-parity-manifest.ts`; the Worker is
   only for the ClickHouse-backed market/observatory data.
2. **Put each family on its natural surface.**
   - UTxO / datum / script / asset-holders / metadata → **Kupo** `/matches`,`/datums`,`/scripts`,`/metadata`.
   - Entity views (address / asset / policy / tx / handle) → **Rich** HTTP.
   - Chain state (tip / params / pools / era / genesis / epoch) → **Ogmios** `queryLedgerState`/`queryNetwork`.
   - Point UTxO / block streaming / by-predicate search → **UtxoRPC**.
   - Pool registry + governance entity routes → **Rich** (new `/pool/*`, `/gov/*`) — they read
     `LedgerProjection`, which the node already maintains.
3. **Read-only product boundary stays.** `submitTransaction`/`evaluateTransaction`/`/submittx` are node
   write/eval ops; they live on the node (Ogmios/UtxoRPC) and must **never** appear on the Worker
   market API. `/ogmios` passthrough is the Ogmios server itself, not a Worker route.
4. **Every endpoint = TDD.** Positive (real on-chain vector) + negative (malformed input, absent
   entity, wrong network) tests **before** the route. Then flip the parity manifest and the scorecard
   floor ratchets up.
5. **Cross-check against a Koios oracle** for high-value shapes (`make koios-parity-live` with
   `KOIOS_BASE=`), but prefer **synthetic ground truth** where the answer is hand-computable (per the
   project's "synthetic ground truth" rule) — reserve the live Koios diff for byte-shape confirmation.

## Definition of done (historical endpoint task template)

- Route served on its natural surface; param validation + error shapes covered.
- Positive + negative tests in the owning module (`bean-index` Java for Kupo/Ogmios/UtxoRPC/Rich;
  `cloud/sentry-api-cf` node:test for the Worker).
- Manifest updated: Worker entry flipped to covered/partial **or** a `BEAN_INDEX_COVERAGE` mapping
  added -> `make koios-parity` green, floor bumped.
- Live smoke passes (`make koios-parity-bean-index-live` for a node surface, `koios-parity-live`
  for the Worker).
- lode updated if a new ledger projection / ADR was needed.

---

## Phase 1 — Data-in-hand routes (no new ledger state) — **highest leverage**

Everything here reads data the node/index **already** holds; the only work is a serving route + tests.
Target: close the bulk of the 33-endpoint true backlog.

### WS-1 Pool registry (Rich `/pool/*`; data in `LedgerProjection` + `pool_dim`)

Source: `LedgerProjection.poolParams()/poolVrfs()/poolMetadata()/poolAnchors()`, `pool_dim` (ClickHouse),
`PoolDimFeed`. Live stake/rewards are **out** (Phase 4).

- [x] **KP-1.1** `pool_info` → Rich `POST/GET /pool/{bech32}` (or `/pools` batch): pledge, fixed_cost,
      margin, reward_account, owners, relays, vrf_key_hash, metadata url+hash, retire epoch, active flag.
- [x] **KP-1.2** `pool_list` (upgrade from Worker partial) → Rich `/pools`: all registered pools, not
      just recent block-producers. Decide Rich vs keep Worker `/v1/pools` as the block-producer view.
- [x] **KP-1.3** `pool_relays` → Rich `/pool/{bech32}/relays` (or field of `/pool/{id}`).
- [x] **KP-1.4** `pool_updates` → Rich `/pool/{bech32}/updates`: registration/update certs over time
      (`pool_dim.valid_from_epoch` history; needs retaining update events — confirm `LedgerProjection`
      keeps the cert stream or add an append log).
- [x] **KP-1.5** `pool_registrations` (per epoch) + **KP-1.6** `pool_retirements` (per epoch) → Rich
      `/pool/registrations?epoch=`, `/pool/retirements?epoch=` from the indexed pool certs.
- [x] **KP-1.7** `pool_delegators` → Rich `/pool/{bech32}/delegators`: reverse index over
      `LedgerProjection.delegations()` (credential→pool). Live stake amount is Phase 4; ship the
      delegator set first, label stake as "unknown/needs-ledger-state".
- [x] **KP-1.8** `pool_owner_history` → Rich `/pool/{bech32}/owners` (current owners; historical stake = Phase 4).
- [x] **KP-1.9** `pool_metadata` (full on+off-chain) → Rich `/pool/{bech32}/metadata` from the verified
      `metadata_anchor` archive (Worker `/v1/pools` already surfaces ticker/name).

### WS-2 Governance raw surface (Rich `/gov/*`; data in `LedgerProjection.governance()`)

Source: `LedgerProjection.governance().tabledProposals()/votes()`, `dreps()`, `drepAnchors()`,
`proposalAnchors()/constitutionAnchors()/voteAnchors()`. Stake-weighted power is **out** (Phase 4).

- [x] **KP-2.1** `proposal_list` → Rich `/gov/proposals`: tabled proposal procedures (deposit, action,
      anchor url+hash, return-addr).
- [x] **KP-2.2** `proposal_votes` → Rich `/gov/proposals/{id}/votes`; **KP-2.3** `vote_list` → Rich
      `/gov/votes`: raw votes (voter, vote, anchor) from GovState.
- [x] **KP-2.4** `proposal_voting_summary` → Rich `/gov/proposals/{id}/summary`: yes/no/abstain **counts**
      (stake-weighted power deferred to Phase 4; label clearly).
- [x] **KP-2.5** `voter_proposal_list` → Rich `/gov/voters/{id}/proposals`.
- [x] **KP-2.6** `drep_list` → Rich `/gov/dreps`: registered DRep set; **KP-2.7** `drep_info` →
      `/gov/dreps/{id}` (registration + anchor); **KP-2.8** `drep_metadata` → `/gov/dreps/{id}/metadata`
      (from `drepAnchors()` archive); **KP-2.9** `drep_updates` → `/gov/dreps/{id}/updates`;
      **KP-2.10** `drep_votes` → `/gov/dreps/{id}/votes`.
- [x] **KP-2.11** `committee_votes` → Rich `/gov/committee/votes` (CC-hot votes from GovState; member
      identity mapping is best-effort, label confidence). `committee_info` stays Phase 4 (membership not tracked).
- [x] **KP-2.12** `pool_votes` → Rich `/gov/pools/{bech32}/votes` (SPO votes from GovState).

### WS-3 Asset mint history (Rich/Kupo; data in indexed `ApplyMint`)

- [x] **KP-3.1** `asset_history` → Rich `/asset/{policy.name}/history`: mint/burn events from the
      indexed `ApplyMint` mutations (slot, tx, quantity ±).
- [x] **KP-3.2** `policy_asset_mints` → Rich `/policy/{id}/mints`: per-asset mint/burn counts under a policy.

### WS-4 Tx metadata by label (Rich/Kupo; data in indexed metadata)

- [x] **KP-4.1** `tx_metadata` (by **tx hash**) → Rich `/transaction/{txid}/metadata` (Kupo already
      serves by-slot; add by-txid via the tx-location index).
- [x] **KP-4.2** `tx_metalabels` → Rich `/tx/metalabels`: distinct metadata labels seen.
- [x] **KP-4.3** `tx_by_metalabel` → Rich `/tx/by-metalabel/{label}`: reverse label→tx hashes.

---

## Phase 2 — Extend the Ogmios bridge with `queryLedgerState` (data the node has, method not wired)

bean-index is a full node with live ledger state, but its Ogmios bridge currently implements only
`queryNetwork/tip`, `queryLedgerState/utxo`, `submitTransaction`, `findIntersection`/`nextBlock`.
Wiring the remaining standard `queryLedgerState`/`queryNetwork` methods to the existing ledger state
unlocks the whole Network/Epoch/Pool-list cluster **on the standard Ogmios surface** (so Koios's
`/ogmios` passthrough also gains them) and is byte-checkable against a real Ogmios.

- [x] **KP-5.1** `queryNetwork/genesisConfiguration` → Koios `/genesis` via N2C LSQ manifest credit.
- [x] **KP-5.2** `queryNetwork/startTime` + `queryNetwork/blockHeight` via N2C LSQ manifest credit.
- [x] **KP-5.3** `queryLedgerState/eraSummaries` → Koios `/era_summaries` via N2C LSQ manifest credit.
- [x] **KP-5.4** `queryLedgerState/epoch` current-state slice via N2C LSQ manifest credit.
- [x] **KP-5.5** `queryLedgerState/protocolParameters` → Koios `/cli_protocol_params` + `/epoch_params`
      (current). Also lets the Worker stop being the only protocol-params path.
- [x] **KP-5.6** `queryLedgerState/stakePools` → Koios `/pool_list` (full, authoritative) via N2C LSQ manifest credit.
- [ ] **KP-5.7** `queryLedgerState/liveStakeDistribution` → feeds stake-weighting for Phase-1 governance/pool
      summaries and `/pool_stake_snapshot`-adjacent views (mark live vs snapshot).
- [ ] **KP-5.8** `queryLedgerState/proposedProtocolParameters` → Koios `/param_updates` (partial).
- [ ] **KP-5.9** Conformance: extend `OgmiosConformanceTest` with these methods vs a real Ogmios golden set.

---

## Phase 3 — Enumeration + paging

These are feasible but unbounded; they need a **cursor/paging contract** first (design once, reuse).

- [x] **KP-6.1** Define a paging contract (PostgREST-style `limit`/`offset` + `Range`, or a cursor) used by
      all list endpoints; add to the manifest's expectations.
- [x] **KP-6.2** `address_list` → paged enumeration of used addresses (by-address index scan).
- [x] **KP-6.3** `account_list` → paged stake addresses with activity (delegations + by-stake index).
- [ ] **KP-6.4** `asset_list` (full, not just top-N) → paged policy+name list from `mintedAssets()`.
- [ ] **KP-6.5** `account_info`/`account_info_cached` → Rich `/account/{stake}`: delegation + controlled
      balance + assets (rewards = Phase 4; label).
- [x] **KP-6.6** `account_updates`/`account_update_history` → reg/dereg/deleg events from indexed certs
      (withdrawals = Phase 4).
- [x] **KP-6.7** `tx_outs_epoch` → paged outputs in an epoch.

---

## Phase 4 — Ledger epoch-boundary / reward state (needs an ADR + new state)

These 22 endpoints need reward/epoch-boundary/stake-distribution state the index deliberately drops
([ADR-0011](../decisions/0011-bean-index-component.md)). They are **not routing gaps** — they need a
data-source decision **first**.

- [ ] **KP-7.1** **ADR**: choose the source — (a) persist epoch-boundary snapshots in bean-index, or
      (b) an Ogmios/LSQ passthrough to the node's live ledger state, or (c) declare these out-of-parity.
      Record trade-offs (storage vs liveness vs accuracy).
- [ ] **KP-7.2** Rewards: `account_rewards`/`account_reward_history` (+ `account_history`/
      `account_stake_history`) — per the ADR.
- [ ] **KP-7.3** Totals/withdrawals: `totals`, `reserve_withdrawals`, `treasury_withdrawals`.
- [ ] **KP-7.4** Epoch aggregates: `epoch_info`, historical `epoch_params`, `epoch_block_protocols`.
- [ ] **KP-7.5** Pool history/snapshots: `pool_history`, `pool_stake_snapshot`,
      `pool_delegators_history`, `pool_invalid_delegators`, `pool_owner_history` (historical stake).
- [ ] **KP-7.6** Governance power/state: `drep_voting_power_history`, `drep_epoch_summary`,
      `drep_delegators`, `pool_voting_power_history`, `committee_info`, `drep_history`.
- [ ] **KP-7.7** Curated/off-chain: `pool_groups`, `pool_calidus_keys`, `asset_token_registry` (full
      GitHub registry) — decide curated-import vs out-of-scope.

---

## Phase 5 — Koios-shape compatibility (decision-gated, optional)

If the goal is **drop-in** Koios compatibility (not just "the data exists somewhere"):

- [ ] **KP-8.1** Decide: do we ship a `/koios/*` facade that returns **byte-compatible Koios JSON** and
      accepts PostgREST query semantics (`select=`, `col=op.val`, `order=`, `Range`)? Or is per-surface
      coverage (Kupo/Ogmios/UtxoRPC/Rich shapes) sufficient? (ADR.)
- [ ] **KP-8.2** If yes: a thin translation layer (Worker or a new gateway) mapping Koios paths → the
      owning surface and reshaping responses; add Koios golden-response fixtures.
- [ ] **KP-8.3** Per-endpoint Koios golden vectors (capture from a live Koios, pin, diff in CI via
      `koios-parity-live KOIOS_BASE=`).

---

## Out of scope (kept, by the product boundary)

- `submittx`, Ogmios `submitTransaction`/`evaluateTransaction` on the **Worker** market API. (The node
  serves them; the market API must not.)
- Anything requiring custody / signing / tx construction.

## Verification & tracking

- `make koios-parity` — the offline scorecard; the regression floors ratchet up as tasks land.
- `make koios-parity-live KALXAS_BASE= [KOIOS_BASE=]` — deployed Worker smoke + Koios oracle anchor.
- `make koios-parity-bean-index-live KUPO_BASE=…` — deployed bean-index surfaces smoke.
- The checked KP items above are landed/as-built. The unchecked KP-7/KP-8 items remain the active
  forward backlog; unchecked KP-5.7/KP-5.8/KP-5.9 and KP-6.4/KP-6.5 are intentionally not closed by
  the 2026-06-29 implementation claim.

## Suggested execution order

1. **DONE:** WS-1 + WS-2 (pool registry + governance) — biggest data-in-hand cluster; data already in
   `LedgerProjection`, just unrouted.
2. **DONE:** WS-3 + WS-4 (mint history + tx metadata) — small, pure.
3. **PARTIAL/DONE via N2C LSQ current-state slice:** Phase 2 (Ogmios `queryLedgerState`) — unlocks Network/Epoch/pool-list on a standard surface and
   is the prerequisite for stake-weighted governance/pool views.
4. **DONE for A/B/C/D/E:** Phase 3 paging + the six out-of-substrate endpoints.
5. **OPEN:** Phase 4 (ADR-gated reward/epoch state).
6. **OPEN/OPTIONAL:** Phase 5 (Koios-shape facade) only if drop-in compatibility is an actual product goal.
