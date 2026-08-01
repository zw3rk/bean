---
type: Report
title: "PKG-07R12 proposed zw3rk API census at c7a7927b1"
date: 2026-07-27
---

# PKG-07R12 proposed zw3rk API census at `c7a7927b1`

## Current terminal-cut refresh (2026-08-01)

The machine table linked below was refreshed after source closure at exact committed base
`83e692612edfbea9a1afeedbf28b951c651959a5`. Two complete production refreshes used separate fresh
Gradle caches; each refresh also performed its own two-extraction byte-identity check. The two
published candidates are byte-identical:

- table: 1,473 data rows, SHA-256
  `27c20a461ee521d8aae12ecf9a331ab8457e882a5d7e2d1b32ad084377751b6d`;
- observation stream: 1,804 data rows, SHA-256
  `c168614d9d84926d901ae9fa3e6f799c49b930f17a1a8328a48c95587fd4a3c9`;
- production types: 1,243, all `proposed-supported` / `PROPOSED` (410 Bitgongjakso and 833
  Kalxas); and
- non-type rows: 12 artifacts, 123 closures, 88 configurations, two distributions, three native
  requirements, one service, and one proposal-only meta row.

The remaining 91 `OVERAPPROXIMATION` and 15 `BLOCKED-D06` statuses are artifact/deployment proof
states, not cross-owner source remediation. This refresh grants no publication, deployment, remote,
or live authority. The original R12 structural checkpoint and its then-current remediation analysis
are retained below as historical evidence; their counts and hashes do not describe the current
machine table.

## Result and authority

R12 refreshes the proposal-only supported-API census after the final mechanical node-operations
extraction, immutable-header and neutral relay/network seams, final node-diagnostics facades,
zero-conditional split contracts, graph-derived test-family evidence, and exact iterative table-base
retention. The immutable structural source base is
`c7a7927b164d0a528a9dfe259f0b00406b9d8329`.

That structural source base is deliberately distinct from the later evidence commit that adds this
table and report. This is D-02A evidence only. It does not accept D-02B, authorize a source cut,
name a final repository, or grant remote, publication, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,665 data rows have SHA-256
`3184e426efa4a6a6a237973c8f97ce52e4d1455a468998e80fd004e6dad45043`.
The production observation stream contains 2,406 data rows and has SHA-256
`f566fcac96b4fb16e57524f4e001cf3690e6c787007a08c08fd6a610e90489b3`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each pinned
to the exact committed R12 structural base and using its committed R10 table as the fixed previous
table, produced byte-identical tables and observation streams. Each invocation also performs two
observation extractions and requires byte identity before publishing its paired outputs.

## Exact census

| Measure | R10 | R12 |
|---|---:|---:|
| All data rows | 1,713 | 1,665 |
| Production type rows | 1,576 | 1,520 |
| Proposed-supported type rows | 736 | 758 |
| Adapter-needed type rows | 812 | 743 |
| Prohibited type rows | 28 | 19 |
| Kalxas type rows | 1,101 | 1,097 |
| Bitgongjakso type rows | 475 | 423 |
| Distinct provider-project/symbol pairs | 445 | 433 |
| Proposed provider-project/symbol pairs | 159 | 186 |
| All `PROPOSED` rows | 774 | 805 |
| All non-`PROPOSED` rows | 939 | 860 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 187 removed, 131 added, and 1,389 retained keys. Their sorted streams hash
to `4b5a472e4a7b4a5440740f92fc4c3ae85d42b94f69edd1222eb08f56c5713495`,
`5ac6031d02b642c22ec8ac30956bef4763c99699a895b923f117fb84dc8b4799`, and
`fa1b2a60adcca373ee25bb616f72a629642897164c2db656c3aebc9bb7a8b2cf`,
respectively. None of the 1,389 retained keys changes classification.

R12 contains 12 artifact rows, 80 named-configuration rows, 46 API/Gradle closure rows, three native
rows, one exact service row, two distribution rows, and one meta row. Classifications across the
whole table are exactly 800 `proposed-supported`, 747 `adapter-needed`, 19 `prohibited`, 12
`current-closure`, 83 `overapproximation`, three `required`, and one `proposal-only`. Statuses are
exactly 805 `PROPOSED`, 762 `REMEDIATION-REQUIRED`, 83 `OVERAPPROXIMATION`, and 15 `BLOCKED-D06`.

