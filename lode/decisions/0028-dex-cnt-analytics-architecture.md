---
type: ADR
title: "ADR-0028: DEX/CNT analytics architecture — bean-index authoritative, sentry public"
---

# ADR-0028: DEX/CNT analytics architecture — bean-index authoritative, sentry public

- **Status:** Proposed (design; implementation staged smallest-useful-first,
  [../plan/bean-cnt-dex-analytics.md](../plan/bean-cnt-dex-analytics.md))
- **Date:** 2026-06-25
- **Related:** [ADR-0011](0011-bean-index-component.md) (the rollback-aware index +
  `ChainEventBus` fold seam + serving this builds on), [ADR-0025](0025-sentry-dry-run-validator.md)
  (the sentry capture/dry-run pipeline the public surface extends),
  [ADR-0026](0026-observatory-streaming-transport.md) (the SSE hub the mempool
  overlay rides). Mempool overlay gated on the inbound fix
  ([[sentry-mempool-capture-inbound]]).

## Context

Cardano Native Token (CNT) and DEX analytics — *which* tokens, price, trades,
volume, liquidity/TVL — are derivable **entirely** from data cardano-bean already
captures and folds. Every byte we need (token bundles, datums, redeemers, mint
fields, the full UTxO) is already in `bean-index` and in the sentry's captured
blocks. This is a **decoding + aggregation** problem, **not** a capture problem.

The eUTxO model is what makes this clean. On EVM you reconstruct price/volume from
**event logs + ABI** (you replay execution). On Cardano there are no events — but
none are needed:

- **Price *is* the pool UTxO reserve ratio.** A DEX pool is a single script UTxO
  holding `{tokenA, tokenB, ADA, the pool identity NFT}`; spot price is just the
  ratio of reserves in that UTxO's *value*. Read the value across blocks → a
  price/TVL series, with no execution replay and no logs.
- **Intent *is* the order datum.** A swap is a user-posted order UTxO whose datum
  says "offer X of A, want ≥ Y of B, pay me here"; a batcher consumes the pool + a
  batch of orders → a new pool + payouts. The trade is fully reconstructable from
  the order datums + the pool reserve delta + the batcher outputs.

The trade-off is the **absence of an ABI standard**: each DEX has bespoke pool/order
addresses, a pool-NFT policy, and a datum layout. So the net-new work is a
**per-DEX datum decoder**, and its maintenance across DEX versions is the dominant
ongoing cost.

Two consumers want this data with **different guarantees**: an authoritative
totals engine (whole chain) and a public, multi-vantage dashboard with a real-time
overlay (sampled + mempool). Conflating them — e.g. serving sampled sentry numbers
as totals, or blending confirmed and pending — would be a correctness bug.

## Decision

**1. Where DEX/CNT analytics live — two surfaces, one shared decoding core.**

- **`bean-index` is the AUTHORITATIVE engine.** It holds the full chain + UTxO +
  assets + datums, the `ChainEventBus` fold seam (rollback-aware), and the
  `EntityApi`/Kupo/Ogmios/UtxoRPC serving (ADR-0011). A new
  **`bean-index/.../dex/`** package adds the registry, the per-DEX decoders, a
  rollback-aware `DexPoolTracker` + `DexTradeTracker` folding off the bus, and the
  aggregation (volume/OHLC/TVL). **This is the source of truth for totals.**
- **The sentry pipeline is the PUBLIC, multi-vantage dashboard + the real-time
  mempool overlay** (enricher → ClickHouse → cf-worker → observatory). The
  enricher reuses the same `dex/` decoders to fold captured blocks into
  `dex_*`/`cnt_*` tables; the observatory renders it; the mempool overlay decodes
  pending orders from captured tx bytes. Its numbers are **reconciled against the
  bean-index authoritative numbers** (the index is the oracle for the dashboard).
- The **shared `dex/` decoder package is reused by both** so there is exactly one
  implementation of the per-DEX datum schema. All decoding/aggregation is pure,
  immutable, side-effect-free (per CLAUDE.md); only the trackers hold
  rollback-aware state, behind the existing single-writer ingest lock.

