---
type: Report
title: "PKG-07B-R10 API-remediation fan-out at 046d173cf"
date: 2026-07-26
---

# PKG-07B-R10 API-remediation fan-out at `046d173cf`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R10 supported-API table after the
`node-diagnostics` and reusable node-runtime-state extractions. It is a planning fan-out, not a
product lease or path write grant. D-02B, D-06, D-01B, publication, final source cuts, remote
repository creation, deployment, and live-system work remain blocked.

The input is the 1,713-row proposal table at structural source base
`046d173cf97b72c10dcc4f87fc44eef93a166cfc`, SHA-256
`19c60c50de347df81e71f141439027bf35fd4b282b9a2a06dc70ef3c92c686a2`.
Exactly 939 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`23914882c5067245c48d4964a481e299ae9a66858620906220720e417a49bfff`; their sorted ID stream has
SHA-256 `390eb19da9b1786875f61068f12f7f55f6b19c4e75ea4fa97f09087de1b2e41c`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 660 | replace unfrozen Leios/ledger/network seams |
| `PKG-07B` | 100 | review new, unmapped, or internal API seams |
| `PKG-10B` | 51 | replace direct storage internals in Bean Index and validator consumers |
| `PKG-16C` | 49 | measure/freeze Kalxas configurations and distribution |
| `PKG-16D` | 32 | measure/freeze Bitgongjakso configurations and distribution |
| `LEAN-05` | 20 | remove or relocate residual node-app/tooling internals |
| `PKG-13A` | 10 | retain the N2C lifecycle facade boundary |
| `PKG-16B` | 4 | artifact publication budget |
| `PKG-07B,PKG-16B` | 3 | new seam plus artifact budget |
| `-` | 3 | supported coordinates blocked by D-06 |
| `PKG-14,PKG-16B` | 2 | unfrozen seam plus artifact budget |
| `PKG-16,PKG-16B` | 2 | native runtime plus artifact budget |
| `PKG-07C2,PKG-16C,PKG-16D` | 1 | global unresolved Gradle closure |
| `PKG-07C2,PKG-16D` | 1 | tx-fuzzer test-family closure |
| `PKG-16` | 1 | retained native runtime closure |

The production type domain is 1,576 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 359 | 106 | 10 | 475 |
| Kalxas | 377 | 706 | 18 | 1,101 |
| Total | 736 | 812 | 28 | 1,576 |

## R9-to-R10 delta

R10 removes 34 and adds 30 exact production keys while retaining 1,546. The extraction retires 22
prohibited `node-app` keys. Eight diagnostic facade keys are now proposed-supported, but 15 direct
`node-diagnostics` checkpoint, snapshot-composition, and JSON implementation keys remain
adapter-needed. Seven newly explicit consensus runtime-state dependencies are likewise
adapter-needed. This is a narrower support claim than treating the whole extracted module as an
API.

The supported family is exactly the four direct node-diagnostics facades and their public nested
types, mechanically emitted by the package-specific allowlist checker and consumed by the global
checker and refresh tool. Package internals cannot become supported merely by sharing a project
coordinate. The `node-diagnostics` artifact is the third supported coordinate blocked by D-06.

`LEAN-05` falls from 44 to 20 rows. The exact `PKG-07B` remediation group rises from 78 to 100
because the extracted implementation reach is now visible and reviewable. `PKG-14` falls from 666
to 660. The non-`PROPOSED` total falls from 946 to 939.

The observation stream contains 2,508 data rows, SHA-256
`d800ac87b9027cdbeb9a29d89c27d6c0d3832f51ed38274177093099b4eab2ec`: 1,576
jdeps-bytecode, 892 explicit-import, 24 fully-qualified, and 16 same-package-lexical observations.

## Split sequencing

The safe sequence is:

1. Resolve the remaining 21 conditional paths; do not relabel a module retained until every path
   is explicit.
2. Replace the 15 direct node-diagnostics implementation dependencies and seven consensus
   runtime-state dependencies with the four-facade supported surface, narrower immutable seams, or
   owner-local consumers.
3. Resolve the remaining PKG-14 and 100 PKG-07B rows with narrow immutable DTOs/facades or consumer
   relocation. A public implementation class is not sufficient evidence.
4. Replace the remaining PKG-10B storage-internal consumption in Bean Index and sentry validation.
5. Measure exact resolved artifacts, configurations, native bundles, optional service-provider
   assembly, and application distributions under PKG-16B/C/D.
6. Regenerate the census from the next immutable cut base, rerun negative fixtures and the default
   checker, then separately seek D-02B. `--require-remediated` must be green before claiming the
   remediation domain is empty.

Every implementation child still requires a literal path lease, TDD, owner-manifest compatibility,
and its affected module gates. This report grants none of those leases.

## R10 safeguards

- The refresh and checker are pinned to exact structural base `046d173cf…`.
- R9 reports and evidence remain immutable historical artifacts.
- The global node-diagnostics symbol family is generated from the four-type package allowlist and
  only public nested declarations.
- Direct checkpoint, snapshot-composition, Mithril, and JSON implementations are not supported.
- Any main-source drift after the exact structural base is a hard census failure.
- `node-app` remains prohibited as a downstream provider and has no publication coordinate.
- Complete table and observation refreshes reproduced byte-identically before these counts or
  hashes were recorded.

The exact census and verification commands are in
[`2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md`](2026-07-26-pkg-07r10-supported-zw3rk-api-census-046d173cf.md).

