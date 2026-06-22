---
type: Research
title: "DEX/NFT adapters — detection + a descriptor DSL (vs always-native)"
---

# DEX/NFT adapters — can they be data-driven?

**Question (from the bean-index roadmap's "perpetual" item):** new DEX/NFT protocols keep appearing;
must each get a hand-written Java adapter forever, or can we (a) *detect* unknown protocols and (b)
make adapters *data-driven* via a DSL / descriptor + scripts?

**Short answer:** a descriptor DSL can make the **common AMM case** (the majority of DEX pools)
data-driven and adds *automatic discovery* of unknown pools — substantially more dynamic. But it does
**not** eliminate native support: a long tail (NFT marketplaces, exotic mechanics, anything needing
the whole-tx context) is genuinely computational. The right shape is a **hybrid**: a descriptor DSL
for the declarative majority + the existing native `PoolAdapter` escape hatch + a detection feed. The
codebase is already ~60% of the way there.

## What exists today

- `PoolAdapter` — `protocol()`, `isPool(Match)` (detection), `decode(Match) → Optional<DexPool>`.
- `AdapterRegistry` — `register(adapter)` + `price(utxo)` / `pools(candidates)` dispatch; "new
  protocols are added by registering their adapter — the index core is unchanged".
- `ConstantProductAdapter` — the generic *reserves-in-value* CPMM shape most ADA/token pools follow.
- Per-protocol adapters (`MinswapV2Adapter`, `SundaeSwapV3Adapter`) and `NftMarketplace`
  (+ a `ListingDecoder` SPI).

So a **detection registry** and a **generic shape** already exist; the per-protocol code is the
variation on top.

## The spectrum — what's declarative vs what needs native (from the real adapters)

| Adapter | Detection | Reserves / payout | Declarative? |
|---|---|---|---|
| `ConstantProductAdapter` | script address ∈ set + holds the token | `ada = coin − padding`, `token = qty(token)` | **Yes** — `{addresses, token, padding}` |
| `MinswapV2Adapter` | address + holds auth-NFT (`policy f5808c…`, name `MSP`) + inline datum | `reserveA = datum.field[4]`, `reserveB = datum.field[5]`, assets = `field[1]/[2]` | **Yes** — Constr field-path map + an identifying-NFT detector |
| `SundaeSwapV3Adapter` | address + auth-NFT + inline datum | `ada = coin − datum.field[7]` (protocol fees), `token = qty` | **Almost** — needs a tiny arithmetic expr (`value.lovelace − datum.field[n]`) |
| `NftMarketplace` (jpg.store V3) | marketplace script address + collection policy | floor = min over **listings** of `Σ payouts` where `payouts = list of Constr(0,[addr, lovelace])`; sale-vs-cancel / double-satisfaction | **No** — variable-length list aggregation + per-market datum + **tx-context** |

The dividing line is sharp:

- **Declarative** = a *single UTxO* decoded into reserves via (script-hash/address detection) +
  (an identifying asset) + (reserves read from the **value** and/or **datum field paths**, with at
  most simple arithmetic for fees). This covers standard constant-product AMMs — the bulk of DEX TVL.
- **Native** = anything that needs **list/variable aggregation** (sum a payouts list), **branching /
  versioned datums**, **non-AMM math** (order books, concentrated liquidity), or the **whole
  transaction** (inputs+outputs+redeemers — sale/cancel classification, double-satisfaction). NFT
  marketplaces and exotic DEXs live here.

## Proposal — a hybrid: descriptor DSL + native escape hatch + discovery

### 1. A pool-descriptor DSL (covers the AMM majority)

A declarative descriptor compiles, at load time, to a `PoolAdapter` — no Java for a standard AMM:

```yaml
protocol: minswap-v2
detect:
  addresses: [addr1w9...]            # or scriptHashes: [...]
  identifyingAsset: { policy: f5808c…96b4c, name: "MSP" }   # auth-NFT (anti-spoof)
  requireInlineDatum: true
reserves:                            # expressions over `value.lovelace`, `value[asset]`, `datum.field[n]`
  adaLeg:   "datum.field[4]"         # Minswap: reserves in datum
  tokenLeg: "datum.field[5]"
  assetA:   "datum.field[1]"         # Constr(0,[policy,name]); empty/empty = ADA
  assetB:   "datum.field[2]"
# SundaeSwap-style value reserves with a fee:  adaLeg: "value.lovelace - datum.field[7]"
```

The expression grammar is tiny — field references (`value.lovelace`, `value[asset]`,
`datum.field[n]`, nested `datum.field[n].field[m]`) + `+ - * /` + integer constants — enough for
value-reserves, datum-reserves, and fee subtraction. Adding/patching a standard AMM becomes a
descriptor edit (hot-loadable), not a release.

### 2. A detection + **discovery** feed

The `AdapterRegistry` becomes descriptor-loaded, and we add a *discovery* pass: scan unspent matches
for **pool-shaped UTxOs** — ≥2 distinct assets where one looks like an LP/identity NFT (qty 1) sitting
at a script address that **no descriptor matches** — and emit them as `candidate-unknown-dex` events
(script hash + sample UTxO). This **detects new protocols from chain data** instead of waiting for
someone to notice, and tells you exactly what to write a descriptor (or native adapter) for. (We can
*detect* them; whether we can *price* them still needs the descriptor/adapter.)

### 3. The native `PoolAdapter` / `ListingDecoder` escape hatch (unchanged)

For the non-declarative tail — NFT marketplaces (payout-list aggregation, sale/cancel,
double-satisfaction), order-book DEXs, concentrated-liquidity, branching/versioned datums, anything
tx-context-wide — keep writing a Java `PoolAdapter` / `ListingDecoder`. A descriptor can still handle
their *detection* (so discovery + routing is uniform) while delegating *decode* to native.

## Conclusion

- **Detect unknown protocols?** Yes — a script-hash/identity-asset registry + a pool-shape discovery
  pass surfaces them automatically.
- **A DSL for adapters?** Yes for the **declarative majority** (constant-product AMMs: value/datum
  reserves + simple fee math) — those become descriptors, not Java, and hot-loadable.
- **Will we always need native?** Yes, for the **long tail** — list-aggregating, branching, or
  tx-context logic (NFT marketplaces, exotic DEX mechanics) is genuinely computational; a DSL that
  expressed all of it would just be a programming language.

Net: a hybrid is **more dynamic** (data-driven AMMs + automatic discovery) without pretending the
exotic cases away. **Recommended next steps** (the registry + generic CPMM adapter already exist):
(1) a descriptor schema + the small reserves-expression compiler → `PoolAdapter`; (2) descriptor-load
the `AdapterRegistry`; (3) the pool-shape discovery feed. If we commit to building it, promote this to
an ADR.
