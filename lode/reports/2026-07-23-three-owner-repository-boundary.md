---
type: Report
title: "Three-owner repository boundary — zw3rk, Bitgongjakso, and Kalxas"
date: 2026-07-23
---

# Three-owner repository boundary — zw3rk, Bitgongjakso, and Kalxas

## 1. Owner direction

The target is three independently owned products, not the earlier two-way Cardano Bean/Kalxas split:

| Owner | Product boundary |
|---|---|
| zw3rk | The Bean node itself: protocol, ledger, consensus, storage, node runtime, block production, and the tests needed to establish node correctness |
| Bitgongjakso | The operational product around the node: wallet, relay swarm, control plane, cross-repository integration testing, setup/deploy/manage/monitoring scripts, forge operations, fork analysis/utilities, and node operations infrastructure |
| Kalxas | The observation and data product: sentries, indexer, ClickHouse, public data APIs, coordinator, analytics, and Kalxas operations infrastructure |

This direction resolves the broad ownership question. It does not authorize remote creation, source
movement, publication, or deployment, and it does not replace the exact checked manifests required at
the eventual cuts.

The dependency direction must be one-way at source level:

    zw3rk bean artifacts ───────▶ Bitgongjakso applications
             │                         │
             └────────────────▶ Kalxas applications
                                       ▲
          versioned HTTP/wire contracts│
                              Bitgongjakso tools

zw3rk must compile, test, package, and run without either downstream source tree. Kalxas must not depend
on Bitgongjakso source. Bitgongjakso may consume immutable zw3rk artifacts and versioned Kalxas public
contracts. It owns the end-to-end matrix across all three products, while each source owner retains its
own unit, property, conformance, component, and release tests.

## 2. Current source mapping

### 2.1 zw3rk — Bean node

The initial retained module set is:

