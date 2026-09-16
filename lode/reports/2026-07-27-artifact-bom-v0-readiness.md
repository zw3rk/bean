---
type: Report
title: "ARTIFACT-BOM-V0 accepted family readiness"
date: 2026-07-27
status: accepted
---

# ARTIFACT-BOM-V0 accepted family readiness

## Outcome

The local zw3rk Maven family and `bean-platform` definition are now an accepted, immutable
configuration rather than a provisional refresh list. The checked family contains one platform and
14 libraries under `com.zw3rk.bean`, with version
`0.1.0-cut.<first-12-hex-of-exact-source-SHA>`.

This accepts the family inventory and its fail-closed publication configuration. It does not claim
that a repository was staged, that a runtime artifact tuple exists, that this branch is the final
`CUT_SHA`, or that D-06/D-08 producer and cold-consumer proofs have run. Accordingly,
`ARTIFACT-BOM-V0` remains `SOURCE-BLOCKED`; this package does not change
`config/architecture/repository-boundary-contracts.tsv`.

## Status semantics

The exact machine vocabulary for the final table is one value:

- `accepted` means the project and coordinate are accepted members of the immutable local-test
  family at the checked source revision.

`accepted` does not mean durably published, remotely retrievable, signed, cross-platform verified,
or source-ready. Those are separate runtime and boundary-contract states.

The checker rejects `provisional`, a mixed accepted/provisional table, and every unknown status.
The former `refresh_after` column is now `acceptance_basis`. Its only accepted values are
`ADR-0041+R12` and `ADR-0041+LEAN05+R12`; they record the structural decision/census basis and do
not pretend to be an artifact digest.

> **Note added 2026-09-16.** Of those three tokens only `R12`
> (`config/architecture/bean-provider-api.tsv`) and `LEAN05`
> (`2026-07-23-lean-05-executable-root-inventory-f03933026.md`, this directory) resolve inside this
> repository; ADR-0041 is not retained here.
> [ADR-0042](../decisions/0042-artifact-family-acceptance-basis.md) restates its §2 acceptance
> rationale inline, records the exact history coordinate, and explains why the citation cannot be
> repaired in the table itself (the checker pins the header and both literal basis strings). The
> values above are unchanged and must stay unchanged.

## Accepted family

| Kind | Projects |
|---|---|
| platform | `bean-platform` |
| libraries | `cbor`, `consensus`, `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `network-mux`, `network-protocols`, `node-diagnostics`, `node-diffusion`, `node-observability-api`, `plutus-uplc`, `storage` |

The checker pins this exact 15-coordinate family. Every row must be zw3rk-owned, every artifact id
must equal its project id, `bean-platform` must be the only platform, and the publication plugin
must be applied one-for-one to the table. `node-app`, test support, applications, and
Bitgongjakso/Kalxas-owned projects remain forbidden.

## Fail-closed configuration

The static publication gate now also requires:

- the exact group `com.zw3rk.bean`;
- the source-SHA-derived `0.1.0-cut.<sha12>` version formula;
- `maven-publish` and table-derived artifact ids;
- the `java-platform` plugin and a table-derived immutable constraint for every library;
- the single fixed build-local staging repository; and
- no Maven Local, composite/included build, dependency substitution, flat-directory, source-control,
  local-file, sibling-repository, project-platform, snapshot, range, latest, or dynamic-version
  fallback.

The Gradle convention and platform independently reject non-`accepted` table rows. Deterministic
evidence now records `artifact_family_status=accepted`, and repository verification requires that
marker before accepting the copied table or checksums.

## TDD and verification

Red commit `8040bbc30` changed the positive fixtures to the accepted schema and added negatives for
provisional, mixed, unknown, group/version drift, missing publication/platform plugins, missing
platform constraints, sibling/project/file fallbacks, and missing/provisional evidence status.
Both suites failed against the provisional implementation.

The green working tree passed:

- `bash scripts/check-local-artifact-publication.sh`;
- `bash scripts/test/local-artifact-publication-test.sh`;
- `bash scripts/test/local-artifact-staging-test.sh`;
- Bash syntax checks for every changed shell script; and
- `git diff --check`.

No Nix, Gradle, Java, formatter, real artifact publication, staging wrapper positive path,
materialization, remote, or deployment action ran.

## Remaining runtime proof

Before the coordinator may relabel `ARTIFACT-BOM-V0` as `SOURCE-READY`, a clean final combined tip
must still:

1. publish the accepted 15-coordinate family into a new disposable repository;
2. generate and verify the exact producer ledger, POM/Gradle metadata parity, SBOM, provenance, and
   repeat-run byte reproducibility;
3. run both standalone owner consumers from cold caches using the exact repository/version/ledger
   tuple, including required native/runtime smokes;
4. record the actual source SHA, immutable version, ledger digest, and platform results externally;
   and
5. rerun the repository-boundary checker before the separate reviewed status transition.

See the [handoff](../handoff/2026-07-27-artifact-bom-v0-readiness.md) for the pickup point.
