---
type: Report
title: "Three-owner repository split — scoped boundary and execution dossier"
date: 2026-07-23
---

# Three-owner repository split — scoped boundary and execution dossier

## 1. Outcome

The split is feasible, but it is a contract-and-extraction program rather than a three-way file copy.
The original boundary-decision base is:

    1e24d1e5c903b655edc556e50e39206e7f14a6be

Three independent read-only subagents inventoried the zw3rk, Bitgongjakso, and Kalxas boundaries at
that exact clean SHA. Their findings agree on the whole-project sets, the mixed `node-app` and
`benchmark` seams, the reverse dependencies, and the safe order:

1. make the architecture graph and ownership manifests machine-truthful;
2. characterize hard provider/consumer contracts;
3. extract supported zw3rk N2C/follow/sync surfaces and split mixed executables;
4. prove immutable zw3rk artifacts from clean external consumers;
5. materialize and test three disposable local repositories;
6. rehearse Kalxas history first, then Bitgongjakso; and
7. perform real source cuts only after named owners, remotes, artifact retention, and freeze tuples
   are explicitly authorized.

The [boundary ADR](../decisions/0040-three-owner-repository-boundary.md) accepts the product and
dependency direction. The [coordination ledger](../handoff/2026-07-23-repository-boundary-coordination.md)
is the source of truth for package state, exact path leases, agents, bases, reviews, merges, and lane
release. The existing [full execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
remains the package authority.

The later
[post-consumer R3 checkpoint](2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)
re-audits the merged implementation base
`a03b60dc1bc6d4b2cb95437fe7dd6d8dd5b558c2` and supersedes current-state measurements and
next-action advice below. It does not change the owner boundary.

No remote, publication, source deletion, deployment, secret, database, DNS record, or live
infrastructure is in scope without a later explicit gate.

## 2. Reconciled current state

| Surface | Current measurement |
|---|---:|
| Gradle projects | 29 |
| Projects classified by the current dependency checker | 29 / 29 |
| Direct main / test-integration / declared exception edges | 82 / 9 / 7 |
| All production Java | 1,238 files / 272,189 lines |
| All `src/test` Java | 1,477 files / 293,326 lines |
| `node-app` production Java | 354 files / 89,240 lines |
| `node-app` production mains | 38 |
| `node-app/.../relay` | 53 files / 13,557 lines |
| `node-app/.../forge` | 24 files / 5,946 lines |
| `node-app/.../forkoracle` | 10 files / 984 lines |
| `bean-index` production Java / mains | 305 files / 63,049 lines / 16 |
| R3 Kalxas type rows / distinct provider symbols | 1,107 / 343 |
| R3 Bitgongjakso type rows / distinct provider symbols | 495 / 203 |
| `bean-wallet` production Java / mains | 69 files / 14,745 lines / 4 |
| `tx-fuzzer` production Java | 5 files / 1,313 lines |
| `bean-commons` production Java | 5 files / 1,215 lines |

Current load-bearing boundary defects:

- `node-app -> bean-commons` exists only for passive fork-analysis JSON;
- `from-genesis-indexer -> node-app` imports six unpublished node implementation types;
- `sentry-ingest -> bean-index` pulls an application closure for pending-order detection;
- `sentry-validator` depends on sentry application modules instead of neutral contracts;
- `ledger-conway -> network-protocols` exposes a Leios wire-oriented reference;
- no supported zw3rk BOM/artifact release exists; and
- root Make/Nix/CI/scripts/docs mix all three products.

The historical dependency-checker omissions, `benchmark -> bean-index`, and accidental Kalxas
`testkit` edges are closed. The checker now derives all 29 projects and reports the seven remaining
exceptions explicitly.

The full project classification, topological layers, target owner, disposition, and temporary
exception removal package are now explicit in
`config/architecture/module-layers.tsv`.

## 3. Exact whole-project boundary

| Target | Whole Gradle projects |
|---|---|
| zw3rk | `cbor`, `crypto`, `crypto-ffi-sodium`, `network-mux`, `network-protocols`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `consensus`, `storage`, `plutus-uplc`, `testkit` |
| Bitgongjakso | `bean-wallet`, `tx-fuzzer`, `bean-commons` unless it is deleted after its passive consumers move |
| Kalxas | `bean-index`, conditional `from-genesis-indexer`, and all nine `sentry-*` projects |
| Mixed before split | `node-app`, `benchmark` |
| zw3rk conditional | `ledger-api`: complete a supported consumer or move `BootstrapMode` and remove the project |

`testkit` remains zw3rk because core tests use its two classes. PKG-07C removed all four non-zw3rk
declared `testkit` edges after proving them unused; this did not turn the module into a public
artifact. The separate `tx-fuzzer` integration-test edge to `node-app` remains under PKG-07C2.

## 4. Exact mixed-source boundary

### 4.1 zw3rk node runtime and correctness

Retain these executable/correctness roots:

- `FullNodeMain`, `SnapshotMain`, `LocalNodeMain`, `LeiosFollowMain`;
- `FromGenesisSyncMain`, `TurboChunkSyncMain`, `CorpusExportMain`;
- `ReplayBenchmarkMain`, `GenesisReplayMain`, `GenesisStakingReplayMain`;
- `ForgeServeMain`; and
- the node-owned behavior behind active fork choice, rollback/reanchor, peer governance, validation,
  mempool, persistence, bootstrap, Mithril, N2C/N2N, Leios, and block production.

`Main` stays the zw3rk node dispatcher but loses direct `--relay-mode -> RelayMain` dispatch when the
relay application is extracted.

The retained forge correctness closure includes:

- `BlockProducer`, `ForgeService`, `LeadershipSchedule`, `LeadershipScheduleProvider`;
- `LeiosVotingKey`, `PoolKeys`, `ProducerService`;
- `ProducerWiring`, `ForgeAdoptionLedger`, `ForgeAdoptionTracker`, and
  `LeadershipScheduleEmitter`.

zw3rk retains versioned event/metrics emission. It does not retain external oracle classification,
report joins, fleet checks, or operational gates.

### 4.2 Bitgongjakso node tools and operations

Move the whole passive fork-analysis package:

    node-app/src/main/java/com/zw3rk/bean/node/forkoracle/**

Move the external adoption/reporting closure:

- `AdoptionStatus`, `AuthoritativeVerdictCsv`, `ForgeAdoptionAuthoritative*`;
- `ForgeAdoptionOracle`, `ForgeMetricsCsv`, `ForgeOutcomesCsv`, `ForgeWinRateSummary`;
- `HttpAdoptionOracle`, `JsonLite`, `KleioScanAdoptionOracle`, `KoiosAdoptionOracle`;
- `N2NAdoption*` and `SentryAdoption*`.

Move operator applications after their core algorithm seams are stable:

- all relay mains and fleet/wavefront tools;
- `BlockCaptureMain`, `VoteMissReport`, `StakingQueryCaptureMain`;
- `FollowStallProbeMain`, `LedgerCheckpointRealDbSoak`, `UtxoHealthMain`;
- `LeiosKeyGenMain`;
- `EtaContinueMain`, `EtaRefoldMain`, `EtaScheduleProbeMain`;
- `GenesisRatifyCompareMain`, `V2CtxRcaMain`;
- `GenesisSyncProbe`, `PeerDiscoveryMain`; and
- PoolTool reporting/wiring.

The classification rule is executable responsibility: code that decides or proves node correctness
stays zw3rk; setup, fleet/database capture, operational health invocation, RCA, monitoring,
cross-implementation comparison, and report generation move to Bitgongjakso. Focused core tests do not
move merely because an operator-facing main moves.

### 4.3 Relay carve-out

The relay package cannot be moved whole. Current zw3rk node code uses relay-package types for chain
readers, N2N duplex/responders, Mempool transaction adapters, block push, auth/egress, health gates, and
the producer-side upstream client.

The required end state is:

| zw3rk supported boundary | Bitgongjakso relay product |
|---|---|
| generic follow/diffusion lifecycle and cancellation | `relay-runtime` and `relay-app` |
| chain-reader and node-side producer adapters | swarm, upstream listener, follower, responders |
| versioned block-push/auth wire and node-side client | relay auth server/key tooling |
| rollback/reanchor and canonical/candidate-view semantics | body stores, registry, memory governor |
| minimal health/event contract | fleet health, heartbeat, wavefront, Fly runtime |

The final relay product must not import `Mempool`, `ChainDb`, `ForgeLoop`, `FullNodeMain`, or other
zw3rk application internals. The zw3rk node must not import the Bitgongjakso relay application.

### 4.4 Benchmark carve-out

zw3rk retains:

- `BlockDecodeBench`, `Ed25519VerifyBench`, `WitnessVerifyBench`;
- `UtxoLookupBench`;
- `MempoolBenchFixture`, `MempoolRevalidationBench`, `MempoolScalabilityBench`,
  `MempoolScalabilityMain`, and `MempoolContentionMain`.

Bitgongjakso receives `benchmark/.../perf/**`: `BeanPerfMain`, block propagation, cluster diffusion,
forge/machine/JFR analysis, and their tests.

Kalxas receives `LeiosIndexProfileMain`, its Gradle task, script, test, plan, and evidence.

`BenchSmokeTest` is split by destination. The retained zw3rk benchmark has no `bean-index` dependency.

## 5. Exact repository-global policy

### 5.1 Kalxas whole path families

Move:

- `cloud/coordinator-cf/**`;
- `cloud/sentry-api-cf/**`;
- `cloud/sentry-fly/**`;
- `cloud/cf-terraform/**`;
- `config/sentry-clickhouse/**` and the six sentry configuration examples;
- `nix/bean-sentry.nix`, `nix/bean-sentry-image.nix`, `nix/bean-sentry-module.nix`; and
- `.github/workflows/bean-sentry-release.yml`.

The definite Kalxas script set includes Bean Index profiling/distribution/smokes, sentry deploy/
backup/public-summary checks, Cloudflare preflight/API tests, Observatory development, CNT/DEX/
pending-order/metadata operations, Cardanoscan/Koios compatibility, and their focused tests.
PKG-06 enumerates these paths literally and rejects new unclassified scripts.

### 5.2 Bitgongjakso whole path families

Move:

- `cloud/relay-fly/**`;
- `ops/darwin-2/**`;
- `db/dev2bean-run.sh`;
- exact relay, forge, fork, cluster/performance, devnet/oracle, node launch/setup, N2C cross-check,
  resource-sampling, and operations scripts plus their tests/fixtures; and
- wallet/relay/node-tools/integration task aliases.

The checked manifest must enumerate these paths; `scripts/**` is forbidden.

### 5.3 zw3rk root and scripts

zw3rk retains or regenerates only what builds, tests, packages, and documents the node:

- Gradle settings/conventions, Nix/flake, minimal Make/CI, license/notice and contributor files;
- core distribution/cross-build, conformance, native binding, benchmark, dependency, license,
  test-pairing, text-integrity, documentation, hook, and worktree-hygiene scripts;
- `cddl/specs/**`, core cost models, Mithril/JFR resources, Plutus resources, and owner-local
  correctness fixtures.

Operational network config/snapshot fetch wrappers belong to Bitgongjakso; zw3rk owns their input/config
contract and deterministic correctness tests.

### 5.4 Documents and local state

No `lode/**` wildcard is allowed. Subject-owned plans, research, reports, runbooks, handoffs, and ADRs
move with navigation links back to any retained authority. Mixed security reviews, relay+sentry
documents, repository-boundary records, genesis-sync/storage research, and historical presentations
receive an explicit per-file disposition.

Exclude:

- ignored `db`, keys, wallets, snapshots, raw captures, reports and generated distributions;
- build and Gradle caches;
- Terraform state, Wrangler/Fly tokens, credentials and secret material; and
- unreviewed operational evidence.

Executable bits and intentional symlinks are verified during materialization.

## 6. Provider/consumer contracts that gate a cut

### 6.1 zw3rk to both downstream products

- immutable aligned Bean BOM/platform;
- accepted CBOR, crypto, mux/protocol, ledger, consensus, storage and native/resource closure;
- explicit package/type allowlist;
- no inferred support from Java `public`;
- dependency verification, checksums/signing, SBOM/provenance and non-overwrite;
- Java/source/Javadoc metadata where applicable; and
- macOS/aarch64, Linux/x86_64 and Linux/aarch64 clean-cache resolution and launch.

### 6.2 zw3rk to Bitgongjakso

- N2C UDS/mux/handshake/query/monitor/submission session facade;
- N2N follow/diffusion and relay block-push/auth client boundary;
- node distribution CLI/options/env/config/native/runtime contract;
- metrics, health, forge event, log and JFR schemas.

PKG-13A/B landed the shared `NodeToClientSession` facade and migrated wallet's raw socket, mux,
handshake, ChainSync, LSQ, TxMonitor, and TxSubmission lifecycle to it. Wallet still consumes
supported ledger, crypto, CBOR, and facade/domain types. D-02B acceptance and immutable artifact
resolution remain hard cut prerequisites.

### 6.3 zw3rk to Kalxas

- accepted ledger/network/storage/CBOR surface; and
- an accepted sync/settled-block seam if `from-genesis-indexer` survives.

Publishing `node-app` or copying its six current from-genesis types is prohibited.

### 6.4 Kalxas to Bitgongjakso

- `GET /matches/{address}`;
- `GET /handle/{url-encoded-name}`;
- `GET /v1/chain?network=<encoded>&minutes=<1..360>`;
- status/content type, JSON types, optional/required fields, auth, errors, bounds, timeouts, malformed/
  oversized/deep payload behavior; and
- current/previous offline provider/consumer fixtures.

The active zw3rk node has no Kalxas runtime dependency after passive fork/adoption tooling moves.

### 6.5 Kalxas internal/cross-language

- Claim CBOR, Bloom, body hash/identity, `BodyKeys` and R2 key convention;
- `SentryEvent`, `IngestBatch`, duplicate/idempotency, and durable spool replay;
- coordinator routes and error/bound behavior;
- ClickHouse schema versions and old/new reader/writer windows; and
- public REST/MCP/stream contracts.

Source-cut evidence is offline and deterministic. Live R2, ClickHouse, Cloudflare, Fly, or deployed
API state is not an acceptance dependency.

## 7. Conditional designs and required decisions

### `from-genesis-indexer`

The current 189-line `FromGenesisLiveMain` has no test and combines one validating sync writer with a
Bean Index fold/pruner over the same `ImmutableDb`. It imports `NativeCrypto`, `DalekBatchVerifier`,
`MultiEraReplay`, `ChainStore`, `FromGenesisSync`, and `PeerDiscovery` from `node-app`.

PKG-10A must characterize bounded fold, reconnect, rollback/reorg, pruning acknowledgment,
replay/native verification, ImmutableDB backfill/live-follow, and clean artifact launch. D-04B then
chooses:

1. published zw3rk sync runtime;
2. zw3rk composition with narrow plugin/wire stream; or
3. retirement in favor of supported backfill/live-follow.

### Bean Index write/admin plane

Transaction submission leaves the Kalxas public data plane and moves to Bitgongjakso control-plane
use of zw3rk N2C. RocksDB checkpoint admin remains Kalxas-owned, loopback/default-off, and requires
auth/bounds if any remote exposure is retained.

### Sentry release identity

The Java coordinator is a supported Kalxas application. PKG-05A defines one explicit application
matrix before Nix, tarball, image, Fly, and workflow identities are normalized.

### Still owner-gated

- D-06 artifact repository/coordinates/signing/retention;
- D-07 Kalxas organization, remote and named release/security/operations owners;
- D-12 Bitgongjakso organization, remote and named release/security/integration/operations owners;
- final D-01B extraction tuples; and
- final D-02B supported API allowlist.

These gates do not block architecture truth, characterization, local artifacts, or disposable local
rehearsals.

## 8. Execution plan and concurrency

Every package gets one literal base, isolated branch/worktree, exact allowlist, exclusive lane lease,
red/green evidence, clean return, coordinator review, rebase/retest, ff-only integration, and
delete-on-integrate cleanup. At most the coordinator plus three implementation subagents run.

At the post-consumer R3 checkpoint, PKG-00/00B, PKG-01, PKG-02, PKG-03/03B, PKG-04,
PKG-06/06C, PKG-07/07C, PKG-09, PKG-13A/B/C, and the mandatory supported-API refresh/closure trains
are merged. The stage tables below retain the complete dependency model; they are not a claim that
those completed rows should be reissued.

### Stage 0 — establish authority

| Step | Work | Concurrency |
|---|---|---|
| PKG-00 | ADR-0040, D-01A/D-02A/D-03/D-04A/D-05/D-08/D-10 decisions, this scope dossier and canonical ledger | coordinator only |
| PKG-00B | Reproduce all 29 projects, edges, imports, mains, scripts, Worker commands, docs baseline and clean SHA | one evidence agent; G lane exclusive |

### Stage 1 — truthful controls and contract characterization

Completed first parallel train:

| Agent slot | Package | Exact purpose |
|---|---|---|
| 1 | PKG-01 | Derive all projects/edges from settings/Gradle; fail unknown projects and forbidden/expired exceptions |
| 2 | PKG-03 | Freeze wallet `/matches` and `/handle` provider/consumer contracts |
| 3 | PKG-04 | Freeze sentry JVM and Java/TypeScript shared wire contracts |

Completed second parallel train, after exact non-overlapping leases:

| Agent slot | Package | Exact purpose |
|---|---|---|
| 1 | PKG-02 | Require both Cloudflare Worker offline suites in least-privilege CI |
| 2 | PKG-03B | Freeze Kalxas `/v1/chain` to Bitgongjakso passive-tool behavior |
| 3 | PKG-09 | Move the Kalxas Leios index profile and remove `benchmark -> bean-index` |

Then run PKG-01B, the relay closure/characterization stage of LEAN-01, and the executable-root
inventory stage of LEAN-05. These produce inputs for manifests; they do not move the relay yet.

### Stage 2 — checked ownership and supported interfaces

Serial architecture/tooling packages:

1. PKG-06 Kalxas manifest/checker;
2. PKG-06C Bitgongjakso and zw3rk-complement manifests/checkers;
3. PKG-06B three-owner contract catalog;
4. PKG-02B dependency-closure CI;
5. PKG-07 supported zw3rk API census; and
6. PKG-07C removal of unused/unpublishable test edges.

Boundary repair train; the PKG-13A/B/C item is complete:

1. PKG-08A/B pending-order contract extraction;
2. PKG-15 sentry application contract extraction;
3. PKG-13A zw3rk N2C facade, followed in parallel by PKG-13B wallet and PKG-13C index adapters;
4. PKG-10A/B accepted from-genesis disposition;
5. LEAN-01 neutral follow/diffusion then relay runtime/application;
6. LEAN-05 node-tools and three-way benchmark split;
7. PoolTool/forge-report externalization; and
8. PKG-14 neutral transaction reference when the Mempool/Leios lane is quiet.

Correctness-hot B-lane packages are strictly serial and start only after current tests characterize
the touched lifecycle and the ledger records a quiet window.

### Stage 3 — artifact boundary and local rehearsals

1. PKG-16 publishes accepted artifacts only to a disposable local Maven repository.
2. PKG-17A proves clean standalone Kalxas- and Bitgongjakso-shaped consumers.
3. D-06 owner-authorized PKG-16B publishes immutable durable coordinates.
4. PKG-16C/D convert all downstream project edges to those coordinates.
5. PKG-17B repeats the clean consumer matrix from the durable repository.
6. PKG-18 materializes three disposable repository trees.
7. PKG-19/19B prove the compatibility matrix and durable workflow definitions.
8. Final manifest/catalog reruns create repository-specific D-01B tuples.
9. PKG-20K then PKG-20B rehearse history filtering twice, locally, with provenance maps.

### Stage 4 — real cuts, separately authorized

PKG-21K imports and protects Kalxas first while the monorepo remains authoritative, proves its
required checks, then removes the frozen Kalxas source set from zw3rk. After the matrix is green,
PKG-21B repeats the two-phase process for Bitgongjakso.

If phase 2 cannot proceed, the staged destination is abandoned/archived as non-authoritative; two
writable sources are never allowed.

Deployment authority remains a later DEP/BDEP train.

## 9. Acceptance predicates

A source-cut recommendation requires all of the following:

- every project/path has exactly one owner or one explicit generated/replaced disposition;
- zero unresolved manifest conditionals;
- zero zw3rk production dependency on downstream source;
- zero Kalxas production dependency on Bitgongjakso source;
- zero downstream dependency on `node-app` internals, sibling checkout, composite build, local jar,
  mutable version, or unpublished fixture;
- zero `benchmark -> bean-index`;
- from-genesis disposition implemented or the binary retired;
- all 38 current node mains and every distribution/task/script root assigned;
- all hard Java/HTTP/wire/schema/config/artifact contracts have deterministic positive and negative
  tests and a compatibility window;
- clean-cache compile, tests, distribution package, native resolution, and deterministic launch smoke
  pass on every required platform;
- checked root templates contain local build/CI/Nix/docs/config inputs and no wrong-owner source;
- secret, raw-state, ignored-local-data, and build-output scans are green;
- history/filter rehearsal is reproducible and maps old to filtered commits; and
- source removal causes no deployment or live configuration change.

## 10. Immediate next move

Run PKG-01B from a fresh literal base. Then lease B02-FUZZER-N2C's exact ten R3 rows under B+F,
confirm whether the landed facade is sufficient, and perform the mandatory census/fan-out/manifest
refresh. PKG-11 runs separately because it also requires F. B03-WALLET-LEDGER stays blocked on
LP-DEC; D-04B, D-06, D-12, and the PKG-08/PKG-15 owner decisions remain unresolved.
