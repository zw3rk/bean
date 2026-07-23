---
type: Report
title: "PKG-07R2 proposed zw3rk API census at 381d1907e"
date: 2026-07-23
---

# PKG-07R2 proposed zw3rk API census at `381d1907e`

## Result and authority boundary

PKG-07R2 refreshes the proposed zw3rk API census after PKG-13A added
`NodeToClientSession`. The exact code-only base is
`381d1907e7e4e7f2fc36495c9b60b5bf45d53215`.

This refresh records the facade's emitted provider-signature closure. It does not accept D-02B,
define durable publication coordinates, authorize a source cut, or grant publication, remote,
deployment, or live-system authority. The checker and this report retain:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table remains
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its `proposed-supported` and `project::<project>@0.0.1-SNAPSHOT` cells are proposal-only monorepo
descriptions under D-02A; D-06 remains blocked.

## Frozen production census

All 1,729 table data rows pin the exact PKG-13A base. The 1,625 production `type` rows remain
byte-identical after field 3 (`base_sha`) is normalized to `<BASE>`:

| Measure | Count |
|---|---:|
| Production type rows | 1,625 |
| Distinct provider symbols | 433 |
| Owner/provider-symbol pairs | 538 |
| Proposed exact API symbols | 81 |
| Proposed nested API symbols | 37 |
| Proposed top-level API classes | 44 |
| Proposed-supported type rows | 457 |
| Adapter-needed type rows | 1,034 |
| Prohibited type rows | 134 |
| Remediation/non-`PROPOSED` rows | 1,247 |
| All `PROPOSED` rows | 482 |
| All `proposed-supported` rows | 484 |
| Exact API closure rows | 24 |

The normalized production-type SHA-256 remains
`737931a0795a01a4bbc8aad8ccf6bc1c510255685df4032c4005831ae21b033c`.
The 1,247 non-`PROPOSED` rows and their IDs remain unchanged, with normalized-row SHA-256
`f058e7d388c2889d84b6f3d80a65466f7f7c4e46817dc4eec302572cc7d99ff4` and ID-list SHA-256
`536b3791118030a36b962b33a210a8ecc11d32a4bf58afffbcced7b3ce0eb764`.

For comparison, the pinned base table's 1,709 normalized rows have SHA-256
`90b43f3d04d787a9d8cc047596e1e37a6dae63a8120c80a6d08fa09302a11856`, its complete ID list has
SHA-256 `696c4a26dba70bcf9f86c0dee4562ecde191f3264bf6ebc0c56f826f4d9c75fe`, and its 462 normalized
`PROPOSED` rows have SHA-256
`977a9b317c80308a9bf57ccfee4252e048b3593aef7adb986f08a4f08c194a4c`. An ID-keyed comparison
finds exactly 20 additions, no removals, and one non-base-field refresh on an existing row:
`META-BASE` updates the pinned universal-manifest digest.

## `NodeToClientSession` provider-signature closure

The new closure is proposal-only and contains the top-level facade plus all 19 public nested
classes emitted from
`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/n2c/NodeToClientSession.java`.
Every new row is:

- `kind=closure`;
- `classification=proposed-supported`;
- `purpose=api-provider-signature`;
- `artifact=project::network-protocols@0.0.1-SNAPSHOT`;
- `closure=api-only-jdeps-enforced`;
- `evidence=jdeps-api-only-exact-class`;
- `remediation=-`; and
- `decision=D-02A`, `status=PROPOSED`.

The sorted 20-symbol identity list has SHA-256
`fc334fcf5afc047f305334a698be433507ea9845aeedcd9e7a6ff70232ba054f`. It contains:

| Top-level | Direct nested classes | Nested variants |
|---|---|---|
| `NodeToClientSession` | `ChainPoint`, `ChainSync`, `ChainTip`, `ChainUpdate`, `Intersection`, `MempoolSize`, `MempoolSnapshot`, `Monitor`, `QueryResult`, `QueryStage`, `SubmissionResult` | `ChainUpdate.RollBackward`, `ChainUpdate.RollForward`, `Intersection.Found`, `Intersection.NotFound`, `QueryResult.Failure`, `QueryResult.Success`, `SubmissionResult.Accepted`, `SubmissionResult.Rejected` |

The 20 new exact classes contribute 25 zw3rk API-only signature edges. The sorted
`exporter -> dependency` list has SHA-256
`a0f83f0ee01711c9348b45dc64eedfbe415d9d07ffa179e8aeb1ac2468ed01ff`. No new closure row is
internal, adapter-needed, prohibited, or remediation-bearing.

