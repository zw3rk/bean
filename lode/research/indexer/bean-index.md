---
type: Research
title: "bean-index — grounding for a tiered Cardano indexer (CNT, explorer, DeFi, gRPC/Kupo/Ogmios)"
---

# bean-index — research grounding

- **Status:** research (multi-agent, reconciled — rule 11). Backs
  [ADR-0011](../../decisions/0011-bean-index-component.md), now **implemented** as the
  `bean-index` module (2026-06-20).
- **Date:** 2026-06-19
- **Method:** three parallel research passes — (1) a codebase sweep for reusable
  building blocks, (2) the UtxoRPC / Kupo / Ogmios interop surfaces, (3) the CNT
  metadata standards, the Cardanoscan presentation model, the TapTools feature
  catalog, and the DEX / NFT-marketplace on-chain decode requirements — reconciled
  here. Items that could not be confirmed from a primary source are flagged
  **[unverified]** and must be re-checked before implementation.

This document is the *grounding*; the *decision* (architecture, tiers, phasing)
lives in ADR-0011. Code class names below are from the live tree at the date above —
**verify they still exist before relying on them** (memory hygiene).

---

## §1 — Reusable bean building blocks

The single most load-bearing finding: bean already has, in-process and byte-exact, the
decode + storage + rollback machinery an indexer needs. We **reuse**, not rebuild.

### Decode (module `ledger-conway`) — reusable wholesale

| Need | Class |
|---|---|
| Tx decode + txid (Blake2b-256 over canonical body), raw body/wit/aux preserved | `ConwayTx` (`DecodedTransaction`) |
| Block body (4-segment layout) | `BlockBody`, `ConwayBlockBody` |
| Tx structure: inputs, outputs, fee, withdrawals, mint, certs, governance, redeemers | `Transaction` (+ nested `Input`, `Output`) |
| Native-asset value (coin + policy→asset→qty), per-tx mint/burn bundle | `MultiAsset`, `AssetId` |
| Resolved UTxO (lovelace, payment+stake cred, assets, ref script, datum) | `UtxoEntry` |
| Datums (`NoDatum` / `DatumHash` / `InlineDatum(cbor)`) | `OutputDatum` (sealed) |
| Witnesses, native scripts, Plutus V1/V2/V3 (+ script hash), redeemers | `WitnessSet`, `NativeScript`, `PlutusScript`, `Redeemer` |
| All certificate tags (0–18: stake reg/dereg/deleg, DRep, pool reg/retire …) | `Cert` (sealed), `Certificates` |
| Governance: votes, voters, proposals, gov-action ids; per-block fold | `Governance`, `GovState` |

Auxiliary data (tx metadata, incl. CIP-25 label 721) is preserved as **raw CBOR**
(`ConwayTx.rawAuxiliaryData`); typed metadata decode is currently test-only and must
be promoted for the indexer.

### Storage (module `storage`) — the substrate (ADR-0006/0010, now landed)

| Need | Class | Note |
|---|---|---|
| Sorted **mmap index over raw value bytes**, O(log n) `get`, 64-bit offsets | `RawUtxoStore` | the engine to **generalize** into N secondary indexes |
| Settled append-only block store, offset-indexed (by-hash, by-blockNo), reads bytes from disk | `ImmutableDb` | the **co-located backfill** source |
| Volatile (< k) window, reorg-safe | `VolatileDb` | k-deep overlay model |
| Volatile↔immutable facade, `switchToFork`, `rollbackTo` | `ChainDb` | reorg state machine |

### Ingest + N2C (modules `network-mux`, `network-protocols`, `node-app`, `bean-wallet`)

- **LocalChainSync** client/server (`RequestNext`/`RollForward`/`RollBackward`/`FindIntersect`)
  — the live-follow + rollback path. Resume by `LedgerPoint(slot, hash)`.
- **LocalStateQuery** client (`LocalStateQueryClient`, acquire→query→release) + server dispatcher
  (`LocalStateQueryDispatcher`): bean serves ChainPoint, GetCurrentPParams, GetUTxO (by-txin + by-address),
  GetEra, GetGovernanceState.
- **LocalTxMonitor** — mempool snapshot (pending txs) for mempool-aware views.
- `NodeToClientServer` muxes Handshake=0, LocalChainSync=5, LocalTxSubmission=6, LSQ=7, LocalTxMonitor=9.

### Reorg / rollback — the pattern to mirror

- `ReorgCoordinator`: `ChainDb.switchToFork()` (atomic, fail-closed) then per-`BlockSink.rollbackTo(point)` + re-apply.
- Each `BlockSink` keeps **bounded history (≥k)** for precise rollback (`GovernanceTracker`, `LedgerStateTracker`).
- `LedgerDb` keeps per-block **undo logs** (inverse closures) for UTxO rollback.
- Fork-choice: `ChainOrder` (Praos), `ChainSelection`, `CandidateFragment`, `SelectView`.

