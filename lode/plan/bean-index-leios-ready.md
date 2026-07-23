---
type: Plan
title: "Leios-ready bean-index — staged implementation plan"
---

# Leios-ready bean-index — staged implementation plan

Date: 2026-07-01

Implementation update on 2026-07-01:

- WP1 domain contract is implemented under `bean-index/src/main/java/com/zw3rk/bean/index/leios`.
- WP3 object-store backend slice is implemented with `InMemoryLeiosIndex` and standalone `RocksDbLeiosIndex`.
- WP6 API slice is implemented for Ogmios JSON-RPC and Rich REST.
- WP7 runtime store/API wiring is implemented for memory and RocksDB stores, including optional
  live Leios follower startup after APIs are ready.
- WP2 staged Dijkstra canonical ingest is implemented for Praos-shaped six-segment ranking blocks with opaque cert carriers; final frozen-CDDL Dijkstra validation remains gated.
- WP5 on-chain raw RB cert projection is implemented from chain events into `LeiosIndex`.
- WP8 ADR is drafted in [bean-index-leios-index-view-adr.md](bean-index-leios-index-view-adr.md).
- WP4 mux-boundary readiness, current-CIP value/message codecs, the index wire adapter, and
  dedicated live EB/vote follower MVP are implemented behind provisional wire IDs; final
  production compatibility and WP9 semantic speculative projections remain outstanding.

Operational update on 2026-07-02:

- RocksDB projection manifest drift is fixed for the canonical projection bundle: stale sidecars
  replay from `ImmutableDB` to `index.tip()`, explicit `--rocksdb-repair-projections` is available,
  and live checkpoints persist every configured slot/time interval plus shutdown.
- `idx.kalxas.com` preview was repaired and restarted on RocksDB with `projections=seeded`; the
  temporary `BEAN_BACKEND=lsm` systemd drop-in was removed. LSM remains fallback/comparison only.
- A native-access shutdown race in `RocksDbIndex` was root-caused and guard-railed by synchronizing
  the public native-facing API surface, with regression coverage for new public methods and
  concurrent mixed reads during close.

## Target

Make `bean-index` Leios-ready in stages:

1. First ship canonical Dijkstra ingest plus raw Leios EB/RB/vote/cert indexing.
2. Keep existing `QueryIndex` APIs canonical-only.
3. Expose Leios through a separate `LeiosIndex` and Leios-specific APIs.
4. Defer full speculative ledger-equivalent projections until the Dijkstra validator and Leios CDDL/wire formats are stable.

Do not blind-merge `leios-m8`. Port selected concepts and tests from the prototype branches after re-reading the current code and re-pinning the current external spec.

## Grounding

Baseline branch at the start of this plan:

- No Leios implementation exists under main source packages before this plan's first slice.
- `MultiEraBlockDecoder` decodes Byron through Conway and has Dijkstra awareness only where current branch already added it.
- `N2nBlockSource` live-follows the currently supported canonical chain only.
- `RocksDbIndex` is a single canonical-view store with many secondary projections.
- `leios-m8` and `leios-m8-rebased` are useful prototype sources, not merge bases.

Current implementation status is tracked in the work-package evidence below; the tree now contains
the additive Leios domain, stores, APIs, Dijkstra carrier decode, protocol codecs, and adapter.

External spec state checked on 2026-07-01:

- CIP-0164 is still Proposed and actively updated.
- The Leios roadmap says the Dijkstra era definition includes Leios and that node implementation/conformance must mature before hard-fork readiness.
- The current CIP page includes Appendix B CDDL for ranking blocks, EBs, votes, and certificates,
  but the CIPs repository still has active CIP-0164 update motion: `#1167` merged protocol
  refinements on 2026-06-09, and `#1213` remains open/confirmed after opening on 2026-06-19.
  Every production wire/schema port must therefore be re-pinned before enablement.

See the WP0 gate note for exact source branch commits and spec links: [bean-index-leios-ready-wp0.md](bean-index-leios-ready-wp0.md).

## Architecture Decisions

- Keep existing `QueryIndex` APIs canonical-only. Do not expose speculative Leios state through `queryLedgerState/utxo`, Kupo, UtxoRPC, asset leaderboards, handles, or DEX routes in v1.
- Add a separate `LeiosIndex` abstraction with:
  - `InMemoryLeiosIndex` for unit tests and short dev runs.
  - `RocksDbLeiosIndex` for production, in its own RocksDB directory, not inside `RocksDbIndex` column families.
