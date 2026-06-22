---
type: Plan
title: "bean-index — remaining-work roadmap (post-implementation)"
---

# bean-index — remaining-work roadmap

- **Status:** the `bean-index` module is **implemented + tested** ([ADR-0011](../decisions/0011-bean-index-component.md),
  grounding in [research/indexer/bean-index.md](../research/indexer/bean-index.md)). This doc tracks what is
  *left*, honestly bucketed by **what each item actually depends on** — not the vague "needs a live node" I
  first used.
- **Date:** 2026-06-20
- **Leios/Dijkstra support** (a distinct, larger workstream) has its own plan:
  [bean-index-leios.md](bean-index-leios.md) — bean-index is Conway-only today and skips
  Dijkstra blocks; that plan covers RB ledger ingest + the endorser-block/vote index.

## Progress — roadmap execution (2026-06-20)

**Landed (in-module, tested):**

- **Property tests** (jqwik): IndexSegment-vs-TreeMap differential; index rollback-idempotence.
- **Spend-redeemer attribution** — `Match.spentAt.redeemer` by sorted-input order (ledger RdmrPtr).
- **Block-bytes retention** — `BlockStore` SPI (`ImmutableDbBlockStore` on-disk / `InMemoryBlockStore` bounded).
- **Off-heap match store** — `MatchCodec` (byte-exact) + `SegmentMatchStore` over `storage.IndexSegment` (mmap);
  bean-index added to the ADR-0008 native-access allow-list.
- **Persistence + resume** — `IndexSnapshot` (off-heap matches + tip/supply; secondaries rebuilt on load).
- **Concurrency** — `InMemoryIndex.snapshot()` isolated lock-free read view (tested under concurrent ingest).
- **UtxoRPC** `FetchBlock`/`DumpHistory` (over `BlockStore`) + **`WatchTx`** (over a `ChainEventBus`) + `Pattern.matches`.
- **Kupo** `/metrics` (Prometheus); **CIP-25** `files()`; **CIP-26** registry HTTPS fetch (`Cip26Fetcher`).

**Landed + live-validated:**

- **Live N2N follower** (`N2nBlockSource`) — composed from `Mux.connectTcp` + `HandshakeClient` + `ChainSyncClient`
  + `BlockFetchClient` (no node-app dep). The gated IT **PASSED against the public Preview relay**: connected,
  handshook, chain-synced, block-fetched and decoded 50 live wire blocks with no error.
- **Oracle cross-check harness** (`OracleCrossCheck`) — diffs the index's unspent UTxO against an oracle's.

**Landed (2026-06-20, second pass) — the previously-documented seams, now all implemented + tested:**

