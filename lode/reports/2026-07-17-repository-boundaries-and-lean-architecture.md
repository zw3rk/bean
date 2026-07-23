---
type: Report
title: "Repository boundaries and lean architecture — Kalxas extraction review"
date: 2026-07-17
---

# Repository boundaries and lean architecture

> **Current-state refresh (2026-07-23):** the topology verdict remains valid, but measurements,
> hot-lane state, `bean-commons`, wallet/tooling, and the retained `/v1/chain` runtime contract have
> changed. Read
> [the 2026-07-23 refresh](2026-07-23-repository-boundaries-current-state-refresh.md) and the updated
> [execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md) before issuing work.
> The original two-repository end state is superseded by the later
> [three-owner boundary](2026-07-23-three-owner-repository-boundary.md): zw3rk owns the Bean
> node, Bitgongjakso owns node operations/wallet/relay/integration, and Kalxas owns observation/data.

**Review basis:** the full review began at local master c2c1b1ce2d024e026e8a33db5b5b84955aa1c376,
was first reconciled through 27453aa06d557356c23259c5d205e54ca6e27a6d, and was updated on
2026-07-18 through then-current local master 5125dc37b1b1904009671eeb511501b117078354. The 37-commit
27453aa06..5125dc37b delta changes 54 files (+7,188/-210), but changes no proposed Kalxas path,
Gradle project edge, root Gradle/settings file, dependency-direction checker, or main CI workflow.
It adds the unified headless wallet CLI, deployed relay network-follow, reorg-correct epoch-nonce
folding and diagnostics, Leios closure/vote-accounting work, and the deployed #199 Conway-forge drain/
per-pool bookkeeping fix. Those changes sharpen several lean recommendations but do not change the
repository-boundary verdict or hard source-cut gates. This was a static architecture, dependency,
history, build, packaging, CI, and operations review. It did not change production or test code and
did not exercise or alter live infrastructure.

The execution-grade, multi-agent implementation sequence for this report is
[Repository boundaries and lean execution plan](../plan/2026-07-18-repository-boundaries-and-lean-execution.md).

## 1. Executive decision

### 1.1 Answers to the three questions

1. **Yes, Kalxas is a sensible separate repository — as a target architecture.** It is already a
   separately defined, deployed, operated, and roadmapped intelligence product whose public purpose is
   read-only. The sound boundary is broad: bean-index, the complete sentry data plane, the coordinator
   and API Workers,
   ClickHouse contracts, Kalxas deployment definitions, and their product documentation. The block
   producer and relay swarm remain Cardano Bean.

   **It is not safe to perform a direct directory move today.** Cardano Bean publishes no supported
   core artifacts, all modules share version 0.0.1-SNAPSHOT, the refreshed candidate surface imports 142
   distinct core classes, several application modules are used as libraries, and
   Java/TypeScript/SQL/HTTP compatibility depends on monorepo colocation. First make
   the cross-repository core/wallet contracts real. Then make one history-preserving source-ownership
   cut, followed by a staged deployment-authority cutover.

2. **Do not create another repository in the same migration.** In particular, do not immediately
   split bean-index and bean-sentry into separate repositories: both are coherent parts of the
   existing broad Kalxas definition, and a three- or four-repository topology would multiply release
   coordination before the interfaces are stable. bean-wallet is a credible later product repository
   only if it gets an independent release/security lifecycle. The relay needs a lean Gradle/application
   distribution inside Cardano Bean, not a repository split now.

3. **Yes, substantial refactoring is warranted, but boundary repair comes before cosmetic
   decomposition.** The highest-value work is to make the dependency graph truthful, publish supported
   core artifacts, stop depending on whole application modules, split bean-index internally, create a
   real relay distribution, and reduce composition-root and tooling sprawl. Large cohesive codecs
   should not be split merely to satisfy a line-count preference.

### 1.2 Recommended repository topology

| Surface | Recommendation | Reason |
|---|---|---|
| Cardano Bean core, node, producer, relay, protocol/ledger/storage/crypto, Plutus | Keep together | One consensus- and hard-fork-correctness unit; high value from atomic protocol changes |
| Broad Kalxas intelligence platform | Split after hard gates | Separate product, deployment topology, operational ownership, toolchains, roadmap, and mostly one-way dependencies |
| bean-index as a third repository | Not initially | It is central to Kalxas; a third repo adds release overhead before its internal boundaries are stable |
| bean-sentry as a third repository | Not initially | It is the Kalxas collection/data plane; capture contracts still co-evolve with core networking |
| bean-wallet | Conditional later | Distinct GUI/CLI and key-management product, but currently no independent release/update policy or stable client SDK |
| relay | New in-repo application/distribution, not a new repo | Current relay package is the full node distribution; protocol changes should remain atomic with node networking |
| testkit, tx-fuzzer, benchmark and conformance fixtures | Keep with core | White-box verification intentionally follows internal APIs |
| Raw operational evidence and presentation archives | Move future large artifacts out of Git | Artifact-storage concern, not a source-repository boundary |

## 2. What was reviewed

The review combined four independent passes: Kalxas boundary and contract analysis; alternative
repository-boundary analysis; lean/refactor analysis; and a primary reconciliation against current
master. The passes inspected:

- all Gradle modules and project-to-project runtime edges;
- representative imports at every proposed boundary;
- application entrypoints, distributions, Nix/Fly/Cloudflare packaging, and CI workflows;
- the sentry event, batch, claim, bloom, object-key, ClickHouse, and public HTTP contracts;
- source size, large files, application mains, shell/Make surfaces, and tracked artifacts;
- recent and historical path co-change as a cadence proxy;
- current architecture reports, ADRs, runbooks, and handoffs;
- current code, not only earlier reports. This matters because recent remediation has already replaced
  MultiPeerFollower's nine mutable post-construction setters with immutable MultiPeerConfig
  (node-app/.../MultiPeerConfig.java:27-100; FullNodeMain.java:2916-2924 and its following builder
  calls).

Path co-change is evidence, not a proof of independence. The project deliberately uses small commits,
and a logically atomic change may be represented by several commits. No recommendation below relies on
co-change alone.