- First-class APIs are both Ogmios JSON-RPC and Rich REST.
- Add runtime flags:
  - `--leios`
  - `--leios-store=rocksdb|memory`, default `rocksdb`
  - `--leios-dir=<dir>` required for `--leios-store=rocksdb`
  - `--leios-relay-host`
  - `--leios-relay-port`
  - `--leios-relay-magic`
  - `--leios-retention-slots`
- Introduce design-only `IndexViewId` now, but do not dimension existing keyspaces until the speculative-projection design is approved.

## WP0: Branch Archaeology And Spec Pin

Status: first pass complete in [bean-index-leios-ready-wp0.md](bean-index-leios-ready-wp0.md).

Deliverables:

- Compare `leios-m8`, `leios-m8-rebased`, and current branch for Leios files.
- Produce import matrix: keep, rewrite, discard.
- Re-pin CIP-0164, mini-protocol shape/IDs, EB/vote/cert CBOR, and Dijkstra RB body/header fields before any wire parser work.
- Gate: written note naming exact source branch commits and external spec dates.

## WP1: Leios Domain Contract

Status: implemented and covered by focused unit tests.

Deliverables:

- Define normalized records:
  - EB
  - EB tx refs
  - vote
  - EB decode rate
  - RB cert footprint
  - follower status
  - stats and voter participation rows
- Define `LeiosIndex` writes:
  - `putEb`
  - `putVotes`
  - `putEbTxs`
  - `putDecodeRate`
  - `putRbCert`
  - `rollbackTo`
  - `pruneBeforeSlot`
- Define queries:
  - EB by slot/hash/range
  - votes by EB
  - voter participation range
  - tx refs by EB
  - RB certs by range/hash
  - stats/status
- Require defensive byte-array copying and stable ordering.
- Gate: pure unit tests for equality, copying, ordering, validation, pruning, and rollback.

Evidence:

- `LeiosRecordsTest`
- `InMemoryLeiosIndexTest`
- focused command:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.leios.*'`
- Voter participation is vote-slot based and does not require the voted EB to be present in the
  queried EB slot range.

## WP2: Dijkstra Canonical Ingest

Status: staged implementation complete for the Leios prototype ranking-block shape; final frozen-CDDL Dijkstra semantics remain gated.

Deliverables:

- Extend `IngestBlock` with optional RB Leios carrier while preserving current `protoMajor/protoMinor` constructors.
- Add a shared decoder that accepts Conway and Dijkstra ranking blocks.
- For Dijkstra:
  - parse Praos-shaped header fields,
  - verify body hash over the correct body representation,
  - decode canonical transactions where the current pinned format permits,
  - carry trailing Leios cert segments opaquely.
- Update `ImmutableDbBackfill.conway()` to delegate to an era-neutral path for Conway plus Dijkstra tail folds.
- Update `MultiEraBlockDecoder.allEras()` so from-genesis continues Byron through Conway and also accepts Dijkstra.
- Update live `N2nBlockSource` to accept parsed Conway/Dijkstra headers and bodies.
- Gate:
  - synthetic Dijkstra fixture tests,
  - real golden RB fixture if available,
  - Conway to Dijkstra boundary test,
  - rollback test,
  - body-hash mismatch skip/fail policy test.

Evidence:

- `BlockHeader` and `BlockView` parse Conway and Dijkstra as Praos-shaped ranking blocks while keeping Conway-only assertions strict.
- `CardanoBlockDecode` verifies body hash, decodes the first four body segments as Conway-style tx segments, and carries trailing Leios/Peras cert segments opaquely.
- `ImmutableDbBackfill.conway()` delegates to `cardano()` for Conway plus guarded Dijkstra tail folds.
- `N2nBlockSource` accepts parsed Conway/Dijkstra ranking-block headers and bodies.
- `MultiEraBlockDecoder` reads the outer block arm before full decode so malformed/truncated Dijkstra continues to skip cleanly.
- `MultiEraBlockDecoderTest.allErasAcceptsValidDijkstraRankingBlock` covers the staged all-era
  Dijkstra path, while malformed/minimal arm-8 blocks still skip cleanly.
- `MultiEraBlockDecoderTest.allErasSkipsDijkstraBodyHashMismatch` covers body-hash mismatch at
  the all-era decoder seam.
