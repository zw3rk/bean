---
type: ADR
title: "ADR-0011: `bean-index` — a tiered, rollback-aware indexer (CNT, explorer, DeFi, gRPC/Kupo/Ogmios)"
---

# ADR-0011: `bean-index` — a tiered, rollback-aware indexer

- **Status:** **Accepted — implemented** (2026-06-20) as the `bean-index` module: Tier&nbsp;0
  (rollback-aware ingest + the off-heap `IndexSegment`), Tier&nbsp;1 (the multi-key index +
  Kupo-grammar query layer), Tier&nbsp;1.5 (CIP-14/25/67/68 CNT + asset analytics), Tier&nbsp;2
  (the ledger-accounting projection), and Tier&nbsp;3 (the DeFi/NFT adapter framework with a worked
  constant-product pricer + NFT floor), behind a Kupo HTTP server, the Ogmios JSON-RPC bridge, a
  UtxoRPC (Connect-JSON) endpoint, and the rich entity API. Documented integration seams remain
  (see *Status / next steps*). This revision (expanded 2026-06-19) supersedes the original
  2026-06-11 scoping note (preserved in git history).
- **Date:** 2026-06-11 (original); **2026-06-19** (expanded).
- **Grounding:** [lode/research/indexer/bean-index.md](../research/indexer/bean-index.md)
  (multi-agent research, reconciled — rule 11). Read it for the cited API surfaces, CIP
  mechanics, and per-protocol decode requirements; this ADR records the *decision*.
- **Related:** [ADR-0006](0006-off-heap-storage.md) + [ADR-0010](0010-off-heap-ledger-storage.md)
  (off-heap/mmap storage — **now landed**, the substrate we reuse), [ADR-0007](0007-node-to-client-interface.md)
  (N2C transport we reuse to ingest + serve), [ADR-0008](0008-confine-native-access.md) (native-access
  confinement), [ADR-0009](0009-extract-consensus-module.md) (dependency direction),
  [ADR-0014](0014-in-node-mithril-download.md) (Mithril bootstrap = backfill origin),
  the wallet's local index (`bean-wallet/.../engine/WalletTxIndex.java`).

## Context

A node tracks **state**, not **history**. bean (like cardano-node) keeps the current UTxO set
plus a short volatile window. Over LSQ it answers *tip*, *protocol parameters*, and *UTxO*
(by-txin; by-address as a full scan of the live set). It deliberately does **not** keep
per-address history, tx-by-id, output-reference → creating-tx, or asset → holders. Pushing a
general history index *into the node core* would bloat its minimal-state design and is rejected
(rule 3: cardano-node keeps history out of the ledger/node too). History belongs in a **separate
component**.

**What changed since the 2026-06-11 original** (and why a redesign is warranted):

- **Off-heap storage landed** (ADR-0006/0010). `RawUtxoStore` (a sorted **mmap index over raw
  value bytes**, O(log n), 64-bit offsets) and `ImmutableDb` (offset-indexed settled block store
  that reads bytes from disk) are concrete, reusable substrates — not the "future storage layer"
  the original deferred behind. The original's prerequisite *(c) a storage layer reusing the
  off-heap work* is now satisfied.
- **Asset-aware + datum decode exists.** `MultiAsset`/`AssetId` decode native-token bundles;
  the M5 Plutus `Data` decoder reads inline datums — both prerequisites for asset indexes,
  CIP-68 metadata, and DeFi datum decoding. The original's prerequisite *(a) asset-aware TxOut
  decoding* is satisfied.
- **The full N2C suite is live** (LocalChainSync/LSQ/LocalTxSubmission/LocalTxMonitor), and the
  wallet's `ChainFollower` already drives the ingest path.
- **The reorg model is built** (`ReorgCoordinator` + per-`BlockSink` bounded-history `rollbackTo`
  + `ChainDb` volatile/immutable + `LedgerDb` undo logs) — a precise rollback discipline to mirror.
- **bean already computes ledger accounting** (`LedgerState`: stake snapshots, pools, reward
  balances byte-exact per G1c; `GovState`: proposals/votes) — the raw material for stake/reward/
  governance analytics, currently follow-loop-coupled.

**New requirements driving this revision** (owner-stated):

