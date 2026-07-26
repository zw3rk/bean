---
type: Report
title: "PKG-07B-R5 API-remediation fan-out at ee8ae316b"
date: 2026-07-26
---

# PKG-07B-R5 API-remediation fan-out at `ee8ae316b`

## Result and authority

This report groups the exact non-`PROPOSED` domain in the R5 supported-API table. It is a planning
fan-out, not a product lease or path write grant. D-02B, D-06, D-01B, publication, source cuts,
remote repository creation, deployment, and live-system work remain blocked.

The input is the 1,684-row proposal table at structural source base
`ee8ae316b44307e29931a23ec492e372970efc9a`, SHA-256
`98023a9f592ba482958b19b86addd19687c63d5acd9727de8298b0cea9ddaddd`.
Exactly 952 rows have a status other than `PROPOSED`. Their sorted full-row stream has SHA-256
`5d365eb0963a86946dee8391cdc9a5ce1b9a532206be0fcec8cc18a20e7a7c21`; their sorted ID stream has
SHA-256 `67909f7975996682afd435cb1f1222d03d06e91a3bdaa5bef9ef90cc870a1fc5`.

## Exact remediation groups

The following counts are exact table rows, not estimates:

| Remediation | Rows | Primary split effect |
|---|---:|---|
| `PKG-14` | 668 | replace unfrozen Leios/ledger/network seams |
| `LEAN-05` | 72 | remove or relocate residual node-app/tooling internals |
| `PKG-07B` | 63 | review new or unmapped API seams |
| `PKG-10B` | 51 | replace direct storage internals in Bean Index and validator consumers |
| `PKG-16C` | 45 | measure/freeze Kalxas configurations and distribution |
| `PKG-16D` | 27 | measure/freeze Bitgongjakso configurations |
| `PKG-13A` | 10 | retain the N2C lifecycle facade boundary |
| `PKG-16B` | 4 | artifact publication budget |
| `PKG-07B,PKG-16B` | 3 | new seam plus artifact budget |
| `PKG-14,PKG-16B` | 2 | unfrozen seam plus artifact budget |
| `PKG-16,PKG-16B` | 2 | native runtime plus artifact budget |
| `-` | 1 | node-diffusion coordinate blocked by D-06 |
| `LEAN-05,PKG-16D` | 1 | current Bitgongjakso application distribution |
| `PKG-07C2,PKG-16C,PKG-16D` | 1 | global unresolved Gradle closure |
| `PKG-07C2,PKG-16D` | 1 | tx-fuzzer test-family closure |
| `PKG-16` | 1 | retained native runtime closure |

The production type domain is 1,559 rows:

| Owner | Proposed-supported | Adapter-needed | Prohibited | Total |
|---|---:|---:|---:|---:|
| Bitgongjakso | 315 | 93 | 59 | 467 |
| Kalxas | 381 | 693 | 18 | 1,092 |
| Total | 696 | 786 | 77 | 1,559 |

## R4-to-R5 delta

R5 removes exactly the 15 retired `from-genesis-indexer` production keys: five adapter-needed and
10 prohibited rows. It adds no production key and changes no proposed count. The four retired
`from-genesis-indexer` configuration rows are replaced by four `sentry-domain` configuration rows,
so the exact configuration inventory remains 72.

The observation stream is 2,470 rows, not the stale 2,480 forecast. The 15 removed type keys carried
25 evidence rows in R4: 10 dual `explicit-import+jdeps-bytecode` keys and five jdeps-only keys.
Therefore the exact arithmetic is `2,495 - 25 = 2,470`. The byte-identical R5 observation stream
has SHA-256 `3ce181fdb4501319c393f1e20ddee986d2e7a14eeee2244b39e775d171338588`.

## Split sequencing

The safe sequence is:

1. Finish LEAN-05 so `node-app` contains only the Bean node application and no downstream operator
   mains. This also removes `node-app` from the Bitgongjakso distribution.
2. Resolve PKG-14 and the 63 PKG-07B rows with narrow immutable DTOs/facades or consumer relocation.
   A public implementation class is not sufficient evidence.
3. Replace the remaining PKG-10B storage-internal consumption in Bean Index and sentry validation.
4. Measure exact resolved artifacts, configurations, native bundles, and application distributions
   under PKG-16B/C/D. Do not infer a destination closure from the monorepo declaration graph.
5. Regenerate the census from the new immutable cut base, rerun negative fixtures and the default
   checker, then separately seek D-02B. `--require-remediated` must be green before claiming the
   remediation domain is empty.

Every implementation child still requires a literal path lease, TDD, owner-manifest compatibility,
and its affected module gates. This report grants none of those leases.

## R5 safeguards

- The refresh and checker are pinned to exact structural base `ee8ae316b…`.
- R4 reports and generated evidence remain immutable historical artifacts.
- No retired `from-genesis-indexer` special case remains in checker, refresh, table, or distribution
  policy.
- Unknown node-diffusion observations remain adapter-needed; unexpected generated nested classes
  fail closed.
- Configuration owners and application distributions are regenerated from the committed tree.
- `node-app` is always prohibited as a downstream provider and coordinate-free.
- Complete table and observation refreshes reproduced byte-identically before these counts or
  hashes were recorded.

The exact census, corrected observation arithmetic, and verification commands are in
[`2026-07-26-pkg-07r5-supported-zw3rk-api-census-ee8ae316b.md`](2026-07-26-pkg-07r5-supported-zw3rk-api-census-ee8ae316b.md).
