---
type: Report
title: "PKG-07B-R9 API-remediation fan-out at 5272650c8"
date: 2026-07-26
---

# PKG-07B-R9 API-remediation fan-out at `5272650c8`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R9 supported-API table after the
combined consensus-operator, neutral N2N-follow, strict checkpoint, and secure Leios-key work. It
is a planning fan-out, not a product lease or path write grant. D-02B, D-06, D-01B, publication,
final source cuts, remote repository creation, deployment, and live-system work remain blocked.

The input is the 1,716-row proposal table at structural source base
`5272650c8433a536c292f121025d187036027769`, SHA-256
`2fad69e1ff4af236234f5cdff2113061059d70356f5ed63ca1af0024ee9b3371`.
Exactly 946 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`1a5e9670b527954a4859eba7180f48d95d1beebc052a57a1a669fa1646845d02`; their sorted ID stream has
SHA-256 `e7d81fc55b69d5e5f0d39a55db04f0598b15ee314ceef9a30d635bc86d0388fd`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 666 | replace unfrozen Leios/ledger/network seams |
| `PKG-07B` | 78 | review new or unmapped API seams |
| `PKG-10B` | 51 | replace direct storage internals in Bean Index and validator consumers |
| `PKG-16C` | 49 | measure/freeze Kalxas configurations and distribution |
| `LEAN-05` | 44 | remove or relocate residual node-app/tooling internals |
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

The production type domain is 1,580 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 355 | 92 | 32 | 479 |
| Kalxas | 377 | 706 | 18 | 1,101 |
| Total | 732 | 798 | 50 | 1,580 |

## R8-to-R9 delta

R9 removes 15 and adds 19 exact production keys while retaining 1,561. The neutral N2N package
removes the `node-app` pipeline, follower/session/factory, and peer-discovery internals consumed by
Bitgongjakso tools. Their replacements are supported `node-diffusion` session, pipeline,
peer-discovery, and endpoint seams. Two package-private signature types are recorded as exact
current-closure rows rather than silently broadening the supported surface.

The consensus packages replace the node-local checkpoint and Leios-key classes, the broad
`BlockForge` dependency, and the replay-only parameter record with supported
`PraosNonceCheckpoint`, `LeiosVotingKey`, `LeadershipScheduleProbe`, and `PParamsScalars` seams.
The production delta therefore retires 14 `prohibited` and one `adapter-needed` row while adding 19
`proposed-supported` rows. The all-row delta additionally records the two new exact signature
closures and updates one distribution-artifact key without changing its blocked status.

`LEAN-05` falls by 15 rows, from 59 to 44. The exact PKG-07B remediation group remains 78; the
all-row remediation field count is 79 because one blocked artifact row also carries PKG-07B. The
non-`PROPOSED` total falls from 961 to 946.

The observation stream contains 2,511 data rows, SHA-256
`e5b76fc219743d9e7391c2354db4e24695b44345d4f8a8d2fe7d95c4c57a10e5`: 1,580
jdeps-bytecode, 885 explicit-import, 24 fully-qualified, and 22 same-package-lexical observations.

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

## R9 safeguards

- The refresh and checker are pinned to exact structural base `5272650c8…`.
- R8 reports and evidence remain immutable historical artifacts.
- N2N follow and peer discovery are proposed only through named `node-diffusion` symbols.
- Signature-only implementation dependencies are separately classified as current closure.
- The checkpoint decoder verifies its BLAKE2b-256 checksum and fails closed on malformed, corrupt,
  or semantically invalid state.
- Leios key generation is bounded and uses native blst BLS12-381 IETF BLS KeyGen. Its persisted
  bundle is versioned and validated; the secret file uses atomic `CREATE_NEW` with POSIX `0600`
  permissions or fails closed without writing secret bytes.
- `node-app` remains prohibited as a downstream provider and has no publication coordinate.
- Complete table and observation refreshes reproduced byte-identically before these counts or
  hashes were recorded.

The exact census and verification commands are in
[`2026-07-26-pkg-07r9-supported-zw3rk-api-census-5272650c8.md`](2026-07-26-pkg-07r9-supported-zw3rk-api-census-5272650c8.md).
