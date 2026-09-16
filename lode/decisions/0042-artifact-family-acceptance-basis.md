---
type: ADR
title: "ADR-0042: Ground the accepted artifact family's acceptance basis in retained evidence"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# ADR-0042: Ground the accepted artifact family's acceptance basis in retained evidence

- **Status:** Accepted — documentation only. No file the publication gate parses is changed by
  this ADR, and none can be (see *Why not in the table*).
- **Date:** 2026-09-16
- **Related:** `config/architecture/zw3rk-artifact-family.tsv`;
  [ARTIFACT-BOM-V0 readiness report](../reports/2026-07-27-artifact-bom-v0-readiness.md) and its
  [handoff](../handoff/2026-07-27-artifact-bom-v0-readiness.md);
  [ADR-0008](0008-confine-native-access.md) / [ADR-0009](0009-extract-consensus-module.md)
  (the sibling F1 corrections); ADR-0040 and ADR-0041 — **not retained here**, coordinates below.
- **Grounding (read + cited):**
  - `config/architecture/zw3rk-artifact-family.tsv:1` (header), `:2-16` (the 15 accepted rows, all
    citing `ADR-0041+R12` or `ADR-0041+LEAN05+R12`).
  - `scripts/check-local-artifact-publication.sh:68-99` — the parser: five tab-separated fields per
    row, the header pinned byte-for-byte (`:95-96`), and exactly two literal acceptance-basis
    strings accepted (`:82`).
  - `lode/handoff/2026-07-27-artifact-bom-v0-readiness.md:31` — the existing admission that
    ADR-0041 is "not retained in this repository".
  - `lode/reports/2026-07-27-artifact-bom-v0-readiness.md:34-36` — the basis vocabulary; `:12-15`
    — the family shape and the `com.zw3rk.bean` group.
  - `config/architecture/bean-provider-api.tsv:1-7` — the retained public half of the R12 census.
  - `lode/reports/2026-07-23-lean-05-executable-root-inventory-f03933026.md` — the retained LEAN-05
    inventory, at base `f039330267d11fa6d075b8a6aa92ffa49ee4db15`.

## Context

Every row of the accepted artifact family cites its acceptance basis as `ADR-0041+R12` or
`ADR-0041+LEAN05+R12` (`config/architecture/zw3rk-artifact-family.tsv:2-16`). A reader who tries to
follow that citation finds 28 ADRs plus a template in `lode/decisions/` and nothing numbered 0040 or
0041: the split retained the *consequence* (a fail-closed 15-coordinate table) and dropped the
*reason*. The handoff says so outright (`…/handoff/2026-07-27-artifact-bom-v0-readiness.md:31`), but
the admission sits two hops from the table and names no replacement. `CLAUDE.md:3` has the same
dangling citation for ADR-0040.

An acceptance basis that cannot be resolved is worse than an absent one. The table is fail-closed,
which reads as rigour; the rigour is real, but its justification was, from the retained tree, an
unresolvable token. That converts justified confidence into false confidence — the defect this ADR
closes.

Two of the three tokens do in fact resolve inside this repository. Only ADR-0041 does not.

## Decision

**Record the acceptance basis here, inline, and leave the table's bytes alone.**

### 1. Token resolution

| Token | Resolves to | Retained? |
|---|---|---|
| `R12` | `config/architecture/bean-provider-api.tsv` — "the public half of the R12 supported-API census" (`:1-7`); its rows carry `CLOSURE-R12-*` ids (e.g. `:80`), pinned at `base_sha`. | Yes |
| `LEAN05` | `lode/reports/2026-07-23-lean-05-executable-root-inventory-f03933026.md` — the LEAN-05A executable-root and distribution inventory at `f039330267d11fa6d075b8a6aa92ffa49ee4db15`; it fixes which executable roots and distributions zw3rk retains, which is why it appears on the six rows whose boundary it moved. | Yes |
| `ADR-0041` | ADR-0041, *Contracts for the authorized local three-repository cut*, §2 *Local artifact identity*. | **No** — see §3 |

### 2. The acceptance rationale, restated inline

This is the substance of ADR-0041 §2 as it bears on the 15 rows, so that the family's acceptance no
longer depends on a document this tree does not contain:

- The zw3rk repository produces an **aligned, non-snapshot Maven family**: a single group, a
  source-SHA-derived version `0.1.0-cut.<first 12 hex of CUT_SHA>`, and one platform,
  `bean-platform`. Group and version formula are enforced at
  `scripts/check-local-artifact-publication.sh` and `build.gradle.kts:40`.
- **`node-app` is not published.** Applications, test support, and downstream-owned projects are
  outside the family. A new zw3rk library may join only if it carries no application main, no mutable
  application lifecycle, no downstream source, and no deployment behaviour — which is why the family
  is 1 platform + 14 libraries and not "every module".
- **The exact module set is generated and checked from the final boundary state**, not asserted:
  membership is the intersection of the R12 provider census (what this repository actually offers
  downstream) and the LEAN-05 root/distribution inventory (what zw3rk retains). `LEAN05` marks the
  rows where that second input decided the boundary.
- **Artifacts are published once, to a coordinator-owned directory outside all three source
  repositories**, and the artifact ledger binds coordinate, SHA-256, source SHA, POM, Gradle module
  metadata, dependency graph, license, SBOM and provenance.
