---
type: Report
title: "PKG-07R10 proposed zw3rk API census at 046d173cf"
date: 2026-07-26
---

# PKG-07R10 proposed zw3rk API census at `046d173cf`

## Result and authority

R10 refreshes the proposal-only supported-API census after extracting the zw3rk-owned
`node-diagnostics` project and moving the reusable node runtime-state substrate into `consensus`.
The immutable structural source base is `046d173cf97b72c10dcc4f87fc44eef93a166cfc`.

This is D-02A evidence only. It does not accept D-02B, authorize a source cut, name a final
repository, or grant remote, publication, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,713 data rows have SHA-256
`19c60c50de347df81e71f141439027bf35fd4b282b9a2a06dc70ef3c92c686a2`.
The production observation stream contains 2,508 data rows and has SHA-256
`d800ac87b9027cdbeb9a29d89c27d6c0d3832f51ed38274177093099b4eab2ec`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each pinned
to the exact committed R10 structural base and starting from its committed R9 table, produced
byte-identical tables and observation streams. Each invocation also performs two observation
extractions and requires byte identity before generating the proposal.

## Exact census

| Measure | R9 | R10 |
|---|---:|---:|
| All data rows | 1,716 | 1,713 |
| Production type rows | 1,580 | 1,576 |
| Proposed-supported type rows | 732 | 736 |
| Adapter-needed type rows | 798 | 812 |
| Prohibited type rows | 50 | 28 |
| Kalxas type rows | 1,101 | 1,101 |
| Bitgongjakso type rows | 479 | 475 |
| Distinct provider-project/symbol pairs | 441 | 445 |
| Proposed provider-project/symbol pairs | 154 | 159 |
| All `PROPOSED` rows | 770 | 774 |
| All non-`PROPOSED` rows | 946 | 939 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 34 removed, 30 added, and 1,546 retained keys. Their sorted streams hash
to `7c6f35b6a2e5cb9f19d92a11287bdd65ef6a7576736fccc9f84b573d90ad6714`,
`cc98b4c06f2e20337db848b13db9602cb553349d48334c62bc20b3ebe47a5018`, and
`86d25f62c4eaf31f54c0a359cefa9fd07363af6e852ad35059d40353a97315f3`,
respectively.

R10 contains 13 artifact rows, 80 named-configuration rows, 37 API/Gradle closure rows, three native
rows, one exact service row, two distribution rows, and one meta row. Classifications across the
whole table are exactly 774 `proposed-supported`, 816 `adapter-needed`, 29 `prohibited`, seven
`current-closure`, 83 `overapproximation`, three `required`, and one `proposal-only`. Statuses are
exactly 774 `PROPOSED`, 841 `REMEDIATION-REQUIRED`, 83 `OVERAPPROXIMATION`, and 15 `BLOCKED-D06`.

## Boundary effects

The supported `node-diagnostics` surface is mechanically derived from exactly four direct facade
types—`CheckpointDiagnostics`, `EtaDiagnostics`, `Phase2Diagnostics`, and `UtxoDiagnostics`—plus
only their public nested types. The global census checker and refresh tool consume that closure
from the node-diagnostics allowlist checker, so the package-specific and global policies cannot
silently diverge.

Production currently observes eight of those supported facade symbols: `EtaDiagnostics`,
`UtxoDiagnostics`, `Phase2Diagnostics`, and five public `Phase2Diagnostics` nested types. Fifteen
direct checkpoint, snapshot-composition, and JSON implementation dependencies remain
`adapter-needed`; moving an implementation under an zw3rk-owned module does not turn it into a
supported API. The new candidate artifact is proposed-supported but remains blocked by D-06.

The production delta removes 22 prohibited `node-app` keys, eight adapter-needed ledger/storage
keys, and four previously supported direct dependencies. It adds the eight supported diagnostic
facade keys and 22 explicit adapter-needed runtime/checkpoint/internal keys. This makes the
remaining cross-owner work more honest: unsupported implementation reach is recorded instead of
being hidden inside `node-app`.

Kalxas production consumption is unchanged. The graph is now 37 projects, 105 direct production
edges, 19 declared test/integration edges, zero live exceptions, and 12 application distributions.
The unresolved owner frontier is exactly 21 paths.

## Reproducibility and verification

The accepted local evidence is:

    nix develop -c gradle classes --max-workers=1 --console=plain
    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base 046d173cf97b72c10dcc4f87fc44eef93a166cfc \
      --output /tmp/r10-1.tsv --observations /tmp/r10-observations-1.tsv
    # repeat independently as r10-2; cmp both table and observation outputs
    nix develop -c bash scripts/test/node-diagnostics-supported-api-test.sh
    nix develop -c bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-node-diagnostics-supported-api.sh
    nix develop -c bash scripts/check-bean-supported-api.sh

The default checker permits the exact recorded remediation domain. The stricter
`--require-remediated` mode remains intentionally red with 939 remediation, blocked, or
overapproximation rows and therefore cannot be used to claim D-02B or a completed repository cut.

