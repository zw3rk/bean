---
type: ADR
title: "ADR-0033: cardanoscan.io-compatible surface on bean-index, with ledger accounting run in the indexer"
---

# ADR-0033: cardanoscan-compat surface + ledger accounting in the indexer — decision

- **Status:** **Accepted — implemented** (2026-07-01).
- **Date:** 2026-07-01.
- **Grounding:** the [cardanoscan parity map](../research/indexer/cardanoscan-parity.md), the
  [Koios↔Kalxas parity report](../reports/2026-06-29-koios-kalxas-parity.md) (the two-target model
  + the ledger-state gap), and ADR-0011 (`bean-index` tiers).

## Context

kalxas.com / kalxas.rest should serve the same resource surface as **cardanoscan.io** — block,
transaction, address, asset/token, pool, reward-account/stake-key, governance, network, epoch — over
both the human explorer paths (`/block/:x`) and cardanoscan's documented REST API
(`api.cardanoscan.io/api/v1/*`). The bean-index "Rich API" already sits on the full chain index and
already used cardanoscan-*shaped* paths, but with bean-native field names, and it deliberately did
**not** retain the ledger epoch/reward/pots accounting (ADR-0011 scoped that to "piggyback the node's
LSQ"). A cardanoscan mirror needs the *history* the node's live LSQ cannot serve.

## Decision

1. **A dedicated `CardanoscanHttpServer`** (bean-index, default port **1444**) runs alongside the
   Rich/Kupo/Ogmios/UtxoRPC servers on the same transport-neutral seam (`QueryHttpTransport`, Helidon
   default), **sharing** the same `QueryIndex` / `BlockStore` / `LedgerProjection` /
   `LedgerAccountingProjection` instances. It is **separate** from `RichHttpServer` (whose bean-native
   field names have their own consumers) and emits **cardanoscan's exact JSON field names** via pure
   reshapers in `bean-index/.../http/scan/` (`ScanBlockApi`, `ScanTxApi`, `ScanAddressApi`,
   `ScanAssetApi`, `ScanPoolApi`, `ScanAccountApi`, `ScanGovApi`, `ScanNetworkApi`, `ScanEpochApi`).

2. **Both route shapes over one reshaper layer** — cardanoscan web paths (`/block/:x`, `/pool/:x`,
   `/drep/:x`, …) and the REST API (`/api/v1/block?blockHash=…`, …). The REST surface is
   reverse-proxied onto **kalxas.rest**. No `apiKey` is enforced (kalxas is open).

3. **Full shape, stubbed.** Every cardanoscan field the substrate does not derive is emitted as JSON
   `null` (never omitted, for schema stability) and registered in `ScanStubs`, exposed at
   `/api/v1/_meta/stubs`.

4. **Run the ledger accounting in the indexer (reverses the ADR-0011 "piggyback LSQ" choice for these
   fields).** A rollback-aware `LedgerAccountingProjection` drives `ledger-conway`'s `LedgerState` —
   the validating node's byte-exact reward/σ/pots engine — as bean-index folds blocks (mirroring the
   node's `LedgerStateTracker`, but in bean-index, which cannot depend on `node-app`). This is
   **reuse, not rebuild**: `applyTransaction`/`applyStakeCerts`/`accrueFees` per block, `tickEpoch` at
   each epoch boundary (detected via `EpochSlots.epochOf`), and rollback delegated to `LedgerState`'s
   native journal. It makes pool live/active stake + saturation, reward-account balances, network
   reserves/treasury/circulating supply, and per-epoch σ **real** rather than stubbed.

## Consequences

- **Scaling:** the server is a stateless read layer → N replicas per network
  (`{net}.idx.kalxas.com`); the Cloudflare Worker (`cloud/sentry-api-cf`) can front the fleet later
  purely as an edge cache. Reads run under `QueryIndex.read` (a shared read lock).
- **No new module dependency creep:** block-detail originally used `network-protocols`' `BlockHeader`
  (not `consensus.PraosHeader`) to avoid dragging the crypto-ffi-sodium native dep into the read-only
  indexer, so the deep VRF/opcert header fields were stubbed. **Update (2026-07-02):** the revisit
  trigger below fired — bean-index gained a *downward, native-free* `consensus` edge (W1b), so
  `ScanBlockApi` now decodes `consensus.PraosHeader` and **serves** the deep header crypto (`vrfVKey`,
  opcert `hotVKey`/`kesPeriod`/`sigma`, the `leaderVrf`/`nonceVrf` split). No native dep was added:
  the header decode is pure CBOR and the leader/nonce naturals are pure Blake2b (`LeaderElection`,
  `Nonce`). See the resolution note below.
- **Per-epoch history retention — implemented (follow-up landed).** A bounded `LedgerAccountingHistory`
  (keyed by epoch, last-write-wins; two bounds — `--history-epochs` for the cheap pool-scale
  aggregates, `--history-reward-epochs` for the heavy delegator-scale reward deltas) is captured by
  `LedgerAccountingProjection` at
  each boundary tick — the completed epoch's `set` active stake, per-pool `nesBcur` block counts, pots
  and reward deltas. It backs the cardanoscan HISTORICAL pages: `/epoch/:x` for a **past (settled)**
  epoch now serves real active stake / pool count / block count / fees / rewards (current & next stay
  live), and `/api/v1/rewardAccount/history` + `/stakeKey/:x/rewards` serve an account's per-epoch
  reward-earned history. Retained epochs need **no rollback awareness**: under Praos a rollback is
  bounded by `k` < one epoch of blocks, so reverting a boundary drops the epoch back to *current*
  (served live) and a re-crossing overwrites the entry — a served (epoch < current) snapshot is always
  chain-consistent.
- **Remaining stubbed (documented in `ScanStubs`):** pool *lifetime* blocks/rewards (pool-stats scope);
  per-epoch `txCount` (needs per-epoch tx aggregation) + epoch start/end time (needs genesis
  system-start + slot-length); reward-account *withdrawal* amounts (no withdrawal index — the reward
  *earned* history is now served); `scriptDataHash`, tx metadata, block timestamp, DRep stake-weighted
  voting power, committee membership state.
- The accounting projection is seeded from the Conway snapshot (`SnapshotLoader` → `LedgerState.seedX`,
  the `FullNodeMain` recipe) and folds the post-snapshot tail via the `ChainEventBus`, exactly like
  `LedgerProjection`.
- **Persistence = re-seed, not serialize.** The snapshot IS the accounting projection's durable
  source — on every start it re-seeds from the snapshot and re-folds the tail (`wireAccountingProjection`).
  Persisting the live `LedgerState` into `ProjectionBundleStore` was **rejected**: `LedgerState` has no
  CBOR serializer, and building one would duplicate the node's snapshot mechanism for zero correctness
  gain. Exact for the in-memory snapshot backend; for a persisted (RocksDB) backend whose index tip is
  ahead of the snapshot, a startup catch-up fold from the snapshot to the persisted tip is the
  follow-up.
- **Reward evolution:** the block issuer is captured by the conway decoder (`IngestBlock.issuerPoolId`,
  back-compat) → `LedgerState.recordBlock` per fold; at each epoch boundary the projection applies the
  computed reward update (`computeRewardUpdate`, 1/f = 20 + the Shelley epoch length) so reward
  balances + treasury/reserves evolve like the node — and, in the same boundary loop, retains the
  completed epoch's `EpochHistory` snapshot + per-credential reward deltas in `LedgerAccountingHistory`
  (the per-epoch retention above), backing the historical epoch/reward pages.

### Deep Praos header-crypto stubs — recorded decision + revisit trigger (2026-07-01)

The block-detail reshaper deliberately null-stubs a cluster of **deep Praos header** fields —
`block.operationalCert.kesPeriod` and `block.operationalCert.sigma` (the opcert's KES period and KES
signature), `block.vrfVKey` (the block-VRF verification key), and the cardanoscan
`leaderVrf`/`nonceVrf` split (cardanoscan reports the leader value and the nonce contribution as two
`{natural, cert}` objects, whereas Praos derives *both* from the single certified VRF output) — plus
`transaction.scriptDataHash`, `transaction.metadata`, and `block.timestamp`. All are registered in
`ScanStubs` and exposed at `/api/v1/_meta/stubs`; `make scan-diff` reads that registry live and
therefore **never counts a stubbed field as a differential miss** against cardanoscan.io.

- **Why they are stubbed — the dependency tradeoff.** The header fields above live on
  `consensus.PraosHeader` (the KES signature, the opcert body, the VRF vkey, the certified VRF proof).
  Decoding them into bean-index would require a **`bean-index → consensus` dependency**, and today
  `consensus`/its VRF+KES verification pulls the **`crypto-ffi-sodium` native libs** (libsodium-vrf,
  blst). ADR-0033 deliberately keeps the **read-only indexer native-free** by decoding block headers
  through `network-protocols.BlockHeader` instead — which exposes the block producer's issuer-vkey
  hash, the certified `vrfOutput`, the body size/protocol version, and the **opcert counter** (served
  as `sequenceNumber`), but *not* the deeper KES/VRF-vkey material. `scriptDataHash` is not modelled
  on the decoded `Transaction` (it would need a re-parse of the body CBOR); `block.timestamp` /
  `transaction.timestamp` need the network genesis **system-start + slot-length**, which is not wired
  into bean-index (cross-reference the genesis-parameters work, task **#21** — the same input unblocks
  the epoch `startTime`/`endTime` and per-slot wall-clock fields).

- **Decision (superseded 2026-07-02): keep them stubbed by default** *until the consensus edge lands*.
  Dragging the native crypto dep (or a body-CBOR re-parse, or genesis wiring) into the indexer purely
  to surface these presentational header fields was not worth the cost against the ADR-0033
  native-free-read-layer goal while bean-index had no `consensus` edge.

- **Revisit trigger (cheap follow-on) — FIRED.** Workstream A (**#15 / W1b**) added the
  `bean-index → consensus` edge (rank 5 < bean-index rank 6, dep-direction gate green). That made the
  `consensus.PraosHeader` header fields — opcert KES period/sigma + hot vkey, VRF vkey, and the
  leader/nonce VRF values — reachable **without any new native dependency**: `PraosHeader.decode` is
  pure CBOR, and the leader/nonce naturals are pure Blake2b (`LeaderElection.leaderValue` /
  `Nonce.fromVrfOutput`) — the native-access gate stays green.

- **Resolution (task #36, 2026-07-02).** `ScanBlockApi` now decodes the raw Conway header CBOR via
  `consensus.PraosHeader` and serves `block.vrfVKey`, `block.operationalCert.hotVKey`/`kesPeriod`/
  `sigma`, and the `block.leaderVrf`/`nonceVrf` split; the six corresponding `ScanStubs` entries were
  dropped. Praos carries a **single** certified VRF, so `leaderVrf`/`nonceVrf` are emitted as
  cardanoscan's `{natural, cert}` objects that **share** that one proof as `cert` and differ only in
  the `natural` — the `"L"`-domain leader value and the `"N"`-domain nonce contribution. An
  absent/undecodable header (a synthetic header, a non-Praos era) falls back to null. **Still stubbed
  (separate blockers, unchanged):** `transaction.scriptDataHash` (not modelled on the decoded
  `Transaction`) and the genesis-derived `block.timestamp`/epoch times (need the network system-start
  + slot-length). `make scan-diff` reads the (now-shrunk) `ScanStubs` registry live and confirms the
  newly-served header fields against cardanoscan.io.
