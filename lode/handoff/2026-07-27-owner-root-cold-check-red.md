---
type: Report
title: "Owner-root cold check — coordinate-conversion RED handoff"
date: 2026-07-27
status: blocked
---

# Owner-root cold check — coordinate-conversion RED handoff

## Landing state

- Base: KVM integration tip `de7386a0b12fd8c566240477e267bde213581ce5`.
- Branch/worktree:
  `split/owner-root-cold-check-de7386a0b` /
  `/Users/angerman/Projects/iohk/cardano-bean-owner-root-cold-check`.
- RED commit: `3612bfc10` (`test(split): pin cold-root coordinate conversions`).
- Merge, rebase, materialization, publication, cold build, push, and deployment: not performed.
- Authority remains `NOT_D01B_NOT_CUT_AUTHORITY`.

## Read first

- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Full local split handoff](2026-07-26-three-owner-full-local-split.md)
- [CUT-04 local artifact production](2026-07-26-cut04-local-artifact-production.md)
- [Owner root overlays](../reports/2026-07-27-cut05b-owner-root-overlays.md)
- [Transactional runner handoff](2026-07-27-transactional-local-split-runner.md)
- `config/architecture/owner-root-coordinate-conversion.tsv`
- `scripts/test/owner-root-templates-test.sh`

## Accepted state

The exact KVM-tip owner frontier contains 51 source-project dependencies that prevent the
materialized downstream repositories from configuring as owner-only Gradle builds:

| Owner | Edges | Module build files |
|---|---:|---:|
| Bitgongjakso | 30 | 7 |
| Kalxas | 21 | 8 |
| Total | 51 | 15 |

The checked conversion table records owner, source project, build path, main/test edge kind,
configuration, zw3rk target, and required
`com.zw3rk.bean:<artifact>:${ZW3RK_ARTIFACT_VERSION}` notation for every edge. Its row set is
derived independently from `scripts/check-dependency-direction.sh`; a missing, stale, or extra edge
fails the fixture.

All 51 edges target these 12 artifact IDs:

`cbor`, `consensus`, `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`,
`network-protocols`, `node-diagnostics`, `node-diffusion`, `node-observability-api`,
`plutus-uplc`, and `storage`.

All 12 IDs exist in the provisional CUT-04 artifact family at this base. There is no missing
artifact ID in the current edge set. The Kalxas KVM boundary is represented exactly:
`kalxas-chain-model` is an owner-local dependency-free leaf, and
`kalxas-chain-adapter` has one owner-local model edge plus the recorded
`ledger-conway` artifact conversion.

## Blockers and pickup points

The existing root templates cannot honestly implement the runner's `cut-cold-check` yet:

- downstream build files still call `project(":<zw3rk-project>")`; because those projects are absent
  from owner-only settings, Gradle fails during configuration before repository resolution;
- dummy projects, `dependencySubstitution`, composite builds, init-script interception, and
  generated or uncommitted rewrites are forbidden and do not count as a cold owner proof;
- the root settings files do not consume `ZW3RK_ARTIFACT_REPOSITORY_URI` or
  `ZW3RK_ARTIFACT_VERSION`, and the Makefiles have no `cut-cold-check` target;
- the roots carry no committed strict dependency-verification metadata. CUT-04's external-consumer
  fixtures materialize zw3rk checksums from the producer ledger, but the transactional runner gives
  owner roots only the already-verified repository URI and exact version. The follow-on design must
  settle how exact committed owner trees receive checked zw3rk and third-party verification
  metadata without becoming dirty; and
- no real final-cut artifact repository exists for a cold proof. CUT-04 coordinates remain
  provisional until they are refreshed and produced from the eventual exact cut.

Do not promote `STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED` or
`BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK`, and do not add a nominal `cut-cold-check`, until
the 15 exact module build files are converted in a separately reviewed owner-build package.

The conversion package must edit the committed build truth used by the materialized owner tree. It
must not mutate production Java source or make the monorepo silently fall back to sibling zw3rk
projects. After that package lands, update the three settings/build/Makefiles and their policy
hashes, add strict verification inputs, clear the 51 RED rows, and run the real scheduled cold
proofs.

## Verification already run

- `bash scripts/check-dependency-direction.sh` — PASS; `40` projects, `118` direct main edges,
  `18` declared test/integration edges, and zero live exceptions.
- static conversion-table reconciliation inside
  `bash scripts/test/owner-root-templates-test.sh` — PASS through all 51 rows, then expected RED:
  `unconverted bitgongjakso edge: bean-wallet/build.gradle.kts implementation project(:cbor)`.
- `bash scripts/check-shared-path-placement.sh` — PASS in non-cut-ready mode; the new conversion
  table is an explicit blocked coordinator-only row.
- `bash scripts/check-three-owner-extraction-manifests.sh --require-final` — PASS with zero
  conditionals.
- `bash -n scripts/test/owner-root-templates-test.sh` — PASS.
- `git diff --check` — PASS.

No Nix, Gradle, Java, formatter, external publication, materialization, or cold build was run.

## Next safe move

Create separate Kalxas and Bitgongjakso coordinate-conversion work packages from the integration
tip that will actually be used for the cut. Convert the 15 named module build files against the
exact checked table, preserve owner-local project dependencies, reject every source fallback, and
then implement root repository and `cut-cold-check` wiring. Only a subsequent real empty-cache
Gradle check against an immutable repository produced from the same cut SHA may turn the RED
contract green.