### 2.1 Current scale and drift

| Measure | 2026-07-18 reviewed master |
|---|---:|
| Gradle subprojects | 29 |
| Main Java files / lines | 1,159 / 249,473 |
| src/test Java files / lines | 1,345 / 258,187 (excludes property/integration source sets) |
| Main Java lines in node-app + bean-index | 135,682 (54.4% of main Java) |
| Production Java files at least 1,000 lines | 24 |
| Makefile | 707 lines, 136 documented targets |
| Shell scripts under scripts/ | 141 files, about 32,955 lines |
| node-app / bean-index production main classes | 31 / 15 |
| lode/ working-tree size | about 49 MiB, of which reports are about 42 MiB |
| presentation_expose/ working-tree size | about 4.1 MiB |

The size is not inherently a defect; the concentration is. node-app and bean-index hold over half of
production Java, and application composition, reusable domain logic, operational utilities, and
diagnostics are frequently packaged together.

The architecture controls have fallen behind the tree:

- settings.gradle.kts:5-64 includes 29 projects.
- CLAUDE.md:419-428 claims its 14-module list matches settings.
- scripts/check-dependency-direction.sh now ranks only 19 projects. It gained load-bearing
  bean-commons, but still omits from-genesis-indexer and all nine sentry modules, then iterates only
  over that incomplete table and
  prints that all runtime edges are valid (lines 27-58). The most extraction-relevant edges are thus
  currently outside the architecture gate.
- CI runs the whole Gradle governance and test suite on Ubuntu and macOS for every change
  (.github/workflows/ci.yml:16-34), while the product-specific TypeScript Worker tests are not part of
  that main lane.

### 2.2 2026-07-18 master-delta review

The report itself landed on master in f5f93b980. From that landing commit to 5125dc37b, master added
35 commits across 51 files (+6,427/-210). A fresh code, dependency, packaging, and operational review
found five material developments:

- **Wallet:** `WalletCliMain`, `PaymentTxBuilder`, `NodeSession`, and `BeanNodeSession` add unified
  headless send, braid, and pool flows. This makes wallet more product-like, but does not create a
  signed CLI distribution, updater, release workflow, security lifecycle, or supported external N2C
  SDK. It strengthens the later wallet-product case and the shared N2C-facade recommendation; it does
  not make wallet part of Kalxas or make a wallet repository ready.
- **Relay:** `FollowPolicy.networkFollow`, `RelayFollower.followNetwork`, `RelayService` wiring, and
  the deployed `NETWORK_FOLLOW` Fly setting couple relay freshness to the same follow engine,
  reanchor, rollback, and shared-window behavior as the node. This is direct new evidence for keeping
  relay source with core. The future lean relay distribution must preserve this deployed path.
- **Consensus/operations:** `FromGenesisEpochNonce` gained a rollback-correct undo/refold path and
  `EtaRefoldMain` gained diagnostic coverage. The production fold belongs to the correctness core;
  the new diagnostic belongs in the proposed node-tools distribution. This work is unrelated to the
  still-unassigned `from-genesis-indexer` bridge.
- **Leios:** closure pulling in `network-protocols` and vote accounting/wiring in `node-app` evolved
  together. That reinforces core atomicity and the need to exclude unrelated Leios implementation
  types from the eventual public core artifact allowlist merely because sentry consumes
  `network-protocols`.
- **Producer correctness and deployment:** #199 teaches `MempoolPruneBlockSink` to normalize the bare
  Conway forge-block shape before decoding and makes `ProducerService` isolate per-pool bookkeeping
  failures within a slot pass. The exact bundle was then pinned across preview, preprod, and Leios on
  darwin-2. This is correctness-core plus retained producer-operations work, not a Kalxas dependency;
  it further justifies keeping the core lane frozen during structural Spark work and keeping
  `ops/darwin-2/**` in Cardano Bean.

No proposed Kalxas source path changed in the full 27453aa06..5125dc37b interval. Neither unresolved
ownership exception (`from-genesis-indexer` or the index-specific Leios benchmark/profile) changed.
The review therefore updates measurements, urgency, and acceptance criteria, but not the candidate
move list, topology decision, or hard source-cut gates.

## 3. Current architectural boundary

### 3.1 Kalxas is already a distinct product

The current product report defines Kalxas as the sentry capture fleet, body coordinator, central
ingest-to-ClickHouse pipeline, bean-index, and public API/observatory. It explicitly excludes the block
producer and relay swarm because they have a different owner
(2026-07-03-kalxas-platform-state-of-the-union.md:11-14,115-130).

That definition is internally coherent, with two ownership exceptions that must be resolved before it
can be called unconditionally read-only: BeanIndexMain/OgmiosRpc can proxy submitTransaction to N2C,
and RocksDbCheckpointAdmin exposes a mutation/admin POST surface. Both are loopback/off-by-default
operational surfaces rather than public market-data routes, but that does not settle repository or
security ownership.

The main product flow is:

- sentries observe Cardano N2N traffic and emit versioned capture events;
- the coordinator deduplicates and stores bodies in R2;
- central ingest, enrichers, fork tracking, and validators write intelligence facts;
- bean-index supplies history, derived facts, CNT/DEX and interoperability surfaces;
- ClickHouse and the API Worker expose the read-only product;
- the API Worker/SPA/MCP, coordinator Worker, Fly sentries, and index services already deploy on
  different infrastructure and cadences.

The sentry family already has deployment maturity: bean-sentry-* tags publish a tarball and GHCR image
(.github/workflows/bean-sentry-release.yml:13-69). This is not yet a stable API/repository release
boundary. The tarball/Nix paths package five applications and omit the runnable Java coordinator, the
Nix version identity is inconsistent with the release pin, and make sentry-fly-deploy can rebuild a
local bundle rather than deploying the released image. The Cloudflare Workers have their own toolchain
and state. The index runs on separate hosts and carries RocksDB/Helidon/large-heap operational concerns
that do not belong in a lean node release.