Across the full proposal, bytecode checking grows from 61 classes and 70 zw3rk signature edges to
81 classes and 95 edges. Generated-class enumeration grows from 62 classes and 70 zw3rk edges to 82
classes and 95 edges. Every dependency from the new provider signatures resolves to another exact
proposed symbol; none leaks a hard-denied, adapter-needed, prohibited, or unclassified type. Test,
property-test, and integration-test sources remain excluded from production type rows.

## Refreshed pinned evidence

The `META-BASE` row pins these files as stored at the new base:

| Input | SHA-256 |
|---|---|
| `config/architecture/kalxas-extraction.paths` | `b213277998104abbd8744f2e9906711f2ae9814511d3373a55aa036b0eb081ee` |
| `config/architecture/bitgongjakso-extraction.paths` | `956c886ac7f2e41dc993b3e9cc6e3f1a7a2c4076fefc944bbd603fe99749f17d` |
| `config/architecture/zw3rk-bean-retained.paths` | `d941e915da816e079138daa97eb9a207e057a1090c085899e99d30946e6f5a9a` |
| `config/architecture/module-layers.tsv` | `9d6ced3d668e70c30717e63c2e0692f14a27a498bd358fe6a8c57c8a8621298d` |

`CLOSURE-CURRENT` continues to pin `settings.gradle.kts` at
`282aa832d362a2271cf794983b16a5301218ab494a57d2b0a7f4d98a94497fc6` and the recursive
`build.gradle.kts` tree at
`f95e2989203c6b772e5b95551e75896664c4f1f30d833e82f76b1a69369acb66`.
The declared-edge checker remains at 29 projects, 82 direct main edges, nine declared
test/integration edges, and seven live declared exceptions.

## Checker and fixture behavior

The checker now treats both top-level and nested `api-provider-signature` closures as exact classes.
It requires the proposal-only coordinate, API-only jdeps enforcement, exact-class evidence, and no
remediation. The existing `api-nested-signature` and `api-nested-internal` purposes remain
nested-only.

The fixture proves the exact one-row universal-manifest delta for this report. It accepts only:

    classify	generated/shared-contract	literal	lode/reports/2026-07-23-pkg-07r2-supported-zw3rk-api-census-381d1907e.md	-	split-coordinator	-	-	-

It rejects a missing row, an extra row, a duplicate new row, a mutated new row, a mutated
historical row, and a missing final LF. It also exercises accepted top-level and nested
provider-signature rows and rejects a nested-only purpose applied to a top-level class.

The real manifest deliberately remains unchanged under the worker lease. Consequently, the real
checker fails closed with exactly:

    ✗ config/architecture/kalxas-extraction.paths delta is not the exact one generated/shared row
    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

Using an otherwise identical temporary checker view whose manifest contains exactly the expected
row produces the frozen counts above. Two such normal runs must be byte-identical.
`--require-remediated` must still fail with `NOT_D02B_NOT_PUBLICATION_AUTHORITY`.

## Verification

The focused package gate is:

    nix develop --accept-flake-config -c gradle classes --offline \
      --console=plain --max-workers=1
    bash scripts/test/bean-supported-api-test.sh
    nix develop --accept-flake-config -c bash scripts/check-bean-supported-api.sh
    bash scripts/test/check-dependency-direction-test.sh
    bash scripts/check-dependency-direction.sh
    bash -n scripts/check-bean-supported-api.sh \
      scripts/test/bean-supported-api-test.sh
    shellcheck scripts/check-bean-supported-api.sh \
      scripts/test/bean-supported-api-test.sh

All focused gates passed. Two temporary exact-manifest checker runs were byte-identical; the
expected real-manifest and remediation-required rejections matched the signatures above. The
dependency checker retained `29/82/9/7`, and Bash, ShellCheck, diff-scope, and lode-content checks
passed. Once this report is tracked, the generated lode-index check is expected to report only this
report as missing until the coordinator regenerates the leased indexes.

## Next safe move

The coordinator should independently audit this four-path package, add exactly the one manifest row
above, and regenerate the lode indexes. Freeze that integrated census tip before leasing the
separately named PKG-07B-R2 fan-out regeneration. Merge PKG-13A, PKG-07R2, and the refreshed fan-out
only as a fully green train. These steps do not accept D-02B.