- `InMemoryBlockStore.rollbackToPoint` and `BeanIndexMain.subscribeTipBlockRollback` keep the
  live volatile whole-block window rollback-coupled with chain events, so Ogmios/UtxoRPC do not
  serve stale live-followed blocks after a rollback.
- Tests: `DijkstraIngestTest`, `MultiEraBlockDecoderTest`, `BlockHeaderTest`, and `BlockFetchCodecTest`.
- `DijkstraIngestTest.ingestorRollsBackDijkstraRbCertProjectionToConwayPoint` covers a
  Conway-to-Dijkstra roll-forward boundary and rollback through `IndexIngestor` plus
  `LeiosChainProjector`.
- `BlockStoreTest.chainRollbackEventsPruneVolatileTipBlocks` covers the live block-store rollback
  subscription.

## WP3: Leios Object Store Backends

Status: backend slice implemented; follower-driven retention scheduling is covered by
`LeiosEbFollower`.

Deliverables:

- Implement `RocksDbLeiosIndex` with schema version metadata and column families for:
  - EB by hash,
  - EB by slot,
  - tx refs,
  - votes by EB,
  - votes by slot,
  - decode rates,
  - RB certs,
  - status.
- Keep `InMemoryLeiosIndex` equivalent to RocksDB behavior.
- Retention deletes off-chain EB/vote/tx-ref/decode rows older than `highWaterSlot - retentionSlots`.
- On-chain RB certs remain canonical-chain rollback-coupled.
- Persist follower high-water, counts, schema version, last reconnect, and last error.
- Gate:
  - in-memory vs RocksDB equivalence tests,
  - reopen persistence test,
  - retention test,
  - rollback test,
  - schema mismatch failure test.

Evidence:

- `RocksDbLeiosIndex` owns a separate RocksDB directory and refuses non-empty unmarked directories.
- Column families: `meta`, `ebByHash`, `ebBySlot`, `txRefsByEb`, `votesByEb`, `votesBySlot`, `decodeRates`, `rbCertByBlockHash`, `rbCertByPoint`, `status`.
- `RocksDbLeiosIndexTest` covers parity, reopen, duplicate delivery, batched vote-count regression, vote-slot participation, retention pruning, same-slot rollback including lower-hash stale forks, schema/backend mismatch, directory marker guard, and idempotent close.

## WP4: Leios Wire/Follower Port

Status: mux-boundary readiness, current-CIP value/message codecs, index wire adapter, and a
dedicated live follower MVP are implemented behind provisional wire IDs. Production live-follow
enablement still requires re-pinning final wire IDs, tag CDDL, fetch bitmap semantics, and protocol
size limits.

Deliverables:

- Port only the minimum `network-protocols` Leios classes needed for EB notify/fetch/votes.
- Port or rewrite `LeiosWireAdapter` so all wire-specific types stop at the adapter boundary.
- Run the EB follower on a dedicated N2N connection. Do not share the main chain-sync/block-fetch connection.
- Fetch EB tx bodies best-effort.
- Record `decodedTxs/totalTxs`.
- Never fail indexing because EB tx bodies are synthetic or undecodable.
- Gate:
  - loopback mux test,
  - reconnect/backoff test,
  - duplicate-delivery dedupe test,
  - bounded-batch test.

Evidence:

- `MiniProtocolId` declares provisional Leios N2N ids:
  - `LEIOS_ANNOUNCE=16`
  - `LEIOS_BLOCK_NOTIFY=17`
  - `LEIOS_FETCH=18`
  - `LEIOS_VOTES=19`
- `Mux.N2N_PROTOCOLS` admits 16..19 while keeping the 11..15 gap and unrelated unknown ids rejected.
- `MuxProtocolGuardTest` covers provisional Leios admission for announce, block-notify, fetch, and
  votes, plus gap rejection.
- `MuxIngressCapTest` records the current generous ingress cap for all four provisional Leios ids
  while final protocol limits are still unpinned.
- `MuxLoopbackTest` now drains concurrent channels while writers are active, avoiding
  `PipedInputStream` writer-thread liveness false failures in the mux gate.
- `network-protocols/.../leios` contains current-CIP codec records for:
  - `EndorserBlock`
  - `LeiosVote`
  - `LeiosCertificate`
  - `LeiosAnnounce`
  - `LeiosVotes`
  - `LeiosBlockNotify`
  - `LeiosFetch`