The **compile-time** dependency direction is favorable at the product level: Kalxas consumes Cardano
Bean; retained node/core modules do not compile against Kalxas. settings.gradle.kts:29-35 explicitly
describes bean-index as an optional leaf, and the sentry modules likewise depend toward core
network/ledger/storage modules. The retained wallet is nevertheless a real runtime consumer: its
IndexBackfillClient calls bean-index GET /matches/{address}, and HandleClient calls GET /handle/{name}.
Those wire contracts and mixed-version tests belong in the extraction gate.

Recent development coupling is low enough to make a released dependency plausible, but not zero. At
c2c1b1ce2, the unique full-history commit set touching the proposed Kalxas paths had 846 commits, of
which 82 also touched retained core paths (9.7%); since 2026-06-25 it was 519 and 13 (2.5%). For
bean-index plus its bridge the corresponding full-history count was 582 and 70 (12.0%), while the most
recent 1,000-commit category window was 73 and 3 (4.1%). Counts use unique hashes from git log
--format=%H -- <path-group>, sorted and intersected; merge hashes count once. Neither
c90c88ed3a00e4a1b7d32bb8c56f9e945b9518f1..27453aa06 nor 27453aa06..5125dc37b touched Kalxas paths.
These are cadence proxies, not
stability proof. The remaining cross changes are the important ones: Leios wire changes,
TxSubmission2 capture behavior, network decode tolerance, and
ledger/index correctness. A repository split must replace monorepo atomicity with compatibility CI.

### 3.2 The desired dependency after extraction

| Producer | Versioned boundary | Consumer |
|---|---|---|
| Cardano Bean | aligned core BOM and supported Java artifacts | Kalxas JVM modules |
| Cardano Bean | N2N/N2C and ledger-wire compatibility suites | Kalxas sentry/index builds |
| Kalxas bean-index | GET /matches/{address} and GET /handle/{name} compatibility | Cardano Bean wallet |
| Kalxas public API | GET /v1/chain provider/consumer contract when retained under D-11 | Cardano Bean passive fork/adoption tools |
| Sentry JVM shared contracts | generated Claim/Bloom/BodyKeys/body-identity goldens | TypeScript coordinator/API Workers |
| Kalxas writers | versioned ClickHouse migrations and writer contract | API Worker/readers |
| Kalxas public edge | executable HTTP/API schema | clients and downstream integrations |
| Cardano Bean release candidate | downstream compatibility workflow | declared supported Kalxas window |

This should be a normal released-library relationship. It should not be a Git submodule, copied core
source, an arbitrary sibling checkout, or a permanently required Gradle composite build. Those choices
would preserve monorepo coupling while losing atomic changes and a single CI view.

## 4. Can Kalxas be split sensibly?

### 4.1 Verdict: yes, with hard source-cut gates and separate readiness work

The extraction is sensible because the target has one product purpose, mostly one-way source
dependency, distinct operational credentials and deployments, significant size, and an independent
roadmap. It is not yet mechanically safe.

The hard source-cut gates are narrower than the full cleanup program: an accepted ownership/path
manifest; no moved project dependency on retained source in compile, runtime, test, processor, service,
native, or distribution closure; an explicit supported core API and immutable
artifacts durably retrievable from the approved repository; repository-local reproducible package/
launch builds on supported platforms; cross-repository
compatibility CI including wallet HTTP; and coherent artifact/release provenance. Internal Kalxas
cleanup and Java/TypeScript/SQL/API hardening are high-value independent deployment-readiness work, but
should not turn a source-ownership move into an indefinite rewrite.

For this source gate, “artifact/release provenance” means the Cardano Bean core artifacts consumed by
Kalxas plus the old-tree/new-tree extraction mapping. Normalizing sentry tarball/Nix/image/Fly identity
is R1.13 and remains a prerequisite for transferring sentry deployment authority, not for relocating
source alone.

#### Hard gate 1: define, narrow, and publish a supported Cardano Bean core

The root build assigns every project group com.zw3rk.bean and version 0.0.1-SNAPSHOT
(build.gradle.kts:4-6). No Maven publication, version-aligned platform/BOM, supported public-package
policy, or binary/source compatibility check exists.

bean-index directly depends on eight core modules plus RocksDB and Helidon
(bean-index/build.gradle.kts:11-38). Across the proposed Kalxas JVM surface there are currently 142
distinct imported core classes; bean-index alone imports about 120, while the union includes about 69
ledger, 56 network, and 10 storage types. sentry-protocol needs the N2N stack; sentry-validator
deliberately needs ledger and storage. This is not yet a deliberately small API. A separate repository
cannot be reproducible until it can consume immutable, pinned, provenance-bearing artifacts.

Before the first publication, choose explicitly between (a) a lockstep, version-aligned but documented
unstable core release train, or (b) substantial SPI/domain isolation that creates a smaller stable API.
If neither operating model is acceptable, retain the monorepo. Repair Gradle api versus implementation
metadata and define an exported package/type allowlist before publishing; a BOM aligns versions but does
not define an API. Candidate external surfaces are CBOR/identity values, network mux/protocol client
seams, ledger wire/domain types, and the minimum storage/consensus interfaces actually used downstream.
Publication acceptance includes dependency verification, checksums/signing, SBOM/provenance, external
consumer compilation, installDist/package creation, native/runtime resolution, and launch smokes on each
supported OS/architecture without a sibling checkout or composite substitution.

#### Boundary/readiness workstream 2: stop using application modules as libraries

The strongest smell is sentry-ingest -> bean-index. sentry-ingest/build.gradle.kts:12-20 pulls the whole
index application, manually excludes Helidon, and uses only eight DEX/JSON types: DexRegistry,
MinswapV2PoolPair and resolver types, PendingDexOrder/PendingOrderDetector/PendingOrders, and JsonParser.
The Helidon exclusion demonstrates the missing domain boundary; it does not create one.

Other boundary leaks are:

- from-genesis-indexer -> node-app + bean-index + storage
  (from-genesis-indexer/build.gradle.kts:6-22), importing sync/replay application internals and index
  implementations;
- benchmark -> bean-index for a small Leios profile surface;
- sentry-validator -> sentry-enricher and sentry-forktracker for BodyFetcher and BlockDag contracts;
- ledger-conway -> network-protocols solely so Mempool can return EndorserBlock.TxRef
  (ledger-conway/build.gradle.kts:11-15; Mempool.java:1523-1528).