### Ledger-accounting (Tier-2 source) — reusable as *patterns*, follow-loop-coupled

`LedgerState` tracks delegations (cred→pool), registered pools + params, **3-epoch stake
snapshots** (`StakeSnapshots` → `PoolDistribution`), pots (treasury/reserves/fees), **reward
balances**, **per-pool block counts** (`blocksThisEpoch`/`blocksPrevEpoch`). `GovState` tracks
tabled proposals + votes. These compute byte-exact (G1c rewards proven vs `nesRu`), but are
wired into the live follow loop — an indexer needs them **decoupled into a projection**.
**Not derivable today:** per-DRep stake distribution, per-committee vote weights,
multi-epoch treasury forecasting.

### Embedded-indexer seed (module `bean-wallet`)

`WalletTxIndex` (versioned on-disk CBOR index, atomic save/load), `ChainFollower`
(long-lived LocalChainSync follower, reconnect/backoff), `TxHistory`/`MempoolView`
(wallet-agnostic schemas keyed by `txid#ix`), `UtxoGraphView` (node-link flow graph — a
presentation precedent). Generalize by dropping the HD-address binding and keying on
**credential**.

---

## §2 — Interop surfaces (UtxoRPC, Kupo, Ogmios)

**The unifying insight:** UtxoRPC's `query`/`watch` and *all* of Kupo reduce to the **same
shared primitive — a rollback-aware, multi-key index** (address/credential/policy/asset/output-ref
→ match, with `created_at`/`spent_at` lifecycle). Ogmios needs **no index at all** — it is a
stateless protocol bridge. Build the index once; the three surfaces are projections + shims.

### UtxoRPC (U5C) — the gRPC standard

- gRPC (proto3) **wire standard**, not a DB. Maintained by **TxPipe**; flagship server **Dolos** (Rust).
  Package `utxorpc.v1alpha.{module}`. Transport: gRPC/HTTP-2 (+ Connect/gRPC-Web). Source:
  `github.com/utxorpc/spec`, docs `utxorpc.org`.
- **Modules / services / RPCs** (verified from `.proto` on `main`):
  - `SyncService`: `FetchBlock`, `DumpHistory`, `FollowTip` (server-stream **apply/undo/reset**), `ReadTip`.
  - `QueryService`: `ReadParams`, `ReadUtxos` (by `TxoRef`), `SearchUtxos` (by `UtxoPredicate`: address/asset/policy), `ReadData` (datum by hash). **[bleeding-edge]** head `.proto` adds `ReadTx`/`ReadGenesis`/`ReadEraSummary` — not in the stable spec.
  - `SubmitService`: `SubmitTx`, `WaitForTx` (stream), `EvalTx` (script eval), `ReadMempool`, `WatchMempool` (stream).
  - `WatchService`: `WatchTx` (stream of confirmed txs matching a composable `TxPredicate`: `match`/`not`/`all_of`/`any_of`; emits apply/undo).
- **Data model:** two-layer `AnyChain*` envelopes carrying native bytes **or** a parsed Cardano submessage
  (`cardano.proto`: `Block`/`Tx`/`TxOutput`/`Multiasset`/`PParams`, incl. Conway governance + cost models).
  The parsed-Plutus surface is still firming up — **prefer native bytes where byte-exactness matters**.
- **Does NOT cover:** general query language, per-account history, metadata-by-slot, balance/reward/staking/governance-state queries. Predicates (`SearchUtxos`/`WatchTx`) are the only filter surface.
- **Mapping for bean:** `SyncService`≈LocalChainSync (`FollowTip` apply/undo ↔ RollForward/RollBackward), `SubmitService`≈LocalTxSubmission+LocalTxMonitor, `QueryService.ReadParams`≈LSQ GetCurrentPParams. **Index needed** for `SearchUtxos`/`WatchTx`/`WatchMempool` (multi-key), `ReadUtxos`/`ReadData` (TxoRef/datum-hash), `FetchBlock`/`DumpHistory` (hash→offset over `ImmutableDb`).

### Kupo — pattern-based chain-index (the only one that is a true historical index)

- Follows a node via chain-sync; builds a **pattern→match** table. Source `github.com/CardanoSolutions/kupo`.
- **HTTP API:** `GET /matches`, `GET|DELETE /matches/{pattern}`, `GET /datums/{hash}`,
  `GET /scripts/{hash}`, `GET /metadata/{slot}` (`?transaction_id=`), `GET /health`, `GET /metrics`,
  `GET /checkpoints[/{slot}]`, `GET|PUT|DELETE /patterns[/{pattern}]`.
  `/matches` params: `resolve_hashes`, `spent`/`unspent`, `order`, `created_after|before`,
  `spent_after|before`, `policy_id`/`asset_name`/`transaction_id`/`output_index`.