- `network-protocols/.../leios` also contains initiator/responder wrappers for all four provisional
  Leios mini-protocols:
  - `LeiosAnnounceClient` / `LeiosAnnounceServer`
  - `LeiosVotesClient` / `LeiosVotesServer`
  - `LeiosBlockNotifyClient` / `LeiosBlockNotifyServer`
  - `LeiosFetchClient` / `LeiosFetchServer`
- `LeiosCodecTest` locks in the current Appendix B/IER shapes and catches prototype drift:
  - EB is `[omap]`, not the old bare map.
  - vote is `[slot, ebHash, voterId, signature]`, not old persistent/non-persistent tagged arms.
  - block notify offers carry `(slot, ebHash, blockHeight)`.
  - fetch tx selection is an opaque compressed-bitmap byte string until upstream freezes it.
- `EndorserBlock` preserves raw inbound EB CBOR and `LeiosFetch.Block` embeds it verbatim, so EB
  hashes can be computed over exact wire bytes instead of canonical re-encoding.
- `CborReader.copyBytes(start,end)` supports exact-byte capture for nested protocol values whose
  hashes depend on inbound CBOR representation.
- `LeiosMiniProtocolLoopbackTest` runs announce, votes, block-notify, and fetch over real mux
  channels using provisional IDs 16..19 and includes negative role coverage for a peer sending
  `RequestNext` back to the votes client.
- `LeiosBackoffPolicy` and `ReplaySafeBlockSource` provide deterministic reconnect backoff and
  duplicate replay suppression for the later live follower.
- `ReplaySafeBlockSourceTest` includes a same-slot competing-hash rollback regression so replay
  suppression cannot hide a legitimate same-slot reorg delivery.
- `LeiosWireAdapter` converts `network-protocols` EB announcements/offers, fetched EBs, tx
  references, votes, and decode rates into normalized `LeiosIndex` records.
- `LeiosWireAdapterTest` verifies advertised EB hash checks, exact raw EB CBOR preservation,
  transaction-reference ordering, voter-id key stability, and adapter-boundary validation.
- `LeiosEbFollower` opens a dedicated N2N mux connection with the strict N2N protocol allow-list,
  negotiates handshake independently of canonical chain-sync, consumes block-notify offers, fetches
  EBs in bounded batches, indexes EB rows/tx refs/decode rates/votes, updates status, applies
  retention, and closes its active mux on shutdown.
- `BeanIndexMain.RuntimeLeios` now constructs the optional follower, starts it after APIs are
  serving, and closes it before the Leios store.
- `LeiosFollower` is the runtime lifecycle boundary, allowing startup/shutdown order to be tested
  without opening a relay connection.
- `LeiosEbFollowerTest` covers notify→fetch→index, vote indexing, duplicate-offer dedupe,
  bounded-batch fetch, best-effort extra tx body handling, retention pruning, configuration
  validation, reconnect/backoff status and logs, real vote-stream failure propagation, blocked
  notify-session teardown after vote-stream failure, retry after transient fetch miss, operational
  EB/vote/decode/RB-cert/retention/error log content, and idempotent shutdown.
- `LeiosEbFollowerTest.runOnceIndexesOverRealMuxConnection` drives the production `runOnce()` path
  over a real loopback socket mux with handshake, block-notify, fetch, and votes servers. It caught
  and now guards the vote-stream shutdown race where closing the mux before vote `Done` could surface
  as a follower failure.
- `LeiosFetchClient.blocks` rejects peers that return more EB blocks than requested; the loopback
  mux tests include that over-reply regression.
- `LeiosFetchClient` uses a bounded response deadline for block and tx fetch replies so a peer
  cannot keep the follower blocked forever after accepting a fetch request.
- `README.md` and `lode/runbooks/bean-sentry-indexer-box.md` document the staged Leios plan,
  runtime flags, API surfaces, preview/testnet invocation shape, and provisional-wire caveat.
- Prototype import matrix and next-step constraints: [bean-index-leios-ready-wp4.md](bean-index-leios-ready-wp4.md).

## WP5: On-Chain RB Cert Projection

Status: implemented for opaque raw RB cert footprints.

Deliverables:

- Feed RB Leios carrier data from canonical ingest/chain events into `LeiosIndex`.
- Store cert presence/raw bytes keyed by slot plus block hash, with range index by slot.
- Roll back cert rows when the canonical RB chain rolls back.
- Do not parse cert internals or infer certified EB hash until the cert CDDL is pinned.
- Gate:
  - cert present/null tests,
  - same-slot reorg test,
  - rollback-to-origin test,
  - RocksDB reopen test.

Evidence:

- `IngestBlock` carries `Optional<RbLeios>` while preserving existing constructors.
- `LeiosChainProjector` subscribes to canonical chain events and writes `LeiosRbCert` rows on roll-forward.
- `LeiosIndex.rollbackToOrigin()` clears rollback-coupled RB cert rows in memory and RocksDB backends.
- Runtime Leios assembly subscribes the projector to the chain event bus when Leios is enabled.
- Tests: `LeiosChainProjectorTest`, `BeanIndexLeiosRuntimeTest`, `RocksDbLeiosIndexTest`.
- `InMemoryLeiosIndexTest`, `RocksDbLeiosIndexTest`, and `LeiosChainProjectorTest` include
  a same-slot lower-hash rollback regression so stale fork cert rows cannot survive merely because
  their hash sorts before the rollback target.

## WP6: API Surfaces

Status: implemented for raw Leios object-store queries.

Ogmios JSON-RPC methods:

- `queryLeios/endorserBlocks`
- `queryLeios/endorserBlock`
- `queryLeios/votes`
- `queryLeios/voterParticipation`
- `queryLeios/ebTxRefs`
- `queryLeios/onchainCerts`
- `queryLeios/status`

Rich REST routes:

- `GET /leios/ebs?slot=`
- `GET /leios/eb/{hash}`
- `GET /leios/eb/{hash}/votes`
- `GET /leios/eb/{hash}/tx-refs`
- `GET /leios/voters?from=&to=`
- `GET /leios/rb-certs?from=&to=`
- `GET /leios/status`

Disabled behavior:

- Leios disabled returns JSON-RPC `-32601`.
- Leios disabled returns REST `404` with a clear message.

Gate:

- JSON shape tests for both APIs.
- Disabled-state tests.
- Invalid-param tests.

Evidence:

- `LeiosApi` renders shared Leios JSON.
- `OgmiosRpc`, `OgmiosServer`, and `OgmiosWebSocketServer` accept an optional `LeiosIndex`.
- `RichHttpServer` exposes `/leios/*` routes and returns REST `404` when Leios is disabled.
- `OgmiosLeiosRpcTest` and `RichHttpServerLeiosTest` cover JSON shape, disabled behavior, and invalid params.
- `OgmiosLeiosRpcTest` and `RichHttpServerLeiosTest` include voter participation regressions so
  `queryLeios/voterParticipation` and `/leios/voters` count by vote slot rather than EB slot.
- Rich REST rejects negative Leios `slot/from/to` values and reversed ranges with HTTP `400`;
  Ogmios rejects negative and reversed Leios ranges with JSON-RPC `-32602`.
- API tests include invalid `queryLeios/onchainCerts` `blockHash` and invalid Rich REST
  `/leios/eb/{hash}/votes` plus `/tx-refs` hash subroutes.

## WP7: Runtime Wiring

Status: store/API lifecycle and optional live follower startup are implemented. The follower starts
after API serving and is closed before the Leios store.

Deliverables:

- Extend `BeanIndexMain.RuntimeProjections` or add `RuntimeLeios` for optional `LeiosIndex` and follower.
- Start Leios store before APIs.
- Wire Leios store into Ogmios and Rich servers.
- Start follower after APIs are ready.
- Close follower, RB cert projection, and RocksDB store cleanly and idempotently on shutdown.
- Add startup logs for:
  - store backend,
  - schema,
  - retention,
  - follower enabled,
  - API enabled.
- Gate:
  - `BeanIndexRunnerTest` or equivalent server wiring test with `--leios-store=memory`.
  - Smoke test with `--leios-store=rocksdb`.

Evidence:

- `BeanIndexMain.RuntimeLeios` supports `--leios`, `--leios-store=memory|rocksdb`, `--leios-dir`, `--leios-relay-*`, and `--leios-retention-slots`.
- `BeanIndexMain.Servers.start` wires the optional `LeiosIndex` into Ogmios HTTP, Ogmios WebSocket, and Rich REST.
- `BeanIndexLeiosRuntimeTest` covers disabled default, memory store config, default/explicit
  RocksDB directory requirements, unsupported store rejection, negative retention rejection,
  RocksDB store smoke, explicit follower startup, close-before-start safety, idempotent close, and
  follower→projection→store close ordering.
- `BeanIndexRunnerTest.wiresLeiosIntoOgmiosAndRichSurfaces` covers server wiring with an
  in-memory Leios store.