The fix is not to hide these with exclusions. Create small domain/SPI modules or put neutral value types
below both sides. The reverse from-genesis/benchmark edges are hard source-cut gates. The
sentry-ingest/index and sentry-validator edges remain within the broad Kalxas repository and are lean
architecture work, not reasons to block source ownership indefinitely.

#### Deployment-readiness workstream 3: formalize cross-language and data contracts

The code has useful version fields, but monorepo proximity still supplies much of the compatibility:

- SentryEvent and IngestBatch have versioned CBOR envelopes.
- coordinator claim, bloom, and body-key formats are implemented in Java and TypeScript.
- R2 object keys are a public storage contract.
- ingest writes ClickHouse JSONEachRow while the public Worker queries the same schema.
- the Worker exposes REST, streaming, and MCP surfaces without an executable complete public API
  contract.

The coordinator Worker already has a useful baseline: wire.test.ts checks hard-coded Java-generated
Bloom and Claim fixtures byte-for-byte. Extend rather than reinvent it. Add automatic fixture
generation and mandatory CI, explicit unknown-version behavior and metrics, mixed-version agent/ingest
and agent/coordinator process tests in both directions, persisted spool replay across upgrade/rollback,
and reads of existing R2 keys. Define process/wire compatibility from maximum offline spool age plus
rollout and rollback duration, not an arbitrary two releases. Define existing R2-key readability
separately from object-retention and migration policy; it may need to remain indefinite. Add ClickHouse
migrations/read-write windows and an executable public API schema before transferring deployment
authority. The two identical 92-line TypeScript BLAKE2b files are a minor symptom; conformance is more
valuable than deduplicating them prematurely.

#### Hard gate 4: remove reverse compile consumers and pin retained wire consumers

After the move, Cardano Bean must not compile against Kalxas. Assign or decouple:

- from-genesis-indexer: move the bridge with Kalxas after introducing a narrow sync/fold SPI, or retain
  a core-owned adapter that talks to a stable index boundary;
- the Leios index profiler: move it to Kalxas/index-owned benchmark code;
- transaction submission inside BeanIndexMain: move the submit gateway to core, or retain it in Kalxas
  as a separately bound/authenticated write plane with an explicit threat model and mixed-version tests;
- bean-wallet: keep GET /matches/{address} and GET /handle/{name} compatible and test old/new wallet and
  index combinations. The done condition is no retained compile edge **and** supported retained wire
  edges, not merely a clean Gradle graph.

#### Hard gate 5: make build and operations repository-local

The root Makefile owns sentry, index, Worker and relay targets. flake.nix mixes node and Kalxas shells,
packages, images, and NixOS modules. Index deployment assumes a cardano-bean checkout. The API deploy
stamps this repository SHA. Normal CI builds everything together.

The extraction inventory must be a checked path manifest, not prose. It must cover root settings/build
logic and the convention plugin (or replacements), flake/lock inputs, Gradle tasks, Nix packages,
release workflows, all sentry/index config examples, environment and bundle names, deploy/test scripts,
schema files, runbooks, domain/DNS/Terraform inputs, and provenance tags. A dry run must fail on both a
missing approved path and an unintended retained-core path. The external infrastructure repository
remains authoritative for host configuration; do not copy it into a third competing source of truth.

#### Hard gate 6: make ownership, release identity, and compatibility explicit

There is no CODEOWNERS file. Documentation names producer/consensus, networking/intelligence, and
indexer/analytics streams, but repository extraction should follow an accepted owner and release duty,
not invent one. Cardano Bean releases must run a downstream Kalxas compatibility suite; Kalxas must pin
and test its declared supported core window. Sentry packaging must explicitly include or exclude the
Java coordinator, propagate one immutable semantic version through tarball/Nix/image, and deploy Fly
from that exact released image rather than an unrelated local rebuild.

### 4.2 Candidate target inventory (R0.1 makes it exact)

The initial Kalxas repository should own:

- bean-index;
- sentry-event, sentry-spool, sentry-protocol, sentry-agent, sentry-ingest, sentry-enricher,
  sentry-forktracker, sentry-coordinator, and sentry-validator;
- cloud/sentry-api-cf, cloud/coordinator-cf, cloud/sentry-fly, and cloud/cf-terraform;
- config/sentry-clickhouse, including versioned schema migrations;
- Kalxas-specific Nix packages/modules, release workflows, scripts, environment examples, and tests;
- new repository root settings/build/version-catalog/convention logic (including the behavior currently
  supplied by buildSrc), selected flake/lock inputs, and mandatory CI/security metadata;
- Kalxas plans, ADRs, runbooks, operational handoffs, contract fixtures, and public API documentation;
- from-genesis-indexer after its node-app dependency is replaced or its ownership is explicitly decided;
- the index-specific Leios profiler currently in the shared benchmark module.

bean-index should move with Kalxas initially even though parts of it are generic. It is named as a
canonical platform component, contains the DEX/CNT and public data product, and leaving it behind would
preserve most of the coupling. Reassess a generic index repository only after at least two stable
cross-repository release cycles and only if meaningful non-Kalxas consumers/owners exist.

The following stay in Cardano Bean:

- cbor, crypto, crypto-ffi-sodium, network-mux, network-protocols;
- Byron/Conway/Dijkstra ledger, consensus, storage, and Plutus;
- node-app, block production, relay, and producer operations;
- bean-wallet until it becomes a separately released product;
- testkit, tx-fuzzer, general protocol/ledger benchmarks, and authoritative conformance fixtures;
- cloud/relay-fly and node deployment sources.

bean-commons and ledger-api remain in Cardano Bean during preparation. bean-commons is now
load-bearing through node-app's bounded `/v1/chain` parser; ledger-api remains an unconsumed
placeholder. Neither moves to Kalxas merely because it is small, and neither may be exported or
consumed across the new repository boundary unless the supported-core decision accepts it. They do
not block the source cut while retained and unexported; ledger-api should gain real consumers or leave
the default graph.

