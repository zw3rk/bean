---
type: Report
title: "CUT-04 — provisional local zw3rk artifact production"
date: 2026-07-26
status: provisional
---

# CUT-04 — provisional local zw3rk artifact production

> Successor: the final table/status and static publication contract are recorded in
> [ARTIFACT-BOM-V0 accepted family readiness](2026-07-27-artifact-bom-v0-readiness.md). This report
> remains the historical provisional producer/consumer evidence.

## Outcome

CUT-04 now has a fail-closed, local-only production path for one aligned zw3rk artifact family. It
does not publish to a durable repository and grants no source-cut, release, deployment, or supported
API authority.

This report covers only the Maven library family and BOM. The separately verified executable
boundary is the [pinned local node distribution](2026-07-26-cut04-node-distribution.md);
`node-app` remains forbidden from Maven publication.

`LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08`

The implementation branch started from
`653f6d4bde1aedcbdb6bade506510061fdaa7e69`. Its verified pre-evidence consumer implementation tip
is `b5adfaad89476c1b94edd6cc3e57fe30648182c0` on
`split/cut04-publication-653f6d4bd`; it is neither merged nor pushed by this package.

The complete package was then rebased onto local `master`
`7a97ec64156b6e474d41ea2e9f0ffbd076541fb6`, which already contains R5 and CUT-06. At the rebased
pre-evidence implementation tip `cf19270930233a8c6fc10295e60b9a2353d6c5d5`, the generated
inventory is 32 projects, 88 production edges, 17 test/integration edges, two live exceptions, 11
applications, and 20 unconditional libraries.

## Checked provisional family

`config/architecture/zw3rk-artifact-family.tsv` is the single checked inventory. Every row is
`provisional` and names the structural work that invalidates it.

