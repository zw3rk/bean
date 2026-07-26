---
type: Report
title: "CUT-04 — provisional local zw3rk artifact production"
date: 2026-07-26
status: provisional
---

# CUT-04 — provisional local zw3rk artifact production

## Outcome

CUT-04 now has a fail-closed, local-only production path for one aligned zw3rk artifact family. It
does not publish to a durable repository and grants no source-cut, release, deployment, or supported
API authority.

`LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08`

The implementation branch started from
`653f6d4bde1aedcbdb6bade506510061fdaa7e69`. Its verified pre-report implementation tip is
`9ce5324cd` on `split/cut04-publication-653f6d4bd`; it is neither merged nor pushed by this package.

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
- `:bean-platform:check`, `:consensus:check`, `:ledger-conway:check`,
  `:ledger-dijkstra:check`, `:network-mux:check`, `:network-protocols:check`,
  `:node-diffusion:check`, `:plutus-uplc:check`, and `:storage:check` in one one-worker run — PASS.
- dependency direction, project inventory, ownership classification/resolution, extraction
  manifests, and their applicable fixture suites — PASS.
- documentation links/anchors, ADR numbering, OKF conformance, and generated indices — PASS.
- repository-wide ShellCheck plus license, commit-trailer, Helidon-confinement, relay-proxy, and
  NUL-byte gates — PASS.

The pinned supported-API checker intentionally fails closed on this branch's post-R4 platform and
main-source drift. CUT-04 has no authority to regenerate R5 or accept D-02B. The aggregate
`verify-rules` gate additionally remains blocked by two repository-level obligations unchanged by
CUT-04: a due tech-debt sweep and the existing `relay-app`/`relay-runtime` native-access allow-list
mismatch. Exact details and the clean-tip reproducibility result belong in the
[handoff](../handoff/2026-07-26-cut04-local-artifact-production.md).

## Open gates and refresh obligations

- **LEAN-05:** re-evaluate the table after executable/tool/operator separation, especially
  `consensus`, `node-diffusion`, and `storage`; regenerate the platform from the revised table.
- **R5:** regenerate the supported API census and publication family after accepted package/type
  remediation; compare POM, Gradle metadata, dependency ledger, SBOM, and public surface again.
  This package does not mint or claim D-02B.
- **R6:** regenerate the final structural/API/artifact closure and hashes after downstream
  conversions and source removal; repeat clean consumers and provenance from the final cut SHA.
- **D-08:** macOS/aarch64, Linux/x86_64, and Linux/aarch64 resolution/runtime cells remain open.
- **D-06:** no durable endpoint, signing owner, credentials, retention, non-overwrite proof, or
  clean remote retrieval exists. PKG-16B remains blocked.
- **Standalone consumers:** CUT-04's local production primitive is ready, but the independently
  owned downstream clean-cache consumer packages remain separate work.

Do not use these provisional artifacts as release inputs or mark CUT-04 complete in the
cross-repository ledger until the applicable structural refresh and consumer/platform gates are
green.