R0.1 must turn this candidate list into a machine-checked manifest. Broad labels such as “relevant
scripts” are not sufficient: enumerate config/sentry*.properties.example, release workflows, deploy and
verification scripts, build conventions, Nix inputs, fixtures, and documentation, and explicitly reject
unintended core paths in the extraction rehearsal.

### 4.3 Source move and deployment move are different events

**Source ownership should move once.** Land all hard source-cut gates in the monorepo, rehearse a
filtered history import, then perform one coordinated source cut for the complete agreed Kalxas
surface. Remove
the old paths in the same merge window and leave pointers and consumer contract tests behind.

A component-by-component source move would create split-brain ownership: Java codecs, TypeScript
implementations, SQL schema, fixtures, scripts, and documentation would drift across a temporary and
arbitrary boundary. Temporary source-checkout or submodule workarounds would likely become permanent.

**Deployment authority should move gradually after the source cut.** The source relocation must not
deploy anything. Continue running the existing artifacts, then transfer deployment responsibility with
rollback and provenance in this order:

1. public API Worker;
2. coordinator Worker;
3. sentry fleet;
4. ingest/enrichment/fork/validation services;
5. bean-index services last.

Where possible, the first deployment from the new repository should be byte-identical to a previously
verified artifact. Preserve an old tag/commit -> new repository commit -> deployed artifact map.

### 4.4 Alternatives critically assessed

| Alternative | Advantage | Failure mode | Decision |
|---|---|---|---|
| Keep the monorepo indefinitely | Atomic cross-component changes; one build | Product ownership, credentials, CI and release surfaces continue to sprawl | Accept only if team size makes release coordination unaffordable; otherwise not preferred |
| Move Workers now, JVM later | Easy first move; independent toolchain | Long-lived split-brain contracts and root scripts remain hidden owner | Tactical exception only for urgent security/ownership need |
| Move all directories now | Fast organizational result | Unpublished core, reverse dependencies, brittle source checkout coupling | Reject |
| Separate sentry, index, API, and core repos at once | Maximum nominal separation | Four-way compatibility and operator overhead before stable seams | Reject |
| Prepare in monorepo, one source cut, staged deploy cutover | Preserves atomic work until contracts exist; clear ownership afterward | Requires disciplined prerequisite work and a coordinated cut | **Recommended** |

## 5. Should anything else become a repository?

### 5.1 No additional immediate split

The broad Kalxas carve-out is already large enough and produces the cleanest initial two-repository
model. Creating another repository in the same program would make it harder to tell whether failures are
caused by the architecture or the simultaneous release migration.

### 5.2 bean-wallet: conditional later split

bean-wallet is a plausible independent product: about 12,792 main Java lines, GUI and CLI entrypoints,
JavaFX, native HD-key operations, vault/key-management security, and a potential user-facing release
cadence. It also appears mostly as a leaf; core code does not depend on it. The new unified headless
CLI makes send, braid, and pool flows concrete product surfaces, and its `NodeSession` seam improves
testability.

It is not ready to split. It consumes raw CBOR, crypto/FFI, network-protocol, and Conway ledger types
(bean-wallet/build.gradle.kts:7-21), independently assembles N2C client flows, and has no dedicated
signed distribution, updater, release workflow, or compatibility policy. Some tasks are core
verification/operations rather than wallet product features, such as reject differential, load/smoke
flows, and pool re-registration. `BeanNodeSession` also still assembles the repository's raw N2C
connection/query/submission types; the internal seam is not yet a supported external client SDK.

Decision gate: split only if the team commits to bean-wallet as a supported, separately shipped
product. Before that, create a supported N2C client/transaction-building API, separate GUI/core/tooling
internally, and establish a security release and update process. Otherwise keep it as an in-tree
reference client and integration surface.

### 5.3 relay: split the deployable, not the repository

make dist-relay currently runs :node-app:installDist and copies the entire node application
(Makefile:129-133). The distribution therefore carries full-node dependencies such as snapshot codecs,
ledger/Plutus/consensus code, and native-facing modules even when relay mode does not execute them.

Current master has also deployed relay network-follow. A lean distribution must preserve
`FollowPolicy.networkFollow`, its bootstrap-peer follow session, shared-window freshness, bounded tip
reanchor, rollback authority, producer block-push coexistence, and the `NETWORK_FOLLOW` Fly property.
These are acceptance criteria, not optional packaging details.

Create an in-repo relay-app/relay-runtime distribution with an explicit dependency and binary-size
budget. First make a class-level ownership map: the node.relay package mixes public-relay runtime with
producer adapters. MempoolTxConsumer/Provider, N2nDuplex/Responders and RelayUpstreamClient import the
Conway Mempool, while RelayBlockPushClient/Feed import ForgeLoop; those producer-side adapters should
remain in node-app or sit behind narrow interfaces. Move neutral transaction identity and relay
descriptor values below ledger/sentry application packages. Keep source with the node until the new
module has demonstrated a genuinely narrow API and an independent owner/cadence. Relay changes
currently co-evolve with node networking and fork/adoption behavior, so a repository split would reduce
safety today.

### 5.4 Keep the correctness core together

Do not create repositories for CBOR, crypto, native bindings, mux/protocols, ledgers, consensus,
storage, or Plutus merely because Gradle modules exist. They form one hard-fork and consensus
correctness unit. Publishing aligned artifacts is useful; independent source ownership is not.

Likewise keep testkit, fuzzer, conformance corpora, and core benchmarks with that unit. Their dependence
on internal APIs is intentional. A reusable library is not automatically a separately governed product.

### 5.5 Evidence storage is not a repository split

Large raw captures and presentation archives make the tree noisier but should not cause a source repo
split. Establish a forward policy: Git keeps concise reports, hashes, manifests, reproduction commands,
small deterministic fixtures, and immutable artifact references; R2/release assets/LFS hold large raw
captures. Do not rewrite history solely for the present roughly 85 MiB of tracked blob content, and do
not evict authoritative conformance/golden fixtures without a deterministic provenance mechanism.

## 6. What should be refactored?

### 6.1 P0: make architecture controls truthful

