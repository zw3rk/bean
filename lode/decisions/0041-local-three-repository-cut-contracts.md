---
type: ADR
title: "ADR-0041: Contracts for the authorized local three-repository cut"
date: 2026-07-26
---

# ADR-0041: Contracts for the authorized local three-repository cut

- **Status:** Accepted for local implementation
- **Decision base:** `ea3cf80631778f48041305ba99d54f23935c220d`
- **Related:** [ADR-0040](0040-three-owner-repository-boundary.md),
  [full local split ledger](../handoff/2026-07-26-three-owner-full-local-split.md), and
  [post-consumer R3 checkpoint](../reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)

## Context

ADR-0040 accepted the three product owners but deliberately left the source cut owner-gated. The
owner has now authorized planning and performing the complete local split along that boundary and
has explicitly requested parallel implementation. The authority is sufficient to resolve local
repository naming and contract design. It does not authorize creating or pushing remotes, publishing
to a durable external artifact service, deploying, transferring credentials, or changing live
infrastructure.

At the decision base the physical cut is still blocked by 1,975 conditional paths, 31 cross-owner
production project edges, one cross-owner test edge, seven temporary graph exceptions, and 1,189
non-proposed supported-API census rows. A directory copy or a published `node-app` jar would hide
those defects and is rejected.

## Decision

### 1. Local repository identities

The local repositories are:

| Owner | Path |
|---|---|
| zw3rk | `/Users/angerman/Projects/iohk/cardano-bean` |
| Bitgongjakso | `/Users/angerman/Projects/bitgongjakso/cardano-bean` |
| Kalxas | `/Users/angerman/Projects/kalxas/cardano-bean` |

The existing `/Users/angerman/Projects/bitgongjakso/www` repository is unrelated and protected from
the split. These paths settle only the local parts of D-07 and D-12. Remote organizations, URLs,
duty rosters, branch protection, publication, and deployment remain unresolved external work.

### 2. Local artifact identity

The zw3rk repository produces an aligned, non-snapshot Maven family:

    group: com.zw3rk.bean
    version: 0.1.0-cut.<first 12 hexadecimal characters of CUT_SHA>
    platform: bean-platform

The exact module set and supported API are generated and checked from the final boundary state.
`node-app` is not published. New zw3rk follow, sync, observation, ledger-projection, or storage-read
libraries may be published only when they contain no application main, mutable application
lifecycle, downstream source, or deployment behavior.

The initial family includes `cbor`, `crypto`, `crypto-ffi-sodium`, `network-mux`,
`network-protocols`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `consensus`, `storage`,
`plutus-uplc`, and the accepted new contract libraries that have an observed consumer. The BOM and
standalone proof must include the `plutus-uplc` transitive/native closure; omitting it because the
current census has no direct Plutus rows is a known publication defect.

For the local cut, artifacts are published once to a coordinator-owned directory outside all three
source repositories. The artifact ledger binds coordinate, SHA-256, source SHA, POM, Gradle module
metadata, dependency graph, license, SBOM, and provenance. Consumers require an explicit repository
URI and exact version; `mavenLocal`, a sibling checkout, composite substitution, an unpublished jar,
dynamic version, snapshot, or source fallback is forbidden. The materialized repositories must fail
when the exact repository or checksum is absent.

This settles the local build equivalent of D-06. It makes no durable availability, signing-service,
retention, or remote-publication claim.

The runnable Bean node is a separate, non-Maven distribution. It is built only from a clean
checkout at the exact source SHA and installed atomically into a new external directory. Its
canonical `tar.gz` contains the `node-app` runtime closure, an exact JDK, the mandatory
libsodium-vrf, blst, and libsecp256k1 native libraries, and a fixed launcher. Adjacent provenance,
CycloneDX, payload, and repository SHA-256 ledgers bind that complete closure. Archive construction
uses the pinned GNU tar and gzip from the Nix development shell with sorted paths, fixed time,
numeric ownership, hard-link dereferencing, and gzip timestamp/name suppression.

Verification is valid only when the supplied source SHA equals the verifier checkout's exact
`HEAD` and that checkout is clean. Extraction first copies the exact allowlisted five-file
repository into a mode-`0700` private snapshot, verifies that snapshot, and extracts the archive
from that same snapshot. It never verifies one mutable public path and later reopens it for
extraction.

The distribution is the only cross-repository node-execution boundary. It must exclude every
project JAR whose authoritative module-layer owner is Bitgongjakso or Kalxas. It must also scan JAR
entries for shaded fork-oracle utilities, `NetworkForkMain`, and optional operator-provider service
descriptors. `node-app` remains forbidden from Maven publication. A downstream integration test may
launch the verified extracted node and use a supported wire protocol; it may not regain a
`node-app` project/source dependency. The zw3rk producer/native-smoke runner must not invoke the
Bitgongjakso `tx-fuzzer`; the Bitgongjakso consumer runner accepts an already verified and extracted
distribution. Cross-host runtime cells remain D-08 gates and are not implied by a same-host local
smoke.

### 3. Supported pre-1.0 surface

D-02B is accepted as a generated exact allowlist, not as every `public` declaration. The final
allowlist contains:

- the already proposed R3 core types that remain observed by a real downstream consumer;
- types introduced by the accepted immutable projections and follow/sync/storage/observation
  contracts below; and
- no `node-app` implementation class.

Every allowlisted type is lockstep across the `0.x` family. Package/type removal or incompatible
signature change requires the downstream matrix in the same change. The checker must prove that
every downstream bytecode dependency is allowlisted and that an unused allowlist entry fails as
stale. This policy accepts the shape of D-02B; the literal final table and hash are accepted only
after the remediation cards and clean external-consumer tests pass at one committed SHA.

An existing record, enum, sealed value, or read-only interface may be reclassified directly after
declaration and transitive-signature review proves the projection constraints below. It does not
need a semantically empty wrapper merely because the R3 census conservatively called it
`adapter-needed`. Records containing arrays, buffers, mutable collections, borrowed storage, or
mutable nested values do not pass by declaration kind alone.

### 4. Immutable ledger consumer projections

LP-DEC is accepted with these constraints:

- projection values are records, sealed value types, or read-only interfaces;
- arrays, buffers, maps, sets, and lists are copied at construction and on exposure;
- identifiers and encoded bodies have explicit byte ownership;
- rollback/replay points, era, network, and protocol-version identity are explicit;
- decode/validation failures are data with bounded diagnostics, never leaked mutable validator state;
- no projection exposes a live UTxO map, mempool, ledger state, application wiring, native handle,
  storage engine, lock, thread, callback into mutation, or implementation-specific checkpoint;
- CBOR/era goldens, rollback/replay equivalence, malformed input, defensive-copy, and serialization
  stability tests bind the first contract; and
- product-specific mapping remains in the downstream repository.

The contracts may be divided into small artifacts by capability. A generic catch-all ledger facade
is prohibited. This resolves LP-DEC for B03-B07 and K02-K12; each child still has to implement and
prove its exact projection.

### 5. Relay, follow, sync, storage, and observation seams

- zw3rk owns neutral follow session/dial/policy/sink behavior, node-side relay client contracts,
  immutable diffusion/health observations, and retained adapters over `ChainDb`, mempool, forging,
  and active node state.
- Bitgongjakso owns relay application/swarm/auth/server/fleet/health tools and may depend only on
  the neutral zw3rk contracts plus core protocol artifacts.
- D-04B is settled by retiring the optional `from-genesis-indexer` application. Its single 189-line
  main has no test, directly composes six `node-app` implementation types, and duplicates supported
  Bean Index backfill/live-follow outcomes solely to optimize one-process disk retention. Its
  history and retirement rationale remain visible in the Kalxas history/provenance, while normal
  Bean Index backfill and live follow remain supported. A future fold-during-sync product requires a
  new bounded settled-block/sync stream contract; it cannot revive the source edge or publish
  `node-app`.
- Storage contracts provide immutable reads, cursors, checkpoints-as-values, and explicit close/
  corruption behavior. They never expose a storage engine or mutable off-heap structure.
- Observation contracts contain immutable events and metrics. They never expose node scheduling,
  consensus mutation, or application wiring.

`Main --relay-mode` is removed. Node and relay distributions become separate applications.

### 6. Kalxas-owned internal contracts

Kalxas owns:

- a narrow pending-order/DEX contract library used by Bean Index and sentry ingest; and
- neutral sentry event, body-fetch, fork-DAG read, and validation-domain libraries used by the
  sentry applications.

These libraries contain no application main, server lifecycle, storage implementation, Cloudflare
deployment, or live credential behavior. This resolves the PKG-08 and PKG-15 design ownership gates;
their literal APIs remain TDD implementation work.

### 7. Final source-cut tuple

D-01B is accepted only when one committed `CUT_SHA` supplies:

- zero conditional paths;
- mutually exclusive zw3rk, Bitgongjakso, Kalxas, shared-generated, replaced-root, and excluded sets;
- exact manifest, resolved-set, root-template, contract-catalog, supported-API, and artifact hashes;
- deterministic history-filter inputs and old-to-new commit/tag maps; and
- green standalone builds, launch smokes, policy checks, secrets scans, and the three-repository
  compatibility matrix.

Kalxas is materialized first, Bitgongjakso second, and zw3rk moved-source removal last. No path is
removed from zw3rk until both downstream local repositories reproduce cleanly from the accepted
tuple.

## Consequences

- The local split has enough decisions to proceed without inventing a remote or publishing
  `node-app`.
- At the decision base, 1,975 conditionals and 1,189 remediation rows remained implementation
  work; this ADR did not relabel them as complete. Current counts live in the
  [full local split handoff](../handoff/2026-07-26-three-owner-full-local-split.md).
- Local repositories can be source-authoritative and independently buildable against the immutable
  local artifact repository, but production ownership transfer still requires durable publication,
  remotes, protected checks, duty rosters, and separately authorized deployments.
- The optional from-genesis composition is retired; Bean Index backfill and live follow remain.

## Verification

The split coordinator must record the literal final commands, hashes, repository commits, artifact
coordinates, and scan results in the full local split ledger. Any source fallback, `node-app`
publication, mutable coordinate, unresolved conditional, wrong-owner source, or failed independent
build stops the cut.