- `BeanIndexRunnerTest.wiresRocksDbLeiosIntoOgmiosAndRichSurfaces` covers the same Ogmios/Rich
  server wiring against a real `RocksDbLeiosIndex`.

## WP8: Dimensioned Projection Design Gate

Status: ADR drafted.

Deliverables:

- ADR/design note for later speculative projections:
  - `IndexViewId`: `canonical`, `observed`, `certified`, `speculative(candidateId)`.
  - Existing `QueryIndex` remains canonical.
  - New Leios-aware queries may request a view explicitly.
  - UTxO/asset/supply/holder projections need overlay or key-prefix dimensioning before speculative queries are allowed.
  - DEX, handles, and leaderboards stay canonical-only until explicitly dimensioned.
- Gate: design approved before any existing `RocksDbIndex` keyspace is changed.

Evidence:

- ADR draft: [bean-index-leios-index-view-adr.md](bean-index-leios-index-view-adr.md).

## WP9: Full Semantic Leios Indexing, Deferred

Depends on:

- WP8 approval,
- stable Dijkstra/Leios wire,
- byte-exact Dijkstra phase-1 validator.

Deliverables:

- Bind Leios EB application to ledger handles / multi-fork UTxO machinery.
- Add dimensioned overlays for:
  - UTxO,
  - spent outputs,
  - asset supply,
  - holder counts,
  - mint history,
  - handles,
  - DEX pools/trades,
  - ledger projection.
- Gate:
  - speculative-vs-sequential equivalence,
  - certified adoption equivalence,
  - rollback/prune memory bound,
  - API read consistency under concurrent ingest.

## Required Local Checks

Before remote validation:

- `nix develop --accept-flake-config -c gradle :bean-index:test`
- `nix develop --accept-flake-config -c gradle :network-protocols:test`
- targeted integration/loopback tests for Leios follower and APIs when those work packages land.
- existing RocksDB/LSM backend equivalence tests after `RocksDbLeiosIndex` lands.

Latest local verification on 2026-07-02:

- Semantic commit series:
  - `dcaf8c473 feat(network): add staged Dijkstra and provisional Leios codecs`
  - `0da3efdb2 feat(bean-index): add staged Leios indexer readiness`
  - `df0c68950 perf(bean-index): add Leios readiness profile tooling`
  - `a68404bb5 docs(bean-index): document staged Leios readiness`
  - `5cc00bc15 fix(bean-index): repair stale rocksdb projection bundles`
  - `8212c3450 fix(bean-index): make projection checkpoints crash-safe`
  - `594ad0da6 test(bean-index): compare projection restore with oracle`
  - `f06bbd217 fix(bean-index): guard rocksdb native access`
- `git diff --check`
- `nix develop --accept-flake-config -c gradle :network-mux:test`
- `nix develop --accept-flake-config -c gradle :network-mux:test :network-protocols:test :bean-index:test`
- Focused WP4 codec/helper selection:
  `nix develop --accept-flake-config -c gradle :network-protocols:test --tests 'com.zw3rk.bean.network.protocols.leios.LeiosCodecTest' :bean-index:test --tests 'com.zw3rk.bean.index.ingest.LeiosBackoffPolicyTest' --tests 'com.zw3rk.bean.index.ingest.ReplaySafeBlockSourceTest'`
- Focused WP4 protocol loopback:
  `nix develop --accept-flake-config -c gradle :network-protocols:test --tests 'com.zw3rk.bean.network.protocols.leios.*'`
- Focused adapter/follower/runtime replay selection:
  `nix develop --accept-flake-config -c gradle :network-protocols:test --tests 'com.zw3rk.bean.network.protocols.leios.*' :bean-index:test --tests 'com.zw3rk.bean.index.leios.LeiosWireAdapterTest' --tests 'com.zw3rk.bean.index.leios.LeiosEbFollowerTest' --tests 'com.zw3rk.bean.index.BeanIndexLeiosRuntimeTest' --tests 'com.zw3rk.bean.index.ingest.ReplaySafeBlockSourceTest'`
- Focused mux/protocol/follower selection:
  `nix develop --accept-flake-config -c gradle :network-mux:test --tests 'com.zw3rk.bean.network.mux.MuxProtocolGuardTest' --tests 'com.zw3rk.bean.network.mux.MuxIngressCapTest' :network-protocols:test --tests 'com.zw3rk.bean.network.protocols.leios.*' :bean-index:test --tests 'com.zw3rk.bean.index.leios.LeiosWireAdapterTest' --tests 'com.zw3rk.bean.index.leios.LeiosEbFollowerTest' --tests 'com.zw3rk.bean.index.BeanIndexLeiosRuntimeTest' --tests 'com.zw3rk.bean.index.ingest.ReplaySafeBlockSourceTest'`
