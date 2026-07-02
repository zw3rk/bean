---
type: Research
title: "cardanoscan.io parity — the kalxas cardanoscan-compat surface (block/tx/address/asset/pool/gov)"
---

# cardanoscan.io parity — the kalxas cardanoscan-compat surface

**What / why.** Mirror [cardanoscan.io](https://cardanoscan.io)'s route surface over the
bean-index substrate so **kalxas.com** (web-style paths) and **kalxas.rest** (the documented
`/api/v1` REST API, reverse-proxied) can serve the same block / transaction / address / asset /
pool / governance shapes. This is the cardanoscan analogue of the Koios parity work
([../../reports/2026-06-29-koios-kalxas-parity.md](../../reports/2026-06-29-koios-kalxas-parity.md));
cardanoscan's REST surface (33 ops) is close in coverage to Koios.

**Where.** A dedicated `CardanoscanHttpServer` in `bean-index`
(`bean-index/.../http/CardanoscanHttpServer.java`, default port **1444**) runs alongside the
Rich / Kupo / Ogmios / UtxoRPC servers, sharing the same `QueryIndex` / `BlockStore` /
`LedgerProjection` instances. It emits **cardanoscan's exact JSON field names** via the pure
reshapers in `bean-index/.../http/scan/` (`ScanBlockApi`, `ScanTxApi`, `ScanAddressApi`,
`ScanAssetApi`, …). It is a **separate** server from `RichHttpServer` (whose bean-native field
names have their own consumers). Reads run under `QueryIndex.read` (shared read lock).

**Route shapes.** Two front doors over one reshaper layer: cardanoscan **web paths**
(`/block/:x`, `/transaction/:x`, `/address/:x`, `/token/:x`, …) and the **REST API**
(`/api/v1/block?blockHash=…`, `/api/v1/transaction?hash=…`, …). No `apiKey` is enforced (kalxas
is open). Scaling: the server is a stateless read layer → N replicas per network
(`{net}.idx.kalxas.com`); the Cloudflare Worker (`cloud/sentry-api-cf`) can later front the fleet
purely as an edge cache.

## Stub policy (the "full shape, stubbed" contract)

Every cardanoscan field the indexer does not derive is emitted as **JSON `null`** (never
omitted, so client schemas stay stable) and registered in `ScanStubs` with a reason, exposed at
`GET /api/v1/_meta/stubs`. Two kinds: (a) **ledger epoch/reward state** the indexer deliberately
drops (ADR-0011) — pool live/active stake & saturation & lifetime blocks/rewards, reward-account
balances, network reserves/treasury, epoch aggregates, governance voting power; (b) **fields we
chose not to pull a dep for** — `scriptDataHash` is not modelled on the decoded `Transaction`;
block `timestamp` needs the network genesis system-start + slot-length. (The deep Praos header
crypto — vrf vkey, opcert hot-vkey/kes/sigma, leader/nonce VRF split — was formerly stubbed for
this reason, but is **now served**: bean-index gained a native-free downward `consensus` edge, so
`ScanBlockApi` decodes `consensus.PraosHeader` — task #36 / ADR-0033 revisit trigger.)

## Endpoint map

Legend: **✅ implemented** (route + reshape live) · **🟡 partial** (core present, some fields
stubbed) · **⛔ stubbed** (needs ledger epoch/reward state) · **▫ planned** (data present, route
not written yet).

| cardanoscan resource | REST / web route | bean source | status |
|---|---|---|---|
| Block detail | `/api/v1/block` (blockHash·blockHeight), `/block/latest`; `/block/:x` | `BlockStore` → `BlockView`/`BlockHeader` + body fold; deep header crypto via `consensus.PraosHeader` | ✅ (deep VRF/opcert crypto served #36; timestamp ⛔) |
| Transaction | `/api/v1/transaction?hash`; `/transaction/:x` | `index.tx` → block decode; **inputs resolved via UTxO index**; redeemers from `WitnessSet` | ✅ (scriptDataHash/metadata ⛔; certs/gov summarised) |
| Address | `/api/v1/address/balance`, `/api/v1/utxo/list?paymentAddress`; `/address/:x` | `index.matchesByAddress` fold | ✅ |
| Asset / token | `/api/v1/asset?assetId`; `/token/:x` | `AssetAnalytics` (supply, holders, fingerprint, first mint) | ✅ (CIP-25/68/26 metadata ⛔) |
| Assets by policy | `/api/v1/asset/list/byPolicyId`; `/tokenPolicy/:x` | `index.matchesByPolicy` | ✅ |
| Asset holders | `/api/v1/asset/holders/byAssetId`; `/tokenHolders/:x` | `AssetAnalytics.holders` | ✅ |
| Pool registry | `/api/v1/pool`, `/pool/list`; `/pool/:x` | `LedgerProjection.poolParams`/`poolVrf`/`poolMetadata`/`delegations` | ▫ planned (registry present) |
| Pool stats | `/api/v1/pool/stats` | live/active stake, saturation, lifetime blocks/rewards | ⛔ |
| Reward account / stake key | `/api/v1/rewardAccount`; `/stakeKey/:x` | delegation + registered status present; **stake/rewards** live | ✅ |
| Reward account reward history | `/api/v1/rewardAccount/history`; `/stakeKey/:x/rewards` | per-epoch reward earned from `LedgerAccountingHistory` | ✅ (withdrawal amounts ⛔) |
| DRep / gov action / votes | `/api/v1/governance/*`, `/votes/*`; `/drep/:x`, `/govAction/:x` | `LedgerProjection` proposals/votes/dreps/anchors | 🟡 planned (voting power ⛔) |
| Committee | `/api/v1/governance/committee*`; `/CCHot`, `/CCMember` | anchors present; membership/threshold ⛔ | 🟡 planned |
| Network protocol params | `/api/v1/network/protocolParams` | current pparams | ▫ planned |
| Network state | `/api/v1/network/state` | reserves/treasury/circulating (ada-pots) | ✅ |
| Epoch (current / next) | `/epoch/:x` | active stake + pool count (`set`/`mark`) | ✅ (txCount/time ⛔) |
| Epoch (past / settled) | `/epoch/:x` | retained per-epoch active stake / blocks / fees / rewards | ✅ (txCount/start-end time ⛔) |
| Tx submit | `POST /api/v1/transaction/submit` | existing Ogmios/N2C submit | ▫ planned |

## Implementation status

All reshaper phases are **done** (ADR-0033). Decision to run the ledger accounting in the indexer
(rather than stub epoch/reward/pots) is implemented as a `LedgerAccountingProjection` reusing
`ledger-conway`'s `LedgerState` — so pool live/active stake + saturation, reward balances, network
ada-pots, and per-epoch σ are **real**, not stubbed.

- **Block + transaction** (`/block/:x`, `/transaction/:x`, `/api/v1/block*`, `/api/v1/transaction`):
  done — real Conway decode, resolved inputs, redeemers.
- **Address + asset/token** (`/address`, `/api/v1/address/balance`, `/utxo/list`, `/token`,
  `/api/v1/asset*`, `/tokenPolicy`, `/tokenHolders`): done.
- **Pool + reward-account/stake-key** (`/pool`, `/api/v1/pool*`, `/stakeKey`, `/rewardAccount`):
  done — registry from `LedgerProjection`, live/active stake + saturation + reward balances from the
  accounting projection.
- **Governance + network + epoch** (`/drep`, `/govAction`, `/votes/byAction`, `/network/state`,
  `/network/protocolParams`, `/epoch/:x`): done — proposals/votes/DReps from `GovState`, ada pots +
  epoch σ from the accounting projection.
- **Ledger-accounting engine** (`LedgerAccountingProjection`): done — drives `LedgerState` across the
  fold (seed → apply → tickEpoch at boundaries via `EpochSlots.epochOf` → native rollback).
- **Per-epoch history retention** (`EpochHistory` + `LedgerAccountingHistory`): done — the projection
  captures one settled-epoch snapshot per boundary tick (active stake, `nesBcur` block counts, pots,
  reward deltas) into a bounded store (`--history-epochs`); `/epoch/:x` (past) + the reward-account
  reward-history routes serve it. Retained epochs are settled (`k` < one epoch ⇒ a served snapshot is
  never rolled back; a re-crossing overwrites by epoch key — no journal), so the store is not
  rollback-aware.
- **Parity manifest test** (`CardanoscanParityTest`): done — asserts every route is wired + the stub
  registry is documented.

Wiring the accounting projection into `BeanIndexMain` (snapshot seed via `SnapshotLoader` + bus
subscription + persistence), the reward-update pass, and **per-epoch history retention** for the
historical epoch/reward pages are done. A live differential vs `preview.cardanoscan.io`, per-epoch
`txCount` aggregation, epoch start/end timestamps, and reward *withdrawal* amounts remain follow-ups.
Deploy: [../../runbooks/cardanoscan-surface-deploy.md](../../runbooks/cardanoscan-surface-deploy.md).
Decision record: [ADR-0033](../../decisions/0033-cardanoscan-compat-surface.md).

## Provenance

cardanoscan surface from `docs.cardanoscan.io` (OpenAPI `spec.json`, server
`https://api.cardanoscan.io/api/v1`) + the cardanoscan.io web-app route table. Data availability
from the bean-index `QueryIndex` / `AssetAnalytics` / `LedgerProjection` projections and
[bean-index.md](bean-index.md).
