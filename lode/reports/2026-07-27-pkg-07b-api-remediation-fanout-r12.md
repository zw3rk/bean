---
type: Report
title: "PKG-07B-R12 API-remediation fan-out at c7a7927b1"
date: 2026-07-27
---

# PKG-07B-R12 API-remediation fan-out at `c7a7927b1`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R12 supported-API table after the final
mechanical node-operations extraction and graph-derived test-family evidence. It is a planning
fan-out, not a product lease or path write grant. D-02B, D-06, D-01B, publication, final source
cuts, remote repository creation, deployment, and live-system work remain blocked.

The immutable structural source base is
`c7a7927b164d0a528a9dfe259f0b00406b9d8329`; the later evidence commit that contains this report
is not the structural base. The input is the 1,665-row proposal table, SHA-256
`3184e426efa4a6a6a237973c8f97ce52e4d1455a468998e80fd004e6dad45043`.
Exactly 860 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`0cb7e47a7118a3a7cf6c776320c00b77a8a968e590136f2bca96ccc917a23716`; their sorted ID stream has
SHA-256 `cfe711e37a014dec24e8579b7b99a84e8750dd4bd1057170eb0aa4705f9f2f88`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 622 | replace unfrozen Leios/ledger/network seams |
| `PKG-07B` | 60 | review new, unmapped, or internal API seams |
| `PKG-10B` | 51 | replace direct storage internals in Bean Index and validator consumers |
| `PKG-16C` | 49 | measure/freeze Kalxas configurations and distribution |
| `PKG-16D` | 33 | measure/freeze Bitgongjakso configurations and distribution |
| `LEAN-05` | 19 | remove or relocate the residual node-app implementation reach |
| `PKG-13A` | 10 | retain the N2C lifecycle facade boundary |
| `PKG-16B` | 4 | artifact publication budget |
| `PKG-07B,PKG-16B` | 3 | new seam plus artifact budget |
| `-` | 3 | supported coordinates blocked by D-06 |
| `PKG-14,PKG-16B` | 2 | unfrozen seam plus artifact budget |
| `PKG-16,PKG-16B` | 2 | native runtime plus artifact budget |
| `PKG-16C,PKG-16D` | 1 | global exact Gradle closure |
| `PKG-16` | 1 | retained native runtime closure |

No R12 row carries the retired `PKG-07C2` remediation. The exact graph has no
`tx-fuzzer`-to-`node-app` test dependency; `tx-fuzzer` instead verifies the external node
distribution in `distributionTest`.

The whole-table classification and status domain is exact:

| Measure | Rows |
|---|---:|
| `proposed-supported` | 800 |
| `adapter-needed` | 747 |
| `prohibited` | 19 |
| `current-closure` | 12 |
| `overapproximation` | 83 |
| `required` | 3 |
| `proposal-only` | 1 |
| `PROPOSED` | 805 |
| `REMEDIATION-REQUIRED` | 762 |
| `OVERAPPROXIMATION` | 83 |
| `BLOCKED-D06` | 15 |

The production type domain is 1,520 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 383 | 39 | 1 | 423 |
| Kalxas | 375 | 704 | 18 | 1,097 |
| Total | 758 | 743 | 19 | 1,520 |

## R10-to-R12 delta

R12 removes 187 and adds 131 exact production keys while retaining 1,389. None of the retained keys
changes classification. The removed, added, and retained sorted key streams have SHA-256 values
`4b5a472e4a7b4a5440740f92fc4c3ae85d42b94f69edd1222eb08f56c5713495`,
`5ac6031d02b642c22ec8ac30956bef4763c99699a895b923f117fb84dc8b4799`, and
`fa1b2a60adcca373ee25bb616f72a629642897164c2db656c3aebc9bb7a8b2cf`.

The exact non-`PROPOSED` domain falls from 939 to 860. `PKG-14` falls by 38 rows, `PKG-07B`
falls by 40, and `LEAN-05` falls by one. The former R10
`PKG-07C2,PKG-16D` row becomes exact R12 `PKG-16D`; the former global
`PKG-07C2,PKG-16C,PKG-16D` row becomes `PKG-16C,PKG-16D`. The Bitgongjakso type remediation
domain falls from 116 rows to 40, while Kalxas falls from 724 to 722. One prohibited `node-app`
artifact row is removed, leaving no downstream publication coordinate for the node application.

The observation stream contains 2,406 data rows, SHA-256
`f566fcac96b4fb16e57524f4e001cf3690e6c787007a08c08fd6a610e90489b3`: 1,520
`jdeps-bytecode`, 860 `explicit-import`, 14 `fully-qualified`, and 12
`same-package-lexical` observations.

## Split sequencing

The safe sequence is:

1. Resolve the remaining 622 PKG-14 and 60 PKG-07B rows through narrow immutable DTOs/facades or
   owner-local relocation. Public visibility alone is not API acceptance.
2. Replace the 51 remaining PKG-10B storage-internal dependencies in Bean Index and validation
   consumers.
3. Resolve the residual N2C lifecycle and node-app implementation reach without publishing
   `node-app`.
4. Measure the exact artifact, configuration, native, optional-service, and application closures
   under PKG-16B/C/D.
5. Regenerate from the next immutable structural base and require two complete byte-identical
   table/observation pairs. The production path retains the exact prior recorded table base for this
   iterative lifecycle.
6. Run the default checker, then separately seek D-02B only after `--require-remediated` is green
   and the three source-blocked repository contracts have accepted replacements.

Every implementation child still requires a literal path lease, TDD, owner-manifest compatibility,
and its affected module gates. This report grants none of those leases. It does not change
`API-JAVA-BITGONG-V0`, `API-JAVA-KALXAS-V0`, or `ARTIFACT-BOM-V0` and makes no source-ready claim.

## R12 safeguards

- The refresh and checker are pinned to exact structural base `c7a7927b1…`.
- R10 reports, table rows, and evidence remain immutable historical artifacts.
- Production refreshes accept no caller-supplied previous table or observation stream.
- Test-family evidence and remediation are derived from the exact dependency graph and committed
  external-distribution build contract.
- The next refresh admits only the validated ancestor named by the exact committed previous table;
  missing, mixed, unrelated, remote-only, or extra commit objects fail closed.
- Two complete paired publications reproduced byte-identically.
- Any main-source drift after the exact structural base is a hard census failure.
- `node-app` remains prohibited as a downstream provider and has no publication coordinate.

The exact census, hashes, commands, and checker contract are in
[`2026-07-27-pkg-07r12-supported-zw3rk-api-census.md`](2026-07-27-pkg-07r12-supported-zw3rk-api-census.md).