- `nix develop --accept-flake-config -c gradle :bean-index:test`
- `nix develop --accept-flake-config -c gradle :network-protocols:test`
- Focused Leios/backend/API/runtime selection:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.leios.*' --tests 'com.zw3rk.bean.index.http.OgmiosLeiosRpcTest' --tests 'com.zw3rk.bean.index.http.RichHttpServerLeiosTest' --tests 'com.zw3rk.bean.index.BeanIndexLeiosRuntimeTest' --tests 'com.zw3rk.bean.index.BeanIndexRunnerTest'`
- Focused RB cert same-slot rollback regression:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.leios.InMemoryLeiosIndexTest' --tests 'com.zw3rk.bean.index.leios.RocksDbLeiosIndexTest' --tests 'com.zw3rk.bean.index.leios.LeiosChainProjectorTest'`
- Focused vote-slot participation regression:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.leios.InMemoryLeiosIndexTest' --tests 'com.zw3rk.bean.index.leios.RocksDbLeiosIndexTest' --tests 'com.zw3rk.bean.index.http.OgmiosLeiosRpcTest' --tests 'com.zw3rk.bean.index.http.RichHttpServerLeiosTest'`
- Focused live volatile block-store rollback regression:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.BlockStoreTest'`
- Focused Leios runtime/API invalid-param regression:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.BeanIndexLeiosRuntimeTest' --tests 'com.zw3rk.bean.index.http.OgmiosLeiosRpcTest' --tests 'com.zw3rk.bean.index.http.RichHttpServerLeiosTest'`
- Focused Dijkstra/all-era ingest regression:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.ingest.DijkstraIngestTest' --tests 'com.zw3rk.bean.index.ingest.MultiEraBlockDecoderTest'`
- Focused follower/API/Dijkstra hardening selection:
  `nix develop --accept-flake-config -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.leios.LeiosEbFollowerTest' --tests 'com.zw3rk.bean.index.http.OgmiosLeiosRpcTest' --tests 'com.zw3rk.bean.index.http.RichHttpServerLeiosTest' --tests 'com.zw3rk.bean.index.ingest.MultiEraBlockDecoderTest' --tests 'com.zw3rk.bean.index.ingest.DijkstraIngestTest'`
- Leios object-store profile script tests:
  `scripts/test/bean-index-leios-profile-test.sh`
- Canonical query-profile script tests:
  `scripts/test/bean-index-query-profile-test.sh`
- Canonical query-profile comparison script tests:
  `scripts/test/bean-index-query-profile-compare-test.sh`
- Leios RocksDB object-store profile report:
  `RUN_ID=20260701Tleios-index-profile-local nix develop --accept-flake-config -c scripts/bean-index-leios-profile.sh`
  summarized in [2026-07-01-bean-index-leios-profile.md](../reports/2026-07-01-bean-index-leios-profile.md).
- Final combined local code/test gate after benchmark/profile additions:
  `nix develop --accept-flake-config -c gradle :network-mux:test :network-protocols:test :bean-index:test :benchmark:check`
  passed after the semantic commit series on 2026-07-01.
- Post-RocksDB-default hardening gate:
  `nix develop --accept-flake-config -c gradle :bean-index:test :network-protocols:test`
  passed on 2026-07-02 after projection replay/rebuild, crash-safe checkpoints, oracle parity,
  and synchronized native-access regression coverage.

## Performance Gates

- RocksDB Leios reopen does not rebuild from EB history.
- EB insert, vote insert, and query p50/p95 are measured under duplicate-delivery load.
- Canonical non-Leios query latency does not regress measurably with Leios disabled.

Evidence:

- `RocksDbLeiosIndex.open(Path)` opens the standalone Leios RocksDB directory and reads schema/counter
  metadata; it has no chain or EB-history replay input. `RocksDbLeiosIndexTest` covers reopen,
  duplicate delivery, and persisted counters.
- `bean-index:leiosIndexProfile` plus `scripts/bean-index-leios-profile.sh` generate synthetic
  duplicate-delivery Leios RocksDB insert/query/reopen samples and p50/p95 summaries. Local evidence:
  [2026-07-01-bean-index-leios-profile.md](../reports/2026-07-01-bean-index-leios-profile.md)
  with 500 EBs, 4,000 votes, duplicate factor 3, 8,502 operation samples, and `errors=0`.
