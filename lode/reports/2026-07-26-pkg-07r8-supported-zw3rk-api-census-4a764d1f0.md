---
type: Report
title: "PKG-07R8 proposed zw3rk API census at 4a764d1f0"
date: 2026-07-26
---

# PKG-07R8 proposed zw3rk API census at `4a764d1f0`

## Result and authority

R8 refreshes the proposal-only supported-API census after the combined N2C staking-query and
PKG-08B pending-DEX structural work. The immutable source base is
`4a764d1f08d696e45c2b5d5a0fc63c17cfd8b396`.

This is D-02A evidence only. It does not accept D-02B, authorize a source cut, name a final
repository, or grant remote, publication, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,710 data rows have SHA-256
`7f07418c1d45f91edffb1cb6aa3b0b11fb951a82ff3c212ba051059049e4b37c`.
The production observation stream contains 2,499 data rows and has SHA-256
`fc4bb9fd151921f135b6c2842819904e56b5a3c5cca882a58a69f92f3e9203b1`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each pinned
to the exact committed R8 structural base and starting from its committed R7 table, produced
byte-identical tables and observation streams. Each invocation also performs two observation
extractions and requires byte identity before generating the proposal.

## Exact census

| Measure | R7 | R8 |
|---|---:|---:|
| All data rows | 1,693 | 1,710 |
| Production type rows | 1,563 | 1,576 |
| Proposed-supported type rows | 710 | 713 |
| Adapter-needed type rows | 786 | 799 |
| Prohibited type rows | 67 | 64 |
| Kalxas type rows | 1,092 | 1,101 |
| Bitgongjakso type rows | 471 | 475 |
| Distinct provider-project/symbol pairs | 440 | 439 |
| Proposed provider-project/symbol pairs | 139 | 141 |
| All `PROPOSED` rows | 746 | 749 |
| All non-`PROPOSED` rows | 947 | 961 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 15 removed, 28 added, and 1,548 retained keys. Their sorted streams hash
to `4360276bd1b13cc276b1f5245345de4d45413a417a15282f470e3b777b5519ba`,
`4ce15448b6629d56e0c468be2dd0198d8198abc20062a0edaa7a2ba07c9eb886`, and
`78d1cc58b96cedf7e782b147eb8185ea2224eebe18fce2ff37555bae9c9ced05`,
respectively.

R8 contains 12 artifact rows, 80 named-configuration rows, 35 API/Gradle closure rows, three native
rows, one exact service row, two distribution rows, and one meta row. Statuses are exactly 749
`PROPOSED`, 864 `REMEDIATION-REQUIRED`, 83 `OVERAPPROXIMATION`, and 14 `BLOCKED-D06`.

## Boundary effects

The N2C package removes three prohibited `node-app` provider keys. The capture application now
uses the retained `network-protocols` session facade plus the narrowly approved
`StakingLsqQueries` and `StakingLsqQueries.Credential` seam. The latter two are classified
`proposed-supported` with purpose `n2c-staking-query-seam`; no broad `n2c` package rule was added.
The owner consumer pins this exact seam and its golden query bytes.

PKG-08B moves the pending-order domain from `bean-index` to the new Kalxas-owned `dex-pending`
library, expands protocol coverage, and makes `sentry-ingest` consume the owner domain directly.
The old exact provider-symbol policies carry where unambiguous; new or unmapped ledger/CBOR seams
remain `adapter-needed` under PKG-07B. The Kalxas standalone consumer compiles exact
`dex-pending/src/main/java` owner source, exercises the `Dex` domain type, and rejects
`dex-pending` as an zw3rk publication coordinate.

The committed graph is 36 projects, 96 direct production edges, and 17 declared test/integration
edges, with zero live exceptions and 12 application distributions. The correct edge arithmetic is
the 93-edge predecessor plus `dex-pending -> cbor`, `dex-pending -> ledger-conway`, and
`bean-index -> dex-pending`; replacing `sentry-ingest -> bean-index` with
`sentry-ingest -> dex-pending` is net zero. The unresolved owner frontier remains exactly 23 paths.

## Verification

The accepted local evidence is:

    nix develop -c gradle classes --max-workers=1 --console=plain
    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base 4a764d1f08d696e45c2b5d5a0fc63c17cfd8b396 \
      --output /tmp/r8-1.tsv --observations /tmp/r8-observations-1.tsv
    # repeat independently as r8-2; cmp both table and observation outputs
    nix develop -c bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh

The default checker permits the exact recorded remediation domain. The stricter
`--require-remediated` mode remains intentionally red with 961 remediation, blocked, or
overapproximation rows and therefore cannot be used to claim D-02B or a completed repository cut.