The dependency-direction gate is the first fix because every later refactor depends on it. Derive all
projects from settings/Gradle, fail if one is unclassified, inspect every runtime project edge, and keep
only explicit documented composition-root exceptions. Generate the module inventory/diagram used by
documentation from the same source.

Add component CI lanes now: core Java, index Java/distribution, sentry Java plus Java/TypeScript wire
tests, Worker/SPA tests, and cross-component compatibility. Retain a scheduled/full integration lane.
Path-based selection must use the dependency closure so a core change still exercises downstream
consumers.

Documentation drift is part of the architecture risk, not housekeeping. CLAUDE.md says 14 modules
match settings when 29 exist. The tech-debt scanner and presentation snapshots are also based on older
module sets, and settings references a missing remediation handoff. The link/frontmatter gate is already
fatal and currently red; repair its baseline and ensure it cannot be bypassed. Generate volatile
inventories rather than maintaining several hand-written lists.

### 6.2 P0/P1: create real boundaries inside the build

#### Split bean-index by responsibility

bean-index has 304 main Java files and about 62,701 main lines. Its packages already expose bounded
contexts, but Gradle publishes one application artifact. Introduce a small number of coherent modules:

- index-core: ingest/read domain, points, matches, mutation and query contracts;
- index-storage: in-memory, LSM, off-heap, RocksDB, schema and migration implementations;
- index-projections/analytics: ledger accounting, CNT/DEX, anchors and optional Leios adapters, with a
  small DEX/pending-order domain contract;
- index-servers: Kupo/Ogmios/UtxoRPC/Rich/Cardanoscan transports;
- index-app: typed configuration and composition only;
- index-tools: backfills, repairs, audits, exports, and profiles packaged separately.

Do not create a module per package. The acceptance test is that sentry-ingest and benchmarks can depend
on a narrow artifact without RocksDB/Helidon/server code, and the final Kalxas build can state exactly
which core API each layer consumes.

QueryIndex.java:34-206 is also becoming a capability grab-bag. Several advanced operations default to
empty/no-op for minimal test stubs. All four real backends currently override those defaults, so this is
interface/future-backend ambiguity rather than evidence of a present production query defect. Add a
backend contract test and remove the defaults, or split read capabilities (UTxO, history, metadata,
assets, accounts/protocols). BackendCapabilities currently describes storage/history traits only
(backend/BackendCapabilities.java:19-37), not supported query surfaces.

#### Create a supported client/network seam

network-protocols is about 17,452 main lines and combines N2N, N2C, peer selection, Leios, and relay
support. Sentry mainly needs N2N capture; wallet and index need N2C clients. First publish supported
facades and a shared N2C client that replaces duplicated socket/mux/handshake/LSQ/submission assembly in
wallet and index. Consider separate N2N, N2C, peer-selection and Leios artifacts only when package-edge
tests show that the separation is stable.

Where practical, separate native-free ledger wire/types/decoding from the full phase-1/phase-2 rule
runtime. Index/enricher clients that only decode should not inherit Plutus/native/snapshot machinery.
Do not force accounting/validation consumers onto a decoder-only abstraction when they genuinely need
rules; enforce the distinction with dependency and distribution tests.

Move ledger-neutral transaction identity/reference values below both the Conway Mempool and Leios wire
types. This removes the current ledger-conway -> network-protocols wire-model leak and supports a lean
relay/sentry client without importing full ledger implementations.

#### Make sentry contracts small and explicit

Most sentry modules are already small; do not fragment them further. Retain `sentry-event` as the
existing wire-contract module for event/batch codecs, body keys, claims, and bloom formats. Repair only
the application-to-application leaks: move `BodyFetcher` and the fork-analysis domain needed by
multiple applications below their application roots. sentry-ingest and bean-index analytics should
share a narrow DEX event/domain contract rather than a server module.

### 6.3 P1: decompose orchestration and state mixtures

The file-size rule in CLAUDE.md says files should stay below roughly 1,000 lines; the 2026-07-23
refresh has 25 production files above that threshold. The important targets are not every large file, but classes
that combine orchestration, lifecycle, state transitions, persistence, queries, and telemetry:

| File | Lines | Recommended seam |
|---|---:|---|
| BeanIndexMain | 3,538 | Typed config; IndexRuntime; projection, server and operational-job assemblies |
| FullNodeMain | 4,044 | Bootstrap/storage, validation, diffusion, follow/governor, producer/Leios/Mithril/checkpoint lifecycle assemblies; a small declarative main |
| MultiPeerFollower | 4,706 | Peer session/factory, governor/stall state, reconciliation, candidate adoption/reanchor; characterize concurrency first |
| RocksDbIndex | 2,367 | Schema/metadata, read DAO, write/undo journal, analytics/cache, checkpoint/lifecycle |
| LedgerState | 1,966 | Bootstrap/seeding, live state/undo, epoch/reward/governance transitions, snapshot/checkpoint codec |
| Mempool | 2,297 | Admission, capacity/eviction, overlay/revalidation, drain/rollback journal, snapshot/wait facade |

MultiPeerConfig is already a good completed first step; do not repeat the retired setter TODO. The next
MultiPeerFollower change should be protected by direct tests for session cancellation, fork choice,
reconciliation, deep rollback/reanchor, and watchdog behavior.

Large exhaustive parsers/codecs such as UplcParser, HardForkApplyTxErrCodec, ScriptContextBuilder, and
snapshot decoders may be cohesive despite their size. Split only where the resulting ownership and test
seams are clearer.

### 6.4 P1: remove production/tooling and test-contract sprawl

node-app contains 38 production main classes and bean-index 15. Excluding the actual application roots,
many are probes, replays, soaks, audits, repair jobs, exports, and benchmarks. Put them in a small number
of tools source sets/distributions and move microbenchmarks to JMH. Operators should still get supported
tools, but production images and application APIs should not carry every diagnostic.

The new `EtaRefoldMain`, `VoteMissReport`, and `RelayFreshnessSpikeMain` make this recommendation more
urgent. They are valuable operational/RCA capabilities; that value is precisely why each should have a
declared execution contract and supported tools home instead of silently enlarging the main runtime
artifact.

