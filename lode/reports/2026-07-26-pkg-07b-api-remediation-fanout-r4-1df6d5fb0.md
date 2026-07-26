---
type: Report
title: "PKG-07B-R4 API-remediation fan-out at 1df6d5fb0"
date: 2026-07-26
---

# PKG-07B-R4 API-remediation fan-out at `1df6d5fb0`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R4 supported-API table. It is a planning
fan-out, not a product lease or path write grant. D-02B, D-06, D-01B, publication, source cuts,
remote repository creation, deployment, and live-system work remain blocked.

The input is the 1,699-row proposal table at source base
`1df6d5fb0fe0da7cabc1ea87496d75a2dece153a`, SHA-256
`f0278a7d8062a90a2ec171c8c0dc6c3b9eb5bce0330a0e20ae99a64913dc332f`.
Exactly 967 rows have a status other than `PROPOSED`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 668 | replace unfrozen Leios/ledger/network seams |
| `LEAN-05` | 82 | remove or relocate residual node-app/tooling internals |
| `PKG-07B` | 63 | review new or unmapped API seams |
| `PKG-10B` | 56 | remove from-genesis node-app composition |
| `PKG-16C` | 40 | measure/freeze Kalxas configurations |
| `PKG-16D` | 27 | measure/freeze Bitgongjakso configurations |
| `PKG-13A` | 10 | retain the N2C lifecycle facade boundary |
| `PKG-10B,PKG-16C` | 5 | from-genesis configuration/distribution closure |
| `PKG-16B` | 4 | artifact publication budget |
| `PKG-07B,PKG-16B` | 3 | new seam plus artifact budget |
| `PKG-16,PKG-16B` | 2 | native runtime plus artifact budget |
| `PKG-14,PKG-16B` | 2 | unfrozen seam plus artifact budget |
| `LEAN-05,PKG-16D` | 1 | current Bitgong application distribution |
| `PKG-07C2,PKG-16C,PKG-16D` | 1 | global unresolved Gradle closure |
| `PKG-07C2,PKG-16D` | 1 | tx-fuzzer test-family closure |
| `PKG-16` | 1 | retained native runtime closure |

One additional non-`PROPOSED` row is the proposed node-diffusion artifact coordinate blocked by
D-06; it intentionally has no remediation package because publication authority is the missing
decision.

The production type domain is 1,574 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 315 | 93 | 59 | 467 |
| Kalxas | 381 | 698 | 28 | 1,107 |
| Total | 696 | 791 | 87 | 1,574 |

## Split sequencing

The safe sequence is:

1. Finish LEAN-05 so `node-app` contains only the bean node application and no Bitgong operator
   mains. This removes `node-app` from the Bitgong distribution without changing the approved
   neutral relay seams.
2. Resolve PKG-14 and the 63 PKG-07B rows with narrow immutable DTOs/facades or consumer relocation.
   A public implementation class is not sufficient evidence.
3. Close PKG-10B for the Kalxas from-genesis composition.
4. Measure exact resolved artifacts, configurations, native bundles, and application distributions
   under PKG-16B/C/D. Do not infer a destination closure from the monorepo declaration graph.
5. Regenerate the census from the new immutable cut base, rerun the negative fixtures and default
   checker, then separately seek D-02B. `--require-remediated` must be green before claiming the
   remediation domain is empty.

Every implementation child still requires a literal path lease, TDD, owner-manifest compatibility,
and its affected module gates. This report grants none of those leases.

## R4-specific safeguards

- The node-diffusion proposal is an exact 29-symbol public/consumed allowlist with two exact
  non-public closure classes, not a project-wide promotion.
- Unknown node-diffusion observations remain adapter-needed; unexpected generated nested classes
  fail closed.
- Configuration owners and application distributions are regenerated from the committed tree.
  Stale removed projects are not carried from prior metadata.
- `node-app` is always prohibited as a downstream provider and coordinate-free, with LEAN-05
  remediation.
- The table and observation stream are reproduced twice byte-identically before acceptance.

The exact symbol list, observation hash, application inventory, and verification commands are in
[`2026-07-26-pkg-07r4-supported-zw3rk-api-census-1df6d5fb0.md`](2026-07-26-pkg-07r4-supported-zw3rk-api-census-1df6d5fb0.md).