**2. The per-DEX decoder contract — `DexDef`, data-driven registry.** Each DEX is
a `DexDef` plugged into a `DexRegistry`:

```
DexDef = { id, displayName, version, poolAddresses, poolNftPolicy, orderAddresses,
           decodePool(Match, PlutusData) -> Optional<PoolState>,
           decodeOrder(Match, PlutusData) -> Optional<DexOrder>,
           reconstruct swap from (oldPool, newPool, consumedOrders, payouts) -> List<DexTrade> }
```

Pools are identified by `poolNftPolicy` (each pool carries a unique identity NFT)
and/or pool script address; orders by order/batcher address. **One small,
versioned, golden-tested decoder per DEX**, seeded by CV volume (Minswap v1+v2 →
SundaeSwap → WingRiders → …). **Decoder drift across DEX versions is the main
ongoing maintenance cost** — mitigated by keeping each decoder small, versioned,
and golden-tested against real on-chain UTxOs/txs.

**3. The USD-oracle boundary.** Everything on-chain is **ADA/token-denominated**.
Fiat (USD) requires an off-chain ADA/USD feed and is **out of scope**. Optionally,
later, read on-chain **Charli3/Orcfax** price datums as a cross-check (still not a
fiat source of truth — a decoded on-chain oracle value).

**4. Confirmed vs pending — distinct surfaces, never conflated.** The **index**
gives authoritative totals (volume/TVL) over the whole chain. The **sentry mempool
overlay** gives a leading/real-time signal (pending swaps, batcher races,
propagation timing). They are kept as **distinct surfaces** and never blended into
one number. The mempool overlay is **gated on the sentry inbound fix**
([[sentry-mempool-capture-inbound]]) and additionally needs inline datums (CIP-32),
since a datum-hash order only reveals its datum when spent.

## Consequences

- **No new module, no new capture.** The work is decode + aggregate + serve on top
  of `bean-index` and the sentry pipeline; the `ChainEventBus` rollback semantics
  and the existing serving surfaces are reused as-is.
- **Single decoder implementation, two consumers.** The shared `dex/` package
  prevents the index and the enricher from drifting on what a Minswap pool datum
  means — and makes per-DEX maintenance one place to fix.
- **Totals are trustworthy.** Because totals come only from the whole-chain index
  (never the sampled sentry), volume/TVL are complete; the sentry adds
  timing/mempool, not totals.
- **Per-DEX decoder maintenance is the recurring cost** — accepted, and bounded by
  the small/versioned/golden-tested discipline + a data-driven registry.
- **No fiat without an external feed** — a documented, deliberate boundary, not a
  gap to be patched silently.

## Alternatives considered

- **One blended analytics store (index + sentry merged).** Rejected — it would
  conflate authoritative totals with sampled/pending signals, the exact
  correctness hazard this ADR exists to prevent. Distinct surfaces is the point.
- **Sentry/ClickHouse as the source of truth for totals.** Rejected — the sentry
  is multi-vantage and *sampled*; it cannot produce complete whole-chain totals.
  It is the dashboard + mempool overlay; the index is the oracle it reconciles to.
- **A generic/configurable datum decoder instead of per-DEX code.** Tempting given
  the registry, but Cardano has **no ABI standard** — pool/order schemas are
  bespoke per DEX and per version. A real, versioned, golden-tested decoder per
  DEX is the only honest approach; the registry stays data-driven for
  addresses/policies, the schema logic stays in code.
- **Replay execution / simulate scripts to derive trades (EVM-style).** Unnecessary
  on eUTxO — price is the reserve ratio in the pool UTxO value and intent is the
  order datum, so it is a **decoding** problem, not an execution-simulation problem.
- **Include USD pricing now.** Rejected for scope — fiat needs an off-chain
  ADA/USD feed; on-chain Charli3/Orcfax datums are a later cross-check, not a fiat
  source of truth.