- `cbor`, `crypto`, `crypto-ffi-sodium`, `network-mux`, and `network-protocols`;
- `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `consensus`, `storage`, and `plutus-uplc`;
- the node-runtime portion of `node-app`, including chain following, validation, mempool, N2N/N2C,
  persistence, bootstrap, Mithril verification, Leios node behavior, and production block forging;
- core-owned CDDL/conformance fixtures and the minimal `testkit` support they require;
- core microbenchmarks that gate node algorithms or artifact performance, including
  `MempoolBenchFixture`, `MempoolScalabilityBench`, `MempoolScalabilityMain`, and
  `MempoolContentionMain`.

`ledger-api` remains an zw3rk complete-or-remove decision: its unconsumed `BootstrapMode` does not earn a
repository of its own. zw3rk should retain only build, packaging, release, and documentation material
needed to develop and ship the Bean node.

“Forge operations move” does not mean the block producer moves. `BlockProducer`, `ForgeService`,
`ProducerService`, leadership scheduling, pool keys, KES/VRF use, and the producer wiring that affects
consensus correctness remain in the node. Adoption CSV generation, external oracle clients, reports,
fleet checks, and operator automation belong to Bitgongjakso.

“Fork utilities move” likewise does not move fork choice. Chain selection, rollback, reanchor, peer
governance, and adoption logic used by the running node remain zw3rk correctness code. Standalone fork
scanners, DAG comparison, divergence explanation, sentry/Koios/KleioScan/N2N adoption reports, and
operator-facing RCA tools belong to Bitgongjakso.

### 2.2 Bitgongjakso — node operations product

The initial moved or newly materialized set is:

- all of `bean-wallet`, including GUI, CLI, vault, transaction building, registration, rejection
  differential, and sustained-load `flood` modes;
- a new relay application/runtime boundary extracted from `node-app/.../relay/**`, plus
  `cloud/relay-fly/**` and its fleet deployment/health/telemetry/wavefront scripts, including
  `HeartbeatWavefront`, `TipWavefrontMain`, and the heartbeat/ideal-frontier plotting pipeline;
- operator and analysis applications extracted from `node-app`, including passive fork-oracle/DAG/
  divergence tooling, adoption reports, forge monitoring, fleet probes, capture/RCA utilities,
  real-database soaks, and operational replay/checkpoint diagnostics;
- `tx-fuzzer` and cross-node/cross-implementation system or integration harnesses;
- cluster/performance/integration portions of `benchmark`; Kalxas's index-specific Leios profile is
  excluded;
- `ops/darwin-2/**`, node/producer deployment and supervision, cross-repository control-plane
  workflows, setup/manage/monitor scripts, and subject-matching runbooks/evidence tooling;
- the three-repository compatibility and end-to-end test orchestrator.

`node-app` currently has 38 production mains and 89,240 production Java lines. The relay package alone
has 53 production classes and 13,557 lines; `forkoracle` has 10 classes/984 lines; and `forge` mixes 24
classes/5,946 lines across core production and operator reporting. Therefore Bitgongjakso cannot be
created by copying whole current modules. The monorepo must first extract supported zw3rk interfaces and
separate executable roots without changing node correctness.

The recovered work does not create a new ambiguous boundary. Mempool scaling fixtures measure the
zw3rk-owned node algorithm and remain with it; relay heartbeat convergence and regional wavefront
visualization are operational swarm monitoring and move with Bitgongjakso.

`bean-commons` currently has five classes/1,215 lines and only two production uses, both in the passive
fork-oracle closure. Once that closure moves, `bean-commons` should move with Bitgongjakso unless a fresh
inventory finds a real zw3rk node consumer. It must not become a generic cross-company utility artifact.

### 2.3 Kalxas — observation and data product

The initial moved set is:

- `bean-index` and `from-genesis-indexer`;
- all nine `sentry-*` modules;
- `cloud/coordinator-cf/**`, `cloud/sentry-api-cf/**`, `cloud/sentry-fly/**`, and
  `cloud/cf-terraform/**`;
- `config/sentry-clickhouse/**`, sentry configuration examples, ClickHouse schemas/migrations/loaders,
  DEX/CNT analytics, index deploy/profiling/differential scripts, and Kalxas runbooks/product docs;
- the index-specific `benchmark/LeiosIndexProfileMain.java` and its task/script;
- Kalxas release, service, Cloudflare, Fly, backup, monitoring, and public-evidence infrastructure.

`from-genesis-indexer` is Kalxas-owned because its product is an index, but it currently composes
`node-app + bean-index + storage`. It may move only after zw3rk provides a supported sync/stream seam or
the accepted bridge is retired. The sentry validator may consume published ledger/storage APIs; it may
not pull zw3rk source into the Kalxas tree.

Kalxas remains the provider of wallet `/matches/{address}` and `/handle/{name}` contracts and the
`/v1/chain` observation contract. It does not own the Bitgongjakso clients or operator workflows that
consume those routes.

## 3. Repository-global material must be split by purpose

No future repository receives the current root wholesale.

| Current material | Target rule |
|---|---|
| Root Gradle/build conventions, Nix, Make, CI | Each repository receives the smallest local build/release control plane for its own products; no sibling checkout or composite substitution |
| `.github/**` | Per-repository component CI; Bitgongjakso additionally owns the immutable-artifact, three-repository end-to-end orchestration |
| `scripts/**` | zw3rk node build/conformance/release scripts; Bitgongjakso node/relay/wallet/forge/fork/integration/ops scripts; Kalxas index/sentry/ClickHouse/API/product scripts |
| `lode/**` | Move subject-owned plans/runbooks with navigation stubs and immutable links; shared historical evidence is copied only when provenance and authority are explicit |
| `config/**` | Core protocol/build config to zw3rk; node/relay/wallet operational config to Bitgongjakso; sentry/ClickHouse/Kalxas service config to Kalxas |
| `db/**`, captures, generated reports | Never move by broad wildcard; classify schema/fixture versus local state/evidence and exclude secrets, live databases, raw captures, and build output |

## 4. Hard cross-repository contracts

The earlier two-way catalog becomes a three-owner catalog.

| Provider | Consumer | Required contract |
|---|---|---|
| zw3rk | Bitgongjakso | Versioned Bean BOM/artifacts; N2C client facade; node distribution CLI/config/env; metrics/health/log/event schemas; relay/follow SPI; native/runtime closure |
| zw3rk | Kalxas | Versioned Bean BOM/artifacts; accepted ledger/network/storage/CBOR surface; sync seam if `from-genesis-indexer` survives; native/runtime closure |
| Kalxas | Bitgongjakso | Wallet matches/handle HTTP; `/v1/chain`; API auth, errors, bounds, compatibility windows, and offline fixtures |
| Bitgongjakso | zw3rk | No production source/runtime dependency; only downstream compatibility results and issue evidence |
| Bitgongjakso | Kalxas | No production source dependency; integration evidence and public-contract consumption only |

Bitgongjakso's control plane may deploy or monitor an zw3rk-built node artifact only through a released
distribution and documented operational contract. It must not compile zw3rk application internals or
become the owner of node correctness. Conversely, zw3rk CI may trigger or require downstream contract
checks, but the node repository must remain independently buildable and releasable.

## 5. Revised cut strategy

A single atomic three-way filter is unnecessarily risky. Use two rehearsed source cuts after a shared
contract-preparation wave:

1. Make the 29-project dependency inventory truthful and create three checked path manifests plus a
   shared provider/consumer contract catalog.
2. Separate node core from relay, wallet adapters, operator tools, and integration harnesses in the
   monorepo; characterize every hot correctness seam before moving it.
3. Publish and verify immutable zw3rk bean artifacts/BOM from a clean machine.
4. Rehearse and cut Kalxas first: its module/path boundary is already more coherent, subject to the
   from-genesis and reverse-edge gates.
5. Rehearse and cut Bitgongjakso second: it depends on the supported zw3rk artifacts and on the now-
   explicit Kalxas HTTP contracts, and its current source crosses `node-app` and root tooling.
6. Only after both downstream repositories are authoritative and green, remove their source from the
   zw3rk tree and verify that what remains is the Bean node product, not an operations monorepo.

Source ownership and deployment authority remain separate. No cut changes a live node, relay, sentry,
index, Worker, DNS record, database, credential, artifact, or service.

## 6. Immediate plan consequences

- D-09 is resolved in direction: wallet is a Bitgongjakso-supported product; exact remote/release and
  security owners still need names before its cut.
- D-11 is resolved in direction: passive `/v1/chain`, DAG, divergence, and adoption-analysis clients
  move to Bitgongjakso; the provider remains Kalxas and active node fork choice remains zw3rk.
- Relay is no longer a lean in-repository end state. Its characterization and module extraction become
  hard prerequisites for the Bitgongjakso cut.
- Integration testing is a product boundary, not a reason to move unit/conformance tests away from the
  code they validate.
- `bean-commons` no longer has a presumed zw3rk home after the passive fork tooling moves.
- The final gate must prove three clean repositories, two downstream source cuts, and an zw3rk tree with
  no wallet, relay-swarm, Kalxas, or node-operations source.

The first safe work remains architecture truth and characterization. No hot-lane relay, producer,
follow, fork, replay, or checkpoint source should move until its current behavior and ownership seam
are executable and the coordinator declares the paths quiet.