Separate unit, integration, diagnostic, soak, and benchmark execution contracts. Tests that depend on a
live service/local database and silently skip do not make the default unit lane stronger. Default tests
should be deterministic; live and long-running gates should be explicit and visible.

### 6.5 P1/P2: complete or remove placeholder seams

As of the 2026-07-23 refresh, bean-commons is a well-scoped, load-bearing phase-one security library:
`SentryChainClient` uses `BoundedJson` for the retained `/v1/chain` HTTP boundary. Adopt its remaining
BoundedHttp/AtomicFiles/VerifiedArtifact utilities one trust boundary at a time behind characterization
tests. Keep strict admission criteria so commons does not become a junk drawer, and do not export it to
Kalxas merely because retained node-app consumes it.

ledger-api contains one production enum, BootstrapMode, and has no production consumer. It is also a
node bootstrap choice rather than a meaningful ledger API. Either turn it into a load-bearing, supported
era/ledger seam with real consumers, or move the enum to node configuration and remove the module. Do
not publish an empty architectural promise as the cross-repository API.

### 6.6 P2: lean build, scripts, CI, and artifacts

- Replace the current relay copy of node-app with a dependency- and size-gated relay distribution.
- Make the Makefile a thin discoverable dispatcher after reducing targets and extracting tools. The
  literal NUL byte is fixed and the text-integrity gate now covers build/workflow text; preserve that
  guard and remove only separately reproduced duplicate lint invocations.
- Consolidate substantive repeated shell engines, especially ClickHouse transport/evidence handling,
  Fly machine enumeration, and the Sundae/WingRiders backfill loaders. Do not create a generic shell
  helper library merely to deduplicate usage/die functions.
- If both Workers remain in Kalxas, consider a small Worker-compatible shared package for identity/CBOR
  only when it represents a real contract. Cross-language goldens matter more than saving 92 lines.
- Adopt forward artifact retention for raw stream frames, mockups, generated presentations, and repeated
  authority snapshots while retaining small reproducible fixtures and manifests in Git.

## 7. Concrete TODO plan

The priorities below are ordered by dependency, not just value. Hard source-cut gates are R0.1-R0.3,
R0.6, R1.1, R1.2, R1.6, R1.11, R1.12, and R2.1. R1.8-R1.10 and R1.13 are required before transferring
deployment authority. The other items are governance or lean/readiness work with independent value; they should
not make source ownership wait for an indefinite internal rewrite.

### P0 — decide and make the current architecture truthful

| ID | TODO | Done when |
|---|---|---|
| R0.1 | Approve an ADR and checked path manifest defining broad Kalxas ownership | It lists every source/config/doc/infra/build path; rejects unintended core paths; assigns from-genesis-indexer and Leios profiling; and requires transaction submission to move to core or become a separately bound/authenticated Kalxas write plane |
| R0.2 | Assign owners and release duty | CODEOWNERS/owner metadata and escalation paths exist for core, Kalxas, wallet, producer ops and external infra |
| R0.3 | Replace the incomplete dependency gate | All 29 settings projects are discovered; unclassified projects and every forbidden runtime edge fail CI |
| R0.4 | Generate the module inventory | CLAUDE/architecture output is produced or verified from the same Gradle graph; stale lists cannot pass |
| R0.5 | Add component CI lanes | Core, index, sentry, Workers/SPA and cross-contract lanes are required; full dependency-closure/nightly coverage remains |
| R0.6 | Inventory every proposed boundary contract | Java APIs, CBOR/wire versions, object keys, SQL tables/views, wallet GET /matches/{address} and /handle/{name}, other HTTP routes, environment variables, artifacts, deploy paths and infra pins have owners and compatibility rules |

### P1 — construct the external boundary while still in the monorepo

| ID | TODO | Done when |
|---|---|---|
| R1.1 | Define and narrow the supported core API/dependency budget | Exported package/type allowlist and Gradle api/implementation metadata are explicit; Kalxas compiles only against that surface; the team chooses lockstep-unstable versus stable-SPI policy |
| R1.2 | Publish immutable aligned Cardano Bean artifacts and a BOM | Signed/checksummed artifacts have dependency verification, SBOM/provenance and correct metadata; an external build compiles, packages and launch-smokes Kalxas on supported OS/architectures without a source checkout/composite build |
| R1.3 | Split bean-index into coherent internal artifacts | Sentry/benchmark consumers can select domain contracts without Helidon, RocksDB, server or app wiring |
| R1.4 | Remove sentry-ingest -> whole bean-index | Both depend on a small DEX/pending-order/JSON boundary or a versioned event contract |
| R1.5 | Create a supported N2C client facade | Wallet and index no longer duplicate socket/mux/handshake/LSQ/submission assembly |
| R1.6 | Remove reverse/source-checkout consumers and pin runtime consumers | from-genesis-indexer and Leios profiling have an assigned home or narrow SPI; retained code has no compile edge to Kalxas; moved projects have no retained source dependency in any build/runtime/test/distribution configuration; wallet/index old-new combinations pass for matches and handles |
| R1.7 | Remove ledger/network wire-model leakage | Mempool exposes a neutral tx reference and the Leios adapter constructs wire values |
| R1.8 | Harden sentry/coordinator contracts | Existing Java-generated fixture tests become automatic/mandatory; unknown versions emit defined behavior/metrics; agent-ingest/coordinator mixed-version processes and persisted spool upgrade/rollback pass for the offline-spool/rollout window; existing R2-key reads pass for their separately defined retention/migration policy |
| R1.9 | Version ClickHouse schema | Ordered migrations, writer/reader compatibility tests, rollback/backfill policy, and minimum supported schema are documented and executable |
| R1.10 | Publish executable service API contracts | REST/stream/MCP plus wallet matches/handle route shape, limits and compatibility policy are tested against the Worker/index and mixed versions |
| R1.11 | Make Kalxas builds repository-local | Dry-run tree contains all root/convention/Nix/config/script inputs; creates distributions and launch-smokes supported platforms/native deps; deploy scripts accept only reproducible provenance-bearing artifacts |
| R1.12 | Establish cross-repository compatibility CI | Cardano Bean release candidates test the declared Kalxas window; Kalxas tests its declared supported core window and retained wallet HTTP consumers |
| R1.13 | Normalize sentry release identity | Java coordinator is explicitly included or excluded across Make/Nix/releases; one immutable version identifies tarball/Nix/image; Fly deploys that exact released image instead of a local rebuild |

