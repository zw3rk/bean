---
type: Plan
title: "bean-index — full-era indexing (from-genesis backward + Dijkstra forward)"
---

# bean-index — full-era indexing

> **Purpose.** Take `bean-index` (ADR-0011) from **Conway-only** to **all-era**
> indexing: fold every era's blocks from genesis (Byron → Conway) into the
> queryable index with full provenance, and survive the Conway → Dijkstra fork
> forward. This is the *indexer* counterpart to the *node* plans
> [sync-from-genesis.md](sync-from-genesis.md) (M8, backward) and
> [dijkstra-hardfork.md](dijkstra-hardfork.md) (M7, forward).
>
> **Status:** BACKWARD IMPLEMENTED (§3.1–3.8). The all-era decode + projection +
> `--from-genesis` mode are landed and tested on real chain blocks (Byron main/multi-tx,
> Alonzo segwit; a Byron output projects to a queryable `Match`). `MultiEraBlockDecoder`
> dispatches every era; `ConwayBlockBody.decode(segments, preConway)` is the shared
> segwit body decode. **§3.8 off-heap at genesis scale is now done**: `OffHeapHashMap`
> (a mutable, file-backed mmap map/multimap) backs `OffHeapIndex` — the whole index
> (matches + 8 secondary indexes + side tables) off heap, so `--off-heap-dir` folds the
> chain from genesis with bounded heap and serves every surface (via the new `QueryIndex`
> seam); proven equivalent to `InMemoryIndex` by a differential test. Remaining: **§4
> Dijkstra** = gated on the CDDL freeze (the decoder already *survives* the boundary by
> skipping arm 8 cleanly; the tx projection lands on freeze). The node already decodes +
> *validates* every era (M8: a full mainnet genesis→tip validating sync, 121.7M txs,
> 0 violations); the indexer reuses those decoders.

## 1. Why this is small (indexer projects, it does not validate)

The node's M8 was huge because it had to **validate** every era (consensus, witnesses,
value conservation, ledger STS, eventually phase-2). The indexer only **projects**
blocks into `Match` records + projections (asset supply, handles, anchors, `created_at`).
So the genuinely new work is: (1) reuse the existing all-era **decoders**, (2) write an
era-aware **projection** from each era's tx → the indexer's `Match` model, (3) wire it
into the two ingest paths. No consensus, no validation.

The node plans already name this synergy: *"share the all-era decoders with bean-index
so queryable history and validated history are one decoder set, two consumers"*
(sync-from-genesis §9).

> **Validating counterpart.** The node-side mirror of this plan is
> `lode/plan/staking-ledger-from-genesis.md` (branch `work/honest-enforcing`) — the
> from-genesis full-`LedgerState` replay (staking + governance) that *certifies* recurring
> RATIFY. Same all-era decoders, **validating** consumer; this plan is the **queryable**
> consumer. Its replay is the oracle for the §3 step-7 UTxO cross-check. *(Inline-code, not
> a link, because that plan is on another branch; upgrade to a link once both land on master.)*

**The payoff:** full provenance the snapshot bootstrap cannot give — real
`first_mint_slot` (Mary+), real handle history (Babbage+), pool-metadata anchors from
Shelley, real per-output `created_at`, and (with a full Byron→Conway fold) a complete
UTxO with no snapshot.

## 2. What exists to reuse

| Decoder | Module | Covers |
|---|---|---|
| `ByronBlock` / `ByronTx` / `ByronAddress` | `ledger-byron` | Byron blocks, txs, bootstrap addresses |
| `SegwitBlock` (+ `TPraosHeader`/`PraosHeader`) | `consensus` | Shelley→Conway segwit block envelope |
| `ConwayTx.decodeBody(preConway)` | `ledger-conway` (already a bean-index dep) | Shelley→Babbage tx bodies (lenient) |
| `BlockView` (era-aware via the `Era` registry) | `network-protocols` (already a dep) | block-envelope era dispatch |

All sit **below** `node-app` — so bean-index (a leaf) can depend on them. `MultiEraReplay`
(node-app) is the *validating* orchestrator and must **not** be depended on (upward edge);
the indexer builds a decode-only path from the era decoders directly.

## 3. Backward — full from-genesis indexing (step by step)

1. **Module wiring.** Add bean-index deps on `ledger-byron` + the segwit block-body
   decode (`consensus` or an extracted facade). Keep all edges downward
   (`check-dependency-direction.sh`); never `node-app`.
2. **Decode-only facade.** Extract a shared "block bytes → era-tagged txs" decoder only when a
   real second consumer requires a capability-specific contract; the retired catch-all
   `ledger-api` placeholder is not such a seam. Reuse `BlockView` +
   `ConwayBlockBody`/`SegwitBlock`/`ByronBlock`.
