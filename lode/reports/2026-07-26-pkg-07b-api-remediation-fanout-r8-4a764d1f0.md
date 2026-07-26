---
type: Report
title: "PKG-07B-R8 API-remediation fan-out at 4a764d1f0"
date: 2026-07-26
---

# PKG-07B-R8 API-remediation fan-out at `4a764d1f0`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R8 supported-API table after the
combined N2C staking-query and PKG-08B pending-DEX structural work. It is a planning fan-out, not a
product lease or path write grant. D-02B, D-06, D-01B, publication, final source cuts, remote
repository creation, deployment, and live-system work remain blocked.

The input is the 1,710-row proposal table at structural source base
`4a764d1f08d696e45c2b5d5a0fc63c17cfd8b396`, SHA-256
`7f07418c1d45f91edffb1cb6aa3b0b11fb951a82ff3c212ba051059049e4b37c`.
Exactly 961 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`7470c0535d6449eb91fd6ef579d75d73544c0ea913f48c7d159964515f9f58ec`; their sorted ID stream has
SHA-256 `c8b8a5ce4a712e84ef4ece67ebfa8921110e85cc9dcf5e9b0c44caeb696bd2d6`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 666 | replace unfrozen Leios/ledger/network seams |
| `PKG-07B` | 78 | review new or unmapped API seams |
| `LEAN-05` | 59 | remove or relocate residual node-app/tooling internals |
| `PKG-10B` | 51 | replace direct storage internals in Bean Index and validator consumers |
| `PKG-16C` | 49 | measure/freeze Kalxas configurations and distribution |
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

The production type domain is 1,576 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 336 | 93 | 46 | 475 |
| Kalxas | 377 | 706 | 18 | 1,101 |
| Total | 713 | 799 | 64 | 1,576 |

## R7-to-R8 delta

R8 removes 15 and adds 28 exact production keys while retaining 1,548. N2C removes the three
prohibited owner-local staking-client provider keys and adds five existing supported
`NodeToClientSession` keys plus the two narrowly approved staking-query symbols. PKG-08B removes
the former Bean Index pending-DEX keys and adds the new owner-domain and direct sentry-ingest
keys. Of all removals, ten were proposed, two adapter-needed, and three prohibited; the additions
are 13 proposed and 15 adapter-needed.

The 15 new adapter-needed rows remain under PKG-07B instead of being promoted by package
proximity. The two retired PKG-14 rows and three retired LEAN-05 rows reduce those exact groups.
Adding the Kalxas `dex-pending` project contributes four named-configuration overapproximations,
so the non-`PROPOSED` total rises from 947 to 961.

The observation stream contains 2,499 data rows, SHA-256
`fc4bb9fd151921f135b6c2842819904e56b5a3c5cca882a58a69f92f3e9203b1`: 1,576
jdeps-bytecode, 872 explicit-import, 27 same-package-lexical, and 24 fully-qualified observations.

## Split sequencing

The safe sequence is:

1. Continue auditing and relocating the remaining 23 conditional `node-app` paths; do not relabel
   the module retained until every path is explicitly resolved.
2. Resolve PKG-14 and the 78 PKG-07B rows with narrow immutable DTOs/facades or consumer
   relocation. A public implementation class is not sufficient evidence.
3. Replace the remaining PKG-10B storage-internal consumption in Bean Index and sentry validation.
4. Measure exact resolved artifacts, configurations, native bundles, optional service-provider
   assembly, and application distributions under PKG-16B/C/D.
5. Regenerate the census from the next immutable cut base, rerun negative fixtures and the default
   checker, then separately seek D-02B. `--require-remediated` must be green before claiming the
   remediation domain is empty.

Every implementation child still requires a literal path lease, TDD, owner-manifest compatibility,
and its affected module gates. This report grants none of those leases.

## R8 safeguards

- The refresh and checker are pinned to exact structural base `4a764d1f0…`.
- R7 reports and evidence remain immutable historical artifacts.
- Only the two exact `StakingLsqQueries` symbols receive the new supported-seam policy.
- The DEX owner source is not an zw3rk artifact coordinate; its cold-consumer negative rejects it.
- The exact versioned tip service row and prior provider allowlists remain unchanged.
- Configuration owners and application distributions are regenerated from the committed tree.
- `node-app` remains prohibited as a downstream provider and has no publication coordinate.
- Complete table and observation refreshes reproduced byte-identically before these counts or
  hashes were recorded.

The exact census and verification commands are in
[`2026-07-26-pkg-07r8-supported-zw3rk-api-census-4a764d1f0.md`](2026-07-26-pkg-07r8-supported-zw3rk-api-census-4a764d1f0.md).