1. **Rich CNT support** — full native-token metadata + analytics (not just "asset → holders").
2. **Cardanoscan-style presentation** — a cross-linked entity-graph explorer.
3. **TapTools-style DeFi/NFT analytics** — token prices/volume/liquidity, NFT floors, portfolios.
4. **gRPC + Kupo + Ogmios compatibility** — interop with the existing tooling ecosystem.

## Decision

Scope (still defer execution behind the gates in *Status*) a standalone, **optional, first-party**
`bean-index` component that runs *alongside* a bean node, consumes its chain, and serves
historical/derived/analytic queries. The node never depends on it.

**Core thesis (the unifying simplification):** every interop surface and product feature reduces
to **one shared primitive — a rollback-aware, multi-key index over decoded chain history** — plus
**tiered projections** on top. UtxoRPC's `query`/`watch` and *all* of Kupo are that primitive;
CNT analytics, the explorer entity-graph, and DeFi views are projections; Ogmios needs no index at
all (it is a stateless bridge). We build the index **once** and layer the rest.

### Boundary (unchanged, sharpened)

| | Node (bean) | `bean-index` |
|---|---|---|
| Answers | current **state** | **history** + derived facts + analytics |
| Examples | tip, pparams, live UTxO, submit, chain-sync stream | address→txs, tx-by-id, output-ref→creating/spending tx, asset metadata/holders/supply, datum-by-hash, pool/stake/reward/governance history, DEX price/liquidity, NFT floor |
| Lifetime data | UTxO set + k-deep volatile | full append-only index from a chosen origin |

### The shared core primitive

