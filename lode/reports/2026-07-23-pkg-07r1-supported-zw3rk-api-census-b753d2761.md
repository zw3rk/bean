---
type: Report
title: "PKG-07R1 proposed zw3rk API census at b753d2761"
date: 2026-07-23
---

# PKG-07R1 proposed zw3rk API census at `b753d2761`

## Result and authority boundary

PKG-07R1 refreshes the proposed zw3rk API census after PKG-07C removed four unused
cross-owner `testkit` declarations and hardened the declared-project-edge parser. The exact base is
`b753d276184d8b1c1438937b23df866d52e87238`.

This refresh does not accept D-02B, define durable publication coordinates, authorize a source cut,
or grant publication, remote, deployment, or live-system authority. The checker and this report
continue to emit or record:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table remains
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its `proposed-supported` and `project::<project>@0.0.1-SNAPSHOT` cells are proposal-only monorepo
descriptions under D-02A; D-06 remains blocked.

## Frozen production census

All 1,709 table data rows now pin the exact PKG-07C base. After field 3 (`base_sha`) is normalized,
all 1,625 production `type` rows are byte-identical to the PKG-07 table. The source and compiled
inventory therefore remains:

| Measure | Count |
|---|---:|
| Production type rows | 1,625 |
| Distinct provider symbols | 433 |
| Owner/provider-symbol pairs | 538 |
| Proposed exact API symbols | 61 |
| Proposed nested API symbols | 18 |
| Proposed-supported type rows | 457 |
| Adapter-needed type rows | 1,034 |
| Prohibited type rows | 134 |
| Remediation/blocked/overapproximation rows | 1,247 |

The exact proposed class files remain 43 top-level plus 18 nested classes. `jdeps --api-only`
continues to check 70 zw3rk signature edges; enumeration under proposed source files checks 62
top-level-plus-nested classes and 70 zw3rk edges. Test, property-test, and integration-test source
remain excluded from production type rows.

The original classifications and remediation rationale remain documented in the historical
[PKG-07 report](2026-07-23-pkg-07-supported-zw3rk-api-census-6ed2bc236.md). This refresh changes no
production dependency decision.

## Refreshed pinned evidence

The `META-BASE` row pins these files as stored at the new base:

| Input | SHA-256 |
|---|---|
| `config/architecture/kalxas-extraction.paths` | `6b1d36a040701458394ad591524922dbb54f7e72c39071610b6a3500c4b39f8d` |
| `config/architecture/bitgongjakso-extraction.paths` | `956c886ac7f2e41dc993b3e9cc6e3f1a7a2c4076fefc944bbd603fe99749f17d` |
| `config/architecture/zw3rk-bean-retained.paths` | `d941e915da816e079138daa97eb9a207e057a1090c085899e99d30946e6f5a9a` |
| `config/architecture/module-layers.tsv` | `9d6ced3d668e70c30717e63c2e0692f14a27a498bd358fe6a8c57c8a8621298d` |

`CLOSURE-CURRENT` pins `settings.gradle.kts` at
`282aa832d362a2271cf794983b16a5301218ab494a57d2b0a7f4d98a94497fc6` and the recursive
`build.gradle.kts` tree at
`f95e2989203c6b772e5b95551e75896664c4f1f30d833e82f76b1a69369acb66`.
It remains explicitly `OVERAPPROXIMATION`, with
`declared-only-resolved-not-measured`, and now names
`PKG-07C2,PKG-16C,PKG-16D`.

The declared-edge checker reports 29 projects, 82 direct main edges, nine declared
test/integration edges, and seven live declared exceptions. Its static Kotlin declaration scan
strips comments and recognizes the supported direct `project(...)` forms, quoted custom
configuration forms, and one-level `val alias = project(...)` uses. It fails closed when a remaining
`project(...)` wrapper uses an unsupported form. This is declaration parsing, not a claim that
arbitrary Gradle logic or plugin-injected dependencies were resolved.

Separate PKG-07C Gradle-resolution evidence showed that the affected configurations no longer
resolve `testkit`, while the genuine `tx-fuzzer -> node-app` integration dependency still resolves.
That evidence does not promote `CLOSURE-CURRENT` to a machine-resolved final distribution closure;
PKG-16C and PKG-16D still own those destination-specific closure and coordinate gates.

## Test-family changes

Exactly four configuration rows change their declared test-family evidence:

| Row | Evidence | Remediation/status |
|---|---|---|
| `CONFIG-BEAN.INDEX-TEST.FAMILY` | `no-declared-cross-owner-test-edge` | `PKG-16C`; `OVERAPPROXIMATION` |
| `CONFIG-FROM.GENESIS.INDEXER-TEST.FAMILY` | `no-declared-cross-owner-test-edge` | `PKG-10B,PKG-16C`; `BLOCKED-D04B` |
| `CONFIG-SENTRY.PROTOCOL-TEST.FAMILY` | `no-declared-cross-owner-test-edge` | `PKG-16C`; `OVERAPPROXIMATION` |
| `CONFIG-TX.FUZZER-TEST.FAMILY` | `integrationTestImplementation:node-app` | `PKG-07C2,PKG-16D`; `OVERAPPROXIMATION` |

The first three rows make no claim that their final destination test classpaths are resolved. The
fourth deliberately preserves the used `N2cBlastIT` harness edge; PKG-07C2 must replace it after
PKG-13A or an owner-approved standalone N2C harness exists.

## Verification

The focused verification is:

    nix develop --accept-flake-config -c gradle classes --offline \
      --console=plain --max-workers=1
    bash scripts/test/bean-supported-api-test.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh \
      --require-remediated
    bash scripts/test/check-dependency-direction-test.sh
    bash scripts/check-dependency-direction.sh

The two normal real-checker runs must be byte-identical. `--require-remediated` must fail while
printing `NOT_D02B_NOT_PUBLICATION_AUTHORITY`; the 1,247 open rows are intentional. A normalized
old/new comparison must prove the 1,625 production type rows unchanged. Bash syntax, ShellCheck,
diff scope, and lode content/index checks complete the package gate.

The worker gate produced byte-identical normal checker output with the counts above. The normalized
1,625-row type inventory has SHA-256
`737931a0795a01a4bbc8aad8ccf6bc1c510255685df4032c4005831ae21b033c` on both old and refreshed
tables. Classes, supported-API fixtures, Bash syntax, ShellCheck, diff checks, dependency fixtures,
the real `29/82/9/7` declared graph, and lode content all passed. The lode index check failed only
with the expected additions for this report in `lode/README.md` and `lode/reports/index.md`; those
two generated paths belong to the coordinator lease.

At the pinned base, the universal manifest already contains the historical PKG-07 report and both
checker-script rows. The only permitted coordination delta is one new
`generated/shared-contract` literal for this PKG-07R1 report. Adding that manifest row and
regenerating lode indexes are coordinator-owned integration steps outside this worker lease.

## Next safe move

Integrate PKG-07C and PKG-07R1 atomically, add only the new report’s universal-manifest row, and
refresh generated lode indexes. Then regenerate and independently audit the PKG-07B remediation
fan-out against this table. D-02B remains blocked until every remediation child and the publication
and resolved-closure gates are complete and explicitly accepted by their owners.