The observation stream is exactly 1,520 `jdeps-bytecode`, 860 `explicit-import`, 14
`fully-qualified`, and 12 `same-package-lexical` rows.

## Owner census

The production type domain is exact:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 383 | 39 | 1 | 423 |
| Kalxas | 375 | 704 | 18 | 1,097 |
| Total | 758 | 743 | 19 | 1,520 |

Compared with R10, Bitgongjakso removes 180 exact production keys and adds 128; Kalxas removes seven
and adds three. The removed-key classifications are 75 adapter-needed, nine prohibited, and 103
proposed-supported; the added-key classifications are six adapter-needed and 125
proposed-supported. These are source-path and seam changes, not silent reclassification of retained
keys.

## Graph-derived configuration evidence

R12 derives all test-family evidence from the exact dependency checker output at the structural
base. `tx-fuzzer` has no declared cross-owner test edge. Its committed `distributionTest` consumes
an externally verified node distribution, so `CONFIG-TX.FUZZER-TEST-FAMILY` records exactly:

    external-verified-node-distribution:distributionTest;no-declared-cross-owner-test-edge

Its remediation is exactly `PKG-16D`, not the retired `PKG-07C2`. The global closure records
`PKG-16C,PKG-16D`. The R12 checker independently reconstructs those values from the committed graph
and build script. R10 rows remain immutable historical evidence and are checked separately against
their recorded values.

## Exact iterative evidence root

The production refresh derives the previous-table base only from the exact committed table at the
requested base. It requires one full SHA across all rows, resolves it in the trusted local caller,
requires it to be an ancestor of the refresh base, and admits only the sorted unique commit set
`{R12 base, R10 base, recorded previous-table base}` to the private evidence repository. This
supports the next R12 refresh after this evidence is committed without opening access to a caller
path, remote, or full history.

The full fixture exercises the post-evidence lifecycle and rejects a missing, mixed, or unrelated
recorded table base. It also retains the detached checkout, strict object-set/fsck, private-root,
no-drift, paired-publication, and no-caller-`--previous` invariants.

## Boundary effects

The final node-operations extraction removes the `node-app` artifact candidate and leaves
`node-app` prohibited as a downstream provider. The retained zw3rk publication proposal therefore
contains 12 candidate artifacts; the eight supported candidates and four adapter-needed candidates
remain blocked by D-06.

The supported node-diagnostics surface is observed through 40 production type rows. The proposal
continues to restrict that family to the mechanically derived facade closure rather than granting
support to the entire implementation project. The remaining 743 adapter-needed and 19 prohibited
type rows are not accepted APIs.

The separate repository-boundary catalog retains exactly three source blockers:
`API-JAVA-BITGONG-V0`, `API-JAVA-KALXAS-V0`, and `ARTIFACT-BOM-V0`. R12 does not retire or relabel
them.

## Reproducibility and verification

The two exact production commands were:

    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --epoch R12 \
      --base c7a7927b164d0a528a9dfe259f0b00406b9d8329 \
      --observations /tmp/bean-r12-c7a7927b1.AdFFoG/observations-1.tsv \
      --output /tmp/bean-r12-c7a7927b1.AdFFoG/table-1.tsv
    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --epoch R12 \
      --base c7a7927b164d0a528a9dfe259f0b00406b9d8329 \
      --observations /tmp/bean-r12-c7a7927b1.AdFFoG/observations-2.tsv \
      --output /tmp/bean-r12-c7a7927b1.AdFFoG/table-2.tsv
    cmp /tmp/bean-r12-c7a7927b1.AdFFoG/table-1.tsv \
      /tmp/bean-r12-c7a7927b1.AdFFoG/table-2.tsv
    cmp /tmp/bean-r12-c7a7927b1.AdFFoG/observations-1.tsv \
      /tmp/bean-r12-c7a7927b1.AdFFoG/observations-2.tsv

The accepted package gates additionally run:

    nix develop -c bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh --epoch R12
    nix develop -c bash scripts/check-bean-supported-api.sh \
      --epoch R12 --require-remediated

The default checker permits only the exact recorded proposal and remediation domain. The stricter
mode remains intentionally red with exactly 860 remediation, blocked, or overapproximation rows and
therefore cannot be used to claim D-02B, source readiness, publication readiness, or a completed
repository cut.