- **Match object:** `transaction_index`, `transaction_id`, `output_index`, `address`,
  `value{coins, assets{"policy.name": qty}}`, `datum_hash`, `datum_type`(`hash`|`inline`),
  `datum`(with `?resolve_hashes`), `script_hash`, `script`(with `?resolve_hashes`),
  `created_at{slot_no, header_hash}`, `spent_at{slot_no, header_hash, transaction_id, input_index, redeemer}|null`.
- **Patterns:** `*`; whole address / `stake1…`; credential pair `<payment>/<delegation>`; asset
  `POLICY.NAME` (name `*` = whole policy); output ref `IX@TXID`. Adding a pattern **forces a rollback** to back-index.
- **Rollback/prune:** deletes matches/checkpoints past the rollback point + reapplies; `--prune-utxo`
  → live-UTxO-only (spent entries GC'd); `--defer-db-indexes` for faster initial sync.
- **Limits:** only pattern-matched outputs + their datums/scripts/metadata; no SQL, no stake/reward/governance/pparam-history; metadata by slot only.
- **Mapping for bean:** `/datums`,`/scripts`,`/metadata` are ~free projections of decoded witnesses/aux-data.
  The work is the **rollback-aware match store** (Tier-1) with `created_at`/`spent_at` + the `/patterns` PUT-forces-rollback contract.

### Ogmios — protocol bridge, NOT an indexer (cheapest target for bean)

- A **stateless JSON-RPC 2.0 bridge** over the four NtC mini-protocols; maintains **no historical index**.
  WS + HTTP **same port (default 1337)**, same JSON-RPC body on both; `/health`. Source `github.com/CardanoSolutions/ogmios`.
- **Methods:** Chain-Sync `findIntersection`, `nextBlock`. State-Query `acquireLedgerState`/`releaseLedgerState`
  + `queryLedgerState/*` (`utxo`, `protocolParameters`, `epoch`, `rewardAccountSummaries`, `stakePools`,
  `liveStakeDistribution`, `nonces`, `treasuryAndReserves`, `rewardsProvenance`, governance:
  `constitution`/`constitutionalCommittee`/`delegateRepresentatives`/`governanceProposals`, …) +
  `queryNetwork/*` (`tip`, `blockHeight`, `startTime`, `genesisConfiguration`). Tx-Submission
  `submitTransaction`, `evaluateTransaction`. Mempool `acquireMempool`, `nextTransaction`,
  `hasTransaction`, `sizeOfMempool`, `releaseMempool`.
- **Mapping for bean:** near-1:1 onto protocols bean already speaks → **no index needed**, only a
  JSON-RPC/WS+HTTP serialization layer. The cost is matching Ogmios's exact JSON encoding (esp. the
  `queryLedgerState/*` results, which map onto **Tier-2** `LedgerState`/`GovState`). This doubles as
  the analytics backend for stake/reward/governance views.

---

## §3 — Cardano Native Token (CNT) standards

Rich CNT = implement the metadata stack + the on-chain analytics derivation.

- **CIP-14 — asset fingerprint** (`asset1…`): bech32 of Blake2b-160 over `policyId ‖ assetName`.
  Bean has Blake2b (BouncyCastle); the fingerprint + bech32 are new (~small). User-facing key for asset pages.
- **CIP-67 — asset-name label prefix:** 4 bytes `[0000 | 16-bit label | CRC-8(label) | 0000]` (CRC-8 poly `0x07`).
  100=reference NFT (`000643b0`), 222=NFT (`000de140`), 333=FT, 444=RFT. **Compute 333/444 hex via the CRC-8
  algorithm — do not hard-code** (a research artifact mis-rendered 333). Classifies tokens into the CIP-68 roles.
- **CIP-25 — NFT/media metadata (tx metadata label 721):** lives in the **mint tx**, no on-chain link
  (association by `policy_id`+`asset_name` inside the 721 map). Required `name`,`image`; `image`/`src`>64B chunked.
  **v1** = UTF-8 keys, **v2** = hex-encoded raw-byte keys (`"version": 2`). Indexer rule: **latest mint tx with a
  positive quantity wins**; burns don't update.
- **CIP-68 — datum metadata (mutable):** reference NFT (label 100, at a script address) holds metadata in its
  **inline datum** `#6.121([metadata_map, version, extra])`; the user token (222/333/444, same name content)
  lives in wallets. To resolve **current** metadata: from `policy.222<name>` swap prefix to `policy.100<name>`,
  find the **UTxO currently holding** the reference NFT, decode its inline datum field 0. Mutable → **re-resolve on
  each move** (uses the Tier-1 output-ref index + the M5 Plutus `Data` decoder).