- **Binary protobuf UtxoRPC transport (#29)** — `UtxoRpcServer` content-negotiates `Content-Type: application/proto`
  (Connect's binary unary transport) alongside JSON. A hand-written `Protobuf` codec + `U5cProto` encode the U5C
  messages against the canonical `utxorpc/spec` field numbers (`ReadTip`/`ReadUtxos`/`FetchBlock`/`DumpHistory`,
  leaning on the `native_bytes` raw-CBOR escape hatch) — byte-compatible without a protoc/grpc-java codegen toolchain
  the offline build can't fetch.
- **Ogmios WebSocket firehose + `submitTransaction` (#31/#37)** — `OgmiosWebSocketServer` hand-rolls RFC 6455 over a
  `ServerSocket` (the JDK has no WS server) and streams whole blocks (`findIntersection` + `nextBlock`, the
  `includeCbor` shape) from the `BlockStore`. The JSON-RPC dispatch is shared with the HTTP bridge via `OgmiosRpc`;
  `submitTransaction` proxies to a wired `TxSubmitter`.
- **Native-script bodies in `/scripts` (#33)** — `WitnessSet.NativeScriptWitness` retains the raw native-script CBOR
  (the bytes the scriptHash is over); `InMemoryIndex` indexes it verbatim.
- **Tx submit/eval (#37) + reward/stake/treasury via LSQ (#38)** — a pure `N2cClient` over a node's local Unix socket,
  composed only from `network-mux` + `network-protocols` (no `node-app`/`bean-wallet` dep, so bean-index stays a
  leaf): `submitTx` (LocalTxSubmission) + `LsqQueries` (QueryIfCurrent encoders for pparams/stake-distribution/
  delegations+rewards/utxo). The live connection is gated on a node socket (darwin-2's is host-local).
- **Production DEX (#40) / NFT-marketplace (#41) adapters** — `MinswapV2Adapter` (datum reserves + MSP auth NFT),
  `SundaeSwapV3Adapter` (value reserves − protocol fees), and the `jpgStoreV3Decoder` (payouts + implicit fee), each
  against the protocol's verified datum schema + mainnet identifiers (SundaeSwap's script hash flagged
  parameter-dependent).
- **Kupo `--prune-utxo` + runtime `PUT/DELETE /patterns`** — landed in the first pass (#34).
- **bean-wallet gap-backfill (#42)** — `IndexBackfillClient` HTTP-queries bean-index's `/matches/{address}` (with a
  minimal `IndexJson` reader, since `bean-wallet` can't compile-depend on `bean-index` — an upward edge).

**Everything in this roadmap is now implemented + tested.** Remaining open work is purely *live validation* against a
node (the N2C connection + DEX/NFT mainnet data + the oracle cross-check soak), which is environment-gated, not
code-gated.

## Post-implementation follow-ups (2026-06-22)

Surfaced after the roadmap above shipped — partly *features added beyond it*, partly *gaps found while
validating on live data* (the oracle per-entry diff, the from-genesis-vs-snapshot analysis).

### Beyond the roadmap, now on master (implemented + tested)

- **Snapshot bootstrap** (`SnapshotBootstrap`, `--snapshot`) — seed the index from a Conway ledger
  snapshot in seconds instead of folding the chain; the only route to a *complete* UTxO on a chain
  with pre-Conway history (bean-index is Conway-only). Trade-offs:
  [bean-index/README.md](../../bean-index/README.md); timing:
  [research/performance/from-genesis-sync-timing.md](../research/performance/from-genesis-sync-timing.md).
- **Off-chain metadata anchor archive** (Workstream E, `anchor/`) — pool/DRep/governance anchors →
  content-addressed blobs + a ClickHouse/JSONL sink, folded off the `ChainEventBus`.
- **Historical `$handle`→address index** (Workstream F, `HandleIndex`) — slot-granular, rollback-aware.

### Snapshot-bootstrap projection seeding (partly done)

A snapshot gives the complete UTxO, but the *derived* projections start empty at the snapshot point.
Seeding the **UTxO-derivable** ones is **done** (2026-06-22):

- **Asset supply** — summed from the snapshot UTxO holdings (= Σmints−Σburns, *exact*, not
  circulating-only).
- **Handle index** — `HandleIndex.seedFromSnapshot` from the snapshot's handle-policy outputs.

**Remaining:**

- **Anchor-archive seeding from the ledger state** — populate `LedgerProjection`'s pool/DRep/governance
  anchors from the snapshot `state` file, so the archive isn't blind to pre-snapshot registrations.
  Needs new `SnapshotLoader` extraction (pool metadata anchors from the PState pool params; DRep
  anchors from `rawVState`; governance anchors from `rawConwayGovState`) + a settled
  `LedgerProjection.seedFromSnapshot`. Overlaps Workstream E.
- **`created_at` provenance** — a UTxO snapshot has no per-output creation slot; outputs are anchored
  at the snapshot point. Unfixable without block history (a from-genesis fold). Documented.

### Perpetual / process

- **DEX/NFT adapter coverage** (#18/#19) — a framework + worked adapters, not an exhaustive set. Can
  adapters be data-driven instead of per-protocol Java? Analysis + a hybrid proposal (descriptor DSL
  for the AMM majority + a discovery feed + the native escape hatch):
  [research/indexer/adapter-dsl.md](../research/indexer/adapter-dsl.md).
- **#21 rule-7 tech-debt ritual** — repo-wide sweep; the one non-green `verify-rules` item.

## The correction — what actually needs a node

Most remaining work is **in-module** (no node). Of the genuinely node-coupled items, all can run against the
**Preview bean node on `aarch64-darwin-2.lan`** — and the live-follow client does **not** require depending on
`node-app`: the **N2N** chain-sync + block-fetch primitives (`ChainSyncClient`, block-fetch, mux/handshake) live
in `network-mux` / `network-protocols`, which bean-index already depends on. Only the **N2C** LocalChainSync
*client* (local Unix socket) lives in `node-app`. So the buckets are:

| Bucket | Depends on | How to test |
|---|---|---|
| **1. In-module** | nothing external | unit / in-process HTTP |
| **2. Node-coupled** | a node — use **darwin-2** (Preview) | integration vs darwin-2 (also the oracle) |
| **3. External data** | GitHub / **mainnet** chain data | fixtures + opt-in live |
| **4. Repo / process** | — | — |

---

## Bucket 1 — In-module (no node, no external data)

Buildable and unit/HTTP-testable today, entirely within `bean-index` (+ `storage`).

1. **Binary gRPC/HTTP-2 UtxoRPC transport.** Add the protobuf + grpc-java codegen (Maven-fetched protoc, no nix
   dep), vendor the `utxorpc.v1alpha` protos, serve the existing `UtxoRpcService` over HTTP/2 protobuf.
   *Build-toolchain only — no node.* (Connect-JSON transport is done.)
2. **UtxoRPC `watch` module (`WatchTx`).** A server-stream of confirmed txs matching a `TxPredicate`, fed by a
   pub/sub over the ingest `ChainEvent` stream (apply/undo). Served from the index — no node.
3. **UtxoRPC `sync` `FetchBlock`/`DumpHistory`.** Needs **block-bytes retention** (the index keeps tx bytes, not
   whole blocks): add a `block-hash → bytes` store to ingest (or read from a co-located `ImmutableDb`). No node.
4. **Ogmios WebSocket transport + firehose framing.** The WS server + JSON-RPC framing is pure in-module; the
   chain-sync firehose (`nextBlock`) reuses the block-retention from (3). *(Only `submitTransaction` is node-coupled — see Bucket 2.)*
5. **Off-heap backing.** Wire the secondary indexes onto `storage.IndexSegment` (mmap) for the small-footprint
   goal at scale (currently in-memory); add bean-index to the `--enable-native-access` allow-list then.
6. **Persistence / resume.** Snapshot the index to disk + resume from a checkpoint (mirror `WalletTxIndex`);
   today the index is in-memory only.
7. **Spend-redeemer attribution.** Populate `Match.spentAt.redeemer` / Kupo `spent_at.redeemer` via
   redeemer-pointer resolution (currently `null`).
8. **Native-script bodies in `/scripts`.** Re-encode native scripts into `script-by-hash` (currently Plutus +
   reference scripts only).
9. **Kupo completeness.** `--prune-utxo` mode, runtime `PUT/DELETE /patterns` (forced rollback-backfill),
   `DELETE /matches`, `/metrics` (Prometheus), NDJSON streaming for large `/matches`.
10. **Concurrency.** A copy-on-write / snapshot read view so queries don't serialize against ingest under the
    single-writer lock.
11. **jqwik property tests.** The `propertyTest` source set is empty for bean-index — add differential /
    round-trip properties (ingest↔query, rollback idempotence, IndexSegment vs TreeMap at scale).
12. **CIP-25/68 depth.** `files[]` / media arrays; CIP-68 `extra`/version edge cases.

## Bucket 2 — Node-coupled (run against the Preview bean on `aarch64-darwin-2.lan`)

These need *a* node; darwin-2 is both the data source and the cross-check oracle.

13. **Live N2N `BlockSource`.** Implement `ChainSyncFollower.BlockSource` that connects to darwin-2's relay
    (handshake + mux + N2N chain-sync headers + block-fetch bodies — all primitives in `network-mux`/
    `network-protocols`, **no `node-app` dependency**), decodes blocks via the existing `BlockView` path, and
    feeds `ChainSyncFollower`. Integration-test the live catch-up from genesis/snapshot to the Preview tip.
    *(A co-located N2C source is the alternative when bean-index runs on darwin-2 itself; that client is in node-app.)*
14. **Tx submit / eval.** UtxoRPC `SubmitTx`/`EvalTx`, Ogmios `submitTransaction`/`evaluateTransaction` — proxy
    to darwin-2's N2C LocalTxSubmission/eval.
15. **Tier-2 reward amounts / stake distribution / treasury.** Query darwin-2's LSQ
    (`rewardAccountSummaries`, `liveStakeDistribution`, `treasuryAndReserves`) to fill the values the chain-event
    projection deliberately doesn't re-derive.
16. **End-to-end oracle cross-check.** Backfill bean-index from darwin-2's `ImmutableDb` + live-follow, then
    diff its `/matches`, `query utxo`, asset holders/supply, and Tier-2 views against darwin-2's own LSQ — the
    same chain-as-oracle method the node uses elsewhere. This is the real "is the index correct on live data" gate.

## Bucket 3 — External data (GitHub / mainnet)

17. **CIP-26 live registry fetch.** Pull `cardano-foundation/cardano-token-registry` mapping files (HTTPS) +
    verify the property signatures. *(Parser + overlay are done; only the fetch is external.)*
18. **Production DEX adapters.** Minswap V1/V2, SundaeSwap V3, WingRiders V2, Splash, MuesliSwap — each protocol's
    live script addresses + exact datum schema (from its contract repo). These are largely **mainnet**
    deployments (Preview has few/none), so real validation uses captured datum fixtures + opt-in mainnet data;
    the adapter *code* is in-module. *(Framework + a worked CPMM pricer are done.)*
19. **Production NFT-marketplace adapters.** jpg.store V1/V2/V3 (+ others): per-version script addresses,
    payout-datum decode, sale-vs-cancel classification, V2 double-satisfaction. *(Floor logic + a worked decoder are done.)*

## Bucket 4 — Repo / process

20. **bean-wallet gap-backfill.** Wire the wallet to backfill its history gap from bean-index (the ADR's first
    internal consumer; cross-module, not external).
21. **Rule-7 tech-debt ritual.** Repo-wide (commits since the last sweep > 50) — the only non-green
    `verify-rules` item, orthogonal to this work.
22. **Integrate `work/bean-index-adr` → master.** Rebase + ff at the owner's checkpoint.

---

## Suggested order

1. Bucket 1 quick wins that harden correctness: **#11 property tests**, **#7 redeemer attribution**, **#3 block
   retention** (unlocks #2/#4 firehose).
2. **#13 live N2N follow against darwin-2** + **#16 oracle cross-check** — the highest-value proof the index is
   correct on real Preview data.
3. **#5 off-heap backing** for the footprint goal; **#1 binary gRPC** for full U5C wire parity.
4. Bucket 3 adapters + CIP-26 fetch as ecosystem coverage grows.