3. **Era → `IngestBlock` projection** (the core new work). Map each era's tx to the
   `Match` model (which already carries address/coin/assets/datum/script — pre-era
   fields stay empty):
   - **Byron:** outputs `(bootstrap address, coin)`, no assets/datum/script/cert;
     `TxId = Blake2b256(verbatim tx)`. UTxO-only.
   - **Shelley→Mary:** coin-only → multi-asset (Mary); certs (pool registration →
     **pool-metadata anchors from Shelley**, stake delegation).
   - **Alonzo→Babbage:** + Plutus scripts, datums, collateral, redeemers.
4. **Wire into ingest.** In `ImmutableDbBackfill` + `N2nBlockSource`, replace the
   `isConway()` skip with era-dispatch decode→project (the N2N wire era-tag drives it).
5. **Provenance-complete projections.** Asset supply + **real first-mint slot** (Mary+),
   handle history with **real slots** (Babbage+), pool anchors from **Shelley**, real
   `created_at` every output, DRep/gov anchors (Conway, unchanged).
6. **UTxO completeness / mode.** A full Byron→Conway fold yields the complete UTxO with
   no snapshot. Add a `--from-genesis` mode to `BeanIndexMain` (keep `--snapshot` for
   fast boot; the two are complementary — snapshot for the UTxO set, from-genesis for
   provenance).
7. **Tests + gates.** Per-era projection unit tests (Byron output→Match, Shelley
   pool-reg→anchor, Mary mint→supply, Alonzo datum/script) + an **oracle cross-check**:
   the indexer's from-genesis UTxO == the node's `MultiEraReplay` UTxO == a cardano-node
   ledger snapshot (the method already proven on Preview, 0 mismatches).
8. **Scale — DONE.** Decode-only is faster than the node's validating replay (no
   witness verify). The genesis-scale index is **off heap**: `storage.OffHeapHashMap`
   (a mutable, file-backed memory-mapped hash map/multimap — `put`/`add`/`getAll`,
   never holding an entry on the Java heap) backs `OffHeapIndex`, which holds the
   matches + all 8 secondary indexes + side tables off heap. `--off-heap-dir` folds
   the whole `--immutabledb` from genesis into it (bounded heap, the OS pages the
   sparse map files) and serves every surface through the new `QueryIndex` interface
   (both `InMemoryIndex` and `OffHeapIndex` implement it). A differential test pins
   the projection equal to the on-heap index. (ADR-0006: this is the index's half of
   the off-heap milestone; the node's LedgerDb store is the separate other half.)

## 4. Forward — Dijkstra (step by step)

Gated on the Dijkstra ledger CDDL **freezing** (spec pre-freeze; mainnet fork ~2027) —
track, don't build against a moving target (dijkstra-hardfork §7).

1. *(node, on freeze)* land `ledger-dijkstra`: `DijkstraBlockBody` (CIP-176
   non-segregated), `DijkstraTx.decodeBody` (keys 14 `guards`, 23/25/26), map-only
   redeemers, the new flat body-hash.
2. **Indexer:** add the era-7 dispatch in `N2nBlockSource`/`ImmutableDbBackfill`; project
   Dijkstra txs → `Match` (outputs ≈ identity; index `sub_transactions` outputs; V4
   scripts as scripts). Survive the boundary first (decode+project, no validation needed
   for indexing) — the node's M7.1 "follow" tier mirror.

## 5. Related indexer gaps (adjacent, not from-genesis)

- **Ogmios firehose block store — DONE.** `nextBlock` streams whole blocks from a
  `BlockStore`, previously wired only from `--immutabledb` (a snapshot+follow deployment
  had none, so it handshook but streamed no blocks). Now `N2nBlockSource` populates a
  bounded `InMemoryBlockStore` (10k) from the live follow and `BeanIndexMain` backs the
  firehose with it — the tip streams without `--immutabledb` (full history still needs it).
  `findIntersection` still ignores the requested points (snaps to tip) — tighten next.
- **Anchor-archive seeding** (pool/DRep/gov from the snapshot ledger state) — the
  pool-metadata half is done ([bean-index-roadmap.md](bean-index-roadmap.md)); DRep/gov
  remain. Orthogonal to from-genesis (from-genesis gets them from the blocks directly).

## 6. References
- Node backward plan: [sync-from-genesis.md](sync-from-genesis.md) (M8, the decoders +
  validating replay this reuses).
- Node forward plan: [dijkstra-hardfork.md](dijkstra-hardfork.md) (M7).
- Era registry: `network-protocols/.../era/Era.java` ([ADR-0012](../decisions/0012-era-agnostic-architecture.md)).
- Indexer: [ADR-0011](../decisions/0011-bean-index-component.md) ·
  [bean-index-roadmap.md](bean-index-roadmap.md) · [research/indexer/bean-index.md](../research/indexer/bean-index.md).
- Snapshot-vs-from-genesis trade-off: [../../bean-index/README.md](../../bean-index/README.md).