- **CIP-26 — off-chain token registry** (`cardano-foundation/cardano-token-registry`): GitHub-PR JSON per subject
  (`policyId ‖ assetName` hex) with `name`/`description`/`ticker`/`decimals`/`url`/`logo`, each wrapped in a
  signed-property `{value, sequenceNumber, signatures}`. Optional overlay for ticker/decimals/logo.
- **Analytics derivation (on-chain):** total supply = Σ signed `mint` quantity over history (positive mint,
  negative burn); circulating = minted − burned (the only spec-defined notion — "minus locked" is an indexer
  policy choice); holders + distribution = group the **current UTxO set** by address/stake-cred (eUTxO ⇒ no
  separate balance ledger); decimals come from the registry-backed projection today (**default 0**);
  CIP-68 decimals are not claimed until parser/export code extracts and tests a decimals field; first-mint =
  lowest (slot, tx-index) with a positive mint.
- **ADA Handle (`$handle`) resolution — implemented (`AdaHandle` + `HandleResolver`).** A handle is an NFT under
  the ADA Handle policy (mainnet `f0ff48bb…`); resolution is pure index lookup, no off-chain registry. Two on-chain
  shapes, both verified live (epoch 638): **classic** (CIP-25) asset name = raw UTF-8 of the handle (`$cardano` →
  `63617264616e6f`); **CIP-68** user token = CIP-67 222 prefix ‖ name (`$terafab` → `000de14074657261666162`), with
  a 100 ref token holding the datum. Forward (`$h → holder address`) finds the unspent UTxO holding the NFT
  (CIP-68 222 tried first, then classic); reverse (`address → handles`) lists the handle assets at the address. It
  is **bean-wide**: bean-index resolves + serves it (`GET /handle/{$name}` + a `handles` field on the address
  entity), and bean-wallet consumes it over HTTP (`HandleClient.addressOf` — send to a `$handle` recipient; the
  SendPanel UX hookup is pending an index-URL config since resolution is a network call, not a keystroke-time one).
- **SMASH (stake-pool metadata) — implemented (the SMASH role).** A pool registration carries a metadata anchor
  `pool_metadata = [url, hash]`; ledger-conway now retains it on `Cert.PoolRegister.MetadataRef` (was skipped at
  decode), the Tier-2 `LedgerProjection` tracks `poolId → anchor` (rollback-aware, cleared on retirement), and
  `pool.PoolMetadataResolver` fetches the URL, **verifies `Blake2b-256(body) == hash` fail-closed** (rejecting
  metadata that doesn't match the on-chain registration — SMASH's core guarantee), and parses
  `{name, ticker, homepage, description}`. Mirrors the CIP-26 fetcher. (Property/extended-metadata variants + an
  HTTP serving endpoint are the natural follow-ups.)

---

## §4 — Cardanoscan presentation model

**Verification note:** cardanoscan.io + docs return 403 to automated fetch; field schemas are from the
**Cardanoscan REST API docs** (the UI is a presentation layer over the same model); UI specifics marked **[unverified]**.

The product *is* a **cross-linked entity graph**: ~9 entity types, each with a detail page, where every rendered
identifier links to that entity's own page (bidirectional). The link edges:

- **Address →** txs, stake key, delegated pool, held tokens. (ADA + CNT holdings, controlled stake, rewards.)
- **Transaction →** input/output addresses (inputs link back to source tx+ix), block, epoch/slot, tokens moved/minted/burned, certs, scripts, collateral, redeemers, fee.
- **Token/Asset →** policy, fingerprint, supply, decimals, holders+distribution, mint/burn txs, off-chain metadata.
- **Policy →** assets under it. **Block →** txs, producer pool, epoch, vrf, size, fees.
- **Epoch →** blocks, txs, active stake **[unverified field layout]**.
- **Pool →** delegators, pledge/cost/margin, saturation, live stake, blocks, ROA, rewards, relays, owners.
- **Stake key →** delegated pool, status, controlled stake, rewards available/withdrawn, reward address, payment addresses.
- **Script →** txs that invoked it (per-tx Contracts tab + global Contract Transactions list); standalone script page **[unverified]**.

Implication for the backend: the API must return **entity-centric, cross-referenced, aggregate-rich** responses
(not raw matches). That cross-link graph + aggregates is the deliverable. bean-wallet's `UtxoGraphView` + `TxHistory`
are an existing first consumer; a `bean-explorer` web UI is the Cardanoscan-style consumer.

---

## §5 — TapTools functionality catalog