- `scripts/bean-index-query-profile.sh` records `leios_enabled=false` in new canonical query-profile
  reports, supports longer remote startup windows, and isolates legacy Cardanoscan-compatible
  listener ports per backend for simultaneous LSM/RocksDB profiling.
- `scripts/bean-index-query-profile-compare.sh` requires matching network/data/filter metadata,
  requires both reports to be Leios-disabled, rejects runtime command files containing `--leios`,
  compares p50/p95 with tolerance, and excludes known-heavy/suspect/error routes. Its shell
  regression test covers pass, regression, missing/malformed input, invalid thresholds,
  Leios-enabled baseline/candidate rejection, command-file `--leios` rejection, and data-snapshot
  mismatch rejection.
- Remote canonical-disabled latency gate on `idx.kalxas.com` passed on 2026-07-01. Baseline:
  `/srv/bean-index/leios-readiness/reports/query-profile/20260701Tbaseline-deployed-no-leios`.
  Candidate: `/srv/bean-index/leios-readiness/reports/query-profile/20260701Tcandidate-cf8b18c41-no-leios`.
  Comparison: `/srv/bean-index/leios-readiness/reports/query-profile-compare/20260701Tcandidate-cf8b18c41-vs-deployed-no-leios`.
  Result: `compared_routes=76`, `regressions=0`, `incomparable_routes=0`. Local copied artifact:
  [bean-index-query-profile-compare/20260701Tcandidate-cf8b18c41-vs-deployed-no-leios/summary.properties](../reports/bean-index-query-profile-compare/20260701Tcandidate-cf8b18c41-vs-deployed-no-leios/summary.properties).
  Summary report:
  [2026-07-01-bean-index-leios-remote-query-profile.md](../reports/2026-07-01-bean-index-leios-remote-query-profile.md).

## Operational Gates

- No remote `idx.kalxas.com` deployment until local tree is clean and semantic commits exist.
- Preview/testnet only for first live Leios.
- No mainnet or production Leios enablement until CIP-0164/Dijkstra wire IDs, CDDL/tag shapes,
  fetch bitmap semantics, and protocol size limits are re-pinned and validated with final fixtures.
- Log follower reconnects, EB count, vote count, decode rate, RB cert count, retention pruning, and last error.

Evidence:

- The implementation is now in semantic commits and the tracked worktree was clean after the final
  combined local gate; only ignored Gradle/build/Jqwik artifacts and the existing ignored
  `lode/reports/bean-index-query-profile/.DS_Store` remained.
- `LeiosEbFollower` emits operational log lines for reconnect/backoff, EB/vote indexing,
  retention pruning, decode-rate counts, RB cert counts, and last error; `LeiosEbFollowerTest`
  asserts those fields through an injected log sink.
- During remote post-run verification on 2026-07-01, the public preview RocksDB service was found
  failing because the live RocksDB projection manifest tip lagged the index tip. The service was
  restored with a runtime systemd override to `BEAN_BACKEND=lsm`; local health checks on
  `idx.kalxas.com` returned `200` for Kupo `/health`, Ogmios `/health`, and Rich `/dex/pools`.
- On 2026-07-02, commit `5cc00bc154` repaired the live preview RocksDB projection bundle on
  `idx.kalxas.com`, removed the temporary `BEAN_BACKEND=lsm` drop-in, and restarted preview on
  RocksDB with `projections=seeded` and projection checkpoints enabled. Evidence:
  [`../reports/2026-07-02-bean-index-rocksdb-projection-repair.md`](../reports/2026-07-02-bean-index-rocksdb-projection-repair.md).

## Spark Handoffs

Good smaller tasks:

- Port normalized record classes and defensive-copy tests.
- Add JSON/REST response formatting tests once interfaces are fixed.
- Expand fixture helpers for EB hashes, votes, tx refs, and Dijkstra RB carrier records.
- Update README, lode plan notes, and runbook docs.
- Add disabled-state API tests and simple invalid-param tests.

Keep with senior/main review:

- Dijkstra header/body parsing.
- RocksDB Leios schema and rollback/retention logic.
- Live follower concurrency/reconnect behavior.
- API wiring into shared server constructors.
- Any dimensioning of existing `QueryIndex` or `RocksDbIndex` projections.