A **rollback-aware, multi-key index**: `key → match`, where `key ∈ {output-ref, address,
payment-cred, stake-cred, policy, asset, txid, datum-hash, script-hash, (slot→metadata)}` and a
`match` carries the create/spend lifecycle (`created_at` / `spent_at` + spending tx, input index,
redeemer — Kupo's model). This **generalizes `RawUtxoStore`** (sorted mmap index over raw bytes)
from one key space (txid#ix) to N secondary indexes. It directly backs UtxoRPC `SearchUtxos`/
`WatchTx`/`ReadUtxos`/`ReadData`, all of Kupo `/matches`, and the address/asset history the
wallet and explorer need.

### Four-tier architecture

```
Tier 3  DeFi / NFT-marketplace adapters   (price, liquidity, floor, volume)   ← TapTools tier
Tier 2  ledger-accounting projection      (stake, rewards, pools, governance) ← Ogmios queryLedgerState/*
Tier 1.5 CNT enrichment                   (CIP-14/25/26/67/68 metadata, supply, holders)
Tier 1  UTxO-derived indexes              (address/output-ref/txid/datum/script/metadata/asset)  ← the shared primitive
Tier 0  ingest + storage substrate        (rollback-aware mmap KV segments + chain decode)
```

#### Tier 0 — ingest + storage substrate

- **Ingest, dual-path:**
  - *Backfill (fast):* when co-located with a bean node, scan settled blocks straight from
    `ImmutableDb` (already offset-indexed on disk) — far faster than re-streaming. Origin =
    a Mithril/Conway snapshot point (ADR-0014) or genesis.
  - *Backfill (portable) + live:* follow **N2C LocalChainSync** (RollForward/RollBackward) from a
    chosen intersect; resume from a **hash-bearing checkpoint** (`LedgerPoint(slot, hash)`) so it
    replays only the gap. Decode with `ledger-conway` (+ `cbor`, + `plutus-uplc` for datum structure).
- **Rollback:** reuse the established discipline — a `BlockSink`-style consumer with **bounded
  history (≥k)** and a precise `rollbackTo(point)`, a k-deep volatile overlay settling beyond k,
  mirroring `ReorgCoordinator`/`ChainDb`/`LedgerDb` undo logs. (Kupo's "PUT pattern forces a
  rollback to back-index" maps onto the same machinery.)
- **Storage:** generalize `RawUtxoStore` into a generic **sorted-mmap KV segment** ("IndexSegment"):
  one per index, append + periodic merge/compaction, a small volatile overlay for the k-window.
  Heap holds offsets only; values on disk. Confine native access (ADR-0008).
- **Decode:** reuse `ConwayTx`/`Transaction`/`MultiAsset`/`UtxoEntry`/`WitnessSet`/`Cert`/`GovState`
  wholesale. (Promote the currently test-only auxiliary-data/metadata typed decode to main.)

#### Tier 1 — UTxO-derived indexes (chain-only, fully reconstructable; the Kupo+ scope)

- `output-ref (txid#ix) → {creating tx, spending tx + redeemer}` (Kupo `created_at`/`spent_at`).
- `address / payment-cred / stake-cred → [tx, slot, role(in|out), value]` — **the missing
  address index** (ADR-0010 records that bean's UTxO store serves by-txin but "by-address still
  scans"; this is the first and highest-value index).
- `txid → {slot, blockNo, raw bytes}`; `datum-hash → datum`; `script-hash → script`;
  `slot → tx-metadata` (+ label filter).
- `policy / asset → {holders (from the current UTxO set), supply (Σ signed mint), mint/burn
  events, first-mint}`.

#### Tier 1.5 — CNT enrichment (rich native-token support)

- **CIP-14** fingerprint (`asset1…`, Blake2b-160 + bech32) as the user-facing asset key.
- **CIP-67** label-prefix parse (CRC-8) → classify reference(100)/NFT(222)/FT(333)/RFT(444).
- **CIP-25** metadata from the **mint tx** (label 721; latest-positive-mint wins; v1 UTF-8 vs v2 hex keys).
- **CIP-68** *current* metadata by following the reference-NFT(100)'s **live UTxO inline datum**
  (reuses the Tier-1 output-ref index + the M5 `Data` decoder; mutable → re-resolve on each move).
- **CIP-26** optional off-chain registry overlay (ticker/decimals/logo, signed-property verified).
- Derived: total/circulating supply, holder count + distribution, decimals from the registry-backed
  projection (**default 0**). Do not claim CIP-68 decimals until parser/export code extracts and
  tests a decimals field.
- This is "rich CNT": it powers the asset pages and resolves `$adahandle` (handle policy → asset → holder).

#### Tier 2 — ledger-accounting projection

Stake distribution per pool, reward accounts + history, pool performance/blocks, treasury/reserves,
governance state (proposals/votes/DRep/committee), nonces, protocol-param history. **bean already
computes these** (`LedgerState`/`GovState`, byte-exact). Two ways to surface them:

- **(A) Re-derive** — the indexer replays ledger accounting itself. Fully decoupled, but duplicates
  heavy logic (epoch-boundary reward calc).
- **(B) Piggyback** — snapshot via **LSQ** from the co-located node. Cheap, but couples to node
  availability *and* requires bean to **serve** the query; some Ogmios `queryLedgerState/*` views
  (e.g. `rewardAccountSummaries`, `liveStakeDistribution`, `stakePools`, and the tag-10 deleg/reward
  query bean rejected at M4.5) bean does **not** serve yet.
- **Decision — hybrid:** piggyback via LSQ where bean already serves it (params, tip, era, governance
  state, UTxO); for the gap, maintain an **indexer-side projection** by reusing `LedgerState`/`GovState`
  *as decoupled patterns* (the chain + snapshot already contain everything). Each Tier-2 sub-view is
  gated on *either* bean serving more LSQ *or* the indexer projection landing — surfaced per-view, not
  silently dropped.

This tier directly powers **Ogmios `queryLedgerState/*` compatibility** — serving it doubles as the bridge.

#### Tier 3 — protocol-semantic adapters (DeFi / NFT-marketplace; the TapTools tier)

A **pluggable adapter registry** keyed by `(protocol, version) → (script addresses, identifying
token, datum decoder)`. **There is no on-chain standard** and **versions within a brand are separate
adapters** (Minswap V1≠V2, jpg.store V1≠V2≠V3). Datum decode uses the M5 Plutus `Data` decoder.

- **DEX:** the pricing object is the **pool UTxO** — reserves are native tokens in its `value`
  (subtract ADA min-UTxO/batching padding), spot price = `reserveB/reserveA`; volume/liquidity from
  pool-spend txs. Target order: **Minswap V1/V2** (dominant ~75% volume), SundaeSwap V3, WingRiders V2,
  Splash, MuesliSwap (hybrid order-book — partial).
- **NFT marketplace:** **jpg.store V1/V2/V3** listings (UTxO at marketplace script + payout datum) →
  **floor** = min ask among currently-unspent listings for a policy; volume/trades from sale spends
  (classify sale vs cancel; handle V2 batched double-satisfaction).
- **Honest scoping:** this is the deepest, highest-maintenance tier — adapters track upstream contract
  changes and live script hashes. It is **explicitly last**. Ship the chain-derivable analytics first
  (supply/holders/distribution/NFT-floor from Tier-1/1.5) before price/volume that need adapters.

### API surfaces — one core, four projections

| Surface | Role | Tiers used | Effort for bean |
|---|---|---|---|
| **UtxoRPC (gRPC)** | **native canonical** | 0,1,(2) | `SyncService`≈LocalChainSync, `SubmitService`≈submit+monitor, `ReadParams`≈LSQ — near-free; `SearchUtxos`/`WatchTx`/`ReadUtxos`/`ReadData` ← Tier-1 index. gRPC/HTTP-2 (+Connect/gRPC-Web). Prefer native bytes for byte-exactness. |
| **Kupo HTTP** | compat shim | 0,1 | `/datums`,`/scripts`,`/metadata` are ~free decode projections; `/matches` (`created_at`/`spent_at`) **is** the Tier-1 store; `/patterns` PUT-forces-rollback maps onto the reorg machinery; `--prune-utxo` mode. |
| **Ogmios JSON-RPC** (WS+HTTP) | bridge | (0),(2) | **No index needed** — a JSON-RPC/WS+HTTP serialization shim over the four NtC protocols bean already speaks; `queryLedgerState/*` ← Tier-2. Cost = matching Ogmios's JSON encoding. |
| **Rich analytics / explorer API** (gRPC + JSON; CBOR-RPC for first-party) | bean's own | 1,1.5,2,3 | Entity resolvers (address/tx/asset/policy/block/epoch/pool/stake/script) with cross-links + aggregates; CNT metadata; DeFi/NFT analytics. Covers what no standard does. |

**Ogmios placement note:** because it's a pure node bridge, it could live in `node-app`. Co-locating
it in `bean-index` keeps the node lean and lets the index also serve historical chain-sync/queries —
decide at build time; the serialization layer is the same either way.

### Presentation model (Cardanoscan-style)

The product is the **cross-linked entity graph** (≈9 entity types — address, transaction, token/asset,
policy, block, epoch, pool, stake key, script — every identifier links to its own page, bidirectionally).
So the **rich API must return entity-centric, cross-referenced, aggregate-rich responses**, not raw matches —
that link graph + aggregates is the deliverable. bean-wallet's `UtxoGraphView` (node-link flow graph) +
`TxHistory` are an existing first consumer; a future `bean-explorer` web UI is the Cardanoscan-style consumer.
**The indexer is the backend; presentation stays a separate consumer** — no UI in the index.

### Wallet ↔ bean-index backfill (the original future link, retained)

`WalletTxIndex` keeps a *gap* (pre-first-run + downtime, since the follower resumes at the tip). When a
`bean-index` is reachable, the wallet **backfills that gap** (query by its derived addresses for
`[firstActivity, lastLocalPoint)`, merge as settled history). The wallet stays fully usable **without**
bean-index — degraded only to forward-only history. The wallet's gap-backfill is the natural **first
internal consumer** of the Tier-1 address index.

### Module / dependency placement

- New Gradle module **`bean-index`**, alongside `bean-wallet`. Depends **downward only** on `cbor`,
  `ledger-conway`, `storage`, `network-mux`/`network-protocols`, and `plutus-uplc` (datum structure for
  CIP-68 + DEX adapters). **`node-app` does not depend on it** — it is an optional leaf consumer; the
  node never depends on the index (preserves the minimal-state design and the dep-direction gate, ADR-0009).
- Needs `--enable-native-access` for mmap — either add `bean-index` to the granted list (mirroring
  `storage`, ADR-0008) **or** route all mmap through `storage`'s segment API to keep the grant confined to
  `storage`. Prefer the latter (tighter confinement) if the IndexSegment engine lands *in* `storage`.

## Consequences

- **Node stays minimal.** History/analytics never pollute the node's state-only design or module graph.
- **Build the index once.** One shared primitive backs UtxoRPC-query + Kupo + address/asset/provenance history.
- **Three interop surfaces** (UtxoRPC/Kupo/Ogmios) make bean-index a drop-in for existing tooling; the rich
  API covers what they don't (CNT metadata, explorer entity-graph, DeFi/NFT analytics).
- **Unlocks** rich CNT, Cardanoscan-style presentation, and TapTools-style analytics — *but* Tier-3 carries
  **ongoing per-protocol adapter maintenance** (no standard; versions are separate adapters), and some Tier-2
  sub-views are **gated** on bean serving more LSQ or an indexer-side ledger projection. These costs are surfaced,
  not hidden.
- **Cost.** A new module + sustained adapter upkeep + promoting the metadata/datum decode paths (mostly already
  built). Larger surface; justified by being the *correct* home for history + the only place CNT/DeFi/explorer
  features belong.

## Alternatives considered

1. **Index inside the node core.** Rejected — bloats the minimal-state node (rule 3).
2. **Only the wallet's embedded index.** Insufficient: no genesis backfill, no asset→holder, duplicated per wallet.
3. **Depend on an external indexer (Kupo / db-sync / Blockfrost).** Viable interop + a fine stopgap (Kupo pairs
   with a node and indexes by address/policy/output-ref). We still want a first-party, FFM/CBOR-idiomatic option
   we control; bean-index can **expose** Kupo/Ogmios/UtxoRPC-compatible surfaces rather than **require** them.
4. **Just run Dolos (the UtxoRPC reference data-node, Rust).** Viable for serving U5C, but it's a separate Rust
   process that **duplicates** our byte-exact Conway decode + off-heap storage and lacks first-party CNT/DeFi/explorer
   features. We interop with the U5C ecosystem by **speaking** UtxoRPC, not by running Dolos.
5. **Tier-2 re-derive vs piggyback** — resolved to the hybrid above (piggyback via LSQ where served; indexer-side
   projection for the gap).

## Status / next steps

**Implemented (2026-06-20)** as the `bean-index` Gradle module — every tier and surface above is built
and tested (red→green, positive + negative; the off-heap `IndexSegment` has a TreeMap differential; the
Kupo/Ogmios/UtxoRPC servers have in-process HTTP e2e tests; CIP-14 is verified against all 8 spec vectors).
The prerequisites the original deferred behind — asset-aware decode, a hash-bearing resume point, the
off-heap storage layer — are all satisfied. Runnable via `make index-serve` (`BeanIndexMain`).

**Second pass (2026-06-20) — the previously-documented seams are now all implemented + tested**
([roadmap](../plan/bean-index-roadmap.md)). Each landed behind its clean abstraction without reshaping
the core:

- **Live N2N follow** — `N2nBlockSource` (a `ChainSyncFollower.BlockSource` composed from
  `Mux`+`HandshakeClient`+`ChainSyncClient`+`BlockFetchClient`, no `node-app` dep) follows a relay; the
  gated IT decoded 50 live Preview wire blocks. **Live N2C** — `N2cClient` (a leaf client over a node's
  local Unix socket, only `network-mux`/`network-protocols`) does `submitTx` + LSQ `query`.
- **Ogmios WS streaming + `submitTransaction`** — `OgmiosWebSocketServer` (hand-rolled RFC 6455) streams the
  `nextBlock` firehose from the `BlockStore`; `submitTransaction` proxies to a `TxSubmitter` (the `N2cClient`).
- **Binary gRPC/HTTP-2 UtxoRPC transport** — a binary-protobuf Connect transport (`application/proto`,
  `Protobuf`+`U5cProto` against the canonical `utxorpc/spec` field numbers) alongside the Connect-JSON one,
  byte-compatible without a protoc/grpc-java codegen toolchain the offline build can't fetch.
- **Production DEX / NFT-marketplace adapters** — `MinswapV2Adapter`, `SundaeSwapV3Adapter`, and the
  `jpgStoreV3Decoder`, each against the protocol's verified datum schema + mainnet identifiers
  ([research §6](../research/indexer/bean-index.md)).
- **Native-script bodies in `/scripts`** — `WitnessSet.NativeScriptWitness` retains the raw CBOR; indexed verbatim.
- **Tier-2 reward amounts / stake distribution / treasury** — `LsqQueries` encodes the QueryIfCurrent queries,
  piggybacked from the node's LSQ over `N2cClient`, not re-derived.
- **Wallet gap-backfill** — `IndexBackfillClient` in `bean-wallet` HTTP-queries `/matches` (over the wire only;
  no upward module dep).

Remaining open work is **environment-gated live validation** (the N2C connection + DEX/NFT mainnet data +
the oracle cross-check soak), not code.