**Status:** taptools.io reachable (HTTP 429, rate-limited) as of 2026-06-19; catalog from official GitBook/API/pricing
docs. **No claim about business status/ownership.** Used here purely as a feature reference. Four pillars:

1. **Token analytics:** price charts/Multichart, market-cap list, market overview, trending/gainers/new-pairs,
   holders + distribution, volume + volume-profiler, profit leaderboard, transfers, staking, returns %.
2. **DEX & liquidity:** in-platform swap aggregator, liquidity/pool view, global trades feed, new pairs,
   lending/borrowing + loan history. (Stable-swap pools / Indigo positions noted as gaps **[per a third-party case study]**.)
3. **NFT analytics:** price charts, collection stats (floor/volume/trades), listings, traits/rarity, top collections.
4. **Wallet/portfolio:** portfolio tracker, wallet profiler (associated wallets, trade/mint/loan/ownership history),
   PnL/top-traders, money-flow, hot wallets, watchlists, fraud detection.

**API:** base `openapi.taptools.io/api/v1/`, API-key auth, categories token/nft/market/wallet/integration-onchain.
Named consumers: jpg.store, DexHunter, Vespr, CSWAP.

Most of pillars 1/3 that are **chain-derivable** (supply, holders, distribution, NFT floor) come from Tier-1/1.5.
Price/volume/liquidity (pillar 2 + token price) need **Tier-3 DEX adapters** (§6). Portfolio/PnL is Tier-1 address
history + price (Tier-3).

---

## §6 — DeFi / NFT-marketplace on-chain decode (Tier-3 adapters)

**Framing:** there is **no shared on-chain standard**. Each protocol defines its own script address(es),
identifying token, and CBOR datum schema → a **per-protocol adapter**. Critically, **versions within one brand are
separate adapters** (Minswap V1≠V2, jpg.store V1≠V2≠V3). Build a registry keyed by
`(protocol, version) → (script addresses, identifying token, datum decoder)`. All datum decode uses the M5 Plutus
`Data`/CBOR decoder. **Exact datum field order / live script hashes must be pulled from each contract repo before
implementing** — treat the tables below as shape, not spec.

### DEX AMM (pricing object = the **pool UTxO**)

A pool = one UTxO at the pool script address carrying reserves **as native tokens in its `value`**, an identifying
**pool NFT**, an LP token, and an inline datum. Spot price = `reserveB/reserveA` (constant product). **Gotcha:** when
one side is ADA, subtract the non-tradable min-UTxO/batching ADA padding before the ratio.

