---
type: Report
title: "PKG-07B-R6 API-remediation fan-out at 37f896dd3"
date: 2026-07-26
---

# PKG-07B-R6 API-remediation fan-out at `37f896dd3`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R6 supported-API table. It is a planning
fan-out, not a product lease or path write grant. D-02B, D-06, D-01B, publication, source cuts,
remote repository creation, deployment, and live-system work remain blocked.

The input is the 1,693-row proposal table at structural source base
`37f896dd3028466dca428a83cbb04fa2dab93c3b`, SHA-256
`37c309b1a65d983df0c02ce082132e56d358d629b8b1bd3563fdf684b14f56d4`.
Exactly 947 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`3e28ac6c4f27992c615e2ab6a4d19b74b949d7122fb87dc91544c12f8a0a414e`; their sorted ID stream has
SHA-256 `d413ebf7ab88b66258383c3f9fcc353f5d28b2563ae66098d4c373cfcb3d3e5f`.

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

## R5-to-R6 delta

R6 relocates eight performance-tool keys from `benchmark` to `node-ops-perf` and the seven
forge-adoption keys from `node-app` to `node-ops-forge`. It removes two obsolete internal
`TipEvent`/`TipEvents` consumption keys and adds six exact observations of the versioned neutral
tip API. This changes the production domain by 17 removals, 21 additions, and a four-key net
increase.

The proposed-supported type count increases by 14: the eight relocated performance keys now use
approved neutral observability symbols and the six new forge-provider keys use the explicit tip
seam. Prohibited types decrease by 10 because the old performance helpers and node-local tip
types are gone. The adapter-needed count remains 786.

The observation stream contains 2,477 data rows, SHA-256
`342d936b3799fb0e92fb0b10f362a4aa3ae15436e826be99d7f36fd05ea4c3d0`: 860
explicit-import, 25 fully-qualified, 1,563 bytecode, and 29 same-package-lexical observations.

## Split sequencing

The safe sequence is:

1. Finish the remaining LEAN-05 conditional node-tool relocation. The retained `node-app`
   application is already excluded from the Bitgongjakso distribution.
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

## R6 safeguards

- The refresh and checker are pinned to exact structural base `37f896dd3…`.
- R5 reports and evidence remain immutable historical artifacts.
- Only six exact `node-observability-api` symbols are proposed-supported; an unknown symbol fails
  closed to PKG-07B.
- The service closure is one exact `TipEventSinkProviderV1` row backed by the descriptor and
  provider-classpath smoke.
- Configuration owners are regenerated from the committed tree; distributions use declared module
  ownership so zw3rk `node-app` cannot leak into the Bitgongjakso distribution.
- `node-app` remains prohibited as a downstream provider and has no publication coordinate.
- Complete table and observation refreshes reproduced byte-identically before these counts or
  hashes were recorded.

The exact census and verification commands are in
[`2026-07-26-pkg-07r6-supported-zw3rk-api-census-37f896dd3.md`](2026-07-26-pkg-07r6-supported-zw3rk-api-census-37f896dd3.md).
