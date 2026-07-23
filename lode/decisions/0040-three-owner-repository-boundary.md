---
type: ADR
title: "ADR-0040: Split Cardano Bean into zw3rk, Bitgongjakso, and Kalxas products"
---

# ADR-0040: Split Cardano Bean into zw3rk, Bitgongjakso, and Kalxas products

- **Status:** Accepted for boundary preparation; source cuts remain gated
- **Date:** 2026-07-23
- **Decision base:** `1e24d1e5c903b655edc556e50e39206e7f14a6be`
- **Latest implementation checkpoint:** `a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2`
- **Related:** [three-owner scope and execution dossier](../reports/2026-07-23-three-owner-split-scope-and-execution.md),
  [post-consumer R3 checkpoint](../reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md),
  [execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md), and
  [coordination ledger](../handoff/2026-07-23-repository-boundary-coordination.md)

## Context

The repository contains three products with different ownership and release concerns:

1. a validating and block-producing Cardano node;
2. wallet, relay, control-plane, integration, and node-operations applications around that node; and
3. a sentry, indexing, ClickHouse, analytics, and public-data platform.

Keeping them in one source tree has made application modules depend on internal node types, mixed
correctness code with operator tools, and allowed root build/release material to imply one release
identity. A directory-only split would preserve those couplings through copied source, sibling
checkouts, or unpublished jars. The split therefore has to establish supported provider/consumer
contracts before source ownership moves.

Three independent read-only inventories at the decision base confirmed:

- 29 Gradle projects, of which the then-current dependency checker classified only 19;
- 354 production Java files and 89,240 lines in `node-app`, including 38 mains;
- 53 relay classes/13,557 lines inside `node-app`;
- 11 Kalxas-bound JVM projects with 411 production Java files/78,599 lines;
- 142 distinct current Kalxas imports from zw3rk production types before the conditional
  `from-genesis-indexer` closure;
- direct reverse edges `benchmark -> bean-index`, `node-app -> bean-commons`, and
  `from-genesis-indexer -> node-app`; and
- no aligned, immutable zw3rk artifact family or BOM. The root still uses
  `0.0.1-SNAPSHOT`.

The implementation checkpoint closes the 19-project checker defect: all 29 projects and
82 direct main edges are now classified, with nine declared test/integration edges and seven explicit
temporary exceptions. PKG-09 removed `benchmark -> bean-index`; PKG-07C removed the accidental
Kalxas-side `testkit` edges. The artifact/BOM absence and the seven declared exception edges remain.

## Decision

### 1. Product ownership

The source is separated into three independently buildable and releasable products.

| Owner | Product |
|---|---|
| zw3rk | Bean node protocol, crypto, ledger, consensus, storage, node runtime, active fork choice, production block forging, and owner-local correctness/conformance evidence |
| Bitgongjakso | Wallet, relay swarm, node control plane and operations, operational forge/fork analysis, setup/manage/monitoring, cross-implementation and cross-repository integration, and their infrastructure |
| Kalxas | Bean Index, from-genesis index composition, all sentries, coordinator, ClickHouse, public data APIs, analytics, and Kalxas infrastructure |

The external repository names, organizations, remotes, and duty rosters are not decided by this ADR.
They are D-07 and D-12 gates before a real cut.

### 2. Source dependency direction

At source level:

    zw3rk artifacts ─────▶ Bitgongjakso
          │
          └─────────────▶ Kalxas

    Kalxas versioned HTTP/wire contracts ─────▶ Bitgongjakso

zw3rk may consume downstream compatibility results and issue evidence, but never downstream
production source. Kalxas has no Bitgongjakso production source dependency. No future build may rely
on a sibling checkout, Gradle composite substitution, absolute local path, copied internal source,
unpublished jar, dynamic version, or snapshot coordinate.

### 3. Whole-project dispositions

zw3rk retains:

- `cbor`, `crypto`, `crypto-ffi-sodium`, `network-mux`, `network-protocols`;
- `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `consensus`, `storage`, `plutus-uplc`;
- `testkit` for real zw3rk test consumers; and
- the retained node and core-benchmark portions described below.

Bitgongjakso receives:

- `bean-wallet`;
- `tx-fuzzer`; and
- `bean-commons`, unless its five pure-JDK utilities are reduced to zero real consumers and the
  project is deleted instead. It is not published as a generic cross-company utility.

Kalxas receives:

- `bean-index` and conditional `from-genesis-indexer`; and
- `sentry-event`, `sentry-spool`, `sentry-protocol`, `sentry-agent`, `sentry-ingest`,
  `sentry-enricher`, `sentry-forktracker`, `sentry-coordinator`, and `sentry-validator`.

`ledger-api` is zw3rk complete-or-remove work. Its single unconsumed `BootstrapMode` does not justify a
published project by itself.

The authoritative 29-project classification and temporary exceptional edges are recorded in
`config/architecture/module-layers.tsv`. PKG-01 now derives the project set from Gradle/settings and
fails on any unclassified project; it does not introduce another hand-maintained project list.

### 4. Mixed `node-app` disposition

zw3rk retains the node runtime and correctness behavior:

- `FullNodeMain`, `SnapshotMain`, `LocalNodeMain`, `LeiosFollowMain`,
  `FromGenesisSyncMain`, `TurboChunkSyncMain`, `CorpusExportMain`,
  `ReplayBenchmarkMain`, `GenesisReplayMain`, and `GenesisStakingReplayMain`;
- active chain selection, rollback, reanchor, peer governance, follow, validation, mempool,
  persistence, bootstrap, Mithril, N2C/N2N, Leios node behavior, and production forging;
- `BlockProducer`, `ForgeService`, `LeadershipSchedule`, `LeadershipScheduleProvider`,
  `LeiosVotingKey`, `PoolKeys`, `ProducerService`, `ProducerWiring`,
  `ForgeAdoptionLedger`, `ForgeAdoptionTracker`, and node-owned event emission; and
- source-owned synthetic, unit, property, conformance, and correctness-integration tests.

Bitgongjakso receives, after supported seams exist:

- the relay application/swarm, relay auth/server/health/fleet/wavefront behavior, and
  `cloud/relay-fly`;
- passive `forkoracle` DAG/divergence and `/v1/chain` clients;
- external adoption oracles, CSV/report joining, forge win-rate/adoption reporting, and operator
  gates;
- PoolTool reporting and wiring;
- capture, probe, RCA, real-database soak, external-node comparison, node setup, and node-monitoring
  executables; and
- `ops/darwin-2` and subject-matched scripts/runbooks.

`Main` remains an zw3rk node entrypoint but must stop dispatching `--relay-mode` directly into the
Bitgongjakso relay application. `ForgeServeMain` and the genesis replay mains remain zw3rk
correctness/verification roots. Operational diagnostics including `UtxoHealthMain`,
`LeiosKeyGenMain`, the Eta/RATIFY/V2 RCA mains, `GenesisSyncProbe`, and `PeerDiscoveryMain` move to
Bitgongjakso; the underlying correctness algorithms and focused tests remain zw3rk.

Relay source cannot be moved as a package. zw3rk first owns a neutral follow/diffusion and node-side
relay-client boundary with lifecycle, cancellation, rollback/reanchor, block-push/auth wire, and
node-adapter semantics. The Bitgongjakso relay must not compile against `Mempool`, `ChainDb`,
`ForgeLoop`, `FullNodeMain`, or other application internals.

### 5. Mixed benchmark disposition

- zw3rk retains block decoding, Ed25519, witness, UTxO lookup, and Mempool scalability/revalidation/
  contention benchmarks and fixtures.
- Kalxas receives `LeiosIndexProfileMain` and its script/task/evidence.
- Bitgongjakso receives cluster diffusion, block propagation, forge/machine/JFR operational
  performance tooling.

`BenchSmokeTest` is split with those roots. The final zw3rk benchmark project has no `bean-index`
dependency.

### 6. Repository-global material

No destination receives the current repository root wholesale.

- Each owner gets a minimal local settings/build convention, Nix/flake, Make dispatcher, CI,
  ignore rules, license/notice, contributor guidance, locks, and documentation tooling.
- Scripts, configuration, workflows, and `lode` documents are selected by product subject, not broad
  `scripts/**`, `config/**`, `.github/**`, or `lode/**` wildcards.
- Mixed security reviews, relay+sentry documents, and historical evidence retain one authoritative
  source plus navigation/provenance links; independently editable copies are prohibited.
- Generated builds, `dist`, databases, keys, wallets, raw captures, ignored operator state, secrets,
  and unreviewed evidence are never source-cut inputs.

Kalxas receives `cloud/coordinator-cf`, `cloud/sentry-api-cf`, `cloud/sentry-fly`,
`cloud/cf-terraform`, `config/sentry-clickhouse`, its sentry config examples, and its exact Nix/release
inputs. Bitgongjakso receives `cloud/relay-fly`, `ops/darwin-2`, and exact wallet/relay/forge/fork/
performance/node-operations inputs.

### 7. Supported zw3rk boundary

The initial pre-`1.0` policy is an explicitly allowlisted, lockstep `0.x` artifact family. A Java type
is not supported merely because it is `public`. The supported surface must be narrowed behind stable
SPIs before `1.0`, especially:

- aligned BOM/platform and immutable CBOR, crypto, mux/protocol, ledger, consensus, storage, and
  accepted test-fixture artifacts;
- N2C facade owning UDS, mux/handshake, local-state-query, monitor, and submission session lifecycle;
- follow/diffusion and node-side relay client SPI;
- optional sync/settled-block seam if `from-genesis-indexer` survives;
- node distribution CLI/config/env, native/runtime, metrics, health, log, event, and JFR contracts.

`node-app` is not published as a general Kalxas or Bitgongjakso API.

PKG-13A implemented that N2C facade as `NodeToClientSession`, and PKG-13B/C migrated wallet and Bean
Index to it. This implementation evidence narrows the proposal census but does not itself accept
D-02B or publication coordinates.

The first compatibility baseline is the frozen execution SHA. Required runtime/artifact cells are
macOS/aarch64, Linux/x86_64, and Linux/aarch64. After the first release, the contract window is the
current and previous released `0.x` line. No platform or compatibility claim is accepted until its
exact runner has executed.

### 8. Downstream contracts

Hard Kalxas-provider/Bitgongjakso-consumer contracts include:

- Bean Index `GET /matches/{address}` and `GET /handle/{name}`;
- public `GET /v1/chain?network=&minutes=`;
- Claim CBOR, Bloom bytes, body identity/hash, `BodyKeys`, and
  `raw/<network>/<kind>/<idhex>`;
- `SentryEvent`, `IngestBatch`, and spool/replay behavior;
- ClickHouse reader/writer schema windows; and
- applicable public REST, streaming, health, metrics, error, bound, auth, and artifact-identity
  schemas.

They require deterministic positive/negative fixtures. Live services are not source-cut test
dependencies.

### 9. Submission, administration, sentry coordinator, and from-genesis

- Transaction submission leaves the Kalxas public data plane. Wallet/control-plane submission uses
  the zw3rk N2C facade from Bitgongjakso. PKG-10C must remove or close the Bean Index HTTP submission
  route without broadening exposure.
- RocksDB checkpoint administration stays Kalxas-owned, loopback and disabled by default; any remote
  exposure requires explicit authentication, bounds, and an accountable secret owner.
- The Java sentry coordinator is a supported Kalxas application. PKG-05A defines the exact common
  release/application matrix before packaging is normalized.
- The index-specific Leios profile is Kalxas-owned.
- `from-genesis-indexer` remains conditional until characterization chooses one of: a supported zw3rk
  sync runtime; an zw3rk-owned composition with a narrow plugin/wire stream; or retirement. Publishing
  or copying `node-app` is rejected.

### 10. Cut and deployment order

Preparation establishes architecture truth, contracts, zw3rk artifacts, and repository-local roots.
Then:

1. rehearse and cut Kalxas first because its module boundary is more coherent;
2. re-run the three-repository matrix;
3. rehearse and cut Bitgongjakso after node/relay/tool seams are clean; and
4. only then remove downstream source from the zw3rk repository.

Every history-preserving cut uses an accepted literal source SHA plus manifest, resolved-path-set,
root-template, and contract-catalog hashes with zero unresolved conditionals.

Source ownership does not transfer deployment authority. Kalxas DEP-01..05 and Bitgongjakso
BDEP-01..03 remain separate owner-gated programs with immutable artifacts, credential ownership,
canaries, observation windows, and rollback.

## Implementation status

The ownership decision is unchanged after the first preparation and repair waves. Merged packages
include PKG-01, PKG-02, PKG-03/03B, PKG-04, PKG-06/06C, PKG-07/07C, PKG-09,
PKG-13A/B/C, and their mandatory supported-API census/fan-out/manifest refreshes.

The R3 proposal has 1,706 rows, including 1,602 production type rows. It leaves 1,189 non-`PROPOSED`
rows assigned exactly once across 84 bounded cards. The checker continues to emit
`PROPOSES_D02B_NOT_ACCEPTED`, and the provisional extraction manifests continue to emit
`NOT_D01B_NOT_CUT_AUTHORITY`.

The next safe packages are PKG-01B and B02-FUZZER-N2C, followed by a mandatory supported-API
refresh. B03-WALLET-LEDGER remains blocked on LP-DEC. This status is execution evidence under the
decision, not a new ownership or cut decision.

## Remaining gates

This ADR deliberately does not decide:

- D-01B final extraction tuples;
- D-02B exact supported package/type allowlist;
- LP-DEC owner-approved immutable ledger consumer projections;
- D-04B final from-genesis design;
- D-06 durable artifact repository, coordinates, signing/checksum/SBOM and retention owner;
- D-07 Kalxas repository/remote and named duty roster;
- D-12 Bitgongjakso repository/remote and named duty roster;
- the PKG-08 pending-order and PKG-15 sentry-contract design/owner gates; or
- permission to push, publish, create remotes, remove source, deploy, access credentials, or change
  live infrastructure.

## Consequences

- The split begins with characterization and supported seams, not file copying.
- `node-app` and `benchmark` must be decomposed by executable responsibility before filtering.
- Kalxas can be rehearsed earlier, but its real cut still waits for the from-genesis disposition,
  immutable zw3rk artifacts, and all hard contracts.
- Bitgongjakso is the larger structural extraction because relay and operator tools currently share
  zw3rk application internals.
- Each repository owns its component tests; Bitgongjakso owns the immutable-artifact, three-repository
  end-to-end matrix.
- If a cut gate fails, the monorepo remains authoritative while useful internal boundary work
  continues. No partial split or two-writable-source state is allowed.
