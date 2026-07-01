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
- **No new module dependency creep:** block-detail deliberately uses `network-protocols`'
  `BlockHeader` (not `consensus.PraosHeader`), so bean-index does not gain the crypto-ffi-sodium
  native dep just to decode a header — the deep VRF/opcert header fields stay stubbed.
- **Remaining stubbed (documented in `ScanStubs`):** reward *evolution* + per-epoch *history*
  (account reward history, pool lifetime blocks/rewards) need the reward-update pass (per-pool
  blocks-produced tracking = the block issuer) + per-epoch snapshot retention; `scriptDataHash`, tx
  metadata, block timestamp, DRep stake-weighted voting power, committee membership state.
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
  balances + treasury/reserves evolve like the node. Per-epoch snapshot **retention** for the
  historical pages (account reward history, past-epoch aggregates) remains a follow-up.