| Kind | Coordinates |
|---|---|
| platform | `com.zw3rk.bean:bean-platform` |
| libraries | `cbor`, `consensus`, `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `network-mux`, `network-protocols`, `node-diffusion`, `plutus-uplc`, `storage` |

The version is `0.1.0-cut.<first-12-hex-of-exact-source-SHA>`. The build rejects a non-40-hex
source SHA and a supplied SHA that differs from checked-out `HEAD`.

`node-app`, `testkit`, `ledger-api`, `benchmark`, every downstream application, and all
Bitgongjakso/Kalxas modules are forbidden. The initial family is the current provisional core plus
the native Plutus closure; this is not a final supported-surface decision.

## Publication boundary

`cardano-bean.local-publication` is applied explicitly, one-for-one, only to rows in the checked
family. It creates:

- one Maven publication per library with main, sources, and Javadoc archives;
- one Java platform whose constraints are derived from the checked table using immutable
  coordinates rather than project edges;
- POM and Gradle module metadata with Apache-2.0 and source provenance; and
- exactly one repository target: `build/cut04/maven-staging`.

All archive tasks disable timestamp preservation and use reproducible file ordering. The policy
checker rejects unlisted publications, forbidden projects, dynamic/range/`SNAPSHOT` versions,
`mavenLocal`, `includeBuild`, dependency substitution, and any second/direct repository target.

## Atomic staging and evidence

`scripts/stage-local-artifact-repository.sh` accepts an exact source commit and a new directory
outside the source tree. It requires a clean checkout at that commit, publishes into the fixed
build-local staging root, removes Maven's mutable metadata and all companion checksums, copies into
a sibling temporary directory, generates and verifies evidence, then installs the verified tree
with one rename. It refuses an existing output and never writes the requested output incrementally.

Each disposable repository contains deterministic `.bean-evidence/` files:

- `module-inventory.tsv` — exact copy of the checked family;
- `dependency-ledger.tsv` — sorted POM dependency coordinates and scopes;
- `provenance.properties` — exact source SHA/version, family hash, module count, reproducible-archive
  marker, local-only authority marker, and the explicitly open platform matrix;
- `sbom.cdx.json` — deterministic CycloneDX 1.5 family and transitive dependency components; and
- `sha256sums.tsv` — path-sorted hashes for every artifact/metadata file and every non-self
  evidence file.

The verifier requires exactly 13 coordinates and the required archive/metadata shape, rejects extra
coordinates and mutable Maven residue, verifies every checksum and regenerates the semantic evidence,
and requires each POM dependency to appear with the same exact version in Gradle module metadata.

Two clean-tree wrapper runs at `9ce5324cd` produced byte-identical path/hash inventories after a
negative test exposed and fixed Gradle's initially retained `maven-metadata.xml.*` checksum files.
Both outputs were disposable temporary directories and were removed. No final repository or durable
artifact was created.

## Standalone owner consumers

Two repository-local but root-build-independent fixtures close the mandatory consumer proof:

- `architecture-tests/external-consumer-kalxas`
- `architecture-tests/external-consumer-bitgongjakso`

Each fixture owns its settings, build, Gradle properties, strict dependency-verification metadata,
application, unit test, and native smoke. Neither fixture is included by the root settings or reads
root `buildSrc`. The settings require an absolute existing repository, the exact immutable cut
version, and the exact SHA-256 of the producer ledger. zw3rk coordinates resolve only through
`exclusiveContent`; Maven Central explicitly excludes the zw3rk group. Dynamic/changing versions,
`SNAPSHOT`, `mavenLocal`, composite builds, flat directories, file/project dependencies, source
control, and dependency substitution are forbidden.

The checked verification metadata contains the reviewed Maven Central closure. Before each run,
`scripts/materialize-external-consumer-verification.sh` verifies the staged producer repository and
mechanically adds the exact zw3rk `.jar`, `.pom`, and `.module` checksums from its producer
`sha256sums.tsv`. This materialization must be repeated after every rebase or final cut; checked
third-party metadata must not be regenerated silently.

At `b5adfaad89476c1b94edd6cc3e57fe30648182c0`, each owner runner copied its fixture into a fresh
directory, atomically staged a fresh external repository, and used a new empty
`GRADLE_USER_HOME` with `--refresh-dependencies` and strict verification. Missing/wrong
repository, version, and ledger properties; artifact checksum tampering; missing producer
checksums; and fallback mechanisms all failed closed. Both positive paths then passed
`clean compileJava test installDist`, deterministic application launch, and deterministic native
libsodium smoke using the explicit Nix-provided library path. The verified version was
`0.1.0-cut.b5adfaad8947`, with ledger SHA-256
`51fca2ac17e68bbcaa81e02a2bb05c63481ef59ea52d665a0edf26bd55819b02`.

## Javadoc boundary cleanup

Publishing Javadoc archives exposed stale links that normal compilation had never evaluated.
Twenty-six Java files received comment-only edits; no declaration or executable source line changed.

| Module | Files | Reason |
|---|---:|---|
| `consensus` | 3 | qualify a real ledger link; replace one `node-app` link and one nonexistent method link |
| `ledger-conway` | 6 | replace upward `node-app`/`consensus` links and stale local method names |
| `ledger-dijkstra` | 1 | replace a link to a test-only drift class |
| `network-mux` | 1 | replace links to the retired `egressLock` with the current scheduler terminology |
| `network-protocols` | 4 | correct a method signature and remove links into `node-app`, `consensus`, and native crypto not on its API classpath |
| `node-diffusion` | 8 | remove links into excluded `node-app`, relay runtime/app, and tests; qualify one actual protocol dependency |
| `plutus-uplc` | 1 | replace a nonexistent closure type and qualify the nested variable type |
| `storage` | 2 | correct renamed lookup types and remove nonexistent next-header method links |

Each touched Java file was formatted individually through the pinned Nix development shell. A staged
zero-context diff check rejected any non-comment Java line before the cleanup commit.

## Verification

- `bash scripts/test/local-artifact-publication-test.sh` — PASS, including forbidden modules,
  missing closure, malformed/duplicate/unsorted inventory, publication mismatch, mutable versions,
  fallback mechanisms, and direct repository negatives.
- `bash scripts/test/local-artifact-staging-test.sh` — PASS, including tamper, missing archive,
  extra coordinate, Maven metadata and companion residue, mutable path, wrong provenance, stale
  SBOM, overwrite, and source-tree output negatives.
- focused ShellCheck for all six publication/staging scripts — PASS.
- `gradle cleanCut04LocalArtifactStaging cut04PublishLocalArtifacts` in Nix, one worker — PASS for
  all 13 coordinates.
- real repository evidence generation and semantic verification — PASS.
- two clean-tree atomic staging runs followed by an all-file SHA-256 comparison — PASS,
  byte-identical.
- standalone Kalxas consumer with a fresh stage/cache, strict verification, negative corpus,
  compile/test/installDist, deterministic application, and deterministic native smoke — PASS.
- standalone Bitgongjakso consumer with the same independent boundary — PASS.
- standalone fixture structural/policy suite, including forbidden fallback injection — PASS.
- `:bean-platform:check`, `:consensus:check`, `:ledger-conway:check`,
  `:ledger-dijkstra:check`, `:network-mux:check`, `:network-protocols:check`,
  `:node-diffusion:check`, `:plutus-uplc:check`, and `:storage:check` in one one-worker run — PASS.
- dependency direction, project inventory, ownership classification/resolution, extraction
  manifests, and their applicable fixture suites — PASS.
- documentation links/anchors, ADR numbering, OKF conformance, and generated indices — PASS.
- repository-wide ShellCheck plus license, commit-trailer, Helidon-confinement, relay-proxy, and
  NUL-byte gates — PASS.

The R5 supported-API fixture and live checker pass without changing the R5 table: 1,559 types, 143
bytecode API types, 161 bytecode edges, and 952 remediation rows. Its drift policy enumerates only
CUT-04's standalone fixtures, publication-only build wiring, zw3rk manifest/layer additions, and the
proved comment-only Java paths; unrelated drift remains rejected. CUT-04 neither regenerates R5 nor
accepts D-02B. The aggregate `verify-rules` gate remains expected to stop at the unrelated due
repository-wide tech-debt sweep. Exact details and the clean-tip reproducibility result belong in
the [handoff](../handoff/2026-07-26-cut04-local-artifact-production.md).

## Open gates and refresh obligations

- **LEAN-05:** re-evaluate the table after executable/tool/operator separation, especially
  `consensus`, `node-diffusion`, and `storage`; regenerate the platform from the revised table.
- **R5 coexistence:** the accepted proposal-only R5 census is unchanged and green with exact CUT-04
  exceptions. Any future source/build/manifest change outside that list must fail closed and trigger
  a new authorized census review. This package does not mint or claim D-02B.
- **R6:** regenerate the final structural/API/artifact closure and hashes after downstream
  conversions and source removal; repeat clean consumers and provenance from the final cut SHA.
- **D-08:** macOS/aarch64, Linux/x86_64, and Linux/aarch64 resolution/runtime cells remain open.
- **D-06:** no durable endpoint, signing owner, credentials, retention, non-overwrite proof, or
  clean remote retrieval exists. PKG-16B remains blocked.

Do not use these provisional artifacts as release inputs or mark CUT-04 complete in the
cross-repository ledger until the applicable structural refresh and consumer/platform gates are
green.