### P2 — perform one source cut, then staged deployment cutover

| ID | TODO | Done when |
|---|---|---|
| R2.1 | Rehearse filtered-history extraction | A disposable repository contains every approved path/history, fails on missing or unintended paths, and both repositories package/launch green from pinned artifacts |
| R2.2 | Freeze and execute one source-ownership cut | Approved Kalxas paths are added to the new repo and removed from Cardano Bean in one coordinated window; old locations contain navigation pointers |
| R2.3 | Prove the source cut deploys nothing | Existing production artifacts and infrastructure remain byte/config unchanged immediately after source relocation |
| R2.4 | Move API and coordinator Worker authority | New-repo deploys have rollback, credential ownership and old/new commit provenance |
| R2.5 | Move sentry fleet authority | Bundle/image identity, regional coverage, spool compatibility and rollback are proven |
| R2.6 | Move central JVM services | Ingest durability, event replay, ClickHouse compatibility and validators are proven from new-repo artifacts |
| R2.7 | Move index authority last | Each network's data/checkpoint/schema compatibility, service rollback and artifact provenance are proven |
| R2.8 | Observe two stable release cycles | Only then consider whether generic index or sentry consumers justify another repository |

### P1/P2 — leaner code and operations in parallel

| ID | TODO | Done when |
|---|---|---|
| L1 | Build relay-app/relay-runtime with budgets | A class ownership map keeps producer/Mempool/ForgeLoop adapters in node-app; relay distribution has an allowlisted dependency graph/size ceiling and no unrelated node/ledger/snapshot tooling |
| L2 | Decompose BeanIndexMain and FullNodeMain | Typed configuration and lifecycle assemblies leave small declarative entrypoints; shutdown/failure tests pin behavior |
| L3 | Decompose MultiPeerFollower after characterization | Session, governor/reconciliation and adoption/reanchor responsibilities are separate without changing fork/cancellation behavior |
| L4 | Split RocksDbIndex behind schema/rollback tests | Read, mutation/undo, schema/migration, cache and lifecycle responsibilities have explicit ownership and reopen/rollback equivalence tests |
| L5 | Harden QueryIndex backend capabilities | Every real backend passes a complete contract; empty defaults are removed or capability interfaces make future unsupported operations explicit |
| L6 | Separate tools from production applications | Node/index probes, repairs, audits, soaks and profiles are in supported tools distributions/source sets, not default runtime APIs |
| L7 | Make test execution contracts explicit | Unit tests never silently depend on operator state; integration, diagnostic, soak and JMH lanes are separately invocable and visible |
| L8 | Keep bean-commons narrow and complete bounded adoption | The `/v1/chain` `BoundedJson` consumer is characterized; each additional hardened utility has a named trust-boundary adopter; no generic helper dumping ground or automatic exported-API status |
| L9 | Complete or remove ledger-api | It either becomes a real consumed era/ledger API or the one enum returns to node config and the module disappears |
| L10 | Reduce build/script duplication | NUL/duplicate gates are fixed; substantive ClickHouse/Fly/DEX engines are shared behind regressions; Make remains a thin dispatcher |
| L11 | Adopt forward evidence retention | New large captures/generated presentations use content-addressed external artifacts with hashes/manifests; authoritative small fixtures remain in Git |

## 8. Risks, counterarguments, and stop conditions

### Monorepo atomicity is genuinely valuable

Network and ledger changes have required simultaneous sentry/index changes. A split without current and
previous version compatibility testing would be less safe than the monorepo. If the source-cut
compatibility gate R1.12 cannot be made reliable, stop the source extraction and retain the monorepo
with component CI/ownership instead. Failures in R1.8-R1.10 stop transfer of the affected deployment
authority; they do not by themselves block a source-only ownership cut when the hard source-cut gates
remain green.

### A small team may not be able to afford another release train

Independent repositories impose dependency updates, vulnerability response, release notes, artifact
retention and operator coordination. The broad two-repository model minimizes this cost. If ownership
cannot be staffed, repository separation will not create ownership and should wait.

### A repository split will not make bean-index lean

BeanIndexMain, RocksDbIndex, query capabilities, server transports, and operational tools remain broad
regardless of Git location. Internal modularization and the DEX/domain contract extraction are
high-value lean/readiness work and reduce migration risk. They are not a blanket hard source-cut gate:
only the parts needed to eliminate retained compile edges, publish the supported boundary, and prove
repository-local builds must precede the source cut. The remaining decomposition may continue in the
Kalxas repository after ownership moves.

### Do not optimize only for line counts or binary megabytes

Consensus codecs and exhaustive parsers often need locality. A class/repository/module split is justified
only when it creates an ownership, lifecycle, dependency, compatibility, security, or deployment seam.

### Do not duplicate external infrastructure authority

The external infra repository already owns NixOS hosts, Caddy, ClickHouse service configuration,
firewalls and secrets. The Kalxas repository should own product schemas/artifacts/deploy contracts and
pin the infra integration. It should not copy host truth and create a third conflicting deployment model.

## 9. Final recommendation

Approve the broad Kalxas boundary, but treat extraction as the outcome of explicit cross-repository
gates, not a directory move. Make the graph truthful, define and publish the core API, eliminate retained
compile edges, pin wallet wire compatibility, prove repository-local packages and dual-repository CI,
then transfer source ownership once. Continue internal boundary/contract hardening before transferring
deployment authority gradually.

In parallel, make the existing repository leaner where the payoff is independent of the extraction:
create a real relay distribution, modularize bean-index, simplify the major composition roots, separate
tools/tests by execution contract, and finish or remove placeholder modules. Revisit wallet only as a
product decision and revisit a third index/sentry repository only after Kalxas has demonstrated stable
released boundaries.
