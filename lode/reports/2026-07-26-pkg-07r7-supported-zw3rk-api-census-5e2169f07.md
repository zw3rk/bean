---
type: Report
title: "PKG-07R7 proposed zw3rk API census at 5e2169f07"
date: 2026-07-26
---

# PKG-07R7 proposed zw3rk API census at `5e2169f07`

## Result and authority

R7 refreshes the proposal-only supported-API census after the audited LEAN-07/FORK-COMMONS
structural cut. The immutable source base is
`5e2169f07e4e205d4d1c22e17b4725a725c8e32f`.

This is D-02A evidence only. It does not accept D-02B, authorize a source cut, name a final
repository, or grant remote, publication, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,693 data rows have SHA-256
`82fba148fff92865ea8bb2bdf141046cd952e14e4d468fab5715435f6a00ab1e`.
The production observation stream contains 2,477 data rows and has SHA-256
`eddb9c2df717810a76fb2cb4e60e476f99a85346dbd2473541694fc1cbf28794`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each pinned
to the exact committed R7 structural base and starting from its committed R6 table, produced
byte-identical tables and observation streams. Each invocation also performs two observation
extractions and requires byte identity before generating the proposal.

## Exact census

| Measure | R6 | R7 |
|---|---:|---:|
| All data rows | 1,693 | 1,693 |
| Production type rows | 1,563 | 1,563 |
| Proposed-supported type rows | 710 | 710 |
| Adapter-needed type rows | 786 | 786 |
| Prohibited type rows | 67 | 67 |
| Kalxas type rows | 1,092 | 1,092 |
| Bitgongjakso type rows | 471 | 471 |
| Distinct provider-project/symbol pairs | 440 | 440 |
| Proposed provider-project/symbol pairs | 139 | 139 |
| All `PROPOSED` rows | 746 | 746 |
| All non-`PROPOSED` rows | 947 | 947 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is five removed, five added, and 1,558 retained keys. Their sorted streams
hash to `8c39f3aa8ffbac3f185e3a4c60c4a0a0cdca83cac30179b774c25055874ba69c`,
`19f9de4db13a74d2e4f52ba0a8871f8860399b9c5b1877807ef565c46f490007`, and
`24ee89753420232908705659660baf1c2eef891366ce097e9b159ed2d408bcb2`,
respectively.

All five removals are `NetworkForkMain` observations under `node-app`; all five additions are the
same exact `Point` and `N2nPeerHealth` seams under `node-ops-forge`. Git rename mapping carries
their classifications without broadening policy. The other moved fork-oracle types consume only
Bitgongjakso-owned `bean-commons` or JDK types, so they correctly create no zw3rk API rows.

R7 contains 12 artifact rows, 76 named-configuration rows, 35 API/Gradle closure rows, three native
rows, one exact service row, two distribution rows, and one meta row. Statuses remain exactly 746
`PROPOSED`, 854 `REMEDIATION-REQUIRED`, 79 `OVERAPPROXIMATION`, and 14 `BLOCKED-D06`.

## FORK-COMMONS boundary effect

The structural base moves the ten `forkoracle` production types, their four tests,
`NetworkForkMain` and its test, and `forkoracle/chain-preview.json` from `node-app` to the existing
Bitgongjakso `node-ops-forge` application. `node-ops-forge` now consumes the pure-JDK
`bean-commons` leaf; `node-app` no longer does. The `networkFork` task and the established Make
aliases now invoke the owner application, and installed `forge-ops` dispatches `fork-scan`,
`am-i-forked`, and `diverge`.

`bean-commons` remains owner-local source, not an zw3rk provider or publication coordinate. The
standalone Bitgongjakso consumer compiles the exact copied owner source while resolving only the
14 pinned zw3rk coordinates from its staged repository. The clean-cache proof at this base passed
as version `0.1.0-cut.5e2169f07e4e`; its artifact ledger SHA-256 is
`db6e85f037bf478f39a94b480b546fd599ff81630336cd621402cc62aafab078`.
An injected `bean-commons` coordinate is rejected as unallowlisted.

The committed graph is 35 projects, 93 direct production edges, and 17 declared test/integration
edges. The Bitgongjakso application inventory remains
`bean-wallet+node-ops-forge+relay-app+tx-fuzzer`; the Kalxas inventory remains
`bean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+
sentry-validator`.

## Verification

The accepted local evidence is:

    nix develop -c gradle classes --max-workers=1 --console=plain
    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base 5e2169f07e4e205d4d1c22e17b4725a725c8e32f \
      --output /tmp/r7-1.tsv --observations /tmp/r7-observations-1.tsv
    # repeat independently as r7-2; cmp both table and observation outputs
    nix develop -c bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh

The default checker permits the exact recorded remediation domain. The stricter
`--require-remediated` mode remains red with 947 remediation, blocked, or overapproximation rows
and therefore cannot be used to claim D-02B or a completed repository cut.