| Protocol | Pool id | Reserves | Datum carries | Note |
|---|---|---|---|---|
| Minswap V1 | pre-minted Pool NFT | value only | assetA/B, totalLiquidity, rootKLast | dominant ~75% DEX volume **[Q3'25, re-verify]** |
| Minswap V2 | Pool NFT (auth policy) | datum **and** value | reserveA/B, baseFee bps, batching cred | V1≠V2 = two adapters |
| SundaeSwap V3 | pool-ident NFT | value | ident, assets, circulating LP, fee w/ decay + protocol fee | open-source Aiken; field order **verified on mainnet** (below) |
| WingRiders V2 | pool/share token | value | fee, asset pair | datum registry `WingRiders/cardano-datum-registry` |
| Splash/Spectrum | poolNft | value | poolNft, poolX/Y, poolLq, poolFeeNum, lqBound | Spectrum's Cardano successor |
| MuesliSwap | batcher + protocol-id in datum | order-book + CHM | order/CHM datums | hybrid → partial order-book decoder |

### jpg.store NFT marketplace (V1→V2→V3, all concurrently active)

- **Listing (ask):** NFT locked at the marketplace script; datum = seller payment-key-hash + asset(s) + a
  **`payouts` array** `{address, amount}` (seller + royalties + marketplace fee). **V3 compacted** it (payout amount
  = plain lovelace integer, 2% fee implicit, ask/bid split into separate validators).
- **Sale:** a tx spends the listing UTxO with a buy/accept redeemer; contract checks outputs satisfy each payout.
  Redeemers Accept/Cancel. V2 batches script inputs + guards double-satisfaction.
- **Floor (indexer):** min total ask among **currently-unspent** listing UTxOs holding the collection's policy at the
  marketplace address(es). Adapter must recognize per-version addresses, decode the version-specific datum, and
  classify spends as sale vs cancel.

### Verified on mainnet (epoch 638, Koios + cross-confirmed against a cardano-node)

Captured live UTxOs, decoded their datums, and confirmed (same lovelace + datum hash on the node). The
adapters (`MinswapV2Adapter`/`SundaeSwapV3Adapter`/`NftMarketplace.jpgStoreV3Decoder`) are tested against these
exact bytes in `MainnetFixturesTest`. **Two shapes synthetic datums missed, both now handled:**

- **SundaeSwap V3 pool value carries the pool NFT *and* the token** (the pool NFT's policy id == the pool script
  hash `e0302560…`, CIP-68 label-100 prefix `000de140`). The adapter must drop that NFT before taking the token —
  a naïve "single non-ADA asset" check rejects every real pool. The repo `plutus.json` hash **is** the live hash
  (not parameterized away — earlier caution withdrawn). Live pool `2905ba86…#0`: coin 738123299, protocolFees
  (field 7) 177896000 → adaReserve 560227299; token ChairmanMeow `eda69ce0…` × 14597756.
- **jpg.store V3 asks reference the datum by HASH, not inline** (`inlineDatum=false` on-chain). The decoder must
  resolve the datum bytes from the index's datum store (`jpgStoreV3Decoder(index)`). Live listing `d8521c11…#5`:
  payouts 1 ADA + 11 ADA → floor 12244897 (sum + implicit ≈2% fee). Ask validator `c727443d…`; the **bid validator
  `84cc25ea…`** was found on-chain (absent from `contracts-v3` source); bid UTxOs carry a 32-byte datum-hash
  commitment, so bid-struct decode is a future pass.
- **Minswap V2** reserves are in the datum (field 4/5), authenticated by the `MSP` NFT — confirmed against live pool
  `0e96292a…#1` (ADA/HOOMIE): reserveA 2487074459, reserveB 98198682132.

### Tooling — `cquisitor` as a debugging / differential oracle (Apache-2.0)

[`cardananium/cquisitor`](https://github.com/cardananium/cquisitor) (web, TS) + its Rust core
[`cquisitor-lib`](https://github.com/cardananium/cquisitor-lib) (both **Apache-2.0**, actively maintained;
authored by a cardano-serialization-lib core contributor, so its decode/validate semantics track **CSL**). The
Rust crate (CSL + Pallas + UPLC; builds to WASM) exposes: CBOR→JSON with RFC-8949 oddity detection, a universal
decoder (152+ Cardano types), **phase-1** validation (balance/fees/witnesses/collateral/certs/limits), **phase-2**
Plutus V1/V2/V3 execution with **per-redeemer ex-units**, PlutusData/UPLC decode, signature verification, and CDDL
validation (sibling crate [`cddl-cat`](https://github.com/cardananium/cddl-cat)).

How we use cquisitor — **as an oracle / study reference (rule 3), never transliterated or linked** (it is Rust/WASM; we
build our own codecs, and crypto stays rule-10-sourced):
- **Decode oracle:** paste a DEX pool / NFT-listing **datum hex** or a tx and eyeball the `Constr`/structure vs bean's
  decoders — the fast no-node sanity check used to confirm the §6 mainnet fixtures.
- **Phase-2 differential:** its per-redeemer ex-units are another oracle for M5, alongside `uplc`/PluC and `ctxdump`.
- **CDDL cross-check:** `cddl-cat` validates our CBOR encoders against the ledger CDDL schemas.
- Like cquisitor's own Transaction Validator, our mainnet fixtures fetched on-chain context **via Koios** — the same
  data path, independently corroborating the captured datums above.

### Soak finding (2026-06-20): the index needs a node-snapshot UTxO bootstrap

Driving the oracle cross-check soak surfaced the precise reason the index is not yet *provably* correct at
scale — a real, actionable gap, not a flaky test:

- The cross-check **tool is built + tested** (`OracleUtxoJson` + `OracleSoakMain`, `make index-soak`): parse a
  stock node's `query utxo --whole-utxo --output-json` and diff it against the index's unspent set.
- But to *run* it on a real network the index must hold that network's full UTxO, and **bean-index has no
  initial-state bootstrap**: it reconstructs UTxO only by folding block deltas (`ImmutableDbBackfill` / the live
  follower) from an empty start. Its `restore(...)` reloads bean's *own* persisted snapshot (resume), not a node's
  Mithril snapshot.
- The available Preview data (`dl1333`) is a Mithril **ancillary** download — a ledger snapshot at slot 115149360
  + a single tip immutable chunk — **not** a from-genesis immutable. So there is nothing for the index to fold to
  reach the full UTxO, and a from-genesis follow over the public relay is throughput-infeasible (header-RTT-bound,
  millions of blocks).
- **Unblocker:** decode a Mithril ledger snapshot's UTxO into `Match`es and feed the *existing* `restore(...)` hook
  (which already takes `Iterable<Match>` + tip + supplies). The snapshot-UTxO decoder lives in `node-app`
  (`SnapshotLoader`/`SnapshotUtxo`); bean-index cannot depend upward, so it needs that decode reachable from
  `storage` (downward) or its own. With bootstrap, the realistic soak is **seed-from-snapshot → live-follow → diff
  the followed window against the node** — which validates the production path (bootstrap + follow).

This is the one concrete piece between "high-quality implementation" and "demonstrably correct on a live network."

**Live run — SUCCEEDED (2026-06-21).** Synced a *stock* cardano-node on Preview from genesis (PraosMode) to
slot 115,313,711 / epoch 1334 and dumped its whole UTxO — **3,068,996 outputs (the independent oracle)**. Then
ran **bean's own from-genesis replay** over the same immutable: `make genesis-replay` (`MultiEraReplay` /
`GenesisReplayMain`, which *does* read the cardano `NNNNN.chunk` immutable via `ImmutableChunk`) folded all
26,691 chunks / **6.63M txs in 194 s** with **dangling=0, witness=0, conservation=0** and **liveUtxo =
3,068,971** — within **25 UTxOs (0.0008%)** of the stock node's 3,068,996, the difference being exactly the
immutable-tip-vs-live-tip gap (bean folded the settled immutable; the oracle was at the volatile tip).

**Gold-standard per-entry diff (2026-06-21).** A count match is only a proxy; we then dumped *both* full UTxO
sets and diffed them key-by-key (`GenesisReplayMain --dump-utxo` ⇒ `txid#ix coin`; the oracle via streaming `jq`;
`sort` + `comm` + `join`). Result: **3,068,904 keys common to both, with 0 coin mismatches** — every shared UTxO
agrees byte-for-byte on both reference *and* lovelace. The entire symmetric difference is **67 only-in-bean** +
**92 only-in-oracle** (net **+25** = the exact count delta), and it is all chain-tip volatile-window churn:
only-in-bean = outputs bean still holds that the oracle spent in its few newer blocks; only-in-oracle = outputs
*created* in those blocks bean's settled tip hasn't reached. They appear as whole/partial-transaction boundaries
(e.g. `48537b01…` #0–#11 wholly in bean; `b4cd9dbc…` #27/29/30/31/32 selectively spent by the oracle) — the
signature of a tip offset, **not** scattered value drift. So bean's **from-genesis UTxO derivation is exactly the
stock node's on settled history**, proven per-entry, on the full real chain.

*Correction to the earlier note:* the "three walls / no path" claim was wrong — it tested the wrong component.
`OracleSoakMain` uses `storage/ImmutableDb` (bean's own single-file store, which indeed can't read a node's
chunked immutable), but the **replay engine** (`node-app/replay`) reads the cardano chunk format directly and is
the right tool. The **core UTxO correctness that the index builds on is validated.** (Aside: the sync's slowness
was machine contention — rate ∝ 1/load: 534 slots/s @ load 27 → 5,894 @ load 5 — not Praos or validation cost.)

### Snapshot bootstrap (the from-genesis-vs-snapshot answer)

The earlier gap — *"the analytics module has no snapshot bootstrap and folds via `storage/ImmutableDb`"* — is
**closed.** `SnapshotBootstrap.run(index, snapshotDir, networkId)` seeds the `Match` index straight from a Conway
ledger snapshot instead of folding the chain from genesis:

- It reuses the node's own `ledger-conway` loaders: `SnapshotLoader.loadChainPoint` for the anchor and the new
  `SnapshotLoader.forEachUtxo` (streams `(input, raw CIP-19 address, UtxoEntry)` via `MemPackTxOut.addressOf` +
  `toUtxoEntry`, bounded heap) — so a snapshot-loaded match is byte-identical to a block-loaded one. Each UTxO
  becomes an unspent `Match`; reference scripts + inline datums are carried into `scriptByHash`/`datumByHash`.
- `InMemoryIndex.restoreFromSnapshot` rebuilds every secondary key (address / payment+stake cred / asset /
  policy) and sets the tip; the `--immutabledb` backfill (`ImmutableDbBackfill.run(…, resumeAfter)`) and the live
  N2N follower then resume from the seeded tip, folding only the post-snapshot tail.
- Entry point: `bean-index --snapshot=<dir> [--network=preview|mainnet]`.

**Timing — measured.** A *full serving index* from the Preview epoch-646 snapshot (the local Amaru fixture,
`tables/tvar` ≈ 369 MB): **2,453,241 UTxOs in ~51 s (~48k entries/s)** on an M-series laptop (`SnapshotBootstrapIT`),
after which it serves and live-follows the tail.

**From-genesis — also measured** (Preview, on an 8-core / 62 GiB host; full numbers + caveats in
[performance/from-genesis-sync-timing.md](../performance/from-genesis-sync-timing.md)):
a from-genesis index = the node sync (genesis → tip, **2,059,991 blocks**, **~10 min** multi-peer) **+**
the multi-key `Match` fold over the resulting `ImmutableDb` (**71.6 s**, incl. a one-time index
scan-rebuild) ≈ **~11 min total**. So the *fold* is cheap (~72 s); the chain *sync* dominates — and the
snapshot bootstrap (~51 s, no sync, no fold) stays the production fast-path, with from-genesis the
trustless fallback. (Mainnet from-genesis node sync on the same host: ~13.58M blocks to ~tip in
~55 min.)

**Semantic limits of a UTxO-only snapshot** (documented in `SnapshotBootstrap`): no per-output creation slot
(`createdAt` = the snapshot anchor, `transactionIndex` 0) and no mint history (asset supply / first-mint start
empty, accruing from live blocks). UTxO / address / credential / asset / policy queries are exact; `created_after`
history on pre-snapshot outputs and asset supply reflect the anchor only.

---

## §7 — Open / unverified items to re-check before implementation

- CIP-67 hex for labels **333/444** — compute via CRC-8 (poly `0x07`), do not hard-code.
- Several Cardanoscan UI specifics (epoch-page fields; script-integrity-hash / validity-interval labels; standalone script page).
- TapTools API header name + FDV/TVL field labels.
- Exact datum field order + live script hashes for SundaeSwap V3 / WingRiders V2 / MuesliSwap CHM / jpg.store V2–V3 — read each contract repo.
- Live DEX volume share (DefiLlama Cardano DEXes) — time-sensitive.
- UtxoRPC `ReadTx`/`ReadGenesis`/`ReadEraSummary` — bleeding-edge, not in the stable spec.

---

## References

**Codebase:** `ledger-conway/`, `storage/` (`RawUtxoStore`, `ImmutableDb`, `ChainDb`),
`node-app/.../localclient/`, `bean-wallet/.../engine/`, `consensus/`,
ADRs [0006](../../decisions/0006-off-heap-storage.md) /
[0010](../../decisions/0010-off-heap-ledger-storage.md) /
[0007](../../decisions/0007-node-to-client-interface.md) /
[0008](../../decisions/0008-confine-native-access.md) /
[0009](../../decisions/0009-extract-consensus-module.md),
[bean-wallet research](../wallet/bean-wallet.md).

**UtxoRPC:** utxorpc.org · github.com/utxorpc/spec · Dolos (txpipe).
**Kupo:** github.com/CardanoSolutions/kupo · cardanosolutions.github.io/kupo.
**Ogmios:** ogmios.dev · ogmios.dev/api · github.com/CardanoSolutions/ogmios.
**CNT:** CIP-14/25/26/67/68 (github.com/cardano-foundation/CIPs) · cardano-foundation/cardano-token-registry.
**Explorer/analytics:** cardanoscan.io + docs.cardanoscan.io · taptools.io + taptools.gitbook.io.
**DeFi/NFT:** minswap/sdk · SundaeSwap-finance/sundae-contracts · WingRiders/cardano-datum-registry ·
spectrum-finance/cardano-dex-contracts · docs.muesliswap.com · jpg.store contract write-ups · defillama.com/dexs/chain/cardano.

## Mainnet deploy validation (idx.kalxas.com, 2026-06-22)

The indexer is **deployable + validated on mainnet** on the production host `idx.kalxas.com`
(Linux x86_64, 8c/62 GB):

- **Packaging:** `make dist-index` → a self-contained `bin/bean-index` + `lib/` + a bundled Temurin
  JDK + native libs (no nix/gradle/JDK on the target). Built natively on idx (Linux x86_64); the
  bundle boots standalone and binds Kupo/Ogmios/UtxoRPC/Rich with no
  ClassNotFound/UnsatisfiedLinkError.
- **Mainnet bootstrap:** from a Mithril-verified Conway snapshot (`make snapshot NETWORK=mainnet` →
  `db/mainnet/db/ledger/<slot>`, beacon epoch 638; `state` 633 MB + `tables` 2.0 GB). The indexer
  loaded **11,143,932 UTxOs** (`-Xmx48g`) and serves at the mainnet tip (slot 190489097):
  `/health` = `{"connected":true,"most_recent_checkpoint":190489097}`.
- **Known-data check:** querying the live mainnet handle **$cardano**
  (`f0ff48….63617264616e6f`) returns its real holder UTxO (`addr1xynkw7p…`, 15369460 lovelace,
  carrying $cardano among other handles) — correct asset/address indexing on real mainnet state.

The **gold-standard per-entry oracle diff** (vs a stock cardano-node `query utxo`) is proven on
Preview (0 coin mismatches over 3.06M UTxOs, above); on mainnet the trust basis is the Mithril
cryptographic chain-of-trust over the snapshot plus that same validated load path. A full per-entry
diff on mainnet additionally needs a synced stock mainnet node oracle (a separate, days-long infra
task).
