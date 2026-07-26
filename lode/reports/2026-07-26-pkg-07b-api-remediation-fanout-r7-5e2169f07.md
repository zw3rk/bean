---
type: Report
title: "PKG-07B-R7 API-remediation fan-out at 5e2169f07"
date: 2026-07-26
---

# PKG-07B-R7 API-remediation fan-out at `5e2169f07`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R7 supported-API table after
LEAN-07/FORK-COMMONS. It is a planning fan-out, not a product lease or path write grant. D-02B,
D-06, D-01B, publication, final source cuts, remote repository creation, deployment, and
live-system work remain blocked.

The input is the 1,693-row proposal table at structural source base
`5e2169f07e4e205d4d1c22e17b4725a725c8e32f`, SHA-256
`82fba148fff92865ea8bb2bdf141046cd952e14e4d468fab5715435f6a00ab1e`.
Exactly 947 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`f282fd5e915cd67828f0f23d4853125407649cc7eb2f1116f6b713ec2de40f54`; their sorted ID stream has
SHA-256 `9e38bb3ed73c52570f09a527d848a666400166d944bd93e463f85e784c02db32`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 668 | replace unfrozen Leios/ledger/network seams |
| `PKG-07B` | 63 | review new or unmapped API seams |
| `LEAN-05` | 62 | remove or relocate residual node-app/tooling internals |
| `PKG-10B` | 51 | replace direct storage internals in Bean Index and validator consumers |
| `PKG-16C` | 45 | measure/freeze Kalxas configurations and distribution |
| `PKG-16D` | 32 | measure/freeze Bitgongjakso configurations and distribution |
| `PKG-13A` | 10 | retain the N2C lifecycle facade boundary |
| `PKG-16B` | 4 | artifact publication budget |
| `PKG-07B,PKG-16B` | 3 | new seam plus artifact budget |
| `PKG-14,PKG-16B` | 2 | unfrozen seam plus artifact budget |
| `PKG-16,PKG-16B` | 2 | native runtime plus artifact budget |
| `-` | 2 | supported coordinates blocked by D-06 |
| `PKG-07C2,PKG-16C,PKG-16D` | 1 | global unresolved Gradle closure |
| `PKG-07C2,PKG-16D` | 1 | tx-fuzzer test-family closure |
| `PKG-16` | 1 | retained native runtime closure |

The production type domain is 1,563 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 329 | 93 | 49 | 471 |
| Kalxas | 381 | 693 | 18 | 1,092 |
| Total | 710 | 786 | 67 | 1,563 |

## R6-to-R7 delta

R7 relocates five exact `NetworkForkMain` cross-owner keys from `node-app` to
`node-ops-forge`: one `network-protocols.Point` key and four `N2nPeerHealth` type/nested-type keys.
The census contains five removals, five additions, and 1,558 retained production keys. All class,
owner, provider-pair, status, and remediation totals therefore remain unchanged.

The ten moved fork-oracle types are intentionally absent from the zw3rk provider census because
their non-JDK dependency is the Bitgongjakso-owned pure-JDK `bean-commons` leaf. It is compiled as
local owner source by the standalone consumer and is forbidden from the 14-coordinate zw3rk
artifact family. This is the desired owner boundary, not a missing API row.

The 62 `LEAN-05` rows remain because they describe other residual conditional `node-app` consumers.
FORK-COMMONS neither suppresses those rows nor prematurely marks the remaining module layer as
retained. The observation stream contains 2,477 data rows, SHA-256
`eddb9c2df717810a76fb2cb4e60e476f99a85346dbd2473541694fc1cbf28794`: 1,563
jdeps-bytecode, 860 explicit-import, 29 same-package-lexical, and 25 fully-qualified observations.

## Split sequencing

The safe sequence is:

1. Continue auditing and relocating the remaining conditional `node-app` operator surface; do not
   relabel the module retained until its 23 unresolved paths are explicitly resolved.
2. Resolve PKG-14 and the 63 PKG-07B rows with narrow immutable DTOs/facades or consumer
   relocation. A public implementation class is not sufficient evidence.
3. Replace the remaining PKG-10B storage-internal consumption in Bean Index and sentry validation.
4. Measure exact resolved artifacts, configurations, native bundles, optional service-provider
   assembly, and application distributions under PKG-16B/C/D.
5. Regenerate the census from the next immutable cut base, rerun negative fixtures and the default
   checker, then separately seek D-02B. `--require-remediated` must be green before claiming the
   remediation domain is empty.

Every implementation child still requires a literal path lease, TDD, owner-manifest compatibility,
and its affected module gates. This report grants none of those leases.

## R7 safeguards

- The refresh and checker are pinned to exact structural base `5e2169f07…`.
- R6 reports and evidence remain immutable historical artifacts.
- Only the exact renamed fork-tool observations carry their prior classifications.
- `bean-commons` has no zw3rk artifact or API-provider row, and the consumer negative rejects such a
  coordinate.
- The exact versioned tip service row and provider allowlists remain unchanged.
- Configuration owners and application distributions are regenerated from the committed tree.
- `node-app` remains prohibited as a downstream provider and has no publication coordinate.
- Complete table and observation refreshes reproduced byte-identically before these counts or
  hashes were recorded.

The exact census and verification commands are in
[`2026-07-26-pkg-07r7-supported-zw3rk-api-census-5e2169f07.md`](2026-07-26-pkg-07r7-supported-zw3rk-api-census-5e2169f07.md).