- **Consumers must name an exact repository URI and an exact version.** `mavenLocal`, a sibling
  checkout, composite substitution, an unpublished jar, a dynamic version, a snapshot, and any
  source fallback are all forbidden; a materialized repository must fail when the exact repository
  or checksum is absent. This is the clause the `policy-check` forbidden-pattern scan
  (`Makefile:105-109`) and the publication checker jointly keep true.
- **One correction to the source text.** ADR-0041 §2 wrote the group as `io.iohk.cardano.bean`. The
  retained build uses `com.zw3rk.bean` (`build.gradle.kts:40`), as does the accepted readiness
  report (`lode/reports/2026-07-27-artifact-bom-v0-readiness.md:12-15`). **The corrected value
  governs**; the older spelling in the historical blob is superseded, not authoritative.

`accepted` keeps the narrow meaning the readiness report gives it (`:24-36`): an accepted member of
the immutable local-test family at the checked source revision. It does not mean durably published,
remotely retrievable, signed, cross-platform verified, or source-ready.

### 3. The external, unretained part — with its coordinate

ADR-0041 (and ADR-0040, which it builds on) were **deliberately not retained** by the split: they
describe the three-owner cut, including two private downstream repositories, and belong to the
coordinator rather than to the zw3rk node. They are therefore external to the working tree — but they
are not lost, and a reader is no longer left guessing:

- ADR-0041 — `ee45c36b1^:lode/decisions/0041-local-three-repository-cut-contracts.md`; §2 *Local
  artifact identity* is lines 45-96 of that blob. Added `a6a16b388` (2026-07-26, *docs: accept local
  split contracts*), amended `9ede4f0f3`, `e27c0d4df`, `b8292a305`, deleted by `ee45c36b1`
  (2026-08-02, *refactor(split): retain only zw3rk node source*).
- ADR-0040 — `ee45c36b1^:lode/decisions/0040-three-owner-repository-boundary.md`. Added
  `b3f26f738` (2026-07-23), deleted by the same split commit.

Read either with `git show <coordinate>`. If the owner later retains a successor ADR, it supersedes
§2 above; until then §2 above is the operative statement of the basis in this repository.

### 4. Why not in the table, and why a new ADR number

**Not in the table.** `config/architecture/zw3rk-artifact-family.tsv` cannot carry prose. Its parser
requires every non-header line to be exactly five tab-separated fields matching per-field patterns,
pins the header byte-for-byte, and accepts only the two literal basis strings
(`scripts/check-local-artifact-publication.sh:68-99`, especially `:82` and `:95-96`). There is no
comment syntax and no free-text column: adding an explanatory line, or rewriting
`ADR-0041+LEAN05+R12` into something self-describing, fails the gate closed. Changing the checker to
suit the prose would be the tail wagging the dog — and would weaken a gate that is working.

**A new ADR, not an edit to an old one.** This repository's durable decisions live in
`lode/decisions/`, and the dispositions ledger ([ADR-0037](0037-ar4-review-dispositions.md)) shows
the convention for recording a standing gap with a trigger. Numbers 0038-0041 are already spent in
this repository's history (0038 relay-swarm, 0039 RocksDB primary index, 0040, 0041 — all deleted by
`ee45c36b1`), so the next free number is 0042.

## Consequences

**Positive**
- The acceptance basis is resolvable from the retained tree alone: two tokens to retained files, one
  to an inline restatement plus an exact history coordinate.
- The fail-closed table, its checker, and their byte-level pins are untouched.
- The known `io.iohk`/`io.iog` group drift between the historical text and the live build is
  recorded once, in the direction that governs.

**Negative / cost**
- The inline restatement is a *copy* of an external decision. If the coordinator amends ADR-0041,
  this section goes stale silently. Mitigation: it is dated, it names the exact blob it was taken
  from, and it is explicitly superseded by any retained successor.

## Verification notes (state at the time of writing — re-check before a staging run)

1. **Nothing in `make policy-check` or CI runs the publication checker.**
   `scripts/check-local-artifact-publication.sh` is invoked only from
   `scripts/stage-local-artifact-repository.sh:6`, `scripts/verify-local-artifact-repository.sh:13`,
   and its own test `scripts/test/local-artifact-publication-test.sh:5` — all on the
   authority-gated staging path. The table is therefore checked when a repository is produced, not
   on every build. That is a deliberate scope, but it means a bad row can sit in the tree unflagged.
2. **The checker's zw3rk-ownership leg has been a silent no-op since the split, and the replacement
   table will not re-arm it as written.** `scripts/check-local-artifact-publication.sh:118-129`
   conditions that check on `config/architecture/module-layers.tsv` (`if [[ -f … ]]`) and reads the
   **third** field as the owner, requiring `zw3rk`. The pre-split table's third column was
   `target_owner` (`ee45c36b1^:config/architecture/module-layers.tsv:1`), so the check worked; the
   file was deleted by `ee45c36b1` and the leg has skipped ever since. The untracked replacement
   written for the [ADR-0009](0009-extract-consensus-module.md) gate restoration has the columns
   `project·layer·publication·forbidden_targets·basis` — its third field is `publication`
   (`family`/`local-only`), never `zw3rk`, so once that file lands the check will **fail all 14
   library rows**. Resolve before the next staging run: either give the table an owner column in
   that position, or change the checker's field index. Do not resolve it by deleting the file.
3. The replacement table also cites `ADR-0041-constraint-platform` as a basis for its
   `bean-platform` row — the same dangling citation this ADR resolves; point it here.
